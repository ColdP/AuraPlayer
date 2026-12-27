// SPDX-License-Identifier: AGPL-3.0-or-later
#include "aura_time_stretch.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace aura {

namespace {
constexpr double kPi = 3.14159265358979323846;

inline float cubicSample(float y0, float y1, float y2, float y3, float t) {
    const float c0 = y1;
    const float c1 = 0.5f * (y2 - y0);
    const float c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3;
    const float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
    return ((c3 * t + c2) * t + c1) * t + c0;
}
} // namespace

void AuraTimeStretch::configure(int sampleRate, int channels) {
    sampleRate_ = std::clamp(sampleRate, 8000, 384000);
    channels_ = std::clamp(channels, 1, 8);
    // ~40 ms grain, ~10 ms overlap, ~15 ms similarity search
    winLen_ = std::clamp(static_cast<int>(sampleRate_ * 0.040), 256, 8192);
    overlapLen_ = std::clamp(winLen_ / 4, 64, 2048);
    seekLen_ = std::clamp(static_cast<int>(sampleRate_ * 0.015), 64, 3072);

    hann_.resize(static_cast<size_t>(overlapLen_));
    for (int i = 0; i < overlapLen_; ++i) {
        hann_[i] = static_cast<float>(0.5 * (1.0 - std::cos(kPi * static_cast<double>(i) / static_cast<double>(overlapLen_))));
    }
    reset();
}

void AuraTimeStretch::setParameters(float speed, float pitch) {
    speed_ = std::isfinite(speed) ? std::clamp(speed, 0.25f, 4.0f) : 1.0f;
    pitch_ = std::isfinite(pitch) ? std::clamp(pitch, 0.5f, 2.0f) : 1.0f;
}

void AuraTimeStretch::reset() {
    inputBuf_.clear();
    prevTail_.assign(static_cast<size_t>(overlapLen_) * static_cast<size_t>(channels_), 0.0f);
    pitchHist_.assign(static_cast<size_t>(4) * static_cast<size_t>(channels_), 0.0f);
    pitchPhase_ = 0.0;
    inputPosFrac_ = 0.0;
    hasTail_ = false;
}

bool AuraTimeStretch::isPassThrough() const {
    return std::abs(speed_ - 1.0f) < 0.001f && std::abs(pitch_ - 1.0f) < 0.001f;
}

int AuraTimeStretch::findBestOverlap(int searchStart, int searchEnd, int overlapLen) const {
    if (!hasTail_ || searchEnd <= searchStart) return searchStart;
    const int ch = channels_;
    const int stride = (overlapLen > 512) ? 2 : 1;
    int bestPos = searchStart;
    double bestScore = -1e30;

    for (int pos = searchStart; pos <= searchEnd; pos += stride) {
        double corr = 0.0;
        double energy = 1e-9;
        for (int i = 0; i < overlapLen; i += stride) {
            const float* a = prevTail_.data() + static_cast<size_t>(i) * ch;
            const float* b = inputBuf_.data() + static_cast<size_t>(pos + i) * ch;
            for (int c = 0; c < ch; ++c) {
                corr += static_cast<double>(a[c]) * static_cast<double>(b[c]);
                energy += static_cast<double>(b[c]) * static_cast<double>(b[c]);
            }
        }
        const double score = corr / std::sqrt(energy);
        if (score > bestScore) {
            bestScore = score;
            bestPos = pos;
        }
    }
    return bestPos;
}

void AuraTimeStretch::emitGrain(int grainStart, int grainLen, std::vector<float>& out) {
    const int ch = channels_;
    const int hop = grainLen - overlapLen_;
    const size_t baseOut = out.size();
    out.resize(baseOut + static_cast<size_t>(hop) * static_cast<size_t>(ch));

    // Blend overlap head with previous tail
    for (int i = 0; i < overlapLen_; ++i) {
        const float wIn = hasTail_ ? hann_[i] : 1.0f;
        const float wPrev = 1.0f - wIn;
        const float* src = inputBuf_.data() + static_cast<size_t>(grainStart + i) * ch;
        const float* tail = prevTail_.data() + static_cast<size_t>(i) * ch;
        float* dst = out.data() + baseOut + static_cast<size_t>(i) * ch;
        for (int c = 0; c < ch; ++c) {
            dst[c] = src[c] * wIn + tail[c] * wPrev;
        }
    }
    // Copy middle body
    const int mid = hop - overlapLen_;
    if (mid > 0) {
        std::memcpy(
            out.data() + baseOut + static_cast<size_t>(overlapLen_) * ch,
            inputBuf_.data() + static_cast<size_t>(grainStart + overlapLen_) * ch,
            static_cast<size_t>(mid) * static_cast<size_t>(ch) * sizeof(float)
        );
    }
    // Save new tail
    std::memcpy(
        prevTail_.data(),
        inputBuf_.data() + static_cast<size_t>(grainStart + hop) * ch,
        static_cast<size_t>(overlapLen_) * static_cast<size_t>(ch) * sizeof(float)
    );
    hasTail_ = true;
}

int AuraTimeStretch::process(const float* in, int inFrames, std::vector<float>& out) {
    out.clear();
    if (!in || inFrames <= 0) return 0;
    const int ch = channels_;

    if (isPassThrough()) {
        out.assign(in, in + static_cast<size_t>(inFrames) * static_cast<size_t>(ch));
        return inFrames;
    }

    // Apply pitch shifting via rate resampling first, then compensate tempo with WSOLA.
    const float effectiveTempo = speed_ / pitch_;
    const bool needsPitch = std::abs(pitch_ - 1.0f) >= 0.001f;

    std::vector<float> pitched;
    const float* stageIn = in;
    int stageFrames = inFrames;

    if (needsPitch) {
        const int totalAvail = 4 + inFrames;
        double p = pitchPhase_;
        while (true) {
            const int base = static_cast<int>(std::floor(p));
            if (base + 3 >= totalAvail) break;
            const float frac = static_cast<float>(p - static_cast<double>(base));
            const size_t idx = pitched.size();
            pitched.resize(idx + static_cast<size_t>(ch));
            for (int c = 0; c < ch; ++c) {
                auto at = [&](int k) -> float {
                    if (k < 4) return pitchHist_[static_cast<size_t>(k) * ch + c];
                    return in[static_cast<size_t>(k - 4) * ch + c];
                };
                pitched[idx + c] = cubicSample(at(base), at(base + 1), at(base + 2), at(base + 3), frac);
            }
            p += static_cast<double>(pitch_);
        }
        if (inFrames >= 4) {
            std::memcpy(pitchHist_.data(), in + static_cast<size_t>(inFrames - 4) * ch, 4u * ch * sizeof(float));
        } else {
            const int keep = 4 - inFrames;
            std::memmove(pitchHist_.data(), pitchHist_.data() + static_cast<size_t>(inFrames) * ch, static_cast<size_t>(keep) * ch * sizeof(float));
            std::memcpy(pitchHist_.data() + static_cast<size_t>(keep) * ch, in, static_cast<size_t>(inFrames) * ch * sizeof(float));
        }
        pitchPhase_ = std::max(0.0, p - static_cast<double>(inFrames));
        stageIn = pitched.data();
        stageFrames = static_cast<int>(pitched.size()) / ch;
        if (stageFrames <= 0) return 0;
    }

    if (std::abs(effectiveTempo - 1.0f) < 0.001f) {
        out.assign(stageIn, stageIn + static_cast<size_t>(stageFrames) * static_cast<size_t>(ch));
        return stageFrames;
    }

    inputBuf_.insert(inputBuf_.end(), stageIn, stageIn + static_cast<size_t>(stageFrames) * static_cast<size_t>(ch));
    const int hopOut = winLen_ - overlapLen_;
    const double nominalStep = static_cast<double>(hopOut) * static_cast<double>(effectiveTempo);
    const int requiredFrames = winLen_ + seekLen_ + 16;

    int totalInputFrames = static_cast<int>(inputBuf_.size()) / ch;
    while (totalInputFrames - static_cast<int>(std::floor(inputPosFrac_)) >= requiredFrames) {
        const int nominalStart = static_cast<int>(std::floor(inputPosFrac_));
        const int searchEnd = std::min(nominalStart + seekLen_, totalInputFrames - winLen_);
        const int chosen = findBestOverlap(nominalStart, searchEnd, overlapLen_);
        emitGrain(chosen, winLen_, out);
        inputPosFrac_ += nominalStep;

        // Compact consumed input periodically to keep memory bounded
        const int drop = static_cast<int>(std::floor(inputPosFrac_));
        if (drop > winLen_ * 2) {
            inputBuf_.erase(inputBuf_.begin(), inputBuf_.begin() + static_cast<size_t>(drop) * ch);
            inputPosFrac_ -= static_cast<double>(drop);
            totalInputFrames -= drop;
        }
    }

    return static_cast<int>(out.size()) / ch;
}

} // namespace aura
