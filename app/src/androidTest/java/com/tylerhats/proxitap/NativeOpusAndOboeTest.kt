package com.tylerhats.proxitap

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tylerhats.proxitap.audio.AudioPacketCodec
import com.tylerhats.proxitap.audio.NativeOpus
import com.tylerhats.proxitap.audio.OboeAudioPlayer
import com.tylerhats.proxitap.audio.OpusDecoder
import com.tylerhats.proxitap.audio.OpusEncoder
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class NativeOpusAndOboeTest {

    private fun makeStereoSine48k(freqHz: Double, frames: Int, phaseOffset: Int = 0): ByteArray {
        val buf = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = (12000.0 * sin(2.0 * Math.PI * freqHz * (phaseOffset + i) / 48000.0)).toInt().toShort()
            buf.putShort(s)
            buf.putShort(s)
        }
        return buf.array()
    }

    private fun makeMonoSine48k(freqHz: Double, frames: Int, phaseOffset: Int = 0): ByteArray {
        val buf = ByteBuffer.allocate(frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val s = (10000.0 * sin(2.0 * Math.PI * freqHz * (phaseOffset + i) / 48000.0)).toInt().toShort()
            buf.putShort(s)
        }
        return buf.array()
    }

    @Test
    fun nativeOpus_isAvailableAndSupportsLive10msTo5msSwitchWithRed() {
        assertTrue("libproxitap_audio must load on Android 36", NativeOpus.isAvailable)

        val enc = OpusEncoder.create(
            sampleRate = 48000,
            channels = 2,
            application = NativeOpus.OPUS_APPLICATION_RESTRICTED_LOWDELAY,
            bitrateBps = 160000,
            complexity = 5,
            useInbandFec = false,
            useDtx = false
        )
        val dec = OpusDecoder.create(sampleRate = 48000, channels = 2)
        assertNotNull(enc)
        assertNotNull(dec)

        try {
            val outEnc = ByteArray(1024)
            val outPcm = ByteArray(480 * 4)

            // 10ms frame (480 samples/ch)
            val pcm10 = makeStereoSine48k(440.0, 480, 0)
            val len10 = enc!!.encode(pcm10, 480, outEnc)
            assertTrue("10ms stereo Opus frame should compress well (<400B vs 1920B PCM): len=$len10", len10 in 1..400)
            val enc10 = outEnc.copyOf(len10)

            // Live switch to 5ms frame (240 samples/ch) on SAME encoder instance, carrying 10ms RED frame
            val pcm5 = makeStereoSine48k(440.0, 240, 480)
            val len5 = enc.encode(pcm5, 240, outEnc)
            assertTrue("5ms stereo Opus frame should compress well (<250B vs 960B PCM): len=$len5", len5 in 1..250)
            val enc5 = outEnc.copyOf(len5)

            val pkt = AudioPacketCodec.encodeMediaPacket(
                primaryFrameMs = 5,
                primaryOpus = enc5,
                redFrameMs = 10,
                redOpus = enc10
            )
            val parsed = AudioPacketCodec.decodeMediaPacket(pkt)
            assertNotNull(parsed)

            // Decode recovered RED 10ms frame then primary 5ms frame on SAME decoder
            val redSamples = dec!!.decode(parsed!!.redOpus!!, parsed.redFrameSamples!!, outPcm)
            assertTrue("RED 10ms decode should emit 480 samples, got $redSamples", redSamples == 480)
            val primSamples = dec.decode(parsed.primaryOpus, parsed.primaryFrameSamples, outPcm)
            assertTrue("Primary 5ms decode should emit 240 samples, got $primSamples", primSamples == 240)
            val plcSamples = dec.decodePlc(240, outPcm)
            assertTrue("Opus PLC should emit 240 samples, got $plcSamples", plcSamples == 240)
        } finally {
            enc?.close()
            dec?.close()
        }
    }

    @Test
    fun nativeOpus_groupVoipSupportsInbandFecAndHighCompression() {
        val enc = OpusEncoder.create(
            sampleRate = 48000,
            channels = 1,
            application = NativeOpus.OPUS_APPLICATION_VOIP,
            bitrateBps = 32000,
            complexity = 5,
            useInbandFec = true,
            packetLossPerc = 10,
            useDtx = false
        )
        val dec = OpusDecoder.create(sampleRate = 48000, channels = 1)
        assertNotNull(enc)
        assertNotNull(dec)

        try {
            val outEnc = ByteArray(512)
            val outPcm = ByteArray(960 * 2)
            val frame1 = enc!!.encode(makeMonoSine48k(500.0, 960, 0), 960, outEnc)
            assertTrue("48kHz mono 20ms VoIP Opus frame should compress << 1920B PCM: len=$frame1", frame1 in 1..220)
            val f1Bytes = outEnc.copyOf(frame1)
            val decoded1 = dec!!.decode(f1Bytes, 960, outPcm)
            assertTrue("Expected 960 decoded samples, got $decoded1", decoded1 == 960)

            // Skip frame 2 to simulate loss, then decode FEC from frame 3
            enc.encode(makeMonoSine48k(500.0, 960, 960), 960, outEnc)
            val len3 = enc.encode(makeMonoSine48k(500.0, 960, 1920), 960, outEnc)
            val f3Bytes = outEnc.copyOf(len3)
            val fecSamples = dec.decodeFec(f3Bytes, 960, outPcm)
            assertTrue("Expected 960 FEC samples, got $fecSamples", fecSamples == 960)
            val f3Samples = dec.decode(f3Bytes, 960, outPcm)
            assertTrue("Expected 960 frame-3 samples, got $f3Samples", f3Samples == 960)
        } finally {
            enc?.close()
            dec?.close()
        }
    }

    @Test
    fun oboeAudioPlayer_startsWritesReadsFramesAndStopsCleanly() {
        val player = OboeAudioPlayer.create(sampleRate = 48000, channels = 2, isVoice = false, deviceId = 0)
        assertNotNull("OboeAudioPlayer should initialize on Android 36", player)
        try {
            val frame = makeStereoSine48k(440.0, 480)
            repeat(20) {
                player!!.write(frame, 0, frame.size)
                Thread.sleep(10)
            }
            Thread.sleep(100)
            val read = player!!.getFramesRead()
            assertTrue("Oboe should consume real audio frames (read=$read)", read > 0L)
        } finally {
            player?.close()
        }
    }
}
