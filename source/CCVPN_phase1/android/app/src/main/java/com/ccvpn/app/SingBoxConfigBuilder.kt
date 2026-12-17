package com.ccvpn.app

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder

/**
 * Converts a deliberately limited set of public share links into a sing-box
 * configuration. Unsupported or malformed links are rejected, never guessed.
 */
object SingBoxConfigBuilder {
    private val supported = setOf("VLESS", "VMESS", "TROJAN", "SS", "HYSTERIA2", "TUIC", "SOCKS5", "SOCKS", "WIREGUARD", "OPENVPN")

    fun supports(config: CollectedConfig): Boolean = config.protocol.uppercase() in supported

    fun build(config: CollectedConfig): String {
        require(supports(config)) { "این پروتکل فعلاً پشتیبانی نمی‌شود" }
        if (config.protocol.equals("WIREGUARD", true)) return SingBoxEndpointProfiles.buildWireGuard(config.uri)
        if (config.protocol.equals("OPENVPN", true)) return SingBoxEndpointProfiles.buildOpenVpn(config.uri, config.authUsername, config.authPassword)
        val outbound = when (config.protocol.uppercase()) {
            "VLESS" -> vless(config.uri)
            "VMESS" -> vmess(config.uri)
            "TROJAN" -> trojan(config.uri)
            "SS" -> shadowsocks(config.uri)
            "HYSTERIA2" -> hysteria2(config.uri)
            "TUIC" -> tuic(config.uri)
            "SOCKS", "SOCKS5" -> socks(config.uri)
            else -> error("پروتکل پشتیبانی نمی‌شود")
        }
        outbound.put("tag", "proxy")

        val tun = JSONObject()
            .put("type", "tun")
            .put("tag", "tun-in")
            .put("address", JSONArray().put("172.19.0.1/30").put("fdfe:dcba:9876::1/126"))
            .put("mtu", 1400)
            .put("auto_route", true)
            .put("strict_route", true)
            .put("stack", "mixed")

        val direct = JSONObject().put("type", "direct").put("tag", "direct")
        val block = JSONObject().put("type", "block").put("tag", "block")
        val dnsServer = JSONObject()
            .put("type", "https")
            .put("tag", "dns-remote")
            .put("server", "1.1.1.1")
            .put("server_port", 443)
            .put("path", "/dns-query")
            .put("detour", "proxy")

        return JSONObject()
            .put("log", JSONObject().put("level", "warn"))
            .put("dns", JSONObject().put("servers", JSONArray().put(dnsServer)).put("final", "dns-remote"))
            .put("inbounds", JSONArray().put(tun))
            .put("outbounds", JSONArray().put(outbound).put(direct).put(block))
            .put("route", JSONObject().put("auto_detect_interface", true).put("final", "proxy"))
            .toString()
    }

    private fun vless(link: String): JSONObject {
        val uri = URI(link.substringBefore('#'))
        val uuid = decode(uri.rawUserInfo ?: error("شناسه VLESS موجود نیست"))
        val q = query(uri.rawQuery)
        val out = base("vless", uri.host, uri.port).put("uuid", uuid)
        q["flow"]?.takeIf { it.isNotBlank() }?.let { out.put("flow", it) }
        addTls(out, q, q["security"] in setOf("tls", "reality"))
        addTransport(out, q)
        return out
    }

    private fun vmess(link: String): JSONObject {
        val encoded = link.substringAfter("://").substringBefore('#')
        val json = JSONObject(decodeBase64(encoded))
        val host = json.optString("add")
        val port = json.optString("port").toIntOrNull() ?: -1
        val uuid = json.optString("id")
        require(host.isNotBlank() && port in 1..65535 && uuid.isNotBlank()) { "کانفیگ VMess ناقص است" }
        val out = base("vmess", host, port)
            .put("uuid", uuid)
            .put("security", json.optString("scy").ifBlank { "auto" })
        if (json.optInt("aid", 0) > 0) out.put("alter_id", json.optInt("aid"))
        val q = mutableMapOf<String, String>()
        val network = json.optString("net")
        if (network.isNotBlank()) q["type"] = if (network.equals("h2", true)) "http" else network
        json.optString("host").takeIf { it.isNotBlank() }?.let { q["host"] = it }
        json.optString("path").takeIf { it.isNotBlank() }?.let { q["path"] = it }
        json.optString("sni").takeIf { it.isNotBlank() }?.let { q["sni"] = it }
        json.optString("tls").takeIf { it.equals("tls", true) || it.equals("true", true) }?.let { q["security"] = "tls" }
        addTls(out, q, q["security"] == "tls")
        addTransport(out, q)
        return out
    }

    private fun trojan(link: String): JSONObject {
        val uri = URI(link.substringBefore('#'))
        val password = decode(uri.rawUserInfo ?: error("رمز Trojan موجود نیست"))
        val q = query(uri.rawQuery)
        val out = base("trojan", uri.host, uri.port).put("password", password)
        addTls(out, q, true)
        addTransport(out, q)
        return out
    }

    private fun shadowsocks(link: String): JSONObject {
        val uri = URI(link.substringBefore('#'))
        require(query(uri.rawQuery)["plugin"].isNullOrBlank()) { "افزونه‌های Shadowsocks فعلاً پشتیبانی نمی‌شوند" }
        var userInfo = uri.rawUserInfo
        var host = uri.host
        var port = uri.port
        if (userInfo.isNullOrBlank()) {
            val raw = link.substringAfter("ss://").substringBefore('#').substringBefore('?')
            val decoded = decodeBase64(raw)
            val at = decoded.lastIndexOf('@')
            require(at > 0) { "لینک Shadowsocks نامعتبر است" }
            userInfo = decoded.substring(0, at)
            val endpoint = URI("ss://" + decoded.substring(at + 1))
            host = endpoint.host
            port = endpoint.port
        }
        var auth = decode(userInfo)
        if (!auth.contains(':')) auth = decodeBase64(auth)
        val split = auth.indexOf(':')
        require(split > 0) { "روش رمزنگاری Shadowsocks مشخص نیست" }
        return base("shadowsocks", host, port)
            .put("method", auth.substring(0, split))
            .put("password", auth.substring(split + 1))
    }

    private fun hysteria2(link: String): JSONObject {
        val uri = URI(link.substringBefore('#'))
        val q = query(uri.rawQuery)
        val auth = decode(uri.rawUserInfo ?: error("رمز Hysteria2 موجود نیست"))
        val out = base("hysteria2", uri.host, uri.port).put("password", auth)
        addTls(out, q, true)
        q["obfs"]?.takeIf { it.isNotBlank() }?.let { type ->
            val password = q["obfs-password"].orEmpty()
            require(password.isNotBlank()) { "رمز obfs در Hysteria2 موجود نیست" }
            out.put("obfs", JSONObject().put("type", type).put("password", password))
        }
        return out
    }

    private fun tuic(link: String): JSONObject {
        val uri = URI(link.substringBefore('#'))
        val auth = decode(uri.rawUserInfo ?: error("شناسه TUIC موجود نیست"))
        val parts = auth.split(':', limit = 2)
        require(parts.size == 2 && parts.all { it.isNotBlank() }) { "شناسه یا رمز TUIC نامعتبر است" }
        val q = query(uri.rawQuery)
        val out = base("tuic", uri.host, uri.port)
            .put("uuid", parts[0])
            .put("password", parts[1])
            .put("congestion_control", q["congestion_control"] ?: "bbr")
        addTls(out, q, true)
        return out
    }

    private fun socks(link: String): JSONObject {
        val uri = URI(link.substringBefore('#'))
        val out = base("socks", uri.host, uri.port).put("version", "5")
        uri.rawUserInfo?.let { raw ->
            val auth = decode(raw).split(':', limit = 2)
            if (auth.size == 2) out.put("username", auth[0]).put("password", auth[1])
        }
        return out
    }

    private fun base(type: String, host: String?, port: Int): JSONObject {
        require(!host.isNullOrBlank() && port in 1..65535) { "آدرس یا پورت سرور نامعتبر است" }
        val normalizedHost = host!!.removePrefix("[").removeSuffix("]")
        return JSONObject().put("type", type).put("server", normalizedHost).put("server_port", port)
    }

    private fun addTls(out: JSONObject, q: Map<String, String>, enabled: Boolean) {
        if (!enabled) return
        val tls = JSONObject().put("enabled", true)
        q["sni"]?.takeIf { it.isNotBlank() }?.let { tls.put("server_name", it) }
        q["alpn"]?.takeIf { it.isNotBlank() }?.let { value ->
            tls.put("alpn", JSONArray(value.split(',').map { it.trim() }.filter { it.isNotBlank() }))
        }
        q["fp"]?.takeIf { it.isNotBlank() }?.let {
            tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", it))
        }
        if (q["insecure"] == "1" || q["allowInsecure"] == "1" || q["allow_insecure"] == "true") {
            tls.put("insecure", true)
        }
        if (q["security"] == "reality" || (!q["pbk"].isNullOrBlank())) {
            val publicKey = q["pbk"].orEmpty()
            require(publicKey.isNotBlank()) { "کلید عمومی Reality (pbk) موجود نیست" }
            val reality = JSONObject().put("enabled", true).put("public_key", publicKey)
            q["sid"]?.takeIf { it.isNotBlank() }?.let { reality.put("short_id", it) }
            tls.put("reality", reality)
        }
        out.put("tls", tls)
    }

    private fun addTransport(out: JSONObject, q: Map<String, String>) {
        val type = q["type"]?.lowercase() ?: return
        if (type in setOf("tcp", "raw")) return
        require(type in setOf("ws", "grpc", "http", "httpupgrade")) {
            "انتقال $type در این نسخه پشتیبانی نمی‌شود"
        }
        val transport = JSONObject().put("type", type)
        q["path"]?.takeIf { it.isNotBlank() }?.let { transport.put("path", it) }
        q["serviceName"]?.takeIf { it.isNotBlank() }?.let { transport.put("service_name", it) }
        q["host"]?.takeIf { it.isNotBlank() }?.let { host ->
            transport.put("headers", JSONObject().put("Host", host))
        }
        out.put("transport", transport)
    }

    private fun query(raw: String?): MutableMap<String, String> {
        val result = mutableMapOf<String, String>()
        raw.orEmpty().split('&').filter { it.isNotBlank() }.forEach { pair ->
            val parts = pair.split('=', limit = 2)
            result[decode(parts[0])] = if (parts.size > 1) decode(parts[1]) else ""
        }
        return result
    }

    private fun decode(value: String): String =
        URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")

    private fun decodeBase64(value: String): String {
        val compact = value.trim()
        val padded = compact + "=".repeat((4 - compact.length % 4) % 4)
        return Base64.decode(padded, Base64.DEFAULT or Base64.URL_SAFE).toString(Charsets.UTF_8)
    }
}
