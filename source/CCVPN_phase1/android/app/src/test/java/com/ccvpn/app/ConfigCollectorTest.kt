package com.ccvpn.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ConfigCollectorTest {
    @Test
    fun stableKeyKeepsDifferentTransportVariants() {
        val base = CollectedConfig(
            id = "same-user",
            uri = "vless://same-user@example.com:443?security=tls&type=ws&path=%2Fone#first",
            protocol = "VLESS",
            host = "example.com",
            port = 443,
            remark = "first",
            countryCode = null
        )
        val differentTransport = base.copy(
            uri = "vless://same-user@example.com:443?security=tls&type=grpc&serviceName=api#second"
        )
        val differentRemark = base.copy(
            uri = "vless://same-user@example.com:443?security=tls&type=ws&path=%2Fone#renamed"
        )

        assertNotEquals(base.stableKey, differentTransport.stableKey)
        assertEquals(base.stableKey, differentRemark.stableKey)
    }
}
