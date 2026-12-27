// SPDX-License-Identifier: AGPL-3.0-or-later
#pragma once

#include <vector>

namespace aura {

/**
 * Stateful polyphase Kaiser-windowed Sinc resampler.
 * Quality modes:
 *   0 = FAST_LINEAR (4-point cubic Hermite)
 *   1 = SINC_BALANCED (16-tap Kaiser beta=5.0, 256 phases)
 *   2 = SINC_HIGH (48-tap Kaiser beta=7.5, 256 phases)
 */
class AuraResampler {
public:
    void configure(int inputRate, int outputRate, int channels, int quality);
    void reset();
    bool isPassThrough() const { return inputRate_ == outputRate_; }

    /**
     * Resamples interleaved float input frames into output buffer.
     * Returns number of output frames written (up to maxOutputFrames).
     */
    int process(const float* in, int inFrames, float* out, int maxOutputFrames, int* outConsumedInFrames = nullptr);

private:
    void buildFilterTable();
    static double besselI0(double x);

    int inputRate_ = 48000;
    int outputRate_ = 48000;
    int channels_ = 2;
    int quality_ = 2;

    int taps_ = 48;
    static constexpr int kPhases = 256;

    std::vector<float> coeffs_; // [kPhases * taps_]
    std::vector<float> history_; // circular/sliding window [taps_ * channels_]
    double phase_ = 0.0;
};

} // namespace aura
