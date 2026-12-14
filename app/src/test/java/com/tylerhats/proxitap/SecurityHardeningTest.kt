package com.tylerhats.proxitap

import com.tylerhats.proxitap.audio.DirectUdpAudioStreamer
import com.tylerhats.proxitap.signaling.SignalingServer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class SecurityHardeningTest {

    @Test
    fun signalingServer_rejectsBrowserOrigins() {
        assertTrue(SignalingServer.isOriginRejected("http://evil.example"))
        assertTrue(SignalingServer.isOriginRejected("https://localhost:3000"))
        assertTrue(SignalingServer.isOriginRejected("null"))
        assertFalse(SignalingServer.isOriginRejected(null))
        assertFalse(SignalingServer.isOriginRejected(""))
        assertFalse(SignalingServer.isOriginRejected("   "))
    }

    @Test
    fun signalingServer_enforcesNanLinkLocalWithoutLoopbackOrWlan0Bypass() {
        assertFalse(SignalingServer.isRemoteAllowed("127.0.0.1", true))
        assertFalse(SignalingServer.isRemoteAllowed("::1", true))
        assertFalse(SignalingServer.isRemoteAllowed("[::1]", true))
        assertFalse(SignalingServer.isRemoteAllowed("192.168.43.10", true))
        assertFalse(SignalingServer.isRemoteAllowed("fe80::1234%wlan0", true))
        assertFalse(SignalingServer.isRemoteAllowed("[fe80::1234%WLAN0]", true))

        assertTrue(SignalingServer.isRemoteAllowed("fe80::1234%aware_data0", true))
        assertTrue(SignalingServer.isRemoteAllowed("[fe80::1234%aware_data0]", true))
        assertTrue(SignalingServer.isRemoteAllowed("192.168.43.10", false))
    }

    @Test
    fun udpStreamer_failsClosedOnZeroTokenAndDropsLoopback() {
        val loopbackV4 = InetAddress.getByName("127.0.0.1")
        val loopbackV6 = InetAddress.getByName("::1")
        val linkLocalV6 = InetAddress.getByName("fe80::1")
        val lanV4 = InetAddress.getByName("192.168.49.10")

        assertFalse(DirectUdpAudioStreamer.isPacketAuthorized(loopbackV4, 12345, 12345, false))
        assertFalse(DirectUdpAudioStreamer.isPacketAuthorized(loopbackV4, 12345, 12345, true))
        assertFalse(DirectUdpAudioStreamer.isPacketAuthorized(loopbackV6, 12345, 12345, true))
        assertFalse(DirectUdpAudioStreamer.isPacketAuthorized(linkLocalV6, 0, 0, true))
        assertFalse(DirectUdpAudioStreamer.isPacketAuthorized(lanV4, 0, 0, false))
        assertFalse(DirectUdpAudioStreamer.isPacketAuthorized(linkLocalV6, 12345, 99999, true))
        assertFalse(DirectUdpAudioStreamer.isPacketAuthorized(lanV4, 12345, 12345, true))

        assertTrue(DirectUdpAudioStreamer.isPacketAuthorized(linkLocalV6, 12345, 12345, true))
        assertTrue(DirectUdpAudioStreamer.isPacketAuthorized(lanV4, 12345, 12345, false))
    }
}
