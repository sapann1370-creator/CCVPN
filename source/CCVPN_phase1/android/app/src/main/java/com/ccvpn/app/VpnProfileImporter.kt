package com.ccvpn.app

import java.security.MessageDigest
import java.util.Locale

/** Imports standard WireGuard .conf and OpenVPN .ovpn text profiles. */
object VpnProfileImporter {
    fun parse(content: String, sourceName: String): CollectedConfig {
        require(content.isNotBlank() && content.length <= 512 * 1024) { "فایل پروفایل خالی یا بزرگ‌تر از حد مجاز است" }
        val normalized = content.removePrefix("\uFEFF")
        return when {
            normalized.contains("[Interface]", ignoreCase = true) &&
                normalized.contains("[Peer]", ignoreCase = true) -> parseWireGuard(normalized, sourceName)
            Regex("(?im)^\\s*client\\s*$").containsMatchIn(normalized) &&
                Regex("(?im)^\\s*remote\\s+").containsMatchIn(normalized) -> parseOpenVpn(normalized, sourceName)
            else -> error("فرمت فایل WireGuard یا OpenVPN شناخته نشد")
        }
    }

    private fun parseWireGuard(content: String, sourceName: String): CollectedConfig {
        val sections = parseIni(content)
        val iface = sections["interface"] ?: error("بخش [Interface] وجود ندارد")
        val privateKey = iface["privatekey"].orEmpty()
        val addresses = iface["address"].orEmpty()
        require(privateKey.isNotBlank() && addresses.isNotBlank()) { "PrivateKey یا Address در پروفایل WireGuard موجود نیست" }
        val peers = sections.filterKeys { it.startsWith("peer") }.values
        require(peers.isNotEmpty()) { "هیچ بخش [Peer] در پروفایل وجود ندارد" }
        val endpoints = peers.map { peer ->
            val endpoint = parseEndpoint(peer["endpoint"].orEmpty())
            require(peer["publickey"].orEmpty().isNotBlank()) { "PublicKey همتا موجود نیست" }
            require(peer["allowedips"].orEmpty().isNotBlank()) { "AllowedIPs همتا موجود نیست" }
            endpoint
        }
        val first = endpoints.first()
        val id = sha256(content)
        return CollectedConfig(
            id = id,
            uri = content,
            protocol = "WIREGUARD",
            host = first.first,
            port = first.second,
            remark = sourceName.ifBlank { "WireGuard ${first.first}" },
            countryCode = null,
            source = "local-import"
        )
    }

    private fun parseOpenVpn(content: String, sourceName: String): CollectedConfig {
        require(!Regex("(?im)^\\s*dev\\s+tap\\b").containsMatchIn(content)) {
            "پروفایل OpenVPN از رابط TAP استفاده می‌کند؛ فقط TUN پشتیبانی می‌شود"
        }
        require(!Regex("(?im)^\\s*auth-user-pass(?:\\s+.*)?$").containsMatchIn(content)) {
            "این پروفایل OpenVPN به نام‌کاربری/رمز خارجی نیاز دارد؛ ورود اطلاعات حساب هنوز در برنامه فعال نیست"
        }
        require(!Regex("(?im)^\\s*secret\\s+").containsMatchIn(content) && !Regex("(?is)<secret>.*?</secret>").containsMatchIn(content)) {
            "پروفایل OpenVPN در حالت Static Key است و هنوز پشتیبانی نمی‌شود"
        }
        require(!Regex("(?im)^\\s*pkcs12\\s+").containsMatchIn(content)) {
            "فایل PKCS#12 خارجی هنوز در واردکننده OpenVPN پشتیبانی نمی‌شود"
        }
        listOf("ca", "cert", "key", "tls-auth", "tls-crypt", "tls-crypt-v2").forEach { name ->
            val externalReference = Regex("(?im)^\\s*" + Regex.escape(name) + "\\s+").containsMatchIn(content)
            val inlineBlock = Regex("(?is)<" + Regex.escape(name) + ">.*?</" + Regex.escape(name) + ">").containsMatchIn(content)
            require(!externalReference || inlineBlock) { "فایل جانبی $name باید داخل خود پروفایل قرار داشته باشد" }
        }
                val remotes = Regex("(?im)^\\s*remote\\s+(\\S+)(?:\\s+(\\d+))?(?:\\s+(udp6?|tcp-client|tcp|tcp4|tcp6))?.*$")
            .findAll(content).toList()
        require(remotes.isNotEmpty()) { "نشانی remote در پروفایل OpenVPN موجود نیست" }
        val first = remotes.first()
        val host = first.groupValues[1].trim('[', ']')
        val port = first.groupValues[2].toIntOrNull() ?: 1194
        require(host.isNotBlank() && port in 1..65535) { "سرور یا پورت OpenVPN نامعتبر است" }
        val id = sha256(content)
        return CollectedConfig(
            id = id,
            uri = content,
            protocol = "OPENVPN",
            host = host,
            port = port,
            remark = sourceName.ifBlank { "OpenVPN ${host}" },
            countryCode = null,
            source = "local-import"
        )
    }

    internal fun parseIni(content: String): LinkedHashMap<String, LinkedHashMap<String, String>> {
        val sections = linkedMapOf<String, LinkedHashMap<String, String>>()
        var current = ""
        content.lineSequence().forEach { raw ->
            val line = raw.substringBefore('#').substringBefore(';').trim()
            if (line.isBlank()) return@forEach
            if (line.startsWith("[") && line.endsWith("]")) {
                val sectionName = line.substring(1, line.length - 1).trim().lowercase(Locale.ROOT)
                current = sectionName
                if (sections.containsKey(current)) {
                    require(sectionName == "peer") { "بخش تکراری [$sectionName] در پروفایل WireGuard" }
                    var suffix = 2
                    while (sections.containsKey("peer$suffix")) suffix++
                    current = "peer$suffix"
                }
                sections[current] = linkedMapOf()
            } else if (current.isNotBlank()) {
                val split = line.indexOf('=')
                if (split > 0) {
                    sections.getValue(current)[line.substring(0, split).trim().lowercase(Locale.ROOT)] =
                        line.substring(split + 1).trim()
                }
            }
        }
        return sections
    }

    internal fun parseEndpoint(value: String): Pair<String, Int> {
        val endpoint = value.trim()
        if (endpoint.startsWith("[")) {
            val close = endpoint.indexOf(']')
            require(close > 1 && endpoint.getOrNull(close + 1) == ':') { "Endpoint IPv6 نامعتبر است" }
            val host = endpoint.substring(1, close)
            val port = endpoint.substring(close + 2).toIntOrNull() ?: -1
            require(port in 1..65535) { "پورت WireGuard نامعتبر است" }
            return host to port
        }
        val split = endpoint.lastIndexOf(':')
        require(split > 0) { "Endpoint باید به شکل host:port باشد" }
        val host = endpoint.substring(0, split)
        val port = endpoint.substring(split + 1).toIntOrNull() ?: -1
        require(host.isNotBlank() && port in 1..65535) { "Endpoint WireGuard نامعتبر است" }
        return host to port
    }

    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
