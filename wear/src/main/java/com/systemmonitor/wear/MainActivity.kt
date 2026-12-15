package com.systemmonitor.wear

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.foundation.pager.HorizontalPager
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.wear.compose.material3.*
import com.systemmonitor.wear.model.BuildEvent
import com.systemmonitor.wear.model.PcStats
import com.systemmonitor.wear.model.ProcessInfo
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var poller: WifiPcPoller

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 100)
        }
        poller = WifiPcPoller.getInstance(applicationContext)
        MonitorOngoingService.startIfEnabled(applicationContext)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                MonitorOngoingService.running.collectLatest { serviceRunning ->
                    if (!serviceRunning) {
                        coroutineScope {
                            launch { poller.run() }
                            launch { ProximityClient.pollLoop(applicationContext) }
                        }
                    }
                }
            }
        }

        setContent {
            MaterialTheme {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black),
                    contentAlignment = Alignment.Center
                ) {
                    WearSystemMonitorScreen(poller)
                }
            }
        }
    }
}

@Composable
fun WearSystemMonitorScreen(poller: WifiPcPoller) {
    val pagerState = rememberPagerState(pageCount = { 3 })

    Box(modifier = Modifier.fillMaxSize()) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize()
        ) { page ->
            when (page) {
                0 -> {
                    val pcStats by WearDataRepository.pcStats.collectAsState()
                    val lastBuild by WearDataRepository.lastBuild.collectAsState()
                    val connection by WearDataRepository.connection.collectAsState()
                    PcMonitorPage(pcStats, lastBuild, connection)
                }
                1 -> {
                    ProximityLockIntegratedPage()
                }
                2 -> {
                    val pcStats by WearDataRepository.pcStats.collectAsState()
                    ProcessKillerPage(pcStats, poller)
                }
            }
        }

        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            repeat(3) { index ->
                Box(
                    modifier = Modifier
                        .width(if (pagerState.currentPage == index) 10.dp else 4.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(if (pagerState.currentPage == index) Color.White else Color(0xFF3F3F46))
                )
            }
        }
    }
}

@Composable
fun SparklineBar(values: List<Float>, modifier: Modifier = Modifier) {
    if (values.size < 2) return
    Canvas(modifier = modifier) {
        val path = Path()
        val w = size.width
        val h = size.height
        val step = w / (values.size - 1).coerceAtLeast(1)
        values.forEachIndexed { idx, v ->
            val x = idx * step
            val y = h - (v.coerceIn(0f, 100f) / 100f) * h
            if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(
            path = path,
            color = Color.White,
            style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round)
        )
    }
}

@Composable
fun PcMonitorPage(pcStats: PcStats, lastBuild: BuildEvent?, connection: String?) {
    val context = LocalContext.current
    val nowBarActive by MonitorOngoingService.running.collectAsState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "${pcStats.hostname.uppercase()} • ${if (nowBarActive) "NOW BAR AÇIK" else "NOW BAR KAPALI"}",
            fontSize = 8.5.sp,
            color = if (nowBarActive) Color.White else Color(0xFFA1A1AA),
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clickable {
                if (nowBarActive) MonitorOngoingService.stop(context) else MonitorOngoingService.start(context)
            }
        )

        Spacer(modifier = Modifier.height(2.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "${pcStats.cpuPercent.toInt()}%",
                fontSize = 32.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White
            )
            Column(horizontalAlignment = Alignment.Start) {
                Text(
                    text = "${pcStats.cpuTemp.toInt()}°C",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFD4D4D8)
                )
                SparklineBar(
                    values = pcStats.cpuHistory,
                    modifier = Modifier.width(42.dp).height(10.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF141416))
                .border(1.dp, Color(0xFF27272A), RoundedCornerShape(12.dp))
                .padding(vertical = 5.dp),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("RAM", fontSize = 8.sp, color = Color(0xFFA1A1AA))
                Text("${pcStats.ramPercent.toInt()}%", fontSize = 11.sp, color = Color.White, fontWeight = FontWeight.Bold)
            }
            if (pcStats.gpus.isEmpty()) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("GPU", fontSize = 8.sp, color = Color(0xFFA1A1AA))
                    Text("${pcStats.gpuPercent.toInt()}%", fontSize = 11.sp, color = Color.White, fontWeight = FontWeight.Bold)
                }
            } else {
                pcStats.gpus.take(2).forEach { gpu ->
                    val label = if (gpu.kind == "integrated") "iGPU" else "dGPU"
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(label, fontSize = 8.sp, color = Color(0xFFA1A1AA))
                        Text(
                            text = if (gpu.sleeping) "Uyku" else "${gpu.percent.toInt()}%",
                            fontSize = 11.sp,
                            color = if (gpu.sleeping) Color(0xFF71717A) else Color.White,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(5.dp))

        val showRecentBuild = lastBuild != null &&
            lastBuild.timestamp > 0L &&
            (System.currentTimeMillis() / 1000L - lastBuild.timestamp) < 60L

        Text(
            text = if (showRecentBuild) "${lastBuild!!.command} (${lastBuild.durationSeconds}s)"
            else if (connection != null) "↓${pcStats.netDownMbps} ↑${pcStats.netUpMbps} MB/s • Disk ${pcStats.diskPercent.toInt()}%"
            else "PC Aranıyor…",
            fontSize = 8.5.sp,
            color = Color(0xFFA1A1AA),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun ProcessKillerPage(pcStats: PcStats, poller: WifiPcPoller) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingKill by remember { mutableStateOf<ProcessInfo?>(null) }

    LaunchedEffect(pendingKill) {
        if (pendingKill != null) {
            delay(3000L)
            pendingKill = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text("SÜREÇLER", fontSize = 9.5.sp, color = Color(0xFFA1A1AA), fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(modifier = Modifier.height(4.dp))

        if (pcStats.topProcesses.isEmpty()) {
            Text("Veri bekleniyor…", fontSize = 10.sp, color = Color(0xFFA1A1AA), maxLines = 1, overflow = TextOverflow.Ellipsis)
        } else {
            pcStats.topProcesses.take(3).forEach { proc ->
                val isConfirming = pendingKill?.pid == proc.pid
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (isConfirming) Color(0xFF3F1D1D) else Color(0xFF141416))
                        .border(1.dp, if (isConfirming) Color(0xFFEF4444) else Color(0xFF27272A), RoundedCornerShape(10.dp))
                        .clickable {
                            if (isConfirming) {
                                pendingKill = null
                                scope.launch {
                                    val msg = poller.killProcess(proc.pid, proc.name)
                                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                }
                            } else {
                                pendingKill = proc
                            }
                        }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(proc.name, fontSize = 9.5.sp, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            text = if (isConfirming) "Kapatmak için tekrar dokun" else "CPU ${proc.cpuPercent}% • RAM ${proc.memPercent}%",
                            fontSize = 7.5.sp,
                            color = if (isConfirming) Color(0xFFFCA5A5) else Color(0xFFA1A1AA),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text("✕", fontSize = 11.sp, color = if (isConfirming) Color(0xFFEF4444) else Color.White, fontWeight = FontWeight.Bold)
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(Color.White)
                .clickable {
                    scope.launch {
                        val msg = poller.killProcess(-999, "Gradle")
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                }
                .padding(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Text("Gradle Durdur", fontSize = 8.5.sp, color = Color.Black, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
fun ProximityLockIntegratedPage() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val st by ProximityClient.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = if (st.connected) "YAKINLIK • ${st.rssi} dBm (Eşik ${st.threshold})" else "YAKINLIK • PC Aranıyor",
            fontSize = 8.5.sp,
            color = Color(0xFFA1A1AA),
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF27272A))
                    .clickable {
                        scope.launch { ProximityClient.updateConfig(st.autoLock, st.threshold - 5) }
                    },
                contentAlignment = Alignment.Center
            ) {
                Text("−", fontSize = 14.sp, color = Color.White, fontWeight = FontWeight.Bold)
            }

            val bgColor = if (st.locked) Color(0xFF141416) else Color.White
            val txtColor = if (st.locked) Color.White else Color.Black
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(bgColor)
                    .border(1.5.dp, Color.White, CircleShape)
                    .clickable {
                        scope.launch {
                            val nextAction = if (st.locked) "unlock" else "lock"
                            val msg = ProximityClient.sendCommand(context, nextAction)
                            if (msg.isNotBlank()) {
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (st.locked) "KİLİTLİ" else "AÇIK",
                        fontSize = 12.sp,
                        color = txtColor,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (st.locked) "Aç" else "Kilitle",
                        fontSize = 8.sp,
                        color = if (st.locked) Color(0xFFA1A1AA) else Color(0xFF3F3F46)
                    )
                }
            }

            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF27272A))
                    .clickable {
                        scope.launch { ProximityClient.updateConfig(st.autoLock, st.threshold + 5) }
                    },
                contentAlignment = Alignment.Center
            ) {
                Text("+", fontSize = 14.sp, color = Color.White, fontWeight = FontWeight.Bold)
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (st.autoLock) Color.White else Color(0xFF141416))
                    .border(1.dp, Color(0xFF3F3F46), RoundedCornerShape(10.dp))
                    .clickable {
                        scope.launch { ProximityClient.updateConfig(!st.autoLock, st.threshold) }
                    }
                    .padding(vertical = 5.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (st.autoLock) "Oto-Kilit: AÇIK" else "Oto-Kilit: KAPALI",
                    fontSize = 8.sp,
                    color = if (st.autoLock) Color.Black else Color.White,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF141416))
                    .border(1.dp, Color(0xFF27272A), RoundedCornerShape(10.dp))
                    .clickable {
                        scope.launch {
                            val msg = ProximityClient.sendCommand(context, "suspend")
                            if (msg.isNotBlank()) {
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    .padding(horizontal = 9.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("Uyku", fontSize = 8.sp, color = Color.White, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
