package btm.m.auraplayer.auramix

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin Music Information Retrieval (MIR) feature extractor for AuraMix v2.
 *
 * Accepts streamed mono/interleaved PCM samples, resamples down to 22,050 Hz internally,
 * and derives:
 *  - Active content boundaries & approximate K-weighted integrated LUFS
 *  - 3-band log-compressed spectral flux onset detection functions (low / mid / full)
 *  - Tempo (BPM) + beat confidence via autocorrelation with tempo prior
 *  - Dynamic programming beat tracker (Ellis 2007) + 4-beat bar downbeat phase alignment
 *  - 12-bin chromagram + Krumhansl-Schmuckler 24-key estimation
 *  - Vocal formant presence & phrase cue points (outroVocalEndMs, outroCueMs, introVocalStartMs, introDropMs)
 */
class AudioFeatureExtractor(
    private val mediaId: String,
    private val inputSampleRate: Int,
    private val inputChannels: Int,
    private val windowOffsetMs: Long = 0L,
    private val totalDurationMs: Long = 0L,
) {
    private val targetRate = TARGET_SAMPLE_RATE
    private val fftSize = FFT_SIZE
    private val hopSize = HOP_SIZE
    private val resampleStep = inputSampleRate.toDouble() / targetRate.toDouble()

    private val hann = DoubleArray(fftSize) { i ->
        0.5 * (1.0 - cos(2.0 * PI * i / fftSize))
    }
    private val fftRe = DoubleArray(fftSize)
    private val fftIm = DoubleArray(fftSize)
    private val mag = DoubleArray(fftSize / 2)
    private val prevLogFull = DoubleArray(fftSize / 2)

    // Bin indices for spectral bands at 22,050 Hz / 1024 (~21.53 Hz/bin)
    private val binLowStart = freqToBin(40.0)
    private val binLowEnd = freqToBin(220.0)
    private val binMidStart = freqToBin(220.0)
    private val binMidEnd = freqToBin(2500.0)
    private val binFullEnd = freqToBin(8000.0)
    private val binVocalStart = freqToBin(300.0)
    private val binVocalEnd = freqToBin(3400.0)
    private val binChromaStart = freqToBin(65.0)
    private val binChromaEnd = freqToBin(2100.0)
    private val binPitchClass = IntArray(fftSize / 2) { k ->
        val freq = k * targetRate.toDouble() / fftSize
        if (freq > 20.0) {
            val midi = 69.0 + 12.0 * (ln(freq / 440.0) / ln(2.0))
            ((midi.roundToInt() % 12) + 12) % 12
        } else {
            -1
        }
    }

    // Ring buffer for FFT framing at targetRate
    private val ring = FloatArray(fftSize)
    private var ringFill = 0
    private var hopAccum = 0

    // Resampling state from inputSampleRate -> targetRate
    private var resamplePhase = 0.0
    private var prevMono = 0f
    private var hasPrevMono = false
    private var resampledCount = 0L

    // K-weighting biquad state (simplified ITU-R BS.1770 pre-filter at targetRate)
    private val kwShelf = SimpleBiquad(highShelfCoeffs(1681.97, 4.0, 0.707, targetRate.toDouble()))
    private val kwHighPass = SimpleBiquad(highPassCoeffs(38.13, 0.5003, targetRate.toDouble()))
    private val blockFrames400ms = (targetRate * 0.4).roundToInt()
    private var blockEnergySum = 0.0
    private var blockSamples = 0
    private val loudnessBlocks = ArrayList<Double>()

    // 20 ms silence windows
    private val silenceWindowFrames = (targetRate / 50).coerceAtLeast(1)
    private var silenceSqSum = 0.0
    private var silencePeak = 0.0
    private var silenceSamples = 0
    private val silenceWindows = ArrayList<AudioWindow>()

    // Spectral flux ODFs (1 entry per hop ~11.61 ms)
    private val lowFlux = ArrayList<Double>()
    private val midFlux = ArrayList<Double>()
    private val fullFlux = ArrayList<Double>()
    private val frameEnergy = ArrayList<Double>()
    private val frameVocalRatio = ArrayList<Double>()
    private val frameFlatness = ArrayList<Double>()
    private val chromaSum = DoubleArray(12)
    private var chromaWeightSum = 0.0

    private var hasPrevMag = false

    // Dedicated circular buffer index for clean FFT hop extraction
    private var circularPos = 0

    fun acceptInterleaved(samples: FloatArray, offset: Int = 0, length: Int = samples.size - offset) {
        val end = (offset + length).coerceIn(offset, samples.size)
        val ch = inputChannels.coerceAtLeast(1)
        var i = offset
        while (i + ch <= end) {
            var mono = 0f
            for (c in 0 until ch) mono += samples[i + c]
            offerMonoInputBuffered((mono / ch).coerceIn(-1f, 1f))
            i += ch
        }
    }

    fun acceptMonoDirect(samples: FloatArray, offset: Int = 0, length: Int = samples.size - offset) {
        val end = (offset + length).coerceIn(offset, samples.size)
        for (i in offset until end) {
            offerMonoInputBuffered(samples[i].coerceIn(-1f, 1f))
        }
    }

    private fun offerMonoInputBuffered(mono: Float) {
        if (!hasPrevMono) {
            prevMono = mono
            hasPrevMono = true
            pushBufferedSample(mono)
            resamplePhase = resampleStep
            return
        }
        while (resamplePhase <= 1.0) {
            val t = resamplePhase.toFloat()
            val sample = prevMono + (mono - prevMono) * t
            pushBufferedSample(sample)
            resamplePhase += resampleStep
        }
        resamplePhase -= 1.0
        prevMono = mono
    }

    private fun pushBufferedSample(sample: Float) {
        resampledCount++
        val d = sample.toDouble()

        silenceSqSum += d * d
        val absD = abs(d)
        if (absD > silencePeak) silencePeak = absD
        silenceSamples++
        if (silenceSamples >= silenceWindowFrames) {
            silenceWindows += AudioWindow(sqrt(silenceSqSum / silenceSamples), silencePeak)
            silenceSqSum = 0.0
            silencePeak = 0.0
            silenceSamples = 0
        }

        val kw = kwHighPass.process(kwShelf.process(d))
        blockEnergySum += kw * kw
        blockSamples++
        if (blockSamples >= blockFrames400ms) {
            loudnessBlocks += blockEnergySum / blockSamples
            blockEnergySum = 0.0
            blockSamples = 0
        }

        ring[circularPos] = sample
        circularPos = (circularPos + 1) and (fftSize - 1)
        if (ringFill < fftSize) {
            ringFill++
            if (ringFill == fftSize) {
                analyzeCircularFrame()
                hopAccum = 0
            }
        } else {
            hopAccum++
            if (hopAccum >= hopSize) {
                hopAccum = 0
                analyzeCircularFrame()
            }
        }
    }

    private fun analyzeCircularFrame() {
        var energySq = 0.0
        for (n in 0 until fftSize) {
            val s = ring[(circularPos + n) and (fftSize - 1)].toDouble()
            fftRe[n] = s * hann[n]
            fftIm[n] = 0.0
            energySq += s * s
        }
        val rms = sqrt(energySq / fftSize)
        frameEnergy += rms

        fftInPlace(fftRe, fftIm)

        var lf = 0.0
        var mf = 0.0
        var ff = 0.0
        var vocalEnergy = 0.0
        var totalSpecEnergy = 1e-12
        var logMagSum = 0.0
        var magSum = 1e-12
        var flatCount = 0

        for (k in 1 until fftSize / 2) {
            val m = sqrt(fftRe[k] * fftRe[k] + fftIm[k] * fftIm[k])
            mag[k] = m
            val logM = ln(1.0 + 10.0 * m)
            if (hasPrevMag) {
                val diff = logM - prevLogFull[k]
                if (diff > 0.0) {
                    if (k in binLowStart..binLowEnd) lf += diff
                    if (k in binMidStart..binMidEnd) mf += diff
                    if (k in binLowStart..binFullEnd) ff += diff
                }
            }
            prevLogFull[k] = logM

            val e = m * m
            totalSpecEnergy += e
            if (k in binVocalStart..binVocalEnd) vocalEnergy += e
            if (k in binLowStart..binFullEnd) {
                logMagSum += ln(m + 1e-9)
                magSum += m
                flatCount++
            }
            if (rms > 0.008 && k in binChromaStart..binChromaEnd) {
                val pc = binPitchClass[k]
                if (pc >= 0) chromaSum[pc] += e
            }
        }
        if (rms > 0.008) chromaWeightSum += 1.0

        val geoMean = exp(logMagSum / flatCount.coerceAtLeast(1))
        val arithMean = magSum / flatCount.coerceAtLeast(1)
        frameFlatness += (geoMean / arithMean.coerceAtLeast(1e-9)).coerceIn(0.0, 1.0)
        frameVocalRatio += (vocalEnergy / totalSpecEnergy).coerceIn(0.0, 1.0)

        if (hasPrevMag) {
            lowFlux += lf
            midFlux += mf
            fullFlux += ff
        } else {
            lowFlux += 0.0
            midFlux += 0.0
            fullFlux += 0.0
            hasPrevMag = true
        }
    }

    fun finish(): TrackMixProfile {
        if (silenceSamples > 0) {
            silenceWindows += AudioWindow(sqrt(silenceSqSum / silenceSamples), silencePeak)
            silenceSamples = 0
        }
        if (blockSamples >= blockFrames400ms / 2) {
            loudnessBlocks += blockEnergySum / blockSamples
            blockSamples = 0
        }

        val analyzedDurationMs = (resampledCount * 1000L / targetRate).coerceAtLeast(0L)
        val effectiveDurationMs = if (totalDurationMs > 0L) totalDurationMs else (windowOffsetMs + analyzedDurationMs)
        if (silenceWindows.isEmpty() || analyzedDurationMs < 200L) {
            return TrackMixProfile(
                mediaId = mediaId,
                durationMs = effectiveDurationMs,
                contentStartMs = 0L,
                contentEndMs = effectiveDurationMs,
                leadingSilenceMs = 0L,
                trailingSilenceMs = 0L,
                rmsDb = -120.0,
                peakDb = -120.0,
                confidence = 0.0,
            )
        }

        // 1. Silence / content boundary detection
        val sortedRms = silenceWindows.map { it.rms }.sorted()
        val floor = sortedRms[((sortedRms.size - 1) * 0.2).toInt()]
        val maxRms = sortedRms.last()
        val rmsDb = 20.0 * log10(silenceWindows.map { it.rms }.average().coerceAtLeast(1e-6))
        val peakDb = 20.0 * log10(silenceWindows.maxOf { it.peak }.coerceAtLeast(1e-6))
        val loudnessLufs = computeIntegratedLufs(loudnessBlocks, rmsDb)

        val winMs = 20L
        var leadingSilenceMs = 0L
        var trailingSilenceMs = 0L
        var localContentStartMs = 0L
        var localContentEndMs = analyzedDurationMs
        var confidence = 0.0

        if (maxRms < 1e-6) {
            leadingSilenceMs = analyzedDurationMs
            trailingSilenceMs = analyzedDurationMs
            localContentStartMs = analyzedDurationMs
            localContentEndMs = 0L
            confidence = 0.9
        } else {
            val threshold = if (maxRms <= floor * 3.2) floor * 0.55 else max(0.0015, floor * 3.2)
            val active = silenceWindows.indices.filter {
                silenceWindows[it].rms >= threshold || silenceWindows[it].peak >= threshold * 2.0
            }
            if (active.isEmpty()) {
                confidence = 0.35
            } else {
                val first = active.first()
                val last = active.last()
                localContentStartMs = (first * winMs).coerceIn(0L, analyzedDurationMs)
                localContentEndMs = ((last + 1) * winMs).coerceIn(localContentStartMs, analyzedDurationMs)
                leadingSilenceMs = localContentStartMs
                trailingSilenceMs = (analyzedDurationMs - localContentEndMs).coerceAtLeast(0L)
                val separation = (maxRms / threshold.coerceAtLeast(1e-6)).coerceIn(1.0, 8.0)
                confidence = (0.55 + separation / 16.0).coerceIn(0.55, 1.0)
            }
        }

        val absContentStartMs = (windowOffsetMs + localContentStartMs).coerceIn(0L, effectiveDurationMs)
        val absContentEndMs = (windowOffsetMs + localContentEndMs).coerceIn(absContentStartMs, effectiveDurationMs)

        // 2. BPM, beat grid & downbeats
        val hopMs = hopSize * 1000.0 / targetRate
        val normalizedOdf = buildAdaptiveOdf(lowFlux, midFlux, fullFlux)
        val (bpm, beatConfidence, beatsLocalFrames) = estimateTempoAndBeats(normalizedOdf, hopMs)
        val downbeatLocalFrames = findDownbeats(beatsLocalFrames, lowFlux, normalizedOdf)
        val beatsMs = beatsLocalFrames.map { (windowOffsetMs + (it * hopMs).roundToLong()).coerceIn(0L, effectiveDurationMs) }
        val downbeatsMs = downbeatLocalFrames.map { (windowOffsetMs + (it * hopMs).roundToLong()).coerceIn(0L, effectiveDurationMs) }

        // 3. Key estimation (Krumhansl-Schmuckler)
        val (key, keyConfidence) = estimateKey(chromaSum, chromaWeightSum)

        // 4. Phrase & vocal cue estimation (200 ms bins)
        val cues = estimatePhraseCues(
            windowOffsetMs = windowOffsetMs,
            analyzedDurationMs = analyzedDurationMs,
            absContentStartMs = absContentStartMs,
            absContentEndMs = absContentEndMs,
            hopMs = hopMs,
        )

        return TrackMixProfile(
            mediaId = mediaId,
            durationMs = effectiveDurationMs,
            contentStartMs = absContentStartMs,
            contentEndMs = absContentEndMs,
            leadingSilenceMs = leadingSilenceMs,
            trailingSilenceMs = trailingSilenceMs,
            rmsDb = rmsDb,
            peakDb = peakDb,
            loudnessLufs = loudnessLufs,
            bpm = bpm,
            beatConfidence = beatConfidence,
            beatsMs = beatsMs,
            downbeatsMs = downbeatsMs,
            key = key,
            keyConfidence = keyConfidence,
            outroCueMs = cues.outroCueMs,
            outroVocalEndMs = cues.outroVocalEndMs,
            introDropMs = cues.introDropMs,
            introVocalStartMs = cues.introVocalStartMs,
            confidence = confidence,
        )
    }

    private fun computeIntegratedLufs(blocks: List<Double>, fallbackRmsDb: Double): Double {
        if (blocks.isEmpty()) return fallbackRmsDb.coerceIn(-45.0, 0.0)
        // Absolute gate at -70 LUFS
        val absGated = blocks.filter { -0.691 + 10.0 * log10(it.coerceAtLeast(1e-12)) > -70.0 }
        if (absGated.isEmpty()) return -45.0
        val meanAbs = absGated.average()
        val relGate = -0.691 + 10.0 * log10(meanAbs.coerceAtLeast(1e-12)) - 10.0
        val relGated = absGated.filter { -0.691 + 10.0 * log10(it.coerceAtLeast(1e-12)) > relGate }
        val finalMean = if (relGated.isNotEmpty()) relGated.average() else meanAbs
        return (-0.691 + 10.0 * log10(finalMean.coerceAtLeast(1e-12))).coerceIn(-45.0, 0.0)
    }

    private fun buildAdaptiveOdf(low: List<Double>, mid: List<Double>, full: List<Double>): DoubleArray {
        val n = full.size
        if (n == 0) return DoubleArray(0)
        val combined = DoubleArray(n) { i -> low[i] * 0.55 + mid[i] * 0.25 + full[i] * 0.20 }
        val halfWin = 8
        val out = DoubleArray(n)
        var maxVal = 1e-9
        for (i in 0 until n) {
            val s = (i - halfWin).coerceAtLeast(0)
            val e = (i + halfWin).coerceAtMost(n - 1)
            var sum = 0.0
            for (j in s..e) sum += combined[j]
            val mean = sum / (e - s + 1)
            val v = max(0.0, combined[i] - mean * 1.08)
            out[i] = v
            if (v > maxVal) maxVal = v
        }
        val invMax = 1.0 / maxVal
        for (i in 0 until n) out[i] *= invMax
        return out
    }

    private data class TempoResult(val bpm: Double, val confidence: Double, val beatFrames: List<Int>)

    private fun estimateTempoAndBeats(odf: DoubleArray, hopMs: Double): TempoResult {
        val n = odf.size
        val minLag = (60_000.0 / 175.0 / hopMs).roundToInt().coerceAtLeast(4)
        val maxLag = (60_000.0 / 65.0 / hopMs).roundToInt().coerceAtMost(n / 2)
        if (n < minLag * 4 || maxLag <= minLag) return TempoResult(0.0, 0.0, emptyList())

        val acf = DoubleArray(maxLag + 1)
        val acfWeighted = DoubleArray(maxLag + 1)
        var totalEnergy = 0.0
        for (x in odf) totalEnergy += x * x
        if (totalEnergy < 0.05) return TempoResult(0.0, 0.0, emptyList())

        var bestLag = minLag
        var bestScore = -1.0
        var sumScores = 0.0
        var countScores = 0

        for (lag in minLag..maxLag) {
            var corr = 0.0
            val end = n - lag
            var i = 0
            while (i < end) {
                corr += odf[i] * odf[i + lag]
                i++
            }
            val normCorr = corr / (end.coerceAtLeast(1))
            acf[lag] = normCorr
            // Gentle log-Gaussian tempo prior centered near 120 BPM (prefers natural DJ tempos)
            val bpm = 60_000.0 / (lag * hopMs)
            val logDiff = ln(bpm / 120.0) / 0.45
            val prior = exp(-0.5 * logDiff * logDiff)
            val score = normCorr * (0.55 + 0.45 * prior)
            acfWeighted[lag] = score
            sumScores += score
            countScores++
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }

        // Comb refinement with 2x lag harmonic to avoid locking onto half-beat subdivisions
        var refinedLag = bestLag
        var refinedBest = -1.0
        for (lag in minLag..maxLag) {
            var comb = acfWeighted[lag]
            if (lag * 2 <= maxLag) comb += 0.35 * acf[lag * 2]
            if (lag / 2 >= minLag) comb += 0.15 * acf[lag / 2]
            if (comb > refinedBest) {
                refinedBest = comb
                refinedLag = lag
            }
        }

        // Parabolic interpolation around refinedLag for sub-frame BPM precision
        val fracLag = if (refinedLag in (minLag + 1) until maxLag) {
            val y0 = acf[refinedLag - 1]
            val y1 = acf[refinedLag]
            val y2 = acf[refinedLag + 1]
            val denom = (y0 - 2.0 * y1 + y2)
            if (abs(denom) > 1e-12) (refinedLag + (0.5 * (y0 - y2) / denom).coerceIn(-0.5, 0.5)) else refinedLag.toDouble()
        } else {
            refinedLag.toDouble()
        }

        val bpm = (60_000.0 / (fracLag * hopMs)).coerceIn(65.0, 175.0)
        val meanScore = sumScores / countScores.coerceAtLeast(1)
        val peakRatio = if (meanScore > 1e-9) (bestScore / meanScore) else 0.0
        val confidence = ((peakRatio - 1.15) / 2.2).coerceIn(0.0, 1.0)

        // Ellis (2007) Dynamic Programming beat tracking
        val period = fracLag.roundToInt().coerceAtLeast(minLag)
        val beats = trackBeatsDp(odf, period)
        return TempoResult(bpm, confidence, beats)
    }

    private fun trackBeatsDp(odf: DoubleArray, period: Int): List<Int> {
        val n = odf.size
        if (n <= period) return emptyList()
        val alpha = 10.0 // tightness penalty weight
        val score = DoubleArray(n)
        val prev = IntArray(n) { -1 }
        val minPrev = (period * 0.5).roundToInt().coerceAtLeast(1)
        val maxPrev = (period * 2.0).roundToInt()

        for (t in 0 until n) {
            var bestPrevScore = 0.0
            var bestP = -1
            val startP = (t - maxPrev).coerceAtLeast(0)
            val endP = (t - minPrev).coerceAtMost(t - 1)
            for (p in startP..endP) {
                val dist = (t - p).toDouble() / period.toDouble()
                val logDist = ln(dist)
                val penalty = -alpha * logDist * logDist
                val candidate = score[p] + penalty * 0.12
                if (candidate > bestPrevScore) {
                    bestPrevScore = candidate
                    bestP = p
                }
            }
            score[t] = odf[t] + bestPrevScore
            prev[t] = bestP
        }

        // Backtrack from strongest peak in the final beat period
        var endIdx = n - 1
        var endScore = Double.NEGATIVE_INFINITY
        val searchStart = (n - period * 2).coerceAtLeast(0)
        for (t in searchStart until n) {
            if (score[t] > endScore) {
                endScore = score[t]
                endIdx = t
            }
        }
        val out = ArrayList<Int>()
        var cur = endIdx
        while (cur >= 0) {
            out += cur
            cur = prev[cur]
        }
        out.reverse()
        return out
    }

    private fun findDownbeats(beats: List<Int>, lowFlux: List<Double>, odf: DoubleArray): List<Int> {
        if (beats.size < 4) return beats
        val phaseScores = DoubleArray(4)
        for (i in beats.indices) {
            val f = beats[i]
            val lowVal = if (f in lowFlux.indices) lowFlux[f] else 0.0
            val odfVal = if (f in odf.indices) odf[f] else 0.0
            phaseScores[i and 3] += lowVal * 0.7 + odfVal * 0.3
        }
        var bestPhase = 0
        for (p in 1..3) {
            if (phaseScores[p] > phaseScores[bestPhase]) bestPhase = p
        }
        val downbeats = ArrayList<Int>()
        var idx = bestPhase
        while (idx < beats.size) {
            downbeats += beats[idx]
            idx += 4
        }
        return downbeats
    }

    private fun estimateKey(chroma: DoubleArray, weightSum: Double): Pair<MusicalKey?, Double> {
        if (weightSum < 10.0) return null to 0.0
        var norm = 0.0
        for (v in chroma) norm += v * v
        if (norm < 1e-9) return null to 0.0

        val cMean = chroma.average()
        var bestScore = Double.NEGATIVE_INFINITY
        var secondScore = Double.NEGATIVE_INFINITY
        var bestKey: MusicalKey? = null

        for (root in 0..11) {
            val maj = correlateProfile(chroma, cMean, MAJOR_PROFILE, root)
            if (maj > bestScore) {
                secondScore = bestScore
                bestScore = maj
                bestKey = MusicalKey(root, isMinor = false)
            } else if (maj > secondScore) {
                secondScore = maj
            }
            val min = correlateProfile(chroma, cMean, MINOR_PROFILE, root)
            if (min > bestScore) {
                secondScore = bestScore
                bestScore = min
                bestKey = MusicalKey(root, isMinor = true)
            } else if (min > secondScore) {
                secondScore = min
            }
        }
        val margin = (bestScore - secondScore).coerceAtLeast(0.0)
        val confidence = ((bestScore - 0.20) * 0.8 + margin * 1.8).coerceIn(0.0, 1.0)
        return bestKey to confidence
    }

    private fun correlateProfile(chroma: DoubleArray, cMean: Double, profile: DoubleArray, root: Int): Double {
        val pMean = profile.average()
        var num = 0.0
        var dc = 0.0
        var dp = 0.0
        for (i in 0..11) {
            val cv = chroma[(root + i) % 12] - cMean
            val pv = profile[i] - pMean
            num += cv * pv
            dc += cv * cv
            dp += pv * pv
        }
        val denom = sqrt(dc * dp)
        return if (denom > 1e-12) num / denom else 0.0
    }

    private data class PhraseCues(
        val outroCueMs: Long,
        val outroVocalEndMs: Long,
        val introDropMs: Long,
        val introVocalStartMs: Long,
    )

    private fun estimatePhraseCues(
        windowOffsetMs: Long,
        analyzedDurationMs: Long,
        absContentStartMs: Long,
        absContentEndMs: Long,
        hopMs: Double,
    ): PhraseCues {
        val n = frameEnergy.size
        if (n < 10) return PhraseCues(absContentEndMs, absContentEndMs, absContentStartMs, absContentStartMs)

        // Aggregate into 200 ms phrase bins
        val framesPerBin = (200.0 / hopMs).roundToInt().coerceAtLeast(1)
        val bins = (n + framesPerBin - 1) / framesPerBin
        val binEnergy = DoubleArray(bins)
        val binVocal = DoubleArray(bins)
        val binCount = IntArray(bins)
        for (i in 0 until n) {
            val b = i / framesPerBin
            binEnergy[b] += frameEnergy[i]
            // Vocal presence indicator: strong mid-band formant ratio with tonal (low flatness) spectrum
            val vocalScore = frameVocalRatio[i] * (1.0 - frameFlatness[i] * 0.7)
            binVocal[b] += vocalScore
            binCount[b]++
        }
        var maxEnergy = 1e-9
        for (b in 0 until bins) {
            if (binCount[b] > 0) {
                binEnergy[b] /= binCount[b]
                binVocal[b] /= binCount[b]
                if (binEnergy[b] > maxEnergy) maxEnergy = binEnergy[b]
            }
        }
        val avgEnergy = binEnergy.average().coerceAtLeast(1e-6)
        val avgVocal = binVocal.average()

        // Intro drop: first 200 ms bin reaching 70% of track peak or above average energy
        var introDropLocal = 0L
        for (b in 0 until bins) {
            if (binEnergy[b] >= avgEnergy * 0.92 && binEnergy[b] >= maxEnergy * 0.35) {
                introDropLocal = b * 200L
                break
            }
        }
        // Intro vocal start: first bin with strong vocal score and active energy
        var introVocalLocal = introDropLocal
        for (b in 0 until bins) {
            if (binEnergy[b] >= avgEnergy * 0.45 && binVocal[b] >= max(0.32, avgVocal * 1.15)) {
                introVocalLocal = b * 200L
                break
            }
        }
        // Outro vocal end: scan backward from end for last strong vocal bin
        var outroVocalLocal = analyzedDurationMs
        var foundOutroVocal = false
        for (b in bins - 1 downTo 0) {
            if (binEnergy[b] >= avgEnergy * 0.40 && binVocal[b] >= max(0.32, avgVocal * 1.10)) {
                outroVocalLocal = ((b + 1) * 200L).coerceAtMost(analyzedDurationMs)
                foundOutroVocal = true
                break
            }
        }
        if (!foundOutroVocal) outroVocalLocal = analyzedDurationMs

        // Outro cue: scan backward for energy drop below 48% of average (natural outro fade/breakdown)
        var outroCueLocal = outroVocalLocal
        for (b in bins - 1 downTo 0) {
            if (binEnergy[b] >= avgEnergy * 0.55) {
                outroCueLocal = ((b + 1) * 200L).coerceAtMost(analyzedDurationMs)
                break
            }
        }
        val minOutro = (analyzedDurationMs - 20_000L).coerceAtLeast(0L)
        val maxEnd = absContentEndMs
        val outroVocalAbs = (windowOffsetMs + outroVocalLocal).coerceIn(absContentStartMs, maxEnd)
        val outroCueAbs = min(outroVocalAbs, (windowOffsetMs + outroCueLocal.coerceAtLeast(minOutro)).coerceIn(absContentStartMs, maxEnd))
        val introDropAbs = (windowOffsetMs + introDropLocal).coerceIn(absContentStartMs, maxEnd)
        val introVocalAbs = (windowOffsetMs + introVocalLocal).coerceIn(absContentStartMs, maxEnd)
        return PhraseCues(outroCueAbs, outroVocalAbs, introDropAbs, introVocalAbs)
    }

    private fun freqToBin(freqHz: Double): Int =
        (freqHz * fftSize / targetRate).roundToInt().coerceIn(1, fftSize / 2 - 1)

    private class SimpleBiquad(private val c: DoubleArray) {
        private var z1 = 0.0
        private var z2 = 0.0
        fun process(x: Double): Double {
            val y = c[0] * x + z1
            z1 = (c[1] * x - c[3] * y + z2).let { if (abs(it) < 1e-24) 0.0 else it }
            z2 = (c[2] * x - c[4] * y).let { if (abs(it) < 1e-24) 0.0 else it }
            return y
        }
    }

    companion object {
        const val TARGET_SAMPLE_RATE = 22_050
        const val FFT_SIZE = 1024
        const val HOP_SIZE = 256

        // Krumhansl-Schmuckler key-finding profiles (C..B)
        private val MAJOR_PROFILE = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
        private val MINOR_PROFILE = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)

        fun analyze(
            mediaId: String,
            interleavedSamples: FloatArray,
            sampleRate: Int,
            channels: Int,
            windowOffsetMs: Long = 0L,
            totalDurationMs: Long = 0L,
        ): TrackMixProfile {
            require(sampleRate > 0 && channels > 0)
            val extractor = AudioFeatureExtractor(mediaId, sampleRate, channels, windowOffsetMs, totalDurationMs)
            extractor.acceptInterleaved(interleavedSamples)
            return extractor.finish()
        }

        private fun highShelfCoeffs(freq: Double, gainDb: Double, q: Double, sr: Double): DoubleArray {
            val w = 2.0 * PI * freq.coerceAtMost(sr * 0.45) / sr
            val cs = cos(w)
            val alpha = sin(w) / (2.0 * q)
            val a = 10.0.pow(gainDb / 40.0)
            val root = 2.0 * sqrt(a) * alpha
            val b0 = a * ((a + 1) + (a - 1) * cs + root)
            val b1 = -2.0 * a * ((a - 1) + (a + 1) * cs)
            val b2 = a * ((a + 1) + (a - 1) * cs - root)
            val a0 = (a + 1) - (a - 1) * cs + root
            val a1 = 2.0 * ((a - 1) - (a + 1) * cs)
            val a2 = (a + 1) - (a - 1) * cs - root
            return doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        }

        private fun highPassCoeffs(freq: Double, q: Double, sr: Double): DoubleArray {
            val w = 2.0 * PI * freq.coerceAtMost(sr * 0.45) / sr
            val cs = cos(w)
            val alpha = sin(w) / (2.0 * q)
            val b0 = (1.0 + cs) / 2.0
            val b1 = -(1.0 + cs)
            val b2 = (1.0 + cs) / 2.0
            val a0 = 1.0 + alpha
            val a1 = -2.0 * cs
            val a2 = 1.0 - alpha
            return doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        }

        /** In-place iterative radix-2 Cooley-Tukey FFT. [re.size] must be a power of 2. */
        internal fun fftInPlace(re: DoubleArray, im: DoubleArray) {
            val n = re.size
            var j = 0
            for (i in 1 until n) {
                var bit = n shr 1
                while (j and bit != 0) {
                    j = j xor bit
                    bit = bit shr 1
                }
                j = j xor bit
                if (i < j) {
                    val tr = re[i]; re[i] = re[j]; re[j] = tr
                    val ti = im[i]; im[i] = im[j]; im[j] = ti
                }
            }
            var len = 2
            while (len <= n) {
                val half = len shr 1
                val ang = -2.0 * PI / len
                val wStepRe = cos(ang)
                val wStepIm = sin(ang)
                var i = 0
                while (i < n) {
                    var wRe = 1.0
                    var wIm = 0.0
                    for (k in 0 until half) {
                        val uRe = re[i + k]
                        val uIm = im[i + k]
                        val vRe = re[i + k + half] * wRe - im[i + k + half] * wIm
                        val vIm = re[i + k + half] * wIm + im[i + k + half] * wRe
                        re[i + k] = uRe + vRe
                        im[i + k] = uIm + vIm
                        re[i + k + half] = uRe - vRe
                        im[i + k + half] = uIm - vIm
                        val nextWRe = wRe * wStepRe - wIm * wStepIm
                        wIm = wRe * wStepIm + wIm * wStepRe
                        wRe = nextWRe
                    }
                    i += len
                }
                len = len shl 1
            }
        }
    }
}
