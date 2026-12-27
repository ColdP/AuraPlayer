// SPDX-License-Identifier: AGPL-3.0-or-later
#pragma once

#include <vector>

namespace aura {

/**
 * Full 32-bit float WSOLA (Waveform Similarity Overlap-Add) time-stretcher
 * with pitch shifting via rate scaling (no 16-bit downconversion).
 * Supports speed 0.25x..4.0x and pitch 0.5x..2.0x.
 */
class AuraTimeStretch {
public:
    void configure(int sampleRate, int channels);
    void setParameters(float speed, float pitch);
    void reset();

    bool isPassThrough() const;
    int process(const float* in, int inFrames, std::vector<float>& out);

private:
    int findBestOverlap(int searchStart, int searchEnd, int overlapLen) const;
    void emitGrain(int grainStart, int grainLen, std::vector<float>& out);

    int sampleRate_ = 48000;
    int channels_ = 2;
    float speed_ = 1.0f;
    float pitch_ = 1.0f;

    int winLen_ = 1920;       // ~40 ms window
    int overlapLen_ = 480;    // ~10 ms crossfade
    int seekLen_ = 720;       // ~15 ms search range

    std::vector<float> hann_;
    std::vector<float> inputBuf_;   // queued input frames (interleaved)
    std::vector<float> prevTail_;   // overlap tail from previous grain
    std::vector<float> pitchHist_;  // 4-frame history for pitch resampling
    double pitchPhase_ = 0.0;
    double inputPosFrac_ = 0.0;
    bool hasTail_ = false;
};

} // namespace aura
