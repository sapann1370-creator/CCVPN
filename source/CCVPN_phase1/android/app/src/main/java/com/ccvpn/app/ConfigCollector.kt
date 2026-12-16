package com.ccvpn.app

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URI
import java.net.URL
import java.net.URLDecoder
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
    // Public community feeds. Their contents are untrusted and are not proof that a proxy works.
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
                decodeIfBase64(body).lineSequence().forEach lineLoop@{ raw ->
                    val line = raw.trim().replace("&amp;", "&")
                    val item = parseConfig(line) ?: return@lineLoop
                    val key = "${item.protocol}|${item.host.lowercase(Locale.ROOT)}|${item.port}|${item.id}"
                    if (!found.containsKey(key)) found[key] = item
                }
                connection.disconnect()
            } catch (_: Exception) {
                // Keep processing the remaining public feeds if one source is unavailable.
            }
        }
        found.values.toList()
    }

    private fun decodeIfBase64(value: String): String {
        val compact = value.trim().replace("\\s".toRegex(), "")
        if (compact.length < 80) return value
        return try {
            val decoded = Base64.decode(compact, Base64.DEFAULT).toString(Charsets.UTF_8)
            if (decoded.contains("://") && decoded.count { it == '\\n' } > 0) decoded else value
        } catch (_: Exception) {
            value
        }
    }

    private fun parseConfig(line: String): CollectedConfig? {
        val lower = line.lowercase(Locale.ROOT)
        val protocol = listOf("vless", "vmess", "trojan", "ss", "ssr", "hysteria2", "hysteria", "tuic", "wireguard")
            .firstOrNull { lower.startsWith("$it://") } ?: return null

        return try {
            val remark = try {
                URLDecoder.decode(line.substringAfter('#', ""), "UTF-8")
            } catch (_: Exception) { "" }

            if (protocol == "vmess") {
                val encoded = line.substringAfter("://").substringBefore('#')
                val jsonText = Base64.decode(encoded, Base64.DEFAULT).toString(Charsets.UTF_8)
                val json = JSONObject(jsonText)
                val host = json.optString("add").takeIf { it.isNotBlank() } ?: return null
                val port = json.optString("port").toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                val id = json.optString("id", host)
                return CollectedConfig(id, line, "VMESS", host, port, remark.ifBlank { host }, countryFrom(remark))
            }

            val uri = URI(line.substringBefore('#'))
            val host = uri.host ?: return null
            val port = uri.port.takeIf { it in 1..65535 } ?: return null
            val id = uri.userInfo?.take(24) ?: host
            CollectedConfig(id, line, protocol.uppercase(Locale.ROOT), host, port, remark.ifBlank { host }, countryFrom(remark))
        } catch (_: Exception) {
            null
        }
    }

    private fun countryFrom(remark: String): String? =
        Regex("\\[([A-Za-z]{2})\\]").find(remark)?.groupValues?.get(1)?.uppercase(Locale.ROOT)
}
