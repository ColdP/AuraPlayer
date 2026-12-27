package btm.m.auraplayer.auramix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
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

    fun reset() {
        lpLow1.reset(); lpLow2.reset()
        hpLow1.reset(); hpLow2.reset()
        lpHigh1.reset(); lpHigh2.reset()
        hpHigh1.reset(); hpHigh2.reset()
    }

    fun processSample(x: Double, channel: Int, lowGain: Double, midGain: Double, highGain: Double): Double {
        val ch = channel.coerceIn(0, chCount - 1)
        val low = lpLow2.process(lpLow1.process(x, ch), ch)
        val rest = hpLow2.process(hpLow1.process(x, ch), ch)
        val mid = lpHigh2.process(lpHigh1.process(rest, ch), ch)
        val high = hpHigh2.process(hpHigh1.process(rest, ch), ch)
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
 * Evaluates smooth DJ-style 3-band EQ transition curves and transparent soft-knee limiting.
 */
object MixChannelDsp {
    fun gains(
        profile: MixEqProfile,
        progress: Double,
        bassSwapProgress: Double = 0.50,
        harmonicScore: Double = 0.65,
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
                val swapCenter = bassSwapProgress.coerceIn(0.25, 0.75)
                val swapHalf = 0.08
                val swapP = ((p - (swapCenter - swapHalf)) / (swapHalf * 2.0)).coerceIn(0.0, 1.0)
                val (lowOut, lowIn) = CrossfadeCurve.gains(swapP)
                val (eqOut, eqIn) = CrossfadeCurve.gains(p)

                // Gently duck overlapping mids when tracks are not harmonically close
                val midDip = if (harmonicScore < 0.55) {
                    val arch = kotlin.math.sin(p * PI)
                    1.0 - 0.28 * arch
                } else {
                    1.0
                }
                val highIn = smoothStep(0.0, 0.45, p) * 0.90 + eqIn * 0.10
                val highOut = 1.0 - smoothStep(0.55, 1.0, p)

                DualBandGains(
                    outGains = BandGains(lowOut, eqOut * midDip, highOut),
                    inGains = BandGains(lowIn, eqIn * midDip, highIn),
                )
            }
            MixEqProfile.FILTER_SWEEP -> {
                // Outgoing warms down (highs roll off early, lows last longer);
                // incoming blooms up (highs/air arrive first, bass arrives smoothly mid-way).
                val outHigh = 1.0 - smoothStep(0.08, 0.65, p)
                val outMid = 1.0 - smoothStep(0.25, 0.92, p)
                val outLow = 1.0 - smoothStep(0.42, 1.0, p)

                val inHigh = smoothStep(0.0, 0.55, p)
                val inMid = smoothStep(0.18, 0.80, p)
                val inLow = smoothStep(0.35, 0.95, p)

                DualBandGains(
                    outGains = BandGains(outLow, outMid, outHigh),
                    inGains = BandGains(inLow, inMid, inHigh),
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
