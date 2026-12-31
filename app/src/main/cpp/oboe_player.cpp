#include <jni.h>
#include <oboe/Oboe.h>
#include <android/log.h>
#include <android/performance_hint.h>
#include <atomic>
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <thread>
#include <vector>
#include <unistd.h>
#include <sys/types.h>
#include <time.h>

#define LOG_TAG "ProxiTapOboe"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

inline int64_t nowNs() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1'000'000'000LL + ts.tv_nsec;
}

// Lock-free Single-Producer Single-Consumer ring buffer for interleaved int16 PCM frames.
class SpscFrameRing {
public:
    explicit SpscFrameRing(uint32_t capacityFramesPow2, uint32_t channels)
        : mCapacity(capacityFramesPow2),
          mMask(capacityFramesPow2 - 1),
          mChannels(channels),
          mBuffer(static_cast<size_t>(capacityFramesPow2) * channels, 0) {}

    uint32_t queuedFrames() const noexcept {
        const uint32_t w = mWriteIdx.load(std::memory_order_acquire);
        const uint32_t r = mReadIdx.load(std::memory_order_acquire);
        return w - r;
    }

    // Producer-only (Kotlin playback thread). Strictly SPSC: never modifies mReadIdx.
    uint32_t write(const int16_t* data, uint32_t frames) noexcept {
        if (frames == 0) return 0;
        const uint32_t w = mWriteIdx.load(std::memory_order_relaxed);
        const uint32_t r = mReadIdx.load(std::memory_order_acquire);
        const uint32_t used = w - r;
        const uint32_t freeSpace = (used < mCapacity) ? (mCapacity - used) : 0;
        const uint32_t toWrite = std::min(frames, freeSpace);
        if (toWrite == 0) return 0;

        const uint32_t writePos = w & mMask;
        const uint32_t firstPart = std::min(toWrite, mCapacity - writePos);
        std::memcpy(&mBuffer[static_cast<size_t>(writePos) * mChannels],
                    data,
                    static_cast<size_t>(firstPart) * mChannels * sizeof(int16_t));
        const uint32_t secondPart = toWrite - firstPart;
        if (secondPart > 0) {
            std::memcpy(&mBuffer[0],
                        data + static_cast<size_t>(firstPart) * mChannels,
                        static_cast<size_t>(secondPart) * mChannels * sizeof(int16_t));
        }
        mWriteIdx.store(w + toWrite, std::memory_order_release);
        return toWrite;
    }

    // Consumer-only (Oboe real-time audio callback). Zero locks, zero allocations.
    uint32_t read(int16_t* out, uint32_t frames) noexcept {
        const uint32_t r = mReadIdx.load(std::memory_order_relaxed);
        const uint32_t w = mWriteIdx.load(std::memory_order_acquire);
        const uint32_t avail = w - r;
        const uint32_t toRead = std::min(frames, avail);
        if (toRead > 0) {
            const uint32_t readPos = r & mMask;
            const uint32_t firstPart = std::min(toRead, mCapacity - readPos);
            std::memcpy(out,
                        &mBuffer[static_cast<size_t>(readPos) * mChannels],
                        static_cast<size_t>(firstPart) * mChannels * sizeof(int16_t));
            const uint32_t secondPart = toRead - firstPart;
            if (secondPart > 0) {
                std::memcpy(out + static_cast<size_t>(firstPart) * mChannels,
                            &mBuffer[0],
                            static_cast<size_t>(secondPart) * mChannels * sizeof(int16_t));
            }
            mReadIdx.store(r + toRead, std::memory_order_release);
        }
        if (toRead < frames) {
            std::memset(out + static_cast<size_t>(toRead) * mChannels,
                        0,
                        static_cast<size_t>(frames - toRead) * mChannels * sizeof(int16_t));
        }
        return toRead;
    }

    void clear() noexcept {
        const uint32_t w = mWriteIdx.load(std::memory_order_acquire);
        mReadIdx.store(w, std::memory_order_release);
    }

private:
    const uint32_t mCapacity;
    const uint32_t mMask;
    const uint32_t mChannels;
    std::vector<int16_t> mBuffer;
    std::atomic<uint32_t> mWriteIdx{0};
    std::atomic<uint32_t> mReadIdx{0};
};

class OboePlayerEngine final : public oboe::AudioStreamDataCallback,
                                public oboe::AudioStreamErrorCallback {
public:
    OboePlayerEngine(int32_t sampleRate, int32_t channels, bool isVoice, int32_t deviceId)
        : mSampleRate(sampleRate),
          mChannels(channels),
          mIsVoice(isVoice),
          mDeviceId(deviceId),
          mRing(16384, static_cast<uint32_t>(channels)) {}

    ~OboePlayerEngine() override {
        stop();
    }

    bool start() {
        std::lock_guard<std::mutex> lock(mStreamMutex);
        mStopping.store(false, std::memory_order_release);
        return openAndStartLocked(mDeviceId);
    }

    void stop() {
        mStopping.store(true, std::memory_order_release);
        std::lock_guard<std::mutex> lock(mStreamMutex);
        closeStreamLocked();
        closeAdpfSession();
        mRing.clear();
    }

    bool setDeviceId(int32_t deviceId) {
        std::lock_guard<std::mutex> lock(mStreamMutex);
        if (mStopping.load(std::memory_order_acquire)) return false;
        if (deviceId == mDeviceId && mStream != nullptr) return true;
        mDeviceId = deviceId;
        closeStreamLocked();
        return openAndStartLocked(deviceId);
    }

    int32_t writeBytes(const int16_t* data, int32_t frameCount) noexcept {
        if (mStopping.load(std::memory_order_acquire) || frameCount <= 0) return 0;
        const uint32_t written = mRing.write(data, static_cast<uint32_t>(frameCount));
        if (!mPrimed.load(std::memory_order_relaxed)) {
            mPrimed.store(true, std::memory_order_release);
        }
        return static_cast<int32_t>(written);
    }

    int64_t getFramesRead() const noexcept {
        return mFramesRead.load(std::memory_order_acquire);
    }

    int32_t getQueuedFrames() const noexcept {
        return static_cast<int32_t>(mRing.queuedFrames());
    }

    int32_t getXRunCount() const noexcept {
        return mSoftUnderruns.load(std::memory_order_acquire);
    }

    bool isMmap() const noexcept {
        return mIsMmap.load(std::memory_order_acquire);
    }

    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* /*stream*/,
        void* audioData,
        int32_t numFrames
    ) override {
        const int64_t startNs = nowNs();
        auto* out = static_cast<int16_t*>(audioData);

        if (!mAdpfAttempted.load(std::memory_order_relaxed)) {
            mAdpfAttempted.store(true, std::memory_order_relaxed);
            initAdpfForCurrentThread(numFrames);
        }

        const uint32_t read = mRing.read(out, static_cast<uint32_t>(numFrames));
        if (read > 0) {
            mFramesRead.fetch_add(read, std::memory_order_release);
        }
        if (read < static_cast<uint32_t>(numFrames) && mPrimed.load(std::memory_order_relaxed) && read > 0) {
            mSoftUnderruns.fetch_add(1, std::memory_order_relaxed);
        }

        if (mAdpfSession != nullptr) {
            APerformanceHint_reportActualWorkDuration(mAdpfSession, nowNs() - startNs);
        }
        return oboe::DataCallbackResult::Continue;
    }

    void onErrorAfterClose(oboe::AudioStream* /*stream*/, oboe::Result error) override {
        if (mStopping.load(std::memory_order_acquire)) return;
        LOGW("Oboe stream disconnected (%s); attempting reopen", oboe::convertToText(error));
        std::lock_guard<std::mutex> lock(mStreamMutex);
        if (mStopping.load(std::memory_order_acquire)) return;
        mStream.reset();
        openAndStartLocked(mDeviceId);
    }

private:
    bool openAndStartLocked(int32_t deviceId) {
        oboe::AudioStreamBuilder builder;
        builder.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Exclusive)
            ->setFormat(oboe::AudioFormat::I16)
            ->setSampleRate(mSampleRate)
            ->setChannelCount(mChannels)
            ->setUsage(mIsVoice ? oboe::Usage::VoiceCommunication : oboe::Usage::Media)
            ->setContentType(mIsVoice ? oboe::ContentType::Speech : oboe::ContentType::Music)
            ->setAllowedCapturePolicy(oboe::AllowedCapturePolicy::None)
            ->setDataCallback(this)
            ->setErrorCallback(this);

        if (deviceId > 0) {
            builder.setDeviceId(deviceId);
        }

        std::shared_ptr<oboe::AudioStream> stream;
        oboe::Result res = builder.openStream(stream);
        if (res != oboe::Result::OK || !stream) {
            LOGW("Oboe openStream failed: %s", oboe::convertToText(res));
            return false;
        }

        // Keep AAudio buffer tight (~2 bursts for low latency while avoiding glitches)
        const int32_t burst = stream->getFramesPerBurst();
        if (burst > 0) {
            stream->setBufferSizeInFrames(std::min(burst * 2, stream->getBufferCapacityInFrames()));
        }

        const bool mmap = (stream->getAudioApi() == oboe::AudioApi::AAudio) &&
                          (stream->getSharingMode() == oboe::SharingMode::Exclusive);
        mIsMmap.store(mmap, std::memory_order_release);

        res = stream->requestStart();
        if (res != oboe::Result::OK) {
            LOGW("Oboe requestStart failed: %s", oboe::convertToText(res));
            stream->close();
            return false;
        }

        mStream = std::move(stream);
        LOGI("Oboe started: api=%s sharing=%s sr=%d ch=%d burst=%d mmap=%d",
             oboe::convertToText(mStream->getAudioApi()),
             oboe::convertToText(mStream->getSharingMode()),
             mStream->getSampleRate(),
             mStream->getChannelCount(),
             burst,
             mmap ? 1 : 0);
        return true;
    }

    void closeStreamLocked() {
        if (mStream) {
            try {
                mStream->requestStop();
                mStream->close();
            } catch (...) {}
            mStream.reset();
        }
        closeAdpfSession();
        mAdpfAttempted.store(false, std::memory_order_relaxed);
    }

    void initAdpfForCurrentThread(int32_t numFrames) {
        APerformanceHintManager* mgr = APerformanceHint_getManager();
        if (mgr == nullptr || mSampleRate <= 0 || numFrames <= 0) return;
        const int32_t tid = static_cast<int32_t>(gettid());
        const int64_t targetNs = (static_cast<int64_t>(numFrames) * 1'000'000'000LL) / mSampleRate;
        if (targetNs <= 0) return;
        APerformanceHintSession* session = APerformanceHint_createSession(mgr, &tid, 1, targetNs);
        if (session != nullptr) {
            mAdpfSession = session;
        }
    }

    void closeAdpfSession() {
        if (mAdpfSession != nullptr) {
            APerformanceHint_closeSession(mAdpfSession);
            mAdpfSession = nullptr;
        }
    }

    const int32_t mSampleRate;
    const int32_t mChannels;
    const bool mIsVoice;
    int32_t mDeviceId;

    SpscFrameRing mRing;
    std::mutex mStreamMutex;
    std::shared_ptr<oboe::AudioStream> mStream;

    std::atomic<bool> mStopping{false};
    std::atomic<bool> mPrimed{false};
    std::atomic<bool> mIsMmap{false};
    std::atomic<int64_t> mFramesRead{0};
    std::atomic<int32_t> mSoftUnderruns{0};

    std::atomic<bool> mAdpfAttempted{false};
    APerformanceHintSession* mAdpfSession{nullptr};
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_tylerhats_proxitap_audio_OboeAudioPlayer_nativeStart(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jint sampleRate,
    jint channels,
    jboolean isVoice,
    jint deviceId
) {
    if (sampleRate <= 0 || (channels != 1 && channels != 2)) return 0L;
    auto* engine = new OboePlayerEngine(sampleRate, channels, isVoice, deviceId);
    if (!engine->start()) {
        delete engine;
        return 0L;
    }
    return reinterpret_cast<jlong>(engine);
}

JNIEXPORT jint JNICALL
Java_com_tylerhats_proxitap_audio_OboeAudioPlayer_nativeWrite(
    JNIEnv* env,
    jobject /*thiz*/,
    jlong handle,
    jbyteArray pcmBytes,
    jint offset,
    jint lengthBytes,
    jint channels
) {
    if (handle == 0L || pcmBytes == nullptr || lengthBytes <= 0 || channels <= 0) return 0;
    const int bytesPerFrame = channels * 2;
    const int frames = lengthBytes / bytesPerFrame;
    if (frames <= 0) return 0;
    if (offset < 0 || offset + frames * bytesPerFrame > env->GetArrayLength(pcmBytes)) return 0;

    auto* engine = reinterpret_cast<OboePlayerEngine*>(handle);
    int16_t stackBuf[1920 * 2];
    std::vector<int16_t> heapBuf;
    int16_t* ptr = stackBuf;
    const int totalSamples = frames * channels;
    if (totalSamples > static_cast<int>(sizeof(stackBuf) / sizeof(stackBuf[0]))) {
        heapBuf.resize(totalSamples);
        ptr = heapBuf.data();
    }

    env->GetByteArrayRegion(pcmBytes, offset, frames * bytesPerFrame, reinterpret_cast<jbyte*>(ptr));
    if (env->ExceptionCheck()) return 0;
    return engine->writeBytes(ptr, frames);
}

JNIEXPORT jboolean JNICALL
Java_com_tylerhats_proxitap_audio_OboeAudioPlayer_nativeSetDeviceId(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle,
    jint deviceId
) {
    if (handle == 0L) return JNI_FALSE;
    return reinterpret_cast<OboePlayerEngine*>(handle)->setDeviceId(deviceId) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_tylerhats_proxitap_audio_OboeAudioPlayer_nativeGetFramesRead(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    if (handle == 0L) return 0L;
    return reinterpret_cast<OboePlayerEngine*>(handle)->getFramesRead();
}

JNIEXPORT jint JNICALL
Java_com_tylerhats_proxitap_audio_OboeAudioPlayer_nativeGetQueuedFrames(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    if (handle == 0L) return 0;
    return reinterpret_cast<OboePlayerEngine*>(handle)->getQueuedFrames();
}

JNIEXPORT jint JNICALL
Java_com_tylerhats_proxitap_audio_OboeAudioPlayer_nativeGetXRunCount(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    if (handle == 0L) return 0;
    return reinterpret_cast<OboePlayerEngine*>(handle)->getXRunCount();
}

JNIEXPORT jboolean JNICALL
Java_com_tylerhats_proxitap_audio_OboeAudioPlayer_nativeIsMmap(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    if (handle == 0L) return JNI_FALSE;
    return reinterpret_cast<OboePlayerEngine*>(handle)->isMmap() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_tylerhats_proxitap_audio_OboeAudioPlayer_nativeStop(
    JNIEnv* /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    if (handle == 0L) return;
    auto* engine = reinterpret_cast<OboePlayerEngine*>(handle);
    engine->stop();
    delete engine;
}

} // extern "C"
