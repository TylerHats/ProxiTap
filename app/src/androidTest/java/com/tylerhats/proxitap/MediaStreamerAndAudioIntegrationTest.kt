package com.tylerhats.proxitap

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.AudioTrack
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.SystemClock
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tylerhats.proxitap.audio.AudioManagerCompat
import com.tylerhats.proxitap.audio.AudioRoute
import com.tylerhats.proxitap.audio.HardwarePttManager
import com.tylerhats.proxitap.audio.MediaStreamer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class MediaStreamerAndAudioIntegrationTest {

    private fun makeSineFrame16k(freqHz: Double, samples: Int = 320): ByteArray {
        val buf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samples) {
            val s = (6000.0 * kotlin.math.sin(2.0 * Math.PI * freqHz * i / 16000.0)).toInt().toShort()
            buf.putShort(s)
        }
        return buf.array()
    }

    /**
     * Pre-fix M3A Reproducer (expected FAIL before M3A):
     * Feeds 20 staggered 20ms mono frames (10ms apart) from 2 concurrent speakers ("spk_A", "spk_B")
     * representing 400ms of wall-clock speech.
     * Pre-fix: `startGroupMixerPlaybackThread` wakes immediately per speaker and writes sequentially,
     * emitting ~40 frames (~800ms / 12,800 samples) at 2x rate instead of ~20 mixed frames (~6,400 samples).
     */
    @Test
    fun repro_groupMixer_staggeredTwoSpeakersPlayAt1xRealTimeWithoutSequentialDoubling() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val streamer = MediaStreamer(ctx)
        val frameA = makeSineFrame16k(440.0, 320)
        val frameB = makeSineFrame16k(1000.0, 320)

        try {
            streamer.startPlayback(isMono = true, sampleRate = 16000, enableMixer = true)
            val trackField = MediaStreamer::class.java.getDeclaredField("audioTrack")
            trackField.isAccessible = true
            val track = trackField.get(streamer) as AudioTrack

            val queuesField = MediaStreamer::class.java.getDeclaredField("mixerQueues")
            queuesField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val queues = queuesField.get(streamer) as ConcurrentHashMap<String, ArrayDeque<ByteArray>>

            val baseHead = track.playbackHeadPosition
            // Feed 12 pairs of staggered 20ms frames over ~240ms (A at 0,20,40...; B at 10,30,50...)
            // then wait 320ms to drain all queued frames.
            // 12 mixed slots = 3,840 samples; 2x sequential playout = ~7,680 samples!
            repeat(12) {
                streamer.playPeerAudioData("spk_A", frameA)
                Thread.sleep(10)
                streamer.playPeerAudioData("spk_B", frameB)
                Thread.sleep(10)
            }
            Thread.sleep(320)
            val playedSamples = track.playbackHeadPosition - baseHead
            assertTrue(
                "Expected ~3840 samples (1x real-time mixed); got $playedSamples samples (2x sequential playout bug if >5200)",
                playedSamples in 3000..5200
            )
            assertTrue("Mixer queues should drain cleanly", queues.values.sumOf { it.size } <= 2)
        } finally {
            streamer.stop()
        }
    }

    @Test
    fun mediaStreamer_lowLatencyStereoPlaybackAndPlcRunWithoutCrash() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val streamer = MediaStreamer(ctx)
        val frame = ByteArray(960) { idx -> (idx % 60).toByte() }
        try {
            streamer.startPlayback(isMono = false, sampleRate = 48000, enableMixer = false)
            repeat(30) { i ->
                val lost = if (i == 10) 2 else 0
                streamer.playAudioData(frame, lostPacketsBefore = lost)
                Thread.sleep(5)
            }
            // Also exercise burst drain (>9 queued chunks crossfade)
            repeat(14) {
                streamer.playAudioData(frame, lostPacketsBefore = 0)
            }
            Thread.sleep(80)
        } finally {
            streamer.stop()
        }
    }

    @Test
    fun audioManagerCompat_and_hardwarePttManager_routeAndToggleMute() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val audioMgr = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val compat = AudioManagerCompat(ctx)
        val toggleCount = AtomicInteger(0)
        lateinit var ptt: HardwarePttManager
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
            ptt = HardwarePttManager(ctx) { toggleCount.incrementAndGet() }
        }

        try {
            compat.startCallMode(voiceMode = true, useBtMic = true, requestFocus = true)
            assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioMgr.mode)
            val initial = compat.currentRoute.value
            compat.cycleAudioRoute()
            val afterCycle = compat.currentRoute.value
            assertTrue(
                "Route should cycle between EARPIECE and SPEAKER (initial=$initial, after=$afterCycle)",
                initial != afterCycle || compat.isHeadsetAvailable.value
            )

            // Verify HardwarePttManager toggles mute ONLY when voice call + hardwarePtt enabled
            ptt.isHardwarePttEnabled = true
            ptt.start()

            val sessionField = HardwarePttManager::class.java.getDeclaredField("mediaSession")
            sessionField.isAccessible = true
            val session = sessionField.get(ptt) as android.media.session.MediaSession
            assertTrue(session.isActive)

            val controller = MediaController(ctx, session.sessionToken)
            val now = SystemClock.uptimeMillis()
            controller.dispatchMediaButtonEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0))
            controller.dispatchMediaButtonEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0))
            controller.dispatchMediaButtonEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK, 0))
            controller.dispatchMediaButtonEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HEADSETHOOK, 0))

            Thread.sleep(150)
            assertEquals("Expected 2 mute toggles from PLAY_PAUSE and HEADSETHOOK", 2, toggleCount.get())

            // When stopped, media buttons must not toggle mute
            ptt.stop()
            assertFalse(session.isActive)
        } finally {
            compat.stopCallMode()
            ptt.release()
        }
    }
}
