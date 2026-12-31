package com.tylerhats.proxitap.audio

import java.io.Closeable

/**
 * Low-latency Google Oboe (AAudio MMAP + ADPF) output player backed by a lock-free SPSC ring buffer.
 * Returns `null` from [create] when native libraries or AAudio are unavailable so callers fall back
 * seamlessly to `AudioTrack` low-latency mode.
 */
class OboeAudioPlayer private constructor(
    private var handle: Long,
    val sampleRate: Int,
    val channels: Int
) : Closeable {
    private val lock = Any()

    val isMmap: Boolean
        get() = synchronized(lock) {
            if (handle == 0L) false else nativeIsMmap(handle)
        }

    val backendLabel: String
        get() = if (isMmap) "Oboe (AAudio MMAP)" else "Oboe (AAudio)"

    fun write(pcmBytes: ByteArray, offset: Int = 0, lengthBytes: Int = pcmBytes.size): Int {
        synchronized(lock) {
            if (handle == 0L) return 0
            return nativeWrite(handle, pcmBytes, offset, lengthBytes, channels)
        }
    }

    fun setDeviceId(deviceId: Int): Boolean {
        synchronized(lock) {
            if (handle == 0L) return false
            return nativeSetDeviceId(handle, deviceId)
        }
    }

    fun getFramesRead(): Long {
        synchronized(lock) {
            if (handle == 0L) return 0L
            return nativeGetFramesRead(handle)
        }
    }

    fun getQueuedFrames(): Int {
        synchronized(lock) {
            if (handle == 0L) return 0
            return nativeGetQueuedFrames(handle)
        }
    }

    fun getXRunCount(): Int {
        synchronized(lock) {
            if (handle == 0L) return 0
            return nativeGetXRunCount(handle)
        }
    }

    override fun close() {
        synchronized(lock) {
            if (handle != 0L) {
                nativeStop(handle)
                handle = 0L
            }
        }
    }

    private external fun nativeWrite(
        handle: Long,
        pcmBytes: ByteArray,
        offset: Int,
        lengthBytes: Int,
        channels: Int
    ): Int

    private external fun nativeSetDeviceId(handle: Long, deviceId: Int): Boolean
    private external fun nativeGetFramesRead(handle: Long): Long
    private external fun nativeGetQueuedFrames(handle: Long): Int
    private external fun nativeGetXRunCount(handle: Long): Int
    private external fun nativeIsMmap(handle: Long): Boolean
    private external fun nativeStop(handle: Long)

    companion object {
        @JvmStatic
        private external fun nativeStart(
            sampleRate: Int,
            channels: Int,
            isVoice: Boolean,
            deviceId: Int
        ): Long

        fun create(
            sampleRate: Int,
            channels: Int,
            isVoice: Boolean,
            deviceId: Int = 0
        ): OboeAudioPlayer? {
            if (!NativeOpus.isAvailable) return null
            val handle = try {
                nativeStart(sampleRate, channels, isVoice, deviceId)
            } catch (_: Throwable) {
                0L
            }
            return if (handle != 0L) OboeAudioPlayer(handle, sampleRate, channels) else null
        }
    }
}
