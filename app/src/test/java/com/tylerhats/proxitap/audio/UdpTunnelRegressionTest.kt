package com.tylerhats.proxitap.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class UdpTunnelRegressionTest {

    @Test
    fun directUdpStreamer_rejectsInvalidIpsAndPreservesCompressedIpv6Key() {
        val streamer = DirectUdpAudioStreamer(authToken = 5511) { _, _ -> }
        streamer.setRequireLinkLocal(true)

        val scopedPeer = InetAddress.getByName("fe80::20")
        assertTrue(streamer.tryPinOrAcceptIncomingPeer(scopedPeer, expectedToken = 5511, rxToken = 5511, nowMs = 1_000L))
        assertEquals(1, streamer.peerCount())

        // Removing via compressed IPv6 with zone ID strips cleanly and suppresses late packets
        streamer.removePeer("fe80::20%aware_data0")
        assertEquals(0, streamer.peerCount())
        assertFalse(streamer.tryPinOrAcceptIncomingPeer(scopedPeer, expectedToken = 5511, rxToken = 5511, nowMs = 1_500L))
    }

    @Test
    fun webRtcUdpRelay_enforcesSingleActivePeerAndAuthToken() {
        val relay = WebRtcUdpRelay(authToken = 8899) {}
        relay.setRequireLinkLocal(false)

        val peer1 = InetAddress.getByName("10.0.2.2")
        val peer2 = InetAddress.getByName("10.0.2.3")
        val loop = InetAddress.getByName("127.0.0.1")

        assertFalse(relay.tryAcceptIncomingPeer(loop, expectedToken = 8899, rxToken = 8899, nowMs = 100L))
        assertFalse(relay.tryAcceptIncomingPeer(peer1, expectedToken = 8899, rxToken = 1111, nowMs = 100L))
        assertFalse(relay.tryAcceptIncomingPeer(peer1, expectedToken = 0, rxToken = 0, nowMs = 100L))

        assertTrue(relay.tryAcceptIncomingPeer(peer1, expectedToken = 8899, rxToken = 8899, nowMs = 100L))
        assertEquals(peer1, relay.currentTargetAddress())

        // Second unknown peer must not hijack active 1:1 relay
        assertFalse(relay.tryAcceptIncomingPeer(peer2, expectedToken = 8899, rxToken = 8899, nowMs = 110L))
        assertEquals(peer1, relay.currentTargetAddress())

        // After removal, peer1 late packets are suppressed while peer2 is accepted
        relay.removePeer("10.0.2.2")
        assertNull(relay.currentTargetAddress())
        assertFalse(relay.tryAcceptIncomingPeer(peer1, expectedToken = 8899, rxToken = 8899, nowMs = 500L))
        assertTrue(relay.tryAcceptIncomingPeer(peer2, expectedToken = 8899, rxToken = 8899, nowMs = 600L))
        assertEquals(peer2, relay.currentTargetAddress())
    }

    @Test
    fun directUdpStreamer_lossTrackerResetsOnlyWhenLastPeerLeaves() {
        val streamer = DirectUdpAudioStreamer(authToken = 4242) { _, _ -> }
        val p1 = InetAddress.getByName("10.0.2.2")
        val p2 = InetAddress.getByName("10.0.2.3")

        assertTrue(streamer.tryPinOrAcceptIncomingPeer(p1, 4242, 4242, nowMs = 1000L))
        assertNotNull(parseNumericIp("10.0.2.2"))
        // Simulate second peer via removePeer cleanup path
        streamer.lossTracker.trackPacket(10)
        streamer.lossTracker.trackPacket(12)
        assertTrue(streamer.lossTracker.getLossRate() > 0f)

        // Removing non-existent peer preserves active peer & tracker
        streamer.removePeer(p2.hostAddress!!)
        assertEquals(1, streamer.peerCount())
        assertTrue(streamer.lossTracker.getLossRate() > 0f)

        // Removing last peer resets lossTracker
        streamer.removePeer(p1.hostAddress!!)
        assertEquals(0, streamer.peerCount())
        assertEquals(0f, streamer.lossTracker.getLossRate(), 0.001f)
    }

    @Test
    fun addrBytesKey_normalizesCompressedAndExpandedIpv6Equally() {
        val compressed = InetAddress.getByName("fe80::1")
        val expanded = InetAddress.getByName("fe80:0000:0000:0000:0000:0000:0000:0001")
        assertEquals(addrBytesKey(compressed), addrBytesKey(expanded))
    }

    @Test
    fun directUdpStreamer_tracksSequencePerPeerForInterleavedGroupSpeakers() {
        val streamer = DirectUdpAudioStreamer(authToken = 9999) { _, _ -> }
        val p1 = DirectUdpAudioStreamer.PeerEndpoint("p1", InetAddress.getByName("10.0.2.2"))
        val p2 = DirectUdpAudioStreamer.PeerEndpoint("p2", InetAddress.getByName("10.0.2.3"))

        // Interleaved packets where peer 1 is at seq 50..51 and peer 2 is at seq 5..6
        // must both be accepted with 0 loss (no cross-peer dropping).
        assertEquals(0, streamer.computeLostPacketsForEndpoint(p1, 50, nowMs = 1000L))
        assertEquals(0, streamer.computeLostPacketsForEndpoint(p2, 5, nowMs = 1005L))
        assertEquals(0, streamer.computeLostPacketsForEndpoint(p1, 51, nowMs = 1020L))
        assertEquals(0, streamer.computeLostPacketsForEndpoint(p2, 6, nowMs = 1025L))
        // Duplicate on peer 2 is dropped without affecting peer 1
        assertNull(streamer.computeLostPacketsForEndpoint(p2, 6, nowMs = 1026L))
        assertEquals(0, streamer.computeLostPacketsForEndpoint(p1, 52, nowMs = 1040L))
    }
}
