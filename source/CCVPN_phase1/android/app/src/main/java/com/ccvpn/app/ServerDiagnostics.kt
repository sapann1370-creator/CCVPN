package com.ccvpn.app

import android.content.Context
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder

/**
 * Preliminary endpoint diagnostics only.
 * A successful TCP connection does NOT prove that a proxy handshake or VPN tunnel works.
 */
object ServerDiagnostics {
    private const val GEO_PREFS = "ccvpn_geo_cache"
    private const val GEO_LOOKUP_LIMIT_PER_RUN = 100
    private const val TCP_TIMEOUT_MS = 2500

    suspend fun audit(context: Context, configs: List<CollectedConfig>): List<CollectedConfig> =
        withContext(Dispatchers.IO) {
            val geoLookups = java.util.concurrent.atomic.AtomicInteger(0)
            val semaphore = Semaphore(8)
            coroutineScope {
                configs.map { config ->
                    async {
                        semaphore.withPermit {
                            auditOne(context.applicationContext, config, geoLookups)
                        }
                    }
                }.awaitAll()
            }
        }

    private fun auditOne(
        context: Context,
        config: CollectedConfig,
        geoLookups: java.util.concurrent.atomic.AtomicInteger
    ): CollectedConfig {
        val resolved = try {
            InetAddress.getAllByName(config.host).firstOrNull()?.hostAddress?.substringBefore('%')
        } catch (_: Exception) {
            null
        }

        val geo = if (resolved != null && config.countryName.isNullOrBlank()) {
            lookupCountry(context, resolved, geoLookups)
        } else null

        var latency: Long? = null
        var reachable = false
        if (resolved != null) {
            val started = System.nanoTime()
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(resolved, config.port), TCP_TIMEOUT_MS)
                }
                latency = (System.nanoTime() - started) / 1_000_000L
                reachable = true
            } catch (_: Exception) {
                reachable = false
            }
        }

        return config.copy(
            ipAddress = resolved ?: config.ipAddress,
            countryCode = geo?.first ?: config.countryCode,
            countryName = config.countryName ?: geo?.second,
            tcpLatencyMs = latency,
            tcpReachable = reachable,
            lastTestAt = System.currentTimeMillis()
        )
    }

    private fun lookupCountry(
        context: Context,
        ip: String,
        geoLookups: java.util.concurrent.atomic.AtomicInteger
    ): Pair<String, String>? {
        val prefs = context.getSharedPreferences(GEO_PREFS, Context.MODE_PRIVATE)
        val cached = prefs.getString(ip, null)
        if (!cached.isNullOrBlank()) {
            return try {
                val json = JSONObject(cached)
                val savedAt = json.optLong("savedAt", 0L)
                if (System.currentTimeMillis() - savedAt > 30L * 24 * 60 * 60 * 1000) {
                    prefs.edit().remove(ip).apply()
                    null
                } else {
                    json.optString("code").takeIf { it.length == 2 }?.let { code ->
                        code to json.optString("name").ifBlank { code }
                    }
                }
            } catch (_: Exception) {
                null
            }
        }

        // Free endpoint has a daily quota. Cache results and cap new lookups per run.
        if (geoLookups.incrementAndGet() > GEO_LOOKUP_LIMIT_PER_RUN) return null

        return try {
            val encodedIp = URLEncoder.encode(ip, "UTF-8")
            val connection = URL("https://ipwho.is/$encodedIp").openConnection() as HttpURLConnection
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.setRequestProperty("Accept", "application/json")
            try {
                if (connection.responseCode !in 200..299) return null
                val body = connection.inputStream.use { input ->
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > 64 * 1024) return null
                        output.write(buffer, 0, count)
                    }
                    output.toString("UTF-8")
                }
                val json = JSONObject(body)
                if (!json.optBoolean("success", false)) return null
                val code = json.optString("country_code").uppercase()
                val name = json.optString("country")
                if (!code.matches(Regex("[A-Z]{2}")) || name.isBlank()) return null
                prefs.edit().putString(ip, JSONObject().put("code", code).put("name", name).put("savedAt", System.currentTimeMillis()).toString()).apply()
                code to name
            } finally {
                connection.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }
}
