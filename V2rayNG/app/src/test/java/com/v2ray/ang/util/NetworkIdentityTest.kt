package com.v2ray.ang.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class NetworkIdentityTest {

    @Test
    fun `a wifi network is keyed by its gateway`() {
        val key = NetworkIdentity.deriveKey(
            NetworkIdentity.Facts(wifi = true, cellular = false, gateway = "192.168.1.1")
        )
        assertEquals("wifi:gw:192.168.1.1", key)
    }

    @Test
    fun `a wifi network without a gateway falls back to its first dns server`() {
        val key = NetworkIdentity.deriveKey(
            NetworkIdentity.Facts(
                wifi = true,
                cellular = false,
                gateway = null,
                dnsServers = listOf("10.0.0.1", "8.8.8.8"),
            )
        )
        assertEquals("wifi:dns:10.0.0.1", key)
    }

    @Test
    fun `blank link facts still give the wifi network a key of its own`() {
        val key = NetworkIdentity.deriveKey(
            NetworkIdentity.Facts(
                wifi = true,
                cellular = false,
                gateway = "",
                dnsServers = listOf("", "  "),
            )
        )
        assertEquals("wifi:unknown", key)
    }

    @Test
    fun `a cellular network is keyed by its registered operator`() {
        val key = NetworkIdentity.deriveKey(
            NetworkIdentity.Facts(wifi = false, cellular = true, cellularOperator = "42501")
        )
        assertEquals("cell:42501", key)
    }

    @Test
    fun `a cellular network without an operator keeps a key of its own`() {
        assertEquals(
            "cell:unknown",
            NetworkIdentity.deriveKey(
                NetworkIdentity.Facts(wifi = false, cellular = true, cellularOperator = null)
            ),
        )
        assertEquals(
            "cell:unknown",
            NetworkIdentity.deriveKey(
                NetworkIdentity.Facts(wifi = false, cellular = true, cellularOperator = " ")
            ),
        )
    }

    @Test
    fun `wifi wins over a simultaneous cellular network`() {
        val key = NetworkIdentity.deriveKey(
            NetworkIdentity.Facts(
                wifi = true,
                cellular = true,
                gateway = "192.168.0.1",
                cellularOperator = "42501",
            )
        )
        assertEquals("wifi:gw:192.168.0.1", key)
    }

    @Test
    fun `no usable network means no key`() {
        assertNull(NetworkIdentity.deriveKey(NetworkIdentity.Facts(wifi = false, cellular = false)))
    }

    @Test
    fun `different networks give different keys and one network keeps its key`() {
        val home = NetworkIdentity.Facts(wifi = true, cellular = false, gateway = "192.168.1.1")
        val cafe = NetworkIdentity.Facts(wifi = true, cellular = false, gateway = "10.13.7.1")
        val mobile = NetworkIdentity.Facts(wifi = false, cellular = true, cellularOperator = "42501")
        assertEquals(NetworkIdentity.deriveKey(home), NetworkIdentity.deriveKey(home))
        assertEquals(false, NetworkIdentity.deriveKey(home) == NetworkIdentity.deriveKey(cafe))
        assertEquals(false, NetworkIdentity.deriveKey(cafe) == NetworkIdentity.deriveKey(mobile))
    }
}
