package com.ccvpn.app

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.URL
import java.util.Locale

data class CollectedConfig(
    val id: String,
    val uri: String,
    val protocol: String,
    val host: String,
    val port: Int,
    val remark: String,
    val countryCode: String?
)

object ConfigCollector {
    private val sources = listOf(
        "https://raw.githubusercontent.com/morpheusadam/v2ray-config/main/subs/bundles/best.txt",
        "https://raw.githubusercontent.com/imnocrew/vpn-configs/master/top200.txt"
    )

    suspend fun collect(): List<CollectedConfig> = withContext(Dispatchers.IO) {
        val found = LinkedHashMap<String, CollectedConfig>()
        sources.forEach { source ->
            try {
                val connection = URL(source).openConnection()
                connection.connectTimeout = 12000
                connection.readTimeout = 20000
                connection.setRequestProperty("User-Agent", "CCVPN-Android/0.1")
                val body = connection.getInputStream().bufferedReader(Charsets.UTF_8).use { it.readText() }
                val decoded = decodeIfBase64(body)
                decoded.lineSequence().forEach { raw ->
                    val line = raw.trim().replace("&amp;", "&")
                    val item = parseConfig(line) ?: return@forEach
                    val key = "${item.protocol}|${item.host.lowercase(Locale.ROOT)}|${item.port}|${item.id}"
                    if (!found.containsKey(key)) found[key] = item
                }
                connection.getInputStream().close()
            } catch (_: Exception) {
                // A failed public source must not prevent other sources from being processed.
            }
        }
        found.values.toList()
    }

    private fun decodeIfBase64(value: String): String {
        val compact = value.trim().replace("\\s".toRegex(), "")
        if (compact.isEmpty() || compact.length < 80) return value
        return try {
            val bytes = Base64.decode(compact, Base64.DEFAULT)
            val decoded = bytes.toString(Charsets.UTF_8)
            val useful = decoded.count { it == ':' || it == '/' || it == '\\n' }
            if (decoded.isNotBlank() && useful > 10) decoded else value
        } catch (_: Exception) {
            value
        }
    }

    private fun parseConfig(line: String): CollectedConfig? {
        val lower = line.lowercase(Locale.ROOT)
        val protocol = listOf("vless", "vmess", "trojan", "ss", "ssr", "hysteria2", "hysteria", "tuic", "wireguard")
            .firstOrNull { lower.startsWith("$it://") } ?: return null

        // VMess links carry a second Base64-encoded JSON payload; they are retained for engine parsing later.
        val safeUri = line.substringBefore('#')
        return try {
            val uri = URI(safeUri)
            val host = uri.host ?: return null
            val port = uri.port.takeIf { it in 1..65535 } ?: return null
            val remark = try {
                java.net.URLDecoder.decode(line.substringAfter('#', ""), "UTF-8")
            } catch (_: Exception) { "" }
            val country = Regex("\\[([A-Za-z]{2})\\]").find(remark)?.groupValues?.get(1)?.uppercase(Locale.ROOT)
            val id = uri.userInfo?.take(24) ?: host
            CollectedConfig(id, line, protocol.uppercase(Locale.ROOT), host, port, remark.ifBlank { host }, country)
        } catch (_: Exception) {
            null
        }
    }
}
