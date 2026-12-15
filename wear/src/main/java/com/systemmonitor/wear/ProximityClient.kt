package com.systemmonitor.wear

import android.app.KeyguardManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.coroutineContext

data class ProximityState(
    val hostname: String = "yms-cachyos-x8664",
    val locked: Boolean = false,
    val rssi: Int = -48,
    val threshold: Int = -68,
    val autoLock: Boolean = true,
    val pauseMedia: Boolean = true,
    val connected: Boolean = false,
    val shuttingDown: Boolean = false
)

object ProximityClient {

    private const val PORT = 8765
    private val HOSTS = listOf("192.168.1.111", "yms-cachyos-x8664.local")
    private const val SECRET = "cachyos-galaxy-watch7-hmac-secret-2026"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val _state = MutableStateFlow(ProximityState())
    val state: StateFlow<ProximityState> = _state

    @Volatile private var activeHost = HOSTS.first()
    @Volatile private var lastLocked: Boolean? = null
    private val clientLock = Any()
    private var wifiNetwork: Network? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var activePollers = 0
    private var cachedClient: OkHttpClient? = null
    private var cachedFor: Network? = null

    private fun http(): OkHttpClient = synchronized(clientLock) {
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

    private fun hmacSha256(action: String, nonce: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(SECRET.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val bytes = mac.doFinal("$action:$nonce".toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    suspend fun pollLoop(context: Context) {
        val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        synchronized(clientLock) {
            activePollers++
            if (networkCallback == null) {
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        synchronized(clientLock) { wifiNetwork = network }
                    }
                    override fun onLost(network: Network) {
                        synchronized(clientLock) { if (wifiNetwork == network) wifiNetwork = null }
                    }
                }
                val registered = runCatching {
                    cm.requestNetwork(
                        NetworkRequest.Builder()
                            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                            .build(),
                        cb
                    )
                }.isSuccess
                if (registered) {
                    networkCallback = cb
                }
            }
        }
        try {
            var idx = 0
            var unreachableStreak = 0
            while (coroutineContext.isActive) {
                var ok = false
                for (offset in HOSTS.indices) {
                    val hIdx = (idx + offset) % HOSTS.size
                    val h = HOSTS[hIdx]
                    if (withContext(Dispatchers.IO) { fetchStatus(h) }) {
                        idx = hIdx
                        activeHost = h
                        ok = true
                        break
                    }
                }
                if (ok) {
                    unreachableStreak = 0
                    val cur = _state.value
                    val prev = lastLocked
                    if (prev != null && prev != cur.locked && cur.connected) {
                        vibrateConfirm(context, unlocked = !cur.locked)
                    }
                    lastLocked = cur.locked
                    delay(3000L)
                } else {
                    unreachableStreak++
                    _state.value = _state.value.copy(connected = false, shuttingDown = false)
                    val backoff = if (unreachableStreak > 4) 8000L else 3500L
                    delay(backoff)
                }
            }
        } finally {
            synchronized(clientLock) {
                activePollers = (activePollers - 1).coerceAtLeast(0)
                if (activePollers == 0) {
                    networkCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
                    networkCallback = null
                    wifiNetwork = null
                    cachedClient?.let {
                        it.dispatcher.executorService.shutdown()
                        it.connectionPool.evictAll()
                    }
                    cachedClient = null
                    cachedFor = null
                }
            }
        }
    }

    private fun fetchStatus(host: String): Boolean = try {
        val req = Request.Builder().url("http://$host:$PORT/api/proximity").build()
        http().newCall(req).execute().use { res ->
            if (!res.isSuccessful) return false
            val j = JSONObject(res.body?.string() ?: return false)
            val shuttingDown = j.optBoolean("shutting_down", false)
            _state.value = _state.value.copy(
                hostname = j.optString("hostname", "CachyOS"),
                locked = j.optBoolean("locked", false),
                rssi = j.optInt("rssi", -48),
                threshold = j.optInt("threshold", -68),
                autoLock = j.optBoolean("auto_lock", true),
                pauseMedia = j.optBoolean("pause_media", true),
                connected = !shuttingDown,
                shuttingDown = shuttingDown
            )
            true
        }
    } catch (_: Exception) {
        false
    }

    suspend fun sendCommand(context: Context, action: String): String = withContext(Dispatchers.IO) {
        if (action == "unlock") {
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            if (km?.isDeviceLocked == true) {
                return@withContext "Saat kilitli! Bileğinize takıp kilidi açın."
            }
        }
        try {
            val chBody = JSONObject().put("action", "challenge").toString().toRequestBody(JSON_MEDIA)
            val nonce = http().newCall(
                Request.Builder().url("http://$activeHost:$PORT/api/proximity").post(chBody).build()
            ).execute().use { res ->
                if (!res.isSuccessful) return@withContext "PC hatası (${res.code})"
                val n = JSONObject(res.body?.string() ?: "{}").optString("nonce", "")
                if (n.isBlank()) return@withContext "Doğrulama kodu alınamadı"
                n
            }

            val sig = hmacSha256(action, nonce)
            val cmdBody = JSONObject()
                .put("action", action)
                .put("nonce", nonce)
                .put("signature", sig)
                .toString()
                .toRequestBody(JSON_MEDIA)

            http().newCall(
                Request.Builder().url("http://$activeHost:$PORT/api/proximity").post(cmdBody).build()
            ).execute().use { res ->
                val bodyStr = res.body?.string() ?: "{}"
                val j = runCatching { JSONObject(bodyStr) }.getOrElse { JSONObject() }
                if (!res.isSuccessful) {
                    return@withContext j.optString("message", "Komut başarısız (${res.code})")
                }
                if (action == "lock" || action == "unlock") {
                    lastLocked = (action == "lock")
                }
                vibrateConfirm(context, action == "unlock")
                fetchStatus(activeHost)
                j.optString("message", "Tamamlandı")
            }
        } catch (_: Exception) {
            "PC bağlantı hatası"
        }
    }

    suspend fun updateConfig(
        autoLock: Boolean,
        threshold: Int,
        pauseMedia: Boolean = _state.value.pauseMedia
    ) = withContext(Dispatchers.IO) {
        try {
            val clampedThreshold = threshold.coerceIn(-99, -30)
            val body = JSONObject()
                .put("action", "config")
                .put("auto_lock", autoLock)
                .put("threshold", clampedThreshold)
                .put("pause_media", pauseMedia)
                .toString()
                .toRequestBody(JSON_MEDIA)
            http().newCall(
                Request.Builder().url("http://$activeHost:$PORT/api/proximity").post(body).build()
            ).execute().close()
            fetchStatus(activeHost)
        } catch (_: Exception) {}
    }

    fun vibrateConfirm(context: Context, unlocked: Boolean) {
        val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (unlocked) {
                vib?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 60, 50, 120), intArrayOf(0, 180, 0, 255), -1))
            } else {
                vib?.vibrate(VibrationEffect.createOneShot(140, 240))
            }
        }
    }
}
