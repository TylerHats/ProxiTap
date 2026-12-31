package com.tylerhats.proxitap.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class MediaDspAndBitrateTest {

    private fun makePcm16(samples: ShortArray): ByteArray {
        val buf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { buf.putShort(it) }
        return buf.array()
    }

    private fun readPcm16(bytes: ByteArray): ShortArray {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(bytes.size / 2) { buf.short }
    }

    @Test
    fun isVoiceSilenceRms_enforcesThresholdBoundaries() {
        val silent = makePcm16(ShortArray(320) { 10 })
        val speech = makePcm16(ShortArray(320) { if (it % 2 == 0) 800 else -800 })
        assertTrue(MediaStreamer.isVoiceSilenceRms(ByteArray(0), 50f))
        assertTrue(MediaStreamer.isVoiceSilenceRms(silent, 50f))
        assertFalse(MediaStreamer.isVoiceSilenceRms(speech, 50f))
    }

    @Test
    fun crossfadeChunks_transitionsSmoothlyFromPrevToCurr() {
        val prev = makePcm16(ShortArray(64) { 10_000 })
        val curr = makePcm16(ShortArray(64) { -10_000 })
        val blended = readPcm16(MediaStreamer.crossfadeChunks(prev, curr, isMono = true))
        assertEquals(64, blended.size)
        // Beginning is close to prev (+10000), end is close to curr (-10000), midpoint near 0
        assertTrue(blended.first() > 8_000)
        assertTrue(abs(blended[32].toInt()) < 1_000)
        assertTrue(blended.last() < -8_000)
    }

    @Test
    fun mixMonoPcm16Frames_clampsEightConcurrentSpeakersWithoutOverflow() {
        val frames = List(8) { makePcm16(ShortArray(320) { 12_000 }) }
        val mixed = readPcm16(MediaStreamer.mixMonoPcm16Frames(frames))
        assertEquals(320, mixed.size)
        assertTrue(mixed.all { it == Short.MAX_VALUE })

        val negFrames = List(8) { makePcm16(ShortArray(320) { -12_000 }) }
        val negMixed = readPcm16(MediaStreamer.mixMonoPcm16Frames(negFrames))
        assertTrue(negMixed.all { it == Short.MIN_VALUE })
    }

    @Test
    fun resamplePcm16_handlesStereoMicroResamplingExactBytes() {
        // 240 stereo frames (960 bytes) -> 230 frames (920 bytes)
        val input = ShortArray(240 * 2) { idx -> ((idx / 2) * 100).toShort() }
        val outBytes = MediaStreamer.resamplePcm16(makePcm16(input), outputFrames = 230, isMono = false)
        assertEquals(230 * 4, outBytes.size)
        val outSamples = readPcm16(outBytes)
        assertEquals(0, outSamples[0].toInt())
        assertEquals(23900, outSamples[outSamples.size - 2].toInt())
    }

    @Test
    fun mungeSdpForOpus_respectsDtxToggleAndBitrateBounds() {
        val baseSdp = listOf(
            "v=0",
            "m=audio 9 UDP/TLS/RTP/SAVPF 111",
            "a=rtpmap:111 opus/48000/2",
            "a=fmtp:111 minptime=10;useinbandfec=1"
        ).joinToString("\r\n") + "\r\n"

        val dtxOff = WebRtcClient.mungeSdpForOpus(baseSdp, opusDtxEnabled = false, opusBitrateBps = 24_000)
        assertTrue(dtxOff.contains("usedtx=0"))
        assertTrue(dtxOff.contains("maxaveragebitrate=24000"))

        val dtxOn = WebRtcClient.mungeSdpForOpus(baseSdp, opusDtxEnabled = true, opusBitrateBps = 128_000)
        assertTrue(dtxOn.contains("usedtx=1"))
        assertTrue(dtxOn.contains("maxaveragebitrate=128000"))
    }
}
