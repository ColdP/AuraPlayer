// SPDX-License-Identifier: AGPL-3.0-or-later
#pragma once

#include <array>
#include <cstdint>
#include <vector>

namespace aura {

constexpr int kMaxDspBands = 8;
constexpr int kMaxDspChannels = 8;

enum class FilterType : int {
    Peak = 0,
    LowShelf = 1,
    HighShelf = 2,
};

struct EqBand {
    double frequency = 1000.0;
    double gainDb = 0.0;
    double q = 0.707;
    FilterType type = FilterType::Peak;

    bool operator==(const EqBand& o) const {
        return frequency == o.frequency && gainDb == o.gainDb && q == o.q && type == o.type;
    }
};

struct DspConfig {
    bool bypass = true;
    bool antiClipping = true;
    double preampDb = 0.0;
    double width = 1.0;
    double crossfeed = 0.0;
    double saturation = 0.0;
    double thresholdDb = -12.0;
    double ratio = 1.0;
    double attackMs = 20.0;
    double releaseMs = 160.0;
    int bandCount = 0;
    std::array<EqBand, kMaxDspBands> bands{};

    bool operator==(const DspConfig& o) const {
        if (bypass != o.bypass || antiClipping != o.antiClipping ||
            preampDb != o.preampDb || width != o.width ||
            crossfeed != o.crossfeed || saturation != o.saturation ||
            thresholdDb != o.thresholdDb || ratio != o.ratio ||
            attackMs != o.attackMs || releaseMs != o.releaseMs ||
            bandCount != o.bandCount) {
            return false;
        }
        for (int i = 0; i < bandCount; ++i) {
            if (!(bands[i] == o.bands[i])) return false;
        }
        return true;
    }
    bool operator!=(const DspConfig& o) const { return !(*this == o); }
};

struct BiquadFilter {
    double b0 = 1.0, b1 = 0.0, b2 = 0.0;
    double a1 = 0.0, a2 = 0.0;
    std::array<double, kMaxDspChannels> z1{};
    std::array<double, kMaxDspChannels> z2{};

    void configure(const EqBand& band, int sampleRate);
    void reset();
    inline double process(double x, int ch) {
        double y = b0 * x + z1[ch];
        double nz1 = b1 * x - a1 * y + z2[ch];
        double nz2 = b2 * x - a2 * y;
        z1[ch] = (nz1 > -1e-24 && nz1 < 1e-24) ? 0.0 : nz1;
        z2[ch] = (nz2 > -1e-24 && nz2 < 1e-24) ? 0.0 : nz2;
        return y;
    }
    double magnitudeSquared(double cosW, double sinW) const;
};

class DspInstance {
public:
    void configure(const DspConfig& cfg, int sampleRate, int channels);
    void processFrame(const double* in, double* out, int channels);
    bool isBypass() const { return bypass_; }

private:
    double estimateEqPeakDb(int sampleRate) const;
    static double softLimit(double x);

    bool bypass_ = true;
    int bandCount_ = 0;
    std::array<BiquadFilter, kMaxDspBands> filters_{};
    double gain_ = 1.0;
    double safetyGain_ = 1.0;
    double width_ = 1.0;
    double crossfeed_ = 0.0;
    double saturation_ = 0.0;
    double crossPole_ = 0.0;
    bool hasCompressor_ = false;
    double thresholdLinear_ = 1.0;
    double compSlope_ = 0.0;
    double attack_ = 0.0;
    double release_ = 0.0;
    double limiterAttack_ = 0.0;
    double limiterRelease_ = 0.0;
    double lowL_ = 0.0;
    double lowR_ = 0.0;
    double envelope_ = 0.0;
    double limiterGain_ = 1.0;
};

/**
 * 64-bit internal DSP processor with:
 * - Full Aura DSP parity (8-band RBJ EQ, saturation, crossfeed, M/S width, compressor, limiter)
 * - 30 ms clickless crossfade on parameter changes
 * - 4x-interpolated true-peak bypass protection when antiClipping is enabled
 * - Stereo balance, mono downmix, smoothed ReplayGain multiplier, and optional TPDF dither
 */
class AuraDspNative {
public:
    AuraDspNative();

    void reset(int sampleRate, int channels);
    int sampleRate() const { return sampleRate_; }
    void updateSampleRate(int sampleRate);
    void setConfig(const DspConfig& cfg);
    void setEnhancements(float balance, bool monoDownmix, bool ditherEnabled, float replayGainLinear, float outputGainDb = 0.0f);
    void processInterleavedFloat(float* samples, int frames, int channels);

private:
    static double softLimitBypass(double x);
    double nextTpdfDither();

    int sampleRate_ = 48000;
    int channels_ = 2;

    DspConfig desired_{};
    DspConfig applied_{};
    bool hasApplied_ = false;
    bool configDirty_ = true;

    DspInstance active_{};
    DspInstance previous_{};
    bool hasPrevious_ = false;
    int transitionFrames_ = 1440;
    int transitionRemaining_ = 0;

    // 4x true-peak bypass anti-clipping
    std::array<double, kMaxDspChannels> tpPrev1_{};
    std::array<double, kMaxDspChannels> tpPrev2_{};
    double tpGain_ = 1.0;
    double tpAttack_ = 0.0;
    double tpRelease_ = 0.0;

    // Native enhancements
    double balance_ = 0.0;      // -1.0 (full L) .. +1.0 (full R)
    bool monoDownmix_ = false;
    bool ditherEnabled_ = true;
    double rgTarget_ = 1.0;
    double rgCurrent_ = 1.0;
    double outputGainTarget_ = 1.0;
    double outputGainCurrent_ = 1.0;
    double rgPole_ = 0.999;

    // xorshift64* PRNG state for TPDF dither
    uint64_t rngState_ = 0x9E3779B97F4A7C15ULL;
};

} // namespace aura
