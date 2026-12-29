// SPDX-License-Identifier: AGPL-3.0-or-later
#include "aura_resampler.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace aura {

namespace {
constexpr double kPi = 3.14159265358979323846;

inline float cubicHermite(float y0, float y1, float y2, float y3, float t) {
    const float c0 = y1;
    const float c1 = 0.5f * (y2 - y0);
    const float c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3;
    const float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
    return ((c3 * t + c2) * t + c1) * t + c0;
}
} // namespace

double AuraResampler::besselI0(double x) {
    double sum = 1.0;
    double term = 1.0;
    const double halfX = x * 0.5;
    for (int k = 1; k < 25; ++k) {
        term *= (halfX / k) * (halfX / k);
        sum += term;
        if (term < 1e-12 * sum) break;
    }
    return sum;
}

void AuraResampler::configure(int inputRate, int outputRate, int channels, int quality) {
    const int ir = std::clamp(inputRate, 8000, 384000);
    const int orate = std::clamp(outputRate, 8000, 384000);
    const int ch = std::clamp(channels, 1, 8);
    const int q = std::clamp(quality, 0, 2);

    if (ir == inputRate_ && orate == outputRate_ && ch == channels_ && q == quality_ && !coeffs_.empty()) {
        return;
    }
    const int newTaps = (q == 0) ? 4 : ((q == 1) ? 16 : 48);
    const bool needsReset = history_.empty() || ch != channels_ || newTaps != taps_;
    inputRate_ = ir;
    outputRate_ = orate;
    channels_ = ch;
    quality_ = q;
    taps_ = newTaps;
    if (inputRate_ != outputRate_) {
        buildFilterTable();
    } else {
        coeffs_.clear();
    }
    if (needsReset) {
        reset();
    } else {
        phase_ = std::clamp(phase_, 0.0, static_cast<double>(taps_));
    }
}

void AuraResampler::reset() {
    history_.assign(static_cast<size_t>(taps_) * static_cast<size_t>(channels_), 0.0f);
    phase_ = static_cast<double>(taps_ / 2);
}

void AuraResampler::buildFilterTable() {
    if (quality_ == 0 || inputRate_ == outputRate_) {
        coeffs_.clear();
        return;
    }
    const double beta = (quality_ == 1) ? 5.0 : 7.5;
    const double invI0 = 1.0 / besselI0(beta);
    const double ratio = static_cast<double>(outputRate_) / static_cast<double>(inputRate_);
    // Anti-aliasing cutoff when downsampling, slight guard below Nyquist when upsampling
    const double cutoff = std::min(1.0, ratio) * 0.94;
    const int half = taps_ / 2;

    coeffs_.resize(static_cast<size_t>(kPhases) * static_cast<size_t>(taps_));
    for (int p = 0; p < kPhases; ++p) {
        const double frac = static_cast<double>(p) / static_cast<double>(kPhases);
        float* row = coeffs_.data() + static_cast<size_t>(p) * static_cast<size_t>(taps_);
        double sum = 0.0;
        for (int t = 0; t < taps_; ++t) {
            const double x = static_cast<double>(t - (half - 1)) - frac;
            const double normPos = x / static_cast<double>(half);
            double w = 0.0;
            if (std::abs(normPos) <= 1.0) {
                w = besselI0(beta * std::sqrt(std::max(0.0, 1.0 - normPos * normPos))) * invI0;
            }
            const double sx = x * cutoff * kPi;
            const double sinc = (std::abs(sx) < 1e-9) ? 1.0 : (std::sin(sx) / sx);
            const double v = cutoff * sinc * w;
            row[t] = static_cast<float>(v);
            sum += v;
        }
        if (std::abs(sum) > 1e-9) {
            const float invSum = static_cast<float>(1.0 / sum);
            for (int t = 0; t < taps_; ++t) row[t] *= invSum;
        }
    }
}

int AuraResampler::process(const float* in, int inFrames, float* out, int maxOutputFrames, int* outConsumedInFrames) {
    if (!in || !out || inFrames <= 0 || maxOutputFrames <= 0) {
        if (outConsumedInFrames) *outConsumedInFrames = 0;
        return 0;
    }
    if (inputRate_ == outputRate_) {
        const int n = std::min(inFrames, maxOutputFrames);
        std::memcpy(out, in, static_cast<size_t>(n) * static_cast<size_t>(channels_) * sizeof(float));
        if (outConsumedInFrames) *outConsumedInFrames = n;
        return n;
    }

    const double step = static_cast<double>(inputRate_) / static_cast<double>(outputRate_);
    const int ch = channels_;
    const int histFrames = taps_;
    // Virtual input stream consists of [history_ (histFrames)] followed by [in (inFrames)].
    const int totalAvail = histFrames + inFrames;
    const int half = taps_ / 2;

    int outCount = 0;
    double pos = phase_;

    while (outCount < maxOutputFrames) {
        const int base = static_cast<int>(std::floor(pos));
        // We need samples [base - (half - 1) .. base + half] inside virtual buffer.
        const int startIdx = base - (half - 1);
        const int endIdx = startIdx + taps_ - 1;
        if (endIdx >= totalAvail) break;

        const float frac = static_cast<float>(pos - static_cast<double>(base));
        float* dst = out + static_cast<size_t>(outCount) * static_cast<size_t>(ch);

        if (quality_ == 0) {
            for (int c = 0; c < ch; ++c) {
                auto sampleAt = [&](int idx) -> float {
                    if (idx < 0) return 0.0f;
                    if (idx < histFrames) return history_[static_cast<size_t>(idx) * ch + c];
                    return in[static_cast<size_t>(idx - histFrames) * ch + c];
                };
                dst[c] = cubicHermite(sampleAt(startIdx), sampleAt(startIdx + 1), sampleAt(startIdx + 2), sampleAt(startIdx + 3), frac);
            }
        } else {
            const int phaseIdx = std::clamp(static_cast<int>(frac * kPhases), 0, kPhases - 1);
            const float* row = coeffs_.data() + static_cast<size_t>(phaseIdx) * static_cast<size_t>(taps_);
            for (int c = 0; c < ch; ++c) {
                float acc = 0.0f;
                for (int t = 0; t < taps_; ++t) {
                    const int idx = startIdx + t;
                    const float s = (idx < 0)
                        ? 0.0f
                        : (idx < histFrames
                            ? history_[static_cast<size_t>(idx) * ch + c]
                            : in[static_cast<size_t>(idx - histFrames) * ch + c]);
                    acc += s * row[t];
                }
                dst[c] = acc;
            }
        }

        ++outCount;
        pos += step;
    }

    // Save trailing taps_ frames into history_ for next call.
    if (inFrames >= histFrames) {
        std::memcpy(
            history_.data(),
            in + static_cast<size_t>(inFrames - histFrames) * static_cast<size_t>(ch),
            static_cast<size_t>(histFrames) * static_cast<size_t>(ch) * sizeof(float)
        );
    } else {
        const int keep = histFrames - inFrames;
        std::memmove(
            history_.data(),
            history_.data() + static_cast<size_t>(inFrames) * static_cast<size_t>(ch),
            static_cast<size_t>(keep) * static_cast<size_t>(ch) * sizeof(float)
        );
        std::memcpy(
            history_.data() + static_cast<size_t>(keep) * static_cast<size_t>(ch),
            in,
            static_cast<size_t>(inFrames) * static_cast<size_t>(ch) * sizeof(float)
        );
    }

    // Advance phase relative to new history end
    phase_ = pos - static_cast<double>(inFrames);
    if (phase_ < 0.0) phase_ = 0.0;
    if (outConsumedInFrames) *outConsumedInFrames = inFrames;
    return outCount;
}

} // namespace aura
