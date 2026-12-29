// SPDX-License-Identifier: AGPL-3.0-or-later

#include <aaudio/AAudio.h>
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <vector>

#include "aura_dsp_native.h"
#include "aura_resampler.h"
#include "aura_time_stretch.h"

#define LOG_TAG "AuraAudioEngine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// Must match androidx.media3.common.C PCM encoding constants
constexpr int kEncPcm8 = 3;
constexpr int kEncPcm16 = 2;
constexpr int kEncPcm16Be = 0x10000000;
constexpr int kEncPcm24 = 21;
constexpr int kEncPcm24Be = 0x50000000;
constexpr int kEncPcm32 = 22;
constexpr int kEncPcm32Be = 0x60000000;
constexpr int kEncPcmFloat = 4;

// Output mode constants matching Kotlin NativeOutputMode ordinals / constants
constexpr int kModeAAudioLowLatency = 0;
constexpr int kModeAAudioPowerSaving = 1;
constexpr int kModeExternalSink = 2;
constexpr int kModeAAudioHiFiMusic = 3;

// Waveform / spectrum constants matching OutputWaveform.kt
constexpr int kWaveformRingSize = 256;
constexpr int kSpectrumBands = 8;
constexpr float kBandCutoffsHz[kSpectrumBands - 1] = {
    7000.0f, 3500.0f, 1760.0f, 880.0f, 440.0f, 220.0f, 110.0f
};

constexpr size_t kRingCapacityFloats = 1u << 18; // 262,144 floats (~1.36s stereo @ 48 kHz)
constexpr size_t kRingMask = kRingCapacityFloats - 1u;

inline float clampFloat(float v, float lo, float hi) {
    if (!std::isfinite(v)) return 0.0f;
    return v < lo ? lo : (v > hi ? hi : v);
}

int bytesPerSampleForEncoding(int encoding) {
    switch (encoding) {
        case kEncPcm8: return 1;
        case kEncPcm16:
        case kEncPcm16Be: return 2;
        case kEncPcm24:
        case kEncPcm24Be: return 3;
        case kEncPcm32:
        case kEncPcm32Be:
        case kEncPcmFloat:
        default: return 4;
    }
}

void decodeToFloat(const uint8_t* src, int bytesLen, int encoding, std::vector<float>& dst) {
    const int bps = bytesPerSampleForEncoding(encoding);
    const int samples = bytesLen / bps;
    dst.resize(static_cast<size_t>(samples));
    for (int i = 0; i < samples; ++i) {
        const uint8_t* p = src + static_cast<size_t>(i) * bps;
        float v = 0.0f;
        switch (encoding) {
            case kEncPcm8:
                v = (static_cast<int>(p[0]) - 128) / 128.0f;
                break;
            case kEncPcm16: {
                const int16_t s = static_cast<int16_t>(p[0] | (p[1] << 8));
                v = static_cast<float>(s) / 32768.0f;
                break;
            }
            case kEncPcm16Be: {
                const int16_t s = static_cast<int16_t>((p[0] << 8) | p[1]);
                v = static_cast<float>(s) / 32768.0f;
                break;
            }
            case kEncPcm24: {
                int32_t s = static_cast<int32_t>(p[0]) | (static_cast<int32_t>(p[1]) << 8) | (static_cast<int32_t>(static_cast<int8_t>(p[2])) << 16);
                v = static_cast<float>(s) / 8388608.0f;
                break;
            }
            case kEncPcm24Be: {
                int32_t s = (static_cast<int32_t>(static_cast<int8_t>(p[0])) << 16) | (static_cast<int32_t>(p[1]) << 8) | static_cast<int32_t>(p[2]);
                v = static_cast<float>(s) / 8388608.0f;
                break;
            }
            case kEncPcm32: {
                int32_t s = 0;
                std::memcpy(&s, p, 4);
                v = static_cast<float>(static_cast<double>(s) / 2147483648.0);
                break;
            }
            case kEncPcm32Be: {
                const int32_t s = (static_cast<int32_t>(p[0]) << 24) |
                                  (static_cast<int32_t>(p[1]) << 16) |
                                  (static_cast<int32_t>(p[2]) << 8) |
                                  static_cast<int32_t>(p[3]);
                v = static_cast<float>(static_cast<double>(s) / 2147483648.0);
                break;
            }
            case kEncPcmFloat:
            default: {
                float f = 0.0f;
                std::memcpy(&f, p, 4);
                v = std::isfinite(f) ? clampFloat(f, -4.0f, 4.0f) : 0.0f;
                break;
            }
        }
        dst[static_cast<size_t>(i)] = v;
    }
}

struct WaveformTap {
    std::atomic<bool> enabled{false};
    std::atomic<float> level{0.0f};
    std::mutex snapMutex;
    std::array<float, kWaveformRingSize> ring{};
    std::array<float, kWaveformRingSize> snapshotPeaks{};
    std::array<float, kSpectrumBands> snapshotSpectrum{};

    int sampleRate = 48000;
    int pos = 0;
    int frames = 0;
    int publishFrames = 0;
    float low = 0.0f;
    float high = 0.0f;
    std::array<float, kSpectrumBands - 1> lpAlphas{};
    std::array<float, kSpectrumBands - 1> lpStates{};
    std::array<double, kSpectrumBands> bandEnergySq{};
    int spectrumFrames = 0;
    double levelEnergySq = 0.0;
    int levelFrames = 0;

    void configure(int sr) {
        sampleRate = std::max(8000, sr);
        for (int i = 0; i < kSpectrumBands - 1; ++i) {
            const double w = 2.0 * 3.14159265358979323846 * kBandCutoffsHz[i] / static_cast<double>(sampleRate);
            lpAlphas[i] = static_cast<float>(std::clamp(1.0 - std::exp(-w), 0.0, 1.0));
        }
        reset();
    }

    void reset() {
        ring.fill(0.0f);
        lpStates.fill(0.0f);
        bandEnergySq.fill(0.0);
        pos = 0;
        frames = 0;
        publishFrames = 0;
        low = 0.0f;
        high = 0.0f;
        spectrumFrames = 0;
        levelEnergySq = 0.0;
        levelFrames = 0;
        level.store(0.0f, std::memory_order_relaxed);
    }

    void offer(const float* pcm, int frameCount, int channels) {
        if (!enabled.load(std::memory_order_relaxed) || frameCount <= 0 || channels <= 0) return;
        const int bucketFrames = std::max(1, sampleRate / 250);
        const int publishInterval = std::max(1, sampleRate / 30);

        for (int f = 0; f < frameCount; ++f) {
            const float* ptr = pcm + f * channels;
            float mono = 0.0f;
            for (int c = 0; c < channels; ++c) {
                const float s = clampFloat(ptr[c], -1.0f, 1.0f);
                if (s < low) low = s;
                if (s > high) high = s;
                mono += s;
            }
            mono /= static_cast<float>(channels);
            levelEnergySq += static_cast<double>(mono) * static_cast<double>(mono);
            ++levelFrames;

            float residual = mono;
            for (int stage = 0; stage < kSpectrumBands - 1; ++stage) {
                const float lp = lpStates[stage] + lpAlphas[stage] * (residual - lpStates[stage]);
                lpStates[stage] = lp;
                const float highBand = residual - lp;
                const int bIdx = kSpectrumBands - 1 - stage;
                bandEnergySq[bIdx] += static_cast<double>(highBand) * static_cast<double>(highBand);
                residual = lp;
            }
            bandEnergySq[0] += static_cast<double>(residual) * static_cast<double>(residual);
            ++spectrumFrames;

            if (++frames >= bucketFrames) {
                ring[pos] = low;
                ring[pos + 1] = high;
                pos = (pos + 2) % kWaveformRingSize;
                frames = 0;
                low = 0.0f;
                high = 0.0f;
            }

            if (++publishFrames >= publishInterval) {
                if (levelFrames > 0) {
                    const float rms = static_cast<float>(std::sqrt(levelEnergySq / static_cast<double>(levelFrames)));
                    level.store(rms, std::memory_order_relaxed);
                    levelEnergySq = 0.0;
                    levelFrames = 0;
                }
                if (snapMutex.try_lock()) {
                    for (int i = 0; i < kWaveformRingSize; ++i) {
                        snapshotPeaks[i] = ring[(pos + i) % kWaveformRingSize];
                    }
                    if (spectrumFrames > 0) {
                        const double invF = 1.0 / static_cast<double>(spectrumFrames);
                        const float logNorm = std::log(19.0f);
                        for (int b = 0; b < kSpectrumBands; ++b) {
                            const float rms = static_cast<float>(std::sqrt(bandEnergySq[b] * invF));
                            const float tilt = 1.0f + b * 0.12f;
                            snapshotSpectrum[b] = std::clamp(std::log(1.0f + rms * tilt * 18.0f) / logNorm, 0.0f, 1.0f);
                        }
                        bandEnergySq.fill(0.0);
                        spectrumFrames = 0;
                    }
                    snapMutex.unlock();
                }
                publishFrames = 0;
            }
        }
    }
};

struct EngineContext {
    std::mutex configMutex;
    std::mutex streamMutex;

    // Ring buffer (SPSC: producer = render thread, consumer = AAudio callback)
    std::vector<float> ring = std::vector<float>(kRingCapacityFloats, 0.0f);
    std::atomic<uint64_t> writeIdx{0};
    std::atomic<uint64_t> readIdx{0};

    // Processing modules (owned by producer thread)
    aura::AuraDspNative dsp;
    aura::AuraResampler resampler;
    aura::AuraTimeStretch stretcher;
    WaveformTap waveform;

    // Scratch buffers (producer thread only)
    std::vector<float> decodeBuf;
    std::vector<float> stretchBuf;
    std::vector<float> resampleBuf;

    // Stream parameters
    int sourceSampleRate = 48000;
    int targetSampleRate = 0;
    int outputSampleRate = 48000;
    int channels = 2;
    int outputMode = kModeAAudioLowLatency;
    int resamplerQuality = 2;
    int audioSessionId = 0;

    // AAudio stream state
    AAudioStream* stream = nullptr;
    std::atomic<bool> streamRunning{false};
    std::atomic<bool> streamDisconnected{false};
    std::atomic<int64_t> framesPlayed{0};
    std::atomic<int32_t> xrunCount{0};
    std::atomic<int32_t> sharingMode{0};
    std::atomic<int32_t> perfMode{0};
    std::atomic<int32_t> isMMap{0};
    std::atomic<int32_t> framesPerBurst{0};
    std::atomic<int32_t> bufferCapacityFrames{0};
    std::atomic<float> latencyMs{0.0f};

    // Playback gain / fade (audio thread)
    std::atomic<float> targetVolume{1.0f};
    float currentVolume = 1.0f;

    // Pending DSP / enhancement config pushed from UI thread
    std::atomic<bool> dspDirty{false};
    aura::DspConfig pendingDsp{};
    std::atomic<bool> enhancementsDirty{false};
    float pendingBalance = 0.0f;
    bool pendingMono = false;
    bool pendingDither = true;
    float pendingReplayGain = 1.0f;
    float pendingOutputGainDb = 0.0f;
    std::atomic<bool> paramsDirty{false};
    float pendingSpeed = 1.0f;
    float pendingPitch = 1.0f;

    static aaudio_data_callback_result_t onAudioData(
        AAudioStream* s,
        void* userData,
        void* audioData,
        int32_t numFrames
    ) {
        auto* ctx = static_cast<EngineContext*>(userData);
        auto* out = static_cast<float*>(audioData);
        const int ch = std::max(1, ctx->channels);
        const size_t neededFloats = static_cast<size_t>(numFrames) * static_cast<size_t>(ch);

        const uint64_t r = ctx->readIdx.load(std::memory_order_relaxed);
        const uint64_t w = ctx->writeIdx.load(std::memory_order_acquire);
        const uint64_t avail = (w >= r) ? (w - r) : 0u;
        const size_t toRead = static_cast<size_t>(std::min<uint64_t>(neededFloats, avail));

        const float targetVol = ctx->targetVolume.load(std::memory_order_relaxed);
        float curVol = ctx->currentVolume;
        const float volStep = (numFrames > 0) ? ((targetVol - curVol) / static_cast<float>(numFrames)) : 0.0f;

        for (size_t i = 0; i < toRead; ++i) {
            const float sample = ctx->ring[(r + i) & kRingMask];
            if ((i % ch) == 0) curVol += volStep;
            out[i] = sample * curVol;
        }
        if (toRead < neededFloats) {
            std::memset(out + toRead, 0, (neededFloats - toRead) * sizeof(float));
            if (ctx->streamRunning.load(std::memory_order_relaxed) && toRead == 0) {
                ctx->xrunCount.fetch_add(1, std::memory_order_relaxed);
            }
        }
        ctx->currentVolume = targetVol;
        ctx->readIdx.store(r + toRead, std::memory_order_release);

        if (toRead > 0) {
            const int64_t framesDelivered = static_cast<int64_t>(toRead / static_cast<size_t>(ch));
            ctx->framesPlayed.fetch_add(framesDelivered, std::memory_order_relaxed);
        }

        // Track hardware presentation latency lazily
        int64_t framePos = 0, timeNs = 0;
        if (AAudioStream_getTimestamp(s, CLOCK_MONOTONIC, &framePos, &timeNs) == AAUDIO_OK) {
            const int64_t writtenFrames = AAudioStream_getFramesWritten(s);
            const int32_t sr = std::max(1, ctx->outputSampleRate);
            if (writtenFrames >= framePos) {
                const float ms = static_cast<float>(writtenFrames - framePos) * 1000.0f / static_cast<float>(sr);
                ctx->latencyMs.store(std::clamp(ms, 0.0f, 1000.0f), std::memory_order_relaxed);
            }
        }
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }

    static void onAudioError(AAudioStream* /*s*/, void* userData, aaudio_result_t error) {
        auto* ctx = static_cast<EngineContext*>(userData);
        LOGW("AAudio stream error: %s (%d)", AAudio_convertResultToText(error), static_cast<int>(error));
        // NEVER close the stream from error callback (deadlocks AAudio). Flag for worker thread.
        if (error == AAUDIO_ERROR_DISCONNECTED) {
            ctx->streamDisconnected.store(true, std::memory_order_release);
        }
    }

    void closeStreamLocked() {
        if (stream != nullptr) {
            AAudioStream_requestStop(stream);
            AAudioStream_close(stream);
            stream = nullptr;
        }
        streamRunning.store(false, std::memory_order_release);
        streamDisconnected.store(false, std::memory_order_release);
    }

    AAudioStream* tryOpenAAudio(int reqRate, int ch, aaudio_sharing_mode_t share, aaudio_performance_mode_t perf) {
        AAudioStreamBuilder* builder = nullptr;
        if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) return nullptr;

        AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
        AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_FLOAT);
        AAudioStreamBuilder_setChannelCount(builder, ch);
        if (reqRate > 0) {
            AAudioStreamBuilder_setSampleRate(builder, reqRate);
        }
        AAudioStreamBuilder_setSharingMode(builder, share);
        AAudioStreamBuilder_setPerformanceMode(builder, perf);
        AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
        AAudioStreamBuilder_setContentType(builder, AAUDIO_CONTENT_TYPE_MUSIC);
        if (audioSessionId > 0) {
            AAudioStreamBuilder_setSessionId(builder, audioSessionId);
        }
        AAudioStreamBuilder_setDataCallback(builder, onAudioData, this);
        AAudioStreamBuilder_setErrorCallback(builder, onAudioError, this);

        AAudioStream* opened = nullptr;
        const aaudio_result_t res = AAudioStreamBuilder_openStream(builder, &opened);
        AAudioStreamBuilder_delete(builder);
        if (res != AAUDIO_OK || !opened) {
            LOGW("openStream failed (rate=%d ch=%d share=%d perf=%d): %s",
                 reqRate, ch, static_cast<int>(share), static_cast<int>(perf), AAudio_convertResultToText(res));
            return nullptr;
        }
        return opened;
    }

    bool openStreamLocked() {
        closeStreamLocked();
        if (outputMode == kModeExternalSink) {
            outputSampleRate = (targetSampleRate > 0) ? targetSampleRate : sourceSampleRate;
            sharingMode.store(0, std::memory_order_relaxed);
            perfMode.store(0, std::memory_order_relaxed);
            isMMap.store(0, std::memory_order_relaxed);
            framesPerBurst.store(0, std::memory_order_relaxed);
            bufferCapacityFrames.store(0, std::memory_order_relaxed);
            return true;
        }

        const int reqRate = (targetSampleRate > 0) ? targetSampleRate : sourceSampleRate;
        AAudioStream* s = nullptr;

        if (outputMode == kModeAAudioHiFiMusic || outputMode == kModeAAudioPowerSaving) {
            // Route through AudioFlinger's DEEP_BUFFER Music output chain (full loudness,
            // Dolby/MiSound/SmartPA boost, and 96/192 kHz Hi-Res support).
            s = tryOpenAAudio(reqRate, channels, AAUDIO_SHARING_MODE_SHARED, AAUDIO_PERFORMANCE_MODE_POWER_SAVING);
            if (!s) s = tryOpenAAudio(reqRate, channels, AAUDIO_SHARING_MODE_SHARED, AAUDIO_PERFORMANCE_MODE_NONE);
            if (!s) s = tryOpenAAudio(0, channels, AAUDIO_SHARING_MODE_SHARED, AAUDIO_PERFORMANCE_MODE_POWER_SAVING);
            if (!s) s = tryOpenAAudio(0, channels, AAUDIO_SHARING_MODE_SHARED, AAUDIO_PERFORMANCE_MODE_NONE);
        } else {
            s = tryOpenAAudio(reqRate, channels, AAUDIO_SHARING_MODE_EXCLUSIVE, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
            if (!s) s = tryOpenAAudio(reqRate, channels, AAUDIO_SHARING_MODE_SHARED, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
            if (!s) s = tryOpenAAudio(0, channels, AAUDIO_SHARING_MODE_SHARED, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
            if (!s) s = tryOpenAAudio(0, channels, AAUDIO_SHARING_MODE_SHARED, AAUDIO_PERFORMANCE_MODE_NONE);
        }

        if (!s) {
            LOGE("All AAudio open attempts failed");
            return false;
        }

        stream = s;
        outputSampleRate = AAudioStream_getSampleRate(s);
        const int32_t burst = AAudioStream_getFramesPerBurst(s);
        const int32_t cap = AAudioStream_getBufferCapacityInFrames(s);
        const int32_t targetBuf = (outputMode == kModeAAudioLowLatency)
            ? (burst * 4)
            : std::max(burst * 4, cap / 2);
        AAudioStream_setBufferSizeInFrames(s, std::clamp(targetBuf, burst * 2, cap));

        sharingMode.store(AAudioStream_getSharingMode(s), std::memory_order_relaxed);
        perfMode.store(AAudioStream_getPerformanceMode(s), std::memory_order_relaxed);
        framesPerBurst.store(burst, std::memory_order_relaxed);
        bufferCapacityFrames.store(AAudioStream_getBufferSizeInFrames(s), std::memory_order_relaxed);

        // Heuristic: API 26+ AAudio exclusive/low-latency typically reports small burst and EXCLUSIVE/MMAP.
        // We check exact burst latency as well as SDK internal MMAP hint safely via performance mode.
        const bool likelyMMap = (AAudioStream_getPerformanceMode(s) == AAUDIO_PERFORMANCE_MODE_LOW_LATENCY) &&
                                (burst > 0 && burst <= 256);
        isMMap.store(likelyMMap ? 1 : 0, std::memory_order_relaxed);

        const float initialLatencyMs = static_cast<float>(AAudioStream_getBufferSizeInFrames(s)) * 1000.0f /
                                       static_cast<float>(std::max(1, outputSampleRate));
        latencyMs.store(initialLatencyMs, std::memory_order_relaxed);

        LOGI("AAudio opened: req=%d out=%d ch=%d share=%d perf=%d burst=%d cap=%d",
             reqRate, outputSampleRate, channels, sharingMode.load(), perfMode.load(), burst, cap);
        return true;
    }

    void syncPendingConfig() {
        if (dspDirty.exchange(false, std::memory_order_acquire)) {
            aura::DspConfig copy;
            {
                std::lock_guard<std::mutex> lock(configMutex);
                copy = pendingDsp;
            }
            dsp.setConfig(copy);
        }
        if (enhancementsDirty.exchange(false, std::memory_order_acquire)) {
            float bal; bool mono; bool dither; float rg; float outGainDb;
            {
                std::lock_guard<std::mutex> lock(configMutex);
                bal = pendingBalance;
                mono = pendingMono;
                dither = pendingDither;
                rg = pendingReplayGain;
                outGainDb = pendingOutputGainDb;
            }
            dsp.setEnhancements(bal, mono, dither, rg, outGainDb);
        }
        if (paramsDirty.exchange(false, std::memory_order_acquire)) {
            float spd, ptc;
            {
                std::lock_guard<std::mutex> lock(configMutex);
                spd = pendingSpeed;
                ptc = pendingPitch;
            }
            stretcher.setParameters(spd, ptc);
        }
    }

    const float* runPipeline(
        const uint8_t* srcBytes,
        int lengthBytes,
        int encoding,
        int srcChannels,
        int srcSampleRate,
        int* outFrames
    ) {
        syncPendingConfig();

        const int safeCh = std::clamp(srcChannels, 1, aura::kMaxDspChannels);
        const int bps = bytesPerSampleForEncoding(encoding);
        const int frameBytes = bps * safeCh;
        const int alignedLen = (lengthBytes / frameBytes) * frameBytes;
        if (alignedLen <= 0) {
            *outFrames = 0;
            return nullptr;
        }

        decodeToFloat(srcBytes, alignedLen, encoding, decodeBuf);
        const int inFrames = static_cast<int>(decodeBuf.size()) / safeCh;
        if (inFrames <= 0) {
            *outFrames = 0;
            return nullptr;
        }

        // Channel match if needed (mono->stereo or drop excess channels > engine channels)
        const int engCh = std::max(1, channels);
        const float* stagePtr = decodeBuf.data();
        if (safeCh != engCh) {
            stretchBuf.resize(static_cast<size_t>(inFrames) * static_cast<size_t>(engCh));
            for (int f = 0; f < inFrames; ++f) {
                for (int c = 0; c < engCh; ++c) {
                    const int srcC = (safeCh == 1) ? 0 : std::min(c, safeCh - 1);
                    stretchBuf[static_cast<size_t>(f) * engCh + c] = decodeBuf[static_cast<size_t>(f) * safeCh + srcC];
                }
            }
            decodeBuf.swap(stretchBuf);
            stagePtr = decodeBuf.data();
        }

        // 1. WSOLA time stretch + pitch (32-bit float)
        int stretchedFrames = inFrames;
        if (!stretcher.isPassThrough()) {
            stretchedFrames = stretcher.process(stagePtr, inFrames, stretchBuf);
            if (stretchedFrames <= 0) {
                *outFrames = 0;
                return nullptr;
            }
            stagePtr = stretchBuf.data();
        }

        // 2. 64-bit internal DSP + Balance + Mono + ReplayGain + Anti-clipping + TPDF Dither
        if (srcSampleRate != dsp.sampleRate()) {
            dsp.updateSampleRate(srcSampleRate);
        }
        float* mutablePtr = const_cast<float*>(stagePtr);
        dsp.processInterleavedFloat(mutablePtr, stretchedFrames, engCh);

        // 3. Polyphase Kaiser-windowed Sinc resampling if rate differs
        const int outSr = std::max(8000, outputSampleRate);
        int finalFrames = stretchedFrames;
        const float* finalPtr = mutablePtr;
        if (srcSampleRate != outSr) {
            resampler.configure(srcSampleRate, outSr, engCh, resamplerQuality);
            const int maxOut = static_cast<int>(std::ceil(static_cast<double>(stretchedFrames) * outSr / std::max(1, srcSampleRate))) + 64;
            resampleBuf.resize(static_cast<size_t>(maxOut) * static_cast<size_t>(engCh));
            finalFrames = resampler.process(mutablePtr, stretchedFrames, resampleBuf.data(), maxOut, nullptr);
            finalPtr = resampleBuf.data();
        }

        // 4. Tap post-DSP/post-resample PCM for waveform/spectrum visualization
        if (finalFrames > 0) {
            waveform.offer(finalPtr, finalFrames, engCh);
        }

        *outFrames = finalFrames;
        return finalPtr;
    }
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeCreate(JNIEnv*, jobject) {
    auto* ctx = new EngineContext();
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    if (handle == 0) return;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    {
        std::lock_guard<std::mutex> lock(ctx->streamMutex);
        ctx->closeStreamLocked();
    }
    delete ctx;
}

JNIEXPORT jboolean JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeConfigure(
    JNIEnv*, jobject, jlong handle,
    jint sourceSampleRate, jint channels, jint targetSampleRate,
    jint outputMode, jint resamplerQuality, jint audioSessionId
) {
    if (handle == 0) return JNI_FALSE;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    std::lock_guard<std::mutex> lock(ctx->streamMutex);

    ctx->sourceSampleRate = std::clamp(static_cast<int>(sourceSampleRate), 8000, 384000);
    ctx->channels = std::clamp(static_cast<int>(channels), 1, aura::kMaxDspChannels);
    ctx->targetSampleRate = (targetSampleRate > 0) ? std::clamp(static_cast<int>(targetSampleRate), 8000, 384000) : 0;
    ctx->outputMode = std::clamp(static_cast<int>(outputMode), 0, 3);
    ctx->resamplerQuality = std::clamp(static_cast<int>(resamplerQuality), 0, 2);
    ctx->audioSessionId = std::max(0, static_cast<int>(audioSessionId));

    const bool ok = ctx->openStreamLocked();
    ctx->dsp.reset(ctx->sourceSampleRate, ctx->channels);
    ctx->stretcher.configure(ctx->sourceSampleRate, ctx->channels);
    ctx->resampler.configure(ctx->sourceSampleRate, ctx->outputSampleRate, ctx->channels, ctx->resamplerQuality);
    ctx->waveform.configure(ctx->outputSampleRate);
    ctx->writeIdx.store(0, std::memory_order_release);
    ctx->readIdx.store(0, std::memory_order_release);
    ctx->framesPlayed.store(0, std::memory_order_release);
    ctx->xrunCount.store(0, std::memory_order_release);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeStart(JNIEnv*, jobject, jlong handle) {
    if (handle == 0) return JNI_FALSE;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    std::lock_guard<std::mutex> lock(ctx->streamMutex);
    if (ctx->outputMode == kModeExternalSink) {
        ctx->streamRunning.store(true, std::memory_order_release);
        return JNI_TRUE;
    }
    if (!ctx->stream && !ctx->openStreamLocked()) return JNI_FALSE;
    const aaudio_result_t res = AAudioStream_requestStart(ctx->stream);
    if (res != AAUDIO_OK) {
        LOGE("AAudioStream_requestStart failed: %s", AAudio_convertResultToText(res));
        return JNI_FALSE;
    }
    ctx->streamRunning.store(true, std::memory_order_release);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativePause(JNIEnv*, jobject, jlong handle) {
    if (handle == 0) return;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    std::lock_guard<std::mutex> lock(ctx->streamMutex);
    ctx->streamRunning.store(false, std::memory_order_release);
    if (ctx->stream) {
        AAudioStream_requestPause(ctx->stream);
    }
}

JNIEXPORT void JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeFlush(JNIEnv*, jobject, jlong handle) {
    if (handle == 0) return;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    std::lock_guard<std::mutex> lock(ctx->streamMutex);
    const bool wasRunning = ctx->streamRunning.load(std::memory_order_acquire);
    if (ctx->stream) {
        aaudio_stream_state_t nextState = AAUDIO_STREAM_STATE_UNKNOWN;
        AAudioStream_requestPause(ctx->stream);
        AAudioStream_waitForStateChange(ctx->stream, AAUDIO_STREAM_STATE_PAUSING, &nextState, 50'000'000LL);
        AAudioStream_requestFlush(ctx->stream);
        AAudioStream_waitForStateChange(ctx->stream, AAUDIO_STREAM_STATE_FLUSHING, &nextState, 50'000'000LL);
    }
    ctx->writeIdx.store(0, std::memory_order_release);
    ctx->readIdx.store(0, std::memory_order_release);
    ctx->framesPlayed.store(0, std::memory_order_release);
    ctx->resampler.reset();
    ctx->stretcher.reset();
    ctx->waveform.reset();
    if (wasRunning && ctx->stream) {
        AAudioStream_requestStart(ctx->stream);
    }
}

JNIEXPORT void JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeCloseOutput(JNIEnv*, jobject, jlong handle) {
    if (handle == 0) return;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    std::lock_guard<std::mutex> lock(ctx->streamMutex);
    ctx->closeStreamLocked();
}

JNIEXPORT void JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeSetVolume(JNIEnv*, jobject, jlong handle, jfloat volume) {
    if (handle == 0) return;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    ctx->targetVolume.store(clampFloat(volume, 0.0f, 1.0f), std::memory_order_relaxed);
}

JNIEXPORT void JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeSetPlaybackParams(JNIEnv*, jobject, jlong handle, jfloat speed, jfloat pitch) {
    if (handle == 0) return;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    {
        std::lock_guard<std::mutex> lock(ctx->configMutex);
        ctx->pendingSpeed = std::isfinite(speed) ? std::clamp(speed, 0.25f, 4.0f) : 1.0f;
        ctx->pendingPitch = std::isfinite(pitch) ? std::clamp(pitch, 0.5f, 2.0f) : 1.0f;
    }
    ctx->paramsDirty.store(true, std::memory_order_release);
}

JNIEXPORT void JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeSetDspConfig(
    JNIEnv* env, jobject, jlong handle,
    jboolean bypass, jboolean antiClipping, jdouble preampDb,
    jdouble width, jdouble crossfeed, jdouble saturation,
    jdouble thresholdDb, jdouble ratio, jdouble attackMs, jdouble releaseMs,
    jdoubleArray bandFreqs, jdoubleArray bandGains, jdoubleArray bandQs, jintArray bandTypes
) {
    if (handle == 0) return;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    aura::DspConfig cfg{};
    cfg.bypass = (bypass == JNI_TRUE);
    cfg.antiClipping = (antiClipping == JNI_TRUE);
    cfg.preampDb = preampDb;
    cfg.width = width;
    cfg.crossfeed = crossfeed;
    cfg.saturation = saturation;
    cfg.thresholdDb = thresholdDb;
    cfg.ratio = ratio;
    cfg.attackMs = attackMs;
    cfg.releaseMs = releaseMs;

    const jsize count = bandFreqs ? std::min<jsize>(env->GetArrayLength(bandFreqs), aura::kMaxDspBands) : 0;
    cfg.bandCount = static_cast<int>(count);
    if (count > 0 && bandGains && bandQs && bandTypes) {
        jdouble freqs[aura::kMaxDspBands]{};
        jdouble gains[aura::kMaxDspBands]{};
        jdouble qs[aura::kMaxDspBands]{};
        jint types[aura::kMaxDspBands]{};
        env->GetDoubleArrayRegion(bandFreqs, 0, count, freqs);
        env->GetDoubleArrayRegion(bandGains, 0, count, gains);
        env->GetDoubleArrayRegion(bandQs, 0, count, qs);
        env->GetIntArrayRegion(bandTypes, 0, count, types);
        for (int i = 0; i < count; ++i) {
            cfg.bands[i].frequency = freqs[i];
            cfg.bands[i].gainDb = gains[i];
            cfg.bands[i].q = qs[i];
            cfg.bands[i].type = static_cast<aura::FilterType>(std::clamp(static_cast<int>(types[i]), 0, 2));
        }
    }
    {
        std::lock_guard<std::mutex> lock(ctx->configMutex);
        ctx->pendingDsp = cfg;
    }
    ctx->dspDirty.store(true, std::memory_order_release);
}

JNIEXPORT void JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeSetEnhancements(
    JNIEnv*, jobject, jlong handle,
    jfloat balance, jboolean monoDownmix, jboolean ditherEnabled, jfloat replayGainLinear, jfloat outputGainDb
) {
    if (handle == 0) return;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    {
        std::lock_guard<std::mutex> lock(ctx->configMutex);
        ctx->pendingBalance = balance;
        ctx->pendingMono = (monoDownmix == JNI_TRUE);
        ctx->pendingDither = (ditherEnabled == JNI_TRUE);
        ctx->pendingReplayGain = replayGainLinear;
        ctx->pendingOutputGainDb = outputGainDb;
    }
    ctx->enhancementsDirty.store(true, std::memory_order_release);
}

JNIEXPORT void JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeSetWaveformEnabled(
    JNIEnv*, jobject, jlong handle, jboolean enabled
) {
    if (handle == 0) return;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    const bool on = (enabled == JNI_TRUE);
    const bool prev = ctx->waveform.enabled.exchange(on, std::memory_order_relaxed);
    if (!on && prev) {
        ctx->waveform.reset();
    }
}

JNIEXPORT jint JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativePushPcm(
    JNIEnv* env, jobject, jlong handle,
    jobject pcmBuffer, jint offset, jint length,
    jint encoding, jint sourceChannels, jint sourceSampleRate
) {
    if (handle == 0 || !pcmBuffer || length <= 0) return 0;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);

    // Handle deferred disconnect reconnect safely off the AAudio error callback thread
    if (ctx->streamDisconnected.load(std::memory_order_acquire)) {
        std::lock_guard<std::mutex> lock(ctx->streamMutex);
        if (ctx->streamDisconnected.load(std::memory_order_relaxed)) {
            LOGI("Reopening disconnected AAudio stream...");
            const bool running = ctx->streamRunning.load(std::memory_order_relaxed);
            if (ctx->openStreamLocked() && running && ctx->stream) {
                AAudioStream_requestStart(ctx->stream);
                ctx->streamRunning.store(true, std::memory_order_release);
            }
        }
    } else if (ctx->outputMode != kModeExternalSink && ctx->streamRunning.load(std::memory_order_relaxed)) {
        // Defensive self-heal if stream remained OPEN/PAUSED/FLUSHED after flush or transient interruption
        std::lock_guard<std::mutex> lock(ctx->streamMutex);
        if (ctx->stream && ctx->streamRunning.load(std::memory_order_relaxed)) {
            const aaudio_stream_state_t st = AAudioStream_getState(ctx->stream);
            if (st == AAUDIO_STREAM_STATE_OPEN || st == AAUDIO_STREAM_STATE_PAUSED || st == AAUDIO_STREAM_STATE_FLUSHED) {
                AAudioStream_requestStart(ctx->stream);
            }
        }
    }

    auto* basePtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(pcmBuffer));
    if (!basePtr) return -2;

    const int engCh = std::max(1, ctx->channels);
    const uint64_t r = ctx->readIdx.load(std::memory_order_acquire);
    const uint64_t w = ctx->writeIdx.load(std::memory_order_relaxed);
    const uint64_t used = (w >= r) ? (w - r) : 0u;
    const uint64_t freeFloats = (used < kRingCapacityFloats) ? (kRingCapacityFloats - used) : 0u;

    const int estimatedOutFrames = static_cast<int>(
        std::ceil((static_cast<double>(length) / std::max(1, bytesPerSampleForEncoding(encoding) * sourceChannels)) *
                  static_cast<double>(ctx->outputSampleRate) / std::max(1, sourceSampleRate))
    ) + 256;
    const uint64_t estimatedOutFloats = static_cast<uint64_t>(estimatedOutFrames) * static_cast<uint64_t>(engCh);
    const uint64_t targetMaxBufferedFloats = std::clamp<uint64_t>(
        static_cast<uint64_t>(std::max(8000, ctx->outputSampleRate)) * static_cast<uint64_t>(engCh) * 35u / 100u,
        static_cast<uint64_t>(4096) * static_cast<uint64_t>(engCh),
        kRingCapacityFloats - static_cast<uint64_t>(4096)
    );
    if (freeFloats < estimatedOutFloats || (used > 0u && used + estimatedOutFloats > targetMaxBufferedFloats)) {
        return -1; // Ring at target watermark; caller should wait briefly
    }

    int outFrames = 0;
    const float* processed = ctx->runPipeline(basePtr + offset, length, encoding, sourceChannels, sourceSampleRate, &outFrames);
    if (!processed || outFrames <= 0) return length;

    const size_t totalFloats = static_cast<size_t>(outFrames) * static_cast<size_t>(engCh);
    const size_t writeCount = std::min<size_t>(totalFloats, static_cast<size_t>(freeFloats));
    for (size_t i = 0; i < writeCount; ++i) {
        ctx->ring[(w + i) & kRingMask] = processed[i];
    }
    ctx->writeIdx.store(w + writeCount, std::memory_order_release);
    return length;
}

JNIEXPORT jint JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeProcessToFloat(
    JNIEnv* env, jobject, jlong handle,
    jobject inBuffer, jint offset, jint length,
    jint encoding, jint sourceChannels, jint sourceSampleRate,
    jobject outFloatBuffer, jint outMaxFloats
) {
    if (handle == 0 || !inBuffer || !outFloatBuffer || length <= 0 || outMaxFloats <= 0) return 0;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    auto* inPtr = static_cast<uint8_t*>(env->GetDirectBufferAddress(inBuffer));
    auto* outPtr = static_cast<float*>(env->GetDirectBufferAddress(outFloatBuffer));
    if (!inPtr || !outPtr) return 0;

    int outFrames = 0;
    const float* processed = ctx->runPipeline(inPtr + offset, length, encoding, sourceChannels, sourceSampleRate, &outFrames);
    if (!processed || outFrames <= 0) return 0;

    const int engCh = std::max(1, ctx->channels);
    const int totalFloats = std::min(outFrames * engCh, static_cast<int>(outMaxFloats));
    std::memcpy(outPtr, processed, static_cast<size_t>(totalFloats) * sizeof(float));
    return totalFloats;
}

JNIEXPORT jint JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeGetAvailableWriteFrames(JNIEnv*, jobject, jlong handle) {
    if (handle == 0) return 0;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    const uint64_t r = ctx->readIdx.load(std::memory_order_acquire);
    const uint64_t w = ctx->writeIdx.load(std::memory_order_relaxed);
    const uint64_t used = (w >= r) ? (w - r) : 0u;
    const uint64_t freeFloats = (used < kRingCapacityFloats) ? (kRingCapacityFloats - used) : 0u;
    return static_cast<jint>(freeFloats / static_cast<uint64_t>(std::max(1, ctx->channels)));
}

JNIEXPORT jint JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeGetQueuedFrames(JNIEnv*, jobject, jlong handle) {
    if (handle == 0) return 0;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    const uint64_t r = ctx->readIdx.load(std::memory_order_acquire);
    const uint64_t w = ctx->writeIdx.load(std::memory_order_acquire);
    const uint64_t used = (w >= r) ? (w - r) : 0u;
    return static_cast<jint>(used / static_cast<uint64_t>(std::max(1, ctx->channels)));
}

JNIEXPORT jlong JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeGetFramesPlayed(JNIEnv*, jobject, jlong handle) {
    if (handle == 0) return 0;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    return static_cast<jlong>(ctx->framesPlayed.load(std::memory_order_relaxed));
}

JNIEXPORT void JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativeGetTelemetry(
    JNIEnv* env, jobject, jlong handle, jintArray outInts, jfloatArray outFloats
) {
    if (handle == 0) return;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    if (outInts && env->GetArrayLength(outInts) >= 8) {
        jint vals[8] = {
            ctx->outputSampleRate,
            ctx->channels,
            ctx->sharingMode.load(std::memory_order_relaxed),
            ctx->perfMode.load(std::memory_order_relaxed),
            ctx->isMMap.load(std::memory_order_relaxed),
            ctx->framesPerBurst.load(std::memory_order_relaxed),
            ctx->bufferCapacityFrames.load(std::memory_order_relaxed),
            ctx->xrunCount.load(std::memory_order_relaxed),
        };
        env->SetIntArrayRegion(outInts, 0, 8, vals);
    }
    if (outFloats && env->GetArrayLength(outFloats) >= 1) {
        jfloat fvals[1] = { ctx->latencyMs.load(std::memory_order_relaxed) };
        env->SetFloatArrayRegion(outFloats, 0, 1, fvals);
    }
}

JNIEXPORT jfloat JNICALL
Java_btm_m_auraplayer_audio_engine_NativeAudioEngine_nativePollWaveform(
    JNIEnv* env, jobject, jlong handle, jfloatArray outPeaks, jfloatArray outSpectrum
) {
    if (handle == 0) return 0.0f;
    auto* ctx = reinterpret_cast<EngineContext*>(handle);
    if (!ctx->waveform.enabled.load(std::memory_order_relaxed)) return 0.0f;
    std::lock_guard<std::mutex> lock(ctx->waveform.snapMutex);
    if (outPeaks && env->GetArrayLength(outPeaks) >= kWaveformRingSize) {
        env->SetFloatArrayRegion(outPeaks, 0, kWaveformRingSize, ctx->waveform.snapshotPeaks.data());
    }
    if (outSpectrum && env->GetArrayLength(outSpectrum) >= kSpectrumBands) {
        env->SetFloatArrayRegion(outSpectrum, 0, kSpectrumBands, ctx->waveform.snapshotSpectrum.data());
    }
    return ctx->waveform.level.load(std::memory_order_relaxed);
}

} // extern "C"
