package com.ccvpn.app

import org.json.JSONArray
import org.json.JSONObject

/** Converts imported WireGuard and OpenVPN profiles to sing-box endpoint configs. */
object SingBoxEndpointProfiles {
    fun buildWireGuard(raw: String): String {
        val sections = VpnProfileImporter.parseIni(raw)
        val iface = sections["interface"] ?: error("بخش Interface موجود نیست")
        val addresses = iface["address"].orEmpty().split(',').map { it.trim() }.filter { it.isNotBlank() }
        val privateKey = iface["privatekey"].orEmpty()
        require(addresses.isNotEmpty() && privateKey.isNotBlank()) { "Address یا PrivateKey موجود نیست" }
        val peers = JSONArray()
        sections.filterKeys { it.startsWith("peer") }.values.forEach { peer ->
            val (host, port) = VpnProfileImporter.parseEndpoint(peer["endpoint"].orEmpty())
            val publicKey = peer["publickey"].orEmpty()
            val allowedIps = peer["allowedips"].orEmpty().split(',').map { it.trim() }.filter { it.isNotBlank() }
            require(publicKey.isNotBlank() && allowedIps.isNotEmpty()) { "PublicKey یا AllowedIPs همتا ناقص است" }
            val item = JSONObject()
                .put("address", host)
                .put("port", port)
                .put("public_key", publicKey)
                .put("allowed_ips", JSONArray(allowedIps))
            peer["presharedkey"]?.takeIf { it.isNotBlank() }?.let { item.put("pre_shared_key", it) }
            peer["persistentkeepalive"]?.takeIf { it.isNotBlank() }?.let { value ->
                val keepalive = value.toIntOrNull() ?: error("PersistentKeepalive نامعتبر است")
                require(keepalive in 0..65535) { "PersistentKeepalive خارج از محدوده است" }
                item.put("persistent_keepalive_interval", keepalive)
            }
            peer["reserved"]?.takeIf { it.isNotBlank() }?.let { value ->
                val reserved = value.split(",").map { it.trim().toIntOrNull() ?: error("Reserved نامعتبر است") }
                require(reserved.all { it in 0..255 }) { "مقادیر Reserved در WireGuard نامعتبر است" }
                item.put("reserved", JSONArray(reserved))
            }
            peers.put(item)
        }
        require(peers.length() > 0) { "هیچ همتای WireGuard موجود نیست" }
        val endpoint = JSONObject()
            .put("type", "wireguard")
            .put("tag", "proxy")
            .put("name", "CCVPN-WireGuard")
            .put("address", JSONArray(addresses))
            .put("private_key", privateKey)
            .put("peers", peers)
        iface["mtu"]?.takeIf { it.isNotBlank() }?.let { value ->
            val mtu = value.toIntOrNull() ?: error("MTU در پروفایل WireGuard نامعتبر است")
            require(mtu in 576..9000) { "MTU خارج از محدوده پشتیبانی است" }
            endpoint.put("mtu", mtu)
        }
        return root(endpoint)
    }

    fun buildOpenVpn(raw: String, username: String? = null, password: String? = null): String {
        val lines = raw.lines()
        fun values(name: String): List<String> = lines.mapNotNull { line ->
            val trimmed = line.trim()
            if (trimmed.isBlank() || trimmed.startsWith("#") || trimmed.startsWith(";")) return@mapNotNull null
            val split = trimmed.split(Regex("\\s+"), limit = 2)
            if (split.firstOrNull()?.equals(name, true) == true) split.getOrElse(1) { "" }.trim().trim('"') else null
        }
        fun block(name: String): String? {
            val start = lines.indexOfFirst { it.trim().equals("<$name>", true) }
            if (start < 0) return null
            val end = (start + 1 until lines.size).firstOrNull { lines[it].trim().equals("</$name>", true) }
                ?: error("بلوک <$name> ناقص است")
            return lines.subList(start + 1, end).joinToString("\n").trim().takeIf { it.isNotBlank() }
        }


        require(values("dev").none { it.equals("tap", true) }) { "فقط رابط TUN در OpenVPN پشتیبانی می‌شود" }
        val remoteValues = values("remote")
        require(remoteValues.isNotEmpty()) { "نشانی remote در پروفایل OpenVPN موجود نیست" }
        val globalProtocol = values("proto").firstOrNull()?.lowercase() ?: "udp"
        val servers = JSONArray()
        remoteValues.forEach { value ->
            val parts = value.split(Regex("\\s+"))
            val host = parts.getOrNull(0).orEmpty()
            val second = parts.getOrNull(1)
            val port = second?.toIntOrNull() ?: 1194
            val protocol = if (second != null && second.toIntOrNull() == null) second.lowercase()
                else parts.getOrNull(2)?.lowercase() ?: globalProtocol
            require(host.isNotBlank() && port in 1..65535) { "نشانی سرور OpenVPN نامعتبر است" }
            servers.put(
                JSONObject()
                    .put("server", host.trim('[', ']'))
                    .put("server_port", port)
                    .put("network", if (protocol.startsWith("tcp")) "tcp" else "udp")
            )
        }

        val endpoint = JSONObject()
            .put("type", "openvpn-client")
            .put("tag", "proxy")
            .put("mode", "tls")
            .put("network", if (globalProtocol.startsWith("tcp")) "tcp" else "udp")
            .put("servers", servers)
        if (values("auth-user-pass").isNotEmpty()) {
            require(!username.isNullOrBlank() && !password.isNullOrBlank()) {
                "برای این پروفایل OpenVPN نام‌کاربری و رمز عبور لازم است"
            }
            endpoint.put("username", username).put("password", password)
        }

        val tls = JSONObject()
        block("ca")?.let { tls.put("certificate", JSONArray().put(it)) }
        val clientCert = block("cert")
        val clientKey = block("key")
        require((clientCert == null) == (clientKey == null)) {
            "گواهی client و کلید خصوصی آن باید هر دو وجود داشته باشند"
        }
        clientCert?.let { tls.put("client_certificate", JSONArray().put(it)) }
        clientKey?.let { tls.put("client_key", JSONArray().put(it)) }

        val tlsCryptV2 = block("tls-crypt-v2")
        val tlsCrypt = block("tls-crypt")
        val tlsAuth = block("tls-auth")
        require(listOf(tlsCryptV2, tlsCrypt, tlsAuth).count { it != null } <= 1) {
            "پروفایل چند روش ناسازگار TLS control-wrap دارد"
        }
        val wrap = when {
            tlsCryptV2 != null -> "tls_crypt_v2" to tlsCryptV2
            tlsCrypt != null -> "tls_crypt" to tlsCrypt
            tlsAuth != null -> "tls_auth" to tlsAuth
            else -> null
        }
        wrap?.let { (type, keyText) ->
            val control = JSONObject().put("type", type).put("key", JSONArray().put(keyText))
            values("key-direction").firstOrNull()?.let {
                control.put("direction", if (it == "1") "client" else "server")
            }
            tls.put("control_wrap", control)
        }
        values("remote-cert-tls").firstOrNull()?.let { tls.put("remote_certificate_tls", it) }
        values("tls-version-min").firstOrNull()?.let { tls.put("version_min", it) }
        values("tls-cipher").firstOrNull()?.let { tls.put("cipher", it) }
        values("verify-x509-name").firstOrNull()?.let { value ->
            val parts = value.split(Regex("\\s+"))
            if (parts.isNotEmpty()) tls.put("server_name", parts[0])
            parts.getOrNull(1)?.let { tls.put("server_name_type", it) }
        }
        values("remote-cert-ku").firstOrNull()?.let { value ->
            tls.put("remote_certificate_ku", JSONArray(value.split(Regex("\\s+")).filter { it.isNotBlank() }))
        }
        values("remote-cert-eku").firstOrNull()?.let { tls.put("remote_certificate_eku", it) }
        values("ns-cert-type").firstOrNull()?.let { tls.put("ns_certificate_type", it) }
        if (tls.length() > 0) endpoint.put("tls", tls)

        values("cipher").firstOrNull()?.let { endpoint.put("cipher", it) }
        values("auth").firstOrNull()?.let { endpoint.put("auth", it) }
        values("data-ciphers").firstOrNull()?.let { value ->
            val ciphers = value.split(':', ',').map { it.trim() }.filter { it.isNotBlank() }
            if (ciphers.isNotEmpty()) endpoint.put("data_ciphers", JSONArray(ciphers))
        }
        values("data-ciphers-fallback").firstOrNull()?.let { endpoint.put("data_ciphers_fallback", it) }
        values("compress").firstOrNull()?.let { endpoint.put("compression", it) }
        values("comp-lzo").firstOrNull()?.let { endpoint.put("compression_lzo", it) }
        values("allow-compression").firstOrNull()?.let { endpoint.put("allow_compression", it) }
        values("redirect-gateway").firstOrNull()?.let { value ->
            endpoint.put("redirect_gateway", true)
            val flags = value.split(Regex("\\s+")).filter { it.isNotBlank() }
            if (flags.isNotEmpty()) endpoint.put("redirect_gateway_flags", JSONArray(flags))
        }
        val explicitRoutes = mutableListOf<String>()
        values("route").forEach { value ->
            val parts = value.split(Regex("\\s+")).filter { it.isNotBlank() }
            val network = requireNotNull(parts.firstOrNull()) { "مقصد route در OpenVPN موجود نیست" }
            if (network.contains("/")) {
                explicitRoutes.add(parseIpv4Cidr(network))
            } else {
                val address = parseIpv4Address(network)
                val prefix = if (parts.size < 2 || parts[1].equals("default", true)) {
                    32
                } else {
                    ipv4NetmaskPrefix(parts[1])
                }
                explicitRoutes.add("$address/$prefix")
            }
        }
        values("route-ipv6").forEach { value ->
            val network = requireNotNull(value.split(Regex("\\s+")).firstOrNull()) {
                "مقصد route-ipv6 در OpenVPN موجود نیست"
            }
            explicitRoutes.add(parseIpv6Cidr(network))
        }
        if (explicitRoutes.isNotEmpty()) endpoint.put("routes", JSONArray(explicitRoutes))
        values("route-gateway").firstOrNull()?.let { endpoint.put("route_gateway", it) }
        values("route-metric").firstOrNull()?.toIntOrNull()?.let { endpoint.put("route_metric", it) }
        if (values("route-nopull").isNotEmpty()) endpoint.put("route_no_pull", true)
        values("mssfix").firstOrNull()?.split(Regex("\\s+"))?.firstOrNull()?.toIntOrNull()
            ?.let { endpoint.put("mss_fix", it) }
        return root(endpoint)
    }

    private fun parseIpv4Address(value: String): String {
        val octets = value.split(".")
        require(octets.size == 4) { "نشانی IPv4 در route OpenVPN نامعتبر است" }
        val parsed = octets.map {
            requireNotNull(it.toIntOrNull()) { "نشانی IPv4 در route OpenVPN نامعتبر است" }
        }
        require(parsed.all { it in 0..255 }) { "نشانی IPv4 در route OpenVPN خارج از محدوده است" }
        return parsed.joinToString(".")
    }

    private fun parseIpv4Cidr(value: String): String {
        val parts = value.split("/", limit = 2)
        require(parts.size == 2) { "CIDR در route OpenVPN نامعتبر است" }
        val address = parseIpv4Address(parts[0])
        val prefix = requireNotNull(parts[1].toIntOrNull()) { "پیشوند IPv4 در route OpenVPN نامعتبر است" }
        require(prefix in 0..32) { "پیشوند IPv4 در route OpenVPN خارج از محدوده است" }
        return "$address/$prefix"
    }

    private fun ipv4NetmaskPrefix(value: String): Int {
        val address = parseIpv4Address(value)
        val bits = address.split(".")
            .joinToString("") { it.toInt().toString(2).padStart(8, '0') }
        require(!bits.contains("01")) { "Netmask در route OpenVPN نامعتبر است" }
        return bits.count { it == '1' }
    }

    private fun parseIpv6Cidr(value: String): String {
        val parts = value.split("/", limit = 2)
        require(parts.size == 2 && parts[0].contains(":") && !parts[0].contains("%")) {
            "CIDR در route-ipv6 نامعتبر است"
        }
        val prefix = requireNotNull(parts[1].toIntOrNull()) { "پیشوند IPv6 در route-ipv6 نامعتبر است" }
        require(prefix in 0..128) { "پیشوند IPv6 در route-ipv6 خارج از محدوده است" }
        val address = runCatching { java.net.InetAddress.getByName(parts[0]) }.getOrNull()
        require(address is java.net.Inet6Address) { "نشانی IPv6 در route-ipv6 نامعتبر است" }
        return "${address.hostAddress.substringBefore('%')}/$prefix"
    }

    private fun root(endpoint: JSONObject): String {
        val tun = JSONObject()
            .put("type", "tun")
            .put("tag", "tun-in")
            .put("address", JSONArray().put("172.19.0.1/30").put("fdfe:dcba:9876::1/126"))
            .put("mtu", 1400)
            .put("auto_route", true)
            .put("strict_route", true)
            .put("stack", "mixed")
        val dns = JSONObject()
            .put("type", "https")
            .put("tag", "dns-remote")
            .put("server", "1.1.1.1")
            .put("server_port", 443)
            .put("path", "/dns-query")
            .put("detour", "proxy")
        return JSONObject()
            .put("log", JSONObject().put("level", "warn"))
            .put("dns", JSONObject().put("servers", JSONArray().put(dns)).put("final", "dns-remote"))
            .put("inbounds", JSONArray().put(tun))
            .put("endpoints", JSONArray().put(endpoint))
            .put("outbounds", JSONArray()
                .put(JSONObject().put("type", "direct").put("tag", "direct"))
                .put(JSONObject().put("type", "block").put("tag", "block")))
            .put("route", JSONObject()
                .put("auto_detect_interface", true)
                .put("rules", JSONArray().put(JSONObject().put("type", "default").put("action", "route").put("outbound", "proxy")))
                .put("final", "direct"))
            .toString()
    }
}
