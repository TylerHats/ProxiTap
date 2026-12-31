#include <jni.h>
#include <opus.h>
#include <android/log.h>
#include <cstdint>
#include <cstring>
#include <algorithm>
#include <vector>

#define LOG_TAG "ProxiTapOpus"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {
constexpr int kMaxStackSamples = 1920 * 2; // 40ms stereo @ 48kHz
constexpr int kMaxPacketBytes = 1500;
} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_tylerhats_proxitap_audio_NativeOpus_nativeCreateEncoder(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint sampleRate,
    jint channels,
    jint application,
    jint bitrateBps,
    jint complexity,
    jboolean useInbandFec,
    jint packetLossPerc,
    jboolean useDtx
) {
    int err = OPUS_OK;
    OpusEncoder* enc = opus_encoder_create(sampleRate, channels, application, &err);
    if (err != OPUS_OK || enc == nullptr) {
        LOGE("opus_encoder_create failed: err=%d (sr=%d ch=%d app=%d)", err, sampleRate, channels, application);
        return 0L;
    }

    opus_encoder_ctl(enc, OPUS_SET_VBR(1));
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(std::clamp<int>(bitrateBps, 6000, 510000)));
    opus_encoder_ctl(enc, OPUS_SET_COMPLEXITY(std::clamp<int>(complexity, 0, 10)));
    opus_encoder_ctl(enc, OPUS_SET_INBAND_FEC(useInbandFec ? 1 : 0));
    opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(std::clamp<int>(packetLossPerc, 0, 100)));
    opus_encoder_ctl(enc, OPUS_SET_DTX(useDtx ? 1 : 0));

    if (application == OPUS_APPLICATION_VOIP) {
        opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_VOICE));
    } else if (application == OPUS_APPLICATION_RESTRICTED_LOWDELAY || application == OPUS_APPLICATION_AUDIO) {
        opus_encoder_ctl(enc, OPUS_SET_SIGNAL(OPUS_SIGNAL_MUSIC));
    }

    return reinterpret_cast<jlong>(enc);
}

JNIEXPORT void JNICALL
Java_com_tylerhats_proxitap_audio_NativeOpus_nativeSetEncoderBitrate(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint bitrateBps
) {
    if (handle == 0L) return;
    auto* enc = reinterpret_cast<OpusEncoder*>(handle);
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(std::clamp<int>(bitrateBps, 6000, 510000)));
}

JNIEXPORT void JNICALL
Java_com_tylerhats_proxitap_audio_NativeOpus_nativeSetEncoderPacketLossPerc(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint lossPerc
) {
    if (handle == 0L) return;
    auto* enc = reinterpret_cast<OpusEncoder*>(handle);
    opus_encoder_ctl(enc, OPUS_SET_PACKET_LOSS_PERC(std::clamp<int>(lossPerc, 0, 100)));
}

JNIEXPORT void JNICALL
Java_com_tylerhats_proxitap_audio_NativeOpus_nativeSetEncoderDtx(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jboolean enabled
) {
    if (handle == 0L) return;
    auto* enc = reinterpret_cast<OpusEncoder*>(handle);
    opus_encoder_ctl(enc, OPUS_SET_DTX(enabled ? 1 : 0));
}

JNIEXPORT jint JNICALL
Java_com_tylerhats_proxitap_audio_NativeOpus_nativeEncode(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jbyteArray pcmBytes,
    jint pcmOffset,
    jint channels,
    jint frameSamplesPerChannel,
    jbyteArray outEncoded,
    jint maxOutBytes
) {
    if (handle == 0L || pcmBytes == nullptr || outEncoded == nullptr) return OPUS_BAD_ARG;
    if (channels <= 0 || channels > 2 || frameSamplesPerChannel <= 0 || maxOutBytes <= 0) return OPUS_BAD_ARG;

    const int totalSamples = frameSamplesPerChannel * channels;
    const int pcmByteLen = totalSamples * 2;
    const jsize srcLen = env->GetArrayLength(pcmBytes);
    const jsize dstLen = env->GetArrayLength(outEncoded);
    if (pcmOffset < 0 || pcmOffset + pcmByteLen > srcLen || maxOutBytes > dstLen) return OPUS_BAD_ARG;

    auto* enc = reinterpret_cast<OpusEncoder*>(handle);

    int16_t stackPcm[kMaxStackSamples];
    std::vector<int16_t> heapPcm;
    int16_t* pcmPtr = stackPcm;
    if (totalSamples > kMaxStackSamples) {
        heapPcm.resize(totalSamples);
        pcmPtr = heapPcm.data();
    }

    env->GetByteArrayRegion(pcmBytes, pcmOffset, pcmByteLen, reinterpret_cast<jbyte*>(pcmPtr));
    if (env->ExceptionCheck()) return OPUS_INTERNAL_ERROR;

    uint8_t stackOut[kMaxPacketBytes];
    std::vector<uint8_t> heapOut;
    uint8_t* outPtr = stackOut;
    if (maxOutBytes > kMaxPacketBytes) {
        heapOut.resize(maxOutBytes);
        outPtr = heapOut.data();
    }

    const opus_int32 encodedLen = opus_encode(enc, pcmPtr, frameSamplesPerChannel, outPtr, maxOutBytes);
    if (encodedLen < 0) {
        LOGW("opus_encode error: %d", encodedLen);
        return encodedLen;
    }

    env->SetByteArrayRegion(outEncoded, 0, encodedLen, reinterpret_cast<const jbyte*>(outPtr));
    return encodedLen;
}

JNIEXPORT void JNICALL
Java_com_tylerhats_proxitap_audio_NativeOpus_nativeDestroyEncoder(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    if (handle == 0L) return;
    opus_encoder_destroy(reinterpret_cast<OpusEncoder*>(handle));
}

JNIEXPORT jlong JNICALL
Java_com_tylerhats_proxitap_audio_NativeOpus_nativeCreateDecoder(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint sampleRate,
    jint channels
) {
    int err = OPUS_OK;
    OpusDecoder* dec = opus_decoder_create(sampleRate, channels, &err);
    if (err != OPUS_OK || dec == nullptr) {
        LOGE("opus_decoder_create failed: err=%d (sr=%d ch=%d)", err, sampleRate, channels);
        return 0L;
    }
    return reinterpret_cast<jlong>(dec);
}

JNIEXPORT jint JNICALL
Java_com_tylerhats_proxitap_audio_NativeOpus_nativeDecode(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jbyteArray encodedOrNull,
    jint encodedOffset,
    jint encodedLen,
    jint channels,
    jbyteArray outPcmBytes,
    jint frameSamplesPerChannel,
    jboolean decodeFec
) {
    if (handle == 0L || outPcmBytes == nullptr || channels <= 0 || channels > 2 || frameSamplesPerChannel <= 0) {
        return OPUS_BAD_ARG;
    }

    const int maxSamples = frameSamplesPerChannel * channels;
    const int outByteLen = maxSamples * 2;
    if (env->GetArrayLength(outPcmBytes) < outByteLen) return OPUS_BAD_ARG;

    auto* dec = reinterpret_cast<OpusDecoder*>(handle);

    int16_t stackPcm[kMaxStackSamples];
    std::vector<int16_t> heapPcm;
    int16_t* pcmPtr = stackPcm;
    if (maxSamples > kMaxStackSamples) {
        heapPcm.resize(maxSamples);
        pcmPtr = heapPcm.data();
    }

    int decodedSamples = 0;
    if (encodedOrNull == nullptr || encodedLen <= 0) {
        // Native Opus Packet Loss Concealment (PLC)
        decodedSamples = opus_decode(dec, nullptr, 0, pcmPtr, frameSamplesPerChannel, 0);
    } else {
        if (encodedOffset < 0 || encodedOffset + encodedLen > env->GetArrayLength(encodedOrNull)) {
            return OPUS_BAD_ARG;
        }
        uint8_t stackIn[kMaxPacketBytes];
        std::vector<uint8_t> heapIn;
        uint8_t* inPtr = stackIn;
        if (encodedLen > kMaxPacketBytes) {
            heapIn.resize(encodedLen);
            inPtr = heapIn.data();
        }
        env->GetByteArrayRegion(encodedOrNull, encodedOffset, encodedLen, reinterpret_cast<jbyte*>(inPtr));
        if (env->ExceptionCheck()) return OPUS_INTERNAL_ERROR;

        decodedSamples = opus_decode(
            dec,
            inPtr,
            encodedLen,
            pcmPtr,
            frameSamplesPerChannel,
            decodeFec ? 1 : 0
        );
    }

    if (decodedSamples < 0) {
        LOGW("opus_decode error: %d (fec=%d len=%d)", decodedSamples, decodeFec ? 1 : 0, encodedLen);
        return decodedSamples;
    }

    env->SetByteArrayRegion(outPcmBytes, 0, decodedSamples * channels * 2, reinterpret_cast<const jbyte*>(pcmPtr));
    return decodedSamples;
}

JNIEXPORT void JNICALL
Java_com_tylerhats_proxitap_audio_NativeOpus_nativeDestroyDecoder(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    if (handle == 0L) return;
    opus_decoder_destroy(reinterpret_cast<OpusDecoder*>(handle));
}

} // extern "C"
