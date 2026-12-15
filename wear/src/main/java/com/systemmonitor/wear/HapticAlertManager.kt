package com.systemmonitor.wear

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicInteger

class HapticAlertManager(private val context: Context) {

    companion object {
        const val CHANNEL_ALERTS = "wear_haptic_alerts"
        private val nextNotifId = AtomicInteger(0)
    }

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        vm?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ALERTS,
                "System Monitor Uyarıları",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Derleme, sıcaklık ve pil uyarı bildirimleri"
                enableVibration(true)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun showWatchNotification(title: String, message: String) {
        try {
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, CHANNEL_ALERTS)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build()

            val notifId = 3000 + (nextNotifId.getAndIncrement() and 0x7fffffff) % 50
            notificationManager.notify(notifId, notification)
        } catch (ignored: Exception) {}
    }

    fun vibrateSuccess(
        title: String = "✅ Derleme Başarılı",
        message: String = "İşlem başarıyla tamamlandı.",
        showNotification: Boolean = true
    ) {
        val timings = longArrayOf(0, 120, 80, 250)
        val amplitudes = intArrayOf(0, 180, 0, 255)
        vibrateWaveform(timings, amplitudes)
        if (showNotification) showWatchNotification(title, message)
    }

    fun vibrateError(
        title: String = "❌ Derleme Hatası",
        message: String = "Komut hata ile sonuçlandı!",
        showNotification: Boolean = true
    ) {
        val timings = longArrayOf(0, 90, 60, 90, 60, 200)
        val amplitudes = intArrayOf(0, 255, 0, 255, 0, 255)
        vibrateWaveform(timings, amplitudes)
        if (showNotification) showWatchNotification(title, message)
    }

    fun vibrateOverheat(
        title: String = "🔥 Yüksek Sıcaklık Uyarısı!",
        message: String = "PC CPU sıcaklığı kritik seviyeyi aştı!"
    ) {
        val timings = longArrayOf(0, 180, 100, 180, 100, 350)
        val amplitudes = intArrayOf(0, 220, 0, 220, 0, 255)
        vibrateWaveform(timings, amplitudes)
        showWatchNotification(title, message)
    }

    fun vibratePhoneCharged(
        title: String = "🔋 Telefon Şarjı Doldu",
        message: String = "S21 FE bataryası %100 seviyesine ulaştı."
    ) {
        val timings = longArrayOf(0, 150, 100, 150)
        val amplitudes = intArrayOf(0, 150, 0, 200)
        vibrateWaveform(timings, amplitudes)
        showWatchNotification(title, message)
    }

    private fun vibrateWaveform(timings: LongArray, amplitudes: IntArray) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator?.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
        } else {
            @Suppress("DEPRECATION")
            vibrator?.vibrate(timings, -1)
        }
    }
}
