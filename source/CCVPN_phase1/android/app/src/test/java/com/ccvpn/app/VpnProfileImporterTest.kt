package com.ccvpn.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VpnProfileImporterTest {
    private val wireGuardProfile = """
        [Interface]
        PrivateKey = AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
        Address = 10.0.0.2/32, fd00::2/128
        DNS = 1.1.1.1
        MTU = 1420

        [Peer]
        PublicKey = BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=
        Endpoint = 198.51.100.10:51820
        AllowedIPs = 0.0.0.0/0, ::/0
        PersistentKeepalive = 25

        [Peer]
        PublicKey = CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC=
        Endpoint = [2001:db8::10]:51821
        AllowedIPs = 10.10.0.0/16
    """.trimIndent()

    private val openVpnProfile = """
        client
        dev tun
        proto udp
        remote vpn.example.com 1194 udp
        nobind
        remote-cert-tls server
        redirect-gateway def1
        route 10.10.0.0 255.255.0.0
        mssfix 1300
        <ca>
        -----BEGIN CERTIFICATE-----
        MIIB
        -----END CERTIFICATE-----
        </ca>
    """.trimIndent()

    @Test
    fun wireGuardImportPreservesMultiplePeersAndBuildsDefaultRoute() {
        val imported = VpnProfileImporter.parse(wireGuardProfile, "two-peers.conf")
        assertEquals("WIREGUARD", imported.protocol)
        assertEquals("198.51.100.10", imported.host)
        assertEquals(51820, imported.port)

        val root = JSONObject(SingBoxEndpointProfiles.buildWireGuard(wireGuardProfile))
        val endpoint = root.getJSONArray("endpoints").getJSONObject(0)
        assertEquals("wireguard", endpoint.getString("type"))
        assertEquals(2, endpoint.getJSONArray("peers").length())
        assertEquals(1420, endpoint.getInt("mtu"))
        val route = root.getJSONObject("route")
        assertEquals("proxy", route.getJSONArray("rules").getJSONObject(0).getString("outbound"))
        assertEquals("direct", route.getString("final"))
    }

    @Test
    fun openVpnInlineCertificateAndRoutesAreConverted() {
        val imported = VpnProfileImporter.parse(openVpnProfile, "inline-ca.ovpn")
        assertEquals("OPENVPN", imported.protocol)
        assertEquals("vpn.example.com", imported.host)
        assertEquals(1194, imported.port)

        val root = JSONObject(SingBoxEndpointProfiles.buildOpenVpn(openVpnProfile))
        val endpoint = root.getJSONArray("endpoints").getJSONObject(0)
        assertEquals("openvpn-client", endpoint.getString("type"))
        assertEquals("tls", endpoint.getString("mode"))
        assertEquals(1194, endpoint.getJSONArray("servers").getJSONObject(0).getInt("server_port"))
        assertEquals("10.10.0.0/16", endpoint.getJSONArray("routes").getString(0))
        assertTrue(endpoint.getBoolean("redirect_gateway"))
        assertEquals("server", endpoint.getJSONObject("tls").getString("remote_certificate_tls"))
        assertEquals(1, endpoint.getJSONObject("tls").getJSONArray("certificate").length())
    }

    @Test
    fun openVpnCredentialsAreRequiredAndAddedToEndpoint() {
        val profile = openVpnProfile + "\nauth-user-pass credentials.txt"
        val imported = VpnProfileImporter.parse(profile, "needs-login.ovpn")
        assertRejected { SingBoxEndpointProfiles.buildOpenVpn(imported.uri) }
        val root = JSONObject(SingBoxEndpointProfiles.buildOpenVpn(imported.uri, "vpn-user", "vpn-pass"))
        val endpoint = root.getJSONArray("endpoints").getJSONObject(0)
        assertEquals("vpn-user", endpoint.getString("username"))
        assertEquals("vpn-pass", endpoint.getString("password"))
    }

    @Test
    fun openVpnExternalCertificateFilesAreRejected() {
        val profile = openVpnProfile.replace(Regex("(?is)<ca>.*?</ca>"), "ca ca.crt")
        assertRejected { VpnProfileImporter.parse(profile, "external-ca.ovpn") }
    }

    @Test
    fun wireGuardInvalidEndpointIsRejected() {
        val profile = wireGuardProfile.replace("198.51.100.10:51820", "vpn.example.com:70000")
        assertRejected { VpnProfileImporter.parse(profile, "bad-port.conf") }
    }

    private fun assertRejected(block: () -> Unit) {
        try {
            block()
            fail("Expected the invalid VPN profile to be rejected")
        } catch (_: IllegalArgumentException) {
            // Expected validation failure.
        }
    }
}
