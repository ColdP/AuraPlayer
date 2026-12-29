package btm.m.auraplayer.auramix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Gains applied to a single deck's 3-band Linkwitz-Riley isolator during a transition.
 */
data class BandGains(
    val low: Double,
    val mid: Double,
    val high: Double,
)

data class DualBandGains(
    val outGains: BandGains,
    val inGains: BandGains,
)

/**
 * 3-band Linkwitz-Riley 4th-order (LR4) isolator split at 220 Hz and 2,800 Hz.
 *
 * Uses cascaded Butterworth 2nd-order low-pass/high-pass filters so that when
 * `(low, mid, high) = (1.0, 1.0, 1.0)`, the magnitude sum is mathematically flat (0 dB).
 * Zero allocations in [processSample].
 */
class ThreeBandIsolator(sampleRate: Int, channels: Int = 2) {
    private val chCount = channels.coerceAtLeast(1)

    // Split 1: Low (<220 Hz) vs High+Mid (>220 Hz)
    private val lpLow1 = CascadedBiquad(lowPassCoeffs(LOW_CROSSOVER_HZ, sampleRate), chCount)
    private val lpLow2 = CascadedBiquad(lowPassCoeffs(LOW_CROSSOVER_HZ, sampleRate), chCount)
    private val hpLow1 = CascadedBiquad(highPassCoeffs(LOW_CROSSOVER_HZ, sampleRate), chCount)
    private val hpLow2 = CascadedBiquad(highPassCoeffs(LOW_CROSSOVER_HZ, sampleRate), chCount)

    // Split 2: Mid (220..2800 Hz) vs High (>2800 Hz)
    private val lpHigh1 = CascadedBiquad(lowPassCoeffs(HIGH_CROSSOVER_HZ, sampleRate), chCount)
    private val lpHigh2 = CascadedBiquad(lowPassCoeffs(HIGH_CROSSOVER_HZ, sampleRate), chCount)
    private val hpHigh1 = CascadedBiquad(highPassCoeffs(HIGH_CROSSOVER_HZ, sampleRate), chCount)
    private val hpHigh2 = CascadedBiquad(highPassCoeffs(HIGH_CROSSOVER_HZ, sampleRate), chCount)

    var lastMid: Double = 0.0
        private set
    var lastHigh: Double = 0.0
        private set

    fun reset() {
        lpLow1.reset(); lpLow2.reset()
        hpLow1.reset(); hpLow2.reset()
        lpHigh1.reset(); lpHigh2.reset()
        hpHigh1.reset(); hpHigh2.reset()
        lastMid = 0.0
        lastHigh = 0.0
    }

    fun processSample(x: Double, channel: Int, lowGain: Double, midGain: Double, highGain: Double): Double {
        val ch = channel.coerceIn(0, chCount - 1)
        val low = lpLow2.process(lpLow1.process(x, ch), ch)
        val rest = hpLow2.process(hpLow1.process(x, ch), ch)
        val mid = lpHigh2.process(lpHigh1.process(rest, ch), ch)
        val high = hpHigh2.process(hpHigh1.process(rest, ch), ch)
        lastMid = mid
        lastHigh = high
        return low * lowGain + mid * midGain + high * highGain
    }

    private class CascadedBiquad(coeffs: DoubleArray, channels: Int) {
        private val b0 = coeffs[0]
        private val b1 = coeffs[1]
        private val b2 = coeffs[2]
        private val a1 = coeffs[3]
        private val a2 = coeffs[4]
        private val z1 = DoubleArray(channels)
        private val z2 = DoubleArray(channels)

        fun reset() {
            z1.fill(0.0)
            z2.fill(0.0)
        }

        fun process(x: Double, ch: Int): Double {
            val y = b0 * x + z1[ch]
            val nz1 = b1 * x - a1 * y + z2[ch]
            val nz2 = b2 * x - a2 * y
            z1[ch] = if (abs(nz1) < 1e-24) 0.0 else nz1
            z2[ch] = if (abs(nz2) < 1e-24) 0.0 else nz2
            return y
        }
    }

    companion object {
        const val LOW_CROSSOVER_HZ = 220.0
        const val HIGH_CROSSOVER_HZ = 2_800.0
        private val BUTTERWORTH_Q = 1.0 / sqrt(2.0)

        private fun lowPassCoeffs(freqHz: Double, sr: Int): DoubleArray {
            val w = 2.0 * PI * freqHz.coerceAtMost(sr * 0.44) / sr.coerceAtLeast(1)
            val cs = cos(w)
            val alpha = sin(w) / (2.0 * BUTTERWORTH_Q)
            val b0 = (1.0 - cs) * 0.5
            val b1 = 1.0 - cs
            val b2 = (1.0 - cs) * 0.5
            val a0 = 1.0 + alpha
            val a1 = -2.0 * cs
            val a2 = 1.0 - alpha
            return doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        }

        private fun highPassCoeffs(freqHz: Double, sr: Int): DoubleArray {
            val w = 2.0 * PI * freqHz.coerceAtMost(sr * 0.44) / sr.coerceAtLeast(1)
            val cs = cos(w)
            val alpha = sin(w) / (2.0 * BUTTERWORTH_Q)
            val b0 = (1.0 + cs) * 0.5
            val b1 = -(1.0 + cs)
            val b2 = (1.0 + cs) * 0.5
            val a0 = 1.0 + alpha
            val a1 = -2.0 * cs
            val a2 = 1.0 - alpha
            return doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        }
    }
}

/**
 * Zero-allocation resonant Pioneer DJM-style sweeping DJ filter for `BASS_SWAP` and `FILTER_SWEEP`.
 *
 * Uses a 2nd-order biquad whose Q dynamically blooms from flat Butterworth (`0.707`) at endpoints
 * to a smooth musical resonance peak (`~1.60`) mid-sweep with automatic peak gain compensation.
 *  - Outgoing High-Pass Wash (`35 Hz -> 2,600 Hz`): lifts Track A weightlessly off the beat.
 *  - Outgoing Warm Low-Pass (`18 kHz -> 420 Hz`): darkens Track A smoothly when desired.
 *  - Incoming Opening High-Pass (`1,100 Hz -> 25 Hz`): introduces Track B crisp & rhythmic before
 *    opening wide into full bass impact on the drop.
 */
class SweepingDjFilter(private val sampleRate: Int, channels: Int = 2) {
    private val chCount = channels.coerceAtLeast(1)
    private val lpf = DynamicBiquad(chCount)
    private val hpf = DynamicBiquad(chCount)
    private var lastLpfFreq = -1.0
    private var lastLpfQ = -1.0
    private var lastHpfFreq = -1.0
    private var lastHpfQ = -1.0
    private var framesSinceLpfUpdate = 64
    private var framesSinceHpfUpdate = 64

    fun reset() {
        lpf.reset()
        hpf.reset()
        lastLpfFreq = -1.0
        lastLpfQ = -1.0
        lastHpfFreq = -1.0
        lastHpfQ = -1.0
        framesSinceLpfUpdate = 64
        framesSinceHpfUpdate = 64
    }

    /**
     * Applies a resonant sweeping low-pass filter to the outgoing track.
     * [amount] in `[0.0, 1.0]`: `0.0` = exact dry, `1.0` = warmed down to 420 Hz.
     */
    fun processOutgoingLowPass(x: Double, channel: Int, amount: Double): Double {
        val a = amount.coerceIn(0.0, 1.0)
        if (a <= 0.001) return x
        val ch = channel.coerceIn(0, chCount - 1)
        val freq = (18_000.0 * exp(ln(420.0 / 18_000.0) * a)).coerceIn(420.0, sampleRate * 0.44)
        val q = BUTTERWORTH_Q + 0.85 * sin(a * PI)
        if (ch == 0) {
            framesSinceLpfUpdate++
            val freqMoved = lastLpfFreq <= 0.0 || abs(freq - lastLpfFreq) / lastLpfFreq > 0.01
            val qMoved = lastLpfQ <= 0.0 || abs(q - lastLpfQ) > 0.04
            if (lastLpfFreq <= 0.0 || (framesSinceLpfUpdate >= 48 && (freqMoved || qMoved))) {
                lpf.setLowPass(freq, sampleRate, q)
                lastLpfFreq = freq
                lastLpfQ = q
                framesSinceLpfUpdate = 0
            }
        }
        val wet = lpf.process(x, ch) * (1.0 / (1.0 + 0.14 * (q - BUTTERWORTH_Q)))
        return if (a < 0.06) {
            val w = a / 0.06
            x * (1.0 - w) + wet * w
        } else {
            wet
        }
    }

    /**
     * Applies a resonant DJ Color-FX high-pass wash to the outgoing track (`35 Hz -> 2,600 Hz`),
     * lifting drums and lows cleanly out of Track B's way into an airy shimmer.
     * [amount] in `[0.0, 1.0]`: `0.0` = exact dry, `1.0` = washed up to 2,600 Hz.
     */
    fun processOutgoingHighPass(x: Double, channel: Int, amount: Double): Double {
        val a = amount.coerceIn(0.0, 1.0)
        if (a <= 0.001) return x
        val ch = channel.coerceIn(0, chCount - 1)
        val freq = (35.0 * exp(ln(2_600.0 / 35.0) * a)).coerceIn(35.0, sampleRate * 0.44)
        val q = BUTTERWORTH_Q + 0.90 * sin(a * PI)
        if (ch == 0) {
            framesSinceHpfUpdate++
            val freqMoved = lastHpfFreq <= 0.0 || abs(freq - lastHpfFreq) / lastHpfFreq > 0.01
            val qMoved = lastHpfQ <= 0.0 || abs(q - lastHpfQ) > 0.04
            if (lastHpfFreq <= 0.0 || (framesSinceHpfUpdate >= 48 && (freqMoved || qMoved))) {
                hpf.setHighPass(freq, sampleRate, q)
                lastHpfFreq = freq
                lastHpfQ = q
                framesSinceHpfUpdate = 0
            }
        }
        val wet = hpf.process(x, ch) * (1.0 / (1.0 + 0.14 * (q - BUTTERWORTH_Q)))
        return if (a < 0.06) {
            val w = a / 0.06
            x * (1.0 - w) + wet * w
        } else {
            wet
        }
    }

    /**
     * Applies a resonant opening high-pass filter to the incoming track.
     * [amount] in `[0.0, 1.0]`: `1.0` = crisp & thinned at 1,100 Hz, `0.0` = exact dry (25 Hz wide open).
     */
    fun processIncomingHighPass(x: Double, channel: Int, amount: Double): Double {
        val a = amount.coerceIn(0.0, 1.0)
        if (a <= 0.001) return x
        val ch = channel.coerceIn(0, chCount - 1)
        val freq = (25.0 * exp(ln(1_100.0 / 25.0) * a)).coerceIn(25.0, sampleRate * 0.44)
        val q = BUTTERWORTH_Q + 0.75 * sin(a * PI)
        if (ch == 0) {
            framesSinceHpfUpdate++
            val freqMoved = lastHpfFreq <= 0.0 || abs(freq - lastHpfFreq) / lastHpfFreq > 0.01
            val qMoved = lastHpfQ <= 0.0 || abs(q - lastHpfQ) > 0.04
            if (lastHpfFreq <= 0.0 || (framesSinceHpfUpdate >= 48 && (freqMoved || qMoved))) {
                hpf.setHighPass(freq, sampleRate, q)
                lastHpfFreq = freq
                lastHpfQ = q
                framesSinceHpfUpdate = 0
            }
        }
        val wet = hpf.process(x, ch) * (1.0 / (1.0 + 0.14 * (q - BUTTERWORTH_Q)))
        return if (a < 0.06) {
            val w = a / 0.06
            x * (1.0 - w) + wet * w
        } else {
            wet
        }
    }

    private class DynamicBiquad(channels: Int) {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private val z1 = DoubleArray(channels)
        private val z2 = DoubleArray(channels)

        fun reset() {
            z1.fill(0.0)
            z2.fill(0.0)
        }

        fun setLowPass(freqHz: Double, sr: Int, q: Double = BUTTERWORTH_Q) {
            val w = 2.0 * PI * freqHz.coerceAtMost(sr * 0.44) / sr.coerceAtLeast(1)
            val cs = cos(w)
            val alpha = sin(w) / (2.0 * q.coerceIn(0.5, 3.0))
            val a0 = 1.0 + alpha
            b0 = ((1.0 - cs) * 0.5) / a0
            b1 = (1.0 - cs) / a0
            b2 = b0
            a1 = (-2.0 * cs) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun setHighPass(freqHz: Double, sr: Int, q: Double = BUTTERWORTH_Q) {
            val w = 2.0 * PI * freqHz.coerceAtMost(sr * 0.44) / sr.coerceAtLeast(1)
            val cs = cos(w)
            val alpha = sin(w) / (2.0 * q.coerceIn(0.5, 3.0))
            val a0 = 1.0 + alpha
            b0 = ((1.0 + cs) * 0.5) / a0
            b1 = (-(1.0 + cs)) / a0
            b2 = b0
            a1 = (-2.0 * cs) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun process(x: Double, ch: Int): Double {
            val y = b0 * x + z1[ch]
            val nz1 = b1 * x - a1 * y + z2[ch]
            val nz2 = b2 * x - a2 * y
            z1[ch] = if (abs(nz1) < 1e-24) 0.0 else nz1
            z2[ch] = if (abs(nz2) < 1e-24) 0.0 else nz2
            return y
        }
    }

    companion object {
        private val BUTTERWORTH_Q = 1.0 / sqrt(2.0)
    }
}

/**
 * Zero-allocation beat-synced stereo ping-pong feedback DJ Echo-Out inspired by Pioneer DJM
 * Beat FX Echo and `automix-engine/stem_transition.py:vocal_echo`.
 *
 * Uses cross-channel ping-pong feedback (`L -> R -> L`) at 1/2-beat & 1-beat musical delays
 * with band-limited feedback coloring (260 Hz HPF + 3.6 kHz warm tape LPF) so outgoing vocals
 * and synth melodies echo rhythmically across the stereo field before tapering cleanly to 0.0 by `p = 0.99`.
 */
class BeatSyncEchoTail(private val sampleRate: Int, channels: Int = 2) {
    private val chCount = channels.coerceIn(1, 2)
    private val sr = sampleRate.coerceAtLeast(8_000)
    private val maxDelayFrames = ((sr * 3) / 2).coerceAtLeast(1)
    private val ringL = FloatArray(maxDelayFrames)
    private val ringR = FloatArray(maxDelayFrames)
    private var writePos = 0
    private var lpStateL = 0.0
    private var lpStateR = 0.0
    private var hpStateL = 0.0
    private var hpStateR = 0.0
    private val lpPole = exp(-2.0 * PI * 3_600.0 / sr)
    private val hpPole = exp(-2.0 * PI * 260.0 / sr)
    private var delayHalfBeatFrames = ((sr * 0.25).roundToInt()).coerceIn(1, maxDelayFrames - 1)
    private var delayOneBeatFrames = ((sr * 0.50).roundToInt()).coerceIn(1, maxDelayFrames - 1)

    fun reset(bpm: Double? = null) {
        ringL.fill(0f)
        ringR.fill(0f)
        writePos = 0
        lpStateL = 0.0
        lpStateR = 0.0
        hpStateL = 0.0
        hpStateR = 0.0
        val effectiveBpm = (bpm ?: 116.0).coerceIn(68.0, 175.0)
        val beatFrames = (sr * 60.0 / effectiveBpm).roundToInt()
        delayHalfBeatFrames = (beatFrames / 2).coerceIn(1, maxDelayFrames - 1)
        delayOneBeatFrames = min(maxDelayFrames - 1, beatFrames.coerceAtLeast(1))
    }

    /**
     * Feeds Track A's mid+high signal into the ping-pong feedback buffer and returns the wet echo
     * contribution for [channel]. [intensity] scales send/feedback (`1.0` for `BASS_SWAP`, `1.35` for
     * `FILTER_SWEEP` Echo-Out Drop). Tapers smoothly to exact `0.0` at `progress >= 0.99`.
     */
    fun processAndFeed(
        midHighSample: Double,
        channel: Int,
        progress: Double,
        vocalOutEndProgress: Double,
        intensity: Double = 1.0,
    ): Double {
        val p = progress.coerceIn(0.0, 1.0)
        val scale = intensity.coerceIn(0.4, 1.6)
        val isWashMode = scale > 1.15
        val inputGate = if (isWashMode) {
            smoothStep(0.14, 0.26, p) * (1.0 - smoothStep(0.56, 0.72, p))
        } else {
            smoothStep(vocalOutEndProgress - 0.16, vocalOutEndProgress - 0.04, p) *
                (1.0 - smoothStep(vocalOutEndProgress + 0.08, vocalOutEndProgress + 0.18, p))
        }
        val wetTailFade = 1.0 - smoothStep(0.84, 0.99, p)
        val sendGain = if (isWashMode) 0.44 else 0.34
        val feedbackGain = if (isWashMode) 0.45 else 0.36
        val wetLevel = if (isWashMode) 0.88 else 0.72

        val dHalfIdx = (writePos - delayHalfBeatFrames + maxDelayFrames) % maxDelayFrames
        val dOneIdx = (writePos - delayOneBeatFrames + maxDelayFrames) % maxDelayFrames
        val wetOut = if (channel == 0) {
            // Left reads half-beat from L + full-beat ping-pong from R for wide club bounce.
            val delayed = ringL[dHalfIdx] * 0.62 + ringR[dOneIdx] * 0.55
            lpStateL = delayed * (1.0 - lpPole) + lpStateL * lpPole
            hpStateL = lpStateL * (1.0 - hpPole) + hpStateL * hpPole
            val colored = lpStateL - hpStateL
            val writeVal = tanh(midHighSample * inputGate * sendGain + colored * feedbackGain)
            ringL[writePos] = writeVal.toFloat()
            colored
        } else {
            // Right reads half-beat ping-pong from L + full-beat from R.
            val delayed = ringL[dHalfIdx] * 0.55 + ringR[dOneIdx] * 0.62
            lpStateR = delayed * (1.0 - lpPole) + lpStateR * lpPole
            hpStateR = lpStateR * (1.0 - hpPole) + hpStateR * hpPole
            val colored = lpStateR - hpStateR
            val writeVal = tanh(midHighSample * inputGate * sendGain + colored * feedbackGain)
            ringR[writePos] = writeVal.toFloat()
            colored
        }
        if (chCount == 1 || channel == 1) {
            writePos = (writePos + 1) % maxDelayFrames
        }
        return wetOut * wetLevel * wetTailFade
    }

    private fun smoothStep(edge0: Double, edge1: Double, x: Double): Double {
        val span = (edge1 - edge0).coerceAtLeast(1e-6)
        val t = ((x - edge0) / span).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }
}

/**
 * Lightweight zero-allocation real-time RMS loudness contour leveler inspired by
 * `automix-engine/stem_transition.py:smooth_loudness_control`.
 * Compares mixed RMS against an interpolated target between Track A & Track B, bounded to `[-2.5 dB, +3.0 dB]`,
 * with sinusoidal edge tapers returning exact unity `1.0` at `p = 0.0` and `p = 1.0`.
 */
class AutoMixLoudnessLeveler(sampleRate: Int) {
    private val sr = sampleRate.coerceAtLeast(8_000)
    private val rmsPole = exp(-1.0 / (sr * 0.200))
    private val gainPole = exp(-1.0 / (sr * 0.120))
    private val minGain = 10.0.pow(-2.5 / 20.0)
    private val maxGain = 10.0.pow(3.0 / 20.0)
    private var envSq = 0.02
    private var currentGain = 1.0
    private var startRms = 0.14
    private var endRms = 0.14

    fun reset(trackARms: Double = 0.14, trackBRms: Double = 0.14) {
        startRms = trackARms.coerceIn(0.02, 0.70)
        endRms = trackBRms.coerceIn(0.02, 0.70)
        envSq = startRms * startRms
        currentGain = 1.0
    }

    fun nextGain(mixedPowerSq: Double, progress: Double): Double {
        val p = progress.coerceIn(0.0, 1.0)
        if (p <= 0.001 || p >= 0.999) {
            currentGain = 1.0
            return 1.0
        }
        envSq = mixedPowerSq.coerceIn(0.0, 4.0) * (1.0 - rmsPole) + envSq * rmsPole
        val curRms = sqrt(envSq).coerceAtLeast(0.015)
        val targetRms = startRms + (endRms - startRms) * p
        val desired = (targetRms / curRms).coerceIn(minGain, maxGain)
        currentGain = desired * (1.0 - gainPole) + currentGain * gainPole

        val edgeIn = if (p < 0.08) {
            val s = sin((p / 0.08) * PI * 0.5)
            s * s
        } else {
            1.0
        }
        val edgeOut = if (p > 0.92) {
            val s = sin(((1.0 - p) / 0.08) * PI * 0.5)
            s * s
        } else {
            1.0
        }
        val taper = edgeIn * edgeOut
        return 1.0 + (currentGain - 1.0) * taper
    }
}

/**
 * Evaluates smooth DJ-style 3-band EQ transition curves and transparent soft-knee limiting.
 */
object MixChannelDsp {
    fun gains(
        profile: MixEqProfile,
        progress: Double,
        bassSwapProgress: Double = 0.50,
        harmonicScore: Double = 0.65,
        cueProgress: Double = bassSwapProgress,
        vocalOutEndProgress: Double = 0.65,
    ): DualBandGains {
        val p = progress.coerceIn(0.0, 1.0)
        return when (profile) {
            MixEqProfile.NONE -> DualBandGains(
                outGains = BandGains(1.0 - p, 1.0 - p, 1.0 - p),
                inGains = BandGains(p, p, p),
            )
            MixEqProfile.EQUAL_POWER -> {
                val (gOut, gIn) = CrossfadeCurve.gains(p)
                DualBandGains(
                    outGains = BandGains(gOut, gOut, gOut),
                    inGains = BandGains(gIn, gIn, gIn),
                )
            }
            MixEqProfile.BASS_SWAP -> {
                // Crisp downbeat-snapped DJ Bass Kill & Drop: Track A holds 100% sub-bass until
                // ~1.5 beats before cueProgress, then swaps cleanly to Track B right on Beat 1.
                val swapCenter = cueProgress.coerceIn(0.25, 0.75)
                val swapHalf = 0.08
                val swapP = ((p - (swapCenter - swapHalf)) / (swapHalf * 2.0)).coerceIn(0.0, 1.0)
                val (lowOut, lowIn) = CrossfadeCurve.gains(swapP)

                // Asymmetric vocal-safe role staging: protect Track A's vocals until vocalOutEnd,
                // keep Track B's mids tucked behind A before the drop, then surge Track B into focus.
                val vEnd = vocalOutEndProgress.coerceIn(0.45, 0.80)
                val outMidBase = if (p <= vEnd) {
                    val t = smoothStep(0.18, vEnd, p)
                    1.0 - 0.14 * t
                } else {
                    0.86 * cos(smoothStep(vEnd, 0.96, p) * PI * 0.5)
                }
                val inMidBase = if (p <= swapCenter - 0.04) {
                    0.36 * sin(smoothStep(0.0, (swapCenter - 0.04).coerceAtLeast(0.15), p) * PI * 0.5)
                } else {
                    0.36 + 0.64 * sin(smoothStep(swapCenter - 0.04, min(1.0, swapCenter + 0.18), p) * PI * 0.5)
                }
                val midDip = 1.0 - (if (harmonicScore < 0.55) 0.18 else 0.05) * sin(p * PI)

                // Track B's percussive hi-hats weave in early over Track A's groove before the bass drop.
                val highInP = smoothStep(0.0, (swapCenter + 0.16).coerceIn(0.45, 0.80), p)
                val highOutP = smoothStep((swapCenter - 0.10).coerceAtLeast(0.15), 0.95, p)
                var highIn = sin(highInP * PI * 0.5)
                var highOut = cos(highOutP * PI * 0.5)
                val highSumSq = highOut * highOut + highIn * highIn
                if (highSumSq > 1.10) {
                    val norm = sqrt(1.10 / highSumSq)
                    highOut *= norm
                    highIn *= norm
                }

                DualBandGains(
                    outGains = BandGains(lowOut, outMidBase * midDip, highOut),
                    inGains = BandGains(lowIn, inMidBase * midDip, highIn),
                )
            }
            MixEqProfile.FILTER_SWEEP -> {
                // DJ Filter-Wash Echo-Out -> Clean Drop: cut outgoing lows early to avoid drum clash,
                // lift outgoing mids/highs into the resonant HPF + stereo echo tail, and drop Track B cleanly.
                val cue = cueProgress.coerceIn(0.35, 0.72)
                val vEnd = vocalOutEndProgress.coerceIn(0.42, 0.78)
                val outLow = cos(smoothStep(0.12, 0.58, p) * PI * 0.5)
                val inLow = sin(smoothStep(0.30, 0.68, p) * PI * 0.5)
                val outMid = cos(smoothStep(0.16, max(0.72, min(0.88, vEnd + 0.18)), p) * PI * 0.5)
                val inMid = sin(smoothStep(0.12, max(0.68, min(0.86, cue + 0.22)), p) * PI * 0.5)
                val outHigh = cos(smoothStep(0.10, 0.78, p) * PI * 0.5)
                val inHigh = sin(smoothStep(0.02, 0.64, p) * PI * 0.5)
                val midDip = 1.0 - (if (harmonicScore < 0.55) 0.14 else 0.05) * sin(p * PI)

                DualBandGains(
                    outGains = BandGains(outLow, outMid * midDip, outHigh),
                    inGains = BandGains(inLow, inMid * midDip, inHigh),
                )
            }
        }
    }

    /** Transparent soft-knee limiter above 0.88, asymptotic ceiling 0.98. */
    fun softLimit(x: Double): Double {
        if (!x.isFinite()) return 0.0
        val ax = abs(x)
        if (ax <= 0.88) return x
        val shaped = (0.88 + 0.10 * tanh((ax - 0.88) / 0.10)).coerceAtMost(0.98)
        return if (x >= 0.0) shaped else -shaped
    }

    private fun smoothStep(edge0: Double, edge1: Double, x: Double): Double {
        val span = (edge1 - edge0).coerceAtLeast(1e-6)
        val t = ((x - edge0) / span).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }
}
