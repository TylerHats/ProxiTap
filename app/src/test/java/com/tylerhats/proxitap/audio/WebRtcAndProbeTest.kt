package com.tylerhats.proxitap.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebRtcAndProbeTest {

    @Test
    fun mungeSdpForOpus_setsAndUpdatesPtimeFor10msLowLatency() {
        val baseSdp = listOf(
            "v=0",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
            "a=rtpmap:111 opus/48000/2",
            "a=fmtp:111 minptime=10;useinbandfec=1"
        ).joinToString("\r\n") + "\r\n"

        val lowLat = WebRtcClient.mungeSdpForOpus(baseSdp, opusDtxEnabled = true, opusBitrateBps = 128000, opusPtimeMs = 10)
        assertTrue(lowLat.contains("a=ptime:10\r\n"))
        assertTrue(lowLat.contains("maxaveragebitrate=128000"))

        val backTo20 = WebRtcClient.mungeSdpForOpus(lowLat, opusDtxEnabled = true, opusBitrateBps = 96000, opusPtimeMs = 20)
        assertFalse(backTo20.contains("a=ptime:10"))
        assertTrue(backTo20.contains("a=ptime:20\r\n"))
        assertTrue(backTo20.contains("maxaveragebitrate=96000"))
    }

    @Test
    fun dtxRecoveryProbe_headerBytesAreDisjointFromStunDtlsRtp() {
        val pkt = WebRtcUdpRelay.buildProbePacketForTest(token = 0x11223344, probeId = 7, txTimeMs = 123456789L, payloadBytes = 320)
        assertEquals(324, pkt.size)
        val firstPayloadByte = pkt[4].toInt() and 0xFF
        // Per RFC 7983: STUN=0..3, DTLS=20..63, RTP/RTCP=128..191
        assertTrue("Probe byte must be outside STUN/DTLS/RTP", firstPayloadByte >= 192)
        assertEquals(WebRtcUdpRelay.PROBE_REQ_BYTE, pkt[4])
        assertEquals(WebRtcUdpRelay.PROBE_MAGIC_1, pkt[5])
        assertEquals(0, pkt[6].toInt() and 0xFF)
        assertEquals(7, pkt[7].toInt() and 0xFF)
    }
}
