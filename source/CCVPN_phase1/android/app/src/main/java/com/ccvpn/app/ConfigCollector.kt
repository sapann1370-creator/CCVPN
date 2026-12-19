package com.ccvpn.app

import android.text.Html
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale

data class CollectedConfig(
    val id: String,
    val uri: String,
    val protocol: String,
    val host: String,
    val port: Int,
    val remark: String,
    val countryCode: String?,
    val source: String = "",
    val ipAddress: String? = null,
    val countryName: String? = null,
    val tcpLatencyMs: Long? = null,
    val tcpReachable: Boolean? = null,
    val lastTestAt: Long? = null,
    val vpnLatencyMs: Long? = null,
    val vpnDownloadMbps: Double? = null,
    val vpnWorking: Boolean? = null,
    val vpnTestedAt: Long? = null,
    val authUsername: String? = null,
    val authPassword: String? = null
) {
    val stableKey: String
        get() {
            // Keep transport, TLS, SNI, path and credential variants distinct.
            // A fragment is only a display remark and must not create a duplicate.
            val fingerprint = MessageDigest.getInstance("SHA-256")
                .digest(uri.substringBefore('#').toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            return "${protocol}|${host.lowercase(Locale.ROOT)}|${port}|${fingerprint}"
        }
}

data class CollectionReport(val configs: List<CollectedConfig>, val successfulSources: Int, val failedSources: Int, val emptySources: Int)

object ConfigCollector {
    private const val MAX_CONFIGS_PER_SOURCE = 1200
    private const val MAX_CONFIGS_TOTAL = 4000

    // Public feeds only. All returned configurations are untrusted and unverified.
    private val sources = listOf(
        "https://raw.githubusercontent.com/morpheusadam/v2ray-config/main/subs/bundles/best.txt",
        "https://raw.githubusercontent.com/imnocrew/vpn-configs/master/top200.txt",
        "https://raw.githubusercontent.com/V2RayRoot/V2RayConfig/main/Config/vless.txt",
        "https://raw.githubusercontent.com/V2RayRoot/V2RayConfig/main/Config/vmess.txt",
        "https://raw.githubusercontent.com/V2RayRoot/V2RayConfig/main/Config/trojan.txt",
        "https://raw.githubusercontent.com/V2RayRoot/V2RayConfig/main/Config/shadowsocks.txt",
        "https://raw.githubusercontent.com/freeVpnMan/abc-configs-free-vpn-proxy/main/README.md",
        "https://raw.githubusercontent.com/Alirewa/V2ray-Configs/main/sub1.txt",
        "https://raw.githubusercontent.com/Alirewa/V2ray-Configs/main/sub2.txt",
        "https://raw.githubusercontent.com/Alirewa/V2ray-Configs/main/sub3.txt",
        "https://raw.githubusercontent.com/Alirewa/V2ray-Configs/main/config.txt",
        "https://raw.githubusercontent.com/0xRadikal/Free-v2ray-Configs/main/verified/configs_base64.txt",
        "https://t.me/s/abc_vpn_configs",
        "https://t.me/s/oneclickvpnkeys",
        "https://t.me/s/OnlineVpnConfigs"
    )

    private val configPattern = Regex(
        "(?i)(?:vless|vmess|trojan|ss|hysteria2|tuic|socks5?)://[^\\s\\x22\\x27<>]+"
    )

    private data class SourceResult(
        val configs: List<CollectedConfig>,
        val failed: Boolean
    )

    suspend fun collect(): CollectionReport = withContext(Dispatchers.IO) {
        // At most three simultaneous requests to reduce load on the phone and public hosts.
        val semaphore = Semaphore(3)
        val results = coroutineScope {
            sources.map { source ->
                async {
                    semaphore.withPermit {
                        try {
                            val body = download(source)
                            val decoded = decodeIfBase64(body)
                            val readable = if (source.contains("t.me/s/")) {
                                Html.fromHtml(decoded, Html.FROM_HTML_MODE_LEGACY).toString()
                            } else decoded

                            val candidates = LinkedHashSet<String>()
                            readable.lineSequence().map { it.trim() }
                                .filter { it.isNotBlank() }
                                .forEach { candidates.add(it) }
                            configPattern.findAll(decoded).forEach { candidates.add(it.value) }
                            configPattern.findAll(readable).forEach { candidates.add(it.value) }

                            val parsed = LinkedHashMap<String, CollectedConfig>()
                            candidates.forEach { candidate ->
                                if (parsed.size >= MAX_CONFIGS_PER_SOURCE) return@forEach
                                val normalized = candidate.trim().trimEnd(',', ';', ')', ']', '}')
                                    .replace("&amp;", "&")
                                val item = parseConfig(normalized, source) ?: return@forEach
                                val key = item.stableKey
                                if (!parsed.containsKey(key)) parsed[key] = item
                            }
                            SourceResult(parsed.values.toList(), false)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // One unavailable feed must not cancel the other sources.
                            SourceResult(emptyList(), true)
                        }
                    }
                }
            }.awaitAll()
        }

        val unique = LinkedHashMap<String, CollectedConfig>()
        results.forEach { result ->
            result.configs.forEach { item ->
                if (unique.size >= MAX_CONFIGS_TOTAL) return@forEach
                val key = item.stableKey
                if (!unique.containsKey(key)) unique[key] = item
            }
        }
        CollectionReport(
            configs = unique.values.toList(),
            successfulSources = results.count { !it.failed },
            failedSources = results.count { it.failed },
            emptySources = results.count { !it.failed && it.configs.isEmpty() }
        )
    }

    private fun download(source: String): String {
        val connection = URL(source).openConnection() as HttpURLConnection
        connection.connectTimeout = 8000
        connection.readTimeout = 12000
        connection.instanceFollowRedirects = true
        connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) CCVPN/0.1")
        connection.setRequestProperty("Accept", "text/plain,text/html,*/*")
        try {
            val status = connection.responseCode
            if (status !in 200..299) {
                throw IllegalStateException("Source returned HTTP $status")
            }
            val declaredSize = connection.contentLengthLong
            if (declaredSize > 3L * 1024 * 1024) {
                throw IllegalStateException("Source is too large")
            }
            connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > 3 * 1024 * 1024) throw IllegalStateException("Source is too large")
                    output.write(buffer, 0, count)
                }
                return output.toString("UTF-8")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun decodeIfBase64(value: String): String {
        val compact = value.trim().replace("\\s".toRegex(), "")
        if (compact.length < 80 || compact.contains("://")) return value
        return try {
            val padded = compact + "=".repeat((4 - compact.length % 4) % 4)
            val decoded = Base64.decode(padded, Base64.DEFAULT or Base64.URL_SAFE).toString(Charsets.UTF_8)
            if (configPattern.containsMatchIn(decoded)) decoded else value
        } catch (_: Exception) {
            value
        }
    }

    private fun parseConfig(raw: String, source: String): CollectedConfig? {
        val line = raw.trim()
        val lower = line.lowercase(Locale.ROOT)
        val protocol = listOf(
            "vless", "vmess", "trojan", "ss", "hysteria2",
            "tuic", "socks5", "socks"
        ).firstOrNull { lower.startsWith("$it://") } ?: return null

        return try {
            val remark = try {
                URLDecoder.decode(line.substringAfter('#', "").replace("+", "%2B"), "UTF-8")
            } catch (_: Exception) { "" }

            if (protocol == "vmess") {
                val encoded = line.substringAfter("://").substringBefore('#').trim()
                val padded = encoded + "=".repeat((4 - encoded.length % 4) % 4)
                val jsonText = Base64.decode(padded, Base64.DEFAULT or Base64.URL_SAFE).toString(Charsets.UTF_8)
                val json = JSONObject(jsonText)
                val host = json.optString("add").takeIf { it.isNotBlank() }?.let(::normalizeHost) ?: return null
                val port = json.optString("port").toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                val id = json.optString("id").takeIf { it.isNotBlank() } ?: return null
                return CollectedConfig(id, line, "VMESS", host, port, remark.ifBlank { host }, countryFrom(remark), source)
            }

            val parsedUri = if (protocol == "ss") parseShadowsocksUri(line) else URI(line.substringBefore('#'))
            val host = parsedUri.host?.takeIf { it.isNotBlank() }?.let(::normalizeHost) ?: return null
            val port = parsedUri.port.takeIf { it in 1..65535 } ?: return null
            if (protocol in setOf("vless", "trojan", "hysteria2", "hysteria", "tuic") &&
                parsedUri.userInfo.isNullOrBlank()
            ) return null
            val id = parsedUri.userInfo?.take(48) ?: host
            CollectedConfig(
                id = id,
                uri = line,
                protocol = protocol.uppercase(Locale.ROOT),
                host = host,
                port = port,
                remark = remark.ifBlank { host },
                countryCode = countryFrom(remark),
                source = source
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun parseShadowsocksUri(line: String): URI {
        val rawPayload = line.substringAfter("ss://").substringBefore('#')
        if (rawPayload.contains("@")) return URI("ss://$rawPayload")
        val encodedPart = rawPayload.substringBefore('?')
        val padded = encodedPart + "=".repeat((4 - encodedPart.length % 4) % 4)
        val decoded = try {
            Base64.decode(padded, Base64.DEFAULT or Base64.URL_SAFE).toString(Charsets.UTF_8)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid Shadowsocks URI")
        }
        val suffix = rawPayload.substringAfter('?', "").let { if (it.isBlank()) "" else "?$it" }
        return URI("ss://$decoded$suffix")
    }

    private fun normalizeHost(host: String): String = host.removePrefix("[").removeSuffix("]")

    private fun countryFrom(remark: String): String? =
        Regex("\\[([A-Za-z]{2})\\]").find(remark)?.groupValues?.get(1)?.uppercase(Locale.ROOT)
}
