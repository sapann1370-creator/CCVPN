package com.ccvpn.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.system.OsConstants
import android.util.Log
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator
import io.nekohasekai.libbox.Notification as BoxNotification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.RoutePrefixIterator
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface as JavaNetworkInterface

private fun stringIterator(values: List<String>): StringIterator = object : StringIterator {
    private var index = 0
    override fun hasNext(): Boolean = index < values.size
    override fun len(): Int = values.size
    override fun next(): String = values[index++]
}

private inline fun forEachString(iterator: StringIterator, action: (String) -> Unit) {
    while (iterator.hasNext()) action(iterator.next())
}

private inline fun forEachRoute(iterator: RoutePrefixIterator, action: (RoutePrefix) -> Unit) {
    while (iterator.hasNext()) action(iterator.next())
}

private fun emptyOverrideOptions(): OverrideOptions = OverrideOptions().apply {
    autoRedirect = false
    includePackage = stringIterator(emptyList())
    excludePackage = stringIterator(emptyList())
}



/**
 * Minimal Android VpnService adapter for sing-box.
 * Unsupported optional platform integrations are deliberately disabled.
 */
class CCVPNVpnService : VpnService(), PlatformInterface, CommandServerHandler {
    companion object {
        const val ACTION_START = "com.ccvpn.app.action.START"
        const val ACTION_STOP = "com.ccvpn.app.action.STOP"
        const val ACTION_BENCHMARK = "com.ccvpn.app.action.BENCHMARK"
        const val ACTION_SMART_CONNECT = "com.ccvpn.app.action.SMART_CONNECT"
        const val ACTION_SMART_CONNECT_FINISHED = "com.ccvpn.app.action.SMART_CONNECT_FINISHED"
        const val ACTION_BENCHMARK_PROGRESS = "com.ccvpn.app.action.BENCHMARK_PROGRESS"
        const val ACTION_BENCHMARK_FINISHED = "com.ccvpn.app.action.BENCHMARK_FINISHED"
        const val ACTION_CONNECTION_STATUS = "com.ccvpn.app.action.CONNECTION_STATUS"
        const val EXTRA_CONFIG = "config_json"
        const val EXTRA_CONFIGS = "configs_json"
        const val EXTRA_CONFIGS_FILE = "configs_file_path"
        private const val CHANNEL_ID = "ccvpn_vpn"
        private const val NOTIFICATION_ID = 4101
        private const val TAG = "CCVPNVpnService"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var benchmarkJob: Job? = null
    @Volatile private var commandServer: CommandServer? = null
    @Volatile private var activeConfig: String? = null
    @Volatile private var tunnelDescriptor: android.os.ParcelFileDescriptor? = null
    private val tunnelDescriptorLock = Any()
    @Volatile private var defaultInterfaceListener: InterfaceUpdateListener? = null
    @Volatile private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            benchmarkJob?.cancel()
            stopTunnel()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_SMART_CONNECT) {
            // Ignore duplicate launches while a connection attempt is already running.
            if (benchmarkJob?.isActive == true) {
                Log.i(TAG, "Ignoring duplicate smart-connect request")
                return START_NOT_STICKY
            }
            val queuePath = intent.getStringExtra(EXTRA_CONFIGS_FILE)
            if (queuePath.isNullOrBlank() || !java.io.File(queuePath).isFile ||
                java.io.File(queuePath).length() > 8L * 1024 * 1024
            ) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            startForeground(NOTIFICATION_ID, notification("در حال آماده‌سازی اتصال هوشمند"))
            benchmarkJob?.cancel()
            benchmarkJob = serviceScope.launch {
                try {
                    val raw = java.io.File(queuePath).readText(Charsets.UTF_8)
                    runSmartConnect(raw)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val message = "جست‌وجو و اتصال ناموفق بود (" + error.javaClass.simpleName + ")"
                    publishConnectionStatus(message)
                    sendBroadcast(Intent(ACTION_SMART_CONNECT_FINISHED).setPackage(packageName)
                        .putExtra("message", message).putExtra("connected", false))
                    stopTunnel()
                }
            }
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_BENCHMARK) {
            val queuePath = intent.getStringExtra(EXTRA_CONFIGS_FILE)
            val inlineConfigs = intent.getStringExtra(EXTRA_CONFIGS)
            if (queuePath.isNullOrBlank() && inlineConfigs.isNullOrBlank()) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            if (!queuePath.isNullOrBlank() && (!java.io.File(queuePath).isFile || java.io.File(queuePath).length() > 24L * 1024 * 1024)) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            if (inlineConfigs != null && inlineConfigs.length > 512 * 1024) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            startForeground(NOTIFICATION_ID, notification("آماده‌سازی آزمون سرعت سرورها"))
            benchmarkJob?.cancel()
            benchmarkJob = serviceScope.launch {
                val configs = inlineConfigs ?: java.io.File(checkNotNull(queuePath)).readText(Charsets.UTF_8)
                runBenchmark(configs)
            }
            return START_NOT_STICKY
        }
        val config = intent?.getStringExtra(EXTRA_CONFIG)
        if (config.isNullOrBlank() || config.length > 1024 * 1024) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        benchmarkJob?.cancel()
        activeConfig = config
        startForeground(NOTIFICATION_ID, notification("در حال راه‌اندازی تونل"))
        serviceScope.launch {
            try {
                ensureCommandServer()
                serverOrFail().startOrReloadService(config, emptyOverrideOptions())
                try {
                    val tunnelTest = withTimeout(40_000L) { TunnelHealthCheck.run() }
                    publishConnectionStatus("تونل تأیید شد · ${tunnelTest.downloadMbps.toInt()} Mbps · ${tunnelTest.exitIp}")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (healthError: Exception) {
                    // A blocked speed-test endpoint must not tear down an otherwise started VPN.
                    Log.w(TAG, "VPN started but health verification failed (${healthError.javaClass.simpleName})")
                    publishConnectionStatus("تونل راه‌اندازی شد؛ آزمون اینترنت تأیید نشد (" + healthError.javaClass.simpleName + ")")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "VPN start failed (${error.javaClass.simpleName})")
                publishConnectionStatus("راه‌اندازی تونل ناموفق (" + error.javaClass.simpleName + ")")
                stopTunnel()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    override fun onRevoke() {
        benchmarkJob?.cancel()
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        closeDefaultInterfaceMonitor(defaultInterfaceListener)
        closeTunnelDescriptor()
        commandServer?.let { server ->
            runCatching { server.closeService() }
            runCatching { server.close() }
        }
        commandServer = null
        super.onDestroy()
    }

    private fun closeTunnelDescriptor() {
        val descriptor = synchronized(tunnelDescriptorLock) {
            tunnelDescriptor.also { tunnelDescriptor = null }
        }
        runCatching { descriptor?.close() }
    }

    private fun stopTunnel() {
        serviceScope.launch {
            closeCommandServer()
            closeTunnelDescriptor()
            closeDefaultInterfaceMonitor(defaultInterfaceListener)
            activeConfig = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private suspend fun ensureCommandServer() {
        if (!CCVPNApplication.awaitLibboxReady()) {
            error(CCVPNApplication.libboxInitError ?: "راه‌اندازی هسته sing-box ناموفق بود")
        }
        if (commandServer != null) return
        val server = checkNotNull(Libbox.newCommandServer(this, this)) {
            "ساخت CommandServer ناموفق بود"
        }
        server.start()
        commandServer = server
    }

    private fun serverOrFail(): CommandServer =
        checkNotNull(commandServer) { "CommandServer آماده نیست" }

    private suspend fun runSmartConnect(rawConfigs: String) {
        var savedConfigs = ConfigStorage.load(this)
        var connected = false
        var tested = 0
        var lastFailure = "علت دقیق مشخص نشد"
        try {
            ensureCommandServer()
            val entries = org.json.JSONArray(rawConfigs)
            require(entries.length() in 1..3) { "صف اتصال هوشمند نامعتبر است" }
            for (index in 0 until entries.length()) {
                val entry = entries.getJSONObject(index)
                val id = entry.getString("id")
                val remark = entry.optString("remark", "سرور").take(36)
                val config = entry.getString("config")
                require(config.isNotBlank() && config.length <= 1024 * 1024) {
                    "تنظیمات سرور نامعتبر است"
                }
                tested++
                activeConfig = config
                val progress = "در حال آزمایش سرور $tested از ${entries.length()} · $remark"
                updateNotification(progress)
                publishConnectionStatus(progress)
                val result = try {
                    withTimeoutOrNull(10_000L) {
                        serverOrFail().startOrReloadService(config, emptyOverrideOptions())
                        TunnelHealthCheck.checkConnectivity()
                    }.also { if (it == null) lastFailure = "مهلت ۱۰ ثانیه‌ای راه‌اندازی یا بررسی اینترنت تمام شد" }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    lastFailure = (error.message ?: error.javaClass.simpleName).take(100)
                    Log.w(TAG, "Smart-connect candidate failed for $remark (${error.javaClass.simpleName})", error)
                    null
                }
                if (result != null) {
                    savedConfigs = savedConfigs.map { item ->
                        if (item.stableKey == id) item.copy(
                            vpnLatencyMs = result.latencyMs,
                            vpnDownloadMbps = null,
                            vpnWorking = true,
                            vpnTestedAt = System.currentTimeMillis()
                        ) else item
                    }
                    ConfigStorage.save(this, savedConfigs)
                    val message = "وصل شد · $remark · ${result.latencyMs} ms · IP خروجی ${result.exitIp}"
                    publishConnectionStatus(message)
                    sendBroadcast(Intent(ACTION_SMART_CONNECT_FINISHED).setPackage(packageName)
                        .putExtra("message", message).putExtra("connected", true))
                    connected = true
                    break
                } else {
                    savedConfigs = savedConfigs.map { item ->
                        if (item.stableKey == id) item.copy(
                            vpnLatencyMs = null,
                            vpnDownloadMbps = null,
                            vpnWorking = false,
                            vpnTestedAt = System.currentTimeMillis()
                        ) else item
                    }
                }
            }
            ConfigStorage.save(this, savedConfigs)
            if (!connected) {
                val message = if (tested == 0) "هیچ سرور قابل‌آزمایشی پیدا نشد."
                    else "اتصال برقرار نشد؛ ${tested} سرور بررسی شد. علت آخر: $lastFailure"
                publishConnectionStatus(message)
                sendBroadcast(Intent(ACTION_SMART_CONNECT_FINISHED).setPackage(packageName)
                    .putExtra("message", message).putExtra("connected", false))
                stopTunnel()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val message = "اتصال هوشمند ناموفق بود (" + error.javaClass.simpleName + ": " +
                (error.message ?: "بدون جزئیات").take(90) + ")"
            publishConnectionStatus(message)
            sendBroadcast(Intent(ACTION_SMART_CONNECT_FINISHED).setPackage(packageName)
                .putExtra("message", message).putExtra("connected", false))
            stopTunnel()
        }
    }

    private suspend fun runBenchmark(rawConfigs: String) {
        val successful = mutableListOf<Triple<String, String, Double>>()
        var tested = 0
        var benchmarkConfigs = ConfigStorage.load(this)
        var completed = false
        try {
            ensureCommandServer()
            val entries = org.json.JSONArray(rawConfigs)
            require(entries.length() in 1..5000) { "تعداد کانفیگ‌های آزمون باید بین ۱ تا ۵۰۰۰ باشد" }
            for (index in 0 until entries.length()) {
                val entry = entries.getJSONObject(index)
                val id = entry.getString("id")
                val remark = entry.optString("remark", id).take(36)
                val config = entry.getString("config")
                require(config.length <= 1024 * 1024) { "حجم تنظیمات یک سرور بیش از حد مجاز است" }
                activeConfig = config
                updateNotification("آزمون VPN ${index + 1}/${entries.length()} · $remark")
                tested++
                try {
                    val result = withTimeout(40_000L) {
                        serverOrFail().startOrReloadService(config, emptyOverrideOptions())
                        TunnelHealthCheck.run(1024L * 1024L)
                    }
                    benchmarkConfigs = applyBenchmarkResult(benchmarkConfigs, id, result, true)
                    successful.add(Triple(config, id, result.downloadMbps))
                    if (tested % 5 == 0) ConfigStorage.save(this, benchmarkConfigs)
                    sendBenchmarkUpdate("آزمون $tested از ${entries.length()} · $remark · ${"%.2f".format(java.util.Locale.US, result.downloadMbps)} Mbps")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "VPN benchmark failed for $remark (${error.javaClass.simpleName})")
                    benchmarkConfigs = applyBenchmarkResult(benchmarkConfigs, id, null, false)
                    sendBenchmarkUpdate("سرور $remark در آزمون تونل ناموفق بود")
                }
            }
            var selected: Triple<String, String, Double>? = null
            var finalResult: TunnelHealthResult? = null
            for (candidate in successful.sortedByDescending { it.third }) {
                try {
                    activeConfig = candidate.first
                    finalResult = withTimeout(40_000L) {
                        serverOrFail().startOrReloadService(candidate.first, emptyOverrideOptions())
                        TunnelHealthCheck.run(1024L * 1024L)
                    }
                    selected = candidate
                    break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w(TAG, "Final VPN recheck failed for " + candidate.second.take(24) + " (" + error.javaClass.simpleName + ")")
                    benchmarkConfigs = applyBenchmarkResult(benchmarkConfigs, candidate.second, null, false)
                }
            }
            val chosen = selected ?: error("هیچ‌کدام از سرورها آزمون نهایی تونل را نگذرانند")
            val confirmed = finalResult ?: error("آزمون نهایی نتیجه‌ای نداشت")
            benchmarkConfigs = applyBenchmarkResult(benchmarkConfigs, chosen.second, confirmed, true)
            ConfigStorage.save(this, benchmarkConfigs)
            publishConnectionStatus("بهترین سرور انتخاب شد · " + confirmed.downloadMbps.toInt() + " Mbps")
            completed = true
            val speedLabel = "%.2f".format(java.util.Locale.US, confirmed.downloadMbps)
            sendBroadcast(Intent(ACTION_BENCHMARK_FINISHED).setPackage(packageName).putExtra("message", "آزمون تمام شد؛ " + tested + " سرور بررسی شد. بهترین سرعت تأییدشده: " + speedLabel + " Mbps"))
        } catch (cancelled: CancellationException) {
            runCatching { ConfigStorage.save(this, benchmarkConfigs) }
            sendBroadcast(Intent(ACTION_BENCHMARK_FINISHED).setPackage(packageName).putExtra("message", "آزمون توسط کاربر متوقف شد."))
            throw cancelled
        } catch (error: Throwable) {
            runCatching { ConfigStorage.save(this, benchmarkConfigs) }
            Log.e(TAG, "VPN benchmark failed (${error.javaClass.simpleName})")
            val failure = "آزمون سرعت ناموفق (" + error.javaClass.simpleName + ": " + (error.message ?: "بدون جزئیات").take(100) + ")"
            publishConnectionStatus(failure)
            sendBroadcast(Intent(ACTION_BENCHMARK_FINISHED).setPackage(packageName).putExtra("message", failure))
            if (!completed) stopTunnel()
        }
    }

    private fun applyBenchmarkResult(
        configs: List<CollectedConfig>,
        id: String,
        result: TunnelHealthResult?,
        working: Boolean
    ): List<CollectedConfig> = configs.map { item ->
        if (item.stableKey != id) item else item.copy(
            vpnLatencyMs = result?.latencyMs,
            vpnDownloadMbps = result?.downloadMbps,
            vpnWorking = working,
            vpnTestedAt = System.currentTimeMillis()
        )
    }

    private fun sendBenchmarkUpdate(message: String) {
        sendBroadcast(Intent(ACTION_BENCHMARK_PROGRESS).setPackage(packageName).putExtra("message", message))
    }

    private fun closeCommandServer() {
        val server = commandServer
        commandServer = null
        if (server != null) {
            runCatching { server.closeService() }
            runCatching { server.close() }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "اتصال CCVPN", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun notification(message: String): Notification =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("CCVPN")
                .setContentText(message)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("CCVPN")
                .setContentText(message)
                .setOngoing(true)
                .build()
        }

    private fun publishConnectionStatus(message: String) {
        updateNotification(message)
        sendBroadcast(Intent(ACTION_CONNECTION_STATUS).setPackage(packageName).putExtra("message", message))
    }

    private fun updateNotification(message: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(message))
    }

    // CommandServerHandler
    override fun serviceStop() {
        // The core is already stopping its service; avoid recursive closeService().
        serviceScope.launch {
            closeTunnelDescriptor()
            closeDefaultInterfaceMonitor(defaultInterfaceListener)
            activeConfig = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    override fun serviceReload() {
        val config = activeConfig ?: return
        serviceScope.launch {
            runCatching {
                commandServer?.startOrReloadService(config, emptyOverrideOptions())
            }.onFailure { Log.e(TAG, "VPN reload failed (" + it.javaClass.simpleName + ")") }
        }
    }

    override fun getSystemProxyStatus() = SystemProxyStatus().apply { available = false; enabled = false }

    override fun setSystemProxyEnabled(enabled: Boolean) = Unit

    override fun triggerNativeCrash() = Unit

    override fun writeDebugMessage(message: String) {
        Log.d("sing-box", "native diagnostic event")
    }

    override fun connectSSHAgent(): Int = -1

    // PlatformInterface
    override fun localDNSTransport(): LocalDNSTransport? = null

    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        if (!protect(fd)) error("محافظت از سوکت VPN ناموفق بود")
    }

    override fun openTun(options: TunOptions): Int {
        if (VpnService.prepare(this) != null) error("مجوز VPN صادر نشده است")
        val builder = Builder().setSession("CCVPN").setMtu(options.mtu)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
        forEachRoute(options.inet4Address) { builder.addAddress(it.address(), it.prefix()) }
        forEachRoute(options.inet6Address) { builder.addAddress(it.address(), it.prefix()) }
        if (options.autoRoute) {
            if (options.dnsMode?.value != Libbox.DNSModeDisabled) {
                forEachString(options.dnsServerAddress) { builder.addDnsServer(it) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val ipv4Routes = options.inet4RouteAddress
                if (ipv4Routes.hasNext()) forEachRoute(ipv4Routes) {
                    builder.addRoute(IpPrefix(InetAddress.getByName(it.address()), it.prefix()))
                } else builder.addRoute("0.0.0.0", 0)
                val ipv6Routes = options.inet6RouteAddress
                if (ipv6Routes.hasNext()) forEachRoute(ipv6Routes) {
                    builder.addRoute(IpPrefix(InetAddress.getByName(it.address()), it.prefix()))
                } else builder.addRoute("::", 0)
                forEachRoute(options.inet4RouteExcludeAddress) {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(it.address()), it.prefix()))
                }
                forEachRoute(options.inet6RouteExcludeAddress) {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(it.address()), it.prefix()))
                }
            } else {
                forEachRoute(options.inet4RouteRange) { builder.addRoute(it.address(), it.prefix()) }
                forEachRoute(options.inet6RouteRange) { builder.addRoute(it.address(), it.prefix()) }
            }
            forEachString(options.includePackage) { packageName ->
                try { builder.addAllowedApplication(packageName) }
                catch (error: PackageManager.NameNotFoundException) { Log.w(TAG, "Allowed package not found: $packageName", error) }
            }
            forEachString(options.excludePackage) { packageName ->
                try { builder.addDisallowedApplication(packageName) }
                catch (error: PackageManager.NameNotFoundException) { Log.w(TAG, "Excluded package not found: $packageName", error) }
            }
        }
        val descriptor = builder.establish() ?: error("ساخت رابط TUN ناموفق بود")
        val previousDescriptor = synchronized(tunnelDescriptorLock) {
            tunnelDescriptor.also { tunnelDescriptor = descriptor }
        }
        runCatching { previousDescriptor?.close() }
        return descriptor.fd
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int
    ): ConnectionOwner {
        val uid = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                getSystemService(ConnectivityManager::class.java).getConnectionOwnerUid(
                    ipProtocol, InetSocketAddress(sourceAddress, sourcePort),
                    InetSocketAddress(destinationAddress, destinationPort)
                )
            } else {
                Libbox.findConnectionOwner(ipProtocol, sourceAddress, sourcePort, destinationAddress, destinationPort).userId
            }
        }.getOrDefault(Process.INVALID_UID)
        val packages = if (uid != Process.INVALID_UID) packageManager.getPackagesForUid(uid)?.toList().orEmpty() else emptyList()
        return ConnectionOwner().apply {
            userId = uid
            userName = packages.firstOrNull() ?: ""
            processPath = ""
            setAndroidPackageNames(stringIterator(packages))
        }
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        closeDefaultInterfaceMonitor(defaultInterfaceListener)
        defaultInterfaceListener = listener
        val connectivity = getSystemService(ConnectivityManager::class.java)
        fun publish(network: android.net.Network?) {
            val activeListener = defaultInterfaceListener ?: return
            if (network == null) {
                runCatching { activeListener.updateDefaultInterface("", -1, false, false) }
                return
            }
            val link = connectivity.getLinkProperties(network)
            val capabilities = connectivity.getNetworkCapabilities(network)
            val name = link?.interfaceName
            val index = if (name.isNullOrBlank()) -1 else runCatching {
                JavaNetworkInterface.getByName(name)?.index ?: -1
            }.getOrDefault(-1)
            if (name.isNullOrBlank() || index < 0) {
                runCatching { activeListener.updateDefaultInterface("", -1, false, false) }
                return
            }
            runCatching {
                activeListener.updateDefaultInterface(
                    name, index,
                    capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false,
                    false
                )
            }.onFailure { Log.w(TAG, "Default network update failed", it) }
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) = publish(network)
            override fun onLost(network: android.net.Network) { publish(connectivity.activeNetwork) }
            override fun onLinkPropertiesChanged(network: android.net.Network, linkProperties: android.net.LinkProperties) {
                if (network == connectivity.activeNetwork) publish(network)
            }
            override fun onCapabilitiesChanged(network: android.net.Network, networkCapabilities: NetworkCapabilities) {
                if (network == connectivity.activeNetwork) publish(network)
            }
        }
        defaultNetworkCallback = callback
        runCatching { connectivity.registerDefaultNetworkCallback(callback) }
            .onSuccess { publish(connectivity.activeNetwork) }
            .onFailure {
                defaultNetworkCallback = null
                defaultInterfaceListener = null
                Log.e(TAG, "Could not monitor default network", it)
            }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener?) {
        if (listener != null && defaultInterfaceListener !== listener) return
        defaultInterfaceListener = null
        val callback = defaultNetworkCallback
        defaultNetworkCallback = null
        if (callback != null) runCatching {
            getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback)
        }
    }

    override fun getInterfaces(): NetworkInterfaceIterator {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val interfaces = mutableListOf<LibboxNetworkInterface>()
        for (network in connectivity.allNetworks) {
            val link = connectivity.getLinkProperties(network) ?: continue
            val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
            val name = link.interfaceName ?: continue
            val systemInterface = JavaNetworkInterface.getByName(name) ?: continue
            val addresses = systemInterface.interfaceAddresses.mapNotNull { item ->
                val address = item.address.hostAddress ?: return@mapNotNull null
                val normalized = if (item.address is Inet6Address) address.substringBefore('%') else address
                "$normalized/${item.networkPrefixLength}"
            }
            val type = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }
            var flags = if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            } else 0
            if (systemInterface.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
            if (systemInterface.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
            if (runCatching { systemInterface.supportsMulticast() }.getOrDefault(false)) flags = flags or OsConstants.IFF_MULTICAST
            val gateways = link.routes.filter { it.destination.prefixLength == 0 }
                .mapNotNull { it.gateway }.filterNot { it.isAnyLocalAddress }
                .mapNotNull { it.hostAddress }.filter { it.isNotBlank() }
            interfaces.add(LibboxNetworkInterface().apply {
                index = systemInterface.index
                mtu = runCatching { systemInterface.mtu }.getOrDefault(0)
                this.name = name
                this.addresses = stringIterator(addresses)
                this.flags = flags
                this.type = type
                dnsServer = stringIterator(link.dnsServers.mapNotNull { it.hostAddress })
                gateway = stringIterator(gateways)
                metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            })
        }
        return object : NetworkInterfaceIterator {
            private var index = 0
            override fun hasNext(): Boolean = index < interfaces.size
            override fun next(): LibboxNetworkInterface = interfaces[index++]
        }
    }

    override fun underNetworkExtension() = false

    override fun underAppStore() = false

    override fun includeAllNetworks() = false

    override fun readWIFIState() = WIFIState("", "")

    override fun clearDNSCache() = Unit

    override fun sendNotification(notification: BoxNotification) {
        updateNotification(notification.body.ifBlank { notification.title })
    }

    override fun cancelNotification(identifier: String, typeID: Int) = Unit

    override fun startNeighborMonitor(listener: NeighborUpdateListener?) = Unit

    override fun closeNeighborMonitor(listener: NeighborUpdateListener?) = Unit

    override fun registerMyInterface(name: String) = Unit

    override fun usePlatformShell() = false

    override fun checkPlatformShell() {
        error("امکانات Shell در CCVPN پشتیبانی نمی‌شود")
    }

    override fun openShellSession(
        user: PlatformUser,
        command: String,
        environ: StringIterator,
        term: String,
        rows: Int,
        cols: Int
    ): ShellSession {
        error("امکانات Shell در CCVPN پشتیبانی نمی‌شود")
    }

    override fun lookupUser(username: String): PlatformUser {
        error("جست‌وجوی کاربر سیستم پشتیبانی نمی‌شود")
    }

    override fun lookupSFTPServer(): String {
        error("SFTP پشتیبانی نمی‌شود")
    }

    override fun readSystemSSHHostKey(): String {
        error("SSH پشتیبانی نمی‌شود")
    }

    override fun tailscaleHostname(): String = "${Build.MANUFACTURER} ${Build.MODEL}"

    override fun usePlatformBridge() = false

    override fun createBridge(options: BridgeOptions): BridgeSession {
        error("Bridge پشتیبانی نمی‌شود")
    }


}
