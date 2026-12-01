package com.tylerhats.proxitap.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioDspTest {

    private fun encodePcm16(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = samples[i].toInt()
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun decodePcm16(bytes: ByteArray): ShortArray {
        val out = ShortArray(bytes.size / 2)
        for (i in out.indices) {
            out[i] = ((bytes[i * 2 + 1].toInt() shl 8) or (bytes[i * 2].toInt() and 0xFF)).toShort()
        }
        return out
    }

    @Test
    fun mungeSdpForOpus_preservesCrlfUpdatesParamsAndAvoidsDuplicates() {
        val rawSdp = listOf(
            "v=0",
            "m=audio 9 UDP/TLS/RTP/SAVPF 109 0",
            "a=rtpmap:109 opus/48000/2",
            "a=fmtp:109 minptime=10;useinbandfec=1",
            "a=rtpmap:0 PCMU/8000"
        ).joinToString("\r\n") + "\r\n"

        val once = WebRtcClient.mungeSdpForOpus(rawSdp, opusDtxEnabled = true, opusBitrateBps = 2000)
        val lines = once.split("\r\n")
        val fmtpLine = lines.first { it.startsWith("a=fmtp:109 ") }

        assertFalse("Must never embed literal CR mid-line", fmtpLine.contains("\r"))
        assertTrue(fmtpLine.contains("useinbandfec=1"))
        assertTrue(fmtpLine.contains("usedtx=1"))
        assertTrue("Bitrate should clamp to >= 8000", fmtpLine.contains("maxaveragebitrate=8000"))
        assertTrue(fmtpLine.contains("stereo=0"))
        assertTrue(once.endsWith("\r\n"))

        val twice = WebRtcClient.mungeSdpForOpus(once, opusDtxEnabled = false, opusBitrateBps = 64000)
        val twiceFmtp = twice.split("\r\n").first { it.startsWith("a=fmtp:109 ") }
        assertEquals(1, Regex("usedtx=").findAll(twiceFmtp).count())
        assertEquals(1, Regex("maxaveragebitrate=").findAll(twiceFmtp).count())
        assertTrue(twiceFmtp.contains("usedtx=0"))
        assertTrue(twiceFmtp.contains("maxaveragebitrate=64000"))
    }

    @Test
    fun mungeSdpForOpus_insertsFmtpIfMissing() {
        val rawSdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\n"
        val munged = WebRtcClient.mungeSdpForOpus(rawSdp, opusDtxEnabled = true, opusBitrateBps = 128000)
        assertTrue(munged.contains("a=fmtp:111 "))
        assertTrue(munged.contains("maxaveragebitrate=128000"))
    }

    @Test
    fun isDigitalSilence_detectsSilenceAndActiveAudioIncludingMinValue() {
        assertTrue(MediaStreamer.isDigitalSilence(ByteArray(960)))
        assertTrue(MediaStreamer.isDigitalSilence(encodePcm16(shortArrayOf(0, 1, -2, 2, -1))))
        assertFalse(MediaStreamer.isDigitalSilence(encodePcm16(shortArrayOf(0, 0, 500, 0))))
        assertFalse(MediaStreamer.isDigitalSilence(encodePcm16(shortArrayOf(0, Short.MIN_VALUE))))
    }

    @Test
    fun resamplePcm16_preservesEndpointsAndProducesExactOutputFrameCount() {
        // 10 stereo frames: ramp 0..900 on L, -0..-900 on R
        val samples = ShortArray(20)
        for (f in 0 until 10) {
            samples[f * 2] = (f * 100).toShort()
            samples[f * 2 + 1] = (-f * 100).toShort()
        }
        val input = encodePcm16(samples)

        val resampledBytes = MediaStreamer.resamplePcm16(input, outputFrames = 8, isMono = false)
        assertEquals(8 * 4, resampledBytes.size)
        val out = decodePcm16(resampledBytes)

        // Exact boundary continuity (frame 0 and final frame)
        assertEquals(0, out[0].toInt())
        assertEquals(0, out[1].toInt())
        assertEquals(900, out[14].toInt())
        assertEquals(-900, out[15].toInt())
    }

    @Test
    fun attenuatePcm16_scalesSamplesProperly() {
        val input = encodePcm16(shortArrayOf(1000, -2000, 0))
        val attenuated = decodePcm16(MediaStreamer.attenuatePcm16(input, 0.5f))
        assertEquals(500, attenuated[0].toInt())
        assertEquals(-1000, attenuated[1].toInt())
        assertEquals(0, attenuated[2].toInt())
    }

    @Test
    fun mixMonoPcm16Frames_sumsAndClampsWithoutWraparound() {
        val f1 = encodePcm16(shortArrayOf(1000, 30000, -25000))
        val f2 = encodePcm16(shortArrayOf(500, 10000, -15000))
        val mixed = decodePcm16(MediaStreamer.mixMonoPcm16Frames(listOf(f1, f2)))

        assertEquals(1500, mixed[0].toInt())
        assertEquals(Short.MAX_VALUE.toInt(), mixed[1].toInt())
        assertEquals(Short.MIN_VALUE.toInt(), mixed[2].toInt())
    }
}
