package btm.m.auraplayer.auramix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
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
 * Zero-allocation gentle 2nd-order Butterworth sweeping DJ filter for `FILTER_SWEEP` transitions.
 *
 * Outgoing tracks warm down via a sweeping LPF (`18 kHz -> 700 Hz`), while incoming tracks bloom
 * in via a sweeping HPF (`650 Hz -> 25 Hz`). Coefficients refresh at most every 64 frames or when
 * cutoff changes > 1%, and endpoints blend seamlessly to pure dry signal (zero phase shift).
 */
class SweepingDjFilter(private val sampleRate: Int, channels: Int = 2) {
    private val chCount = channels.coerceAtLeast(1)
    private val lpf = DynamicBiquad(chCount)
    private val hpf = DynamicBiquad(chCount)
    private var lastLpfFreq = -1.0
    private var lastHpfFreq = -1.0
    private var framesSinceLpfUpdate = 64
    private var framesSinceHpfUpdate = 64

    fun reset() {
        lpf.reset()
        hpf.reset()
        lastLpfFreq = -1.0
        lastHpfFreq = -1.0
        framesSinceLpfUpdate = 64
        framesSinceHpfUpdate = 64
    }

    /**
     * Applies a sweeping low-pass filter to the outgoing track.
     * [amount] in `[0.0, 1.0]`: `0.0` = exact dry, `1.0` = warmed down to 700 Hz.
     */
    fun processOutgoingLowPass(x: Double, channel: Int, amount: Double): Double {
        val a = amount.coerceIn(0.0, 1.0)
        if (a <= 0.001) return x
        val ch = channel.coerceIn(0, chCount - 1)
        val freq = (18_000.0 * exp(ln(700.0 / 18_000.0) * a)).coerceIn(700.0, sampleRate * 0.44)
        if (ch == 0) {
            framesSinceLpfUpdate++
            if (lastLpfFreq <= 0.0 || (framesSinceLpfUpdate >= 64 && abs(freq - lastLpfFreq) / lastLpfFreq > 0.01)) {
                lpf.setLowPass(freq, sampleRate)
                lastLpfFreq = freq
                framesSinceLpfUpdate = 0
            }
        }
        val wet = lpf.process(x, ch)
        return if (a < 0.08) {
            val w = a / 0.08
            x * (1.0 - w) + wet * w
        } else {
            wet
        }
    }

    /**
     * Applies a sweeping high-pass filter to the incoming track.
     * [amount] in `[0.0, 1.0]`: `1.0` = thinned to 650 Hz, `0.0` = exact dry (25 Hz wide open).
     */
    fun processIncomingHighPass(x: Double, channel: Int, amount: Double): Double {
        val a = amount.coerceIn(0.0, 1.0)
        if (a <= 0.001) return x
        val ch = channel.coerceIn(0, chCount - 1)
        val freq = (25.0 * exp(ln(650.0 / 25.0) * a)).coerceIn(25.0, sampleRate * 0.44)
        if (ch == 0) {
            framesSinceHpfUpdate++
            if (lastHpfFreq <= 0.0 || (framesSinceHpfUpdate >= 64 && abs(freq - lastHpfFreq) / lastHpfFreq > 0.01)) {
                hpf.setHighPass(freq, sampleRate)
                lastHpfFreq = freq
                framesSinceHpfUpdate = 0
            }
        }
        val wet = hpf.process(x, ch)
        return if (a < 0.08) {
            val w = a / 0.08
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

        fun setLowPass(freqHz: Double, sr: Int) {
            val w = 2.0 * PI * freqHz.coerceAtMost(sr * 0.44) / sr.coerceAtLeast(1)
            val cs = cos(w)
            val alpha = sin(w) / (2.0 * BUTTERWORTH_Q)
            val a0 = 1.0 + alpha
            b0 = ((1.0 - cs) * 0.5) / a0
            b1 = (1.0 - cs) / a0
            b2 = b0
            a1 = (-2.0 * cs) / a0
            a2 = (1.0 - alpha) / a0
        }

        fun setHighPass(freqHz: Double, sr: Int) {
            val w = 2.0 * PI * freqHz.coerceAtMost(sr * 0.44) / sr.coerceAtLeast(1)
            val cs = cos(w)
            val alpha = sin(w) / (2.0 * BUTTERWORTH_Q)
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
                val swapHalf = 0.14
                val swapP = ((p - (swapCenter - swapHalf)) / (swapHalf * 2.0)).coerceIn(0.0, 1.0)
                val (lowOut, lowIn) = CrossfadeCurve.gains(swapP)
                val (eqOut, eqIn) = CrossfadeCurve.gains(p)

                val midDip = 1.0 - (if (harmonicScore < 0.55) 0.22 else 0.08) * sin(p * PI)

                val highInP = smoothStep(0.0, 0.78, p)
                val highOutP = smoothStep(0.22, 1.0, p)
                var highIn = sin(highInP * PI * 0.5)
                var highOut = cos(highOutP * PI * 0.5)
                val highSumSq = highOut * highOut + highIn * highIn
                if (highSumSq > 1.12) {
                    val norm = sqrt(1.12 / highSumSq)
                    highOut *= norm
                    highIn *= norm
                }

                DualBandGains(
                    outGains = BandGains(lowOut, eqOut * midDip, highOut),
                    inGains = BandGains(lowIn, eqIn * midDip, highIn),
                )
            }
            MixEqProfile.FILTER_SWEEP -> {
                // Staggered equal-power 3-band curves keep perceived energy steady mid-mix:
                // incoming highs/air bloom first, bass arrives smoothly after mids open up.
                val outHigh = cos(smoothStep(0.04, 0.72, p) * PI * 0.5)
                val inHigh = sin(smoothStep(0.0, 0.68, p) * PI * 0.5)
                val outMid = cos(smoothStep(0.12, 0.90, p) * PI * 0.5)
                val inMid = sin(smoothStep(0.10, 0.88, p) * PI * 0.5)
                val outLow = cos(smoothStep(0.26, 0.96, p) * PI * 0.5)
                val inLow = sin(smoothStep(0.24, 0.94, p) * PI * 0.5)
                val midDip = 1.0 - (if (harmonicScore < 0.55) 0.16 else 0.06) * sin(p * PI)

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
