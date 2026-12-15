package com.systemmonitor.mobile

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import com.systemmonitor.model.BuildEvent

class MobileNotificationManager(private val context: Context) {

    companion object {
        const val CHANNEL_BUILD = "channel_build_alerts"
        const val CHANNEL_SERVICE = "channel_service"
        const val BUILD_NOTIF_ID = 2001
    }

    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    init {
        createChannels()
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val buildChannel = NotificationChannel(
                CHANNEL_BUILD,
                "Build & Görev Bildirimleri",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Linux PC terminalinde tamamlanan derleme bildirimleri"
                enableVibration(true)
            }

            val serviceChannel = NotificationChannel(
                CHANNEL_SERVICE,
                "Arka Plan Köprü Servisi",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Bluetooth & Wear OS köprü durumu"
            }

            notificationManager.createNotificationChannel(buildChannel)
            notificationManager.createNotificationChannel(serviceChannel)
        }
    }

    fun showBuildNotification(event: BuildEvent) {
        val isSuccess = event.status == "success"
        val title = if (isSuccess) "✅ Derleme Başarılı!" else "❌ Derleme Hatası!"
        val minutes = event.durationSeconds / 60
        val seconds = event.durationSeconds % 60
        val timeStr = if (minutes > 0) "${minutes}dk ${seconds}sn" else "${seconds}sn"
        val text = "${event.command} tamamlandı ($timeStr)"

        val notification = NotificationCompat.Builder(context, CHANNEL_BUILD)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setVibrate(if (isSuccess) longArrayOf(0, 150, 100, 250) else longArrayOf(0, 200, 100, 200, 100, 300))
            .build()

        notificationManager.notify(BUILD_NOTIF_ID, notification)
    }
}
