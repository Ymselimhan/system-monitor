package com.systemmonitor.mobile

import android.content.Context
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.systemmonitor.model.BuildEvent
import com.systemmonitor.model.PcStats
import com.systemmonitor.model.PhoneStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

class WearBridgeManager(private val context: Context) {

    companion object {
        private const val TAG = "WearBridgeManager"
        const val PATH_DATA_SYNC = "/system_monitor/data"
        const val PATH_BUILD_ALERT = "/system_monitor/build_alert"
    }

    private val dataClient = Wearable.getDataClient(context)
    private val messageClient = Wearable.getMessageClient(context)
    private val nodeClient = Wearable.getNodeClient(context)

    suspend fun syncDataToWatch(pcStats: PcStats?, phoneStats: PhoneStats?) = withContext(Dispatchers.IO) {
        try {
            val putDataMapReq = PutDataMapRequest.create(PATH_DATA_SYNC).apply {
                dataMap.putLong("timestamp", System.currentTimeMillis())

                pcStats?.let {
                    dataMap.putString("pc_hostname", it.hostname)
                    dataMap.putDouble("pc_cpu_pct", it.cpuPercent)
                    dataMap.putDouble("pc_cpu_temp", it.cpuTemp)
                    dataMap.putDouble("pc_ram_pct", it.ramPercent)
                    dataMap.putDouble("pc_ram_used_gb", it.ramUsedGb)
                    dataMap.putDouble("pc_ram_total_gb", it.ramTotalGb)
                    dataMap.putDouble("pc_gpu_pct", it.gpuPercent)
                    dataMap.putDouble("pc_gpu_temp", it.gpuTemp)
                }

                phoneStats?.let {
                    dataMap.putInt("phone_battery", it.batteryLevel)
                    dataMap.putBoolean("phone_is_charging", it.isCharging)
                    dataMap.putString("phone_charge_type", it.chargeType)
                    dataMap.putDouble("phone_temp", it.batteryTemperature)
                    dataMap.putDouble("phone_cpu_pct", it.cpuPercent)
                    dataMap.putDouble("phone_ram_pct", it.ramPercent)
                    dataMap.putDouble("phone_storage_free_gb", it.storageFreeGb)
                }
            }

            val request = putDataMapReq.asPutDataRequest().setUrgent()
            Tasks.await(dataClient.putDataItem(request))
            Log.d(TAG, "Synced PC and Phone stats to Galaxy Watch DataLayer")
        } catch (e: Exception) {
            Log.w(TAG, "Error syncing data to Wear OS DataLayer: ${e.message}")
        }
    }

    suspend fun sendBuildAlertToWatch(event: BuildEvent) = withContext(Dispatchers.IO) {
        try {
            val json = JSONObject().apply {
                put("command", event.command)
                put("duration_seconds", event.durationSeconds)
                put("exit_code", event.exitCode)
                put("status", event.status)
                put("timestamp", event.timestamp)
                put("message", event.message)
            }
            val payload = json.toString().toByteArray(Charsets.UTF_8)

            val nodes: List<Node> = Tasks.await(nodeClient.connectedNodes)
            for (node in nodes) {
                Tasks.await(messageClient.sendMessage(node.id, PATH_BUILD_ALERT, payload))
                Log.d(TAG, "Sent build alert to watch node: ${node.displayName}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error sending build alert to watch: ${e.message}")
        }
    }
}
