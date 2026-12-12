package kz.bake.bake_navigator

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.view.View
import io.flutter.plugin.common.StandardMessageCodec
import io.flutter.plugin.platform.PlatformView
import io.flutter.plugin.platform.PlatformViewFactory
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import java.util.Collections
import java.util.WeakHashMap

/**
 * Native MapLibre host used by Flutter's Android PlatformView.
 *
 * This first integration stage deliberately does not replace the current
 * FlutterMap widget. It gives BAKE a lifecycle-safe native map surface so the
 * Liberty style, offline MBTiles, routes and overlays can be migrated and
 * validated before the visible map is switched.
 */
class BakeMapLibrePlatformViewFactory(
    private val activity: Activity,
) : PlatformViewFactory(StandardMessageCodec.INSTANCE) {
    private val views = Collections.newSetFromMap(
        WeakHashMap<BakeMapLibrePlatformView, Boolean>()
    )

    override fun create(context: Context, viewId: Int, args: Any?): PlatformView {
        return BakeMapLibrePlatformView(activity).also { views.add(it) }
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
) : PlatformView {
    private val mapView: MapView
    private var disposed = false

    init {
        MapLibre.getInstance(activity.applicationContext)
        mapView = MapView(activity)
        mapView.onCreate(Bundle())
        mapView.getMapAsync { map ->
            if (disposed) return@getMapAsync
            map.uiSettings.isLogoEnabled = false
            map.uiSettings.isAttributionEnabled = true
            map.cameraPosition = CameraPosition.Builder()
                .target(LatLng(42.3417, 69.5901))
                .zoom(16.0)
                .build()
            map.setStyle(
                Style.Builder().fromUri("https://tiles.openfreemap.org/styles/liberty")
            )
        }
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
        mapView.onPause()
        mapView.onStop()
        mapView.onDestroy()
    }
}
