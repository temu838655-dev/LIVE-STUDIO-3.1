#include <jni.h>
#include <oboe/Oboe.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>

namespace {

constexpr int32_t kSampleRate = 48000;
constexpr int32_t kOutputChannels = 2;
constexpr uint64_t kRingCapacity = 1u << 15;
static_assert(std::atomic<uint32_t>::is_always_lock_free,
              "Audio ring indices must be lock-free on supported ABIs");

template <uint64_t Capacity>
class FloatRingBuffer {
    static_assert((Capacity & (Capacity - 1)) == 0, "Capacity must be a power of two");

public:
    uint64_t write(const float* source, uint64_t count) noexcept {
        const uint32_t writeIndex = writeIndex_.load(std::memory_order_relaxed);
        const uint32_t readIndex = readIndex_.load(std::memory_order_acquire);
        const uint64_t available = Capacity - (writeIndex - readIndex);
        const uint64_t accepted = std::min(count, available);

        for (uint64_t i = 0; i < accepted; ++i) {
            samples_[(writeIndex + i) & (Capacity - 1)] = source[i];
        }
        writeIndex_.store(writeIndex + static_cast<uint32_t>(accepted), std::memory_order_release);
        return accepted;
    }

    uint64_t read(float* destination, uint64_t count) noexcept {
        const uint32_t readIndex = readIndex_.load(std::memory_order_relaxed);
        const uint32_t writeIndex = writeIndex_.load(std::memory_order_acquire);
        const uint64_t available = writeIndex - readIndex;
        const uint64_t copied = std::min(count, available);

        for (uint64_t i = 0; i < copied; ++i) {
            destination[i] = samples_[(readIndex + i) & (Capacity - 1)];
        }
        readIndex_.store(readIndex + static_cast<uint32_t>(copied), std::memory_order_release);

        for (uint64_t i = copied; i < count; ++i) {
            destination[i] = 0.0f;
        }
        return copied;
    }

    void reset() noexcept {
        readIndex_.store(0, std::memory_order_relaxed);
        writeIndex_.store(0, std::memory_order_relaxed);
    }

private:
    alignas(64) std::array<float, Capacity> samples_{};
    alignas(64) std::atomic<uint32_t> writeIndex_{0};
    alignas(64) std::atomic<uint32_t> readIndex_{0};
};

class StudioMixer;

class MicrophoneInputCallback final : public oboe::AudioStreamDataCallback {
public:
    explicit MicrophoneInputCallback(StudioMixer* mixer) : mixer_(mixer) {}
    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* stream,
        void* audioData,
        int32_t numFrames
    ) override;

private:
    StudioMixer* mixer_;
};

class StudioMixer final : public oboe::AudioStreamDataCallback {
public:
    StudioMixer() : inputCallback_(this) {}

    oboe::Result start() {
        std::lock_guard<std::mutex> lock(controlMutex_);
        if (started_) return oboe::Result::OK;

        microphoneRing_.reset();
        playbackRing_.reset();

        oboe::AudioStreamBuilder inputBuilder;
        inputBuilder.setDirection(oboe::Direction::Input)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(1)
            ->setSampleRate(kSampleRate)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setDataCallback(&inputCallback_);

        oboe::Result result = inputBuilder.openStream(inputStream_);
        if (result != oboe::Result::OK) {
            inputStream_.reset();
            return result;
        }

        oboe::AudioStreamBuilder outputBuilder;
        outputBuilder.setDirection(oboe::Direction::Output)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(kOutputChannels)
            ->setSampleRate(kSampleRate)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setDataCallback(this);

        result = outputBuilder.openStream(outputStream_);
        if (result != oboe::Result::OK) {
            closeStreamsLocked();
            return result;
        }

        result = inputStream_->requestStart();
        if (result != oboe::Result::OK) {
            closeStreamsLocked();
            return result;
        }

        result = outputStream_->requestStart();
        if (result != oboe::Result::OK) {
            closeStreamsLocked();
            return result;
        }

        started_ = true;
        return oboe::Result::OK;
    }

    void stop() {
        std::lock_guard<std::mutex> lock(controlMutex_);
        closeStreamsLocked();
        microphoneRing_.reset();
        playbackRing_.reset();
    }

    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* /*stream*/,
        void* audioData,
        int32_t numFrames
    ) override {
        auto* output = static_cast<float*>(audioData);
        if (output == nullptr || numFrames <= 0) {
            return oboe::DataCallbackResult::Stop;
        }

        constexpr uint64_t kMaxCallbackFrames = 4096;
        const float micGain = microphoneGainMilli_.load(std::memory_order_relaxed) * 0.001f;
        const float musicGain = musicGainMilli_.load(std::memory_order_relaxed) * 0.001f;
        uint64_t processed = 0;
        const uint64_t totalFrames = static_cast<uint64_t>(numFrames);

        while (processed < totalFrames) {
            const uint64_t frames = std::min(kMaxCallbackFrames, totalFrames - processed);
            microphoneRing_.read(microphoneScratch_.data(), frames);
            playbackRing_.read(playbackScratch_.data(), frames * kOutputChannels);

            for (uint64_t frame = 0; frame < frames; ++frame) {
                const float mic = microphoneScratch_[frame] * micGain;
                const uint64_t stereoIndex = frame * kOutputChannels;
                const uint64_t outputIndex = (processed + frame) * kOutputChannels;
                output[outputIndex] = std::clamp(
                    mic + playbackScratch_[stereoIndex] * musicGain, -1.0f, 1.0f
                );
                output[outputIndex + 1] = std::clamp(
                    mic + playbackScratch_[stereoIndex + 1] * musicGain, -1.0f, 1.0f
                );
            }
            processed += frames;
        }
        return oboe::DataCallbackResult::Continue;
    }

    void pushMicrophone(const float* samples, uint64_t frames) noexcept {
        microphoneRing_.write(samples, frames);
    }

    uint64_t pushPlayback(const float* samples, uint64_t sampleCount) noexcept {
        return playbackRing_.write(samples, sampleCount);
    }

    void setGains(float microphone, float music) noexcept {
        microphoneGainMilli_.store(
            static_cast<int32_t>(std::clamp(microphone, 0.0f, 2.0f) * 1000.0f),
            std::memory_order_relaxed
        );
        musicGainMilli_.store(
            static_cast<int32_t>(std::clamp(music, 0.0f, 2.0f) * 1000.0f),
            std::memory_order_relaxed
        );
    }

private:
    void closeStreamsLocked() {
        started_ = false;
        if (outputStream_) {
            outputStream_->requestStop();
            outputStream_->close();
            outputStream_.reset();
        }
        if (inputStream_) {
            inputStream_->requestStop();
            inputStream_->close();
            inputStream_.reset();
        }
    }

    std::mutex controlMutex_;
    bool started_ = false;
    std::shared_ptr<oboe::AudioStream> inputStream_;
    std::shared_ptr<oboe::AudioStream> outputStream_;
    MicrophoneInputCallback inputCallback_;
    FloatRingBuffer<kRingCapacity> microphoneRing_;
    FloatRingBuffer<kRingCapacity> playbackRing_;
    std::array<float, 4096> microphoneScratch_{};
    std::array<float, 8192> playbackScratch_{};
    // Integer atomics are guaranteed lock-free on the supported 32-bit and
    // 64-bit Android ABIs; gain resolution remains 0.001x.
    std::atomic<int32_t> microphoneGainMilli_{1000};
    std::atomic<int32_t> musicGainMilli_{1000};

    friend class MicrophoneInputCallback;
};

oboe::DataCallbackResult MicrophoneInputCallback::onAudioReady(
    oboe::AudioStream* /*stream*/,
    void* audioData,
    int32_t numFrames
) {
    if (audioData == nullptr || numFrames <= 0) {
        return oboe::DataCallbackResult::Stop;
    }
    mixer_->pushMicrophone(static_cast<const float*>(audioData),
                           static_cast<uint64_t>(numFrames));
    return oboe::DataCallbackResult::Continue;
}

StudioMixer* fromHandle(jlong handle) {
    return reinterpret_cast<StudioMixer*>(static_cast<intptr_t>(handle));
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_huydayy_livestudio_audio_OboeMixerEngine_nativeCreate(
    JNIEnv* /*env*/, jobject /*thiz*/
) {
    return static_cast<jlong>(reinterpret_cast<intptr_t>(new StudioMixer()));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_huydayy_livestudio_audio_OboeMixerEngine_nativeStart(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle
) {
    StudioMixer* mixer = fromHandle(handle);
    return mixer == nullptr ? static_cast<jint>(-1)
                            : static_cast<jint>(mixer->start());
}

extern "C" JNIEXPORT void JNICALL
Java_com_huydayy_livestudio_audio_OboeMixerEngine_nativeStop(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle
) {
    if (StudioMixer* mixer = fromHandle(handle)) mixer->stop();
}

extern "C" JNIEXPORT void JNICALL
Java_com_huydayy_livestudio_audio_OboeMixerEngine_nativeSetGains(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle,
    jfloat microphoneGain, jfloat musicGain
) {
    if (StudioMixer* mixer = fromHandle(handle)) {
        mixer->setGains(microphoneGain, musicGain);
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_huydayy_livestudio_audio_OboeMixerEngine_nativePushPlaybackPcm16(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jshortArray pcm, jint sampleCount
) {
    StudioMixer* mixer = fromHandle(handle);
    if (mixer == nullptr || pcm == nullptr || sampleCount <= 0) return 0;

    const jsize length = env->GetArrayLength(pcm);
    const jsize count = std::min(static_cast<jsize>(sampleCount), length);
    auto* samples = static_cast<jshort*>(env->GetPrimitiveArrayCritical(pcm, nullptr));
    if (samples == nullptr) return 0;

    // Playback capture arrives as interleaved stereo PCM16.
    // Conversion and ring writes run on the capture worker, never the Oboe callback.
    constexpr float kPcmScale = 1.0f / 32768.0f;
    std::array<float, 2048> converted{};
    jint accepted = 0;
    for (jsize offset = 0; offset < count; ) {
        const jsize chunk = std::min<jsize>(
            static_cast<jsize>(converted.size()), count - offset
        );
        for (jsize i = 0; i < chunk; ++i) {
            converted[static_cast<size_t>(i)] =
                static_cast<float>(samples[offset + i]) * kPcmScale;
        }
        accepted += static_cast<jint>(
            mixer->pushPlayback(converted.data(), static_cast<uint64_t>(chunk))
        );
        offset += chunk;
    }

    env->ReleasePrimitiveArrayCritical(pcm, samples, JNI_ABORT);
    return accepted;
}

extern "C" JNIEXPORT void JNICALL
Java_com_huydayy_livestudio_audio_OboeMixerEngine_nativeDestroy(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle
) {
    if (StudioMixer* mixer = fromHandle(handle)) {
        mixer->stop();
        delete mixer;
    }
}
