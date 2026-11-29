package kz.bake.bake_navigator

import android.app.Activity
import android.view.WindowManager
import android.os.Handler
import android.os.Looper
import com.valhalla.valhalla.config.ValhallaConfigFactory
import com.valhalla.valhalla.Valhalla
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Offline Valhalla bridge for Flutter.
 *
 * The class is deliberately independent of MainActivity so the generated Flutter
 * Android project can register it after `flutter create` in CI.
 *
 * Expected calls:
 *  - initialize(tileExtractPath: String)
 *  - route(startLat: Double, startLon: Double, endLat: Double, endLon: Double)
 *  - traceRoute(requestJson: String) for offline GPS map matching
 *  - dispose()
 *
 * route() returns the raw OSRM-compatible JSON string. Dart can decode it with
 * jsonDecode and keep using the existing route parser.
 */
class ValhallaRoutingBridge(
    private val messenger: BinaryMessenger,
    private val appContext: android.content.Context,
) : MethodChannel.MethodCallHandler {

    companion object {
        private const val CHANNEL = "bake.navigator/valhalla"

        // One process-wide engine and worker: recreating a FlutterActivity or
        // its MethodChannel must not reload the on-device road graph.
        private val worker: ExecutorService = Executors.newSingleThreadExecutor()
        private val mainHandler = Handler(Looper.getMainLooper())

        @Volatile
        private var engine: Valhalla? = null

        @Volatile
        private var initializedTilePath: String? = null
    }

    private val channel = MethodChannel(messenger, CHANNEL)

    init {
        channel.setMethodCallHandler(this)
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "setKeepScreenOn" -> {
                val enabled = call.argument<Boolean>("enabled") ?: false
                val activity = appContext as? Activity
                if (activity == null) {
                    result.error(
                        "KEEP_SCREEN_ON_UNAVAILABLE",
                        "Valhalla bridge must receive the foreground Activity context",
                        null
                    )
                    return
                }
                activity.runOnUiThread {
                    if (enabled) {
                        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                    result.success(null)
                }
            }

            "initialize" -> {
                val tilePath = call.argument<String>("tileExtractPath")
                if (tilePath.isNullOrBlank()) {
                    result.error("INVALID_ARGUMENT", "tileExtractPath is required", null)
                    return
                }
                worker.execute {
                    try {
                        val tileFile = File(tilePath)
                        require(tileFile.isAbsolute && tileFile.isFile) {
                            "Valhalla tile extract was not found: $tilePath"
                        }
                        val expectedSize = call.argument<Number>("expectedSize")?.toLong()
                            ?: error("Expected Valhalla archive size is missing")
                        val expectedSha256 = call.argument<String>("expectedSha256")?.lowercase()
                            ?: error("Expected Valhalla archive SHA-256 is missing")
                        require(tileFile.length() == expectedSize) {
                            "Valhalla archive size mismatch; cached graph must be refreshed"
                        }
                        val digest = MessageDigest.getInstance("SHA-256")
                        FileInputStream(tileFile).use { input ->
                            val buffer = ByteArray(1024 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                digest.update(buffer, 0, count)
                            }
                        }
                        val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
                        require(actualSha256 == expectedSha256) {
                            "Valhalla archive SHA-256 mismatch; stale cached graph rejected"
                        }
                        val activeEngine = engine
                        if (activeEngine == null || initializedTilePath != "${tileFile.absolutePath}:$actualSha256") {
                            val config = ValhallaConfigFactory.usingTileExtract(tileFile.absolutePath)
                            val newEngine = Valhalla(appContext, config)
                            val oldEngine = engine
                            engine = newEngine
                            initializedTilePath = "${tileFile.absolutePath}:$actualSha256"
                            oldEngine?.close()
                        }
                        postSuccess(result, mapOf("ready" to true))
                    } catch (error: Exception) {
                        postError(result, "VALHALLA_INIT_FAILED", error.message ?: error.javaClass.simpleName)
                    }
                }
            }

            "route" -> {
                val startLat = call.argument<Double>("startLat")
                val startLon = call.argument<Double>("startLon")
                val endLat = call.argument<Double>("endLat")
                val endLon = call.argument<Double>("endLon")
                val coordinates = listOf(startLat, startLon, endLat, endLon)
                if (coordinates.any { it == null || !it.isFinite() }) {
                    result.error("INVALID_ARGUMENT", "Four finite coordinates are required", null)
                    return
                }
                val requestedCosting = call.argument<String>("costing") ?: "auto"
                val costing = if (requestedCosting == "pedestrian") "pedestrian" else "auto"
                worker.execute {
                    try {
                        val activeEngine = engine
                            ?: error("Valhalla is not initialized. Call initialize first.")
                        val locations = JSONArray()
                            .put(JSONObject().put("lat", startLat).put("lon", startLon).put("type", "break"))
                            .put(JSONObject().put("lat", endLat).put("lon", endLon).put("type", "break"))
                        val costingOptions = JSONObject()
                        if (costing == "auto") {
                            costingOptions.put("auto", JSONObject().put("service_penalty", 60).put("alley_factor", 5.0))
                        } else {
                            costingOptions.put("pedestrian", JSONObject())
                        }
                        val request = JSONObject()
                            .put("locations", locations)
                            .put("alternates", 2)
                            .put("costing", costing)
                            .put("costing_options", costingOptions)
                            .put("format", "osrm")
                            .put("overview", "full")
                            .put("directions_options", JSONObject().put("overview", "full"))
                            .put("shape_format", "geojson")
                            .put("generalize", 0)
                            .put("turn_lanes", true)
                            .toString()
                        val responseJson = activeEngine.routeRaw(request)
                        val response = JSONObject(responseJson)
                        val routes = response.optJSONArray("routes")
                            ?: error("Valhalla OSRM response contains no routes array")
                        require(routes.length() > 0) { "Valhalla returned no route alternatives" }
                        for (index in 0 until routes.length()) {
                            val route = routes.optJSONObject(index)
                                ?: error("Valhalla route $index is not an object")
                            val geometry = route.optJSONObject("geometry")
                                ?: error("Valhalla route $index has no GeoJSON geometry")
                            val coordinates = geometry.optJSONArray("coordinates")
                                ?: error("Valhalla route $index has no GeoJSON coordinates")
                            require(coordinates.length() >= 2) {
                                "Valhalla route $index has fewer than two geometry vertices"
                            }
                            android.util.Log.d(
                                "BAKE-VALHALLA",
                                "Route $index: preserving ${coordinates.length()} GeoJSON vertices"
                            )
                        }
                        // Preserve the full route geometry; never rebuild it from maneuvers.
                        postSuccess(result, responseJson)
                    } catch (error: Exception) {
                        postError(result, "VALHALLA_ROUTE_FAILED", error.message ?: error.javaClass.simpleName)
                    }
                }
            }

            "traceRoute" -> {
                val requestJson = call.argument<String>("requestJson")
                if (requestJson.isNullOrBlank()) {
                    result.error("INVALID_ARGUMENT", "requestJson is required", null)
                    return
                }
                try {
                    val request = JSONObject(requestJson)
                    val shape = request.optJSONArray("shape")
                    require(shape != null && shape.length() >= 2) {
                        "At least two GPS trace points are required"
                    }
                } catch (error: Exception) {
                    result.error("INVALID_ARGUMENT", error.message ?: "Invalid trace request", null)
                    return
                }
                worker.execute {
                    try {
                        val activeEngine = engine
                            ?: error("Valhalla is not initialized. Call initialize first.")
                        val response = JSONObject(activeEngine.traceRouteRaw(requestJson))
                        val trip = response.optJSONObject("trip")
                            ?: error("Valhalla map matching returned no trip")
                        val legs = trip.optJSONArray("legs")
                            ?: error("Valhalla map matching returned no legs")
                        require(legs.length() > 0) { "Valhalla map matching returned an empty path" }
                        val lastLeg = legs.getJSONObject(legs.length() - 1)
                        val encodedShape = lastLeg.optString("shape")
                        val point = decodePolyline6LastPoint(encodedShape)
                            ?: error("Valhalla map matching returned an invalid road shape")
                        postSuccess(result, point)
                    } catch (error: Exception) {
                        postError(result, "VALHALLA_TRACE_FAILED", error.message ?: error.javaClass.simpleName)
                    }
                }
            }

            "dispose" -> {
                worker.execute {
                    try {
                        engine?.close()
                        engine = null
                        initializedTilePath = null
                        postSuccess(result, mapOf("disposed" to true))
                    } catch (error: Exception) {
                        postError(result, "VALHALLA_DISPOSE_FAILED", error.message ?: error.javaClass.simpleName)
                    }
                }
            }

            else -> result.notImplemented()
        }
    }

    fun close() {
        channel.setMethodCallHandler(null)
    }

    private fun decodePolyline6LastPoint(encoded: String): Map<String, Double>? {
        if (encoded.isEmpty()) return null
        var index = 0
        var latitude = 0L
        var longitude = 0L
        var previousLatitude: Long? = null
        var previousLongitude: Long? = null
        var lastLatitude: Long? = null
        var lastLongitude: Long? = null

        fun readDelta(): Long {
            var result = 0L
            var shift = 0
            var chunk: Int
            do {
                require(index < encoded.length) { "Truncated Valhalla polyline" }
                chunk = encoded[index++].code - 63
                require(chunk in 0..63) { "Invalid Valhalla polyline character" }
                result = result or ((chunk and 0x1f).toLong() shl shift)
                shift += 5
                require(shift <= 60) { "Valhalla polyline delta overflow" }
            } while (chunk >= 0x20)
            return if ((result and 1L) != 0L) (result shr 1).inv() else result shr 1
        }

        while (index < encoded.length) {
            latitude += readDelta()
            longitude += readDelta()
            previousLatitude = lastLatitude
            previousLongitude = lastLongitude
            lastLatitude = latitude
            lastLongitude = longitude
        }
        val lat = lastLatitude ?: return null
        val lon = lastLongitude ?: return null
        val result = mutableMapOf(
            "lat" to lat / 1_000_000.0,
            "lon" to lon / 1_000_000.0,
        )
        val previousLat = previousLatitude
        val previousLon = previousLongitude
        if (previousLat != null && previousLon != null) {
            val lat1 = Math.toRadians(previousLat / 1_000_000.0)
            val lat2 = Math.toRadians(lat / 1_000_000.0)
            val deltaLon = Math.toRadians((lon - previousLon) / 1_000_000.0)
            val y = kotlin.math.sin(deltaLon) * kotlin.math.cos(lat2)
            val x = kotlin.math.cos(lat1) * kotlin.math.sin(lat2) -
                kotlin.math.sin(lat1) * kotlin.math.cos(lat2) * kotlin.math.cos(deltaLon)
            result["bearing"] = (Math.toDegrees(kotlin.math.atan2(y, x)) + 360.0) % 360.0
        }
        return result
    }

    private fun postSuccess(result: MethodChannel.Result, value: Any) {
        mainHandler.post { result.success(value) }
    }

    private fun postError(result: MethodChannel.Result, code: String, message: String) {
        mainHandler.post { result.error(code, message, null) }
    }
}
