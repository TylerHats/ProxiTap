package com.tylerhats.proxitap.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import java.util.Arrays
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MediaStreamer(private val context: Context) {

    private data class RxAudioChunk(
        val data: ByteArray,
        val lostPacketsBefore: Int
    )

    private val prefs = context.getSharedPreferences("ProxiTapSettings", Context.MODE_PRIVATE)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var mediaProjection: MediaProjection? = null
    @Volatile
    private var projectionCallback: MediaProjection.Callback? = null
    @Volatile
    private var onProjectionStoppedCallback: (() -> Unit)? = null
    @Volatile
    private var audioRecord: AudioRecord? = null
    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var isMicrophoneCapture = false
    @Volatile
    private var preferredInputDevice: AudioDeviceInfo? = null
    @Volatile
    private var preferredOutputDevice: AudioDeviceInfo? = null

    @Volatile
    private var isCapturing = false
    @Volatile
    private var isPlaying = false

    @Volatile
    var dtxEnabled: Boolean = prefs.getBoolean("opus_dtx", true)
    @Volatile
    var dtxThreshold: Float = prefs.getFloat("dtx_threshold", 50f)

    @Volatile
    private var routeSwitchCooldownUntil = 0L

    private val lifecycleLock = Any()
    @Volatile
    private var stopGen = 0L
    private var playbackQueue: ArrayBlockingQueue<RxAudioChunk>? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private var groupMixerThread: Thread? = null

    // Multi-speaker mixer state for Group Voice
    private val mixerLock = Object()
    private val mixerQueues = ConcurrentHashMap<String, ArrayDeque<ByteArray>>()
    @Volatile
    private var mixerWaitingForData = false

    private val SAMPLE_RATE = 48000
    private val CHANNEL_CONFIG_IN_MEDIA = AudioFormat.CHANNEL_IN_STEREO
    private val CHANNEL_CONFIG_IN_MIC = AudioFormat.CHANNEL_IN_MONO
    private val CHANNEL_CONFIG_OUT = AudioFormat.CHANNEL_OUT_STEREO
    private val CHANNEL_CONFIG_OUT_MONO = AudioFormat.CHANNEL_OUT_MONO
    private val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

    fun updateDtxSettings(enabled: Boolean, threshold: Float) {
        dtxEnabled = enabled
        dtxThreshold = threshold
    }

    fun setPreferredDevices(inputDevice: AudioDeviceInfo?, outputDevice: AudioDeviceInfo?) {
        preferredInputDevice = inputDevice
        preferredOutputDevice = outputDevice
        routeSwitchCooldownUntil = System.currentTimeMillis() + 1500L
        try {
            if (isMicrophoneCapture) {
                audioRecord?.setPreferredDevice(inputDevice)
            }
        } catch (e: Exception) {
            Log.e("MediaStreamer", "Failed to set preferred input device on AudioRecord", e)
        }
        try {
            audioTrack?.setPreferredDevice(outputDevice)
        } catch (e: Exception) {
            Log.e("MediaStreamer", "Failed to set preferred output device on AudioTrack", e)
        }
    }

    private fun handleProjectionRevoked(
        stoppedProjection: MediaProjection,
        callback: MediaProjection.Callback
    ) {
        val listenerToInvoke: (() -> Unit)?
        val capThread: Thread?
        val recToRelease: AudioRecord?
        synchronized(lifecycleLock) {
            if (mediaProjection !== stoppedProjection) {
                try { stoppedProjection.unregisterCallback(callback) } catch (_: Exception) {}
                return
            }
            isCapturing = false
            listenerToInvoke = onProjectionStoppedCallback
            onProjectionStoppedCallback = null
            projectionCallback = null
            mediaProjection = null
            try { stoppedProjection.unregisterCallback(callback) } catch (_: Exception) {}
            recToRelease = audioRecord
            audioRecord = null
            try { recToRelease?.stop() } catch (_: Exception) {}
            capThread = captureThread
            captureThread = null
            capThread?.interrupt()
        }
        if (capThread != null || recToRelease != null) {
            Thread({
                val self = Thread.currentThread()
                if (capThread != null && capThread !== self) {
                    try { capThread.join(300L) } catch (_: InterruptedException) {}
                }
                try { recToRelease?.release() } catch (_: Exception) {}
            }, "ProxiTap-ProjRevokeCleanup").apply {
                isDaemon = true
                start()
            }
        }
        listenerToInvoke?.invoke()
    }

    @SuppressLint("MissingPermission")
    fun startCapture(
        projection: MediaProjection,
        enableSilenceSuppression: Boolean = true,
        onCaptureBlockedHint: (() -> Unit)? = null,
        onProjectionStopped: (() -> Unit)? = null,
        onAudioDataReceived: (ByteArray) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.e("MediaStreamer", "AudioPlaybackCapture requires Android 10+")
            return
        }

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                handleProjectionRevoked(projection, this)
            }
        }

        val expectedGen = synchronized(lifecycleLock) {
            mediaProjection = projection
            isMicrophoneCapture = false
            onProjectionStoppedCallback = onProjectionStopped
            projectionCallback = callback
            stopGen
        }

        try {
            projection.registerCallback(callback, Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            Log.w("MediaStreamer", "Failed to register MediaProjection.Callback: ${e.message}")
        }

        val record: AudioRecord
        val frameSize = (SAMPLE_RATE * 2 * 2 * 0.005).toInt()
        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AUDIO_FORMAT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(CHANNEL_CONFIG_IN_MEDIA)
                .build()

            // 5ms Stereo 16-bit PCM @ 48kHz = 960 bytes (single unfragmented Wi-Fi UDP packet)
            val minBufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG_IN_MEDIA, AUDIO_FORMAT)
            val recordBufSize = maxOf(minBufSize, frameSize * 4)

            record = AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(recordBufSize)
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (e: Exception) {
            Log.e("MediaStreamer", "Failed to start AudioPlaybackCapture", e)
            handleProjectionRevoked(projection, callback)
            return
        }

        synchronized(lifecycleLock) {
            if (expectedGen != stopGen || mediaProjection !== projection) {
                try { record.release() } catch (_: Exception) {}
                return
            }
            audioRecord = record
            isCapturing = true
            record.startRecording()

            captureThread = Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                } catch (_: Exception) {}

                val buffer = ByteArray(frameSize)
                var silentFrames = 0
                var activeMusicSilentFrames = 0
                var blockedHintSent = false

                while (isCapturing) {
                    val read = try {
                        record.read(buffer, 0, buffer.size)
                    } catch (_: Exception) {
                        break
                    }
                    if (read > 0) {
                        val isSilent = isDigitalSilence(buffer, length = read, peakThreshold = 2)
                        if (isSilent) {
                            silentFrames++
                            // Check ~1x per second if media is actively playing on device yet capture sees zeros
                            if (!blockedHintSent && silentFrames % 200 == 0) {
                                val musicPlaying = try { audioManager.isMusicActive } catch (_: Exception) { false }
                                if (musicPlaying) {
                                    activeMusicSilentFrames += 200
                                    if (activeMusicSilentFrames >= 800) {
                                        blockedHintSent = true
                                        onCaptureBlockedHint?.invoke()
                                    }
                                } else {
                                    activeMusicSilentFrames = 0
                                }
                            }
                            if (enableSilenceSuppression && silentFrames > 60) {
                                // After 300ms tail, suppress idle digital zero packets without allocating
                                continue
                            }
                        } else {
                            silentFrames = 0
                            activeMusicSilentFrames = 0
                        }
                        onAudioDataReceived(buffer.copyOf(read))
                    }
                }
            }, "ProxiTap-MediaCapture").apply { start() }
        }
    }

    @SuppressLint("MissingPermission")
    fun startMicrophoneCapture(sampleRate: Int, onAudioDataReceived: (ByteArray) -> Unit) {
        val expectedGen = stopGen
        val format = AudioFormat.Builder()
            .setEncoding(AUDIO_FORMAT)
            .setSampleRate(sampleRate)
            .setChannelMask(CHANNEL_CONFIG_IN_MIC)
            .build()

        val frameSize = (sampleRate * 1 * 2 * 0.02).toInt() // 20ms Mono PCM 16-bit
        val minBufSize = AudioRecord.getMinBufferSize(sampleRate, CHANNEL_CONFIG_IN_MIC, AUDIO_FORMAT)
        val recordBufSize = maxOf(minBufSize * 2, frameSize * 4)

        val record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(format)
            .setBufferSizeInBytes(recordBufSize)
            .build()
        try {
            preferredInputDevice?.let { record.setPreferredDevice(it) }
        } catch (e: Exception) {
            Log.e("MediaStreamer", "Error setting initial preferred input device", e)
        }
        synchronized(lifecycleLock) {
            if (expectedGen != stopGen) {
                try { record.release() } catch (_: Exception) {}
                return
            }
            isMicrophoneCapture = true
            audioRecord = record

            val nsEnabled = prefs.getBoolean("ns_enabled", true)
            val aecEnabled = prefs.getBoolean("aec_enabled", true)
            var ns: NoiseSuppressor? = null
            var aec: AcousticEchoCanceler? = null
            var agc: AutomaticGainControl? = null

            if (nsEnabled && NoiseSuppressor.isAvailable()) {
                try {
                    ns = NoiseSuppressor.create(record.audioSessionId)
                    ns?.enabled = true
                } catch (e: Exception) { Log.e("MediaStreamer", "Failed to enable NoiseSuppressor", e) }
            }
            if (aecEnabled && AcousticEchoCanceler.isAvailable()) {
                try {
                    aec = AcousticEchoCanceler.create(record.audioSessionId)
                    aec?.enabled = true
                } catch (e: Exception) { Log.e("MediaStreamer", "Failed to enable AcousticEchoCanceler", e) }
            }
            if (AutomaticGainControl.isAvailable()) {
                try {
                    agc = AutomaticGainControl.create(record.audioSessionId)
                    agc?.enabled = true
                } catch (e: Exception) { Log.w("MediaStreamer", "Failed to enable AGC", e) }
            }

            dtxEnabled = prefs.getBoolean("opus_dtx", true)
            dtxThreshold = prefs.getFloat("dtx_threshold", 50f)

            isCapturing = true
            record.startRecording()

            captureThread = Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                } catch (_: Exception) {}

                val buffer = ByteArray(frameSize)
                var hangoverFrames = 0
                val maxHangover = 30 // 30 * 20ms = 600ms hangover

                try {
                    while (isCapturing) {
                        val read = try {
                            record.read(buffer, 0, buffer.size)
                        } catch (_: Exception) {
                            break
                        }
                        if (read > 0) {
                            if (dtxEnabled) {
                                if (isVoiceSilenceRms(buffer, dtxThreshold, length = read)) {
                                    if (hangoverFrames > 0) {
                                        hangoverFrames--
                                        onAudioDataReceived(buffer.copyOf(read))
                                    }
                                } else {
                                    hangoverFrames = maxHangover
                                    onAudioDataReceived(buffer.copyOf(read))
                                }
                            } else {
                                onAudioDataReceived(buffer.copyOf(read))
                            }
                        }
                    }
                } finally {
                    try { ns?.release() } catch (_: Exception) {}
                    try { aec?.release() } catch (_: Exception) {}
                    try { agc?.release() } catch (_: Exception) {}
                }
            }, "ProxiTap-GroupMicCapture").apply { start() }
        }
    }

    fun startPlayback(
        isMono: Boolean = false,
        sampleRate: Int = 48000,
        enableMixer: Boolean = false
    ) {
        val expectedGen = stopGen
        val channelOut = if (isMono) CHANNEL_CONFIG_OUT_MONO else CHANNEL_CONFIG_OUT
        val format = AudioFormat.Builder()
            .setEncoding(AUDIO_FORMAT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelOut)
            .build()

        val attributesBuilder = AudioAttributes.Builder()
            .setUsage(if (isMono) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA)
            .setContentType(if (isMono) AudioAttributes.CONTENT_TYPE_SPEECH else AudioAttributes.CONTENT_TYPE_MUSIC)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            attributesBuilder.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        }
        val attributes = attributesBuilder.build()

        val channels = if (isMono) 1 else 2
        val bytesPerFrame = channels * 2
        val minBufSize = AudioTrack.getMinBufferSize(sampleRate, channelOut, AUDIO_FORMAT)
        val minBufFrames = (minBufSize / bytesPerFrame).coerceAtLeast(1)

        // Allocate 80ms ring capacity while capping active buffer watermark tightly (~20ms media / ~40ms group voice)
        val capacityBytes = maxOf(minBufSize * 2, (sampleRate * 0.08 * bytesPerFrame).toInt())

        val trackBuilder = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(capacityBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }

        val track = trackBuilder.build()
        val minTargetMs = if (enableMixer) 40 else 20
        var targetBufferMs = minTargetMs
        val initialBufferFrames = (sampleRate * targetBufferMs / 1000).coerceIn(minBufFrames, track.bufferCapacityInFrames)
        try {
            track.bufferSizeInFrames = initialBufferFrames
        } catch (_: Exception) {}

        try {
            preferredOutputDevice?.let { track.setPreferredDevice(it) }
        } catch (e: Exception) {
            Log.e("MediaStreamer", "Error setting initial preferred output device", e)
        }
        synchronized(lifecycleLock) {
            if (expectedGen != stopGen) {
                try { track.release() } catch (_: Exception) {}
                return
            }
            audioTrack = track
            isPlaying = true
            track.play()

            if (enableMixer) {
                startGroupMixerPlaybackThread(track)
            } else {
                val queue = ArrayBlockingQueue<RxAudioChunk>(16)
                playbackQueue = queue
                startMediaPlaybackThread(track, queue, isMono, sampleRate, bytesPerFrame, minBufFrames, minTargetMs)
            }
        }
    }

    private fun startMediaPlaybackThread(
        track: AudioTrack,
        queue: ArrayBlockingQueue<RxAudioChunk>,
        isMono: Boolean,
        sampleRate: Int,
        bytesPerFrame: Int,
        minBufFrames: Int,
        minTargetMs: Int
    ) {
        playbackThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {}

            var lastGoodFrame: ByteArray? = null
            var plcBuf = ByteArray(960)
            var targetBufferMs = minTargetMs
            var lastKnownUnderruns = try { track.underrunCount } catch (_: Exception) { 0 }
            var lastUnderrunCheckMs = System.currentTimeMillis()
            var cleanSinceMs = System.currentTimeMillis()

            while (isPlaying) {
                try {
                    val firstChunk = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                    val activeTrack = audioTrack ?: break

                    val now = System.currentTimeMillis()
                    if (now - lastUnderrunCheckMs >= 1500L) {
                        lastUnderrunCheckMs = now
                        val currentUnderruns = try { activeTrack.underrunCount } catch (_: Exception) { lastKnownUnderruns }
                        if (now > routeSwitchCooldownUntil) {
                            if (currentUnderruns > lastKnownUnderruns + 1) {
                                targetBufferMs = (targetBufferMs + 5).coerceAtMost(50)
                                val newFrames = (sampleRate * targetBufferMs / 1000).coerceIn(minBufFrames, activeTrack.bufferCapacityInFrames)
                                try { activeTrack.bufferSizeInFrames = newFrames } catch (_: Exception) {}
                                cleanSinceMs = now
                            } else if ((now - cleanSinceMs) > 10_000L && targetBufferMs > minTargetMs) {
                                targetBufferMs = (targetBufferMs - 5).coerceAtLeast(minTargetMs)
                                val newFrames = (sampleRate * targetBufferMs / 1000).coerceIn(minBufFrames, activeTrack.bufferCapacityInFrames)
                                try { activeTrack.bufferSizeInFrames = newFrames } catch (_: Exception) {}
                                cleanSinceMs = now
                            }
                        } else {
                            cleanSinceMs = now
                        }
                        lastKnownUnderruns = currentUnderruns
                    }

                    var chunkToWrite = firstChunk
                    val queuedCount = queue.size

                    // Extreme burst stall recovery (>45ms backed up in Kotlin queue): drain to latest 2 chunks & crossfade
                    if (queuedCount > 9) {
                        var prev = firstChunk
                        var curr = queue.poll()
                        while (curr != null) {
                            val next = queue.poll()
                            if (next == null) {
                                val merged = crossfadeChunks(prev.data, curr.data, isMono)
                                chunkToWrite = RxAudioChunk(merged, 0)
                                break
                            }
                            prev = curr
                            curr = next
                        }
                    } else if (queuedCount >= 3) {
                        // Gentle click-free micro-resampling (~4% faster) to drain jitter bursts smoothly
                        val inFrames = chunkToWrite.data.size / bytesPerFrame
                        if (inFrames >= 20) {
                            val outFrames = (inFrames - (inFrames / 24).coerceAtLeast(1)).coerceAtLeast(12)
                            chunkToWrite = RxAudioChunk(
                                resamplePcm16(chunkToWrite.data, outFrames, isMono),
                                chunkToWrite.lostPacketsBefore
                            )
                        }
                    }

                    // 0ms Packet Loss Concealment (attenuated repeat of last frame before lost gap)
                    val prevGood = lastGoodFrame
                    if (chunkToWrite.lostPacketsBefore > 0 && prevGood != null && prevGood.size >= 2) {
                        if (plcBuf.size < prevGood.size) {
                            plcBuf = ByteArray(prevGood.size)
                        }
                        val plcCount = chunkToWrite.lostPacketsBefore.coerceAtMost(2)
                        for (p in 0 until plcCount) {
                            val gain = if (p == 0) 0.72f else 0.42f
                            attenuatePcm16Into(prevGood, gain, plcBuf)
                            activeTrack.write(plcBuf, 0, prevGood.size, AudioTrack.WRITE_BLOCKING)
                        }
                    }

                    val data = chunkToWrite.data
                    activeTrack.write(data, 0, data.size, AudioTrack.WRITE_BLOCKING)
                    lastGoodFrame = data
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    if (isPlaying) Log.w("MediaStreamer", "Playback loop error: ${e.message}")
                }
            }
        }, "ProxiTap-MediaPlayback").apply { start() }
    }

    private fun startGroupMixerPlaybackThread(track: AudioTrack) {
        groupMixerThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (_: Exception) {}

            val slotDurationNs = 20_000_000L
            val framesBuffer = ArrayList<ByteArray>(8)
            val emptyKeys = ArrayList<String>(8)
            var mixAcc = IntArray(320)
            var mixOut = ByteArray(640)
            var nextSlotNs = 0L

            while (isPlaying) {
                try {
                    framesBuffer.clear()
                    emptyKeys.clear()
                    var mixedBytes: ByteArray? = null
                    var mixedLen = 0

                    synchronized(mixerLock) {
                        while (isPlaying && mixerQueues.values.none { it.isNotEmpty() }) {
                            nextSlotNs = 0L
                            mixerWaitingForData = true
                            mixerLock.wait(25L)
                        }
                        mixerWaitingForData = false
                        if (!isPlaying) return@Thread

                        val nowNs = System.nanoTime()
                        if (nextSlotNs == 0L || (nowNs - nextSlotNs) > slotDurationNs * 2L) {
                            // Align first 20ms slot from initial arrival (or resync after >2-slot OS stall)
                            nextSlotNs = nowNs + slotDurationNs
                        }

                        while (isPlaying) {
                            val remainingNs = nextSlotNs - System.nanoTime()
                            if (remainingNs <= 0L) break
                            val waitMs = remainingNs / 1_000_000L
                            val waitNanos = (remainingNs % 1_000_000L).toInt()
                            mixerLock.wait(waitMs, waitNanos)
                        }
                        if (!isPlaying) return@Thread

                        val afterWaitNs = System.nanoTime()
                        nextSlotNs = if (afterWaitNs - nextSlotNs > slotDurationNs * 2L) {
                            afterWaitNs + slotDurationNs
                        } else {
                            nextSlotNs + slotDurationNs
                        }

                        mixerQueues.forEach { (key, q) ->
                            val frame = q.removeFirstOrNull()
                            if (frame != null) {
                                framesBuffer.add(frame)
                            }
                            if (q.isEmpty()) {
                                emptyKeys.add(key)
                            }
                        }
                        for (i in 0 until emptyKeys.size) {
                            val k = emptyKeys[i]
                            val q = mixerQueues[k]
                            if (q != null && q.isEmpty()) {
                                mixerQueues.remove(k, q)
                            }
                        }
                    }

                    if (framesBuffer.size == 1) {
                        mixedBytes = framesBuffer[0]
                        mixedLen = mixedBytes.size
                    } else if (framesBuffer.size > 1) {
                        val maxEvenBytes = framesBuffer.maxOf { it.size } and 0x7FFFFFFE
                        if (maxEvenBytes > 0) {
                            val sampleCount = maxEvenBytes / 2
                            if (mixAcc.size < sampleCount) mixAcc = IntArray(sampleCount)
                            if (mixOut.size < maxEvenBytes) mixOut = ByteArray(maxEvenBytes)
                            Arrays.fill(mixAcc, 0, sampleCount, 0)
                            for (fIdx in 0 until framesBuffer.size) {
                                val frame = framesBuffer[fIdx]
                                val count = minOf(sampleCount, frame.size / 2)
                                for (s in 0 until count) {
                                    val idx = s * 2
                                    val sample = ((frame[idx + 1].toInt() shl 8) or (frame[idx].toInt() and 0xFF)).toShort().toInt()
                                    mixAcc[s] += sample
                                }
                            }
                            for (s in 0 until sampleCount) {
                                val mixed = mixAcc[s].coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                                val idx = s * 2
                                mixOut[idx] = (mixed and 0xFF).toByte()
                                mixOut[idx + 1] = ((mixed ushr 8) and 0xFF).toByte()
                            }
                            mixedBytes = mixOut
                            mixedLen = maxEvenBytes
                        }
                    }

                    if (mixedBytes != null && mixedLen > 0) {
                        track.write(mixedBytes, 0, mixedLen, AudioTrack.WRITE_BLOCKING)
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    if (isPlaying) Log.w("MediaStreamer", "Mixer playback error: ${e.message}")
                }
            }
        }, "ProxiTap-GroupMixer").apply { start() }
    }

    fun playAudioData(data: ByteArray, lostPacketsBefore: Int = 0) {
        if (!isPlaying) return
        val queue = playbackQueue
        if (queue != null) {
            val item = RxAudioChunk(data, lostPacketsBefore)
            if (!queue.offer(item)) {
                queue.poll()
                queue.offer(item)
            }
        } else {
            playPeerAudioData("default", data)
        }
    }

    fun playPeerAudioData(speakerKey: String, data: ByteArray) {
        if (!isPlaying) return
        synchronized(mixerLock) {
            val q = mixerQueues.getOrPut(speakerKey) { ArrayDeque(6) }
            while (q.size >= 4) {
                q.removeFirst()
            }
            q.addLast(data)
            if (mixerWaitingForData) {
                mixerLock.notifyAll()
            }
        }
    }

    fun removePeerAudio(speakerKey: String) {
        synchronized(mixerLock) {
            mixerQueues.remove(speakerKey)
        }
    }

    fun stop() {
        stopAndAwait(500L)
    }

    fun stopAndAwait(timeoutMs: Long = 1000L) {
        val cap: Thread?
        val play: Thread?
        val mixer: Thread?
        val recToRelease: AudioRecord?
        val trackToRelease: AudioTrack?
        val projToStop: MediaProjection?
        val cbToUnregister: MediaProjection.Callback?

        synchronized(lifecycleLock) {
            stopGen++
            isCapturing = false
            isPlaying = false
            onProjectionStoppedCallback = null

            synchronized(mixerLock) {
                mixerQueues.clear()
                mixerWaitingForData = false
                mixerLock.notifyAll()
            }
            playbackQueue?.clear()

            try { audioRecord?.stop() } catch (_: Exception) {}
            try { audioTrack?.stop() } catch (_: Exception) {}

            cap = captureThread
            play = playbackThread
            mixer = groupMixerThread
            captureThread = null
            playbackThread = null
            groupMixerThread = null
            cap?.interrupt()
            play?.interrupt()
            mixer?.interrupt()

            recToRelease = audioRecord
            audioRecord = null
            trackToRelease = audioTrack
            audioTrack = null
            playbackQueue = null

            projToStop = mediaProjection
            cbToUnregister = projectionCallback
            mediaProjection = null
            projectionCallback = null
        }

        val deadlineMs = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
        joinBounded(cap, deadlineMs)
        joinBounded(play, deadlineMs)
        joinBounded(mixer, deadlineMs)

        try { recToRelease?.release() } catch (_: Exception) {}
        try { trackToRelease?.release() } catch (_: Exception) {}
        if (projToStop != null) {
            if (cbToUnregister != null) {
                try { projToStop.unregisterCallback(cbToUnregister) } catch (_: Exception) {}
            }
            try { projToStop.stop() } catch (_: Exception) {}
        }
    }

    companion object {
        internal fun isDigitalSilence(data: ByteArray, peakThreshold: Int = 2, length: Int = data.size): Boolean {
            val len = minOf(length, data.size)
            if (len < 2) return true
            for (i in 0 until len - 1 step 2) {
                val sample = ((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xFF)).toShort().toInt()
                val magnitude = if (sample == Int.MIN_VALUE) Int.MAX_VALUE else abs(sample)
                if (magnitude > peakThreshold) return false
            }
            return true
        }

        internal fun isVoiceSilenceRms(data: ByteArray, rmsThreshold: Float, length: Int = data.size): Boolean {
            val len = minOf(length, data.size)
            val numSamples = len / 2
            if (numSamples == 0) return true
            var sum = 0.0
            for (i in 0 until len - 1 step 2) {
                val sample = ((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xFF)).toShort().toDouble()
                sum += sample * sample
            }
            val rms = sqrt(sum / numSamples)
            return rms < rmsThreshold
        }

        internal fun resamplePcm16(input: ByteArray, outputFrames: Int, isMono: Boolean): ByteArray {
            val channels = if (isMono) 1 else 2
            val bytesPerFrame = channels * 2
            val inFrames = input.size / bytesPerFrame
            if (inFrames <= 0 || outputFrames <= 0 || inFrames == outputFrames) return input

            val out = ByteArray(outputFrames * bytesPerFrame)
            if (inFrames == 1 || outputFrames == 1) {
                System.arraycopy(input, 0, out, 0, minOf(input.size, out.size))
                return out
            }

            val step = (inFrames - 1).toFloat() / (outputFrames - 1).toFloat()
            for (outF in 0 until outputFrames) {
                val srcPos = outF * step
                val idx0 = srcPos.toInt().coerceIn(0, inFrames - 1)
                val idx1 = (idx0 + 1).coerceIn(0, inFrames - 1)
                val frac = srcPos - idx0
                for (ch in 0 until channels) {
                    val off0 = (idx0 * channels + ch) * 2
                    val off1 = (idx1 * channels + ch) * 2
                    val s0 = ((input[off0 + 1].toInt() shl 8) or (input[off0].toInt() and 0xFF)).toShort().toFloat()
                    val s1 = ((input[off1 + 1].toInt() shl 8) or (input[off1].toInt() and 0xFF)).toShort().toFloat()
                    val interp = (s0 + (s1 - s0) * frac).roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    val outOff = (outF * channels + ch) * 2
                    out[outOff] = (interp and 0xFF).toByte()
                    out[outOff + 1] = ((interp ushr 8) and 0xFF).toByte()
                }
            }
            return out
        }

        internal fun attenuatePcm16Into(input: ByteArray, gain: Float, out: ByteArray) {
            if (input.size < 2) return
            for (i in 0 until input.size - 1 step 2) {
                val sample = ((input[i + 1].toInt() shl 8) or (input[i].toInt() and 0xFF)).toShort().toFloat()
                val scaled = (sample * gain).roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                out[i] = (scaled and 0xFF).toByte()
                out[i + 1] = ((scaled ushr 8) and 0xFF).toByte()
            }
        }

        internal fun attenuatePcm16(input: ByteArray, gain: Float): ByteArray {
            if (input.size < 2) return input
            val out = ByteArray(input.size)
            attenuatePcm16Into(input, gain, out)
            return out
        }

        internal fun mixMonoPcm16Frames(frames: List<ByteArray>): ByteArray {
            if (frames.isEmpty()) return ByteArray(0)
            if (frames.size == 1) return frames[0]

            val maxEvenBytes = frames.maxOf { it.size } and 0x7FFFFFFE
            if (maxEvenBytes <= 0) return ByteArray(0)

            val sampleCount = maxEvenBytes / 2
            val acc = IntArray(sampleCount)
            for (frame in frames) {
                val count = minOf(sampleCount, frame.size / 2)
                for (s in 0 until count) {
                    val idx = s * 2
                    val sample = ((frame[idx + 1].toInt() shl 8) or (frame[idx].toInt() and 0xFF)).toShort().toInt()
                    acc[s] += sample
                }
            }

            val out = ByteArray(maxEvenBytes)
            for (s in 0 until sampleCount) {
                val mixed = acc[s].coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                val idx = s * 2
                out[idx] = (mixed and 0xFF).toByte()
                out[idx + 1] = ((mixed ushr 8) and 0xFF).toByte()
            }
            return out
        }

        internal fun crossfadeChunks(chunkA: ByteArray, chunkB: ByteArray, isMono: Boolean): ByteArray {
            if (chunkA.size != chunkB.size || chunkA.isEmpty()) return chunkB
            val out = ByteArray(chunkA.size)
            val channels = if (isMono) 1 else 2
            val bytesPerFrame = channels * 2
            val totalFrames = chunkA.size / bytesPerFrame
            if (totalFrames <= 1) return chunkB

            for (frame in 0 until totalFrames) {
                val weightB = frame.toFloat() / (totalFrames - 1).toFloat()
                val weightA = 1f - weightB
                for (ch in 0 until channels) {
                    val idx = (frame * channels + ch) * 2
                    val sampleA = ((chunkA[idx + 1].toInt() shl 8) or (chunkA[idx].toInt() and 0xFF)).toShort().toFloat()
                    val sampleB = ((chunkB[idx + 1].toInt() shl 8) or (chunkB[idx].toInt() and 0xFF)).toShort().toFloat()
                    val mixed = (sampleA * weightA + sampleB * weightB).roundToInt()
                        .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    out[idx] = (mixed and 0xFF).toByte()
                    out[idx + 1] = ((mixed ushr 8) and 0xFF).toByte()
                }
            }
            return out
        }
    }
}
