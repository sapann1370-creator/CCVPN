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
import io.nekohasekai.libbox.AutoRedirectHandlerRef
import io.nekohasekai.libbox.AutoRedirectSession
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.DNSModeDisabled
import io.nekohasekai.libbox.InterfaceUpdateListenerRef
import io.nekohasekai.libbox.InterfaceTypeCellular
import io.nekohasekai.libbox.InterfaceTypeEthernet
import io.nekohasekai.libbox.InterfaceTypeOther
import io.nekohasekai.libbox.InterfaceTypeWIFI
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListenerRef
import io.nekohasekai.libbox.Notification as BoxNotification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import io.nekohasekai.libbox.newCommandServer
import io.nekohasekai.libbox.findConnectionOwner as libboxFindConnectionOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface as JavaNetworkInterface
import java.util.concurrent.atomic.AtomicLong

/**
 * Minimal Android VpnService adapter for sing-box.
 * Unsupported optional platform integrations are deliberately disabled.
 */
class CCVPNVpnService : VpnService(), PlatformInterface, CommandServerHandler {
    companion object {
        const val ACTION_START = "com.ccvpn.app.action.START"
        const val ACTION_STOP = "com.ccvpn.app.action.STOP"
        const val ACTION_BENCHMARK = "com.ccvpn.app.action.BENCHMARK"
        const val ACTION_BENCHMARK_PROGRESS = "com.ccvpn.app.action.BENCHMARK_PROGRESS"
        const val ACTION_BENCHMARK_FINISHED = "com.ccvpn.app.action.BENCHMARK_FINISHED"
        const val ACTION_CONNECTION_STATUS = "com.ccvpn.app.action.CONNECTION_STATUS"
        const val EXTRA_CONFIG = "config_json"
        const val EXTRA_CONFIGS = "configs_json"
        private const val CHANNEL_ID = "ccvpn_vpn"
        private const val NOTIFICATION_ID = 4101
        private const val TAG = "CCVPNVpnService"
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var operationJob: Job? = null
    private val operationGeneration = AtomicLong(0L)
    private val operationMutex = Mutex()
    @Volatile private var commandServer: CommandServer? = null
    @Volatile private var activeConfig: String? = null
    @Volatile private var tunnelDescriptor: android.os.ParcelFileDescriptor? = null
    private val tunnelDescriptorLock = Any()
    @Volatile private var defaultInterfaceListener: InterfaceUpdateListenerRef? = null
    @Volatile private var defaultNetworkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopTunnel()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_BENCHMARK) {
            val configs = intent.getStringExtra(EXTRA_CONFIGS)
            if (configs.isNullOrBlank() || configs.length > 512 * 1024) {
                stopSelf(startId)
                return START_NOT_STICKY
            }
            startForeground(NOTIFICATION_ID, notification("آماده‌سازی آزمون سرعت سرورها"))
            launchOperation { generation -> runBenchmark(configs, generation) }
            return START_NOT_STICKY
        }
        val config = intent?.getStringExtra(EXTRA_CONFIG)
        if (config.isNullOrBlank() || config.length > 1024 * 1024) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        activeConfig = config
        startForeground(NOTIFICATION_ID, notification("در حال راه‌اندازی تونل"))
        launchOperation { generation ->
            try {
                ensureCommandServer()
                serverOrFail().startOrReloadService(config, OverrideOptions(false, emptyList(), emptyList()))
                val tunnelTest = TunnelHealthCheck.run()
                ensureOperationCurrent(generation)
                publishConnectionStatus("تونل تأیید شد · ${tunnelTest.downloadMbps.toInt()} Mbps · ${tunnelTest.exitIp}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureOperationCurrent(generation)
                Log.e(TAG, "VPN start failed (${error.javaClass.simpleName})")
                publishConnectionStatus("اتصال ناموفق (" + error.javaClass.simpleName + ")")
                stopTunnel(cancelOperation = false, expectedGeneration = generation)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    override fun onRevoke() {
        stopTunnel()
        super.onRevoke()
    }

    override fun onDestroy() {
        operationJob?.cancel()
        serviceScope.cancel()
        closeDefaultInterfaceMonitor(defaultInterfaceListener)
        closeTunnelDescriptor()
        commandServer?.let { server ->
            runCatching { server.closeService() }
            runCatching { server.goClose() }
        }
        commandServer = null
        super.onDestroy()
    }

    private fun ensureOperationCurrent(generation: Long) {
        if (operationGeneration.get() != generation) {
            throw CancellationException("VPN operation was superseded")
        }
    }

    private fun closeTunnelDescriptor() {
        val descriptor = synchronized(tunnelDescriptorLock) {
            tunnelDescriptor.also { tunnelDescriptor = null }
        }
        runCatching { descriptor?.close() }
    }

    private fun launchOperation(block: suspend (Long) -> Unit) {
        val generation = operationGeneration.incrementAndGet()
        operationJob?.cancel()
        val next = serviceScope.launch(start = CoroutineStart.LAZY) {
            operationMutex.withLock {
                if (operationGeneration.get() == generation) block(generation)
            }
        }
        operationJob = next
        next.invokeOnCompletion {
            if (operationJob === next) operationJob = null
        }
        next.start()
    }

    private fun stopTunnel(
        cancelOperation: Boolean = true,
        expectedGeneration: Long? = null
    ) {
        val generation = if (cancelOperation) operationGeneration.incrementAndGet()
            else expectedGeneration ?: operationGeneration.get()
        val running = operationJob
        if (cancelOperation) running?.cancel()
        serviceScope.launch {
            if (cancelOperation && running != null) {
                runCatching { running.join() }
            }
            operationMutex.withLock {
                if (operationGeneration.get() != generation) return@withLock
                closeCommandServer()
                closeTunnelDescriptor()
                closeDefaultInterfaceMonitor(defaultInterfaceListener)
                activeConfig = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    private suspend fun ensureCommandServer() {
        if (!CCVPNApplication.awaitLibboxReady()) {
            error(CCVPNApplication.libboxInitError ?: "راه‌اندازی هسته sing-box ناموفق بود")
        }
        if (commandServer != null) return
        val server = checkNotNull(newCommandServer(this, this)) {
            "ساخت CommandServer ناموفق بود"
        }
        server.start()
        commandServer = server
    }

    private fun serverOrFail(): CommandServer =
        checkNotNull(commandServer) { "CommandServer آماده نیست" }

    private suspend fun runBenchmark(rawConfigs: String, operationToken: Long) {
        val successful = mutableListOf<Triple<String, String, Double>>()
        var tested = 0
        var benchmarkConfigs = ConfigStorage.load(this)
        var completed = false
        try {
            ensureCommandServer()
            ensureOperationCurrent(operationToken)
            val entries = org.json.JSONArray(rawConfigs)
            require(entries.length() in 1..100) { "تعداد کانفیگ‌های آزمون باید بین ۱ تا ۱۰۰ باشد" }
            for (index in 0 until entries.length()) {
                ensureOperationCurrent(operationToken)
                val entry = entries.getJSONObject(index)
                val id = entry.getString("id")
                val remark = entry.optString("remark", id).take(36)
                val config = entry.getString("config")
                require(config.length <= 1024 * 1024) { "حجم تنظیمات یک سرور بیش از حد مجاز است" }
                activeConfig = config
                updateNotification("آزمون VPN ${index + 1}/${entries.length()} · $remark")
                tested++
                try {
                    serverOrFail().startOrReloadService(config, OverrideOptions(false, emptyList(), emptyList()))
                    val result = TunnelHealthCheck.run(1024L * 1024L)
                    ensureOperationCurrent(operationToken)
                    benchmarkConfigs = applyBenchmarkResult(benchmarkConfigs, id, result, true)
                    successful.add(Triple(config, id, result.downloadMbps))
                    sendBenchmarkUpdate("آزمون $tested از ${entries.length()} · $remark · ${"%.2f".format(java.util.Locale.US, result.downloadMbps)} Mbps")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    ensureOperationCurrent(operationToken)
                    Log.w(TAG, "VPN benchmark failed for $remark (${error.javaClass.simpleName})")
                    benchmarkConfigs = applyBenchmarkResult(benchmarkConfigs, id, null, false)
                    sendBenchmarkUpdate("سرور $remark در آزمون تونل ناموفق بود")
                }
            }
            var selected: Triple<String, String, Double>? = null
            var finalResult: TunnelHealthResult? = null
            for (candidate in successful.sortedByDescending { it.third }) {
                ensureOperationCurrent(operationToken)
                try {
                    activeConfig = candidate.first
                    serverOrFail().startOrReloadService(candidate.first, OverrideOptions(false, emptyList(), emptyList()))
                    finalResult = TunnelHealthCheck.run(1024L * 1024L)
                    ensureOperationCurrent(operationToken)
                    selected = candidate
                    break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    ensureOperationCurrent(operationToken)
                    Log.w(TAG, "Final VPN recheck failed for " + candidate.second.take(24) + " (" + error.javaClass.simpleName + ")")
                    benchmarkConfigs = applyBenchmarkResult(benchmarkConfigs, candidate.second, null, false)
                }
            }
            val chosen = selected ?: error("هیچ‌کدام از سرورها آزمون نهایی تونل را نگذرانند")
            val confirmed = finalResult ?: error("آزمون نهایی نتیجه‌ای نداشت")
            ensureOperationCurrent(operationToken)
            benchmarkConfigs = applyBenchmarkResult(benchmarkConfigs, chosen.second, confirmed, true)
            ConfigStorage.save(this, benchmarkConfigs)
            ensureOperationCurrent(operationToken)
            publishConnectionStatus("بهترین سرور انتخاب شد · " + confirmed.downloadMbps.toInt() + " Mbps")
            completed = true
            val speedLabel = "%.2f".format(java.util.Locale.US, confirmed.downloadMbps)
            sendBroadcast(Intent(ACTION_BENCHMARK_FINISHED).setPackage(packageName).putExtra("message", "آزمون تمام شد؛ " + tested + " سرور بررسی شد. بهترین سرعت تأییدشده: " + speedLabel + " Mbps"))
        } catch (cancelled: CancellationException) {
            runCatching { ConfigStorage.save(this, benchmarkConfigs) }
            sendBroadcast(Intent(ACTION_BENCHMARK_FINISHED).setPackage(packageName).putExtra("message", "آزمون توسط کاربر متوقف شد."))
            throw cancelled
        } catch (error: Throwable) {
            if (operationGeneration.get() != operationToken) {
                runCatching { ConfigStorage.save(this, benchmarkConfigs) }
                sendBroadcast(Intent(ACTION_BENCHMARK_FINISHED).setPackage(packageName)
                    .putExtra("message", "آزمون با شروع عملیات جدید متوقف شد."))
                throw CancellationException("VPN benchmark was superseded")
            }
            runCatching { ConfigStorage.save(this, benchmarkConfigs) }
            Log.e(TAG, "VPN benchmark failed (${error.javaClass.simpleName})")
            val failure = "آزمون سرعت ناموفق (" + error.javaClass.simpleName + ")"
            publishConnectionStatus(failure)
            sendBroadcast(Intent(ACTION_BENCHMARK_FINISHED).setPackage(packageName).putExtra("message", failure))
            if (!completed) stopTunnel(cancelOperation = false, expectedGeneration = operationToken)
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
            runCatching { server.goClose() }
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
        val generation = operationGeneration.incrementAndGet()
        operationJob?.cancel()
        serviceScope.launch {
            operationMutex.withLock {
                if (operationGeneration.get() != generation) return@withLock
                closeTunnelDescriptor()
                closeDefaultInterfaceMonitor(defaultInterfaceListener)
                activeConfig = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    override fun serviceReload() {
        val config = activeConfig ?: return
        serviceScope.launch {
            operationMutex.withLock {
                if (activeConfig != config || operationJob?.isActive == true) return@withLock
                runCatching {
                    commandServer?.startOrReloadService(config, OverrideOptions(false, emptyList(), emptyList()))
                }.onFailure { Log.e(TAG, "VPN reload failed (" + it.javaClass.simpleName + ")") }
            }
        }
    }

    override fun getSystemProxyStatus() = SystemProxyStatus(false, false)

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

        options.inet4Address.forEach { builder.addAddress(it.address, it.prefix) }
        options.inet6Address.forEach { builder.addAddress(it.address, it.prefix) }

        if (options.autoRoute) {
            if (options.dnsMode != DNSModeDisabled) {
                options.dnsServerAddress.forEach { builder.addDnsServer(it) }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (options.inet4RouteAddress.isNotEmpty()) {
                    options.inet4RouteAddress.forEach {
                        builder.addRoute(IpPrefix(InetAddress.getByName(it.address), it.prefix))
                    }
                } else if (options.inet4Address.isNotEmpty()) {
                    builder.addRoute("0.0.0.0", 0)
                }
                if (options.inet6RouteAddress.isNotEmpty()) {
                    options.inet6RouteAddress.forEach {
                        builder.addRoute(IpPrefix(InetAddress.getByName(it.address), it.prefix))
                    }
                } else if (options.inet6Address.isNotEmpty()) {
                    builder.addRoute("::", 0)
                }
                options.inet4RouteExcludeAddress.forEach {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(it.address), it.prefix))
                }
                options.inet6RouteExcludeAddress.forEach {
                    builder.excludeRoute(IpPrefix(InetAddress.getByName(it.address), it.prefix))
                }
            } else {
                options.inet4RouteRange.forEach { builder.addRoute(it.address, it.prefix) }
                options.inet6RouteRange.forEach { builder.addRoute(it.address, it.prefix) }
            }
            options.includePackage.forEach { packageName ->
                try {
                    builder.addAllowedApplication(packageName)
                } catch (error: PackageManager.NameNotFoundException) {
                    Log.w(TAG, "Allowed package not found: $packageName", error)
                }
            }
            options.excludePackage.forEach { packageName ->
                try {
                    builder.addDisallowedApplication(packageName)
                } catch (error: PackageManager.NameNotFoundException) {
                    Log.w(TAG, "Excluded package not found: $packageName", error)
                }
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
                    ipProtocol,
                    InetSocketAddress(sourceAddress, sourcePort),
                    InetSocketAddress(destinationAddress, destinationPort)
                )
            } else {
                libboxFindConnectionOwner(ipProtocol, sourceAddress, sourcePort, destinationAddress, destinationPort).userId
            }
        }.getOrDefault(Process.INVALID_UID)
        val packages = if (uid != Process.INVALID_UID) packageManager.getPackagesForUid(uid)?.toList().orEmpty() else emptyList()
        return ConnectionOwner(uid, packages.firstOrNull() ?: "", "", emptyList(), packages)
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListenerRef?) {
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
            val index = if (name.isNullOrBlank()) -1 else {
                runCatching { JavaNetworkInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1)
            }
            if (name.isNullOrBlank() || index < 0) {
                runCatching { activeListener.updateDefaultInterface("", -1, false, false) }
                return
            }
            runCatching {
                activeListener.updateDefaultInterface(
                    name,
                    index,
                    capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false,
                    false
                )
            }.onFailure { Log.w(TAG, "Default network update failed", it) }
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) = publish(network)
            override fun onLost(network: android.net.Network) {
                publish(connectivity.activeNetwork)
            }
            override fun onLinkPropertiesChanged(
                network: android.net.Network,
                linkProperties: android.net.LinkProperties
            ) {
                if (network == connectivity.activeNetwork) publish(network)
            }
            override fun onCapabilitiesChanged(
                network: android.net.Network,
                networkCapabilities: NetworkCapabilities
            ) {
                if (network == connectivity.activeNetwork) publish(network)
            }
        }
        defaultNetworkCallback = callback
        runCatching { connectivity.registerDefaultNetworkCallback(callback) }
            .onSuccess { publish(connectivity.activeNetwork) }
            .onFailure {
                defaultNetworkCallback = null
                defaultInterfaceListener = null
                listener?.close()
                Log.e(TAG, "Could not monitor default network", it)
            }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListenerRef?) {
        val current = defaultInterfaceListener
        if (listener != null && current !== listener) {
            listener.close()
            return
        }
        defaultInterfaceListener = null
        val callback = defaultNetworkCallback
        defaultNetworkCallback = null
        if (callback != null) {
            runCatching {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(callback)
            }
        }
        current?.close()
    }

    override fun getInterfaces(): List<LibboxNetworkInterface> {
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val interfaces = mutableListOf<LibboxNetworkInterface>()
        for (network in connectivity.allNetworks) {
            val link = connectivity.getLinkProperties(network) ?: continue
            val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
            val name = link.interfaceName ?: continue
            val systemInterface = JavaNetworkInterface.getByName(name) ?: continue
            val addresses = systemInterface.interfaceAddresses.mapNotNull { item ->
                val address = item.address.hostAddress ?: return@mapNotNull null
                val normalized = if (item.address is Inet6Address) item.address.hostAddress.substringBefore('%') else address
                "$normalized/${item.networkPrefixLength}"
            }
            val type = when {
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> InterfaceTypeWIFI
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> InterfaceTypeCellular
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> InterfaceTypeEthernet
                else -> InterfaceTypeOther
            }
            var flags = if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            } else 0
            if (systemInterface.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
            if (systemInterface.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
            if (runCatching { systemInterface.supportsMulticast() }.getOrDefault(false)) {
                flags = flags or OsConstants.IFF_MULTICAST
            }
            val gateways = link.routes
                .filter { it.destination.prefixLength == 0 }
                .mapNotNull { it.gateway }
                .filterNot { it.isAnyLocalAddress }
                .mapNotNull { it.hostAddress }
                .filter { it.isNotBlank() }
            interfaces.add(
                LibboxNetworkInterface(
                    index = systemInterface.index,
                    mtu = runCatching { systemInterface.mtu }.getOrDefault(0),
                    name = name,
                    addresses = addresses,
                    flags = flags,
                    type = type,
                    dnsServer = link.dnsServers.mapNotNull { it.hostAddress },
                    dnsSearchDomain = link.domains?.split(Regex("[,\\s]+"))?.filter { it.isNotBlank() }.orEmpty(),
                    gateway = gateways,
                    metered = !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                )
            )
        }
        return interfaces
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

    override fun startNeighborMonitor(listener: NeighborUpdateListenerRef?) = Unit

    override fun closeNeighborMonitor(listener: NeighborUpdateListenerRef?) {
        listener?.close()
    }

    override fun registerMyInterface(name: String) = Unit

    override fun usePlatformShell() = false

    override fun checkPlatformShell() {
        error("امکانات Shell در CCVPN پشتیبانی نمی‌شود")
    }

    override fun openShellSession(
        user: PlatformUser,
        command: String,
        environ: List<String>,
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

    override fun usePlatformAutoRedirect() = false

    override fun createAutoRedirect(options: ByteArray, handler: AutoRedirectHandlerRef?): AutoRedirectSession {
        error("Auto redirect پشتیبانی نمی‌شود")
    }
}
