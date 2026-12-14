package com.tylerhats.proxitap.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class PeerCleanupTest {

    @Test
    fun parseNumericIp_acceptsIpLiteralsAndRejectsHostnames() {
        assertNotNull(parseNumericIp("192.168.49.2"))
        assertNotNull(parseNumericIp("[fe80::1%aware_data0]"))
        assertNotNull(parseNumericIp("fe80:0:0:0:0:0:0:1"))
        assertNull(parseNumericIp("HOST"))
        assertNull(parseNumericIp("example.com"))
        assertNull(parseNumericIp(""))
    }

    @Test
    fun directUdpStreamer_removePeerMatchesCompressedAndExpandedIpv6AndSuppressesDelayedPackets() {
        val streamer = DirectUdpAudioStreamer(authToken = 12345) { _, _ -> }
        streamer.setRequireLinkLocal(true)

        val peerA = InetAddress.getByName("fe80::2")
        val peerB = InetAddress.getByName("fe80::3")
        val now = 10_000L

        assertTrue(streamer.tryPinOrAcceptIncomingPeer(peerA, expectedToken = 12345, rxToken = 12345, nowMs = now))
        assertEquals(1, streamer.peerCount())
        assertTrue(streamer.hasPeer("fe80:0:0:0:0:0:0:2"))

        // Track a packet loss sample so we can verify reset when last peer leaves
        streamer.lossTracker.trackPacket(1)
        streamer.lossTracker.trackPacket(3)
        assertTrue(streamer.lossTracker.getLossRate() > 0f)

        // Remove using compressed IPv6 form from signaling LEAVE event
        streamer.removePeer("[fe80::2%aware_data0]")
        assertEquals(0, streamer.peerCount())
        assertEquals(0f, streamer.lossTracker.getLossRate(), 0.001f)

        // Delayed in-flight packet from departed peerA must NOT re-pin peerA
        assertFalse(streamer.tryPinOrAcceptIncomingPeer(peerA, expectedToken = 12345, rxToken = 12345, nowMs = now + 500L))
        assertEquals(0, streamer.peerCount())

        // A genuinely new peerB can immediately connect
        assertTrue(streamer.tryPinOrAcceptIncomingPeer(peerB, expectedToken = 12345, rxToken = 12345, nowMs = now + 600L))
        assertEquals(1, streamer.peerCount())
        assertTrue(streamer.hasPeer("fe80:0:0:0:0:0:0:3"))
    }

    @Test
    fun directUdpStreamer_clearPeersPreventsImmediateGhostRepin() {
        val streamer = DirectUdpAudioStreamer(authToken = 777) { _, _ -> }
        val lanPeer = InetAddress.getByName("192.168.49.15")
        val now = System.currentTimeMillis()

        assertTrue(streamer.tryPinOrAcceptIncomingPeer(lanPeer, expectedToken = 777, rxToken = 777, nowMs = now))
        assertEquals(1, streamer.peerCount())

        streamer.clearPeers()
        assertEquals(0, streamer.peerCount())

        assertFalse(streamer.tryPinOrAcceptIncomingPeer(lanPeer, expectedToken = 777, rxToken = 777, nowMs = now + 200L))
        assertEquals(0, streamer.peerCount())
    }

    @Test
    fun webRtcUdpRelay_removeAndClearPeerResetTargetAndSuppressDelayedRePin() {
        val relay = WebRtcUdpRelay(authToken = 999) {}
        relay.setRequireLinkLocal(true)

        val peerA = InetAddress.getByName("fe80::10")
        val peerB = InetAddress.getByName("fe80::20")
        val now = System.currentTimeMillis()

        assertTrue(relay.tryAcceptIncomingPeer(peerA, expectedToken = 999, rxToken = 999, nowMs = now))
        assertNotNull(relay.currentTargetAddress())

        // Unregistered peerB is rejected while peerA is active
        assertFalse(relay.tryAcceptIncomingPeer(peerB, expectedToken = 999, rxToken = 999, nowMs = now + 10L))

        // PeerA leaves -> target cleared and late peerA packets suppressed
        relay.removePeer("fe80::10")
        assertNull(relay.currentTargetAddress())
        assertFalse(relay.isUdpPathActive)
        assertFalse(relay.tryAcceptIncomingPeer(peerA, expectedToken = 999, rxToken = 999, nowMs = now + 100L))
        assertNull(relay.currentTargetAddress())

        // New peerB can join and pin immediately
        assertTrue(relay.tryAcceptIncomingPeer(peerB, expectedToken = 999, rxToken = 999, nowMs = now + 200L))
        assertEquals(peerB, relay.currentTargetAddress())

        relay.clearPeer()
        assertNull(relay.currentTargetAddress())
        assertFalse(relay.tryAcceptIncomingPeer(peerB, expectedToken = 999, rxToken = 999, nowMs = now + 300L))
    }

    @Test
    fun udpProxy_resetTargetClearsTargetPort() {
        val proxy = UdpProxy(targetPort = 54321) {}
        assertEquals(54321, proxy.localTargetPort)
        proxy.resetTarget()
        assertNull(proxy.localTargetPort)
    }
}
