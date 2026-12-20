package kz.bake.navigator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Keeps Android GPS updates alive while turn-by-turn navigation is active,
 * including when the map Activity is in the background.
 */
class GpsTrackingService : Service() {
    private lateinit var gps: IndependentGpsEngine
    private var started = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        gps = IndependentGpsEngine(this)
        started = true
        gps.start({ location, _ ->
            val update = Intent(ACTION_LOCATION).setPackage(packageName).apply {
                putExtra(EXTRA_LATITUDE, location.latitude)
                putExtra(EXTRA_LONGITUDE, location.longitude)
                putExtra(EXTRA_ACCURACY, location.accuracy)
                putExtra(EXTRA_HAS_SPEED, location.hasSpeed())
                if (location.hasSpeed()) putExtra(EXTRA_SPEED, location.speed)
                putExtra(EXTRA_HAS_BEARING, location.hasBearing())
                if (location.hasBearing()) putExtra(EXTRA_BEARING, location.bearing)
            }
            sendBroadcast(update)
        }, { message ->
            sendBroadcast(Intent(ACTION_ERROR).setPackage(packageName).putExtra(EXTRA_MESSAGE, message))
            stopSelf()
        })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        START_STICKY

    override fun onDestroy() {
        if (started) gps.release()
        started = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Навигация BAKE",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "GPS во время активной навигации" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("BAKE Navigator")
            .setContentText("GPS работает для навигации")
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

    companion object {
        const val ACTION_LOCATION = "kz.bake.navigator.GPS_LOCATION"
        const val ACTION_ERROR = "kz.bake.navigator.GPS_ERROR"
        const val EXTRA_LATITUDE = "latitude"
        const val EXTRA_LONGITUDE = "longitude"
        const val EXTRA_ACCURACY = "accuracy"
        const val EXTRA_HAS_SPEED = "has_speed"
        const val EXTRA_SPEED = "speed"
        const val EXTRA_HAS_BEARING = "has_bearing"
        const val EXTRA_BEARING = "bearing"
        const val EXTRA_MESSAGE = "message"
        private const val CHANNEL_ID = "bake_navigation_gps"
        private const val NOTIFICATION_ID = 4701
    }
}
