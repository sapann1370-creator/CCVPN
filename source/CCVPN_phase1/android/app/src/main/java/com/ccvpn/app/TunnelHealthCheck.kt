package com.ccvpn.app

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

/**
 * These requests originate in the app process after the VPN is established.
 * Since their sockets are not protected(), Android routes them through the VPN TUN.
 */
object TunnelHealthCheck {
    suspend fun run(downloadBytes: Long = 1024L * 1024L): TunnelHealthResult = withContext(Dispatchers.IO) {
        val traceStart = System.nanoTime()
        val trace = request("https://www.cloudflare.com/cdn-cgi/trace", 7_000, 7_000)
        val traceText = trace.first
        val latency = (System.nanoTime() - traceStart) / 1_000_000L
        val exitIp = traceText.lineSequence()
            .firstOrNull { it.startsWith("ip=") }
            ?.substringAfter("ip=")
            ?.trim()
            .orEmpty()
        require(exitIp.isNotBlank()) { "پاسخ IP خروجی از مسیر VPN دریافت نشد" }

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
                    if (received > expectedBytes + 64 * 1024) {
                        error("حجم پاسخ آزمون بیش از حد مجاز است")
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        val elapsedSeconds = ((System.nanoTime() - started) / 1_000_000_000.0).coerceAtLeast(0.001)
        require(received > 0) { "داده‌ای از مسیر VPN دریافت نشد" }
        val mbps = received * 8.0 / elapsedSeconds / 1_000_000.0
        TunnelHealthResult(exitIp, latency, mbps, received)
    }

    private fun request(url: String, connectTimeout: Int, readTimeout: Int): Pair<String, Int> {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.connectTimeout = connectTimeout
        connection.readTimeout = readTimeout
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "CCVPN/0.1")
        return try {
            val status = connection.responseCode
            require(status in 200..299) { "آزمون مسیر VPN با HTTP $status ناموفق بود" }
            val text = connection.inputStream.bufferedReader().use { reader ->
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
            text to status
        } finally {
            connection.disconnect()
        }
    }
}
