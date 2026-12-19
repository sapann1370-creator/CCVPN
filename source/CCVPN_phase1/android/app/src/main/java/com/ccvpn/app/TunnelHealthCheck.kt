package com.ccvpn.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

data class TunnelHealthResult(
    val exitIp: String,
    val latencyMs: Long,
    val downloadMbps: Double,
    val downloadedBytes: Long
)

data class TunnelConnectivityResult(
    val exitIp: String,
    val latencyMs: Long
)

/**
 * Connectivity requests are issued by the app process after the TUN is established,
 * so Android routes them through the VPN. Several independent IP endpoints are tried
 * to avoid treating one blocked measurement provider as a dead VPN.
 */
object TunnelHealthCheck {
    // Fast endpoints first: smart-connect should confirm a tunnel quickly.
    private val ipEndpoints = listOf(
        "https://api.ipify.org?format=text",
        "https://www.cloudflare.com/cdn-cgi/trace"
    )

    suspend fun checkConnectivity(): TunnelConnectivityResult = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        var lastError: Exception? = null
        for (endpoint in ipEndpoints) {
            try {
                val body = request(endpoint, 2500, 2500)
                val ip = body.lineSequence()
                    .firstOrNull { it.startsWith("ip=") }
                    ?.substringAfter("ip=")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
                    ?: body.trim().lineSequence().firstOrNull().orEmpty()
                require(ip.matches(Regex("[0-9a-fA-F:.]{3,64}"))) {
                    "پاسخ IP خروجی معتبر نبود"
                }
                return@withContext TunnelConnectivityResult(
                    ip,
                    ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(1L)
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
            }
        }
        throw IllegalStateException(
            "هیچ سرویس بررسی IP از مسیر تونل پاسخ نداد",
            lastError
        )
    }

    suspend fun run(downloadBytes: Long = 1024L * 1024L): TunnelHealthResult = withContext(Dispatchers.IO) {
        val connectivity = checkConnectivity()
        val expectedBytes = downloadBytes.coerceIn(256L * 1024L, 5L * 1024L * 1024L)
        val connection = URL("https://speed.cloudflare.com/__down?bytes=$expectedBytes")
            .openConnection() as HttpURLConnection
        connection.connectTimeout = 8_000
        connection.readTimeout = 15_000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "CCVPN/0.1")
        val started = System.nanoTime()
        var received = 0L
        try {
            require(connection.responseCode in 200..299) { "سرور سنجش سرعت پاسخ معتبر نداد" }
            connection.inputStream.use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    received += count
                    if (received > expectedBytes + 64 * 1024) {
                        error("حجم پاسخ آزمون سرعت بیش از حد مجاز است")
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        require(received >= expectedBytes) { "داده دریافتی آزمون سرعت ناقص بود: $received از $expectedBytes بایت" }
        val elapsedSeconds = ((System.nanoTime() - started) / 1_000_000_000.0).coerceAtLeast(0.001)
        val mbps = received * 8.0 / elapsedSeconds / 1_000_000.0
        TunnelHealthResult(connectivity.exitIp, connectivity.latencyMs, mbps, received)
    }

    private fun request(url: String, connectTimeout: Int, readTimeout: Int): String {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = connectTimeout
        connection.readTimeout = readTimeout
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "CCVPN/0.1")
        return try {
            val status = connection.responseCode
            require(status in 200..299) { "آزمون مسیر VPN با HTTP $status ناموفق بود" }
            connection.inputStream.bufferedReader().use { reader ->
                val result = StringBuilder()
                val buffer = CharArray(2048)
                var total = 0
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > 16 * 1024) error("پاسخ آزمون بیش از حد مجاز است")
                    result.append(buffer, 0, count)
                }
                result.toString()
            }
        } finally {
            connection.disconnect()
        }
    }
}
