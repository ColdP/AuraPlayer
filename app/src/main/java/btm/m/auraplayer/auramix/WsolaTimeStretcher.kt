package btm.m.auraplayer.auramix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin stereo pitch-preserving WSOLA (Waveform Similarity Overlap-Add) time-stretcher
 * with cosine tempo glide and high-quality Catmull-Rom cubic resampling.
 */
object WsolaTimeStretcher {
    data class StretchedResult(
        val pcm: FloatArray,
        val overlapFrames: Int,
        val consumedInputFrames: Int,
        val tailPcm: FloatArray = FloatArray(0),
    )

    /**
     * Resamples stereo interleaved PCM (`[L0, R0, L1, R1, ...]`) using Catmull-Rom cubic interpolation.
     */
    fun resampleStereo(input: FloatArray, inputRate: Int, outputRate: Int): FloatArray {
        val inFrames = input.size / 2
        if (inFrames <= 0 || inputRate <= 0 || outputRate <= 0) return FloatArray(0)
        if (inputRate == outputRate) return input.copyOf(inFrames * 2)
        val outFrames = ((inFrames.toLong() * outputRate) / inputRate).toInt().coerceAtLeast(1)
        val out = FloatArray(outFrames * 2)
        val ratio = inputRate.toDouble() / outputRate.toDouble()
        val maxIdx = inFrames - 1
        for (i in 0 until outFrames) {
            val pos = i * ratio
            val i1 = pos.toInt().coerceIn(0, maxIdx)
            val t = (pos - i1).toFloat()
            val i0 = (i1 - 1).coerceAtLeast(0)
            val i2 = (i1 + 1).coerceAtMost(maxIdx)
            val i3 = (i1 + 2).coerceAtMost(maxIdx)
            out[i * 2] = cubic(input[i0 * 2], input[i1 * 2], input[i2 * 2], input[i3 * 2], t)
            out[i * 2 + 1] = cubic(input[i0 * 2 + 1], input[i1 * 2 + 1], input[i2 * 2 + 1], input[i3 * 2 + 1], t)
        }
        return out
    }

    private fun cubic(p0: Float, p1: Float, p2: Float, p3: Float, t: Float): Float {
        val a0 = -0.5f * p0 + 1.5f * p1 - 1.5f * p2 + 0.5f * p3
        val a1 = p0 - 2.5f * p1 + 2.0f * p2 - 0.5f * p3
        val a2 = -0.5f * p0 + 0.5f * p2
        val a3 = p1
        return (((a0 * t + a1) * t + a2) * t + a3).coerceIn(-1.5f, 1.5f)
    }

    /**
     * Time-stretches stereo interleaved [input] for [targetOverlapFrames] output frames.
     *
     * Holds [initialTempoRatio] (`> 1.0` speeds up, `< 1.0` slows down) until [glideStartProgress],
     * then cosine-glides smoothly down/up to `1.0x` at the end of the overlap.
     * Returns the stretched PCM buffer plus the exact number of source frames consumed so Track B's
     * unstretched bridge tail and Media3 seek target align seamlessly.
     */
    fun stretchStereo(
        input: FloatArray,
        sampleRate: Int,
        targetOverlapFrames: Int,
        initialTempoRatio: Double,
        glideStartProgress: Double = 0.58,
    ): StretchedResult {
        val inFrames = input.size / 2
        val ratio = initialTempoRatio.coerceIn(0.80, 1.25)
        if (inFrames <= 0 || targetOverlapFrames <= 0) {
            return StretchedResult(FloatArray(0), 0, 0)
        }
        if (abs(ratio - 1.0) <= 0.004) {
            val copyFrames = min(inFrames, targetOverlapFrames)
            return StretchedResult(input.copyOf(copyFrames * 2), copyFrames, copyFrames)
        }

        // 40 ms periodic Hann window, even size so hop = W / 2 satisfies exact COLA unity gain.
        val winFrames = ((sampleRate * 0.040).roundToInt().coerceAtLeast(256)) and 1.inv()
        val hopOut = winFrames / 2
        val searchRadius = (sampleRate * 0.012).roundToInt().coerceAtLeast(32)
        val window = FloatArray(winFrames) { i ->
            (0.5 * (1.0 - cos(2.0 * PI * i / winFrames))).toFloat()
        }

        val outFrames = targetOverlapFrames
        val out = FloatArray((outFrames + winFrames) * 2)
        val mono = FloatArray(inFrames) { i -> 0.5f * (input[i * 2] + input[i * 2 + 1]) }
        val template = FloatArray(hopOut)

        // First grain copied at source frame 0
        val firstCopy = min(winFrames, inFrames)
        for (i in 0 until firstCopy) {
            val w = window[i]
            out[i * 2] = input[i * 2] * w
            out[i * 2 + 1] = input[i * 2 + 1] * w
        }

        var outPos = hopOut
        var inPos = 0.0
        var lastGrainStart = 0

        while (outPos < outFrames) {
            val progress = (outPos.toDouble() / outFrames.coerceAtLeast(1)).coerceIn(0.0, 1.0)
            val speed = currentSpeed(progress, ratio, glideStartProgress)
            val naturalHopIn = hopOut * speed
            val expectedStart = (inPos + naturalHopIn).roundToInt()

            // Natural continuation right after previous grain provides the WSOLA similarity target
            val natStart = (lastGrainStart + hopOut).coerceIn(0, (inFrames - hopOut).coerceAtLeast(0))
            val tplLen = min(hopOut, inFrames - natStart)
            for (i in 0 until tplLen) template[i] = mono[natStart + i]

            val minStart = (expectedStart - searchRadius).coerceAtLeast(0)
            val maxStart = (expectedStart + searchRadius).coerceAtMost((inFrames - winFrames).coerceAtLeast(0))

            val bestStart = if (maxStart > minStart && tplLen >= 16) {
                findBestOffset(mono, template, tplLen, minStart, maxStart)
            } else {
                expectedStart.coerceIn(0, (inFrames - winFrames).coerceAtLeast(0))
            }

            if (bestStart + winFrames > inFrames) {
                // Source exhausted early; stop cleanly
                break
            }

            for (i in 0 until winFrames) {
                val w = window[i]
                val sIdx = (bestStart + i) * 2
                val dIdx = (outPos + i) * 2
                out[dIdx] += input[sIdx] * w
                out[dIdx + 1] += input[sIdx + 1] * w
            }

            lastGrainStart = bestStart
            inPos += naturalHopIn
            outPos += hopOut
        }

        val finalFrames = min(outPos, outFrames)
        val consumedFrames = (lastGrainStart + hopOut).coerceIn(0, inFrames)
        val tailAvailable = min(hopOut, (out.size / 2 - finalFrames).coerceAtLeast(0))
        val tail = if (tailAvailable > 0) {
            out.copyOfRange(finalFrames * 2, (finalFrames + tailAvailable) * 2)
        } else {
            FloatArray(0)
        }
        return StretchedResult(
            pcm = out.copyOf(finalFrames * 2),
            overlapFrames = finalFrames,
            consumedInputFrames = consumedFrames,
            tailPcm = tail,
        )
    }

    private fun currentSpeed(progress: Double, initialRatio: Double, glideStart: Double): Double {
        val gs = glideStart.coerceIn(0.25, 0.98)
        if (progress <= gs) return initialRatio
        val t = ((progress - gs) / (1.0 - gs)).coerceIn(0.0, 1.0)
        val eased = 0.5 - 0.5 * cos(t * PI)
        return initialRatio + (1.0 - initialRatio) * eased
    }

    private fun findBestOffset(
        mono: FloatArray,
        template: FloatArray,
        tplLen: Int,
        minStart: Int,
        maxStart: Int,
    ): Int {
        // Coarse search decimated by 4 for speed
        var bestIdx = minStart
        var bestCorr = Double.NEGATIVE_INFINITY
        var idx = minStart
        while (idx <= maxStart) {
            var dot = 0.0
            var energy = 1e-9
            var i = 0
            while (i < tplLen) {
                val s = mono[idx + i].toDouble()
                dot += s * template[i].toDouble()
                energy += s * s
                i += 4
            }
            val score = dot / sqrt(energy)
            if (score > bestCorr) {
                bestCorr = score
                bestIdx = idx
            }
            idx += 4
        }

        // Fine search ±4 samples around coarse winner
        val fineMin = max(minStart, bestIdx - 4)
        val fineMax = min(maxStart, bestIdx + 4)
        var fineBestIdx = bestIdx
        var fineBestCorr = Double.NEGATIVE_INFINITY
        for (c in fineMin..fineMax) {
            var dot = 0.0
            var energy = 1e-9
            for (i in 0 until tplLen) {
                val s = mono[c + i].toDouble()
                dot += s * template[i].toDouble()
                energy += s * s
            }
            val score = dot / sqrt(energy)
            if (score > fineBestCorr) {
                fineBestCorr = score
                fineBestIdx = c
            }
        }
        return fineBestIdx
    }
}
