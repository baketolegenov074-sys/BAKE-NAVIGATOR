package kz.bake.navigator

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.Location
import android.os.Bundle
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapView
import org.maplibre.geojson.Point
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
 private val themeRefreshHandler=android.os.Handler(android.os.Looper.getMainLooper())
 private val themeRefreshTask=object:Runnable{
  override fun run(){
   if(isFinishing)return
   val night=MapEngineManager.isNightMode(this@MainActivity)
   if(::mapEngine.isInitialized)mapEngine.setNightMode(night)
   if(::mapView.isInitialized)updateMapAttribution(night)
   themeRefreshHandler.postDelayed(this,60_000L)
  }
 }
 private lateinit var mapView:MapView
 private lateinit var searchInput:EditText
 private lateinit var searchPanel:LinearLayout
 private lateinit var showSearchButton:Button
 private lateinit var suggestions:ListView
 private lateinit var routeCard:LinearLayout
 private lateinit var routeInfo:TextView
 private lateinit var goButton:Button
 private lateinit var debugText:TextView
 private lateinit var speedText:TextView
 private lateinit var speedLimitText:TextView
 private lateinit var routeOptionsView:LinearLayout
 private lateinit var voiceLanguageButton:Button
 private lateinit var mapActionStack:LinearLayout
 private lateinit var maneuverBanner:LinearLayout
 private lateinit var maneuverArrow:TextView
 private lateinit var maneuverDistance:TextView
 private lateinit var maneuverStreet:TextView
 private lateinit var mapEngine:MapEngineManager
 private lateinit var locationManager:IndependentGpsEngine
 private lateinit var routeSimulation:RouteSimulationManager
 private lateinit var voice:NavigationVoiceHelper
 private val routes=RouteAndSearchManager()
 private lateinit var offlineRouter:CompactGraphRouter
 private val graphPicker=registerForActivityResult(ActivityResultContracts.OpenDocument()){ uri->
  if(uri!=null){
   lifecycleScope.launch{
    setStatus("Копируем граф Казахстана…")
    try{
     withContext(Dispatchers.IO){offlineRouter.open(uri)}
     setStatus("Локальный граф загружен: офлайн-маршрут доступен")
     continuePendingRouteAfterGraphLoad()
     Toast.makeText(this@MainActivity,"Граф Казахстана подключён",Toast.LENGTH_LONG).show()
    }catch(e:Exception){
     setStatus("Ошибка графа: ${e.message?: "не удалось загрузить"}")
     Toast.makeText(this@MainActivity,lastStatus,Toast.LENGTH_LONG).show()
    }
   }
  }
 }
 private val roadSnapEngine=RoadSnapEngine()
 private val routeMagnet=RouteMagnet()
 private val navigationLinearInterpolator=LinearInterpolator()
 private var navigationVisualProgressMeters=0.0
 private var navigationCorrectionMeters=0.0
 private var navigationCorrectionElapsedMs=0.0
 private var navigationSpeedMps=0.0
 private var navigationLastTickAt=0L
 private var navigationLastLocation:Location?=null
 private val navigationMotionHandler=android.os.Handler(android.os.Looper.getMainLooper())
 private val navigationMotionTicker=object:Runnable{
  override fun run(){
   if(!navigating||navigationSpeedMps<=2.7777778||routePoints.size<2)return
   val now=android.os.SystemClock.elapsedRealtime()
   val previous=navigationLastTickAt.takeIf{it>0L}?:now
   val dt=((now-previous).coerceIn(0L,80L))/1000.0
   navigationLastTickAt=now
   navigationVisualProgressMeters+=navigationSpeedMps*dt
   if(kotlin.math.abs(navigationCorrectionMeters)>0.01){
    val previousFraction=(navigationCorrectionElapsedMs/360.0).coerceIn(0.0,1.0)
    navigationCorrectionElapsedMs=(navigationCorrectionElapsedMs+dt*1000.0).coerceAtMost(360.0)
    val nextFraction=navigationLinearInterpolator.getInterpolation((navigationCorrectionElapsedMs/360.0).toFloat()).toDouble()
    val correction=navigationCorrectionMeters*(nextFraction-previousFraction)
    navigationVisualProgressMeters+=correction
   }
   val frame=pointAtRouteProgress(navigationVisualProgressMeters)
   if(frame!=null){
    val (position,bearing,segment)=frame
    navigationLastLocation?.let{mapEngine.updateRealLocation(it,position,bearing,snapImmediately=true)}
    mapEngine.follow(position,bearing,navigationSpeedMps*3.6)
    mapEngine.setRouteAhead(routePoints,position,segment)
   }
   navigationMotionHandler.postDelayed(this,16L)
  }
 }
 private var lastRoadRefreshRequestedAt=0L
 private var roadRefreshJob:Job?=null
 private var alternatives:List<RouteAndSearchManager.RouteResult> = emptyList()
 private var activeSteps:List<RouteAndSearchManager.NavigationStep> = emptyList()
 private var activeRouteSpeedPoints:List<Point> = emptyList()
 private var activeRouteSegmentSpeedsKmh:List<Int> = emptyList()
 private var selectedRouteIndex=0
 private var nextStepIndex=0
 private var announcedManeuverIndex=-1
 private var arrivalApproachAnnounced=false
 private var offRouteFixes=0
 private var rerouteCooldownActive=false
 private var rerouteCooldownDistanceMeters=0.0
 private var rerouteCooldownMovingMs=0L
 private var rerouteCooldownLastMovingAt=0L
 private var rerouteCooldownLastPoint:LatLng?=null
 private var lastAlternativeRefreshAt=0L
 private var alternativeRefreshJob:Job?=null
 private var destination:LatLng?=null
 private var voiceLanguage="kk"
 private var speedLimitKmh:Int=60
 private var lastSpeedLimitLookupAt=0L
 private var lastOverspeedAnnouncementAt=0L
 private var current=LatLng(42.3417,69.5901)
 private var realGpsLatLng:LatLng?=null
 private var hasCenteredOnGpsFix=false
 private var currentLocation:Location?=null
 private var pendingDestination:LatLng?=null
 private var pendingDestinationRoadName:String?=null
 private var destinationRoadName:String?=null
 private var routePoints:List<Point> = emptyList()
 private var routePreviewBearing:Double?=null
 private var navigating=false
 private var loadingRoute=false
 private var routingJob:Job?=null
 private var routeRequestId:Long=0L
 private var searchJob:Job?=null
 private var lastStatus="Загрузка карты"
 private var gpsReceiverRegistered=false
 private val gpsReceiver=object:BroadcastReceiver(){
  override fun onReceive(context:Context?,intent:Intent?){
   if(intent?.action==GpsTrackingService.ACTION_ERROR){
    setStatus("GPS: ${intent.getStringExtra(GpsTrackingService.EXTRA_MESSAGE)?:"ошибка"}")
    return
   }
   if(intent?.action!=GpsTrackingService.ACTION_LOCATION)return
   val loc=Location("gps").apply{
    latitude=intent.getDoubleExtra(GpsTrackingService.EXTRA_LATITUDE,0.0)
    longitude=intent.getDoubleExtra(GpsTrackingService.EXTRA_LONGITUDE,0.0)
    accuracy=intent.getFloatExtra(GpsTrackingService.EXTRA_ACCURACY,60f)
    time=System.currentTimeMillis()
    elapsedRealtimeNanos=android.os.SystemClock.elapsedRealtimeNanos()
    if(intent.getBooleanExtra(GpsTrackingService.EXTRA_HAS_SPEED,false))
     speed=intent.getFloatExtra(GpsTrackingService.EXTRA_SPEED,0f)
    if(intent.getBooleanExtra(GpsTrackingService.EXTRA_HAS_BEARING,false))
     bearing=intent.getFloatExtra(GpsTrackingService.EXTRA_BEARING,0f)
   }
   processGpsFix(loc,LatLng(loc.latitude,loc.longitude))
  }
 }

 private val permissionLauncher=registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()){ result ->
  if(result[Manifest.permission.ACCESS_FINE_LOCATION]==true||result[Manifest.permission.ACCESS_COARSE_LOCATION]==true) startGps()
  else setStatus("Разрешение GPS не предоставлено")
 }


 override fun onCreate(savedInstanceState:Bundle?){
  super.onCreate(savedInstanceState)
  WindowCompat.setDecorFitsSystemWindows(window,true)
  window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
  MapEngineManager.initializeSdk(this)
  setContentView(R.layout.activity_main)
  mapView=findViewById(R.id.mapView);searchInput=findViewById(R.id.searchInput);suggestions=findViewById(R.id.suggestions)
  searchPanel=findViewById(R.id.searchPanel);showSearchButton=findViewById(R.id.btnShowSearch)
  routeCard=findViewById(R.id.routeCard);routeInfo=findViewById(R.id.routeInfo);goButton=findViewById(R.id.btnGo);debugText=findViewById(R.id.tvDebug)
  speedText=findViewById(R.id.tvSpeed);speedLimitText=findViewById(R.id.tvSpeedLimit);routeOptionsView=findViewById(R.id.routeOptions);voiceLanguageButton=findViewById(R.id.btnVoiceLanguage);mapActionStack=findViewById(R.id.mapActionStack);maneuverBanner=findViewById(R.id.maneuverBanner);maneuverArrow=findViewById(R.id.maneuverArrow);maneuverDistance=findViewById(R.id.maneuverDistance);maneuverStreet=findViewById(R.id.maneuverStreet)
  styleSpeedIndicators()
  listOf(R.id.btnMenu,R.id.btnSearchClear,R.id.btnMyLocation,R.id.btnVoiceLanguage).forEach{id->
    findViewById<Button>(id).apply{backgroundTintList=null;background=ContextCompat.getDrawable(this@MainActivity,R.drawable.bg_round_map_button);setTextColor(Color.rgb(35,35,35))}
   }
   listOf(R.id.btnZoomIn,R.id.btnZoomOut).forEach{id->
    findViewById<Button>(id).apply{backgroundTintList=null;background=android.graphics.drawable.ColorDrawable(Color.TRANSPARENT);setTextColor(Color.rgb(35,35,35))}
   }
   mapView.onCreate(savedInstanceState)
  offlineRouter=CompactGraphRouter(this)
  mapEngine=MapEngineManager(this,lifecycleScope);locationManager=IndependentGpsEngine(this);routeSimulation=RouteSimulationManager(lifecycleScope);voice=NavigationVoiceHelper(this)
  voiceLanguage=getSharedPreferences("bake_navigator_voice",MODE_PRIVATE).getString("language","kk")?: "kk"
  if(!voice.setLanguage(voiceLanguage)){voiceLanguage="kk";voice.setLanguage("kk")}
  voiceLanguageButton.text=if(voiceLanguage=="kk")"ҚАЗ" else "РУС"
  searchPanel.visibility=View.VISIBLE;showSearchButton.visibility=View.GONE
  mapEngine.loadLogo(findViewById(R.id.maptoolkitLogo))
  findViewById<View>(R.id.maptoolkitLogo).setOnClickListener{openCredit("https://maptoolkit.com/copyright")}
  findViewById<View>(R.id.maptoolkitCredit).setOnClickListener{openCredit("https://maptoolkit.com/copyright")}
  findViewById<View>(R.id.osmCredit).setOnClickListener{openCredit("https://www.openstreetmap.org/copyright")}
  setupSearch();setupControls()
  mapEngine.initialize(mapView,{p->
    searchPanel.visibility=View.VISIBLE;showSearchButton.visibility=View.GONE;searchInput.setText("Определяем адрес…")
    lifecycleScope.launch{
     val address=withContext(Dispatchers.IO){routes.reverseGeocode(p.latitude,p.longitude)}
     val label=address.ifBlank{"Без названия · ${"%.5f".format(Locale.US,p.latitude)}, ${"%.5f".format(Locale.US,p.longitude)}"}
     searchInput.setText(label);hideKeyboard();searchInput.clearFocus();requestRoute(p,label)
    }
   },{index->if(index in alternatives.indices)applyRoute(index,navigating)},{checkLocationPermission();setStatus("Карта готова");loadLocalGraphIfAvailable()})
 }

 private fun loadLocalGraphIfAvailable(){
  lifecycleScope.launch{
   val target=File(filesDir,"kazakhstan.bri")
   val temporary=File(filesDir,"kazakhstan.bri.part")
   val graphReady=withContext(Dispatchers.IO){
    if(temporary.exists())temporary.delete()
    if(!target.isFile||target.length()<=0L)false
    else try{
     offlineRouter.openBundledFile(target)
     true
    }catch(_:Exception){
     offlineRouter.close()
     false
    }
   }
   if(graphReady){
    setStatus("Локальный граф Казахстана подключён")
    continuePendingRouteAfterGraphLoad()
   }else{
    setStatus("Граф дорог не загружен. Нажмите Меню → ЗАГРУЗИТЬ ГРАФ")
   }
  }
 }

 private fun continuePendingRouteAfterGraphLoad(){
  if(!offlineRouter.isReady()||currentLocation==null)return
  val pending=pendingDestination?:return
  val roadName=pendingDestinationRoadName
  pendingDestination=null
  pendingDestinationRoadName=null
  requestRoute(pending,roadName)
 }
 private fun openCredit(url:String){startActivity(Intent(Intent.ACTION_VIEW,android.net.Uri.parse(url)))}

 private fun setupSearch(){
  showSearchButton.setOnClickListener{searchPanel.visibility=View.VISIBLE;showSearchButton.visibility=View.GONE;searchInput.requestFocus()}
  searchInput.setOnEditorActionListener{_,_,_->hideKeyboard();true}
  searchInput.addTextChangedListener(object:android.text.TextWatcher{
   override fun beforeTextChanged(s:CharSequence?,start:Int,count:Int,after:Int)=Unit
   override fun onTextChanged(s:CharSequence?,start:Int,before:Int,count:Int){
    val q=s?.toString()?.trim().orEmpty();searchJob?.cancel()
    if(q.length<3){suggestions.visibility=View.GONE;return}
    searchJob=lifecycleScope.launch{delay(300);val found=withContext(Dispatchers.IO){routes.search(q)};if(searchInput.text.toString().trim()==q)showSuggestions(found)}
   }
   override fun afterTextChanged(s:android.text.Editable?)=Unit
  })
  findViewById<Button>(R.id.btnSearchClear).apply{contentDescription="Очистить поиск";setOnClickListener{searchInput.text.clear();suggestions.visibility=View.GONE}}
  suggestions.setOnItemClickListener{_,_,index,_->
   val place=suggestions.adapter.getItem(index) as RouteAndSearchManager.Place
   suggestions.visibility=View.GONE;hideKeyboard();searchInput.setText(place.label);searchInput.clearFocus();requestRoute(LatLng(place.lat,place.lon),place.label)
  }
 }
 private fun showSuggestions(items:List<RouteAndSearchManager.Place>){
  if(items.isEmpty()){suggestions.visibility=View.GONE;return}
  suggestions.adapter=object:ArrayAdapter<RouteAndSearchManager.Place>(this,android.R.layout.simple_list_item_1,items){
   override fun getView(position:Int,convertView:View?,parent:android.view.ViewGroup):View{
    val v=super.getView(position,convertView,parent) as TextView;v.text=getItem(position)?.label;v.setTextColor(Color.BLACK);v.textSize=14f;v.setPadding(20,16,20,16);v.maxLines=2;return v
   }
  };suggestions.visibility=View.VISIBLE
 }

 private fun setupControls(){
  findViewById<Button>(R.id.btnMenu).setOnClickListener{button->
   val menu=android.widget.PopupMenu(this,button)
   menu.menu.add(0,1,0,"АДМИН")
   menu.menu.add(0,2,1,"ЗАГРУЗИТЬ ГРАФ")
   menu.setOnMenuItemClickListener{item->
    when(item.itemId){
     1->{startActivity(Intent(this,AdminActivity::class.java));true}
     2->{graphPicker.launch(arrayOf("application/octet-stream","application/x-binary","*/*"));true}
     else->false
    }
   }
   menu.show()
  }
  findViewById<Button>(R.id.btnZoomIn).setOnClickListener{mapEngine.adjustZoom(1.0)}
  findViewById<Button>(R.id.btnZoomOut).setOnClickListener{mapEngine.adjustZoom(-1.0)}
  findViewById<Button>(R.id.btnMyLocation).setOnClickListener{
   val position=realGpsLatLng
   if(position!=null){voice.speakEvent(47,"Показываю ваше местоположение");mapEngine.cameraTo(position,if(navigating)17.0 else 16.0)}
   else{voice.speakEvent(43,"Ожидаем актуальную позицию GPS");setStatus("Ожидаем актуальную позицию GPS…")}
  }
  goButton.setOnClickListener{if(!loadingRoute&&routePoints.isNotEmpty()){if(navigating){voice.speakEvent(86,"Навигация остановлена");stopNavigation()}else{voice.speakEvent(2,"Навигация началась");startNavigation()}}}
  findViewById<Button>(R.id.btnReset).setOnClickListener{resetRoute()}
  voiceLanguageButton.setOnClickListener{
   val next=if(voiceLanguage=="kk")"ru" else "kk"
   if(next=="kk"){
    // Kazakh navigation uses bundled WAV assets and never depends on Android system TTS.
    voice.setLanguage("kk")
    voiceLanguage="kk"
    getSharedPreferences("bake_navigator_voice",MODE_PRIVATE).edit().putString("language","kk").apply()
    voiceLanguageButton.text="ҚАЗ"
    voice.speakClip(6)
    setStatus("Голос: казахский")
   }else if(voice.setLanguage("ru")){
    voiceLanguage="ru"
    getSharedPreferences("bake_navigator_voice",MODE_PRIVATE).edit().putString("language","ru").apply()
    voiceLanguageButton.text="РУС"
    voice.speak("Голосовой режим: русский")
    setStatus("Голос: русский")
   }else{
    Toast.makeText(this,"Русский голос недоступен. Выбран казахский голос из WAV-файлов.",Toast.LENGTH_LONG).show()
   }
  }
  findViewById<Button>(R.id.btnSimulate).setOnClickListener{
   if(routePoints.isEmpty()){Toast.makeText(this,"Сначала выберите адрес или удерживайте карту",Toast.LENGTH_LONG).show()}
   else if(navigating){voice.speakEvent(86,"Тест-драйв остановлен");stopNavigation()}else{voice.speakEvent(3,"Тест-драйв начался");startNavigation();startSimulation()}
  }
 }

 private fun requestRoute(end:LatLng,roadName:String?=null){
  routingJob?.cancel()
  alternativeRefreshJob?.cancel();alternativeRefreshJob=null
  routingJob=null
  loadingRoute=false
  val currentId=++routeRequestId
  suggestions.visibility=View.GONE;hideKeyboard();searchInput.clearFocus()
  destination=end;destinationRoadName=roadName;mapEngine.setDestination(end)
  if(currentLocation==null){pendingDestination=end;pendingDestinationRoadName=roadName;setStatus("Ждём GPS для построения маршрута…");return}
  pendingDestination=null;pendingDestinationRoadName=null;loadingRoute=true;setStatus("Ищем варианты маршрута…")
  routingJob=lifecycleScope.launch{
   try{
    val routeStart=realGpsLatLng?:current
    val found=withContext(Dispatchers.IO){buildRoutesWithOfflineFirst(routeStart,end,roadName)}
    if(currentId!=routeRequestId)return@launch
    if(found.isEmpty())error("Маршрут не найден")
    alternatives=found;selectedRouteIndex=0;applyRoute(0,false)
    voice.speakEvent(38,"Маршрут построен")
    searchPanel.visibility=View.GONE;showSearchButton.visibility=View.VISIBLE
    setStatus("BAKE ROUTER: локальный маршрут построен")
   }catch(e:CancellationException){throw e}
   catch(e:Exception){if(currentId==routeRequestId){setStatus("Ошибка маршрута: ${e.message?:"нет ответа"}");Toast.makeText(this@MainActivity,lastStatus,Toast.LENGTH_LONG).show()}}
   finally{if(currentId==routeRequestId){loadingRoute=false;routingJob=null}}
  }
 }
 private suspend fun buildRoutesWithOfflineFirst(start:LatLng,end:LatLng,endRoadName:String?=null):List<RouteAndSearchManager.RouteResult>{
   val routeJob=currentCoroutineContext()
  if(!offlineRouter.isReady())error("BAKE ROUTER: граф Казахстана не загружен. OSRM отключён.")
  val localRoutes=try{
   offlineRouter.calculateAlternatives(start.latitude,start.longitude,end.latitude,end.longitude,endRoadName){routeJob.ensureActive()}
  }catch(e:Exception){
   throw IllegalStateException("BAKE ROUTER не смог построить маршрут: ${e.message?: "ошибка локального графа"}. OSRM отключён.",e)
  }
  return localRoutes.map{local->
   val points=local.coordinates.map{Point.fromLngLat(it.second,it.first)}
   if(points.size<2)error("BAKE ROUTER: локальный маршрут слишком короткий. OSRM отключён.")
   val steps=ArrayList<RouteAndSearchManager.NavigationStep>()
   val first=local.coordinates.first()
   val last=local.coordinates.last()
   steps.add(RouteAndSearchManager.NavigationStep("Начинайте движение","Қозғалысты бастаңыз",first.first,first.second,0.0,"depart","", -1,local.roadNames.firstOrNull().orEmpty()))
   for(i in 1 until local.coordinates.size-1){
    val a=local.coordinates[i-1];val b=local.coordinates[i];val c=local.coordinates[i+1]
    val before=bearing(a.first,a.second,b.first,b.second)
    val after=bearing(b.first,b.second,c.first,c.second)
    val delta=(after-before+540.0)%360.0-180.0
    if(kotlin.math.abs(delta)>=38.0){
     val modifier=if(delta>0)"right" else "left"
     val ru=if(modifier=="right")"Поверните направо" else "Поверните налево"
     val kk=if(modifier=="right")"Оңға бұрылыңыз" else "Солға бұрылыңыз"
     steps.add(RouteAndSearchManager.NavigationStep(ru,kk,b.first,b.second,0.0,"turn",modifier,-1,offlineRouter.roadNameForEdge(local.edgeIndices.getOrNull(i)?:-1)))
    }
   }
   steps.add(RouteAndSearchManager.NavigationStep("Вы прибыли в пункт назначения","Межелі жерге жеттіңіз",last.first,last.second,0.0,"arrive","",-1))
   RouteAndSearchManager.RouteResult(points,local.distanceMeters.toDouble(),local.durationSeconds.toDouble(),steps,local.segmentSpeedsKmh)
  }
 }
 // The GPS arrow follows the first forward segment of the active route, never stale GPS heading.
 private fun forwardRouteBearing(points:List<Point>):Double?{
  if(points.size<2)return null
  val start=points.first()
  for(index in 1 until points.size){
   val next=points[index]
   val distance=FloatArray(1)
   Location.distanceBetween(start.latitude(),start.longitude(),next.latitude(),next.longitude(),distance)
   if(distance[0]>0.5f)return bearing(start.latitude(),start.longitude(),next.latitude(),next.longitude())
  }
  return null
 }
 private fun bearing(lat1:Double,lon1:Double,lat2:Double,lon2:Double):Double{
  val p1=Math.toRadians(lat1);val p2=Math.toRadians(lat2);val dl=Math.toRadians(lon2-lon1)
  return (Math.toDegrees(kotlin.math.atan2(kotlin.math.sin(dl)*kotlin.math.cos(p2),kotlin.math.cos(p1)*kotlin.math.sin(p2)-kotlin.math.sin(p1)*kotlin.math.cos(p2)*kotlin.math.cos(dl)))+360.0)%360.0
 }
 private fun applyRoute(index:Int,keepNavigation:Boolean){
  val result=alternatives.getOrNull(index)?:return
  selectedRouteIndex=index
  mapEngine.setAlternativeRoutes(alternatives.map{it.points},index)
  activeRouteSpeedPoints=result.points
  activeRouteSegmentSpeedsKmh=result.segmentSpeedsKmh
  routePoints=if(keepNavigation)prependCurrentRoadPosition(result.points) else result.points
  activeSteps=result.steps
  val arrivalStep=result.steps.lastOrNull{it.maneuverType=="arrive"}
  val roadFinish=arrivalStep?.let{LatLng(it.latitude,it.longitude)}
  mapEngine.setDestinationConnector(roadFinish,destination)
  nextStepIndex=if(activeSteps.firstOrNull()?.maneuverType=="depart")1 else 0
  announcedManeuverIndex=-1;arrivalApproachAnnounced=false;offRouteFixes=0
  mapEngine.setRoute(routePoints)
  routeInfo.text=(destinationRoadName?.takeIf{it.isNotBlank()}?.let{"$it\n"}?:"")+String.format(Locale.getDefault(),"%.1f км  ·  %d мин",result.distanceMeters/1000.0,(result.durationSeconds/60.0).toInt().coerceAtLeast(1))
  renderRouteOptions()
  routeCard.visibility=View.VISIBLE
  updateMapActionStackPosition()
  if(!keepNavigation){navigating=false;routeSimulation.stopSimulation();restoreRealGpsPosition();routePreviewBearing=forwardRouteBearing(routePoints);val previewStart=routePoints.firstOrNull()?.let{LatLng(it.latitude(),it.longitude())}?:current;val previewBearing=routePreviewBearing?:0.0;currentLocation?.let{mapEngine.updateRealLocation(it,previewStart,previewBearing,snapImmediately=true)};mapEngine.cameraTo(previewStart,16.0,previewBearing);goButton.text="ПОЕХАЛИ";goButton.setBackgroundColor(Color.rgb(46,125,50))}
  else{navigating=true;goButton.text="ЗАВЕРШИТЬ";goButton.setBackgroundColor(Color.rgb(239,124,0))}
 }
 private fun prependCurrentRoadPosition(points:List<Point>):List<Point>{
  if(points.size<2)return points
  val live=realGpsLatLng?:currentLocation?.let{LatLng(it.latitude,it.longitude)}?:current
  val match=mapEngine.snapToRouteMatch(points,live,maxDistanceMeters=120.0)?:return points
  val remaining=ArrayList<Point>(points.size-match.segmentIndex)
  remaining.add(Point.fromLngLat(match.position.longitude,match.position.latitude))
  for(i in (match.segmentIndex+1)..points.lastIndex){
   val next=points[i];val last=remaining.last();val gap=FloatArray(1)
   Location.distanceBetween(last.latitude(),last.longitude(),next.latitude(),next.longitude(),gap)
   if(gap[0]>0.5f)remaining.add(next)
  }
  return if(remaining.size>=2)remaining else points
 }
 private fun renderRouteOptions(){
  routeOptionsView.removeAllViews()
  for(i in alternatives.indices){
   val item=alternatives[i]
   val button=Button(this)
   button.text=String.format(Locale.getDefault(),"Вариант %d\n%.1f км · %d мин",i+1,item.distanceMeters/1000.0,(item.durationSeconds/60.0).toInt().coerceAtLeast(1))
   button.isAllCaps=false;button.textSize=11f;button.minWidth=0;button.setPadding(12,4,12,4)
   button.setBackgroundColor(if(i==selectedRouteIndex)Color.rgb(25,118,210)else Color.LTGRAY)
   button.setTextColor(if(i==selectedRouteIndex)Color.WHITE else Color.DKGRAY)
   button.setOnClickListener{if(!loadingRoute&&i!=selectedRouteIndex){applyRoute(i,navigating)}}
   val params=LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,LinearLayout.LayoutParams.WRAP_CONTENT)
   params.marginEnd=8;routeOptionsView.addView(button,params)
  }
  routeOptionsView.visibility=if(alternatives.size>1)View.VISIBLE else View.GONE
 }
 private fun refreshDynamicAlternatives(point:LatLng){
  val end=destination?:return
  if(!navigating||loadingRoute||!offlineRouter.isReady()||alternativeRefreshJob?.isActive==true)return
  val now=System.currentTimeMillis()
  if(now-lastAlternativeRefreshAt<18_000L)return
  lastAlternativeRefreshAt=now
  alternativeRefreshJob=lifecycleScope.launch{
   try{
    val fresh=withContext(Dispatchers.IO){buildRoutesWithOfflineFirst(point,end,destinationRoadName)}
    if(navigating&&destination==end){
     // Route zero is the current best path from the live position; display only its detours.
     mapEngine.setAlternativeRoutes(fresh.map{it.points},0)
    }
   }catch(_:Exception){
    // Keep the last valid forward alternatives if a refresh has no graph path.
   }finally{
    alternativeRefreshJob=null
   }
  }
 }
 private fun maybeReroute(location:Location,point:LatLng){
  val end=destination?:return
  if(!navigating||loadingRoute||routePoints.size<2)return
  val now=System.currentTimeMillis()
  val speedKmh=if(location.hasSpeed())location.speed.toDouble()*3.6 else 0.0
  // Never reroute while stopped or crawling below 5 km/h.
  if(speedKmh<5.0){
   rerouteCooldownLastMovingAt=0L
   rerouteCooldownLastPoint=point
   offRouteFixes=0
   return
  }
  // After a reroute, require either 15m of additional travel or 8s actually moving.
  if(rerouteCooldownActive){
   val previous=rerouteCooldownLastPoint
   if(previous!=null&&rerouteCooldownLastMovingAt>0L){
    val segment=FloatArray(1)
    Location.distanceBetween(previous.latitude,previous.longitude,point.latitude,point.longitude,segment)
    rerouteCooldownDistanceMeters+=segment[0].toDouble()
    rerouteCooldownMovingMs+=(now-rerouteCooldownLastMovingAt).coerceIn(0L,8000L)
   }
   rerouteCooldownLastPoint=point
   rerouteCooldownLastMovingAt=now
   if(rerouteCooldownDistanceMeters<15.0&&rerouteCooldownMovingMs<8000L)return
   rerouteCooldownActive=false
  }
  if(location.accuracy>15f){offRouteFixes=0;return}
  val deviation=routeSimulation.distanceToRouteMeters(point,routePoints)
  val movingAgainstRoute=location.hasBearing()&&
   (mapEngine.routeDirectionDifference(routePoints,point,location.bearing.toDouble())?:0.0)>=115.0
  if(deviation>18.0||movingAgainstRoute)offRouteFixes++ else{offRouteFixes=0;return}
  // One reliable moving GPS fix beyond the 18m magnet radius is enough.
  offRouteFixes=0
  rerouteCooldownActive=true
  rerouteCooldownDistanceMeters=0.0
  rerouteCooldownMovingMs=0L
  rerouteCooldownLastMovingAt=now
  rerouteCooldownLastPoint=point
  routingJob?.cancel()
  val currentId=++routeRequestId
  loadingRoute=true
  voice.speakClips(41,39)
  setStatus("Отклонение от маршрута: ${deviation.toInt()} м. Перестраиваем…")
  routingJob=lifecycleScope.launch{
   try{
    val found=withContext(Dispatchers.IO){buildRoutesWithOfflineFirst(point,end,destinationRoadName)}
    if(currentId!=routeRequestId)return@launch
    if(found.isEmpty())error("Новый маршрут не найден")
    alternatives=found;routeMagnet.reset(point,if(location.hasBearing())location.bearing.toDouble() else null);applyRoute(0,true);voice.speakEvent(40,"Маршрут перестроен");setStatus("Маршрут перестроен")
   }catch(e:CancellationException){throw e}
   catch(e:Exception){if(currentId==routeRequestId)setStatus("Перестроение не удалось; старый маршрут сохранён")}
   finally{if(currentId==routeRequestId){loadingRoute=false;routingJob=null}}
  }
 }
 private fun routeSegmentSpeedKmh(location:Location):Int?{
  if(activeRouteSpeedPoints.size<2||activeRouteSegmentSpeedsKmh.isEmpty())return null
  val lat=location.latitude;val lon=location.longitude
  val scaleY=111320.0
  val scaleX=scaleY*kotlin.math.cos(Math.toRadians(lat))
  val heading=if(location.hasBearing())location.bearing.toDouble() else null
  var bestDistance=Double.MAX_VALUE
  var bestHeadingDifference=Double.MAX_VALUE
  var bestSpeed:Int?=null
  for(i in 0 until minOf(activeRouteSpeedPoints.size-1,activeRouteSegmentSpeedsKmh.size)){
   val a=activeRouteSpeedPoints[i];val b=activeRouteSpeedPoints[i+1]
   val ax=(a.longitude()-lon)*scaleX;val ay=(a.latitude()-lat)*scaleY
   val bx=(b.longitude()-lon)*scaleX;val by=(b.latitude()-lat)*scaleY
   val dx=bx-ax;val dy=by-ay;val denominator=dx*dx+dy*dy
   val t=if(denominator<=0.0001)0.0 else (-(ax*dx+ay*dy)/denominator).coerceIn(0.0,1.0)
   val distance=kotlin.math.hypot(ax+t*dx,ay+t*dy)
   if(distance>60.0)continue
   val segmentBearing=(Math.toDegrees(kotlin.math.atan2(dx,dy))+360.0)%360.0
   val diff=heading?.let{val forward=kotlin.math.abs((it-segmentBearing+540.0)%360.0-180.0);minOf(forward, kotlin.math.abs(180.0-forward))}?:0.0
   if(distance<bestDistance-2.0||(kotlin.math.abs(distance-bestDistance)<=2.0&&diff<bestHeadingDifference)){
    bestDistance=distance;bestHeadingDifference=diff;bestSpeed=activeRouteSegmentSpeedsKmh[i]
   }
  }
  return bestSpeed?.takeIf{it>0}
 }
 private fun calibratedSpeedKmh(location:Location):Int{
  val rawSpeedKmh=if(location.hasSpeed()&&location.speed.isFinite())(location.speed*3.6f).coerceAtLeast(0f) else locationManager.speedKmh.coerceAtLeast(0f)
  if(rawSpeedKmh<=1f)return 0
  return if(rawSpeedKmh>10f)(rawSpeedKmh*1.07f).roundToInt() else rawSpeedKmh.roundToInt()
 }
 private fun applySpeedLimit(limit:Int?,speed:Int,navigatingNow:Boolean){
  if(limit==null||limit<=0)return
  val changed=limit!=speedLimitKmh
  speedLimitKmh=limit
  speedLimitText.text=limit.toString()
  val overspeed=speed>=limit+2
  speedText.background=android.graphics.drawable.GradientDrawable().apply{
   shape=android.graphics.drawable.GradientDrawable.OVAL
   setColor(if(overspeed)Color.rgb(183,28,28) else Color.rgb(23,105,210))
   setStroke((2*resources.displayMetrics.density).toInt(),Color.WHITE)
  }
  if(navigatingNow&&overspeed&&(changed||System.currentTimeMillis()-lastOverspeedAnnouncementAt>30000L)){
   lastOverspeedAnnouncementAt=System.currentTimeMillis()
   if(voiceLanguage=="kk")voice.speakSpeedLimit(limit) else voice.speak("Внимание. Ограничение скорости $limit километров в час")
  }else if(!overspeed){lastOverspeedAnnouncementAt=0L}
 }
 private fun refreshSpeedLimit(location:Location){
  if(offlineRouter.isReady())return
  val now=System.currentTimeMillis()
  if(now-lastSpeedLimitLookupAt<15000L)return
  lastSpeedLimitLookupAt=now
  lifecycleScope.launch{
   val limit=withContext(Dispatchers.IO){routes.fetchSpeedLimit(location.latitude,location.longitude,if(location.hasBearing())location.bearing else null)}
   val latest=currentLocation
   if(limit!=null&&latest!=null){
    val speed=calibratedSpeedKmh(latest)
    applySpeedLimit(limit,speed,navigating)
   }
  }
 }
 private fun updateManeuverBanner(point:LatLng){
  val step=activeSteps.getOrNull(nextStepIndex)
  if(step==null||step.maneuverType=="arrive"){maneuverBanner.visibility=View.GONE;return}
  val distance=FloatArray(1)
  Location.distanceBetween(point.latitude,point.longitude,step.latitude,step.longitude,distance)
  val modifier=step.maneuverModifier
  maneuverArrow.text=when{
   modifier.contains("uturn")->"↶"
   modifier.contains("left")->"↰"
   modifier.contains("right")->"↱"
   else->"↑"
  }
  maneuverDistance.text="${distance[0].roundToInt()} м"
  val maneuverPosition=LatLng(step.latitude,step.longitude)
   val streetName=step.roadName.trim().ifBlank{offlineRouter.roadNameAt(maneuverPosition.latitude,maneuverPosition.longitude)}.ifBlank{mapEngine.roadNameAt(maneuverPosition)}
  maneuverStreet.text=streetName.ifBlank{"Улица не определена"}
  maneuverBanner.visibility=View.VISIBLE
 }
 private fun updateVoiceGuidance(point:LatLng){
  while(nextStepIndex<activeSteps.size){
   val step=activeSteps[nextStepIndex]
   val results=FloatArray(1)
   Location.distanceBetween(point.latitude,point.longitude,step.latitude,step.longitude,results)
   val distance=results[0]
   if(step.maneuverType=="arrive"){
    if(distance<=300f&&!arrivalApproachAnnounced){
     if(voiceLanguage=="kk")voice.speakClip(48) else voice.speak("Приближаемся к пункту назначения")
     arrivalApproachAnnounced=true
    }
    if(distance<=6f){
     if(voiceLanguage=="kk")voice.speakClip(49) else voice.speak("Вы прибыли в пункт назначения")
     nextStepIndex++;arrivalApproachAnnounced=false
     stopNavigation()
     setStatus("Вы прибыли в пункт назначения")
     return
    }
    break
   }
   if(distance<=180f&&announcedManeuverIndex!=nextStepIndex){
    val rounded=if(distance<=35f)0 else (((distance+49f)/50f).toInt()*50)
    val instruction=if(voiceLanguage=="kk")step.instructionKazakh else step.instruction
    if(voiceLanguage=="kk")voice.speakNavigationStep(step.maneuverType,step.maneuverModifier,step.exitNumber,rounded) else voice.speak(if(rounded>0)"Через $rounded метров: $instruction" else instruction)
    announcedManeuverIndex=nextStepIndex
   }
   if(distance<=35f){nextStepIndex++;continue}
   break
  }
 }
 private fun startNavigation(){
  if(routePoints.isEmpty())return
  val gpsFix=currentLocation
  val gpsAgeMs=gpsFix?.let{System.currentTimeMillis()-it.time}?:Long.MAX_VALUE
  if(gpsFix==null||gpsAgeMs !in 0L..15_000L||realGpsLatLng==null){
   setStatus("Ждём актуальную позицию GPS — навигация не запущена")
   startGps()
   return
  }
  val gpsAnchor=realGpsLatLng!!
  current=gpsAnchor
  rerouteCooldownActive=false;rerouteCooldownDistanceMeters=0.0;rerouteCooldownMovingMs=0L;rerouteCooldownLastMovingAt=0L;rerouteCooldownLastPoint=null
  mapEngine.setAlternativeRoutes(alternatives.map{it.points},selectedRouteIndex)
  routePoints=prependCurrentRoadPosition(routePoints)
  val routeStartBearing=forwardRouteBearing(routePoints)
  routeMagnet.reset(gpsAnchor,routeStartBearing?:gpsFix.bearing.takeIf{gpsFix.hasBearing()}?.toDouble())
  val initialRouteMatch=seedRouteMagnetFromGps()
  if(initialRouteMatch==null){
   setStatus("Маршрут далеко от GPS. Постройте маршрут заново от вашего местоположения.")
   return
  }
  routeMagnet.seedRouteMatch(initialRouteMatch)
  navigationVisualProgressMeters=initialRouteMatch.routeProgressMeters
  navigationCorrectionMeters=0.0
  navigationCorrectionElapsedMs=0.0
  navigationLastTickAt=0L
  mapEngine.setRoute(routePoints)
  navigating=true
  window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
  locationManager.stopGps()
  try{
   ContextCompat.startForegroundService(this,Intent(this,GpsTrackingService::class.java))
  }catch(e:Exception){
   navigating=false
   startGps()
   setStatus("Не удалось запустить GPS в фоне: ${e.message?: "ошибка"}")
   return
  }
  goButton.text="ЗАВЕРШИТЬ";goButton.setBackgroundColor(Color.rgb(239,124,0))
  applyNavigationControlLayout(true)
  val navigationBearing=routeStartBearing?:currentLocation?.bearing?.toDouble()?:mapEngine.map?.cameraPosition?.bearing?:0.0
  // Start with the forward route direction; keep this heading while stopped.
  mapEngine.resetStableHeading(navigationBearing)
  val startPosition=initialRouteMatch.position
  val startBearing=initialRouteMatch.bearing
  mapEngine.updateRealLocation(gpsFix,startPosition,startBearing,snapImmediately=true)
  // Keep the camera anchored to the live GPS location, not a city fallback or route origin.
  mapEngine.follow(gpsAnchor,startBearing,if(gpsFix.hasSpeed())gpsFix.speed*3.6 else 0.0);setStatus("Ведение маршрута включено")
 }
 private fun stopNavigation(){
  navigating=false;maneuverBanner.visibility=View.GONE;routeMagnet.reset(realGpsLatLng?:current,currentLocation?.bearing?.toDouble());window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);stopService(Intent(this,GpsTrackingService::class.java));routeSimulation.stopSimulation();searchInput.text.clear();suggestions.visibility=View.GONE
  if(hasLocationPermission())startGps()
  goButton.text="ПОЕХАЛИ";goButton.setBackgroundColor(Color.rgb(46,125,50));applyNavigationControlLayout(false);restoreRealGpsPosition();setStatus("Ведение остановлено; маршрут сохранён")
 }
 private fun resetRoute(){
  val wasNavigating=navigating
  alternativeRefreshJob?.cancel();alternativeRefreshJob=null;lastAlternativeRefreshAt=0L
  navigating=false
  if(wasNavigating)stopService(Intent(this,GpsTrackingService::class.java))
  if(hasLocationPermission())startGps()
  routingJob?.cancel()
  routingJob=null
  routeRequestId++
  routeSimulation.stopSimulation();restoreRealGpsPosition();loadingRoute=false;pendingDestination=null;pendingDestinationRoadName=null;destination=null;destinationRoadName=null
  maneuverBanner.visibility=View.GONE
  routePoints=emptyList();routePreviewBearing=null;activeRouteSpeedPoints=emptyList();activeRouteSegmentSpeedsKmh=emptyList();alternatives=emptyList();activeSteps=emptyList();routeOptionsView.removeAllViews();mapEngine.setAlternativeRoutes(emptyList(),0);offRouteFixes=0;rerouteCooldownActive=false;rerouteCooldownDistanceMeters=0.0;rerouteCooldownMovingMs=0L;rerouteCooldownLastMovingAt=0L;rerouteCooldownLastPoint=null
  routeCard.visibility=View.GONE
  updateMapActionStackPosition()
  searchInput.text.clear();suggestions.visibility=View.GONE
  searchPanel.visibility=View.VISIBLE;showSearchButton.visibility=View.GONE
  goButton.text="ПОЕХАЛИ";goButton.setBackgroundColor(Color.rgb(46,125,50));mapEngine.setRoute(emptyList());mapEngine.setDestination(null);mapEngine.setDestinationConnector(null,null);mapEngine.cameraTo(current);setStatus("Маршрут и финиш удалены")
 }
 private fun startSimulation(){
  setStatus("Тест-драйв")
  routeSimulation.startSimulation(routePoints,{p,b->mapEngine.setSimulationMarker(p);current=p;mapEngine.follow(p,b)},{restoreRealGpsPosition();if(navigating)setStatus("Тест-драйв завершён")})
 }
 private fun checkLocationPermission(){
  val fine=ContextCompat.checkSelfPermission(this,Manifest.permission.ACCESS_FINE_LOCATION)
  val coarse=ContextCompat.checkSelfPermission(this,Manifest.permission.ACCESS_COARSE_LOCATION)
  if(fine==PackageManager.PERMISSION_GRANTED||coarse==PackageManager.PERMISSION_GRANTED)startGps()
  else permissionLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,Manifest.permission.ACCESS_COARSE_LOCATION))
 }
 private fun restoreRealGpsPosition(){
  mapEngine.clearSimulationMarker()
  val real=realGpsLatLng?:currentLocation?.let{LatLng(it.latitude,it.longitude)}?:return
  current=real
  mapEngine.cameraTo(real,if(navigating)17.0 else 16.0)
 }
 private fun startGps(){
  locationManager.start({loc,p->processGpsFix(loc,p)},::setStatus)
 }
 private fun pointAtRouteProgress(progressMeters:Double):Triple<LatLng,Double,Int>?{
  if(routePoints.size<2)return null
  var remaining=progressMeters.coerceAtLeast(0.0)
  for(index in 0 until routePoints.lastIndex){
   val a=routePoints[index];val b=routePoints[index+1]
   val distance=FloatArray(1)
   Location.distanceBetween(a.latitude(),a.longitude(),b.latitude(),b.longitude(),distance)
   val length=distance[0].toDouble()
   if(length<=0.01)continue
   if(remaining<=length||index==routePoints.lastIndex-1){
    val t=(remaining/length).coerceIn(0.0,1.0)
    val dLon=Math.toRadians(b.longitude()-a.longitude())
    val lat1=Math.toRadians(a.latitude());val lat2=Math.toRadians(b.latitude())
    val bearing=(Math.toDegrees(kotlin.math.atan2(kotlin.math.sin(dLon)*kotlin.math.cos(lat2),kotlin.math.cos(lat1)*kotlin.math.sin(lat2)-kotlin.math.sin(lat1)*kotlin.math.cos(lat2)*kotlin.math.cos(dLon)))+360.0)%360.0
    return Triple(LatLng(a.latitude()+(b.latitude()-a.latitude())*t,a.longitude()+(b.longitude()-a.longitude())*t),bearing,index)
   }
   remaining-=length
  }
  val last=routePoints.last()
  return Triple(LatLng(last.latitude(),last.longitude()),0.0,routePoints.lastIndex-1)
 }
 private fun seedRouteMagnetFromGps():RouteMagnet.Match?{
  if(routePoints.size<2)return null
  val gps=realGpsLatLng?:current
  val accuracy=currentLocation?.accuracy?.toDouble()?.takeIf{it.isFinite()&&it>0.0}?:25.0
  val maxDistance=maxOf(45.0,accuracy*1.5).coerceAtMost(90.0)
  val heading=currentLocation?.takeIf{it.hasBearing()&&it.hasSpeed()&&it.speed>=2.5f}?.bearing?.toDouble()
  val projected=mapEngine.snapToRouteMatch(routePoints,gps,heading,maxDistance)?:return null
  var progress=0.0
  for(i in 0 until projected.segmentIndex){
   val a=routePoints[i];val b=routePoints[i+1];val distance=FloatArray(1)
   Location.distanceBetween(a.latitude(),a.longitude(),b.latitude(),b.longitude(),distance)
   progress+=distance[0].toDouble()
  }
  val segmentStart=routePoints[projected.segmentIndex]
  val partial=FloatArray(1)
  Location.distanceBetween(segmentStart.latitude(),segmentStart.longitude(),projected.position.latitude,projected.position.longitude,partial)
  progress+=partial[0].toDouble()
  return RouteMagnet.Match(projected.position,projected.bearing,projected.segmentIndex,projected.distanceMeters,progress)
 }
 private fun updateNavigationMotion(loc:Location,match:RouteMagnet.Match?,speedKmh:Double){
  navigationLastLocation=loc
  navigationSpeedMps=if(loc.hasSpeed()&&loc.speed.isFinite())loc.speed.toDouble().coerceAtLeast(0.0) else speedKmh/3.6
  if(speedKmh>10.0&&match!=null){
   if(navigationLastTickAt==0L){navigationVisualProgressMeters=match.routeProgressMeters;navigationCorrectionMeters=0.0}
   else navigationCorrectionMeters=match.routeProgressMeters-navigationVisualProgressMeters
   navigationCorrectionElapsedMs=0.0
   routeMagnet.cancelAnimation()
   navigationLastTickAt=android.os.SystemClock.elapsedRealtime()
   navigationMotionHandler.removeCallbacks(navigationMotionTicker)
   navigationMotionHandler.post(navigationMotionTicker)
  }else{
   navigationMotionHandler.removeCallbacks(navigationMotionTicker)
   navigationLastTickAt=0L
   navigationCorrectionMeters=0.0
   navigationCorrectionElapsedMs=0.0
  }
 }
 private fun processGpsFix(loc:Location,p:LatLng){
   realGpsLatLng=p
   currentLocation=loc
   current=p
   // The standalone map must center on its first live GPS fix, not its old Shymkent placeholder.
   if(!hasCenteredOnGpsFix){
    hasCenteredOnGpsFix=true
    mapEngine.cameraTo(p,16.0)
   }
   // Prefer the offline BAKE ROUTER road graph. Overpass is only a fallback when no graph is loaded.
   val localRoadMatch=if(offlineRouter.isReady())offlineRouter.snapToRoad(loc.latitude,loc.longitude,bearing=if(loc.hasBearing())loc.bearing else null,currentSpeedKmh=if(loc.hasSpeed())loc.speed*3.6f else 0f) else null
   val roadMatch=if(localRoadMatch==null)roadSnapEngine.snapMatch(loc) else null
   val roadPosition=localRoadMatch?.let{LatLng(it.latitude,it.longitude)}?:roadMatch?.position?:p
   val roadBearing=localRoadMatch?.bearing?:roadMatch?.bearing
   val travelBearing=if(loc.hasSpeed()&&loc.speed>=2.5f&&loc.hasBearing())loc.bearing.toDouble() else null
    val activeNavigationSnap=navigating&&!routeSimulation.isSimulationActive
    // Lock the marker to the active route while raw GPS is within 25 metres.
    val speedKmh=if(loc.hasSpeed())loc.speed.toDouble()*3.6 else 0.0
    val activeRouteMatch=if(activeNavigationSnap)routeMagnet.snap(routePoints,p,travelBearing,speedKmh)?:routeMagnet.currentMatch() else null
    // Keep the navigation marker on the route during short GPS errors.
    val snappedDisplayPosition=if(activeNavigationSnap)activeRouteMatch?.position?:routePoints.firstOrNull()?.let{LatLng(it.latitude(),it.longitude())}?:p else roadPosition
    val snappedBearing=if(activeNavigationSnap)activeRouteMatch?.bearing?:forwardRouteBearing(routePoints)?:travelBearing else roadBearing
    if(activeNavigationSnap){
     val routeHeading=snappedBearing?:forwardRouteBearing(routePoints)
     val stableHeading=mapEngine.stableHeading(routeHeading,speedKmh)
     if(speedKmh>10.0&&activeRouteMatch!=null){
      updateNavigationMotion(loc,activeRouteMatch,speedKmh)
      val frame=pointAtRouteProgress(navigationVisualProgressMeters)
      if(frame!=null)mapEngine.updateRealLocation(loc,frame.first,stableHeading,snapImmediately=true)
     }else{
      updateNavigationMotion(loc,activeRouteMatch,speedKmh)
      routeMagnet.animateTo(snappedDisplayPosition,stableHeading,speedKmh){position,_->
       mapEngine.updateRealLocation(loc,position,stableHeading,snapImmediately=true)
      }
     }
    }else{
     navigationMotionHandler.removeCallbacks(navigationMotionTicker);navigationLastTickAt=0L;navigationSpeedMps=0.0
     routeMagnet.seed(roadPosition,roadBearing)
     val previewBearing=if(routePoints.isNotEmpty()&&!navigating)routePreviewBearing else null
     val candidateBearing=previewBearing?:roadBearing?:travelBearing?:if(loc.hasBearing())loc.bearing.toDouble() else null
     val stableHeading=mapEngine.stableHeading(candidateBearing,speedKmh)
     mapEngine.updateRealLocation(loc,roadPosition,stableHeading)
     // At low speed, keep the last reliable direction instead of GPS/road-match noise.
     if(!routeSimulation.isSimulationActive)mapEngine.follow(roadPosition,stableHeading,speedKmh)
    }
   if(navigating&&!routeSimulation.isSimulationActive)updateManeuverBanner(p) else maneuverBanner.visibility=View.GONE
   val now=System.currentTimeMillis()
   if(localRoadMatch==null&&now-lastRoadRefreshRequestedAt>=10_000L&&roadRefreshJob?.isActive!=true){
    lastRoadRefreshRequestedAt=now
    roadRefreshJob=lifecycleScope.launch{
     withContext(Dispatchers.IO){roadSnapEngine.refreshRoads(loc)}
     val latest=currentLocation
     if(latest!=null){
      val raw=LatLng(latest.latitude,latest.longitude)
      val local=if(offlineRouter.isReady())offlineRouter.snapToRoad(latest.latitude,latest.longitude,bearing=if(latest.hasBearing())latest.bearing else null,currentSpeedKmh=if(latest.hasSpeed())latest.speed*3.6f else 0f) else null
      val refreshed=if(local==null)roadSnapEngine.snapMatch(latest) else null
      val activeNavigationSnap=navigating&&!routeSimulation.isSimulationActive
       val refreshedSpeedKmh=if(latest.hasSpeed())latest.speed.toDouble()*3.6 else 0.0
       val refreshedRouteMatch=if(activeNavigationSnap)routeMagnet.snap(routePoints,raw,if(latest.hasBearing())latest.bearing.toDouble() else null,refreshedSpeedKmh)?:routeMagnet.currentMatch() else null
       val display=if(activeNavigationSnap)refreshedRouteMatch?.position?:routePoints.firstOrNull()?.let{LatLng(it.latitude(),it.longitude())}?:raw else local?.let{LatLng(it.latitude,it.longitude)}?:refreshed?.position?:raw
       val displayBearing=if(activeNavigationSnap)refreshedRouteMatch?.bearing?:forwardRouteBearing(routePoints)?:if(latest.hasBearing())latest.bearing.toDouble() else null else local?.bearing?:refreshed?.bearing
       if(!activeNavigationSnap){
        mapEngine.updateRealLocation(latest,display,displayBearing)
        if(!routeSimulation.isSimulationActive){
         val refreshBearing=displayBearing?:if(latest.hasBearing())latest.bearing.toDouble() else mapEngine.map?.cameraPosition?.bearing?:0.0
         mapEngine.follow(display,refreshBearing,refreshedSpeedKmh)
        }
       }
      if(navigating&&!routeSimulation.isSimulationActive)refreshedRouteMatch?.let{mapEngine.setRouteAhead(routePoints,it.position,it.segmentIndex)}
     }
    }
   }
   val simulationActive=routeSimulation.isSimulationActive
   val activeNavigation=navigating&&!simulationActive
   // The real GPS puck, camera and navigation state use the same raw Android fix.
   if(!simulationActive)current=p
   if(!simulationActive)pendingDestination?.let{pending->val name=pendingDestinationRoadName;pendingDestination=null;pendingDestinationRoadName=null;requestRoute(pending,name)}
   if(activeNavigation){
    activeRouteMatch?.let{mapEngine.setRouteAhead(routePoints,it.position,it.segmentIndex)}
    val navigationSpeedKmh=if(loc.hasSpeed())loc.speed.toDouble()*3.6 else 0.0
    if(navigationSpeedKmh>=5.0){
     refreshDynamicAlternatives(p)
     maybeReroute(loc,p)
     updateVoiceGuidance(p)
    }else{
     maybeReroute(loc,p)
    }
    val b=if(loc.hasBearing())loc.bearing.toDouble()else mapEngine.map?.cameraPosition?.bearing?:0.0
    if(navigationSpeedMps<=2.7777778)mapEngine.follow(snappedDisplayPosition,snappedBearing?:b,navigationSpeedMps*3.6)
   }
   val speed=calibratedSpeedKmh(loc)
   val routeSpeed=if(activeNavigation)routeSegmentSpeedKmh(loc) else null
   val localSpeed=localRoadMatch?.speedKmh
   val graphSpeed=routeSpeed?:localSpeed
   if(graphSpeed!=null)applySpeedLimit(graphSpeed,speed,activeNavigation) else if(!offlineRouter.isReady())refreshSpeedLimit(loc)
   speedText.text=speed.toString()
   speedLimitText.text=speedLimitKmh.toString()
   debugText.text="GPS ±${loc.accuracy.toInt()} м  ·  ${if(navigating)"Ведение" else "Ожидание"}"
 }
 private fun updateMapAttribution(night:Boolean){
  val logo=findViewById<View>(R.id.maptoolkitLogo)
  logo.visibility=if(night)View.GONE else View.VISIBLE
  (logo.parent as? android.view.ViewGroup)?.getChildAt(1)?.visibility=if(night)View.GONE else View.VISIBLE
  findViewById<TextView>(R.id.maptoolkitCredit).visibility=if(night)View.GONE else View.VISIBLE
  findViewById<TextView>(R.id.osmCredit).text=if(night)"© OpenFreeMap · © OpenStreetMap" else "© OpenStreetMap"
  findViewById<TextView>(R.id.tvSpeedUnit).setTextColor(if(night)Color.rgb(235,235,235) else Color.rgb(34,34,34))
 }
 private fun applyNavigationControlLayout(active:Boolean){
  val density=resources.displayMetrics.density
  val indicators=findViewById<LinearLayout>(R.id.speedIndicators)
  (indicators.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let{params->
   params.topMargin=(78*density).toInt()
   indicators.layoutParams=params
  }
  // Keep the speed indicators in their natural layout; spacing is controlled by XML.
  speedLimitText.translationY=0f
  speedText.translationY=0f
  val controls=findViewById<LinearLayout>(R.id.mapControls)
  controls.translationY=0f
  controls.layoutParams=controls.layoutParams.apply{width=((if(active)40 else 48)*density).toInt()}
  val inset=(3*density).toInt()
  controls.setPadding(inset,inset,inset,inset)
  listOf(R.id.btnZoomIn,R.id.btnZoomOut).forEach{id->
   findViewById<Button>(id).apply{
    val size=(42*density).toInt()
    layoutParams=layoutParams.apply{width=size;height=size}
   }
  }
  listOf(R.id.btnMyLocation,R.id.btnVoiceLanguage).forEach{id->
   findViewById<Button>(id).apply{
    val size=(48*density).toInt()
    layoutParams=layoutParams.apply{width=size;height=size}
    (layoutParams as? LinearLayout.LayoutParams)?.let{params->
     params.topMargin=(10*density).toInt()
     layoutParams=params
    }
   }
  }
  debugText.visibility=if(active)View.GONE else View.VISIBLE
  routeOptionsView.visibility=if(active)View.GONE else if(alternatives.size>1)View.VISIBLE else View.GONE
  findViewById<Button>(R.id.btnReset).visibility=if(active)View.GONE else View.VISIBLE
  findViewById<Button>(R.id.btnSimulate).visibility=if(active)View.GONE else View.VISIBLE
  routeInfo.maxLines=if(active)2 else 4
  routeCard.setPadding(((if(active)8 else 12)*density).toInt(),((if(active)6 else 12)*density).toInt(),((if(active)8 else 12)*density).toInt(),((if(active)6 else 12)*density).toInt())
  updateMapActionStackPosition()
 }
 private fun updateMapActionStackPosition(){
  if(!::mapActionStack.isInitialized||!::routeCard.isInitialized)return
  mapActionStack.post{
   val params=mapActionStack.layoutParams as? android.widget.FrameLayout.LayoutParams?:return@post
   val density=resources.displayMetrics.density
   if(navigating||routeCard.visibility==View.VISIBLE){
    val indicators=findViewById<View>(R.id.speedIndicators)
    params.gravity=android.view.Gravity.TOP or android.view.Gravity.END
    // Keep the right-side controls in one compact vertical column below the speed indicators.
    params.topMargin=indicators.top+indicators.height+(8*density).toInt()
    params.bottomMargin=0
   }else{
    params.gravity=android.view.Gravity.BOTTOM or android.view.Gravity.END
    params.topMargin=0
    params.bottomMargin=(36*density).toInt()
   }
   mapActionStack.layoutParams=params
  }
 }
 private fun styleSpeedIndicators(){
  val density=resources.displayMetrics.density
  speedText.apply{gravity=android.view.Gravity.CENTER;textSize=19f;setTypeface(typeface,android.graphics.Typeface.BOLD);background=android.graphics.drawable.GradientDrawable().apply{shape=android.graphics.drawable.GradientDrawable.OVAL;setColor(Color.rgb(23,105,210));setStroke((2*density).toInt(),Color.WHITE)};setTextColor(Color.WHITE)}
  speedLimitText.apply{gravity=android.view.Gravity.CENTER;textSize=19f;setTypeface(typeface,android.graphics.Typeface.BOLD);background=android.graphics.drawable.GradientDrawable().apply{shape=android.graphics.drawable.GradientDrawable.OVAL;setColor(Color.WHITE);setStroke((3*density).toInt(),Color.rgb(211,47,47))};setTextColor(Color.BLACK)}
 }
 private fun hideKeyboard(){(getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(searchInput.windowToken,0)}
 private fun setStatus(message:String){lastStatus=message;if(::debugText.isInitialized)debugText.text=message}
 override fun onStart(){super.onStart();mapView.onStart()}
 override fun onResume(){
  super.onResume();mapView.onResume()
  if(!gpsReceiverRegistered){
   val gpsFilter=IntentFilter().apply{
    addAction(GpsTrackingService.ACTION_LOCATION)
    addAction(GpsTrackingService.ACTION_ERROR)
   }
   ContextCompat.registerReceiver(this,gpsReceiver,gpsFilter,ContextCompat.RECEIVER_NOT_EXPORTED)
   gpsReceiverRegistered=true
  }
  if(::locationManager.isInitialized&&hasLocationPermission()&&!navigating)startGps()
  val night=MapEngineManager.isNightMode(this)
  if(::mapEngine.isInitialized)mapEngine.setNightMode(night)
  updateMapAttribution(night)
  themeRefreshHandler.removeCallbacks(themeRefreshTask)
  themeRefreshHandler.post(themeRefreshTask)
 }
 private fun hasLocationPermission():Boolean {
  return ContextCompat.checkSelfPermission(this,Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(this,Manifest.permission.ACCESS_COARSE_LOCATION)==PackageManager.PERMISSION_GRANTED
 }
 override fun onPause(){themeRefreshHandler.removeCallbacks(themeRefreshTask);navigationMotionHandler.removeCallbacks(navigationMotionTicker);super.onPause();mapView.onPause()}
 override fun onStop(){
  if(!navigating)locationManager.stopGps()
  if(gpsReceiverRegistered){unregisterReceiver(gpsReceiver);gpsReceiverRegistered=false}
  super.onStop();mapView.onStop()
 }
 override fun onLowMemory(){super.onLowMemory();mapView.onLowMemory()}
 override fun onDestroy(){navigationMotionHandler.removeCallbacks(navigationMotionTicker);routeMagnet.cancelAnimation();searchJob?.cancel();roadRefreshJob?.cancel();if(::offlineRouter.isInitialized)offlineRouter.close();locationManager.release();routeSimulation.release();voice.release();mapView.onDestroy();super.onDestroy()}
 override fun onSaveInstanceState(outState:Bundle){super.onSaveInstanceState(outState);mapView.onSaveInstanceState(outState)}
}