package com.tylerhats.proxitap

import android.Manifest
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.rule.ServiceTestRule
import com.tylerhats.proxitap.audio.CallService
import com.tylerhats.proxitap.audio.MediaStreamer
import com.tylerhats.proxitap.signaling.SignalingServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ConcurrencyRegressionAndroidTest {

    @get:Rule
    val permRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS,
        Manifest.permission.ACCESS_FINE_LOCATION
    )

    @get:Rule
    val serviceRule: ServiceTestRule = ServiceTestRule.withTimeout(25, TimeUnit.SECONDS)

    private fun bindCallService(): CallService {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val binder = serviceRule.bindService(Intent(ctx, CallService::class.java)) as CallService.LocalBinder
        return binder.getService()
    }

    private fun awaitInit(service: CallService) = runBlocking {
        val f = CallService::class.java.getDeclaredField("initDeferred")
        f.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val def = f.get(service) as CompletableDeferred<Unit>
        withTimeout(8000) { def.await() }
    }

    private fun activeMediaStreamerThreadNames(): List<String> {
        val targetNames = setOf(
            "ProxiTap-GroupMixer",
            "ProxiTap-MediaPlayback",
            "ProxiTap-GroupMicCapture",
            "ProxiTap-MediaCapture"
        )
        return Thread.getAllStackTraces().keys
            .filter { it.isAlive && it.name in targetNames }
            .map { it.name }
    }

    @Test
    fun mediaStreamer_concurrentStartAndStopLeavesNoLeakedThreadsOrActiveLoops() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val isPlayingField = MediaStreamer::class.java.getDeclaredField("isPlaying").apply { isAccessible = true }
        val isCapturingField = MediaStreamer::class.java.getDeclaredField("isCapturing").apply { isAccessible = true }
        val audioTrackField = MediaStreamer::class.java.getDeclaredField("audioTrack").apply { isAccessible = true }
        val audioRecordField = MediaStreamer::class.java.getDeclaredField("audioRecord").apply { isAccessible = true }

        val staggersMs = longArrayOf(5L, 10L, 15L, 25L)
        for (stagger in staggersMs) {
            val streamer = MediaStreamer(ctx)
            val entered = CountDownLatch(2)
            val startT1 = Thread {
                entered.countDown()
                streamer.startPlayback(isMono = true, sampleRate = 16000, enableMixer = true)
            }
            val startT2 = Thread {
                entered.countDown()
                streamer.startMicrophoneCapture(sampleRate = 16000) {}
            }
            startT1.start()
            startT2.start()
            assertTrue("Worker threads failed to enter start methods", entered.await(2, TimeUnit.SECONDS))
            Thread.sleep(stagger)
            streamer.stopAndAwait(1500L)
            startT1.join(2000L)
            startT2.join(2000L)
            assertFalse("isPlaying must remain false after stopAndAwait (stagger=$stagger)", isPlayingField.getBoolean(streamer))
            assertFalse("isCapturing must remain false after stopAndAwait (stagger=$stagger)", isCapturingField.getBoolean(streamer))
            assertNull("audioTrack must be null after stopAndAwait", audioTrackField.get(streamer))
            assertNull("audioRecord must be null after stopAndAwait", audioRecordField.get(streamer))
        }

        Thread.sleep(150L)
        val leaked = activeMediaStreamerThreadNames()
        assertTrue("Expected zero leaked MediaStreamer threads, found $leaked", leaked.isEmpty())
    }

    @Test
    fun callService_cancelledStartEpochDoesNotResurrectGhostCall() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val service = bindCallService()
        val inst = InstrumentationRegistry.getInstrumentation()

        val initField = CallService::class.java.getDeclaredField("isCallInitialized").apply { isAccessible = true }
        val initializingField = CallService::class.java.getDeclaredField("isInitializingCall").apply { isAccessible = true }
        val mediaField = CallService::class.java.getDeclaredField("mediaStreamer").apply { isAccessible = true }

        // 1. Synchronous startForegroundService -> endCall BEFORE MainLooper delivers onStartCommand
        inst.runOnMainSync {
            val epoch = service.allocateStartEpoch()
            val intent = Intent(ctx, CallService::class.java).apply {
                putExtra("isMediaLobby", true)
                putExtra("isBidirectional", true)
                putExtra("isGroupVoice", true)
                putExtra("requiresProjection", false)
                putExtra("start_epoch", epoch)
            }
            ctx.startForegroundService(intent)
            service.endCall(sendLeave = false)
        }

        Thread.sleep(500L)
        assertFalse("Cancelled start_epoch must not initialize ghost call", initField.getBoolean(service))
        assertFalse("Cancelled start_epoch must not stay initializing", initializingField.getBoolean(service))
        assertNull("Cancelled start_epoch must leave mediaStreamer null", mediaField.get(service))
        assertFalse(service.hasJoined.value)

        // 2. Rapid 0-15ms start -> endCall race cycles
        val delays = longArrayOf(0L, 2L, 5L, 10L, 15L)
        for (d in delays) {
            val epoch = service.allocateStartEpoch()
            val intent = Intent(ctx, CallService::class.java).apply {
                putExtra("isMediaLobby", true)
                putExtra("isBidirectional", true)
                putExtra("isGroupVoice", true)
                putExtra("requiresProjection", false)
                putExtra("start_epoch", epoch)
            }
            ctx.startForegroundService(intent)
            if (d > 0L) Thread.sleep(d)
            inst.runOnMainSync {
                service.endCall(sendLeave = false)
            }
        }
        Thread.sleep(600L)
        assertFalse("No ghost call after rapid start/endCall race", initField.getBoolean(service))
        assertNull("No leaked MediaStreamer after rapid start/endCall race", mediaField.get(service))
        assertTrue("Expected zero leaked MediaStreamer threads after CallService race", activeMediaStreamerThreadNames().isEmpty())

        // 3. Subsequent clean start must still succeed normally
        val cleanEpoch = service.allocateStartEpoch()
        val cleanIntent = Intent(ctx, CallService::class.java).apply {
            putExtra("isMediaLobby", true)
            putExtra("isBidirectional", true)
            putExtra("isGroupVoice", true)
            putExtra("requiresProjection", false)
            putExtra("start_epoch", cleanEpoch)
        }
        ctx.startForegroundService(cleanIntent)
        awaitInit(service)
        assertTrue("Service should initialize cleanly after cancelled-epoch stress", initField.getBoolean(service))
        inst.runOnMainSync {
            service.endCall(sendLeave = false)
        }
        Thread.sleep(300L)
    }

    @Test
    fun callService_adjustDynamicBitrate_clampsAboveTargetMaxInDeadbandAndStepDown() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
        prefs.edit().putInt("opus_bitrate", 64000).putBoolean("dynamic_bitrate_enabled", true).commit()

        val service = bindCallService()
        val intent = Intent(ctx, CallService::class.java).apply {
            putExtra("isMediaLobby", false)
            putExtra("isBidirectional", false)
            putExtra("isGroupVoice", false)
            putExtra("requiresProjection", false)
            putExtra("start_epoch", service.allocateStartEpoch())
        }
        ctx.startForegroundService(intent)
        awaitInit(service)

        try {
            val adjMethod = CallService::class.java.getDeclaredMethod(
                "adjustDynamicBitrate",
                Long::class.javaObjectType,
                Float::class.javaObjectType,
                Int::class.javaPrimitiveType
            ).apply { isAccessible = true }
            val bitrateField = CallService::class.java.getDeclaredField("currentDynamicBitrate").apply { isAccessible = true }

            // Deadband (45 < ping <= 75, loss <= 1.5) must clamp down to targetMaxBitrate
            bitrateField.setInt(service, 64000)
            adjMethod.invoke(service, 60L, 0.0f, 32000)
            assertEquals(32000, bitrateField.getInt(service))

            // Moderate step-down (-1 from 128k -> 64k) must still clamp to targetMaxBitrate (32k)
            bitrateField.setInt(service, 128000)
            adjMethod.invoke(service, 90L, 0.0f, 32000)
            assertEquals(32000, bitrateField.getInt(service))

            // Null readings must clamp above targetMaxBitrate
            bitrateField.setInt(service, 128000)
            adjMethod.invoke(service, null, null, 48000)
            assertEquals(48000, bitrateField.getInt(service))
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                service.endCall(sendLeave = false)
            }
        }
    }

    @Test
    fun signalingServer_concurrentStartAndStopLeavesPortUnboundWithoutZombie() = runBlocking {
        val port = ServerSocket(0).use { it.localPort }
        val activeStartField = SignalingServer::class.java.getDeclaredField("activeStartJob").apply {
            isAccessible = true
        }

        for (i in 0 until 8) {
            val srv = SignalingServer().apply {
                expectedSessionId = "race-$i"
                requireLinkLocalIpv6 = false
            }
            val startJob = launch(Dispatchers.IO) {
                srv.startServer(port)
            }
            // Wait deterministically until startServer() has entered and registered activeStartJob
            while (activeStartField.get(srv) == null && !startJob.isCompleted) {
                delay(1L)
            }
            if (i > 0) {
                delay((i * 2L).coerceAtMost(10L))
            }
            srv.stopServerAndAwait(2500L)
            startJob.join()

            // Port must not remain bound by a zombie Ktor CIO engine
            ServerSocket(port).use { probe ->
                assertTrue("Port $port should be reusable immediately after stopServerAndAwait", probe.localPort == port)
            }
        }
    }
}
