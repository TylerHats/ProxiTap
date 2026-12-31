package com.tylerhats.proxitap

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.rule.ServiceTestRule
import com.tylerhats.proxitap.audio.CallService
import com.tylerhats.proxitap.audio.DirectUdpAudioStreamer
import com.tylerhats.proxitap.audio.MediaStreamer
import com.tylerhats.proxitap.audio.WebRtcUdpRelay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class DualEmulatorHarnessTest {

    @get:Rule
    val permRule: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.NEARBY_WIFI_DEVICES,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.POST_NOTIFICATIONS
    )

    @get:Rule
    val serviceRule: ServiceTestRule = ServiceTestRule.withTimeout(30, TimeUnit.SECONDS)

    private fun args(): Bundle = InstrumentationRegistry.getArguments()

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
        withTimeout(10000) { def.await() }
    }

    private fun acquireProjection(): Pair<Int, Intent?> {
        val future = CompletableFuture<Pair<Int, Intent?>>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val mpm = activity.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
                val launcher = activity.activityResultRegistry.register(
                    "e2e_proj_${java.util.UUID.randomUUID()}",
                    androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
                ) { res ->
                    future.complete(Pair(res.resultCode, res.data))
                }
                launcher.launch(mpm.createScreenCaptureIntent())
            }
            return future.get(10, TimeUnit.SECONDS)
        }
    }

    private fun startMediaToneGenerator(freqHz: Double, durationMs: Long): Thread {
        val sr = 48000
        val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, 4800 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        val t = Thread({
            track.play()
            val samples = 480 // 10ms stereo
            val buf = ByteBuffer.allocate(samples * 4).order(ByteOrder.LITTLE_ENDIAN)
            var phase = 0
            val deadline = SystemClock.elapsedRealtime() + durationMs
            while (SystemClock.elapsedRealtime() < deadline) {
                buf.clear()
                for (i in 0 until samples) {
                    val v = (10000.0 * sin(2.0 * Math.PI * freqHz * (phase + i) / sr)).toInt().toShort()
                    buf.putShort(v)
                    buf.putShort(v)
                }
                phase += samples
                val arr = buf.array()
                track.write(arr, 0, arr.size, AudioTrack.WRITE_BLOCKING)
            }
            try { track.stop() } catch (_: Exception) {}
            try { track.release() } catch (_: Exception) {}
        }, "TestMediaTone")
        t.start()
        return t
    }

    @Test
    fun runScenario() {
        val bundle = args()
        val role = bundle.getString("role")
        assumeTrue("DualEmulatorHarnessTest skipped without -e role host|peer", role == "host" || role == "peer")

        val scenario = bundle.getString("scenario") ?: "webrtc"
        val durationMs = (bundle.getString("duration_ms")?.toLongOrNull() ?: 6000L)
        val cycles = (bundle.getString("cycles")?.toIntOrNull() ?: 20)
        val pin = bundle.getString("pin") ?: ""
        val toneHz = bundle.getString("tone_hz")?.toDoubleOrNull() ?: 660.0
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val defaultOut = File(ctx.getExternalFilesDir(null), "proxitap_e2e_result.json").absolutePath
        val outPath = bundle.getString("result_file") ?: defaultOut
        val maxParticipants = bundle.getString("max_participants")?.toIntOrNull() ?: 4

        val prefs = ctx.getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
        prefs.edit()
            .putInt("max_participants", maxParticipants)
            .putBoolean("hardware_ptt", true)
            .putBoolean("dynamic_bitrate_enabled", true)
            .putInt("opus_bitrate", 64000)
            .commit()

        val service = bindCallService()
        val resultJson = JSONObject()
        resultJson.put("role", role)
        resultJson.put("scenario", scenario)

        if (scenario == "soak") {
            runSoak(ctx, service, role!!, cycles, pin, resultJson)
        } else {
            runSingleScenario(ctx, service, role!!, scenario, durationMs, pin, toneHz, resultJson)
        }

        File(outPath).writeText(resultJson.toString(2))
        Log.i("DualE2E", "RESULT=$resultJson")
    }

    private fun startCallIntent(ctx: Context, scenario: String, role: String): Intent {
        val isMedia = scenario != "webrtc"
        val isBidi = scenario == "group_voice" || scenario == "media_bidi"
        val isGroup = scenario == "group_voice"
        val needsProj = (scenario == "media_mono" && role == "host") || (scenario == "media_bidi")

        return Intent(ctx, CallService::class.java).apply {
            putExtra("isMediaLobby", isMedia)
            putExtra("isBidirectional", isBidi)
            putExtra("isGroupVoice", isGroup)
            putExtra("requiresProjection", needsProj)
            if (needsProj) {
                val (resCode, data) = acquireProjection()
                if (resCode == Activity.RESULT_OK && data != null) {
                    putExtra("media_projection_result", resCode)
                    putExtra("media_projection_data", data)
                }
            }
        }
    }

    private fun getBoundPort(obj: Any?, fieldName: String): Int {
        if (obj == null) return -1
        return try {
            val f = obj::class.java.getDeclaredField(fieldName)
            f.isAccessible = true
            val sock = f.get(obj) as? java.net.DatagramSocket
            sock?.localPort ?: -1
        } catch (_: Exception) {
            -1
        }
    }

    private fun runSingleScenario(
        ctx: Context,
        service: CallService,
        role: String,
        scenario: String,
        durationMs: Long,
        pin: String,
        toneHz: Double,
        out: JSONObject
    ) {
        val tStart = SystemClock.elapsedRealtime()
        val intent = startCallIntent(ctx, scenario, role)
        ctx.startForegroundService(intent)
        awaitInit(service)
        service.setHasJoined(true)

        if (role == "host") {
            service.startHostSignaling(mode = "hotspot", pin = pin, sessionId = "e2e-sess", port = 8080)
        } else {
            service.startPeerSignaling(mode = "hotspot", hostIp = "10.0.2.2", pin = pin, sessionId = "e2e-sess", port = 8080)
        }

        // Wait up to 18s for first remote participant to join
        var joinMs = -1L
        val joinDeadline = SystemClock.elapsedRealtime() + 18_000L
        while (SystemClock.elapsedRealtime() < joinDeadline) {
            if (service.rawParticipants.value.size >= 2) {
                joinMs = SystemClock.elapsedRealtime() - tStart
                break
            }
            Thread.sleep(100)
        }
        out.put("signalingJoinMs", joinMs)

        // Optional local media tone generation for Media Sharing scenarios
        var toneThread: Thread? = null
        if (scenario == "media_mono" && role == "host") {
            toneThread = startMediaToneGenerator(toneHz, durationMs)
        } else if (scenario == "media_bidi") {
            toneThread = startMediaToneGenerator(toneHz, durationMs)
        }

        // Sample metrics across durationMs
        var udpPathActiveMs = -1L
        val bitrateSamples = JSONArray()
        val qualitySnapshots = JSONArray()
        val streamDeadline = SystemClock.elapsedRealtime() + durationMs
        while (SystemClock.elapsedRealtime() < streamDeadline) {
            val stats = service.connectionStats.value
            val audioPath = stats["Audio Path"] ?: ""
            if (udpPathActiveMs < 0 && audioPath.contains("Direct UDP :8086")) {
                udpPathActiveMs = SystemClock.elapsedRealtime() - tStart
            }
            val quals = service.peerQualities.value
            if (quals.isNotEmpty()) {
                val snap = JSONObject()
                snap.put("tMs", SystemClock.elapsedRealtime() - tStart)
                quals.forEach { (id, q) ->
                    snap.put(id, JSONObject().apply {
                        put("pingMs", q.pingMs ?: -1)
                        put("lossPct", q.packetLossRate ?: -1f)
                        put("bitrateBps", q.bitrateBps ?: -1)
                    })
                    q.bitrateBps?.let { bitrateSamples.put(it) }
                }
                qualitySnapshots.put(snap)
            }
            Thread.sleep(500)
        }
        toneThread?.join(2000)

        // Inspect DirectUdp / WebRtcUdp bound ports, AudioTrack underruns, and PTT/Route
        val directF = CallService::class.java.getDeclaredField("directUdpStreamer").apply { isAccessible = true }
        val relayF = CallService::class.java.getDeclaredField("webRtcUdpRelay").apply { isAccessible = true }
        val streamerF = CallService::class.java.getDeclaredField("mediaStreamer").apply { isAccessible = true }

        val directObj = directF.get(service) as? DirectUdpAudioStreamer
        val relayObj = relayF.get(service) as? WebRtcUdpRelay
        val mediaObj = streamerF.get(service) as? MediaStreamer

        out.put("boundPort8085", getBoundPort(directObj, "socket"))
        out.put("boundPort8086", getBoundPort(relayObj, "socket"))
        out.put("udp8086Active", relayObj?.isUdpPathActive ?: false)
        out.put("udp8086ActiveMs", udpPathActiveMs)
        out.put("loss8085Pct", directObj?.lossTracker?.getLossRate() ?: -1f)
        out.put("participantsCount", service.rawParticipants.value.size)
        out.put("peerIpAddresses", service.signalingServer?.peerIpAddresses?.toString() ?: "{}")
        out.put("bitrateSamples", bitrateSamples)
        out.put("qualitySnapshots", qualitySnapshots)
        out.put("connectionStats", JSONObject(service.connectionStats.value))

        if (mediaObj != null) {
            try {
                val trackF = MediaStreamer::class.java.getDeclaredField("audioTrack").apply { isAccessible = true }
                val track = trackF.get(mediaObj) as? android.media.AudioTrack
                out.put("audioTrackUnderruns", track?.underrunCount ?: -1)
            } catch (_: Exception) {}
        }

        // Exercise audio route cycling & mute toggle during voice scenarios
        if (scenario == "webrtc" || scenario == "group_voice") {
            val r0 = service.audioRoute.value.name
            service.cycleAudioRoute()
            val r1 = service.audioRoute.value.name
            service.toggleMute()
            val mutedAfter = service.isMuted.value
            service.toggleMute()
            out.put("routeBefore", r0)
            out.put("routeAfter", r1)
            out.put("muteToggleOk", mutedAfter && !service.isMuted.value)
        }

        var endCallMs = -1L
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val t0 = SystemClock.elapsedRealtime()
            service.endCall(sendLeave = true)
            endCallMs = SystemClock.elapsedRealtime() - t0
        }
        out.put("endCallMainThreadMs", endCallMs)
        Thread.sleep(600)
    }

    private fun runSoak(
        ctx: Context,
        service: CallService,
        role: String,
        cycles: Int,
        pin: String,
        out: JSONObject
    ) {
        val endCallTimes = JSONArray()
        val joinTimes = JSONArray()
        var successes = 0
        val errors = JSONArray()

        for (i in 1..cycles) {
            try {
                val t0 = SystemClock.elapsedRealtime()
                val intent = startCallIntent(ctx, "group_voice", role)
                ctx.startForegroundService(intent)
                awaitInit(service)
                service.setHasJoined(true)
                if (role == "host") {
                    service.startHostSignaling(mode = "hotspot", pin = pin, sessionId = "soak-$i", port = 8080)
                } else {
                    service.startPeerSignaling(mode = "hotspot", hostIp = "10.0.2.2", pin = pin, sessionId = "soak-$i", port = 8080)
                }

                var joined = false
                val deadline = SystemClock.elapsedRealtime() + 15_000L
                while (SystemClock.elapsedRealtime() < deadline) {
                    if (service.rawParticipants.value.size >= 2) {
                        joined = true
                        joinTimes.put(SystemClock.elapsedRealtime() - t0)
                        break
                    }
                    Thread.sleep(50)
                }
                Thread.sleep(350)

                var endMs = -1L
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    val te = SystemClock.elapsedRealtime()
                    service.endCall(sendLeave = true)
                    endMs = SystemClock.elapsedRealtime() - te
                }
                endCallTimes.put(endMs)
                if (joined) successes++ else errors.put("cycle $i: join timeout")
                Thread.sleep(400)
            } catch (t: Throwable) {
                errors.put("cycle $i: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        out.put("cyclesRequested", cycles)
        out.put("cyclesSucceeded", successes)
        out.put("joinTimesMs", joinTimes)
        out.put("endCallTimesMs", endCallTimes)
        out.put("errors", errors)
        out.put("finalFdCount", File("/proc/self/fd").listFiles()?.size ?: -1)
        out.put("finalThreadCount", Thread.activeCount())
    }
}
