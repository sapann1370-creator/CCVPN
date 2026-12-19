package com.ccvpn.app

import android.app.Activity
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.provider.OpenableColumns
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private val Bg = Color(0xFF0B1120)
private val Panel = Color(0xFF172337)
private val Blue = Color(0xFF2563EB)
private val Muted = Color(0xFF94A3B8)
private val Green = Color(0xFF34D399)
private val udpCapableProtocols = setOf("HYSTERIA2", "TUIC", "WIREGUARD", "OPENVPN")

private fun canAttemptVpn(config: CollectedConfig): Boolean =
    SingBoxConfigBuilder.supports(config)

private fun countryKey(config: CollectedConfig): String =
    config.countryCode?.takeIf { it.isNotBlank() }
        ?: config.countryName?.takeIf { it.isNotBlank() }
        ?: "متفرقه"

private const val VPN_RESULT_MAX_AGE_MS = 24L * 60L * 60L * 1000L

private fun hasFreshVpnResult(config: CollectedConfig): Boolean {
    val testedAt = config.vpnTestedAt ?: return false
    val age = System.currentTimeMillis() - testedAt
    return age in 0..VPN_RESULT_MAX_AGE_MS
}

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
    var libboxReadyState by remember { mutableStateOf(CCVPNApplication.libboxReady) }
    var libboxInitErrorState by remember { mutableStateOf(CCVPNApplication.libboxInitError) }
    LaunchedEffect(Unit) {
        while (!libboxReadyState && libboxInitErrorState == null) {
            delay(150)
            libboxReadyState = CCVPNApplication.libboxReady
            libboxInitErrorState = CCVPNApplication.libboxInitError
        }
    }
    var selectedTab by remember { mutableStateOf(0) }
    var configs by remember { mutableStateOf(emptyList<CollectedConfig>()) }
    var storageReady by remember { mutableStateOf(false) }
    var savingProfiles by remember { mutableStateOf(false) }
    LaunchedEffect(context) {
        configs = withContext(Dispatchers.IO) { ConfigStorage.load(context) }
        storageReady = true
    }
    var collecting by remember { mutableStateOf(false) }
    var collectMessage by remember { mutableStateOf("برای دریافت کانفیگ‌های عمومی، دکمه زیر را بزنید.") }
    var auditing by remember { mutableStateOf(false) }
    var auditMessage by remember { mutableStateOf("پس از دریافت کانفیگ‌ها، بررسی اولیه سرورها را اجرا کنید.") }
    var connectionMessage by remember { mutableStateOf("برای اتصال، ابتدا کانفیگ‌ها را دریافت و بررسی کنید.") }
    var pendingConfig by remember { mutableStateOf<String?>(null) }
    var pendingBenchmark by remember { mutableStateOf<String?>(null) }
    var pendingOpenVpn by remember { mutableStateOf<CollectedConfig?>(null) }
    var openVpnUsername by remember { mutableStateOf("") }
    var openVpnPassword by remember { mutableStateOf("") }
    var benchmarkMessage by remember { mutableStateOf("آزمون واقعی سرعت تا ۱۰۰ سرور؛ مصرف داده می‌تواند تا حدود ۱۰۰ مگابایت باشد.") }
    var benchmarking by remember { mutableStateOf(false) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    CCVPNVpnService.ACTION_BENCHMARK_PROGRESS -> {
                        benchmarking = true
                        benchmarkMessage = intent.getStringExtra("message").orEmpty()
                    }
                    CCVPNVpnService.ACTION_BENCHMARK_FINISHED -> {
                        benchmarking = false
                        benchmarkMessage = intent.getStringExtra("message").orEmpty()
                        val appContext = context ?: return
                        scope.launch(Dispatchers.IO) {
                            val loaded = ConfigStorage.load(appContext)
                            withContext(Dispatchers.Main) { configs = loaded }
                        }
                    }
                    CCVPNVpnService.ACTION_CONNECTION_STATUS -> {
                        connectionMessage = intent.getStringExtra("message").orEmpty()
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(CCVPNVpnService.ACTION_BENCHMARK_PROGRESS)
            addAction(CCVPNVpnService.ACTION_BENCHMARK_FINISHED)
            addAction(CCVPNVpnService.ACTION_CONNECTION_STATUS)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    fun saveImportedProfile(imported: CollectedConfig) {
        SingBoxConfigBuilder.build(imported)
        val previous = configs
        val updated = previous.filterNot { it.stableKey == imported.stableKey } + imported
        configs = updated
        savingProfiles = true
        scope.launch(Dispatchers.IO) {
            val saveResult = runCatching { ConfigStorage.save(context, updated) }
            withContext(Dispatchers.Main) {
                savingProfiles = false
                if (saveResult.isFailure) {
                    configs = previous
                    collectMessage = "ذخیره‌سازی رمزنگاری‌شده ناموفق بود؛ پروفایل جدید ذخیره نشد."
                }
            }
        }
        collectMessage = "پروفایل " + imported.protocol + " وارد شد؛ برای بررسی و رتبه‌بندی، آزمون اولیه و سپس آزمون واقعی تونل را اجرا کنید."
    }
    val profileImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            collectMessage = "در حال خواندن پروفایل..."
            scope.launch(Dispatchers.IO) {
                try {
                    val raw = context.contentResolver.openInputStream(uri)?.use { input ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        var total = 0
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            require(total <= 512 * 1024) { "حجم پروفایل بیش از ۵۱۲ کیلوبایت است" }
                            output.write(buffer, 0, count)
                        }
                        output.toString("UTF-8")
                    } ?: error("خواندن فایل ممکن نشد")
                    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                        ?: uri.lastPathSegment.orEmpty()
                    val imported = VpnProfileImporter.parse(raw, name)
                    val needsCredentials = imported.protocol == "OPENVPN" &&
                        Regex("(?im)^\\s*auth-user-pass(?:\\s+.*)?$").containsMatchIn(raw)
                    withContext(Dispatchers.Main) {
                        if (needsCredentials) {
                            pendingOpenVpn = imported
                            openVpnUsername = ""
                            openVpnPassword = ""
                            collectMessage = "این پروفایل OpenVPN به اطلاعات ورود نیاز دارد."
                        } else {
                            saveImportedProfile(imported)
                        }
                    }
                } catch (error: Exception) {
                    withContext(Dispatchers.Main) {
                        collectMessage = "وارد کردن پروفایل ناموفق بود: " + (error.message ?: "فایل نامعتبر")
                    }
                }
            }
        }
    }
    val vpnPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val benchmark = pendingBenchmark
        val config = pendingConfig
        if (result.resultCode == Activity.RESULT_OK && !benchmark.isNullOrBlank()) {
            val intent = Intent(context, CCVPNVpnService::class.java).apply {
                action = CCVPNVpnService.ACTION_BENCHMARK
                putExtra(CCVPNVpnService.EXTRA_CONFIGS_FILE, benchmark)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
            benchmarking = true
            benchmarkMessage = "آزمون شروع شد؛ وضعیت پیشرفت در اعلان CCVPN نمایش داده می‌شود."
        } else if (result.resultCode == Activity.RESULT_OK && !config.isNullOrBlank()) {
            val intent = Intent(context, CCVPNVpnService::class.java).apply {
                action = CCVPNVpnService.ACTION_START
                putExtra(CCVPNVpnService.EXTRA_CONFIG, config)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
            connectionMessage = "درخواست اتصال ارسال شد؛ نتیجه راه‌اندازی در اعلان CCVPN نمایش داده می‌شود."
        } else {
            if (!benchmark.isNullOrBlank()) {
                benchmarkMessage = "مجوز VPN صادر نشد؛ آزمون شروع نشد."
                benchmarking = false
            } else {
                connectionMessage = "مجوز VPN صادر نشد؛ اتصال شروع نشد."
            }
        }
        pendingConfig = null
        pendingBenchmark = null
    }
    fun connectToServer(candidate: CollectedConfig, preparedConfig: String? = null) {
        val config = preparedConfig ?: runCatching { SingBoxConfigBuilder.build(candidate) }.getOrElse {
            connectionMessage = "ساخت تنظیمات این سرور ناموفق بود."
            return
        }
        try {
            pendingConfig = config
            val permissionIntent = VpnService.prepare(context)
            if (permissionIntent == null) {
                val intent = Intent(context, CCVPNVpnService::class.java).apply {
                    action = CCVPNVpnService.ACTION_START
                    putExtra(CCVPNVpnService.EXTRA_CONFIG, config)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
                connectionMessage = "درخواست اتصال به " + candidate.remark + " ارسال شد."
                pendingConfig = null
            } else {
                connectionMessage = "در انتظار تأیید مجوز اتصال VPN..."
                vpnPermissionLauncher.launch(permissionIntent)
            }
        } catch (error: Exception) {
            pendingConfig = null
            connectionMessage = "شروع اتصال ناموفق بود (" + error.javaClass.simpleName + ")"
        }
    }

    fun startVpn() {
        val candidates = configs.filter { canAttemptVpn(it) }
        val ordered = (candidates.filter { it.vpnWorking == true && it.vpnDownloadMbps != null && hasFreshVpnResult(it) }
            .sortedByDescending { it.vpnDownloadMbps ?: -1.0 } +
            candidates.filter { it.vpnWorking != true || !hasFreshVpnResult(it) }
                .sortedBy { it.tcpLatencyMs ?: Long.MAX_VALUE })
            .distinctBy { it.stableKey }
        var prepared: Pair<CollectedConfig, String>? = null
        for (item in ordered) {
            val built = runCatching { SingBoxConfigBuilder.build(item) }.getOrNull()
            if (built != null) {
                prepared = item to built
                break
            }
        }
        val candidate = prepared?.first
        val config = prepared?.second
        if (candidate == null || config == null) {
            connectionMessage = "هیچ کانفیگ پشتیبانی‌شده‌ای برای اتصال معتبر نیست."
            return
        }
        connectToServer(candidate, config)
    }
    fun startBenchmark(country: String? = null) {
        val candidates = configs.filter { canAttemptVpn(it) && (country == null || countryKey(it) == country) }
            .distinctBy { it.stableKey }
            .sortedWith(compareBy<CollectedConfig> { it.tcpLatencyMs ?: Long.MAX_VALUE }.thenBy { it.remark })
        if (candidates.isEmpty()) {
            benchmarkMessage = if (country == null) "هیچ کانفیگ پشتیبانی‌شده‌ای برای آزمون وجود ندارد."
                else "در این کشور کانفیگ پشتیبانی‌شده‌ای برای آزمون پیدا نشد."
            return
        }
        benchmarking = true
        benchmarkMessage = "در حال آماده‌سازی آزمون ${candidates.size} سرور..."
        scope.launch {
            try {
                val array = JSONArray()
                var skipped = 0
                candidates.forEach { item ->
                    try {
                        array.put(JSONObject().put("id", item.stableKey).put("remark", item.remark)
                            .put("config", SingBoxConfigBuilder.build(item)))
                    } catch (_: Exception) { skipped++ }
                }
                require(array.length() > 0) { "هیچ‌یک از کانفیگ‌ها برای ساخت تنظیمات sing-box معتبر نبود" }
                val raw = array.toString()
                require(raw.length <= 24 * 1024 * 1024) { "حجم صف آزمون بیش از ۲۴ مگابایت است" }
                val queueFile = java.io.File(context.cacheDir, "ccvpn_benchmark_queue.json")
                withContext(Dispatchers.IO) { queueFile.writeText(raw, Charsets.UTF_8) }
                pendingBenchmark = queueFile.absolutePath
                val permissionIntent = VpnService.prepare(context)
                if (permissionIntent == null) {
                    val intent = Intent(context, CCVPNVpnService::class.java).apply {
                        action = CCVPNVpnService.ACTION_BENCHMARK
                        putExtra(CCVPNVpnService.EXTRA_CONFIGS_FILE, queueFile.absolutePath)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent) else context.startService(intent)
                    benchmarkMessage = "آزمون واقعی ${array.length()} سرور شروع شد؛ $skipped کانفیگ نامعتبر کنار گذاشته شد."
                    pendingBenchmark = null
                } else {
                    vpnPermissionLauncher.launch(permissionIntent)
                }
            } catch (error: Exception) {
                pendingBenchmark = null
                benchmarking = false
                benchmarkMessage = "آماده‌سازی آزمون ناموفق بود: " + (error.message ?: error.javaClass.simpleName)
            }
        }
    }
    fun stopVpn() {
        val intent = Intent(context, CCVPNVpnService::class.java).setAction(CCVPNVpnService.ACTION_STOP)
        context.startService(intent)
        connectionMessage = "درخواست قطع اتصال ارسال شد."
    }
    MaterialTheme(
        colorScheme = darkColorScheme(
            background = Bg,
            surface = Panel,
            primary = Blue,
            secondary = Green,
            onBackground = Color.White,
            onSurface = Color.White
        )
    ) {
        Scaffold(
            containerColor = Bg,
            bottomBar = {
                NavigationBar(containerColor = Panel, contentColor = Color.White) {
                    val items = listOf("خانه", "کشورها", "برترین‌ها", "تنظیمات")
                    val icons = listOf(Icons.Default.Home, Icons.Default.Public, Icons.Default.EmojiEvents, Icons.Default.Settings)
                    items.forEachIndexed { index, label ->
                        NavigationBarItem(
                            selected = selectedTab == index,
                            onClick = { selectedTab = index },
                            icon = { Icon(icons[index], contentDescription = label) },
                            label = { Text(label, fontSize = 10.sp) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = Color.White,
                                indicatorColor = Blue,
                                unselectedIconColor = Muted,
                                selectedTextColor = Color.White,
                                unselectedTextColor = Muted
                            )
                        )
                    }
                }
            }
        ) { padding ->
            when (selectedTab) {
                0 -> HomeScreen(
                    padding, configs, storageReady, savingProfiles, collecting, collectMessage, auditing, auditMessage, connectionMessage,
                    benchmarkMessage, benchmarking, onBenchmark = { startBenchmark() },
                    onImportProfile = { profileImportLauncher.launch(arrayOf("*/*")) },
                    onConnect = { startVpn() }, onDisconnect = { stopVpn() },
                    onCollect = {
                        scope.launch {
                            collecting = true
                            collectMessage = "در حال دریافت از منابع عمومی..."
                            try {
                                val report = ConfigCollector.collect()
                                if (report.configs.isNotEmpty()) {
                                    val previous = configs.associateBy { it.stableKey }
                                    val mergedRemote = report.configs.map { fresh ->
                                        val old = previous[fresh.stableKey] ?: return@map fresh
                                        fresh.copy(
                                            ipAddress = old.ipAddress,
                                            countryName = old.countryName,
                                            countryCode = old.countryCode ?: fresh.countryCode,
                                            tcpLatencyMs = old.tcpLatencyMs,
                                            tcpReachable = old.tcpReachable,
                                            lastTestAt = old.lastTestAt,
                                            vpnLatencyMs = old.vpnLatencyMs,
                                            vpnDownloadMbps = old.vpnDownloadMbps,
                                            vpnWorking = old.vpnWorking,
                                            vpnTestedAt = old.vpnTestedAt
                                        )
                                    }
                                    val remoteKeys = mergedRemote.map { it.stableKey }.toSet()
                                    val merged = mergedRemote + configs.filter { it.source == "local-import" && it.stableKey !in remoteKeys }
                                    configs = merged
                                    withContext(Dispatchers.IO) { ConfigStorage.save(context, merged) }
                                    collectMessage = "${report.configs.size} کانفیگ ذخیره شد | منابع موفق: ${report.successfulSources} | ناموفق: ${report.failedSources} | بدون کانفیگ: ${report.emptySources}؛ هنوز تست نشده‌اند."
                                } else {
                                    collectMessage = "کانفیگ تازه‌ای پیدا نشد | منابع موفق: ${report.successfulSources} | ناموفق: ${report.failedSources}؛ فهرست قبلی حفظ شد."
                                }
                            } catch (_: Exception) {
                                collectMessage = "دریافت ناموفق بود؛ اتصال اینترنت را بررسی کنید."
                            } finally {
                                collecting = false
                            }
                        }
                    },
                    onAudit = {
                        scope.launch {
                            auditing = true
                            auditMessage = "در حال بررسی اتصال TCP و تشخیص کشور؛ این بررسی اتصال کامل VPN نیست..."
                            try {
                                val checked = ServerDiagnostics.audit(context, configs)
                                configs = checked
                                withContext(Dispatchers.IO) { ConfigStorage.save(context, checked) }
                                val reachable = checked.count { it.tcpReachable == true }
                                val countries = checked.count { !it.countryCode.isNullOrBlank() }
                                auditMessage = "بررسی شد: ${checked.size} | پاسخ TCP: $reachable | دارای کد کشور: $countries | سرعت دانلود VPN هنوز اندازه‌گیری نشده است."
                            } catch (_: Exception) {
                                auditMessage = "بررسی سرورها کامل نشد؛ اتصال اینترنت را بررسی کنید."
                            } finally {
                                auditing = false
                            }
                        }
                    }
                )
                1 -> CountriesScreen(padding, configs, benchmarking, onBenchmarkCountry = { key -> startBenchmark(key) }, onConnect = { selected -> connectToServer(selected) })
                2 -> TopScreen(padding, configs, storageReady && !savingProfiles && !collecting && !auditing && !benchmarking) { selected -> connectToServer(selected) }
                else -> SettingsScreen(padding, libboxReadyState, libboxInitErrorState)
            }
            pendingOpenVpn?.let { profile ->
                AlertDialog(
                    onDismissRequest = {
                        pendingOpenVpn = null
                        openVpnUsername = ""
                        openVpnPassword = ""
                    },
                    title = { Text("اطلاعات ورود OpenVPN") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("این فایل برای اتصال به نام‌کاربری و رمز عبور نیاز دارد. اطلاعات فقط به‌صورت رمزنگاری‌شده روی گوشی ذخیره می‌شوند.")
                            OutlinedTextField(
                                value = openVpnUsername,
                                onValueChange = { openVpnUsername = it },
                                label = { Text("نام کاربری") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = openVpnPassword,
                                onValueChange = { openVpnPassword = it },
                                label = { Text("رمز عبور") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            val username = openVpnUsername.trim()
                            val password = openVpnPassword
                            if (username.isBlank() || password.isBlank()) {
                                collectMessage = "نام کاربری و رمز عبور را وارد کنید."
                            } else {
                                try {
                                    saveImportedProfile(profile.copy(authUsername = username, authPassword = password))
                                    pendingOpenVpn = null
                                    openVpnUsername = ""
                                    openVpnPassword = ""
                                } catch (error: Exception) {
                                    collectMessage = "ذخیره پروفایل ناموفق بود: " + (error.message ?: "خطای نامشخص")
                                }
                            }
                        }) { Text("ذخیره پروفایل") }
                    },
                    dismissButton = {
                        TextButton(onClick = {
                            pendingOpenVpn = null
                            openVpnUsername = ""
                            openVpnPassword = ""
                        }) { Text("انصراف") }
                    }
                )
            }
        }
    }
}

@Composable
private fun HomeScreen(padding: PaddingValues, configs: List<CollectedConfig>, storageReady: Boolean, savingProfiles: Boolean, collecting: Boolean, collectMessage: String, auditing: Boolean, auditMessage: String, connectionMessage: String, benchmarkMessage: String, benchmarking: Boolean, onBenchmark: () -> Unit, onImportProfile: () -> Unit, onConnect: () -> Unit, onDisconnect: () -> Unit, onCollect: () -> Unit, onAudit: () -> Unit) {
    val bestServer = configs.filter { it.vpnWorking == true && it.vpnDownloadMbps != null && hasFreshVpnResult(it) }
        .maxByOrNull { it.vpnDownloadMbps ?: -1.0 }
    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        item { Spacer(Modifier.height(24.dp)) }
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Surface(color = Blue, shape = RoundedCornerShape(14.dp)) {
                    Icon(Icons.Default.Shield, null, Modifier.padding(12.dp), tint = Color.White)
                }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text("CCVPN", fontSize = 25.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Text("SMART VPN", fontSize = 10.sp, color = Muted, letterSpacing = 2.sp)
                }
                Spacer(Modifier.weight(1f))
                Icon(Icons.Default.Settings, null, tint = Muted)
            }
        }
        item { if (!storageReady) Text("در حال بارگذاری امن کانفیگ‌های ذخیره‌شده...", color = Muted, fontSize = 11.sp) }
        item { Spacer(Modifier.height(44.dp)) }
        item { Text("وضعیت اتصال", color = Muted, fontSize = 14.sp) }
        item {
            Text(
                "اتصال با هسته sing-box",
                color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold
            )
        }
        item { Text("کانفیگ‌های عمومی ناشناس‌اند؛ آزمون سرعت، هر سرور را با تونل واقعی و دانلود آزمایشی ۱ مگابایتی بررسی می‌کند. بعضی پروتکل‌ها فقط UDP دارند و با TCP سنجیده نمی‌شوند.", color = Muted, fontSize = 11.sp) }
        item { Spacer(Modifier.height(26.dp)) }
        item {
            Surface(
                onClick = onConnect,
                enabled = storageReady && !savingProfiles && !benchmarking && !collecting && !auditing && configs.any { canAttemptVpn(it) },
                shape = CircleShape,
                color = Color(0xFF142B50),
                border = androidx.compose.foundation.BorderStroke(3.dp, Blue),
                modifier = Modifier.size(174.dp)
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Icon(Icons.Default.PowerSettingsNew, null, tint = Color(0xFF60A5FA), modifier = Modifier.size(54.dp))
                    Text("اتصال", color = Muted, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Text("بهترین سرور", color = Muted, fontSize = 11.sp)
                }
            }
        }
        item {
            Text(connectionMessage, color = Muted, fontSize = 11.sp)
            Spacer(Modifier.height(8.dp))
            OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) { Text(if (benchmarking) "توقف آزمون و قطع اتصال" else "قطع اتصال") }
        }
        item { Spacer(Modifier.height(20.dp)) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                MetricCard("پاسخ آزمون", "${bestServer?.vpnLatencyMs?.toString() ?: "--"} ms", Modifier.weight(1f))
                MetricCard("سرعت دانلود", "${bestServer?.vpnDownloadMbps?.let { "%.2f".format(java.util.Locale.US, it) } ?: "--"} Mbps", Modifier.weight(1f))
            }
        }
        item { Spacer(Modifier.height(14.dp)) }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("بهترین سرور", color = Muted, fontSize = 12.sp)
                    Spacer(Modifier.height(8.dp))
                    Text(bestServer?.remark ?: "هنوز سروری آزمون موفق نداشته است", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text(bestServer?.let { "${it.countryName ?: it.countryCode ?: "کشور نامشخص"} · ${"%.2f".format(java.util.Locale.US, it.vpnDownloadMbps ?: 0.0)} Mbps" } ?: "پس از آزمون واقعی تونل نمایش داده می‌شود", color = Muted, fontSize = 11.sp)
                }
            }
        }
        item { Spacer(Modifier.height(14.dp)) }
        item {
            Button(
                onClick = onCollect,
                enabled = storageReady && !savingProfiles && !collecting && !auditing && !benchmarking,
                modifier = Modifier.fillMaxWidth().height(54.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Default.Refresh, null)
                Spacer(Modifier.width(8.dp))
                Text(if (collecting) "در حال جمع‌آوری..." else "دریافت کانفیگ‌های عمومی")
            }
        }
        item {
            Spacer(Modifier.height(10.dp))
            Text(collectMessage, color = Muted, fontSize = 12.sp)
        }
        item {
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = onAudit,
                enabled = storageReady && !savingProfiles && !auditing && !collecting && !benchmarking && configs.isNotEmpty(),
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Default.Speed, null)
                Spacer(Modifier.width(8.dp))
                Text(if (auditing) "در حال بررسی..." else "بررسی کشور و دسترسی اولیه سرورها")
            }
            Spacer(Modifier.height(8.dp))
            Text(auditMessage, color = Muted, fontSize = 11.sp)
            Text("پاسخ ندادن TCP برای پروتکل‌های UDP مثل WireGuard، Hysteria2 و TUIC به معنی خرابی قطعی نیست؛ آزمون واقعی تونل معیار اصلی است.", color = Muted, fontSize = 10.sp)
        }
        item {
            OutlinedButton(onClick = onImportProfile, enabled = storageReady && !savingProfiles && !collecting && !auditing && !benchmarking, modifier = Modifier.fillMaxWidth()) {
                Text("وارد کردن فایل WireGuard / OpenVPN")
            }
        }
        item {
            OutlinedButton(onClick = onBenchmark, enabled = storageReady && !savingProfiles && !benchmarking && !collecting && !auditing && configs.any { canAttemptVpn(it) }, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.Speed, null)
                Spacer(Modifier.width(8.dp))
                Text(if (benchmarking) "در حال آزمون واقعی سرورها..." else "آزمون واقعی سرعت تا ۱۰۰ سرور")
            }
            Text(benchmarkMessage, color = Muted, fontSize = 11.sp)
            Text("هر سرور حدود ۱ مگابایت دریافت می‌کند؛ ۱۰۰ سرور ممکن است نزدیک ۱۰۰ مگابایت مصرف کند.", color = Muted, fontSize = 10.sp)
        }
        if (configs.isNotEmpty()) {
            item {
                Spacer(Modifier.height(12.dp))
                Text("کانفیگ‌های دریافت‌شده (${configs.size})", color = Color.White, fontWeight = FontWeight.Bold)
                Text("این فهرست هنوز تأییدشده یا رتبه‌بندی سرعت نیست.", color = Muted, fontSize = 11.sp)
            }
            items(configs.take(30).size) { index ->
                val config = configs[index]
                Card(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    colors = CardDefaults.cardColors(containerColor = Panel)
                ) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(config.protocol + " · " + config.remark.take(48), color = Color.White, fontWeight = FontWeight.SemiBold)
                        Text(config.host + ":" + config.port, color = Muted, fontSize = 11.sp)
                        if (config.tcpReachable != null) {
                            Text(
                                if (config.tcpReachable == true) "TCP پاسخ داد · ${config.tcpLatencyMs} ms"
                                else "پاسخ TCP دریافت نشد",
                                color = if (config.tcpReachable == true) Green else Muted,
                                fontSize = 10.sp
                            )
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun MetricCard(title: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(title, color = Muted, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            Text(value, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun CountriesScreen(
    padding: PaddingValues,
    configs: List<CollectedConfig>,
    benchmarking: Boolean,
    onBenchmarkCountry: (String) -> Unit,
    onConnect: (CollectedConfig) -> Unit
) {
    val grouped = configs.groupBy { countryKey(it) }
        .toList()
        .sortedWith(compareByDescending<Pair<String, List<CollectedConfig>>> { it.second.size }.thenBy { it.first })
    var expandedCountry by remember { mutableStateOf<String?>(null) }
    LazyColumn(Modifier.fillMaxSize().padding(padding).padding(20.dp)) {
        item {
            Text("کشورها و سرورها", color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
            Text("برای دیدن سرورها روی کشور بزنید؛ آزمون هر کشور همه کانفیگ‌های پشتیبانی‌شده همان کشور را بررسی می‌کند.", color = Muted, fontSize = 12.sp)
            Spacer(Modifier.height(14.dp))
        }
        if (grouped.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                    Text("هنوز سروری دریافت نشده است. ابتدا کانفیگ‌های عمومی را دریافت کنید.", color = Muted, modifier = Modifier.padding(18.dp))
                }
            }
        }
        grouped.forEach { (key, countryServers) ->
            item(key = "country_$key") {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                    colors = CardDefaults.cardColors(containerColor = Panel),
                    onClick = { expandedCountry = if (expandedCountry == key) null else key }
                ) {
                    Row(Modifier.fillMaxWidth().padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(if (key == "متفرقه") "متفرقه" else countryServers.firstNotNullOfOrNull { it.countryName } ?: key,
                                fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color.White)
                            Text(if (key == "متفرقه") "کشور نامشخص" else key, color = Muted, fontSize = 11.sp)
                        }
                        Text("${countryServers.size} سرور", color = Muted, fontSize = 12.sp)
                        Spacer(Modifier.width(8.dp))
                        Icon(if (expandedCountry == key) Icons.Default.ExpandLess else Icons.Default.ExpandMore, contentDescription = null, tint = Color.White)
                    }
                }
            }
            if (expandedCountry == key) {
                item(key = "test_$key") {
                    Button(
                        onClick = { onBenchmarkCountry(key) },
                        enabled = !benchmarking,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)
                    ) {
                        Icon(Icons.Default.Speed, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text(if (benchmarking) "آزمون در حال اجراست..." else "تست تمام ${countryServers.size} سرور این کشور")
                    }
                    Text("پس از آزمون، سرورها بر اساس کمترین پینگ واقعی مرتب می‌شوند؛ سرورهای آزمون‌نشده پایین‌تر قرار می‌گیرند.",
                        color = Muted, fontSize = 10.sp)
                }
                val ordered = countryServers.sortedWith(
                    compareBy<CollectedConfig> { it.vpnLatencyMs ?: Long.MAX_VALUE }
                        .thenBy { it.tcpLatencyMs ?: Long.MAX_VALUE }
                )
                items(ordered.size, key = { index -> "server_${key}_${ordered[index].stableKey}" }) { index ->
                    val server = ordered[index]
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                        colors = CardDefaults.cardColors(containerColor = Panel)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(12.dp)) {
                            Text(server.remark.take(48), color = Color.White, fontWeight = FontWeight.SemiBold)
                            Text("${server.protocol} · ${server.host}:${server.port}", color = Muted, fontSize = 10.sp)
                            Text(
                                when {
                                    server.vpnWorking == true && server.vpnLatencyMs != null -> "پینگ تونل: ${server.vpnLatencyMs} ms · ${"%.2f".format(java.util.Locale.US, server.vpnDownloadMbps ?: 0.0)} Mbps"
                                    server.tcpLatencyMs != null -> "پینگ اولیه TCP: ${server.tcpLatencyMs} ms · آزمون تونل نشده"
                                    else -> "هنوز آزمون نشده"
                                },
                                color = if (server.vpnWorking == true) Green else Muted, fontSize = 10.sp
                            )
                            Spacer(Modifier.height(6.dp))
                            OutlinedButton(onClick = { onConnect(server) }, modifier = Modifier.fillMaxWidth()) {
                                Text("اتصال به این سرور")
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
private fun TopScreen(padding: PaddingValues, configs: List<CollectedConfig>, canConnect: Boolean, onConnect: (CollectedConfig) -> Unit) {
    val ranked = configs.filter { it.vpnWorking == true && it.vpnDownloadMbps != null && hasFreshVpnResult(it) }
        .sortedByDescending { it.vpnDownloadMbps ?: -1.0 }
        .take(100)
    val countryGroups = ranked.groupBy {
        it.countryName?.takeIf { name -> name.isNotBlank() }
            ?: it.countryCode?.takeIf { code -> code.isNotBlank() }
            ?: "متفرقه"
    }.toSortedMap(compareBy<String> { it == "متفرقه" }.thenBy { it })

    LazyColumn(Modifier.fillMaxSize().padding(padding).padding(20.dp)) {
        item {
            Text("۱۰۰ سرور برتر", color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(12.dp))
            Text("دریافت‌شده: ${configs.size} | آزمون موفق تونل: ${ranked.size}", color = Muted, fontSize = 12.sp)
            Spacer(Modifier.height(12.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                Text(
                    "فقط سرورهایی نمایش داده می‌شوند که اتصال تونل واقعی و دانلود آزمایشی از داخل VPN را با موفقیت گذرانده‌اند. ترتیب کشورها الفبایی و ترتیب سرورها در هر کشور بر اساس سرعت واقعی است.",
                    color = Muted, modifier = Modifier.padding(18.dp)
                )
            }
            Spacer(Modifier.height(12.dp))
        }
        if (ranked.isEmpty()) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = Panel)) {
                    Text(
                        "هنوز سروری آزمون واقعی تونل را نگذرانده است. ابتدا کانفیگ‌ها را دریافت کنید، بررسی TCP را اجرا و سپس آزمون سرعت را شروع کنید.",
                        color = Muted, modifier = Modifier.padding(18.dp)
                    )
                }
            }
        } else {
            countryGroups.forEach { (country, countryServers) ->
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(country, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        Spacer(Modifier.weight(1f))
                        Text("${countryServers.size} سرور", color = Muted, fontSize = 11.sp)
                    }
                }
                items(countryServers.size) { index ->
                    val config = countryServers[index]
                    val globalRank = ranked.indexOf(config) + 1
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        colors = CardDefaults.cardColors(containerColor = Panel)
                    ) {
                        Column(Modifier.fillMaxWidth().padding(13.dp)) {
                            Text("$globalRank. ${config.remark.take(42)}", color = Color.White, fontWeight = FontWeight.SemiBold)
                            Text("${config.protocol} · ${config.countryName ?: config.countryCode ?: "کشور نامشخص"}", color = Muted, fontSize = 11.sp)
                            Text("${config.host}:${config.port} · ${"%.2f".format(java.util.Locale.US, config.vpnDownloadMbps ?: 0.0)} Mbps", color = Green, fontSize = 12.sp)
                            Text("پاسخ آزمون: ${config.vpnLatencyMs ?: "--"} ms", color = Muted, fontSize = 10.sp)
                            Spacer(Modifier.height(8.dp))
                            OutlinedButton(onClick = { onConnect(config) }, enabled = canConnect, modifier = Modifier.fillMaxWidth()) {
                                Text("اتصال به این سرور")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsScreen(padding: PaddingValues, libboxReady: Boolean, libboxError: String?) {
    Column(Modifier.fillMaxSize().padding(padding).padding(20.dp)) {
        Text("تنظیمات", color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(16.dp))
        Text("پروتکل‌های هدف", color = Muted)
        Spacer(Modifier.height(8.dp))
        listOf("VLESS", "VMess", "Trojan", "Shadowsocks", "Hysteria2", "TUIC", "SOCKS", "WireGuard", "OpenVPN").forEach {
            Card(
                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
                colors = CardDefaults.cardColors(containerColor = Panel)
            ) {
                Text("$it · مبدل اولیه فعال", color = Color.White, modifier = Modifier.padding(13.dp))
            }
        }
        Text("WireGuard و OpenVPN از طریق وارد کردن فایل محلی .conf و .ovpn قابل استفاده‌اند؛ پروفایل‌های دارای فایل جانبی یا ورود نام‌کاربری/رمز OpenVPN فعلاً پذیرفته نمی‌شوند.", color = Muted, fontSize = 11.sp)
        Spacer(Modifier.height(12.dp))
        Text("تشخیص کشور با ipwho.is انجام می‌شود. آزمون تونل از Cloudflare استفاده می‌کند و IP خروجی VPN برای سرویس آزمون قابل مشاهده است. آزمون گروهی تا ۱۰۰ مگابایت داده مصرف می‌کند.", color = Muted, fontSize = 11.sp)
        Text("لینک‌ها، رمزها و کلیدهای خصوصی پروفایل‌های ذخیره‌شده با AES-GCM و Android Keystore روی خود گوشی رمزنگاری می‌شوند.", color = Muted, fontSize = 11.sp)
        Spacer(Modifier.height(12.dp))
        Text(if (libboxReady) "هسته sing-box بارگذاری شده؛ آداپتور سرویس VPN و مسیر درخواست مجوز اضافه شده‌اند، اما هنوز روی دستگاه آزمایش نشده‌اند." else "هسته sing-box بارگذاری نشد: ${libboxError ?: "وضعیت در حال بررسی یا نامشخص"}", color = if (libboxReady) Green else Muted, fontSize = 11.sp)
        Spacer(Modifier.height(8.dp))
        Text("مجوز نرم‌افزار: GPL-3.0-only. متن کامل مجوز در مخزن، فایل LICENSE موجود است. این نرم‌افزار بدون ضمانت ارائه می‌شود و سورس متناظر باید همراه نسخه‌های توزیعی در دسترس باشد.", color = Muted, fontSize = 11.sp)
        Spacer(Modifier.height(8.dp))
        Text("نسخه 0.1.0 · نسخه توسعه و آزمایش‌نشده", color = Muted, fontSize = 11.sp)
    }
}
