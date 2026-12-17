package com.ccvpn.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Device-local configuration storage.
 * Share-link passwords and WireGuard private keys are encrypted with an Android Keystore AES-GCM key.
 */
object ConfigStorage {
    private const val PREFS = "ccvpn_local_configs"
    private const val KEY_ITEMS_LEGACY = "items"
    private const val KEY_ITEMS_ENCRYPTED = "items_encrypted"
    private const val KEY_ALIAS = "ccvpn_local_config_aes"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val GCM_IV_LENGTH = 12

    fun save(context: Context, configs: List<CollectedConfig>) {
        val array = JSONArray()
        configs.forEach { config ->
            array.put(
                JSONObject().apply {
                    put("id", config.id)
                    put("uri", config.uri)
                    put("protocol", config.protocol)
                    put("host", config.host)
                    put("port", config.port)
                    put("remark", config.remark)
                    put("countryCode", config.countryCode ?: JSONObject.NULL)
                    put("source", config.source)
                    put("ipAddress", config.ipAddress ?: JSONObject.NULL)
                    put("countryName", config.countryName ?: JSONObject.NULL)
                    put("tcpLatencyMs", config.tcpLatencyMs ?: JSONObject.NULL)
                    put("tcpReachable", config.tcpReachable ?: JSONObject.NULL)
                    put("lastTestAt", config.lastTestAt ?: JSONObject.NULL)
                    put("vpnLatencyMs", config.vpnLatencyMs ?: JSONObject.NULL)
                    put("vpnDownloadMbps", config.vpnDownloadMbps ?: JSONObject.NULL)
                    put("vpnWorking", config.vpnWorking ?: JSONObject.NULL)
                    put("vpnTestedAt", config.vpnTestedAt ?: JSONObject.NULL)
                    put("authUsername", config.authUsername ?: JSONObject.NULL)
                    put("authPassword", config.authPassword ?: JSONObject.NULL)
                }
            )
        }
        val encrypted = encrypt(array.toString())
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ITEMS_ENCRYPTED, encrypted)
            .remove(KEY_ITEMS_LEGACY)
            .apply()
    }


fun load(context: Context): List<CollectedConfig> {
    val prefs = context.applicationContext.getSharedPreferences(
        PREFS,
        Context.MODE_PRIVATE
    )

    val encrypted = prefs.getString(KEY_ITEMS_ENCRYPTED, null)

    val raw: String = try {
        if (!encrypted.isNullOrBlank()) {
            decrypt(encrypted)
        } else {
            prefs.getString(KEY_ITEMS_LEGACY, null) ?: return emptyList()
        }
    } catch (_: Exception) {
        return emptyList()
    }

    val parsed: List<CollectedConfig> = try {
        val array = JSONArray(raw)

        buildList<CollectedConfig> {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue

                val host = item.optString("host")
                    .removePrefix("[")
                    .removeSuffix("]")
                    .takeIf { it.isNotBlank() } ?: continue

                val port = item.optInt("port", -1)
                    .takeIf { it in 1..65535 } ?: continue

                val country = item.optString("countryCode")
                    .takeIf { it.isNotBlank() && it != "null" }

                add(
                    CollectedConfig(
                        id = item.optString("id", host),
                        uri = item.optString("uri"),
                        protocol = item.optString("protocol", "UNKNOWN"),
                        host = host,
                        port = port,
                        remark = item.optString("remark", host),
                        countryCode = country,
                        source = item.optString("source"),
                        ipAddress = item.optString("ipAddress")
                            .takeIf { it.isNotBlank() && it != "null" },
                        countryName = item.optString("countryName")
                            .takeIf { it.isNotBlank() && it != "null" },
                        tcpLatencyMs = if (item.isNull("tcpLatencyMs")) null
                            else item.optLong("tcpLatencyMs"),
                        tcpReachable = if (item.isNull("tcpReachable")) null
                            else item.optBoolean("tcpReachable"),
                        lastTestAt = if (item.isNull("lastTestAt")) null
                            else item.optLong("lastTestAt"),
                        vpnLatencyMs = if (item.isNull("vpnLatencyMs")) null
                            else item.optLong("vpnLatencyMs"),
                        vpnDownloadMbps = if (item.isNull("vpnDownloadMbps")) null
                            else item.optDouble("vpnDownloadMbps"),
                        vpnWorking = if (item.isNull("vpnWorking")) null
                            else item.optBoolean("vpnWorking"),
                        vpnTestedAt = if (item.isNull("vpnTestedAt")) null
                            else item.optLong("vpnTestedAt"),
                        authUsername = item.optString("authUsername")
                            .takeIf { it.isNotBlank() && it != "null" },
                        authPassword = item.optString("authPassword")
                            .takeIf { it.isNotBlank() && it != "null" }
                    )
                )
            }
        }
    } catch (_: Exception) {
        return emptyList()
    }

    if (encrypted.isNullOrBlank() && parsed.isNotEmpty()) {
        save(context, parsed)
    }

    return parsed
}

    fun clear(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_ITEMS_LEGACY)
            .remove(KEY_ITEMS_ENCRYPTED)
            .apply()
    }

    private fun encrypt(plainText: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val combined = ByteArrayOutputStream().apply {
            write(cipher.iv)
            write(encrypted)
        }.toByteArray()
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val combined = Base64.decode(encoded, Base64.NO_WRAP)
        require(combined.size > GCM_IV_LENGTH) { "داده رمزنگاری‌شده ناقص است" }
        val iv = combined.copyOfRange(0, GCM_IV_LENGTH)
        val encrypted = combined.copyOfRange(GCM_IV_LENGTH, combined.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(encrypted).toString(Charsets.UTF_8)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }
}
