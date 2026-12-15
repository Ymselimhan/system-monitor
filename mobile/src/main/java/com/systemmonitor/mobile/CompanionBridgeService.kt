package com.systemmonitor.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.systemmonitor.model.BuildEvent
import com.systemmonitor.model.PcStats
import com.systemmonitor.model.PhoneStats
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class CompanionBridgeService : Service() {

    companion object {
        const val NOTIF_ID = 1001
        var instance: CompanionBridgeService? = null
            private set
    }

    inner class LocalBinder : Binder() {
        fun getService(): CompanionBridgeService = this@CompanionBridgeService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private lateinit var telemetryProvider: PhoneTelemetryProvider
    private lateinit var wearBridgeManager: WearBridgeManager
    private lateinit var notificationManager: MobileNotificationManager
    lateinit var bluetoothPcClient: BluetoothPcClient
        private set
    lateinit var wifiPcClient: WifiPcClient
        private set

    val pcStats = MutableStateFlow(PcStats())
    val phoneStats = MutableStateFlow(PhoneStats())
    val lastBuildEvent = MutableStateFlow<BuildEvent?>(null)
    @Volatile private var hasReceivedPcStats = false

    private fun hasBluetoothPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    }

    override fun onCreate() {
        super.onCreate()
        if (!hasBluetoothPermissions()) {
            stopSelf()
            return
        }
        instance = this
        telemetryProvider = PhoneTelemetryProvider(this)
        wearBridgeManager = WearBridgeManager(this)
        notificationManager = MobileNotificationManager(this)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    buildForegroundNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIF_ID, buildForegroundNotification())
            }
        } catch (_: SecurityException) {
            stopSelf()
            return
        }

        bluetoothPcClient = BluetoothPcClient(
            onPcStatsReceived = { stats ->
                hasReceivedPcStats = true
                pcStats.value = stats
                serviceScope.launch {
                    wearBridgeManager.syncDataToWatch(stats, phoneStats.value)
                }
            },
            onBuildEventReceived = { event ->
                lastBuildEvent.value = event
                notificationManager.showBuildNotification(event)
                serviceScope.launch {
                    wearBridgeManager.sendBuildAlertToWatch(event)
                }
            }
        )

        // Wi-Fi: Bluetooth gerektirmeden PC'ye otomatik bağlan
        wifiPcClient = WifiPcClient(
            onPcStatsReceived = { stats ->
                hasReceivedPcStats = true
                pcStats.value = stats
            },
            onBuildEventReceived = { event ->
                lastBuildEvent.value = event
                notificationManager.showBuildNotification(event)
                serviceScope.launch { wearBridgeManager.sendBuildAlertToWatch(event) }
            }
        )
        wifiPcClient.start(serviceScope)

        startTelemetryLoop()
    }

    @SuppressLint("ForegroundServiceType")
    private fun buildForegroundNotification(): Notification {
        return NotificationCompat.Builder(this, MobileNotificationManager.CHANNEL_SERVICE)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("CachyOS & Galaxy Watch Köprüsü")
            .setContentText("Wi-Fi / Bluetooth üzerinden PC ve saat senkronizasyonu aktif")
            .setOngoing(true)
            .build()
    }

    private fun startTelemetryLoop() {
        serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                val currentPhone = telemetryProvider.getCurrentPhoneStats()
                phoneStats.value = currentPhone

                // Send phone battery/temp to PC if connected via Bluetooth
                bluetoothPcClient.sendPhoneStatsToPc(currentPhone)
                // Wi-Fi ile PC'ye gönder (saat telefon verisini PC'den okur)
                wifiPcClient.sendPhoneStats(currentPhone)

                // Sync to Galaxy Watch (boş/varsayılan PcStats ile sahte veri gönderme)
                val currentPc = if (hasReceivedPcStats) pcStats.value else null
                wearBridgeManager.syncDataToWatch(currentPc, currentPhone)

                delay(5000)
            }
        }
    }

    fun connectToDevice(device: BluetoothDevice) {
        bluetoothPcClient.startConnecting(device)
    }

    fun disconnect() {
        bluetoothPcClient.stopConnecting()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
        if (::bluetoothPcClient.isInitialized) {
            bluetoothPcClient.stopConnecting()
        }
        if (::wifiPcClient.isInitialized) {
            wifiPcClient.stop()
        }
        instance = null
    }
}
