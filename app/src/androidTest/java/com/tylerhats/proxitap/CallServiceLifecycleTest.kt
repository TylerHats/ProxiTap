package com.tylerhats.proxitap

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.SystemClock
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.rule.ServiceTestRule
import com.tylerhats.proxitap.audio.CallService
import com.tylerhats.proxitap.audio.MediaStreamer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class CallServiceLifecycleTest {

    @get:Rule
    val permRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS,
        Manifest.permission.ACCESS_FINE_LOCATION
    )

    @get:Rule
    val serviceRule: ServiceTestRule = ServiceTestRule.withTimeout(15, TimeUnit.SECONDS)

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

    /**
     * Pre-fix M3B Reproducer (expected FAIL before M3B):
     * Calling CallService.endCall() on the Main Thread synchronously blocks in
     * MediaStreamer.stop() (Thread.join(500L) x2) and WebRtcClient.dispose().
     * Target per SPEC §5.1: endCall() Main Thread duration < 50 ms.
     */
    @Test
    fun repro_callService_endCallMainThreadDurationUnder50ms() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val service = bindCallService()

        // Test 1: Group Voice call (MediaStreamer mic + mixer)
        val groupIntent = Intent(ctx, CallService::class.java).apply {
            putExtra("isMediaLobby", true)
            putExtra("isBidirectional", true)
            putExtra("isGroupVoice", true)
            putExtra("requiresProjection", false)
        }
        ctx.startForegroundService(groupIntent)
        awaitInit(service)
        Thread.sleep(200)

        var groupEndMs = -1L
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val t0 = SystemClock.elapsedRealtime()
            service.endCall(sendLeave = false)
            groupEndMs = SystemClock.elapsedRealtime() - t0
        }

        // Test 2: 1-on-1 WebRTC Voice call (PeerConnectionFactory + JavaAudioDeviceModule dispose)
        val webrtcIntent = Intent(ctx, CallService::class.java).apply {
            putExtra("isMediaLobby", false)
            putExtra("isBidirectional", false)
            putExtra("isGroupVoice", false)
            putExtra("requiresProjection", false)
        }
        ctx.startForegroundService(webrtcIntent)
        awaitInit(service)
        Thread.sleep(250)

        var webrtcEndMs = -1L
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val t0 = SystemClock.elapsedRealtime()
            service.endCall(sendLeave = false)
            webrtcEndMs = SystemClock.elapsedRealtime() - t0
        }

        Log.i("M2Baseline", "endCall MainThread ms: groupVoice=${groupEndMs}ms, webRtc=${webrtcEndMs}ms")
        assertTrue(
            "endCall() must not block Main Thread >= 50ms (groupVoice=${groupEndMs}ms, webRtc=${webrtcEndMs}ms)",
            groupEndMs < 50L && webrtcEndMs < 50L
        )
    }

    @Test
    fun callService_rapidEndCallAndRestartCyclesCompleteWithoutCrash() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val service = bindCallService()
        val inst = InstrumentationRegistry.getInstrumentation()

        repeat(6) { idx ->
            val intent = Intent(ctx, CallService::class.java).apply {
                putExtra("isMediaLobby", true)
                putExtra("isBidirectional", true)
                putExtra("isGroupVoice", true)
                putExtra("requiresProjection", false)
            }
            ctx.startForegroundService(intent)
            awaitInit(service)
            inst.runOnMainSync {
                service.endCall(sendLeave = false)
            }
            Log.d("M2Baseline", "Rapid restart cycle ${idx + 1}/6 complete")
        }
    }

    @Test
    fun callService_dynamicBitrateScalingAndDtxGuardBehavior() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
        prefs.edit().putInt("opus_bitrate", 64000).putBoolean("dynamic_bitrate_enabled", true).commit()

        val service = bindCallService()
        val intent = Intent(ctx, CallService::class.java).apply {
            putExtra("isMediaLobby", false)
            putExtra("isBidirectional", false)
            putExtra("isGroupVoice", false)
            putExtra("requiresProjection", false)
        }
        ctx.startForegroundService(intent)
        awaitInit(service)

        try {
            val adjMethod = CallService::class.java.getDeclaredMethod(
                "adjustDynamicBitrate",
                Long::class.javaObjectType,
                Float::class.javaObjectType,
                Int::class.javaPrimitiveType
            )
            adjMethod.isAccessible = true

            val bitrateField = CallService::class.java.getDeclaredField("currentDynamicBitrate")
            bitrateField.isAccessible = true
            assertEquals(64000, bitrateField.getInt(service))

            // High RTT (>220ms) steps down 2 steps: 64k -> 32k
            adjMethod.invoke(service, 250L, 1.0f, 64000)
            assertEquals(32000, bitrateField.getInt(service))

            // Moderate RTT (>75ms) steps down 1 step: 32k -> 24k
            adjMethod.invoke(service, 90L, 0.5f, 64000)
            assertEquals(24000, bitrateField.getInt(service))

            // Severe loss (>8%) steps down 2 steps: 24k -> 8k
            adjMethod.invoke(service, 30L, 10.0f, 64000)
            assertEquals(8000, bitrateField.getInt(service))

            // Recovery requires 2 consecutive <=45ms & <=0.5% intervals per step
            adjMethod.invoke(service, 25L, 0.0f, 64000)
            assertEquals(8000, bitrateField.getInt(service))
            adjMethod.invoke(service, 25L, 0.0f, 64000)
            assertEquals(16000, bitrateField.getInt(service))
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                service.endCall(sendLeave = false)
            }
        }
    }

    /**
     * Pre-fix M3A Reproducer (expected FAIL before M3A):
     * MediaStreamer.startCapture does not register MediaProjection.Callback; when the system/user
     * revokes projection via projection.stop(), capture loop remains zombie-active (`isCapturing == true`).
     */
    @Test
    fun repro_mediaProjection_revocationHaltsCaptureLoop() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val service = bindCallService()
        val future = CompletableFuture<Pair<Int, Intent?>>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val mpm = activity.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val launcher = activity.activityResultRegistry.register(
                    "m2_proj_${UUID.randomUUID()}",
                    ActivityResultContracts.StartActivityForResult()
                ) { res ->
                    future.complete(Pair(res.resultCode, res.data))
                }
                launcher.launch(mpm.createScreenCaptureIntent())
            }
            val (resCode, data) = future.get(10, TimeUnit.SECONDS)
            assertEquals(Activity.RESULT_OK, resCode)
            val intent = Intent(ctx, CallService::class.java).apply {
                putExtra("isMediaLobby", true)
                putExtra("isBidirectional", false)
                putExtra("isGroupVoice", false)
                putExtra("requiresProjection", true)
                putExtra("media_projection_result", resCode)
                putExtra("media_projection_data", data!!)
            }
            ctx.startForegroundService(intent)
            awaitInit(service)
            Thread.sleep(250)
            try {
                val msField = CallService::class.java.getDeclaredField("mediaStreamer").apply { isAccessible = true }
                val streamer = msField.get(service) as MediaStreamer
                val projField = MediaStreamer::class.java.getDeclaredField("mediaProjection").apply { isAccessible = true }
                val projection = projField.get(streamer) as android.media.projection.MediaProjection
                // Simulate user revoking MediaProjection from the Android status bar chip
                projection.stop()
                Thread.sleep(400)
                val capField = MediaStreamer::class.java.getDeclaredField("isCapturing").apply { isAccessible = true }
                val stillCapturing = capField.getBoolean(streamer)
                assertFalse(
                    "MediaStreamer must halt capture cleanly via MediaProjection.Callback.onStop() when projection is revoked",
                    stillCapturing
                )
            } finally {
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    service.endCall(sendLeave = false)
                }
            }
        }
    }
}
