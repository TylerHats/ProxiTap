package com.tylerhats.proxitap.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioPacketCodecTest {

    @Test
    fun mediaPacket_roundTrips10msAnd5msWithoutRed() {
        val payload10 = byteArrayOf(1, 2, 3, 4, 5, 6)
        val pkt10 = AudioPacketCodec.encodeMediaPacket(primaryFrameMs = 10, primaryOpus = payload10)
        assertTrue(AudioPacketCodec.isMediaOpusPacket(pkt10))
        val decoded10 = AudioPacketCodec.decodeMediaPacket(pkt10)
        assertNotNull(decoded10)
        assertEquals(10, decoded10!!.primaryFrameMs)
        assertEquals(480, decoded10.primaryFrameSamples)
        assertArrayEquals(payload10, decoded10.primaryOpus)
        assertNull(decoded10.redOpus)

        val payload5 = byteArrayOf(9, 8, 7)
        val pkt5 = AudioPacketCodec.encodeMediaPacket(primaryFrameMs = 5, primaryOpus = payload5)
        val decoded5 = AudioPacketCodec.decodeMediaPacket(pkt5)
        assertNotNull(decoded5)
        assertEquals(5, decoded5!!.primaryFrameMs)
        assertEquals(240, decoded5.primaryFrameSamples)
        assertArrayEquals(payload5, decoded5.primaryOpus)
    }

    @Test
    fun mediaPacket_preservesRedFrameDurationAcrossLive10msTo5msSwitch() {
        val prev10 = byteArrayOf(10, 20, 30, 40)
        val curr5 = byteArrayOf(50, 60)
        val pkt = AudioPacketCodec.encodeMediaPacket(
            primaryFrameMs = 5,
            primaryOpus = curr5,
            redFrameMs = 10,
            redOpus = prev10
        )
        val decoded = AudioPacketCodec.decodeMediaPacket(pkt)
        assertNotNull(decoded)
        assertEquals(5, decoded!!.primaryFrameMs)
        assertEquals(240, decoded.primaryFrameSamples)
        assertArrayEquals(curr5, decoded.primaryOpus)
        assertEquals(10, decoded.redFrameMs)
        assertEquals(480, decoded.redFrameSamples)
        assertArrayEquals(prev10, decoded.redOpus)
    }

    @Test
    fun adaptiveRedController_triggersOnLossAndHoldsWithHysteresis() {
        val red = AdaptiveRedController(enableLossPct = 1.0f, disableLossPct = 0.5f, holdDurationMs = 6000L)
        assertFalse(red.isRedEnabled)

        assertFalse(red.update(0.8f, nowMs = 1000L))
        assertTrue(red.update(1.5f, nowMs = 2000L))
        assertTrue(red.update(0.0f, nowMs = 3000L))
        // Still within 6s hold window
        assertTrue(red.update(0.0f, nowMs = 8999L))
        // Exceeds 6s hold window -> disables cleanly
        assertFalse(red.update(0.0f, nowMs = 9001L))
    }

    @Test
    fun groupPacket_roundTripsSpeakerTagSeqRmsAndPayload() {
        val opus = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55)
        val encoded = AudioPacketCodec.encodeGroupPacket(
            speakerTag = 0xABCD,
            seqNum = 1234,
            rmsLevel = 142,
            opusPayload = opus
        )
        assertTrue(AudioPacketCodec.isGroupOpusPacket(encoded))
        val decoded = AudioPacketCodec.decodeGroupPacket(encoded)
        assertNotNull(decoded)
        assertEquals(0xABCD, decoded!!.speakerTag)
        assertEquals(1234, decoded.seqNum)
        assertEquals(142, decoded.rmsLevel)
        assertArrayEquals(opus, decoded.opusPayload)
    }

    @Test
    fun computePcm16Rms_andQuantizeRms_returnExpectedValues() {
        assertEquals(0f, AudioPacketCodec.computePcm16Rms(ByteArray(0)), 0.001f)
        val buf = ByteBuffer.allocate(640).order(ByteOrder.LITTLE_ENDIAN)
        repeat(320) { i -> buf.putShort(if (i % 2 == 0) 1600 else -1600) }
        val rms = AudioPacketCodec.computePcm16Rms(buf.array())
        assertEquals(1600f, rms, 1.0f)
        assertEquals(100, AudioPacketCodec.quantizeRms(rms))
    }
}
