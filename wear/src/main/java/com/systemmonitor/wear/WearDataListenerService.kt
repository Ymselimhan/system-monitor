package com.systemmonitor.wear

import android.util.Log
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import com.systemmonitor.wear.model.BuildEvent
import com.systemmonitor.wear.model.PcStats
import com.systemmonitor.wear.model.PhoneStats
import org.json.JSONObject

class WearDataListenerService : WearableListenerService() {

    companion object {
        private const val TAG = "WearDataListener"
        const val PATH_DATA_SYNC = "/system_monitor/data"
        const val PATH_BUILD_ALERT = "/system_monitor/build_alert"
    }

    private lateinit var hapticManager: HapticAlertManager

    override fun onCreate() {
        super.onCreate()
        hapticManager = HapticAlertManager(this)
    }

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        for (event in dataEvents) {
            if (event.type == DataEvent.TYPE_CHANGED && event.dataItem.uri.path == PATH_DATA_SYNC) {
                val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap

                val rawTs = dataMap.getLong("timestamp", 0)
                val ts = if (rawTs > 10_000_000_000L) rawTs / 1000L else rawTs
                val current = WearDataRepository.pcStats.value
                val hasRecentWifi = current.timestamp > 0L &&
                    (System.currentTimeMillis() / 1000L - current.timestamp) < 15L

                // Parse PC stats without wiping rich Wi-Fi-only fields when recent Wi-Fi stats exist
                val pcStats = PcStats(
                    hostname = dataMap.getString("pc_hostname", "CachyOS"),
                    cpuPercent = dataMap.getDouble("pc_cpu_pct", 0.0),
                    cpuTemp = dataMap.getDouble("pc_cpu_temp", 0.0),
                    cpuHistory = if (hasRecentWifi) current.cpuHistory else emptyList(),
                    ramPercent = dataMap.getDouble("pc_ram_pct", 0.0),
                    ramUsedGb = dataMap.getDouble("pc_ram_used_gb", 0.0),
                    ramTotalGb = dataMap.getDouble("pc_ram_total_gb", 0.0),
                    gpuPercent = dataMap.getDouble("pc_gpu_pct", 0.0),
                    gpuTemp = dataMap.getDouble("pc_gpu_temp", 0.0),
                    gpus = if (hasRecentWifi) current.gpus else emptyList(),
                    netDownMbps = if (hasRecentWifi) current.netDownMbps else 0.0,
                    netUpMbps = if (hasRecentWifi) current.netUpMbps else 0.0,
                    diskPercent = if (hasRecentWifi) current.diskPercent else 0.0,
                    diskFreeGb = if (hasRecentWifi) current.diskFreeGb else 0.0,
                    topProcesses = if (hasRecentWifi) current.topProcesses else emptyList(),
                    timestamp = ts
                )
                WearDataRepository.updatePcStats(this, pcStats)

                // Parse Phone stats
                val phoneStats = PhoneStats(
                    batteryLevel = dataMap.getInt("phone_battery", 0),
                    isCharging = dataMap.getBoolean("phone_is_charging", false),
                    chargeType = dataMap.getString("phone_charge_type", "Pilde"),
                    batteryTemperature = dataMap.getDouble("phone_temp", 0.0),
                    cpuPercent = dataMap.getDouble("phone_cpu_pct", 0.0),
                    ramPercent = dataMap.getDouble("phone_ram_pct", 0.0),
                    storageFreeGb = dataMap.getDouble("phone_storage_free_gb", 0.0),
                    timestamp = ts
                )
                WearDataRepository.updatePhoneStats(this, phoneStats)

                Log.d(TAG, "DataLayer update received: PC CPU ${pcStats.cpuPercent}% | Phone Batt ${phoneStats.batteryLevel}%")
            }
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path == PATH_BUILD_ALERT) {
            try {
                val json = JSONObject(String(messageEvent.data, Charsets.UTF_8))
                val rawBuildTs = json.optLong("timestamp", System.currentTimeMillis() / 1000)
                val buildTs = if (rawBuildTs > 10_000_000_000L) rawBuildTs / 1000L else rawBuildTs
                val buildEvent = BuildEvent(
                    command = json.optString("command", "Build"),
                    durationSeconds = json.optLong("duration_seconds", 0),
                    exitCode = json.optInt("exit_code", 0),
                    status = json.optString("status", "success"),
                    timestamp = buildTs,
                    message = json.optString("message", "")
                )
                WearDataRepository.updateBuildEvent(this, buildEvent)

                // Haptic feedback right to wrist (deduplicated with WifiPcPoller)!
                if (WearDataRepository.shouldAlertBuild(buildEvent)) {
                    if (buildEvent.status == "success") {
                        hapticManager.vibrateSuccess(
                            title = "✅ Derleme Başarılı",
                            message = "${buildEvent.command} (${buildEvent.durationSeconds}sn)"
                        )
                    } else {
                        hapticManager.vibrateError(
                            title = "❌ Derleme Hatası",
                            message = "${buildEvent.command} (${buildEvent.durationSeconds}sn)"
                        )
                    }
                    Log.d(TAG, "Haptic vibration triggered for build: ${buildEvent.command} (${buildEvent.status})")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error handling build alert message", e)
            }
        }
    }
}
