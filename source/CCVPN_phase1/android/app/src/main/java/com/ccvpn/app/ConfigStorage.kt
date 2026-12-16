package com.ccvpn.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Stores collected public configurations on this device only.
 * Saved configurations are not proof that a server is reachable or safe.
 */
object ConfigStorage {
    private const val PREFS = "ccvpn_local_configs"
    private const val KEY_ITEMS = "items"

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
                }
            )
        }
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ITEMS, array.toString())
            .apply()
    }

    fun load(context: Context): List<CollectedConfig> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ITEMS, null) ?: return emptyList()

        return try {
            val array = JSONArray(raw)
            buildList {
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val host = item.optString("host").takeIf { it.isNotBlank() } ?: continue
                    val port = item.optInt("port", -1).takeIf { it in 1..65535 } ?: continue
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
                            source = item.optString("source")
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun clear(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_ITEMS)
            .apply()
    }
}
