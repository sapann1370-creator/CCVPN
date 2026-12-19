package com.ccvpn.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private val Bg = Color(0xFF0B1120)
private val Panel = Color(0xFF172337)
private val Blue = Color(0xFF2563EB)
private val Muted = Color(0xFF94A3B8)
private val Green = Color(0xFF34D399)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { CcVpnApp() }
    }
}

@Composable
fun CcVpnApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var ready by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var connected by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("برای پیدا کردن سرور و اتصال، دکمه را بزنید.") }
    var configCount by remember { mutableIntStateOf(0) }
    var pendingQueue by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(context) {
        val saved = withContext(Dispatchers.IO) { ConfigStorage.load(context) }
        configCount = saved.size
        ready = true
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val queue = pendingQueue
        pendingQueue = null
        if (result.resultCode == Activity.RESULT_OK && !queue.isNullOrBlank()) {
            startSmartConnectService(context, queue)
            message = "جست‌وجو تمام شد؛ در حال آزمایش سرورها و اتصال خودکار..."
            busy = true
        } else {
            busy = false
            message = "مجوز VPN تأیید نشد؛ اتصال شروع نشد."
        }
    }

    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    CCVPNVpnService.ACTION_CONNECTION_STATUS -> {
                        val status = intent.getStringExtra("message").orEmpty()
                        message = status
                        connected = status.contains("وصل شد") || status.contains("تونل تأیید شد") ||
                            status.contains("اتصال برقرار شد")
                        if (status.contains("ناموفق") || status.contains("پیدا نشد")) busy = false
                        if (connected) busy = false
                    }
                    CCVPNVpnService.ACTION_SMART_CONNECT_FINISHED -> {
                        busy = false
                        message = intent.getStringExtra("message").orEmpty()
                        connected = intent.getBooleanExtra("connected", false)
                        scope.launch(Dispatchers.IO) {
                            val count = ConfigStorage.load(context ?: return@launch).size
                            withContext(Dispatchers.Main) { configCount = count }
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(CCVPNVpnService.ACTION_CONNECTION_STATUS)
            addAction(CCVPNVpnService.ACTION_SMART_CONNECT_FINISHED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }

    fun searchAndConnect() {
        if (busy || !ready) return
        // Lock synchronously before launching the coroutine. Otherwise two rapid
        // taps can enqueue two searches before Compose recomposes the disabled button.
        busy = true
        scope.launch {
            connected = false
            message = "در حال جست‌وجوی کانفیگ‌های عمومی..."
            try {
                // Prefer a recently verified local server before doing any network collection.
                // This makes repeat connections start immediately instead of waiting for feeds.
                val previous = withContext(Dispatchers.IO) { ConfigStorage.load(context) }
                val now = System.currentTimeMillis()
                val cachedCandidates = previous.asSequence()
                    .filter { SingBoxConfigBuilder.supports(it) }
                    .sortedWith(
                        compareBy<CollectedConfig> {
                            when {
                                it.vpnWorking == true && now - (it.vpnTestedAt ?: 0L) < 24L * 60L * 60L * 1000L -> 0
                                it.tcpReachable == true -> 1
                                it.vpnWorking == true -> 2
                                it.vpnWorking == null -> 3
                                else -> 4
                            }
                        }
                            .thenBy { if (it.vpnWorking == true) it.vpnLatencyMs ?: Long.MAX_VALUE else Long.MAX_VALUE }
                            .thenBy { it.tcpLatencyMs ?: Long.MAX_VALUE }
                    )
                    .take(3)
                    .toList()

                val merged = if (cachedCandidates.isNotEmpty()) {
                    message = "سرورهای سالم قبلی پیدا شدند؛ اتصال سریع در حال شروع است..."
                    previous
                } else {
                    message = "سرور ذخیره‌شده سالمی نیست؛ در حال جست‌وجوی منابع عمومی..."
                    val report = withContext(Dispatchers.IO) { ConfigCollector.collect() }
                    (report.configs + previous).distinctBy { it.stableKey }
                }
                configCount = merged.size
                if (merged.isEmpty()) error("هیچ کانفیگی از منابع عمومی دریافت نشد. کمی بعد دوباره تلاش کنید.")
                withContext(Dispatchers.IO) { ConfigStorage.save(context, merged) }

                val candidates = if (cachedCandidates.isNotEmpty()) cachedCandidates else
                    merged.asSequence()
                        .filter { SingBoxConfigBuilder.supports(it) }
                        .sortedWith(
                            compareBy<CollectedConfig> {
                                when {
                                    it.vpnWorking == true -> 0
                                    it.tcpReachable == true -> 1
                                    it.vpnWorking == null -> 2
                                    else -> 3
                                }
                            }
                                .thenByDescending { it.vpnTestedAt ?: 0L }
                                .thenBy { it.tcpLatencyMs ?: Long.MAX_VALUE }
                        )
                        .take(3)
                        .toList()

                val queue = JSONArray()
                candidates.forEach { item ->
                    runCatching {
                        queue.put(
                            JSONObject()
                                .put("id", item.stableKey)
                                .put("remark", item.remark)
                                .put("config", SingBoxConfigBuilder.build(item))
                        )
                    }
                }
                if (queue.length() == 0) error("کانفیگ قابل‌اتصال معتبری پیدا نشد.")
                val file = java.io.File(context.cacheDir, "ccvpn_smart_connect.json")
                withContext(Dispatchers.IO) { file.writeText(queue.toString(), Charsets.UTF_8) }
                val permissionIntent = VpnService.prepare(context)
                if (permissionIntent == null) {
                    startSmartConnectService(context, file.absolutePath)
                    message = "در حال اتصال با بهترین سرورهای ذخیره‌شده..."
                } else {
                    pendingQueue = file.absolutePath
                    permissionLauncher.launch(permissionIntent)
                }
            } catch (error: Exception) {
                busy = false
                message = error.message ?: "جست‌وجو و اتصال ناموفق بود."
            }
        }
    }

    fun disconnect() {
        val intent = Intent(context, CCVPNVpnService::class.java).setAction(CCVPNVpnService.ACTION_STOP)
        runCatching { context.startService(intent) }
        connected = false
        busy = false
        message = "درخواست قطع اتصال ارسال شد."
    }

    MaterialTheme(colorScheme = darkColorScheme(
        background = Bg, surface = Panel, primary = Blue,
        secondary = Green, onBackground = Color.White, onSurface = Color.White
    )) {
        Surface(modifier = Modifier.fillMaxSize(), color = Bg) {
            Column(
                modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Surface(color = Blue, shape = RoundedCornerShape(20.dp)) {
                    Icon(Icons.Default.Shield, contentDescription = null,
                        modifier = Modifier.padding(18.dp).size(42.dp), tint = Color.White)
                }
                Spacer(Modifier.height(18.dp))
                Text("CCVPN", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
                Text("جست‌وجو و اتصال خودکار", color = Muted, fontSize = 14.sp)
                Spacer(Modifier.height(34.dp))
                Surface(
                    onClick = { searchAndConnect() },
                    enabled = ready && !busy,
                    shape = CircleShape,
                    color = Color(0xFF142B50),
                    border = androidx.compose.foundation.BorderStroke(3.dp, Blue),
                    modifier = Modifier.size(190.dp)
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center) {
                        if (busy) {
                            CircularProgressIndicator(color = Green, modifier = Modifier.size(44.dp))
                        } else {
                            Icon(Icons.Default.PowerSettingsNew, contentDescription = null,
                                tint = Color(0xFF60A5FA), modifier = Modifier.size(52.dp))
                        }
                        Spacer(Modifier.height(10.dp))
                        Text(if (busy) "در حال جست‌وجو" else "پیدا کن و وصل شو",
                            color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    }
                }
                Spacer(Modifier.height(28.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Panel),
                    shape = RoundedCornerShape(18.dp)
                ) {
                    Column(Modifier.fillMaxWidth().padding(18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(if (connected) "اتصال برقرار است" else "وضعیت",
                            color = if (connected) Green else Muted, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(8.dp))
                        Text(message, color = Color.White, fontSize = 13.sp)
                        Spacer(Modifier.height(8.dp))
                        Text("کانفیگ‌های ذخیره‌شده: $configCount",
                            color = Muted, fontSize = 11.sp)
                    }
                }
                Spacer(Modifier.height(16.dp))
                OutlinedButton(
                    onClick = { disconnect() },
                    enabled = connected || busy,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("قطع اتصال") }
                Spacer(Modifier.height(12.dp))
                Text("برای اتصال، یک‌بار جست‌وجو را بزنید؛ CCVPN سرورها را بررسی می‌کند و اولین تونل سالم را انتخاب می‌کند.",
                    color = Muted, fontSize = 11.sp)
            }
        }
    }
}

private fun startSmartConnectService(context: Context, path: String) {
    val intent = Intent(context, CCVPNVpnService::class.java).apply {
        action = CCVPNVpnService.ACTION_SMART_CONNECT
        putExtra(CCVPNVpnService.EXTRA_CONFIGS_FILE, path)
    }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
    else context.startService(intent)
}
