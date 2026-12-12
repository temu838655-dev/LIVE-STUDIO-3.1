#include <jni.h>
#include <oboe/Oboe.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cmath>
#include <memory>
#include <mutex>
#include <thread>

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
        uint32_t expectedReadIndex = readIndex;
        readIndex_.compare_exchange_strong(
            expectedReadIndex,
            readIndex + static_cast<uint32_t>(copied),
            std::memory_order_release,
            std::memory_order_relaxed
        );

        for (uint64_t i = copied; i < count; ++i) {
            destination[i] = 0.0f;
        }
        return copied;
    }

    void discardQueued() noexcept {
        const uint32_t currentWriteIndex = writeIndex_.load(std::memory_order_acquire);
        readIndex_.store(currentWriteIndex, std::memory_order_release);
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
        recordingRing_.reset();
        resetDspState();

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
        setRecordingEnabled(false);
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
        const float targetPitchRatio = pitchRatioMicro_.load(std::memory_order_relaxed) * 0.000001f;
        if (resetPitchRequested_.exchange(0, std::memory_order_acq_rel) != 0) {
            pitchWriteIndex_ = 0;
            pitchPhase_ = 0.0f;
            smoothedPitchRatio_ = 1.0f;
            pitchWarmupRemaining_ = 4096;
        }
        const bool dspEnabled = dspEnabled_.load(std::memory_order_acquire) != 0;
        const float lowGain = dspLowGainMilli_.load(std::memory_order_relaxed) * 0.001f;
        const float midGain = dspMidGainMilli_.load(std::memory_order_relaxed) * 0.001f;
        const float highGain = dspHighGainMilli_.load(std::memory_order_relaxed) * 0.001f;
        const float gateThreshold = dspGateThresholdMicro_.load(std::memory_order_relaxed) * 0.000001f;
        const float compressorThreshold = dspCompressorThresholdMicro_.load(std::memory_order_relaxed) * 0.000001f;
        const float compressorRatio = dspCompressorRatioMilli_.load(std::memory_order_relaxed) * 0.001f;
        const float deEsser = dspDeEsserMilli_.load(std::memory_order_relaxed) * 0.001f;
        const float echoMix = dspEchoMixMilli_.load(std::memory_order_relaxed) * 0.001f;
        const float reverbMix = dspReverbMixMilli_.load(std::memory_order_relaxed) * 0.001f;
        const uint32_t echoDelaySamples = static_cast<uint32_t>(
            dspEchoDelaySamples_.load(std::memory_order_relaxed)
        );
        if (dspEnabled && !dspWasEnabled_) resetDspEnvelopeState();
        dspWasEnabled_ = dspEnabled;
        uint64_t processed = 0;
        const uint64_t totalFrames = static_cast<uint64_t>(numFrames);

        while (processed < totalFrames) {
            const uint64_t frames = std::min(kMaxCallbackFrames, totalFrames - processed);
            microphoneRing_.read(microphoneScratch_.data(), frames);
            playbackRing_.read(playbackScratch_.data(), frames * kOutputChannels);

            for (uint64_t frame = 0; frame < frames; ++frame) {
                float micSample = microphoneScratch_[frame];
                if (dspEnabled) {
                    micSample = processMicrophoneSample(
                        micSample, lowGain, midGain, highGain,
                        gateThreshold, compressorThreshold, compressorRatio, deEsser,
                        echoMix, reverbMix, echoDelaySamples
                    );
                }
                const float mic = micSample * micGain;
                const uint64_t stereoIndex = frame * kOutputChannels;
                const uint64_t outputIndex = (processed + frame) * kOutputChannels;
                const auto shifted = processBackingTrackFrame(
                    playbackScratch_[stereoIndex], playbackScratch_[stereoIndex + 1],
                    targetPitchRatio
                );
                const float leftMix = mic + shifted[0] * musicGain;
                const float rightMix = mic + shifted[1] * musicGain;
                // Smooth master ceiling avoids the harsh hard-clipping caused by
                // summing a loud backing track and a hot microphone.
                output[outputIndex] = leftMix / (1.0f + std::fabs(leftMix) * 0.18f);
                output[outputIndex + 1] = rightMix / (1.0f + std::fabs(rightMix) * 0.18f);
            }
            processed += frames;
        }
        if (recordingEnabled_.load(std::memory_order_acquire)) {
            recordingWriters_.fetch_add(1, std::memory_order_acq_rel);
            if (recordingEnabled_.load(std::memory_order_acquire)) {
                const uint64_t requestedSamples = totalFrames * kOutputChannels;
                const uint64_t acceptedSamples = recordingRing_.write(output, requestedSamples);
                if (acceptedSamples < requestedSamples) {
                    recordingDroppedSamples_.fetch_add(
                        static_cast<uint32_t>(requestedSamples - acceptedSamples),
                        std::memory_order_relaxed
                    );
                }
            }
            recordingWriters_.fetch_sub(1, std::memory_order_release);
        }
        return oboe::DataCallbackResult::Continue;
    }

    void setRecordingEnabled(bool enabled) noexcept {
        if (!enabled) {
            recordingEnabled_.store(false, std::memory_order_release);
            // Called on the control/worker thread, never from the audio callback.
            // Wait for an in-flight callback write before the consumer drains the tail.
            while (recordingWriters_.load(std::memory_order_acquire) != 0) {
                std::this_thread::yield();
            }
            return;
        }
        recordingRing_.reset();
        recordingDroppedSamples_.store(0, std::memory_order_relaxed);
        recordingEnabled_.store(true, std::memory_order_release);
    }

    uint64_t readRecordedMaster(float* destination, uint64_t sampleCount) noexcept {
        return recordingRing_.read(destination, sampleCount);
    }

    uint32_t getRecordingDroppedSamples() const noexcept {
        return recordingDroppedSamples_.load(std::memory_order_relaxed);
    }

    void pushMicrophone(const float* samples, uint64_t frames) noexcept {
        microphoneRing_.write(samples, frames);
    }

    uint64_t pushPlayback(const float* samples, uint64_t sampleCount) noexcept {
        return playbackRing_.write(samples, sampleCount);
    }

    void flushPlaybackQueue() noexcept {
        playbackRing_.discardQueued();
        resetPitchRequested_.store(1, std::memory_order_release);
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

    void setPitchSemitones(float semitones) noexcept {
        const float bounded = std::clamp(semitones, -12.0f, 12.0f);
        const float ratio = std::pow(2.0f, bounded / 12.0f);
        pitchRatioMicro_.store(static_cast<int32_t>(ratio * 1'000'000.0f), std::memory_order_relaxed);
    }

    void setDspSettings(
        bool enabled, float lowDb, float midDb, float highDb,
        float gateDb, float compressorDb, float ratio, float deEsser,
        float echoMix, float reverbMix, float echoDelayMs
    ) noexcept {
        const auto gainMilli = [](float db) {
            return static_cast<int32_t>(std::pow(10.0f, std::clamp(db, -18.0f, 12.0f) / 20.0f) * 1000.0f);
        };
        const auto thresholdMicro = [](float db) {
            return static_cast<int32_t>(std::pow(10.0f, std::clamp(db, -90.0f, -3.0f) / 20.0f) * 1000000.0f);
        };
        dspLowGainMilli_.store(gainMilli(lowDb), std::memory_order_relaxed);
        dspMidGainMilli_.store(gainMilli(midDb), std::memory_order_relaxed);
        dspHighGainMilli_.store(gainMilli(highDb), std::memory_order_relaxed);
        dspGateThresholdMicro_.store(thresholdMicro(std::clamp(gateDb, -90.0f, -10.0f)), std::memory_order_relaxed);
        dspCompressorThresholdMicro_.store(thresholdMicro(std::clamp(compressorDb, -36.0f, -3.0f)), std::memory_order_relaxed);
        dspCompressorRatioMilli_.store(static_cast<int32_t>(std::clamp(ratio, 1.0f, 12.0f) * 1000.0f), std::memory_order_relaxed);
        dspDeEsserMilli_.store(static_cast<int32_t>(std::clamp(deEsser, 0.0f, 1.0f) * 1000.0f), std::memory_order_relaxed);
        dspEchoMixMilli_.store(static_cast<int32_t>(std::clamp(echoMix, 0.0f, 0.65f) * 1000.0f), std::memory_order_relaxed);
        dspReverbMixMilli_.store(static_cast<int32_t>(std::clamp(reverbMix, 0.0f, 0.65f) * 1000.0f), std::memory_order_relaxed);
        const float boundedEchoMs = std::clamp(echoDelayMs, 80.0f, 600.0f);
        dspEchoDelaySamples_.store(static_cast<int32_t>(boundedEchoMs * 48.0f), std::memory_order_relaxed);
        dspEnabled_.store(enabled ? 1 : 0, std::memory_order_release);
    }

private:
    // Dual-head granular pitch shifter for the backing track only. Two Hann-crossfaded
    // delay taps move at a ratio derived from semitones; the source tempo is preserved.
    // All storage is fixed-size and the state is owned by the Oboe output callback.
    std::array<float, 8192> pitchDelayLeft_{};
    std::array<float, 8192> pitchDelayRight_{};
    uint32_t pitchWriteIndex_ = 0;
    float pitchPhase_ = 0.0f;
    float smoothedPitchRatio_ = 1.0f;
    uint32_t pitchWarmupRemaining_ = 0;
    std::atomic<int32_t> resetPitchRequested_{0};

    float readPitchTap(const std::array<float, 8192>& buffer, float delay) const noexcept {
        const float readPosition = static_cast<float>(pitchWriteIndex_) - delay;
        const float wrapped = readPosition < 0.0f ? readPosition + 8192.0f : readPosition;
        const uint32_t indexA = static_cast<uint32_t>(wrapped) & 8191u;
        const uint32_t indexB = (indexA + 1u) & 8191u;
        const float fraction = wrapped - std::floor(wrapped);
        return buffer[indexA] + (buffer[indexB] - buffer[indexA]) * fraction;
    }

    std::array<float, 2> processBackingTrackFrame(
        float left, float right, float targetRatio
    ) noexcept {
        constexpr float kDepth = 2048.0f;
        constexpr float kMaximumDelay = 4096.0f;
        constexpr float kMinimumDelay = 64.0f;
        pitchDelayLeft_[pitchWriteIndex_] = left;
        pitchDelayRight_[pitchWriteIndex_] = right;
        if (pitchWarmupRemaining_ > 0) {
            --pitchWarmupRemaining_;
            pitchWriteIndex_ = (pitchWriteIndex_ + 1u) & 8191u;
            return {left, right};
        }
        smoothedPitchRatio_ += 0.0015f * (targetRatio - smoothedPitchRatio_);
        if (std::fabs(smoothedPitchRatio_ - 1.0f) < 0.0005f &&
            std::fabs(targetRatio - 1.0f) < 0.0005f) {
            pitchWriteIndex_ = (pitchWriteIndex_ + 1u) & 8191u;
            return {left, right};
        }
        pitchPhase_ += (smoothedPitchRatio_ - 1.0f) / kDepth;
        pitchPhase_ -= std::floor(pitchPhase_);
        float phaseB = pitchPhase_ + 0.5f;
        phaseB -= std::floor(phaseB);
        const float delayA = std::clamp(kMaximumDelay - pitchPhase_ * kDepth,
                                        kMinimumDelay, kMaximumDelay);
        const float delayB = std::clamp(kMaximumDelay - phaseB * kDepth,
                                        kMinimumDelay, kMaximumDelay);
        const float weightA = 0.5f - 0.5f * std::cos(6.28318530718f * pitchPhase_);
        const float weightB = 1.0f - weightA;
        const float outLeft = readPitchTap(pitchDelayLeft_, delayA) * weightA +
                              readPitchTap(pitchDelayLeft_, delayB) * weightB;
        const float outRight = readPitchTap(pitchDelayRight_, delayA) * weightA +
                               readPitchTap(pitchDelayRight_, delayB) * weightB;
        pitchWriteIndex_ = (pitchWriteIndex_ + 1u) & 8191u;
        return {outLeft, outRight};
    }

    void resetDspState() noexcept {
        resetDspEnvelopeState();
        echoDelay_.fill(0.0f);
        reverbDelayA_.fill(0.0f);
        reverbDelayB_.fill(0.0f);
        reverbDelayC_.fill(0.0f);
        echoWriteIndex_ = 0;
        reverbWriteIndex_ = 0;
    }

    void resetDspEnvelopeState() noexcept {
        lowState_ = 0.0f;
        lowMidState_ = 0.0f;
        detector_ = 0.0f;
        sibilanceDetector_ = 0.0f;
        gateGain_ = 1.0f;
        compressorGain_ = 1.0f;
    }

    float processMicrophoneSample(
        float input, float lowGain, float midGain, float highGain,
        float gateThreshold, float compressorThreshold, float ratio, float deEsser,
        float echoMix, float reverbMix, uint32_t echoDelaySamples
    ) noexcept {
        constexpr float lowAlpha = 0.0233f;
        constexpr float midAlpha = 0.3672f;
        constexpr float detectorAttack = 0.00208f;
        constexpr float detectorRelease = 0.000208f;
        constexpr float gateAttack = 0.00416f;
        constexpr float gateRelease = 0.000260f;
        constexpr float sibilanceAttack = 0.00692f;
        constexpr float sibilanceRelease = 0.000347f;

        lowState_ += lowAlpha * (input - lowState_);
        lowMidState_ += midAlpha * (input - lowMidState_);
        const float low = lowState_;
        const float high = input - lowMidState_;
        const float mid = input - low - high;
        float sample = low * lowGain + mid * midGain + high * highGain;

        const float magnitude = std::fabs(sample);
        const float detectorCoefficient = magnitude > detector_ ? detectorAttack : detectorRelease;
        detector_ += detectorCoefficient * (magnitude - detector_);
        const float gateTarget = detector_ >= gateThreshold ? 1.0f : 0.12f;
        const float gateCoefficient = gateTarget > gateGain_ ? gateAttack : gateRelease;
        gateGain_ += gateCoefficient * (gateTarget - gateGain_);
        sample *= gateGain_;

        const float level = std::fabs(sample);
        float targetGain = 1.0f;
        if (level > compressorThreshold && ratio > 1.0f) {
            const float compressed = compressorThreshold + (level - compressorThreshold) / ratio;
            targetGain = std::clamp(compressed / level, 0.08f, 1.0f);
        }
        const float compressorCoefficient = targetGain < compressorGain_ ? detectorAttack : detectorRelease;
        compressorGain_ += compressorCoefficient * (targetGain - compressorGain_);
        sample *= compressorGain_;

        const float highMagnitude = std::fabs(high);
        const float sibilanceCoefficient = highMagnitude > sibilanceDetector_ ? sibilanceAttack : sibilanceRelease;
        sibilanceDetector_ += sibilanceCoefficient * (highMagnitude - sibilanceDetector_);
        if (deEsser > 0.0f && sibilanceDetector_ > 0.08f) {
            const float reduction = std::clamp((sibilanceDetector_ - 0.08f) * 1.8f, 0.0f, 0.65f) * deEsser;
            sample -= high * reduction;
        }
        // Echo uses a fixed 600 ms circular buffer with a bounded feedback path.
        constexpr uint32_t kEchoCapacity = 28'800;
        constexpr float kEchoFeedback = 0.32f;
        const uint32_t safeDelay = std::clamp(echoDelaySamples, 3'840u, kEchoCapacity);
        const uint32_t echoReadIndex =
            (echoWriteIndex_ + kEchoCapacity - safeDelay) % kEchoCapacity;
        const float delayed = echoDelay_[echoReadIndex];
        echoDelay_[echoWriteIndex_] = sample + delayed * kEchoFeedback;
        echoWriteIndex_ = (echoWriteIndex_ + 1u) % kEchoCapacity;

        // Three short feedback comb lines create a restrained room-like tail.
        const float roomA = reverbDelayA_[reverbWriteIndex_ % kReverbDelayA];
        const float roomB = reverbDelayB_[reverbWriteIndex_ % kReverbDelayB];
        const float roomC = reverbDelayC_[reverbWriteIndex_ % kReverbDelayC];
        reverbDelayA_[reverbWriteIndex_ % kReverbDelayA] = sample + roomA * 0.68f;
        reverbDelayB_[reverbWriteIndex_ % kReverbDelayB] = sample + roomB * 0.61f;
        reverbDelayC_[reverbWriteIndex_ % kReverbDelayC] = sample + roomC * 0.56f;
        ++reverbWriteIndex_;

        const float wet = sample + delayed * echoMix +
            ((roomA + roomB + roomC) / 3.0f) * reverbMix;
        return std::clamp(wet / (1.0f + std::fabs(wet) * 0.18f), -1.0f, 1.0f);
    }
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
    // Callback is the sole producer; the dedicated Kotlin writer thread is the consumer.
    // About 2.7 seconds of stereo float audio absorb short storage scheduling stalls.
    FloatRingBuffer<1u << 18> recordingRing_;
    std::atomic<int32_t> recordingEnabled_{0};
    std::atomic<int32_t> recordingWriters_{0};
    std::atomic<uint32_t> recordingDroppedSamples_{0};
    std::array<float, 4096> microphoneScratch_{};
    std::array<float, 8192> playbackScratch_{};
    // Integer atomics are guaranteed lock-free on the supported 32-bit and
    // 64-bit Android ABIs; gain resolution remains 0.001x.
    std::atomic<int32_t> microphoneGainMilli_{1000};
    std::atomic<int32_t> musicGainMilli_{1000};
    std::atomic<int32_t> pitchRatioMicro_{1'000'000};
    std::atomic<int32_t> dspEnabled_{0};
    std::atomic<int32_t> dspLowGainMilli_{1000};
    std::atomic<int32_t> dspMidGainMilli_{1000};
    std::atomic<int32_t> dspHighGainMilli_{1000};
    std::atomic<int32_t> dspGateThresholdMicro_{1000};
    std::atomic<int32_t> dspCompressorThresholdMicro_{12589};
    std::atomic<int32_t> dspCompressorRatioMilli_{2000};
    std::atomic<int32_t> dspDeEsserMilli_{0};
    std::atomic<int32_t> dspEchoMixMilli_{0};
    std::atomic<int32_t> dspReverbMixMilli_{0};
    std::atomic<int32_t> dspEchoDelaySamples_{11'520};
    // These filter/envelope and delay states are owned exclusively by the output callback.
    static constexpr uint32_t kReverbDelayA = 4096;
    static constexpr uint32_t kReverbDelayB = 6144;
    static constexpr uint32_t kReverbDelayC = 8192;
    std::array<float, 28'800> echoDelay_{};
    std::array<float, kReverbDelayA> reverbDelayA_{};
    std::array<float, kReverbDelayB> reverbDelayB_{};
    std::array<float, kReverbDelayC> reverbDelayC_{};
    uint32_t echoWriteIndex_ = 0;
    uint32_t reverbWriteIndex_ = 0;
    float lowState_ = 0.0f;
    float lowMidState_ = 0.0f;
    float detector_ = 0.0f;
    float sibilanceDetector_ = 0.0f;
    float gateGain_ = 1.0f;
    float compressorGain_ = 1.0f;
    bool dspWasEnabled_ = false;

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

extern "C" JNIEXPORT void JNICALL
Java_com_huydayy_livestudio_audio_OboeMixerEngine_nativeSetPitchSemitones(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jfloat semitones
) {
    if (StudioMixer* mixer = fromHandle(handle)) mixer->setPitchSemitones(semitones);
}

extern "C" JNIEXPORT void JNICALL
Java_com_huydayy_livestudio_audio_OboeMixerEngine_nativeSetDspSettings(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jboolean enabled,
    jfloat lowDb, jfloat midDb, jfloat highDb, jfloat gateDb,
    jfloat compressorDb, jfloat ratio, jfloat deEsser,
    jfloat echoMix, jfloat reverbMix, jfloat echoDelayMs
) {
    if (StudioMixer* mixer = fromHandle(handle)) {
        mixer->setDspSettings(enabled == JNI_TRUE, lowDb, midDb, highDb,
                               gateDb, compressorDb, ratio, deEsser,
                               echoMix, reverbMix, echoDelayMs);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_huydayy_livestudio_audio_OboeMixerEngine_nativeSetRecordingEnabled(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jboolean enabled
) {
    if (StudioMixer* mixer = fromHandle(handle)) {
        mixer->setRecordingEnabled(enabled == JNI_TRUE);
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_huydayy_livestudio_audio_OboeMixerEngine_nativeGetRecordingDroppedSamples(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle
) {
    StudioMixer* mixer = fromHandle(handle);
    return mixer == nullptr ? 0 : static_cast<jint>(mixer->getRecordingDroppedSamples());
}

extern "C" JNIEXPORT jint JNICALL
Java_com_huydayy_livestudio_audio_OboeMixerEngine_nativeReadRecordedMaster(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray destination, jint maxSamples
) {
    StudioMixer* mixer = fromHandle(handle);
    if (mixer == nullptr || destination == nullptr || maxSamples <= 0) return 0;
    const jsize length = env->GetArrayLength(destination);
    const jsize count = std::min(static_cast<jsize>(maxSamples), length);
    std::array<float, 4096> samples{};
    const uint64_t copied = mixer->readRecordedMaster(
        samples.data(), static_cast<uint64_t>(std::min<jsize>(count, samples.size()))
    );
    if (copied > 0) {
        env->SetFloatArrayRegion(destination, 0, static_cast<jsize>(copied), samples.data());
    }
    return static_cast<jint>(copied);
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
        const jint pushed = static_cast<jint>(
            mixer->pushPlayback(converted.data(), static_cast<uint64_t>(chunk))
        );
        accepted += pushed;
        // The playback ring is bounded. If it accepts only part of this chunk,
        // stop here and let the Kotlin producer retry from the exact accepted
        // sample offset after the consumer has freed more capacity.
        offset += pushed;
        if (pushed < chunk) break;
    }

    env->ReleasePrimitiveArrayCritical(pcm, samples, JNI_ABORT);
    return accepted;
}

extern "C" JNIEXPORT void JNICALL
Java_com_huydayy_livestudio_audio_OboeMixerEngine_nativeFlushPlaybackQueue(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle
) {
    if (StudioMixer* mixer = fromHandle(handle)) {
        mixer->flushPlaybackQueue();
    }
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
