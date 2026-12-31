package com.tylerhats.proxitap.audio

import kotlin.math.sqrt

/**
 * Pure-Kotlin wire framing for ProxiTap compressed audio streams:
 * - `"PM"`: Stereo Media Sharing Opus `RESTRICTED_LOWDELAY` with optional 1-frame piggybacked RED
 *   (supports seamless live switching between 10 ms and 5 ms frames with zero resync).
 * - `"PG"`: Group Voice 48 kHz Opus `VOIP` with per-speaker tag, monotonic sequence number
 *   (for built-in Opus in-band FEC / PLC), and quantized RMS level for speaking indicators.
 */
object AudioPacketCodec {
    const val MAGIC_MEDIA_0: Byte = 'P'.code.toByte()
    const val MAGIC_MEDIA_1: Byte = 'M'.code.toByte()
    const val FLAG_FRAME_5MS: Int = 0x01
    const val FLAG_HAS_RED: Int = 0x02

    const val MAGIC_GROUP_0: Byte = 'P'.code.toByte()
    const val MAGIC_GROUP_1: Byte = 'G'.code.toByte()

    data class MediaOpusPacket(
        val primaryFrameMs: Int,
        val primaryOpus: ByteArray,
        val redFrameMs: Int? = null,
        val redOpus: ByteArray? = null
    ) {
        val primaryFrameSamples: Int get() = if (primaryFrameMs == 5) 240 else 480
        val redFrameSamples: Int? get() = redFrameMs?.let { if (it == 5) 240 else 480 }
    }

    data class GroupOpusPacket(
        val speakerTag: Int,
        val seqNum: Int,
        val rmsLevel: Int,
        val opusPayload: ByteArray
    )

    fun isMediaOpusPacket(data: ByteArray): Boolean =
        data.size >= 5 && data[0] == MAGIC_MEDIA_0 && data[1] == MAGIC_MEDIA_1

    fun isGroupOpusPacket(data: ByteArray): Boolean =
        data.size >= 7 && data[0] == MAGIC_GROUP_0 && data[1] == MAGIC_GROUP_1

    fun encodeMediaPacket(
        primaryFrameMs: Int,
        primaryOpus: ByteArray,
        primaryLen: Int = primaryOpus.size,
        redFrameMs: Int? = null,
        redOpus: ByteArray? = null,
        redLen: Int = redOpus?.size ?: 0
    ): ByteArray {
        val red = redOpus
        val redMs = redFrameMs
        val includeRed = red != null && redLen > 0 && redMs != null
        val flags = (if (primaryFrameMs == 5) FLAG_FRAME_5MS else 0) or
            (if (includeRed) FLAG_HAS_RED else 0)
        val totalSize = 5 + primaryLen + if (includeRed) (3 + redLen) else 0
        val out = ByteArray(totalSize)
        out[0] = MAGIC_MEDIA_0
        out[1] = MAGIC_MEDIA_1
        out[2] = flags.toByte()
        out[3] = ((primaryLen ushr 8) and 0xFF).toByte()
        out[4] = (primaryLen and 0xFF).toByte()
        System.arraycopy(primaryOpus, 0, out, 5, primaryLen)
        if (red != null && redLen > 0 && redMs != null) {
            var pos = 5 + primaryLen
            out[pos++] = (if (redMs == 5) FLAG_FRAME_5MS else 0).toByte()
            out[pos++] = ((redLen ushr 8) and 0xFF).toByte()
            out[pos++] = (redLen and 0xFF).toByte()
            System.arraycopy(red, 0, out, pos, redLen)
        }
        return out
    }

    fun decodeMediaPacket(data: ByteArray): MediaOpusPacket? {
        if (!isMediaOpusPacket(data)) return null
        val flags = data[2].toInt() and 0xFF
        val primaryFrameMs = if ((flags and FLAG_FRAME_5MS) != 0) 5 else 10
        val primaryLen = ((data[3].toInt() and 0xFF) shl 8) or (data[4].toInt() and 0xFF)
        if (primaryLen <= 0 || 5 + primaryLen > data.size) return null
        val primary = ByteArray(primaryLen)
        System.arraycopy(data, 5, primary, 0, primaryLen)

        if ((flags and FLAG_HAS_RED) == 0) {
            return MediaOpusPacket(primaryFrameMs = primaryFrameMs, primaryOpus = primary)
        }

        val redStart = 5 + primaryLen
        if (redStart + 3 > data.size) {
            return MediaOpusPacket(primaryFrameMs = primaryFrameMs, primaryOpus = primary)
        }
        val redFlags = data[redStart].toInt() and 0xFF
        val redFrameMs = if ((redFlags and FLAG_FRAME_5MS) != 0) 5 else 10
        val redLen = ((data[redStart + 1].toInt() and 0xFF) shl 8) or (data[redStart + 2].toInt() and 0xFF)
        if (redLen <= 0 || redStart + 3 + redLen > data.size) {
            return MediaOpusPacket(primaryFrameMs = primaryFrameMs, primaryOpus = primary)
        }
        val red = ByteArray(redLen)
        System.arraycopy(data, redStart + 3, red, 0, redLen)
        return MediaOpusPacket(
            primaryFrameMs = primaryFrameMs,
            primaryOpus = primary,
            redFrameMs = redFrameMs,
            redOpus = red
        )
    }

    fun encodeGroupPacket(
        speakerTag: Int,
        seqNum: Int,
        rmsLevel: Int,
        opusPayload: ByteArray,
        opusLen: Int = opusPayload.size
    ): ByteArray {
        val out = ByteArray(7 + opusLen)
        out[0] = MAGIC_GROUP_0
        out[1] = MAGIC_GROUP_1
        out[2] = ((speakerTag ushr 8) and 0xFF).toByte()
        out[3] = (speakerTag and 0xFF).toByte()
        out[4] = ((seqNum ushr 8) and 0xFF).toByte()
        out[5] = (seqNum and 0xFF).toByte()
        out[6] = rmsLevel.coerceIn(0, 255).toByte()
        System.arraycopy(opusPayload, 0, out, 7, opusLen)
        return out
    }

    fun decodeGroupPacket(data: ByteArray): GroupOpusPacket? {
        if (!isGroupOpusPacket(data)) return null
        val speakerTag = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val seqNum = ((data[4].toInt() and 0xFF) shl 8) or (data[5].toInt() and 0xFF)
        val rmsLevel = data[6].toInt() and 0xFF
        val payloadLen = data.size - 7
        val payload = ByteArray(payloadLen)
        if (payloadLen > 0) {
            System.arraycopy(data, 7, payload, 0, payloadLen)
        }
        return GroupOpusPacket(
            speakerTag = speakerTag,
            seqNum = seqNum,
            rmsLevel = rmsLevel,
            opusPayload = payload
        )
    }

    fun computePcm16Rms(data: ByteArray, length: Int = data.size): Float {
        val len = minOf(length, data.size)
        val numSamples = len / 2
        if (numSamples <= 0) return 0f
        var sumSq = 0.0
        for (i in 0 until len - 1 step 2) {
            val s = ((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xFF)).toShort().toDouble()
            sumSq += s * s
        }
        return sqrt(sumSq / numSamples).toFloat()
    }

    fun quantizeRms(rms: Float): Int = (rms / 16f).toInt().coerceIn(0, 255)
}

/**
 * Hysteresis controller for Adaptive 1-Frame Piggybacked Redundancy (RED) on Stereo Media Sharing.
 * Turns RED on immediately when loss exceeds [enableLossPct] and holds it active for [holdDurationMs]
 * after loss falls below [disableLossPct] to avoid rapid toggling on bursty Wi-Fi links.
 */
class AdaptiveRedController(
    private val enableLossPct: Float = 1.0f,
    private val disableLossPct: Float = 0.5f,
    private val holdDurationMs: Long = 6000L
) {
    @Volatile
    var isRedEnabled: Boolean = false
        private set

    private var cleanSinceMs: Long = 0L

    fun update(observedLossPct: Float, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (observedLossPct > enableLossPct) {
            isRedEnabled = true
            cleanSinceMs = 0L
        } else if (isRedEnabled) {
            if (observedLossPct <= disableLossPct) {
                if (cleanSinceMs == 0L) {
                    cleanSinceMs = nowMs
                } else if (nowMs - cleanSinceMs >= holdDurationMs) {
                    isRedEnabled = false
                    cleanSinceMs = 0L
                }
            } else {
                cleanSinceMs = 0L
            }
        }
        return isRedEnabled
    }

    fun reset() {
        isRedEnabled = false
        cleanSinceMs = 0L
    }
}
