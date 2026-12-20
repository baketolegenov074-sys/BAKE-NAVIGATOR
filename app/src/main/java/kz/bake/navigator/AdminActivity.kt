package kz.bake.navigator

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.geometry.LatLng

class AdminActivity : AppCompatActivity() {
    private lateinit var mapView: MapView
    private lateinit var map: MapLibreMap
    private lateinit var category: Spinner
    private lateinit var status: TextView
    private lateinit var saveButton: Button
    private lateinit var listButton: Button
    private lateinit var adminTop: LinearLayout
    private lateinit var adminBottom: LinearLayout
    private lateinit var themeGroup: RadioGroup
    private var currentStyleUrl: String? = null
    private val categories = arrayOf(
        "Камера", "Знак ограничения скорости", "Другой дорожный знак",
        "Пешеходный переход", "Светофор", "Опасный участок",
        "Железнодорожный переезд", "Запрещённый поворот", "Разворот запрещён",
        "Одностороннее движение", "Дорожные работы", "Перекрытие дороги", "Школа"
    )
    private val prefs by lazy { getSharedPreferences("bake_admin_objects_v1", MODE_PRIVATE) }
    private val objects = JSONArray()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MapEngineManager.initializeSdk(this)
        loadObjects()
        val root = FrameLayout(this)
        mapView = MapView(this)
        root.addView(mapView, FrameLayout.LayoutParams(-1, -1))
        val crosshair = TextView(this).apply {
            text = "⊕"
            textSize = 42f
            setTextColor(Color.rgb(211, 47, 47))
            gravity = Gravity.CENTER
            elevation = 8f
        }
        root.addView(crosshair, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        val statusBarHeight = resources.getIdentifier("status_bar_height", "dimen", "android")
            .let { if (it > 0) resources.getDimensionPixelSize(it) else 0 }
        adminTop = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(12, 12 + statusBarHeight, 12, 8)
            elevation = 10f
        }
        val top = adminTop
        val title = TextView(this).apply {
            text = "КАБИНЕТ АДМИНИСТРАТОРА"
            textSize = 17f
            setPadding(4, 4, 4, 10)
        }
        val themeLabel = TextView(this).apply {
            text = "ТЕМА КАРТЫ"
            textSize = 12f
            setPadding(4, 4, 4, 2)
        }
        themeGroup = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            listOf("ДЕНЬ", "НОЧЬ", "АВТО").forEachIndexed { index, label ->
                addView(RadioButton(this@AdminActivity).apply {
                    id = 201 + index
                    text = label
                    textSize = 12f
                    buttonTintList = android.content.res.ColorStateList.valueOf(Color.rgb(46,125,50))
                    setPadding(2, 0, 10, 0)
                }, RadioGroup.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            }
        }
        category = Spinner(this)
        category.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, categories) {
            override fun getView(position: Int, convertView: android.view.View?, parent: ViewGroup): android.view.View {
                return (super.getView(position, convertView, parent) as TextView).apply {
                    setTextColor(if (MapEngineManager.isNightMode(this@AdminActivity)) Color.rgb(226,232,240) else Color.BLACK)
                }
            }
            override fun getDropDownView(position: Int, convertView: android.view.View?, parent: ViewGroup): android.view.View {
                return (super.getDropDownView(position, convertView, parent) as TextView).apply {
                    val night = MapEngineManager.isNightMode(this@AdminActivity)
                    setTextColor(if (night) Color.rgb(226,232,240) else Color.BLACK)
                    setBackgroundColor(if (night) Color.rgb(28,35,49) else Color.WHITE)
                }
            }
        }.also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        status = TextView(this).apply {
            text = "Переместите карту: точка под прицелом"
            textSize = 12f
            setTextColor(Color.DKGRAY)
            setPadding(4, 8, 4, 4)
        }
        top.addView(title)
        top.addView(themeLabel)
        top.addView(themeGroup)
        top.addView(category)
        top.addView(status)
        root.addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        adminBottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(10, 8, 10, 10)
            elevation = 12f
        }
        val bottom = adminBottom
        saveButton = Button(this).apply {
            text = "СОХРАНИТЬ ОБЪЕКТ В ЭТОЙ ТОЧКЕ"
            isEnabled = false
        }
        listButton = Button(this).apply {
            text = "СОХРАНЁННЫЕ ОБЪЕКТЫ (" + objects.length() + ")"
        }
        val backButton = Button(this).apply { text = "НАЗАД" }
        bottom.addView(saveButton, LinearLayout.LayoutParams(-1, -2))
        bottom.addView(listButton, LinearLayout.LayoutParams(-1, -2))
        bottom.addView(backButton, LinearLayout.LayoutParams(-1, -2))
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        setContentView(root)

        val savedMode = getSharedPreferences("bake_navigator_display", MODE_PRIVATE)
            .getString("mode", "auto") ?: "auto"
        themeGroup.check(when (savedMode) { "day" -> 201; "night" -> 202; else -> 203 })
        themeGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) { 201 -> "day"; 202 -> "night"; else -> "auto" }
            getSharedPreferences("bake_navigator_display", MODE_PRIVATE).edit().putString("mode", mode).apply()
            applyAdminChrome(MapEngineManager.isNightMode(this))
            applyAdminMapStyle()
        }
        saveButton.setOnClickListener { saveCurrentPoint() }
        listButton.setOnClickListener { showObjects() }
        backButton.setOnClickListener { finish() }

        mapView.onCreate(savedInstanceState)
        mapView.getMapAsync { mapInstance ->
            map = mapInstance
            map.cameraPosition = CameraPosition.Builder()
                .target(LatLng(42.3417, 69.5901))
                .zoom(15.0)
                .build()
            map.uiSettings.isLogoEnabled = false
            applyAdminMapStyle()
            applyAdminChrome(MapEngineManager.isNightMode(this))
            status.text = "Карта готова. Совместите место с прицелом."
            map.addOnCameraIdleListener idleListener@{
                val p = map.cameraPosition.target ?: return@idleListener
                status.text = String.format(
                    java.util.Locale.US,
                    "Координаты прицела: %.6f, %.6f",
                    p.latitude, p.longitude
                )
            }
        }
    }

    private fun applyAdminMapStyle() {
        if (!::map.isInitialized) return
        val night = MapEngineManager.isNightMode(this)
        currentStyleUrl = MapEngineManager.styleUrlFor(this)
        MapEngineManager.themedStyleBuilder(night) { builder ->
            if (!isFinishing) map.setStyle(builder) { saveButton.isEnabled = true }
        }
    }

    private fun applyAdminChrome(night: Boolean) {
        val background = if (night) Color.rgb(28, 35, 49) else Color.WHITE
        val foreground = if (night) Color.rgb(242, 245, 249) else Color.BLACK
        val secondary = if (night) Color.rgb(190, 198, 208) else Color.DKGRAY
        adminTop.setBackgroundColor(background)
        adminBottom.setBackgroundColor(background)
        (adminTop.getChildAt(0) as? TextView)?.setTextColor(foreground)
        (adminTop.getChildAt(1) as? TextView)?.setTextColor(foreground)
        status.setTextColor(secondary)
        for (index in 0 until themeGroup.childCount) {
            (themeGroup.getChildAt(index) as? RadioButton)?.setTextColor(foreground)
        }
        saveButton.setTextColor(foreground)
        listButton.setTextColor(foreground)
        window.statusBarColor = background
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = if (night) 0 else android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        category.invalidate()
    }

    private fun loadObjects() {
        try {
            val saved = JSONArray(prefs.getString("items", "[]") ?: "[]")
            for (i in 0 until saved.length()) objects.put(saved.getJSONObject(i))
        } catch (_: Exception) { }
    }

    private fun saveCurrentPoint() {
        if (!::map.isInitialized) return
        val point = map.cameraPosition.target ?: return
        val latitude = point.latitude
        val longitude = point.longitude
        val item = JSONObject().apply {
            put("category", categories[category.selectedItemPosition])
            put("latitude", latitude)
            put("longitude", longitude)
            put("created_at", System.currentTimeMillis())
        }
        objects.put(item)
        prefs.edit().putString("items", objects.toString()).apply()
        listButton.text = "СОХРАНЁННЫЕ ОБЪЕКТЫ (" + objects.length() + ")"
        Toast.makeText(this, "Объект сохранён на устройстве", Toast.LENGTH_SHORT).show()
    }

    private fun showObjects() {
        if (objects.length() == 0) {
            AlertDialog.Builder(this).setMessage("Сохранённых объектов пока нет")
                .setPositiveButton("OK", null).show()
            return
        }
        val rows = Array(objects.length()) { i ->
            val item = objects.getJSONObject(i)
            String.format(
                java.util.Locale.US, "%d. %s\n%.6f, %.6f",
                i + 1, item.optString("category"),
                item.optDouble("latitude"), item.optDouble("longitude")
            )
        }
        AlertDialog.Builder(this).setTitle("Объекты на устройстве")
            .setItems(rows, null)
            .setPositiveButton("Закрыть", null)
            .show()
    }

    override fun onStart() { super.onStart(); mapView.onStart() }
    override fun onResume() {
        super.onResume()
        mapView.onResume()
        if (::map.isInitialized) {
            applyAdminChrome(MapEngineManager.isNightMode(this))
            applyAdminMapStyle()
        }
    }
    override fun onPause() { mapView.onPause(); super.onPause() }
    override fun onStop() { mapView.onStop(); super.onStop() }
    override fun onLowMemory() { super.onLowMemory(); mapView.onLowMemory() }
    override fun onDestroy() { mapView.onDestroy(); super.onDestroy() }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        mapView.onSaveInstanceState(outState)
    }
}