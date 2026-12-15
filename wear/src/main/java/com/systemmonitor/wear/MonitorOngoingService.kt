package com.systemmonitor.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import com.systemmonitor.wear.model.PcStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MonitorOngoingService : Service() {

    companion object {
        private const val CHANNEL_ID = "system_monitor_ongoing_channel"
        private const val NOTIF_ID = 801
        const val ACTION_STOP = "com.systemmonitor.wear.ACTION_STOP"

        private const val PREFS_NOW_BAR = "system_monitor_nowbar_prefs"
        private const val KEY_NOW_BAR_ENABLED = "now_bar_enabled"

        private val _running = MutableStateFlow(false)
        val running: StateFlow<Boolean> = _running

        fun isNowBarEnabled(context: Context): Boolean =
            context.applicationContext
                .getSharedPreferences(PREFS_NOW_BAR, Context.MODE_PRIVATE)
                .getBoolean(KEY_NOW_BAR_ENABLED, true)

        private fun saveNowBarEnabled(context: Context, enabled: Boolean) {
            context.applicationContext
                .getSharedPreferences(PREFS_NOW_BAR, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_NOW_BAR_ENABLED, enabled)
                .apply()
        }

        fun startIfEnabled(context: Context) {
            if (isNowBarEnabled(context)) {
                start(context)
            } else {
                _running.value = false
            }
        }

        fun start(context: Context) {
            saveNowBarEnabled(context, true)
            _running.value = true
            val intent = Intent(context, MonitorOngoingService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            saveNowBarEnabled(context, false)
            _running.value = false
            context.stopService(Intent(context, MonitorOngoingService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pollJob: Job? = null
    private lateinit var poller: WifiPcPoller
    private var lastStatusStr: String = ""

    override fun onCreate() {
        super.onCreate()
        _running.value = true
        poller = WifiPcPoller.getInstance(applicationContext)
        createChannel()
        val notif = buildNotification(WearDataRepository.pcStats.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
        startLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            _running.value = false
            stopSelf()
            return START_NOT_STICKY
        }
        _running.value = true
        if (pollJob?.isActive != true) {
            startLoop()
        }
        return START_STICKY
    }

    private fun startLoop() {
        pollJob?.cancel()
        pollJob = scope.launch {
            launch {
                WearDataRepository.pcStats.collectLatest { st ->
                    val nextStr = if (st.timestamp == 0L) {
                        "PC Aranıyor"
                    } else {
                        "CPU %${st.cpuPercent.toInt()} • ${st.cpuTemp.toInt()}°C • RAM %${st.ramPercent.toInt()}"
                    }
                    if (nextStr != lastStatusStr) {
                        lastStatusStr = nextStr
                        val nm = getSystemService(NotificationManager::class.java)
                        nm?.notify(NOTIF_ID, buildNotification(st))
                    }
                }
            }
            launch {
                ProximityClient.pollLoop(applicationContext)
            }
            poller.run()
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Sistem İzleyici Now Bar",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setShowBadge(false)
            }
            nm?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(st: PcStats): Notification {
        val openPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val statusStr = if (st.timestamp == 0L) {
            "PC Aranıyor"
        } else {
            "CPU %${st.cpuPercent.toInt()} • ${st.cpuTemp.toInt()}°C • RAM %${st.ramPercent.toInt()}"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("System Monitor")
            .setContentText(statusStr)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(openPi)

        try {
            val ongoingStatus = Status.Builder()
                .addTemplate("#status#")
                .addPart("status", Status.TextPart(statusStr))
                .build()
            val ongoingActivity = OngoingActivity.Builder(applicationContext, NOTIF_ID, builder)
                .setStaticIcon(R.drawable.ic_launcher_foreground)
                .setTouchIntent(openPi)
                .setStatus(ongoingStatus)
                .build()
            ongoingActivity.apply(applicationContext)
        } catch (_: Exception) {}

        return builder.build()
    }

    override fun onDestroy() {
        _running.value = false
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
