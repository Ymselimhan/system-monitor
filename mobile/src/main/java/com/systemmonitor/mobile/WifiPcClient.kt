package com.systemmonitor.mobile

import android.util.Log
import com.systemmonitor.model.BuildEvent
import com.systemmonitor.model.GpuInfo
import com.systemmonitor.model.PcStats
import com.systemmonitor.model.PhoneStats
import com.systemmonitor.model.ProcessInfo
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Wi-Fi üzerinden masaüstü daemon'ına (port 8765) otomatik bağlanır:
 *  - /api/stats ile PC verisini çeker
 *  - /api/phone-status ile telefon pil verisini PC'ye yollar (saat buradan okur)
 * Bluetooth'a dokunmadan, uygulama açılır açılmaz çalışır.
 */
class WifiPcClient(
    private val onPcStatsReceived: (PcStats) -> Unit,
    private val onBuildEventReceived: (BuildEvent) -> Unit
) {
    companion object {
        private const val TAG = "WifiPcClient"
        private const val PORT = 8765
        val HOSTS = listOf("192.168.1.111", "yms-cachyos-x8664.local")
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }

    private var cachedHttp: OkHttpClient? = null

    @Synchronized
    private fun httpClient(): OkHttpClient {
        cachedHttp?.let { return it }
        return OkHttpClient.Builder()
            .connectTimeout(1500, TimeUnit.MILLISECONDS)
            .readTimeout(2000, TimeUnit.MILLISECONDS)
            .build()
            .also { cachedHttp = it }
    }

    @Synchronized
    private fun closeHttpClient() {
        cachedHttp?.let {
            it.dispatcher.executorService.shutdown()
            it.connectionPool.evictAll()
        }
        cachedHttp = null
    }

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private val _host = MutableStateFlow<String?>(null)
    val host: StateFlow<String?> = _host

    private var hostIndex = 0
    private var lastBuildTs = -1L
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val h = HOSTS[hostIndex]
                val ok = fetch(h)
                _isConnected.value = ok
                _host.value = if (ok) h else null
                if (!ok) hostIndex = (hostIndex + 1) % HOSTS.size
                delay(3000)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        _isConnected.value = false
        _host.value = null
        closeHttpClient()
    }

    private fun fetch(host: String): Boolean = try {
        httpClient().newCall(Request.Builder().url("http://$host:$PORT/api/stats").build()).execute().use { res ->
            if (!res.isSuccessful) return false
            val root = JSONObject(res.body?.string() ?: return false)
            root.optJSONObject("pc")?.let { pc ->
                val gpus = pc.optJSONArray("gpus")?.let { arr ->
                    (0 until arr.length()).mapNotNull { i ->
                        arr.optJSONObject(i)?.let { g ->
                            GpuInfo(
                                name = g.optString("name", "GPU"),
                                kind = g.optString("kind", "discrete"),
                                percent = g.optDouble("percent", 0.0),
                                temp = g.optDouble("temp", 0.0),
                                vramUsedMb = g.optDouble("vram_used_mb", 0.0),
                                vramTotalMb = g.optDouble("vram_total_mb", 0.0),
                                sleeping = g.optBoolean("sleeping", false)
                            )
                        }
                    }
                } ?: emptyList()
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
                onPcStatsReceived(
                    PcStats(
                        hostname = pc.optString("hostname", "Linux PC"),
                        cpuPercent = pc.optDouble("cpu_percent", 0.0),
                        cpuTemp = pc.optDouble("cpu_temp", 0.0),
                        cpuCores = pc.optInt("cpu_cores", 0),
                        cpuHistory = history,
                        ramPercent = pc.optDouble("ram_percent", 0.0),
                        ramUsedGb = pc.optDouble("ram_used_gb", 0.0),
                        ramTotalGb = pc.optDouble("ram_total_gb", 0.0),
                        gpuAvailable = pc.optBoolean("gpu_available", false),
                        gpuPercent = pc.optDouble("gpu_percent", 0.0),
                        gpuTemp = pc.optDouble("gpu_temp", 0.0),
                        gpus = gpus,
                        netDownMbps = pc.optDouble("net_down_mbps", 0.0),
                        netUpMbps = pc.optDouble("net_up_mbps", 0.0),
                        diskPercent = pc.optDouble("disk_percent", 0.0),
                        diskFreeGb = pc.optDouble("disk_free_gb", 0.0),
                        topProcesses = topProcs,
                        timestamp = pc.optLong("timestamp", System.currentTimeMillis() / 1000)
                    )
                )
            }
            root.optJSONObject("last_build")?.let { b ->
                val ts = b.optLong("timestamp", 0)
                // İlk bağlantıda eski olayı bildirim olarak gösterme, sadece kaydet
                if (lastBuildTs != -1L && ts != lastBuildTs) {
                    onBuildEventReceived(
                        BuildEvent(
                            command = b.optString("command", ""),
                            durationSeconds = b.optLong("duration_seconds", 0),
                            exitCode = b.optInt("exit_code", 0),
                            status = b.optString("status", "success"),
                            timestamp = ts,
                            message = b.optString("message", "")
                        )
                    )
                }
                lastBuildTs = ts
            } ?: run { if (lastBuildTs == -1L) lastBuildTs = 0 }
            true
        }
    } catch (e: Exception) {
        Log.d(TAG, "$host erişilemedi: ${e.message}")
        false
    }

    /** Telefon pil/sıcaklık verisini PC'ye gönderir; saat bu veriyi PC'den okur. */
    fun sendPhoneStats(stats: PhoneStats) {
        val h = _host.value ?: return
        try {
            val body = JSONObject().apply {
                put("battery_level", stats.batteryLevel)
                put("is_charging", stats.isCharging)
                put("charge_type", stats.chargeType)
                put("battery_temperature", stats.batteryTemperature)
                put("cpu_percent", stats.cpuPercent)
                put("ram_percent", stats.ramPercent)
                put("storage_free_gb", stats.storageFreeGb)
            }.toString().toRequestBody(JSON)
            httpClient().newCall(Request.Builder().url("http://$h:$PORT/api/phone-status").post(body).build())
                .execute().close()
        } catch (e: Exception) {
            Log.d(TAG, "Telefon verisi gönderilemedi: ${e.message}")
        }
    }

    suspend fun killProcess(pid: Int): String = withContext(Dispatchers.IO) {
        val h = _host.value ?: HOSTS.first()
        try {
            val body = JSONObject().put("pid", pid).toString().toRequestBody(JSON)
            httpClient().newCall(Request.Builder().url("http://$h:$PORT/api/kill").post(body).build()).execute().use { res ->
                val json = JSONObject(res.body?.string() ?: "{}")
                fetch(h)
                json.optString("message", "İşlem tamamlandı")
            }
        } catch (e: Exception) {
            "Bağlantı hatası"
        }
    }
}
