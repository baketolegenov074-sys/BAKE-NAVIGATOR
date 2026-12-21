package kz.bake.navigator
import android.content.Context
import java.util.Calendar
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import android.animation.ValueAnimator
import android.view.animation.LinearInterpolator
import android.graphics.Color
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.widget.ImageView
import androidx.lifecycle.LifecycleCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.*
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.PropertyFactory.*
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.*
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class MapEngineManager(private val context: Context, private val scope: LifecycleCoroutineScope) {
 companion object {
  const val STYLE_URL="https://styles.maptoolkit.org/street.json"
  const val DARK_STYLE_URL="https://tiles.openfreemap.org/styles/dark"
  fun isNightMode(context:Context):Boolean{
   val mode=context.getSharedPreferences("bake_navigator_display",Context.MODE_PRIVATE).getString("mode","auto")?:"auto"
   val systemNight=(context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK)==android.content.res.Configuration.UI_MODE_NIGHT_YES
   val hour=Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
   val nightByClock=hour>=19||hour<7
   return when(mode){"night"->true;"day"->false;else->systemNight||nightByClock}
  }
  fun styleUrlFor(context:Context)=if(isNightMode(context))DARK_STYLE_URL else STYLE_URL
  fun themedStyleBuilder(night:Boolean,onReady:(Style.Builder)->Unit){
  if(!night){onReady(Style.Builder().fromUri(STYLE_URL));return}
  Thread{
   try{
    val styleClient=OkHttpClient.Builder().connectTimeout(12,TimeUnit.SECONDS).readTimeout(25,TimeUnit.SECONDS).build()
    val raw=styleClient.newCall(Request.Builder().url(DARK_STYLE_URL).build()).execute().use{response->
     if(!response.isSuccessful)throw IllegalStateException("Night style unavailable")
     response.body?.string()?:throw IllegalStateException("Empty night style")
    }
    val json=JSONObject(raw)
    val layers=json.optJSONArray("layers")?:JSONArray()
    for(i in 0 until layers.length()){
     val layer=layers.optJSONObject(i)?:continue
     val id=layer.optString("id").lowercase()
     val source=layer.optString("source-layer").lowercase()
     val type=layer.optString("type")
     val paint=layer.optJSONObject("paint")?:JSONObject().also{layer.put("paint",it)}
     if(type=="background")paint.put("background-color","#1C2331")
     if(type=="fill"&&(source.contains("building")||id.contains("building"))){
      paint.put("fill-color","#252E40");paint.put("fill-outline-color","#344054")
     }
     if(type=="line"&&(source.contains("transportation")||id.contains("road")||id.contains("transportation"))){
      if(id.contains("casing")||id.contains("outline"))paint.put("line-color","#111827")
      else paint.put("line-color","#4E5D78")
     }
     if(type=="symbol"&&(source.contains("transportation_name")||source.contains("housenumber")||id.contains("label"))){
      paint.put("text-color","#E2E8F0");paint.put("text-halo-color","#111827");paint.put("text-halo-width",1.5)
     }
     val isHouseNumberLayer=type=="symbol"&&(
      id.contains("housenumber")||id.contains("house-number")||id.contains("house_number")||
      id.contains("building-number")||id.contains("building_number")||
      source.contains("housenumber")||source.contains("house_number")||source.contains("building_number")
     )
     if(isHouseNumberLayer){
      paint.put("text-color","#CBD5E1")
      paint.put("text-halo-color","#1C2331")
      paint.put("text-halo-width",1.5)
     }
    }
    Handler(Looper.getMainLooper()).post{onReady(Style.Builder().fromJson(json.toString()))}
   }catch(_:Exception){Handler(Looper.getMainLooper()).post{onReady(Style.Builder().fromUri(DARK_STYLE_URL))}}
  }.start()
 }
  fun initializeSdk(context:Context){MapLibre.getInstance(context)}
 }
 var map:MapLibreMap?=null;private set
 private var markerAnimator:ValueAnimator?=null
 private var displayedMarker:LatLng?=null
 private var displayedBearing=0.0
 private var lastRouteAheadAt=0L
 private var lastRouteAheadPosition:LatLng?=null
 private var routeAheadSegment=0
 private var lastFollowAt=0L
 private var lastFollowPosition:LatLng?=null
 private var mapTouchActive=false
 private var manualCameraHoldUntil=0L
 private var pinchZooming=false
 private var manualZoomOffset=0.0
 private var lastFollowBearing=Double.NaN
 private var lastFollowSpeedKmh=0.0
 private var stableMapHeading:Double?=null
 private var headingUnlockStartedAt=0L
 private val http=OkHttpClient.Builder().connectTimeout(12,TimeUnit.SECONDS).readTimeout(25,TimeUnit.SECONDS).build()
 private var lastPoiLoad=0L
 private var alternativeRouteIndices:List<Int> = emptyList()
 private var alternativeRoutePoints:List<List<Point>> = emptyList()
 private var alternativeRoutesVisible=true
 private var alternativeRouteSegments:MutableList<Int> = mutableListOf()
 private var routeGeometry:List<Point> = emptyList()
  private var routeDisplayGeometry:List<Point> = emptyList()
 private var destinationPosition:LatLng? = null
 private var destinationRoadPosition:LatLng? = null
 private var simulationPosition:LatLng? = null
 private var activeStyleUrl:String = STYLE_URL
 fun initialize(view:MapView,onLongPress:(LatLng)->Unit,onAlternativeRouteTap:(Int)->Unit,onReady:()->Unit){
  view.setOnTouchListener{_,event->
   when(event.actionMasked){
    android.view.MotionEvent.ACTION_DOWN->{mapTouchActive=true;pinchZooming=false}
    android.view.MotionEvent.ACTION_POINTER_DOWN->{mapTouchActive=true;if(event.pointerCount>=2)pinchZooming=true}
    android.view.MotionEvent.ACTION_POINTER_UP->{if(event.pointerCount>=2)pinchZooming=true}
    android.view.MotionEvent.ACTION_UP,android.view.MotionEvent.ACTION_CANCEL->{
     mapTouchActive=false
     if(pinchZooming){
      val target=zoomForSpeed(lastFollowSpeedKmh)
      manualZoomOffset=((map?.cameraPosition?.zoom?:target)-target).coerceIn(-3.0,3.0)
     }
     // Keep the user's last pan/pinch view for six seconds after the gesture ends.
     manualCameraHoldUntil=android.os.SystemClock.elapsedRealtime()+6000L
     pinchZooming=false
    }
   }
   false
  }
  view.getMapAsync{m->
   map=m;m.cameraPosition=CameraPosition.Builder().target(LatLng(42.3417,69.5901)).zoom(14.5).build()
   m.uiSettings.isLogoEnabled=false;m.uiSettings.setAttributionMargins(0,0,12,8)
   m.addOnMapLongClickListener{p->onLongPress(p);true}
   m.addOnMapClickListener{p->val index=alternativeRouteAt(p);if(index!=null){onAlternativeRouteTap(index);true}else false}
   m.addOnCameraIdleListener{loadOsmFeaturesIfNeeded()}
   val night=isNightMode(context)
   activeStyleUrl=if(night)DARK_STYLE_URL else STYLE_URL
   themedStyleBuilder(night){builder->m.setStyle(builder){s->addLayers(s);onReady()}}
  }
 }
 fun updateRealLocation(location:android.location.Location,displayPosition:LatLng?=null,displayBearing:Double?=null,snapImmediately:Boolean=false){
  // During navigation the marker must stay exactly on the route projection.
  val target=displayPosition?:LatLng(location.latitude,location.longitude)
  val targetBearing=displayBearing?:if(location.hasBearing())location.bearing.toDouble() else displayedBearing
  val from=displayedMarker
  markerAnimator?.cancel()
  if(from==null||snapImmediately){
   displayedMarker=target
   displayedBearing=targetBearing
   renderGpsMarker(target,targetBearing)
   return
  }
  val startBearing=displayedBearing
  val bearingDelta=((targetBearing-startBearing+540.0)%360.0)-180.0
  val distance=FloatArray(1)
  android.location.Location.distanceBetween(from.latitude,from.longitude,target.latitude,target.longitude,distance)
  val duration=(900L+(distance[0]*12L).toLong()).coerceIn(900L,1400L)
  markerAnimator=ValueAnimator.ofFloat(0f,1f).apply{
   this.duration=duration
   interpolator=LinearInterpolator()
   addUpdateListener{anim->
    val t=anim.animatedValue as Float
    val point=LatLng(
     from.latitude+(target.latitude-from.latitude)*t,
     from.longitude+(target.longitude-from.longitude)*t
    )
    val bearing=(startBearing+bearingDelta*t+360.0)%360.0
    displayedMarker=point
    displayedBearing=bearing
    renderGpsMarker(point,bearing)
   }
   start()
  }
 }
 private fun renderGpsMarker(position:LatLng,bearing:Double){
  val feature=Feature.fromGeometry(Point.fromLngLat(position.longitude,position.latitude))
  feature.addNumberProperty("bearing",bearing)
  map?.getStyle{style->style.getSourceAs<GeoJsonSource>("gps-position-source")?.setGeoJson(feature)}
 }
 fun setNightMode(night:Boolean){
  val target=if(night)DARK_STYLE_URL else STYLE_URL
  if(target==activeStyleUrl)return
  activeStyleUrl=target
  themedStyleBuilder(night){builder->map?.setStyle(builder){style->
   addLayers(style)
   restoreOverlaySources(style)
   lastPoiLoad=0L
   loadOsmFeaturesIfNeeded()
  }}
 }

 private fun restoreOverlaySources(style:Style){
  val route=style.getSourceAs<GeoJsonSource>("route-source")
  if(routeDisplayGeometry.size>=2)route?.setGeoJson(LineString.fromLngLats(routeDisplayGeometry))
  else route?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))
  for(index in 0..1){
   val points=if(alternativeRoutesVisible)alternativeRoutePoints.getOrNull(index) else null
   val sourceId=if(index==0)"route-alt-source-1" else "route-alt-source-2"
   val source=style.getSourceAs<GeoJsonSource>(sourceId)
   source?.setGeoJson(alternativeRouteFeatureCollection(points,routeGeometry))
  }
  val destinationSource = style.getSourceAs<GeoJsonSource>("destination-source")
  if (destinationPosition != null) {
   val destination = destinationPosition!!
   destinationSource?.setGeoJson(Feature.fromGeometry(Point.fromLngLat(destination.longitude, destination.latitude)))
  } else {
   destinationSource?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))
  }
  val connectorSource=style.getSourceAs<GeoJsonSource>("destination-connector-source")
  val roadEnd=destinationRoadPosition
  val destinationEnd=destinationPosition
  if(roadEnd!=null&&destinationEnd!=null){
   connectorSource?.setGeoJson(LineString.fromLngLats(listOf(
    Point.fromLngLat(roadEnd.longitude,roadEnd.latitude),
    Point.fromLngLat(destinationEnd.longitude,destinationEnd.latitude)
   )))
  }else connectorSource?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))
  val gps=displayedMarker?.let{position->Feature.fromGeometry(Point.fromLngLat(position.longitude,position.latitude)).apply{addNumberProperty("bearing",displayedBearing)}}
  val gpsSource = style.getSourceAs<GeoJsonSource>("gps-position-source")
  if (gps != null) gpsSource?.setGeoJson(gps)
  else gpsSource?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))
  val simulationSource = style.getSourceAs<GeoJsonSource>("sim-marker-source")
  if (simulationPosition != null) {
   val simulation = simulationPosition!!
   simulationSource?.setGeoJson(Feature.fromGeometry(Point.fromLngLat(simulation.longitude, simulation.latitude)))
  } else {
   simulationSource?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))
  }
 }
 fun setSimulationMarker(point:LatLng){
  simulationPosition=point
  map?.getStyle{s->s.getSourceAs<GeoJsonSource>("sim-marker-source")?.setGeoJson(Feature.fromGeometry(Point.fromLngLat(point.longitude,point.latitude)))}
 }
 fun clearSimulationMarker(){
  simulationPosition=null
  map?.getStyle{s->s.getSourceAs<GeoJsonSource>("sim-marker-source")?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))}
 }
 /**
  * Resolve the road label rendered by the active vector style at a maneuver.
  * The local .bri edge name remains the primary source; this is only its fallback.
  */
 fun roadNameAt(position:LatLng):String{
  val m=map?:return ""
  return try{
   val center=m.projection.toScreenLocation(position)
   val offsets=listOf(
    android.graphics.PointF(0f,0f),
    android.graphics.PointF(0f,-7f),
    android.graphics.PointF(0f,7f),
    android.graphics.PointF(-7f,0f),
    android.graphics.PointF(7f,0f),
    android.graphics.PointF(0f,-14f),
    android.graphics.PointF(0f,14f)
   )
   val keys=listOf("name:ru","name","name:kk","name:en","ref")
   for(offset in offsets){
    val point=android.graphics.PointF(center.x+offset.x,center.y+offset.y)
    val features=m.queryRenderedFeatures(point)
    for(feature in features){
     for(key in keys){
      if(feature.hasProperty(key)){
       val value=feature.getStringProperty(key)?.trim().orEmpty()
       if(value.isNotBlank()&&value!="null")return value
      }
     }
    }
   }
   ""
  }catch(_:Exception){""}
 }
 fun setRoute(points:List<Point>){
  routeGeometry=points.toList()
  routeDisplayGeometry=routeGeometry
  routeAheadSegment=0;lastRouteAheadAt=0L;lastRouteAheadPosition=null
  map?.getStyle{s->val src=s.getSourceAs<GeoJsonSource>("route-source");if(routeDisplayGeometry.isEmpty())src?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))else src?.setGeoJson(LineString.fromLngLats(routeDisplayGeometry))}
 }
 fun setAlternativeRoutes(routes:List<List<Point>>,selectedIndex:Int){
  alternativeRoutesVisible=true
  val alternatives=routes.mapIndexedNotNull{index,points->if(index==selectedIndex)null else index to points}.take(2)
  alternativeRouteIndices=alternatives.map{it.first}
  alternativeRoutePoints=alternatives.map{it.second}
  alternativeRouteSegments=MutableList(alternativeRoutePoints.size){0}
  map?.getStyle{s->
   val ids=listOf("route-alt-source-1","route-alt-source-2")
   for(i in ids.indices){
    val source=s.getSourceAs<GeoJsonSource>(ids[i])?:continue
    val points=alternativeRoutePoints.getOrNull(i)
    source.setGeoJson(alternativeRouteFeatureCollection(points,routeGeometry))
   }
  }
 }
 fun hideAlternativeRoutes(){
  alternativeRoutesVisible=false
  map?.getStyle{s->
   s.getSourceAs<GeoJsonSource>("route-alt-source-1")?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))
   s.getSourceAs<GeoJsonSource>("route-alt-source-2")?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))
  }
 }
 fun alternativeRouteAt(position:LatLng):Int?{
  val m=map?:return null
  val click=m.projection.toScreenLocation(position)
  var bestDistance=Double.MAX_VALUE
  var bestIndex:Int?=null
  for(routeIndex in alternativeRoutePoints.indices){
   val points=alternativeRoutePoints[routeIndex]
   for(i in 0 until points.lastIndex){
    val a=m.projection.toScreenLocation(LatLng(points[i].latitude(),points[i].longitude()))
    val b=m.projection.toScreenLocation(LatLng(points[i+1].latitude(),points[i+1].longitude()))
    val dx=(b.x-a.x).toDouble();val dy=(b.y-a.y).toDouble()
    val length=dx*dx+dy*dy
    val t=if(length<=0.001)0.0 else (((click.x-a.x)*dx+(click.y-a.y)*dy)/length).coerceIn(0.0,1.0)
    val px=a.x+t*dx;val py=a.y+t*dy
    val distance=kotlin.math.hypot(click.x-px,click.y-py)
    if(distance<bestDistance){bestDistance=distance;bestIndex=alternativeRouteIndices.getOrNull(routeIndex)}
   }
  }
  return if(bestDistance<=30.0)bestIndex else null
 }
 data class RouteMatch(val position:LatLng,val bearing:Double,val segmentIndex:Int,val distanceMeters:Double)
 fun snapToRoute(points:List<Point>,position:LatLng):LatLng? = snapToRouteMatch(points,position)?.position
 fun snapToRouteMatch(points:List<Point>,position:LatLng,travelBearing:Double?=null,maxDistanceMeters:Double=30.0):RouteMatch?{
  if(points.size<2)return null
  val latScale=111320.0
  val lonScale=latScale*kotlin.math.cos(Math.toRadians(position.latitude))
  var bestDistanceSquared=Double.MAX_VALUE
  var bestHeadingDifference=Double.MAX_VALUE
  var result:RouteMatch?=null
  for(i in 0 until points.lastIndex){
   val a=points[i];val b=points[i+1]
   val ax=(a.latitude()-position.latitude)*latScale;val ay=(a.longitude()-position.longitude)*lonScale
   val bx=(b.latitude()-position.latitude)*latScale;val by=(b.longitude()-position.longitude)*lonScale
   val dx=bx-ax;val dy=by-ay;val len=dx*dx+dy*dy
   if(len<0.001)continue
   val t=(-(ax*dx+ay*dy)/len).coerceIn(0.0,1.0)
   val px=ax+t*dx;val py=ay+t*dy;val d=px*px+py*py
   val segmentBearing=(Math.toDegrees(kotlin.math.atan2(dy,dx))+360.0)%360.0
   val headingDifference=travelBearing?.let{angularDifference(it,segmentBearing)}?:0.0
   if(d<bestDistanceSquared-4.0||(kotlin.math.abs(d-bestDistanceSquared)<=4.0&&headingDifference<bestHeadingDifference)){
    bestDistanceSquared=d;bestHeadingDifference=headingDifference
    // x is latitude and y is longitude in the local metric projection.
    result=RouteMatch(LatLng(position.latitude+px/latScale,position.longitude+py/lonScale),segmentBearing,i,kotlin.math.sqrt(d))
   }
  }
  return result?.takeIf{it.distanceMeters<=maxDistanceMeters}
 }
 fun routeDirectionDifference(points:List<Point>,position:LatLng,travelBearing:Double):Double?{
  if(points.size<2)return null
  val latScale=111320.0;val lonScale=latScale*kotlin.math.cos(Math.toRadians(position.latitude))
  var bestDistance=Double.MAX_VALUE;var bestDifference:Double?=null
  for(i in 0 until points.lastIndex){
   val a=points[i];val b=points[i+1]
   val ax=(a.latitude()-position.latitude)*latScale;val ay=(a.longitude()-position.longitude)*lonScale
   val bx=(b.latitude()-position.latitude)*latScale;val by=(b.longitude()-position.longitude)*lonScale
   val dx=bx-ax;val dy=by-ay;val length=dx*dx+dy*dy
   if(length<0.001)continue
   val t=(-(ax*dx+ay*dy)/length).coerceIn(0.0,1.0)
   val px=ax+t*dx;val py=ay+t*dy;val distance=px*px+py*py
   if(distance<bestDistance){
    bestDistance=distance
    val segmentBearing=(Math.toDegrees(kotlin.math.atan2(dy,dx))+360.0)%360.0
    bestDifference=angularDifference(travelBearing,segmentBearing)
   }
  }
  return if(bestDistance<=45.0*45.0)bestDifference else null
 }
 private fun angularDifference(a:Double,b:Double):Double=kotlin.math.abs(((a-b+540.0)%360.0)-180.0)
 fun setRouteAhead(points:List<Point>,position:LatLng,matchedSegmentIndex:Int?=null){
  if(points.size<2||routeGeometry.size<2)return
  val requested=(matchedSegmentIndex?:routeAheadSegment).coerceIn(0,routeGeometry.lastIndex-1)
  // Route progress only moves forward; GPS jitter must not restore the travelled section.
  if(requested<routeAheadSegment)return
  routeAheadSegment=requested
  val remaining=ArrayList<Point>(routeGeometry.size-routeAheadSegment)
  remaining.add(Point.fromLngLat(position.longitude,position.latitude))
  for(i in (routeAheadSegment+1)..routeGeometry.lastIndex){
   val next=routeGeometry[i]
   val last=remaining.last()
   val gap=FloatArray(1)
   android.location.Location.distanceBetween(last.latitude(),last.longitude(),next.latitude(),next.longitude(),gap)
   if(gap[0]>0.5f)remaining.add(next)
  }
  routeDisplayGeometry=remaining
  map?.getStyle{style->
   val source=style.getSourceAs<GeoJsonSource>("route-source")
   if(remaining.size>=2)source?.setGeoJson(LineString.fromLngLats(remaining))
   else source?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))
  }
  lastRouteAheadAt=android.os.SystemClock.elapsedRealtime()
  lastRouteAheadPosition=position
  trimAlternativeRoutes(position)
 }

 private fun trimAlternativeRoutes(position:LatLng){
  if(!alternativeRoutesVisible||alternativeRoutePoints.isEmpty())return
  val latScale=111320.0;val lonScale=latScale*kotlin.math.cos(Math.toRadians(position.latitude))
  map?.getStyle{style->
   val ids=listOf("route-alt-source-1","route-alt-source-2")
   for(routeIndex in alternativeRoutePoints.indices){
    val points=alternativeRoutePoints[routeIndex]
    if(points.size<2)continue
    val from=(alternativeRouteSegments.getOrNull(routeIndex)?:0).coerceAtLeast(0)
    val to=((alternativeRouteSegments.getOrNull(routeIndex)?:0)+240).coerceAtMost(points.lastIndex-1)
    var bestDistance=Double.MAX_VALUE;var bestIndex=from;var bestPoint:Point?=null
    for(i in from..to){
     val a=points[i];val b=points[i+1]
     val ax=(a.latitude()-position.latitude)*latScale;val ay=(a.longitude()-position.longitude)*lonScale
     val bx=(b.latitude()-position.latitude)*latScale;val by=(b.longitude()-position.longitude)*lonScale
     val dx=bx-ax;val dy=by-ay;val length=dx*dx+dy*dy
     if(length<0.001)continue
     val t=(-(ax*dx+ay*dy)/length).coerceIn(0.0,1.0)
     val px=ax+t*dx;val py=ay+t*dy;val distance=px*px+py*py
     if(distance<bestDistance){bestDistance=distance;bestIndex=i;bestPoint=Point.fromLngLat(a.longitude()+(b.longitude()-a.longitude())*t,a.latitude()+(b.latitude()-a.latitude())*t)}
    }
    val start=bestPoint?:continue
    alternativeRouteSegments[routeIndex]=bestIndex
    val remaining=ArrayList<Point>(points.size-bestIndex);remaining.add(start)
    for(i in (bestIndex+1)..points.lastIndex)remaining.add(points[i])
    val sourceId=ids.getOrNull(routeIndex)?:continue
    val source=style.getSourceAs<GeoJsonSource>(sourceId)
     source?.setGeoJson(alternativeRouteFeatureCollection(remaining,routeGeometry))
   }
  }
 }
 // Sample each alternative segment to catch crossings of the 50m exclusion band.
 private fun alternativeRouteFeatureCollection(points:List<Point>?,primary:List<Point>):FeatureCollection{
  if(points==null||points.size<2||primary.size<2)return FeatureCollection.fromFeatures(emptyArray())
  val fragments=ArrayList<List<Point>>()
  var current=ArrayList<Point>()
  fun flush(){
   if(current.size>=2&&polylineLengthMeters(current)>=35.0)fragments.add(current)
   current=ArrayList()
  }
  for(i in 0 until points.lastIndex){
   val a=points[i];val b=points[i+1]
   val latScale=111320.0
   val lonScale=latScale*kotlin.math.cos(Math.toRadians((a.latitude()+b.latitude())/2.0))
   val segmentLength=kotlin.math.hypot((b.latitude()-a.latitude())*latScale,(b.longitude()-a.longitude())*lonScale)
   val steps=kotlin.math.ceil(segmentLength/10.0).toInt().coerceAtLeast(1)
   for(step in 0..steps){
    if(i>0&&step==0)continue
    val t=step.toDouble()/steps
    val point=Point.fromLngLat(a.longitude()+(b.longitude()-a.longitude())*t,a.latitude()+(b.latitude()-a.latitude())*t)
    if(distanceToRouteMeters(point,primary)>=50.0){if(current.isEmpty()||current.last()!=point)current.add(point)}else flush()
   }
  }
  flush()
  return FeatureCollection.fromFeatures(fragments.map{Feature.fromGeometry(LineString.fromLngLats(it))})
 }
 private fun distanceToRouteMeters(point:Point,route:List<Point>):Double{
  val latScale=111320.0
  val lonScale=latScale*kotlin.math.cos(Math.toRadians(point.latitude()))
  var best=Double.MAX_VALUE
  for(i in 0 until route.lastIndex){
   val a=route[i];val b=route[i+1]
   val ax=(a.latitude()-point.latitude())*latScale
   val ay=(a.longitude()-point.longitude())*lonScale
   val bx=(b.latitude()-point.latitude())*latScale
   val by=(b.longitude()-point.longitude())*lonScale
   val dx=bx-ax;val dy=by-ay;val length=dx*dx+dy*dy
   if(length<0.001)continue
   val t=(-(ax*dx+ay*dy)/length).coerceIn(0.0,1.0)
   best=minOf(best,kotlin.math.hypot(ax+t*dx,ay+t*dy))
  }
  return best
 }
 private fun polylineLengthMeters(points:List<Point>):Double{
  var total=0.0
  for(i in 0 until points.lastIndex){
   val a=points[i];val b=points[i+1]
   val latScale=111320.0
   val lonScale=latScale*kotlin.math.cos(Math.toRadians((a.latitude()+b.latitude())/2.0))
   total+=kotlin.math.hypot((b.latitude()-a.latitude())*latScale,(b.longitude()-a.longitude())*lonScale)
  }
  return total
 }
 private fun setRouteWithoutReset(points:List<Point>){
  routeGeometry=points.toList()
  routeDisplayGeometry=routeGeometry
  routeAheadSegment=0
  map?.getStyle{s->s.getSourceAs<GeoJsonSource>("route-source")?.setGeoJson(LineString.fromLngLats(routeDisplayGeometry))}
 }
 fun setDestination(p:LatLng?){
  destinationPosition=p
  map?.getStyle{s->val src=s.getSourceAs<GeoJsonSource>("destination-source");if(p==null)src?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))else src?.setGeoJson(Feature.fromGeometry(Point.fromLngLat(p.longitude,p.latitude)))}
 }
 fun setDestinationConnector(roadPoint:LatLng?,destination:LatLng?){
  destinationRoadPosition=roadPoint
  destinationPosition=destination
  map?.getStyle{s->
   val src=s.getSourceAs<GeoJsonSource>("destination-connector-source")
   if(roadPoint!=null&&destination!=null)src?.setGeoJson(LineString.fromLngLats(listOf(
    Point.fromLngLat(roadPoint.longitude,roadPoint.latitude),
    Point.fromLngLat(destination.longitude,destination.latitude)
   ))) else src?.setGeoJson(FeatureCollection.fromFeatures(emptyArray()))
  }
 }
 fun cameraTo(p:LatLng,zoom:Double=14.5,bearing:Double=0.0){map?.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(p).zoom(zoom).tilt(0.0).bearing(bearing).build()),650)}
 fun adjustZoom(delta:Double){
  val m=map?:return
  val now=android.os.SystemClock.elapsedRealtime()
  val camera=m.cameraPosition
  val nextZoom=(camera.zoom+delta).coerceIn(12.0,20.0)
  manualZoomOffset=(nextZoom-zoomForSpeed(lastFollowSpeedKmh)).coerceIn(-3.0,3.0)
  manualCameraHoldUntil=now+900L
  m.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(camera.target).zoom(nextZoom).tilt(camera.tilt).bearing(camera.bearing).build()),280)
 }
 private fun zoomForSpeed(speedKmh:Double):Double{
  val speed=speedKmh.coerceAtLeast(0.0)
  return when{
   speed<=20.0->17.8
   speed>=60.0->15.7
   else->17.8-(speed-20.0)*(2.1/40.0)
  }
 }
 fun resetStableHeading(heading:Double?){
  if(heading==null||!heading.isFinite())return
  stableMapHeading=((heading%360.0)+360.0)%360.0
  headingUnlockStartedAt=0L
  lastFollowBearing=Double.NaN
 }
 fun stableHeading(candidate:Double?,speedKmh:Double):Double{
   val now=android.os.SystemClock.elapsedRealtime()
   if(stableMapHeading==null)stableMapHeading=map?.cameraPosition?.bearing?:0.0
   if(speedKmh<10.0){
    headingUnlockStartedAt=0L
    return stableMapHeading!!
   }
   if(speedKmh>12.0&&candidate!=null&&candidate.isFinite()){
    if(headingUnlockStartedAt==0L)headingUnlockStartedAt=now
    if(now-headingUnlockStartedAt>=3000L){
     val current=stableMapHeading!!
     val delta=((candidate-current+540.0)%360.0)-180.0
     stableMapHeading=(current+delta.coerceIn(-12.0,12.0)*0.22+360.0)%360.0
    }
   }else if(speedKmh<=12.0){
    headingUnlockStartedAt=0L
   }
   return stableMapHeading!!
  }
  fun follow(p:LatLng,bearing:Double,speedKmh:Double=0.0){
  val now=android.os.SystemClock.elapsedRealtime()
  lastFollowSpeedKmh=speedKmh
   val cameraBearing=stableHeading(bearing,speedKmh)
  if(mapTouchActive||now<manualCameraHoldUntil)return
  val previous=lastFollowPosition
  val camera=map?.cameraPosition
  val currentZoom=camera?.zoom?:17.8
  val targetZoom=(zoomForSpeed(speedKmh)+manualZoomOffset).coerceIn(14.5,19.0)
  if(previous!=null&&now-lastFollowAt<180L){
   val moved=FloatArray(1);android.location.Location.distanceBetween(previous.latitude,previous.longitude,p.latitude,p.longitude,moved)
   val bearingChange=if(lastFollowBearing.isFinite())kotlin.math.abs(((cameraBearing-lastFollowBearing+540.0)%360.0)-180.0)else 360.0
   if(moved[0]<1.0f&&bearingChange<1.5&&kotlin.math.abs(currentZoom-targetZoom)<0.12)return
  }
  lastFollowAt=now;lastFollowPosition=p;lastFollowBearing=cameraBearing
  map?.easeCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(p).zoom(targetZoom).tilt(50.0).bearing(cameraBearing).build()),220)
 }
 fun loadLogo(image:ImageView){scope.launch(Dispatchers.IO){try{
  val bytes=http.newCall(Request.Builder().url("https://www.maptoolkit.org/assets/maptoolkit-attribution.png").header("User-Agent","BAKE-Navigator/1.0").build()).execute().use{if(!it.isSuccessful)return@launch;it.body?.bytes()?:return@launch}
  val bitmap=android.graphics.BitmapFactory.decodeByteArray(bytes,0,bytes.size)?:return@launch
  withContext(Dispatchers.Main){image.setImageBitmap(bitmap)}
 }catch(_:Exception){}}}
 private fun addLayers(s:Style){
  s.addSource(GeoJsonSource("route-alt-source-1"));s.addSource(GeoJsonSource("route-alt-source-2"))
  s.addLayer(LineLayer("route-alt-layer-1","route-alt-source-1").withProperties(lineColor(Color.parseColor("#64B5F6")),lineWidth(5f),lineOpacity(0.95f),lineCap(Property.LINE_CAP_ROUND),lineJoin(Property.LINE_JOIN_ROUND)))
  s.addLayer(LineLayer("route-alt-layer-2","route-alt-source-2").withProperties(lineColor(Color.parseColor("#8E44AD")),lineWidth(5f),lineOpacity(0.95f),lineCap(Property.LINE_CAP_ROUND),lineJoin(Property.LINE_JOIN_ROUND)))
  s.addSource(GeoJsonSource("route-source"));s.addLayer(LineLayer("route-layer","route-source").withProperties(lineColor(Color.parseColor("#2EAD55")),lineWidth(16f),lineCap(Property.LINE_CAP_ROUND),lineJoin(Property.LINE_JOIN_ROUND)))
  s.addSource(GeoJsonSource("destination-connector-source"))
  s.addLayer(LineLayer("destination-connector-layer","destination-connector-source").withProperties(
   lineColor(Color.parseColor("#CBD5E1")),lineWidth(2.5f),lineOpacity(0.95f),lineDasharray(arrayOf(2f,2f)),lineCap(Property.LINE_CAP_ROUND)
  ))
  s.addSource(GeoJsonSource("destination-source"));s.addLayer(CircleLayer("destination-layer","destination-source").withProperties(circleColor(Color.parseColor("#E53935")),circleRadius(9f),circleStrokeColor(Color.WHITE),circleStrokeWidth(2.5f)))
  s.addSource(GeoJsonSource("gps-position-source"))
  val arrow=Bitmap.createBitmap(96,96,Bitmap.Config.ARGB_8888)
  val canvas=Canvas(arrow)
  val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply{color=Color.parseColor("#1769D2");style=Paint.Style.FILL}
  val outline=Paint(Paint.ANTI_ALIAS_FLAG).apply{color=Color.WHITE;style=Paint.Style.STROKE;strokeWidth=7f}
  val arrowPath=Path().apply{moveTo(48f,8f);lineTo(84f,80f);lineTo(48f,62f);lineTo(12f,80f);close()}
  canvas.drawPath(arrowPath,outline);canvas.drawPath(arrowPath,paint)
  s.addImage("bake-gps-direction",arrow)
  s.addLayer(SymbolLayer("gps-position-layer","gps-position-source").withProperties(
   iconImage("bake-gps-direction"),iconSize(1.8f),iconRotate(Expression.get("bearing")),
   iconAnchor(Property.ICON_ANCHOR_CENTER),iconOffset(arrayOf(0f,0f)),
   iconRotationAlignment(Property.ICON_ROTATION_ALIGNMENT_MAP),iconAllowOverlap(true),iconIgnorePlacement(true)
  ))
  s.addSource(GeoJsonSource("sim-marker-source"));s.addLayer(CircleLayer("sim-marker-layer","sim-marker-source").withProperties(circleColor(Color.parseColor("#FF9800")),circleRadius(8f),circleStrokeColor(Color.WHITE),circleStrokeWidth(2.5f)))
  s.addSource(GeoJsonSource("osm-parking-source"));s.addSource(GeoJsonSource("osm-signals-source"))
  val p=CircleLayer("osm-parking-circles","osm-parking-source").withProperties(circleColor(Color.parseColor("#1565C0")),circleRadius(7f),circleStrokeColor(Color.WHITE),circleStrokeWidth(1.5f));p.setMinZoom(14f);s.addLayer(p)
  val pt=SymbolLayer("osm-parking-labels","osm-parking-source").withProperties(textField("P"),textSize(10f),textColor(Color.WHITE),textIgnorePlacement(true),textAllowOverlap(true));pt.setMinZoom(14f);s.addLayer(pt)
  val l=CircleLayer("osm-signal-circles","osm-signals-source").withProperties(circleColor(Color.parseColor("#D32F2F")),circleRadius(6f),circleStrokeColor(Color.WHITE),circleStrokeWidth(1.5f));l.setMinZoom(14f);s.addLayer(l)
  val lt=SymbolLayer("osm-signal-labels","osm-signals-source").withProperties(textField("●"),textSize(10f),textColor(Color.WHITE),textIgnorePlacement(true),textAllowOverlap(true));lt.setMinZoom(14f);s.addLayer(lt)
 }
 private fun loadOsmFeaturesIfNeeded(){
  val m=map?:return;if(m.cameraPosition.zoom<13.0||System.currentTimeMillis()-lastPoiLoad<60_000L)return
  val b=m.projection.visibleRegion.latLngBounds;val south=b.latitudeSouth;val west=b.longitudeWest;val north=b.latitudeNorth;val east=b.longitudeEast;lastPoiLoad=System.currentTimeMillis()
  scope.launch(Dispatchers.IO){try{
   val q="[out:json][timeout:20];(node[\"amenity\"=\"parking\"]($south,$west,$north,$east);way[\"amenity\"=\"parking\"]($south,$west,$north,$east);node[\"highway\"=\"traffic_signals\"]($south,$west,$north,$east););out center;"
   val body="data="+URLEncoder.encode(q,"UTF-8")
   http.newCall(Request.Builder().url("https://overpass-api.de/api/interpreter").post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType())).header("User-Agent","BAKE-Navigator/1.0").build()).execute().use{r->
    if(!r.isSuccessful)error("Overpass HTTP ${r.code}")
    val arr=JSONObject(r.body?.string()?:"{}").optJSONArray("elements")?:return@use
    val parking=ArrayList<Feature>();val lights=ArrayList<Feature>()
    for(i in 0 until arr.length()){val item=arr.optJSONObject(i)?:continue;val tags=item.optJSONObject("tags")?:JSONObject();val c=item.optJSONObject("center")
     val lat=if(item.has("lat"))item.optDouble("lat")else c?.optDouble("lat")?:continue
     val lon=if(item.has("lon"))item.optDouble("lon")else c?.optDouble("lon")?:continue
     val f=Feature.fromGeometry(Point.fromLngLat(lon,lat));if(tags.optString("amenity")=="parking")parking.add(f);if(tags.optString("highway")=="traffic_signals")lights.add(f)
    }
    withContext(Dispatchers.Main){map?.getStyle{s->s.getSourceAs<GeoJsonSource>("osm-parking-source")?.setGeoJson(FeatureCollection.fromFeatures(parking));s.getSourceAs<GeoJsonSource>("osm-signals-source")?.setGeoJson(FeatureCollection.fromFeatures(lights))}}
   }
  }catch(_:Exception){}}
 }
}