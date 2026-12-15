package com.systemmonitor.wear

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import com.systemmonitor.wear.model.BuildEvent
import com.systemmonitor.wear.model.GpuInfo
import com.systemmonitor.wear.model.PcStats
import com.systemmonitor.wear.model.PhoneStats
import com.systemmonitor.wear.model.ProcessInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * Doğrudan Wi-Fi üzerinden masaüstü daemon'ından (/api/stats) veri çeker
 * ve saatten süreç sonlandırma (/api/kill) isteği gönderir.
 */
class WifiPcPoller(private val context: Context) {

    companion object {
        private const val TAG = "WifiPcPoller"
        private const val PORT = 8765
        private const val INTERVAL_MS = 3000L
        val HOSTS = listOf("192.168.1.111", "yms-cachyos-x8664.local")
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        @Volatile var activeHost: String = HOSTS.first()
        @Volatile private var instance: WifiPcPoller? = null

        fun getInstance(context: Context): WifiPcPoller {
            return instance ?: synchronized(this) {
                instance ?: WifiPcPoller(context.applicationContext).also { instance = it }
            }
        }
    }

    private val cm = context.getSystemService(ConnectivityManager::class.java)
    @Volatile private var wifiNetwork: Network? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var activeRunners = 0
    private val hapticManager = HapticAlertManager(context)
    private var lastBuildTs = -1L
    private var lastOverheatAlertMs = 0L
    private var notifiedFullCharge = false

    @Synchronized
    private fun requestWifi() {
        activeRunners++
        if (callback != null) return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { wifiNetwork = network }
            override fun onLost(network: Network) { if (wifiNetwork == network) wifiNetwork = null }
        }
        try {
            cm.requestNetwork(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                cb
            )
            callback = cb
        } catch (e: Exception) {
            Log.w(TAG, "Wi-Fi talebi başarısız", e)
        }
    }

    fun fetchImmediate(triggerAlerts: Boolean = false): Boolean {
        for (h in listOf(activeHost) + HOSTS.filter { it != activeHost }) {
            if (fetchOnce(h, triggerAlerts = triggerAlerts)) {
                activeHost = h
                WearDataRepository.setConnection("Wi-Fi • $h")
                return true
            }
        }
        return false
    }

    @Synchronized
    private fun releaseWifi() {
        activeRunners = (activeRunners - 1).coerceAtLeast(0)
        if (activeRunners > 0) return
        callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        callback = null
        wifiNetwork = null
        cachedClient?.let {
            it.dispatcher.executorService.shutdown()
            it.connectionPool.evictAll()
        }
        cachedClient = null
        cachedFor = null
    }

    private var cachedClient: OkHttpClient? = null
    private var cachedFor: Network? = null

    @Synchronized
    private fun client(): OkHttpClient {
        val net = wifiNetwork
        cachedClient?.let { if (cachedFor == net) return it }
        val oldClient = cachedClient
        val b = OkHttpClient.Builder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(2000, TimeUnit.MILLISECONDS)
        net?.let { b.socketFactory(it.socketFactory) }
        val newClient = b.build()
        cachedClient = newClient
        cachedFor = net
        oldClient?.let {
            it.dispatcher.executorService.shutdown()
            it.connectionPool.evictAll()
        }
        return newClient
    }

    suspend fun run() {
        requestWifi()
        try {
            var hostIndex = 0
            while (coroutineContext.isActive) {
                val host = HOSTS[hostIndex]
                val ok = withContext(Dispatchers.IO) { fetchOnce(host) }
                if (ok) activeHost = host
                WearDataRepository.setConnection(if (ok) "Wi-Fi • $host" else null)
                if (!ok) hostIndex = (hostIndex + 1) % HOSTS.size
                delay(INTERVAL_MS)
            }
        } finally {
            releaseWifi()
        }
    }

    suspend fun killProcess(pid: Int, name: String): String = withContext(Dispatchers.IO) {
        try {
            val body = JSONObject().put("pid", pid).toString().toRequestBody(JSON_MEDIA)
            val req = Request.Builder()
                .url("http://$activeHost:$PORT/api/kill")
                .post(body)
                .build()
            client().newCall(req).execute().use { res ->
                val json = JSONObject(res.body?.string() ?: "{}")
                val msg = json.optString("message", "$name sonlandırıldı")
                if (json.optString("status") == "ok") {
                    hapticManager.vibrateSuccess("🛑 Süreç Kapatıldı", msg, showNotification = false)
                } else {
                    hapticManager.vibrateError("⚠️ Kapatılamadı", msg, showNotification = false)
                }
                fetchOnce(activeHost, triggerAlerts = false)
                msg
            }
        } catch (e: Exception) {
            "Bağlantı hatası"
        }
    }

    private fun fetchOnce(host: String, triggerAlerts: Boolean = true): Boolean = try {
        val req = Request.Builder().url("http://$host:$PORT/api/stats").build()
        client().newCall(req).execute().use { res ->
            if (!res.isSuccessful) return false
            val root = JSONObject(res.body?.string() ?: return false)

            root.optJSONObject("pc")?.let { pc ->
                val cpuTemp = pc.optDouble("cpu_temp", 0.0)
                val cpuPct = pc.optDouble("cpu_percent", 0.0)
                val nowMs = System.currentTimeMillis()
                if (triggerAlerts && cpuTemp >= 85.0 && nowMs - lastOverheatAlertMs > 60_000L) {
                    lastOverheatAlertMs = nowMs
                    hapticManager.vibrateOverheat(
                        title = "🔥 PC Aşırı Isındı (${cpuTemp.toInt()}°C)",
                        message = "CPU: ${cpuPct.toInt()}% • Sıcaklık: ${cpuTemp}°C"
                    )
                }

                val history = pc.optJSONArray("cpu_history")?.let { arr ->
                    (0 until arr.length()).map { arr.optDouble(it, 0.0).toFloat() }
                } ?: emptyList()

                val topProcs = pc.optJSONArray("top_processes")?.let { arr ->
                    (0 until arr.length()).mapNotNull { i ->
                        arr.optJSONObject(i)?.let { p ->
                            ProcessInfo(
                                pid = p.optInt("pid", 0),
                                name = p.optString("name", "proc"),
                                cpuPercent = p.optDouble("cpu_percent", 0.0),
                                memPercent = p.optDouble("mem_percent", 0.0)
                            )
                        }
                    }
                } ?: emptyList()

                WearDataRepository.updatePcStats(
                    context,
                    PcStats(
                        hostname = pc.optString("hostname", "PC"),
                        cpuPercent = cpuPct,
                        cpuTemp = cpuTemp,
                        cpuHistory = history,
                        ramPercent = pc.optDouble("ram_percent", 0.0),
                        ramUsedGb = pc.optDouble("ram_used_gb", 0.0),
                        ramTotalGb = pc.optDouble("ram_total_gb", 0.0),
                        gpuPercent = pc.optDouble("gpu_percent", 0.0),
                        gpuTemp = pc.optDouble("gpu_temp", 0.0),
                        gpus = pc.optJSONArray("gpus")?.let { arr ->
                            (0 until arr.length()).mapNotNull { i ->
                                arr.optJSONObject(i)?.let { g ->
                                    GpuInfo(
                                        name = g.optString("name", "GPU"),
                                        kind = g.optString("kind", "discrete"),
                                        percent = g.optDouble("percent", 0.0),
                                        temp = g.optDouble("temp", 0.0),
                                        sleeping = g.optBoolean("sleeping", false)
                                    )
                                }
                            }
                        } ?: emptyList(),
                        netDownMbps = pc.optDouble("net_down_mbps", 0.0),
                        netUpMbps = pc.optDouble("net_up_mbps", 0.0),
                        diskPercent = pc.optDouble("disk_percent", 0.0),
                        diskFreeGb = pc.optDouble("disk_free_gb", 0.0),
                        topProcesses = topProcs,
                        timestamp = pc.optLong("timestamp", System.currentTimeMillis() / 1000)
                    )
                )
            }

            root.optJSONObject("phone")?.takeIf { it.has("battery_level") }?.let { ph ->
                val batt = ph.optInt("battery_level", 0)
                val charging = ph.optBoolean("is_charging", false)
                if (triggerAlerts && batt >= 100 && charging && !notifiedFullCharge) {
                    notifiedFullCharge = true
                    hapticManager.vibratePhoneCharged()
                } else if (batt < 99) {
                    notifiedFullCharge = false
                }
                WearDataRepository.updatePhoneStats(
                    context,
                    PhoneStats(
                        batteryLevel = batt,
                        isCharging = charging,
                        chargeType = ph.optString("charge_type", "Pilde"),
                        batteryTemperature = ph.optDouble("battery_temperature", 0.0),
                        cpuPercent = ph.optDouble("cpu_percent", 0.0),
                        ramPercent = ph.optDouble("ram_percent", 0.0),
                        storageFreeGb = ph.optDouble("storage_free_gb", 0.0),
                        timestamp = ph.optLong("timestamp", 0)
                    )
                )
            }

            root.optJSONObject("last_build")?.let { b ->
                val ts = b.optLong("timestamp", 0)
                val isFirstPoll = (lastBuildTs == -1L)
                if (ts != lastBuildTs) {
                    lastBuildTs = ts
                    val event = BuildEvent(
                        command = b.optString("command", "Build"),
                        durationSeconds = b.optLong("duration_seconds", 0),
                        exitCode = b.optInt("exit_code", 0),
                        status = b.optString("status", "success"),
                        timestamp = ts,
                        message = b.optString("message", "")
                    )
                    WearDataRepository.updateBuildEvent(context, event)
                    if (triggerAlerts && !isFirstPoll && ts > 0 && WearDataRepository.shouldAlertBuild(event)) {
                        if (event.status == "success") {
                            hapticManager.vibrateSuccess(
                                title = "✅ Derleme Başarılı",
                                message = "${event.command} (${event.durationSeconds}sn)"
                            )
                        } else {
                            hapticManager.vibrateError(
                                title = "❌ Derleme Hatası",
                                message = "${event.command} (${event.durationSeconds}sn)"
                            )
                        }
                    }
                }
            } ?: run { if (lastBuildTs == -1L) lastBuildTs = 0L }
            true
        }
    } catch (e: Exception) {
        Log.d(TAG, "$host erişilemedi: ${e.message}")
        false
    }
}
