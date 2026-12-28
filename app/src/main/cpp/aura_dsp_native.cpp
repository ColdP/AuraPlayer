// SPDX-License-Identifier: AGPL-3.0-or-later
#include "aura_dsp_native.h"

#include <algorithm>
#include <cmath>

namespace aura {

namespace {
constexpr double kPi = 3.14159265358979323846;

inline double clampDouble(double v, double lo, double hi) {
    if (!std::isfinite(v)) return lo;
    return v < lo ? lo : (v > hi ? hi : v);
}
} // namespace

void BiquadFilter::configure(const EqBand& band, int sampleRate) {
    const double sr = std::max(8000.0, static_cast<double>(sampleRate));
    const double freq = clampDouble(band.frequency, 20.0, sr * 0.45);
    const double q = clampDouble(band.q, 0.3, 3.0);
    const double gainDb = clampDouble(band.gainDb, -9.0, 6.0);

    const double w = 2.0 * kPi * freq / sr;
    const double cs = std::cos(w);
    const double sn = std::sin(w);
    const double alpha = sn / (2.0 * q);
    const double a = std::pow(10.0, gainDb / 40.0);
    const double root = 2.0 * std::sqrt(a) * alpha;

    double c0, c1, c2, d0, d1, d2;
    switch (band.type) {
        case FilterType::LowShelf:
            c0 = a * ((a + 1.0) - (a - 1.0) * cs + root);
            c1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cs);
            c2 = a * ((a + 1.0) - (a - 1.0) * cs - root);
            d0 = (a + 1.0) + (a - 1.0) * cs + root;
            d1 = -2.0 * ((a - 1.0) + (a + 1.0) * cs);
            d2 = (a + 1.0) + (a - 1.0) * cs - root;
            break;
        case FilterType::HighShelf:
            c0 = a * ((a + 1.0) + (a - 1.0) * cs + root);
            c1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cs);
            c2 = a * ((a + 1.0) + (a - 1.0) * cs - root);
            d0 = (a + 1.0) - (a - 1.0) * cs + root;
            d1 = 2.0 * ((a - 1.0) - (a + 1.0) * cs);
            d2 = (a + 1.0) - (a - 1.0) * cs - root;
            break;
        case FilterType::Peak:
        default:
            c0 = 1.0 + alpha * a;
            c1 = -2.0 * cs;
            c2 = 1.0 - alpha * a;
            d0 = 1.0 + alpha / a;
            d1 = -2.0 * cs;
            d2 = 1.0 - alpha / a;
            break;
    }

    const double invD0 = 1.0 / d0;
    b0 = c0 * invD0;
    b1 = c1 * invD0;
    b2 = c2 * invD0;
    a1 = d1 * invD0;
    a2 = d2 * invD0;
}

void BiquadFilter::reset() {
    z1.fill(0.0);
    z2.fill(0.0);
}

double BiquadFilter::magnitudeSquared(double cosW, double sinW) const {
    const double cos2W = 2.0 * cosW * cosW - 1.0;
    const double sin2W = 2.0 * sinW * cosW;
    const double nr = b0 + b1 * cosW + b2 * cos2W;
    const double ni = b1 * sinW + b2 * sin2W;
    const double dr = 1.0 + a1 * cosW + a2 * cos2W;
    const double di = a1 * sinW + a2 * sin2W;
    return (nr * nr + ni * ni) / std::max(1e-30, dr * dr + di * di);
}

void DspInstance::configure(const DspConfig& cfg, int sampleRate, int channels) {
    const double sr = std::max(8000.0, static_cast<double>(sampleRate));
    bypass_ = cfg.bypass;
    bandCount_ = std::clamp(cfg.bandCount, 0, kMaxDspBands);
    for (int i = 0; i < bandCount_; ++i) {
        filters_[i].configure(cfg.bands[i], sampleRate);
        filters_[i].reset();
    }

    const double preampDb = clampDouble(cfg.preampDb, -18.0, 0.0);
    width_ = clampDouble(cfg.width, 0.5, 1.4);
    crossfeed_ = clampDouble(cfg.crossfeed, 0.0, 0.3);
    saturation_ = clampDouble(cfg.saturation, 0.0, 0.25);
    const double thresholdDb = clampDouble(cfg.thresholdDb, -30.0, -3.0);
    const double ratio = clampDouble(cfg.ratio, 1.0, 4.0);
    const double attackMs = clampDouble(cfg.attackMs, 1.0, 100.0);
    const double releaseMs = clampDouble(cfg.releaseMs, 30.0, 1000.0);

    const double eqPeakDb = estimateEqPeakDb(sampleRate);
    const double widthReserveDb = 20.0 * std::log10(std::max(1.0, (channels == 2) ? width_ : 1.0));
    const double headroomDb = bypass_ ? 0.0 : (preampDb - eqPeakDb - widthReserveDb - 1.0);
    gain_ = std::pow(10.0, headroomDb / 20.0);
    safetyGain_ = std::pow(10.0, (headroomDb - preampDb) / 20.0);
    attack_ = std::exp(-1.0 / (sr * attackMs / 1000.0));
    release_ = std::exp(-1.0 / (sr * releaseMs / 1000.0));
    limiterAttack_ = std::exp(-1.0 / (sr * 0.0005));
    limiterRelease_ = std::exp(-1.0 / (sr * 0.08));
    crossPole_ = std::exp(-2.0 * kPi * 700.0 / sr);
    hasCompressor_ = ratio > 1.0;
    thresholdLinear_ = safetyGain_ * std::pow(10.0, thresholdDb / 20.0);
    compSlope_ = 1.0 - 1.0 / ratio;
    lowL_ = 0.0;
    lowR_ = 0.0;
    envelope_ = 0.0;
    limiterGain_ = 1.0;
}

double DspInstance::estimateEqPeakDb(int sampleRate) const {
    if (bandCount_ == 0) return 0.0;
    const double sr = std::max(8000.0, static_cast<double>(sampleRate));
    auto responseDb = [&](double hz) -> double {
        const double w = 2.0 * kPi * hz / sr;
        const double cs = std::cos(w);
        const double sn = std::sin(w);
        double sum = 0.0;
        for (int i = 0; i < bandCount_; ++i) {
            sum += 10.0 * std::log10(std::max(1e-30, filters_[i].magnitudeSquared(cs, sn)));
        }
        return sum;
    };
    double peak = std::max(0.0, std::max(responseDb(0.0), responseDb(sr * 0.5)));
    const double octaves = std::log((sr * 0.5) / 10.0);
    constexpr int kGrid = 512;
    for (int i = 0; i <= kGrid; ++i) {
        const double hz = 10.0 * std::exp(octaves * i / kGrid);
        peak = std::max(peak, responseDb(hz));
    }
    return peak + 0.1;
}

double DspInstance::softLimit(double x) {
    if (!std::isfinite(x)) return 0.0;
    const double ax = std::abs(x);
    if (ax <= 0.88) return x;
    const double shaped = std::min(0.98, 0.88 + 0.10 * std::tanh((ax - 0.88) / 0.10));
    return (x >= 0.0) ? shaped : -shaped;
}

void DspInstance::processFrame(const double* in, double* out, int channels) {
    if (bypass_) {
        for (int ch = 0; ch < channels; ++ch) out[ch] = in[ch];
        return;
    }
    const double drive = 1.0 + 4.0 * saturation_;
    const bool hasSat = saturation_ > 0.0;
    const double invSafety = (safetyGain_ > 1e-12) ? (1.0 / safetyGain_) : 1.0;

    for (int ch = 0; ch < channels; ++ch) {
        double x = in[ch] * gain_;
        for (int b = 0; b < bandCount_; ++b) {
            x = filters_[b].process(x, ch);
        }
        if (hasSat) {
            const double driven = x * invSafety;
            x = (1.0 - saturation_) * x + saturation_ * safetyGain_ * std::tanh(driven * drive) / drive;
        }
        out[ch] = x;
    }

    if (channels == 2) {
        const double l = out[0];
        const double r = out[1];
        lowL_ = (1.0 - crossPole_) * l + crossPole_ * lowL_;
        lowR_ = (1.0 - crossPole_) * r + crossPole_ * lowR_;
        const double cf = crossfeed_;
        const double invCf = 1.0 / (1.0 + cf);
        const double left = (l + cf * lowR_) * invCf;
        const double right = (r + cf * lowL_) * invCf;
        const double mid = (left + right) * 0.5;
        const double side = (left - right) * 0.5 * width_;
        out[0] = mid + side;
        out[1] = mid - side;
    }

    double peak = 0.0;
    for (int ch = 0; ch < channels; ++ch) {
        peak = std::max(peak, std::abs(out[ch]));
    }
    double compressorGain = 1.0;
    if (hasCompressor_) {
        const double pole = (peak > envelope_) ? attack_ : release_;
        envelope_ = peak + pole * (envelope_ - peak);
        if (envelope_ > thresholdLinear_) {
            compressorGain = std::pow(thresholdLinear_ / envelope_, compSlope_);
        }
    }
    const double required = std::min(1.0, 0.95 / std::max(1e-12, peak * compressorGain));
    const double limiterPole = (required < limiterGain_) ? limiterAttack_ : limiterRelease_;
    limiterGain_ = required + limiterPole * (limiterGain_ - required);
    const double postGain = compressorGain * limiterGain_;
    for (int ch = 0; ch < channels; ++ch) {
        out[ch] = softLimit(out[ch] * postGain);
    }
}

AuraDspNative::AuraDspNative() {
    reset(48000, 2);
}

void AuraDspNative::reset(int sampleRate, int channels) {
    sampleRate_ = std::clamp(sampleRate, 8000, 384000);
    channels_ = std::clamp(channels, 1, kMaxDspChannels);
    tpPrev1_.fill(0.0);
    tpPrev2_.fill(0.0);
    tpGain_ = 1.0;
    tpAttack_ = std::exp(-1.0 / (sampleRate_ * 0.0005));
    tpRelease_ = std::exp(-1.0 / (sampleRate_ * 0.15));
    rgPole_ = std::exp(-1.0 / (sampleRate_ * 0.020));
    rgCurrent_ = rgTarget_;
    outputGainCurrent_ = outputGainTarget_;
    transitionFrames_ = std::max(1, static_cast<int>(sampleRate_ * 0.030));
    transitionRemaining_ = 0;
    hasPrevious_ = false;
    hasApplied_ = false;
    configDirty_ = true;
}

void AuraDspNative::updateSampleRate(int sampleRate) {
    const int sr = std::clamp(sampleRate, 8000, 384000);
    if (sr == sampleRate_) return;
    sampleRate_ = sr;
    tpAttack_ = std::exp(-1.0 / (sampleRate_ * 0.0005));
    tpRelease_ = std::exp(-1.0 / (sampleRate_ * 0.15));
    rgPole_ = std::exp(-1.0 / (sampleRate_ * 0.020));
    transitionFrames_ = std::max(1, static_cast<int>(sampleRate_ * 0.030));
    configDirty_ = true;
}

void AuraDspNative::setConfig(const DspConfig& cfg) {
    desired_ = cfg;
    configDirty_ = true;
}

void AuraDspNative::setEnhancements(float balance, bool monoDownmix, bool ditherEnabled, float replayGainLinear, float outputGainDb) {
    balance_ = clampDouble(static_cast<double>(balance), -1.0, 1.0);
    monoDownmix_ = monoDownmix;
    ditherEnabled_ = ditherEnabled;
    rgTarget_ = clampDouble(static_cast<double>(replayGainLinear), 0.125, 4.0);
    const double clampedBoostDb = clampDouble(static_cast<double>(outputGainDb), 0.0, 12.0);
    outputGainTarget_ = std::pow(10.0, clampedBoostDb / 20.0);
}

double AuraDspNative::softLimitBypass(double x) {
    if (!std::isfinite(x)) return 0.0;
    const double ax = std::abs(x);
    if (ax <= 0.88) return x;
    const double shaped = std::min(0.98, 0.88 + 0.10 * std::tanh((ax - 0.88) / 0.10));
    return (x >= 0.0) ? shaped : -shaped;
}

double AuraDspNative::nextTpdfDither() {
    auto nextUniform = [&]() -> double {
        uint64_t x = rngState_;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        rngState_ = x;
        return static_cast<double>((x * 2685821657736338717ULL) >> 11) * (1.0 / 9007199254740992.0);
    };
    // Very subtle 24-bit-floor TPDF dither (LSB at ~ -138 dBFS) preserves float purity while breaking quantization correlation
    constexpr double kLsb24 = 1.0 / 8388608.0;
    return (nextUniform() - nextUniform()) * kLsb24;
}

void AuraDspNative::processInterleavedFloat(float* samples, int frames, int channels) {
    if (!samples || frames <= 0 || channels <= 0) return;
    const int chCount = std::min(channels, kMaxDspChannels);
    if (chCount != channels_) {
        reset(sampleRate_, chCount);
    }

    if (configDirty_ || !hasApplied_ || desired_ != applied_) {
        if (hasApplied_) {
            previous_ = active_;
            hasPrevious_ = true;
            transitionRemaining_ = transitionFrames_;
        } else {
            hasPrevious_ = false;
            transitionRemaining_ = 0;
        }
        applied_ = desired_;
        active_.configure(applied_, sampleRate_, chCount);
        hasApplied_ = true;
        configDirty_ = false;
    }

    const bool hasBalance = (chCount == 2) && std::abs(balance_) > 0.001;
    const double balGainL = hasBalance ? std::min(1.0, 1.0 - balance_) : 1.0;
    const double balGainR = hasBalance ? std::min(1.0, 1.0 + balance_) : 1.0;
    const bool pureBypass = applied_.bypass && transitionRemaining_ == 0 && !applied_.antiClipping;
    const bool hasRg = std::abs(rgTarget_ - 1.0) > 0.001 || std::abs(rgCurrent_ - 1.0) > 0.001;
    const bool hasOutGain = outputGainTarget_ > 1.001 || outputGainCurrent_ > 1.001;

    if (pureBypass && !monoDownmix_ && !hasBalance && !hasRg && !hasOutGain && !ditherEnabled_) {
        tpGain_ = 1.0;
        tpPrev1_.fill(0.0);
        tpPrev2_.fill(0.0);
        return;
    }

    double inFrame[kMaxDspChannels];
    double outFrame[kMaxDspChannels];
    double oldFrame[kMaxDspChannels];

    for (int f = 0; f < frames; ++f) {
        float* ptr = samples + f * channels;
        rgCurrent_ = rgTarget_ + rgPole_ * (rgCurrent_ - rgTarget_);
        outputGainCurrent_ = outputGainTarget_ + rgPole_ * (outputGainCurrent_ - outputGainTarget_);
        const double totalPreGain = rgCurrent_ * outputGainCurrent_;

        for (int ch = 0; ch < chCount; ++ch) {
            const float raw = ptr[ch];
            inFrame[ch] = std::isfinite(raw) ? clampDouble(static_cast<double>(raw) * totalPreGain, -8.0, 8.0) : 0.0;
        }

        if (applied_.bypass && transitionRemaining_ == 0) {
            if (applied_.antiClipping || hasOutGain) {
                double estTruePeak = 0.0;
                for (int ch = 0; ch < chCount; ++ch) {
                    const double x = inFrame[ch];
                    const double interp = -0.125 * tpPrev2_[ch] + 0.75 * tpPrev1_[ch] + 0.375 * x;
                    tpPrev2_[ch] = tpPrev1_[ch];
                    tpPrev1_[ch] = x;
                    const double p = std::max(std::abs(x), std::abs(interp));
                    if (p > estTruePeak) estTruePeak = p;
                }
                const double required = std::min(1.0, 0.90 / std::max(1e-12, estTruePeak));
                const double pole = (required < tpGain_) ? tpAttack_ : tpRelease_;
                tpGain_ = required + pole * (tpGain_ - required);
                for (int ch = 0; ch < chCount; ++ch) {
                    outFrame[ch] = softLimitBypass(inFrame[ch] * tpGain_);
                }
            } else {
                for (int ch = 0; ch < chCount; ++ch) outFrame[ch] = inFrame[ch];
            }
        } else {
            active_.processFrame(inFrame, outFrame, chCount);
            if (transitionRemaining_ > 0 && hasPrevious_) {
                previous_.processFrame(inFrame, oldFrame, chCount);
                const double mix = 1.0 - static_cast<double>(transitionRemaining_) / static_cast<double>(transitionFrames_);
                for (int ch = 0; ch < chCount; ++ch) {
                    outFrame[ch] = oldFrame[ch] * (1.0 - mix) + outFrame[ch] * mix;
                }
                --transitionRemaining_;
                if (transitionRemaining_ == 0) hasPrevious_ = false;
            }
        }

        if (chCount == 2) {
            if (monoDownmix_) {
                const double mono = (outFrame[0] + outFrame[1]) * 0.5;
                outFrame[0] = mono;
                outFrame[1] = mono;
            }
            if (hasBalance) {
                outFrame[0] *= balGainL;
                outFrame[1] *= balGainR;
            }
        }

        for (int ch = 0; ch < chCount; ++ch) {
            double s = outFrame[ch];
            if (ditherEnabled_) s += nextTpdfDither();
            ptr[ch] = static_cast<float>(clampDouble(s, -1.0, 1.0));
        }
    }
}

} // namespace aura
