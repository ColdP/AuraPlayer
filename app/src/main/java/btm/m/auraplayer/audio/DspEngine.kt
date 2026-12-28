package btm.m.auraplayer.audio

import kotlin.math.*

/** RBJ cookbook filters, transposed direct form II. Independent state for every channel. */
internal class Biquad(b: EqBand, sampleRate: Int, channels: Int) {
    private val z1 = DoubleArray(channels)
    private val z2 = DoubleArray(channels)
    private val b0: Double; private val b1: Double; private val b2: Double
    private val a1: Double; private val a2: Double
    init {
        val w = 2 * PI * b.frequency.coerceAtMost(sampleRate * .45) / sampleRate
        val cs = cos(w); val alpha = sin(w) / (2 * b.q); val a = 10.0.pow(b.gainDb / 40)
        val root = 2 * sqrt(a) * alpha
        val c = when (b.type) {
            FilterType.PEAK -> doubleArrayOf(1 + alpha * a, -2 * cs, 1 - alpha * a, 1 + alpha / a, -2 * cs, 1 - alpha / a)
            FilterType.LOW_SHELF -> doubleArrayOf(a * ((a + 1) - (a - 1) * cs + root), 2 * a * ((a - 1) - (a + 1) * cs), a * ((a + 1) - (a - 1) * cs - root), (a + 1) + (a - 1) * cs + root, -2 * ((a - 1) + (a + 1) * cs), (a + 1) + (a - 1) * cs - root)
            FilterType.HIGH_SHELF -> doubleArrayOf(a * ((a + 1) + (a - 1) * cs + root), -2 * a * ((a - 1) + (a + 1) * cs), a * ((a + 1) + (a - 1) * cs - root), (a + 1) - (a - 1) * cs + root, 2 * ((a - 1) - (a + 1) * cs), (a + 1) - (a - 1) * cs - root)
        }
        b0 = c[0] / c[3]; b1 = c[1] / c[3]; b2 = c[2] / c[3]; a1 = c[4] / c[3]; a2 = c[5] / c[3]
    }
    fun process(x: Double, channel: Int): Double {
        val y = b0 * x + z1[channel]
        z1[channel] = (b1 * x - a1 * y + z2[channel]).let { if (abs(it) < 1e-24) 0.0 else it }
        z2[channel] = (b2 * x - a2 * y).let { if (abs(it) < 1e-24) 0.0 else it }
        return y
    }

    /** Squared magnitude of this exact, sample-rate-clamped filter, without changing state. */
    fun magnitudeSquared(cosW: Double, sinW: Double): Double {
        val cos2W = 2 * cosW * cosW - 1
        val sin2W = 2 * sinW * cosW
        val nr = b0 + b1 * cosW + b2 * cos2W
        val ni = b1 * sinW + b2 * sin2W
        val dr = 1 + a1 * cosW + a2 * cos2W
        val di = a1 * sinW + a2 * sin2W
        return (nr * nr + ni * ni) / max(1e-30, dr * dr + di * di)
    }

    fun responseDb(hz: Double, sampleRate: Int): Double {
        val w = 2 * PI * hz / sampleRate
        return 10 * log10(max(1e-30, magnitudeSquared(cos(w), sin(w))))
    }
}

data class HeadroomBreakdown(
    val preampDb: Double,
    val eqPeakDb: Double,
    val widthReserveDb: Double,
    val safetyMarginDb: Double,
    val totalHeadroomDb: Double,
)

/** Shared read-only response calculations matching [DspEngine] for UI visualization. */
object DspResponseMath {
    const val REFERENCE_SAMPLE_RATE = 48000

    fun logFrequencies(count: Int, minHz: Double = 20.0, maxHz: Double = 20000.0): DoubleArray {
        val n = count.coerceAtLeast(2)
        val span = ln(maxHz / minHz)
        return DoubleArray(n) { i -> minHz * exp(span * i / (n - 1)) }
    }

    fun bandResponseDb(band: EqBand, frequenciesHz: DoubleArray, sampleRate: Int = REFERENCE_SAMPLE_RATE): FloatArray {
        val filter = Biquad(band, sampleRate, 1)
        return FloatArray(frequenciesHz.size) { i -> filter.responseDb(frequenciesHz[i], sampleRate).toFloat() }
    }

    fun combinedResponseDb(bands: List<EqBand>, frequenciesHz: DoubleArray, sampleRate: Int = REFERENCE_SAMPLE_RATE): FloatArray {
        if (bands.isEmpty()) return FloatArray(frequenciesHz.size)
        val filters = bands.map { Biquad(it, sampleRate, 1) }
        return FloatArray(frequenciesHz.size) { i ->
            val w = 2 * PI * frequenciesHz[i] / sampleRate
            val cs = cos(w); val sn = sin(w)
            filters.sumOf { 10 * log10(max(1e-30, it.magnitudeSquared(cs, sn))) }.toFloat()
        }
    }

    fun estimateEqPeakDb(bands: List<EqBand>, sampleRate: Int = REFERENCE_SAMPLE_RATE): Double {
        if (bands.none { it.gainDb != 0.0 }) return 0.0
        val filters = bands.map { Biquad(it, sampleRate, 1) }
        fun responseDb(hz: Double): Double {
            val w = 2 * PI * hz / sampleRate
            val cs = cos(w); val sn = sin(w)
            return filters.sumOf { 10 * log10(max(1e-30, it.magnitudeSquared(cs, sn))) }
        }
        var peak = max(0.0, max(responseDb(0.0), responseDb(sampleRate * .5)))
        val octaves = ln(sampleRate * .5 / 10.0)
        for (i in 0..1024) peak = max(peak, responseDb(10 * exp(octaves * i / 1024)))
        for (band in bands) peak = max(peak, responseDb(band.frequency.coerceAtMost(sampleRate * .45)))
        return peak + .1
    }

    fun headroomBreakdown(config: DspConfig, channels: Int = 2, sampleRate: Int = REFERENCE_SAMPLE_RATE): HeadroomBreakdown {
        if (config.bypass) return HeadroomBreakdown(0.0, 0.0, 0.0, 0.0, 0.0)
        val eqPeakDb = estimateEqPeakDb(config.bands, sampleRate)
        val widthReserveDb = 20 * log10(max(1.0, if (channels == 2) config.width else 1.0))
        val safetyMarginDb = 1.0
        val total = config.preampDb - eqPeakDb - widthReserveDb - safetyMarginDb
        return HeadroomBreakdown(
            preampDb = config.preampDb,
            eqPeakDb = eqPeakDb,
            widthReserveDb = widthReserveDb,
            safetyMarginDb = safetyMarginDb,
            totalHeadroomDb = total,
        )
    }

    fun saturationTransfer(input: Double, saturation: Double): Double {
        if (saturation <= 0.0) return input
        val drive = 1 + 4 * saturation
        return (1 - saturation) * input + saturation * tanh(input * drive) / drive
    }

    fun compressorOutputDb(inputDb: Double, thresholdDb: Double, ratio: Double): Double {
        if (ratio <= 1.0 || inputDb <= thresholdDb) return inputDb
        val reduction = (inputDb - thresholdDb) * (1.0 - 1.0 / ratio)
        return inputDb - reduction
    }
}

/** No sample-rate conversion, delay lines or allocations in the sample loop. Stereo operations
 * only apply to actual stereo, never arbitrarily to surround channel pairs. */
class DspEngine(val config: DspConfig, private val sampleRate: Int, private val channels: Int) {
    private val filters: Array<Biquad>
    val headroomDb: Double
    private val gain: Double
    private val safetyGain: Double
    private val attack: Double
    private val release: Double
    private val limiterAttack: Double
    private val limiterRelease: Double
    private val crossPole: Double
    private val oneMinusCrossPole: Double
    private val hasSaturation: Boolean
    private val satDry: Double
    private val satWetScale: Double
    private val satDriveOverSafety: Double
    private val hasCrossfeed: Boolean
    private val crossfeed: Double
    private val invOnePlusCrossfeed: Double
    private val hasWidth: Boolean
    private val halfWidth: Double
    private val hasCompressor: Boolean
    private val thresholdLinear: Double
    private val compSlope: Double
    private var lowL = 0.0
    private var lowR = 0.0
    private var envelope = 0.0
    private var limiterGain = 1.0
    init {
        config.validate(); require(sampleRate in 8000..384000 && channels in 1..32)
        filters = config.bands.filter { abs(it.gainDb) > 1e-9 }.map { Biquad(it, sampleRate, channels) }.toTypedArray()
        // Reserve for the combined response, rather than adding boosts at unrelated frequencies.
        // A dense response grid + band centers + 0.1 dB margin is an estimate, not a peak guarantee;
        // the final linked limiter still guards transients and high-Q custom responses.
        val eqPeakDb = estimateEqPeakDb()
        headroomDb = if (config.bypass) 0.0 else config.preampDb - eqPeakDb -
            20 * log10(max(1.0, if (channels == 2) config.width else 1.0)) - 1.0
        gain = 10.0.pow(headroomDb / 20)
        safetyGain = 10.0.pow((headroomDb - config.preampDb) / 20)
        attack = exp(-1 / (sampleRate * config.attackMs / 1000))
        release = exp(-1 / (sampleRate * config.releaseMs / 1000))
        limiterAttack = exp(-1 / (sampleRate * .0005))
        limiterRelease = exp(-1 / (sampleRate * .08))
        crossPole = exp(-2 * PI * 700 / sampleRate)
        oneMinusCrossPole = 1.0 - crossPole
        hasSaturation = config.saturation > 0.0
        val satDrive = 1.0 + 4.0 * config.saturation
        satDry = 1.0 - config.saturation
        satWetScale = config.saturation * safetyGain / satDrive
        satDriveOverSafety = satDrive / safetyGain
        crossfeed = config.crossfeed
        hasCrossfeed = crossfeed > 0.0
        invOnePlusCrossfeed = 1.0 / (1.0 + crossfeed)
        hasWidth = abs(config.width - 1.0) > 1e-9
        halfWidth = 0.5 * config.width
        hasCompressor = config.ratio > 1.0
        thresholdLinear = safetyGain * 10.0.pow(config.thresholdDb / 20.0)
        compSlope = 1.0 - 1.0 / config.ratio
    }

    private fun estimateEqPeakDb(): Double {
        if (config.bands.none { it.gainDb != 0.0 }) return 0.0
        fun responseDb(hz: Double): Double {
            val w = 2 * PI * hz / sampleRate
            val cs = cos(w); val sn = sin(w)
            return filters.sumOf { 10 * log10(max(1e-30, it.magnitudeSquared(cs, sn))) }
        }
        var peak = max(0.0, max(responseDb(0.0), responseDb(sampleRate * .5)))
        val octaves = ln(sampleRate * .5 / 10.0)
        for (i in 0..1024) peak = max(peak, responseDb(10 * exp(octaves * i / 1024)))
        for (band in config.bands) peak = max(peak, responseDb(band.frequency.coerceAtMost(sampleRate * .45)))
        return peak + .1
    }
    fun processFrame(input: DoubleArray, output: DoubleArray) {
        if (config.bypass) { input.copyInto(output, endIndex = channels); return }
        val filterCount = filters.size
        for (ch in 0 until channels) {
            var x = input[ch] * gain
            var fIdx = 0
            while (fIdx < filterCount) {
                x = filters[fIdx].process(x, ch)
                fIdx++
            }
            if (hasSaturation) {
                // Safety attenuation must not starve the nonlinear stage. The explicit user
                // preamp still changes its drive; reapply safety gain before the output stage.
                x = satDry * x + satWetScale * tanh(x * satDriveOverSafety)
            }
            output[ch] = x
        }
        if (channels == 2 && (hasCrossfeed || hasWidth)) {
            var left = output[0]
            var right = output[1]
            if (hasCrossfeed) {
                lowL = oneMinusCrossPole * left + crossPole * lowL
                lowR = oneMinusCrossPole * right + crossPole * lowR
                val nextL = (left + crossfeed * lowR) * invOnePlusCrossfeed
                val nextR = (right + crossfeed * lowL) * invOnePlusCrossfeed
                left = nextL
                right = nextR
            }
            if (hasWidth) {
                val mid = (left + right) * 0.5
                val side = (left - right) * halfWidth
                output[0] = mid + side
                output[1] = mid - side
            } else {
                output[0] = left
                output[1] = right
            }
        }
        var peak = 0.0
        for (ch in 0 until channels) peak = max(peak, abs(output[ch]))
        val compressorGain = if (hasCompressor) {
            val pole = if (peak > envelope) attack else release
            envelope = peak + pole * (envelope - peak)
            // Threshold is measured before automatic safety attenuation, after user preamp/EQ.
            // Otherwise adding an EQ band or widening stereo silently disables compression.
            if (envelope > thresholdLinear) (thresholdLinear / envelope).pow(compSlope) else 1.0
        } else 1.0
        val required = min(1.0, .95 / max(1e-12, peak * compressorGain))
        val limiterPole = if (required < limiterGain) limiterAttack else limiterRelease
        limiterGain = required + limiterPole * (limiterGain - required)
        val postGain = compressorGain * limiterGain
        for (ch in 0 until channels) output[ch] = softLimit(output[ch] * postGain)
    }

    /** C1-continuous soft-knee ceiling: identity below 0.88 (-1.11 dBFS), smooth tanh saturation up to 0.98. */
    private fun softLimit(x: Double): Double {
        if (!x.isFinite()) return 0.0
        val ax = abs(x)
        if (ax <= .88) return x
        val shaped = (.88 + .10 * tanh((ax - .88) / .10)).coerceAtMost(.98)
        return if (x >= 0.0) shaped else -shaped
    }
}
