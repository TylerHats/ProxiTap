package com.tylerhats.proxitap.audio

import android.util.Log
import java.io.Closeable

/**
 * Low-level JNI bridge to bundled native `libopus` 1.5.2 (BSD-3-Clause).
 * Safe to reference from JVM unit tests: [isAvailable] evaluates to `false`
 * when the Android `.so` library is not present.
 */
object NativeOpus {
    const val OPUS_APPLICATION_VOIP = 2048
    const val OPUS_APPLICATION_AUDIO = 2049
    const val OPUS_APPLICATION_RESTRICTED_LOWDELAY = 2051

    val isAvailable: Boolean by lazy {
        try {
            System.loadLibrary("proxitap_audio")
            true
        } catch (t: Throwable) {
            Log.w("NativeOpus", "Native libopus unavailable: ${t.message}")
            false
        }
    }

    external fun nativeCreateEncoder(
        sampleRate: Int,
        channels: Int,
        application: Int,
        bitrateBps: Int,
        complexity: Int,
        useInbandFec: Boolean,
        packetLossPerc: Int,
        useDtx: Boolean
    ): Long

    external fun nativeSetEncoderBitrate(handle: Long, bitrateBps: Int)
    external fun nativeSetEncoderPacketLossPerc(handle: Long, lossPerc: Int)
    external fun nativeSetEncoderDtx(handle: Long, enabled: Boolean)

    external fun nativeEncode(
        handle: Long,
        pcmBytes: ByteArray,
        pcmOffset: Int,
        channels: Int,
        frameSamplesPerChannel: Int,
        outEncoded: ByteArray,
        maxOutBytes: Int
    ): Int

    external fun nativeDestroyEncoder(handle: Long)

    external fun nativeCreateDecoder(sampleRate: Int, channels: Int): Long

    external fun nativeDecode(
        handle: Long,
        encodedOrNull: ByteArray?,
        encodedOffset: Int,
        encodedLen: Int,
        channels: Int,
        outPcmBytes: ByteArray,
        frameSamplesPerChannel: Int,
        decodeFec: Boolean
    ): Int

    external fun nativeDestroyDecoder(handle: Long)
}

class OpusEncoder private constructor(
    private var handle: Long,
    val sampleRate: Int,
    val channels: Int
) : Closeable {
    private val lock = Any()

    fun setBitrate(bitrateBps: Int) {
        synchronized(lock) {
            if (handle != 0L) {
                NativeOpus.nativeSetEncoderBitrate(handle, bitrateBps)
            }
        }
    }

    fun setPacketLossPerc(lossPerc: Int) {
        synchronized(lock) {
            if (handle != 0L) {
                NativeOpus.nativeSetEncoderPacketLossPerc(handle, lossPerc)
            }
        }
    }

    fun setDtx(enabled: Boolean) {
        synchronized(lock) {
            if (handle != 0L) {
                NativeOpus.nativeSetEncoderDtx(handle, enabled)
            }
        }
    }

    fun encode(
        pcmBytes: ByteArray,
        frameSamplesPerChannel: Int,
        outEncoded: ByteArray,
        pcmOffset: Int = 0,
        maxOutBytes: Int = outEncoded.size
    ): Int {
        synchronized(lock) {
            if (handle == 0L) return -1
            return NativeOpus.nativeEncode(
                handle,
                pcmBytes,
                pcmOffset,
                channels,
                frameSamplesPerChannel,
                outEncoded,
                maxOutBytes
            )
        }
    }

    override fun close() {
        synchronized(lock) {
            if (handle != 0L) {
                NativeOpus.nativeDestroyEncoder(handle)
                handle = 0L
            }
        }
    }

    companion object {
        fun create(
            sampleRate: Int = 48000,
            channels: Int,
            application: Int,
            bitrateBps: Int,
            complexity: Int = 5,
            useInbandFec: Boolean = false,
            packetLossPerc: Int = 0,
            useDtx: Boolean = false
        ): OpusEncoder? {
            if (!NativeOpus.isAvailable) return null
            val handle = NativeOpus.nativeCreateEncoder(
                sampleRate = sampleRate,
                channels = channels,
                application = application,
                bitrateBps = bitrateBps,
                complexity = complexity,
                useInbandFec = useInbandFec,
                packetLossPerc = packetLossPerc,
                useDtx = useDtx
            )
            return if (handle != 0L) OpusEncoder(handle, sampleRate, channels) else null
        }
    }
}

class OpusDecoder private constructor(
    private var handle: Long,
    val sampleRate: Int,
    val channels: Int
) : Closeable {
    private val lock = Any()

    fun decode(
        encodedBytes: ByteArray,
        frameSamplesPerChannel: Int,
        outPcmBytes: ByteArray,
        encodedOffset: Int = 0,
        encodedLen: Int = encodedBytes.size
    ): Int {
        synchronized(lock) {
            if (handle == 0L) return -1
            return NativeOpus.nativeDecode(
                handle,
                encodedBytes,
                encodedOffset,
                encodedLen,
                channels,
                outPcmBytes,
                frameSamplesPerChannel,
                decodeFec = false
            )
        }
    }

    fun decodeFec(
        nextEncodedBytes: ByteArray,
        frameSamplesPerChannel: Int,
        outPcmBytes: ByteArray,
        encodedOffset: Int = 0,
        encodedLen: Int = nextEncodedBytes.size
    ): Int {
        synchronized(lock) {
            if (handle == 0L) return -1
            return NativeOpus.nativeDecode(
                handle,
                nextEncodedBytes,
                encodedOffset,
                encodedLen,
                channels,
                outPcmBytes,
                frameSamplesPerChannel,
                decodeFec = true
            )
        }
    }

    fun decodePlc(
        frameSamplesPerChannel: Int,
        outPcmBytes: ByteArray
    ): Int {
        synchronized(lock) {
            if (handle == 0L) return -1
            return NativeOpus.nativeDecode(
                handle,
                null,
                0,
                0,
                channels,
                outPcmBytes,
                frameSamplesPerChannel,
                decodeFec = false
            )
        }
    }

    override fun close() {
        synchronized(lock) {
            if (handle != 0L) {
                NativeOpus.nativeDestroyDecoder(handle)
                handle = 0L
            }
        }
    }

    companion object {
        fun create(sampleRate: Int = 48000, channels: Int): OpusDecoder? {
            if (!NativeOpus.isAvailable) return null
            val handle = NativeOpus.nativeCreateDecoder(sampleRate, channels)
            return if (handle != 0L) OpusDecoder(handle, sampleRate, channels) else null
        }
    }
}
