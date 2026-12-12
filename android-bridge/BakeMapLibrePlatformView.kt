package kz.bake.bake_navigator

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.View
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import java.util.Collections
import java.util.WeakHashMap

/**
 * Lifecycle-safe native MapLibre surface. FlutterMap remains the production
 * renderer until routes, GPS, gestures and offline tiles are migrated.
 */
class BakeMapLibrePlatformViewFactory(
    private val activity: Activity,
    private val messenger: BinaryMessenger,
) : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
    private val views = Collections.newSetFromMap(
        WeakHashMap<BakeMapLibrePlatformView, Boolean>()
    )

    override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
        return BakeMapLibrePlatformView(activity, messenger, viewId).also { views.add(it) }
    }

    fun onStart() = views.toList().forEach { it.onStart() }
    fun onResume() = views.toList().forEach { it.onResume() }
    fun onPause() = views.toList().forEach { it.onPause() }
    fun onStop() = views.toList().forEach { it.onStop() }
    fun onLowMemory() = views.toList().forEach { it.onLowMemory() }
    fun onSaveInstanceState(outState: Bundle) = views.toList().forEach { it.onSaveInstanceState(outState) }

    fun disposeAll() {
        views.toList().forEach { it.dispose() }
        views.clear()
    }
}

private class BakeMapLibrePlatformView(
    private val activity: Activity,
    messenger: BinaryMessenger,
    viewId: Int,
) : PlatformView, MethodChannel.MethodCallHandler {
    private val mapView: MapView
    private val channel = MethodChannel(messenger, "bake.navigator/maplibre_$viewId")
    private var map: MapLibreMap? = null
    private var disposed = false

    init {
        channel.setMethodCallHandler(this)
        MapLibre.getInstance(activity.applicationContext)
        mapView = MapView(activity)
        mapView.onCreate(Bundle())
        mapView.getMapAsync { readyMap ->
            if (disposed) return@getMapAsync
            map = readyMap
            readyMap.uiSettings.isLogoEnabled = false
            readyMap.uiSettings.isAttributionEnabled = true
            // FlutterMap still owns gestures and overlay hit-testing during
            // this staged renderer migration; MapLibre renders the basemap.
            readyMap.uiSettings.isScrollGesturesEnabled = false
            readyMap.uiSettings.isZoomGesturesEnabled = false
            readyMap.uiSettings.isRotateGesturesEnabled = false
            readyMap.uiSettings.isTiltGesturesEnabled = false
            readyMap.uiSettings.isDoubleTapGesturesEnabled = false
            readyMap.addOnCameraIdleListener {
                if (!disposed) channel.invokeMethod("cameraChanged", cameraPayload(readyMap.cameraPosition))
            }
            readyMap.addOnMapClickListener { point ->
                if (!disposed) channel.invokeMethod(
                    "mapTap",
                    mapOf("latitude" to point.latitude, "longitude" to point.longitude)
                )
                true
            }
            readyMap.setStyle(
                Style.Builder().fromUri("https://tiles.openfreemap.org/styles/liberty")
            ) {
                if (!disposed) {
                    channel.invokeMethod("styleReady", cameraPayload(readyMap.cameraPosition))
                }
            }
        }
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        val readyMap = map
        when (call.method) {
            "setCamera" -> {
                if (readyMap == null) {
                    result.error("MAP_NOT_READY", "MapLibre style is not ready", null)
                    return
                }
                val args = call.arguments as? Map<*, *>
                val latitude = (args?.get("latitude") as? Number)?.toDouble()
                val longitude = (args?.get("longitude") as? Number)?.toDouble()
                if (latitude == null || longitude == null ||
                    latitude !in -90.0..90.0 || longitude !in -180.0..180.0) {
                    result.error("INVALID_CAMERA", "Valid latitude and longitude are required", null)
                    return
                }
                val zoom = (args["zoom"] as? Number)?.toDouble() ?: readyMap.cameraPosition.zoom
                val bearing = (args["bearing"] as? Number)?.toDouble() ?: readyMap.cameraPosition.bearing
                val tilt = (args["tilt"] as? Number)?.toDouble() ?: readyMap.cameraPosition.tilt
                readyMap.moveCamera(
                    CameraUpdateFactory.newCameraPosition(
                        CameraPosition.Builder()
                            .target(LatLng(latitude, longitude))
                            .zoom(zoom.coerceIn(0.0, 22.0))
                            .bearing(bearing)
                            .tilt(tilt.coerceIn(0.0, 60.0))
                            .build()
                    )
                )
                result.success(null)
            }
            "getCamera" -> {
                if (readyMap == null) result.error("MAP_NOT_READY", "MapLibre is not ready", null)
                else result.success(cameraPayload(readyMap.cameraPosition))
            }
            "setStyle" -> {
                val styleUrl = (call.arguments as? Map<*, *>)?.get("url") as? String
                if (readyMap == null) result.error("MAP_NOT_READY", "MapLibre is not ready", null)
                else if (styleUrl.isNullOrBlank() || !styleUrl.startsWith("https://")) {
                    result.error("INVALID_STYLE", "An HTTPS style URL is required", null)
                } else {
                    readyMap.setStyle(Style.Builder().fromUri(styleUrl)) {
                        if (!disposed) channel.invokeMethod("styleReady", cameraPayload(readyMap.cameraPosition))
                    }
                    result.success(null)
                }
            }
            else -> result.notImplemented()
        }
    }

    private fun cameraPayload(position: CameraPosition): Map<String, Any> {
        val target = position.target ?: LatLng(42.3417, 69.5901)
        return mapOf(
            "latitude" to target.latitude,
            "longitude" to target.longitude,
            "zoom" to position.zoom,
            "bearing" to position.bearing,
            "tilt" to position.tilt,
        )
    }

    fun onStart() { if (!disposed) mapView.onStart() }
    fun onResume() { if (!disposed) mapView.onResume() }
    fun onPause() { if (!disposed) mapView.onPause() }
    fun onStop() { if (!disposed) mapView.onStop() }
    fun onLowMemory() { if (!disposed) mapView.onLowMemory() }
    fun onSaveInstanceState(outState: Bundle) { if (!disposed) mapView.onSaveInstanceState(outState) }

    override fun getView(): View = mapView

    override fun dispose() {
        if (disposed) return
        disposed = true
        channel.setMethodCallHandler(null)
        map = null
        mapView.onPause()
        mapView.onStop()
        mapView.onDestroy()
    }
}
