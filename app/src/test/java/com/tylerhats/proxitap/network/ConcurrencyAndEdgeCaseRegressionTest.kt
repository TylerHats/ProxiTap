package com.tylerhats.proxitap.network

import com.tylerhats.proxitap.signaling.SignalingServer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.NetworkInterface

class ConcurrencyAndEdgeCaseRegressionTest {

    @Test
    fun signalingServer_isRemoteAllowed_enforcesNumericZoneIdViaNetworkInterface() {
        val nonNanInterfaces = NetworkInterface.getNetworkInterfaces()
            ?.toList()
            ?.filter { !it.name.lowercase().startsWith("aware_data") && it.index > 0 }
            .orEmpty()
        assertTrue("Host should expose at least one non-NAN NetworkInterface (e.g., lo)", nonNanInterfaces.isNotEmpty())

        for (iface in nonNanInterfaces.take(3)) {
            assertFalse(
                "Literal interface name %${iface.name} must be rejected",
                SignalingServer.isRemoteAllowed("fe80::1%${iface.name}", requireLinkLocalIpv6 = true)
            )
            assertFalse(
                "Numeric interface index %${iface.index} (${iface.name}) must be rejected",
                SignalingServer.isRemoteAllowed("fe80::1%${iface.index}", requireLinkLocalIpv6 = true)
            )
            assertFalse(
                "Bracketed numeric interface index [fe80::1%${iface.index}] (${iface.name}) must be rejected",
                SignalingServer.isRemoteAllowed("[fe80::1%${iface.index}]", requireLinkLocalIpv6 = true)
            )
        }

        // Literal wlan0 & non-link-local addresses remain rejected; aware_data* remains allowed
        assertFalse(SignalingServer.isRemoteAllowed("fe80::1%wlan0", requireLinkLocalIpv6 = true))
        assertFalse(SignalingServer.isRemoteAllowed("[fe80::1%WLAN0]", requireLinkLocalIpv6 = true))
        assertFalse(SignalingServer.isRemoteAllowed("127.0.0.1", requireLinkLocalIpv6 = true))
        assertFalse(SignalingServer.isRemoteAllowed("10.0.2.2", requireLinkLocalIpv6 = true))
        assertFalse(SignalingServer.isRemoteAllowed("::1", requireLinkLocalIpv6 = true))
        assertTrue(SignalingServer.isRemoteAllowed("fe80::1%aware_data0", requireLinkLocalIpv6 = true))
        assertTrue(SignalingServer.isRemoteAllowed("[fe80::abcd:1234%aware_data1]", requireLinkLocalIpv6 = true))
    }
}
