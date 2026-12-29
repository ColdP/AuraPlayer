// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

internal data class AiWordPcm(val samples: FloatArray, val sampleRate: Int) {
    val durationMs: Int get() = if (sampleRate <= 0) 0 else (samples.size * 1000L / sampleRate).toInt()
}

/** On-device acoustic alignment of karaoke tokens against decoded song audio. */
internal object AiWordLyricAligner {
    private const val HOP_MS = 10
    private const val MIN_TOKEN_MS = 40

    fun align(
        lines: List<LyricLine>,
        pcm: AiWordPcm,
        language: AiWordLanguage = AiWordLyrics.detectLanguage(lines),
    ): List<AiWordTiming?> {
        if (pcm.samples.isEmpty() || pcm.sampleRate <= 0) return List(lines.size) { null }
        val hop = max(1, pcm.sampleRate * HOP_MS / 1000)
        val rawEnergy = energyFrames(pcm.samples, hop)
        val energy = smoothFrames(rawEnergy)
        val onsets = onsetFrames(energy)
        return lines.mapIndexed { index, line ->
            if (line.hasWordTiming() || !AiWordLyrics.isSungLine(line)) return@mapIndexed null
            val lineLanguage = lineLanguage(line, language)
            val tokens = AiWordLyrics.tokenize(line.text, lineLanguage)
            if (tokens.isEmpty()) return@mapIndexed null
            val start = line.start.coerceAtLeast(0)
            val nextStart = AiWordLyrics.nextStrictlyLaterStart(lines, index) ?: max(line.end, start + 4000)
            val pcmCap = pcm.durationMs.coerceAtLeast(start + 1)
            val upper = min(nextStart, pcmCap).coerceAtLeast(start + 1)
            val desiredEnd = max(line.end, start + tokens.size * MIN_TOKEN_MS)
            val end = desiredEnd.coerceIn(start + 1, max(start + 1, upper))
            alignLine(tokens, start, end, line.text.length, energy, onsets)
        }
    }

    internal fun alignLine(
        tokens: List<AiWordToken>,
        startMs: Int,
        endMs: Int,
        energy: FloatArray,
        onsets: IntArray,
    ): AiWordTiming = alignLine(
        tokens = tokens,
        startMs = startMs,
        endMs = endMs,
        textLength = tokens.lastOrNull()?.endChar ?: 0,
        energy = energy,
        onsets = onsets,
    )

    internal fun alignLine(
        tokens: List<AiWordToken>,
        startMs: Int,
        endMs: Int,
        textLength: Int,
        energy: FloatArray,
        onsets: IntArray,
    ): AiWordTiming {
        val count = tokens.size
        val chars = IntArray(count) { tokens[it].endChar }
        val safeEnd = max(endMs, startMs + count)
        val availableMs = safeEnd - startMs
        val minStep = min(MIN_TOKEN_MS, max(1, availableMs / count))

        if (energy.isEmpty()) {
            val even = AiWordLyrics.evenTiming(tokens, startMs, safeEnd)
            return AiWordLyrics.sanitizeTiming(even, textLength, startMs, safeEnd) ?: even
        }

        val windowStart = (startMs / HOP_MS).coerceIn(0, energy.lastIndex)
        val windowEnd = ((safeEnd + HOP_MS - 1) / HOP_MS).coerceIn(windowStart + 1, energy.size)
        val active = activeRange(energy, windowStart, windowEnd)
        val activeStartMs = (active.first * HOP_MS).coerceIn(startMs, safeEnd - count * minStep)
        val activeEndMs = max(
            activeStartMs + count * minStep,
            (active.second * HOP_MS).coerceIn(startMs + count * minStep, safeEnd),
        )
        val localWindow = energy.copyOfRange(windowStart, windowEnd)
        val localOnsets = mergeOnsets(
            onsets.filter { it in active.first until active.second },
            localOnsetFrames(localWindow, windowStart),
        )

        val starts = IntArray(count)
        val ends = IntArray(count)
        if (localOnsets.size >= count) {
            for (i in 0 until count) {
                val pick = localOnsets[i * localOnsets.size / count]
                starts[i] = (pick * HOP_MS).coerceIn(startMs, safeEnd)
            }
        } else {
            val spanFrames = (active.second - active.first).coerceAtLeast(1)
            val weights = FloatArray(spanFrames) { offset ->
                energy.getOrElse(active.first + offset) { 0f }.coerceAtLeast(0.0001f)
            }
            val total = weights.sum()
            var cumulative = 0f
            var cursor = 0
            for (i in 0 until count) {
                val target = total * i / count
                while (cursor < weights.lastIndex && cumulative + weights[cursor] < target) {
                    cumulative += weights[cursor]
                    cursor++
                }
                starts[i] = ((active.first + cursor) * HOP_MS).coerceIn(startMs, safeEnd)
            }
            // Snap gently to nearby onsets without violating neighbor order.
            localOnsets.forEachIndexed { onsetIndex, frame ->
                val token = (onsetIndex * count / localOnsets.size.coerceAtLeast(1)).coerceIn(0, count - 1)
                val snapped = frame * HOP_MS
                val lowerBound = if (token > 0) starts[token - 1] + minStep else startMs
                val upperBound = if (token + 1 < count) starts[token + 1] - minStep else safeEnd - minStep
                if (abs(snapped - starts[token]) <= 80 && snapped in lowerBound..upperBound) {
                    starts[token] = snapped
                }
            }
        }

        val maxFirstStart = (safeEnd - count * minStep).coerceAtLeast(startMs)
        starts[0] = starts[0].coerceIn(startMs, maxFirstStart)
        for (i in 1 until count) {
            val maxThisStart = (safeEnd - (count - i) * minStep).coerceAtLeast(starts[i - 1] + minStep)
            starts[i] = starts[i].coerceIn(starts[i - 1] + minStep, maxThisStart)
        }
        for (i in 0 until count) {
            val next = if (i + 1 < count) starts[i + 1] else safeEnd.coerceAtMost(max(activeEndMs, starts[i] + minStep))
            ends[i] = max(starts[i] + minStep, next).coerceAtMost(safeEnd)
        }
        if (ends.last() < safeEnd && safeEnd - ends.last() < 1200) {
            ends[count - 1] = safeEnd
        }

        val raw = AiWordTiming(starts, ends, chars)
        return AiWordLyrics.sanitizeTiming(raw, textLength, startMs, safeEnd) ?: raw
    }

    internal fun energyFrames(samples: FloatArray, hop: Int): FloatArray {
        if (samples.isEmpty() || hop <= 0) return FloatArray(0)
        val frames = (samples.size + hop - 1) / hop
        return FloatArray(frames) { frame ->
            val from = frame * hop
            val to = min(samples.size, from + hop)
            var sum = 0.0
            for (i in from until to) {
                val v = samples[i]
                sum += v * v
            }
            sqrt((sum / (to - from).coerceAtLeast(1)).toFloat())
        }
    }

    private fun smoothFrames(energy: FloatArray): FloatArray {
        if (energy.size < 3) return energy
        return FloatArray(energy.size) { i ->
            val prev = energy[max(0, i - 1)]
            val curr = energy[i]
            val next = energy[min(energy.lastIndex, i + 1)]
            prev * 0.25f + curr * 0.5f + next * 0.25f
        }
    }

    internal fun onsetFrames(energy: FloatArray): IntArray {
        if (energy.size < 3) return IntArray(0)
        val floor = percentile(energy, 0.35f).coerceAtLeast(0.008f)
        val found = ArrayList<Int>()
        for (i in 1 until energy.size) {
            val rise = energy[i] - energy[i - 1]
            if (energy[i] >= floor && rise > floor * 0.45f && energy[i] > energy[i - 1] * 1.28f) {
                if (found.isEmpty() || i - found.last() >= 4) found.add(i)
            }
        }
        return found.toIntArray()
    }

    private fun localOnsetFrames(window: FloatArray, offset: Int): List<Int> {
        if (window.size < 3) return emptyList()
        val floor = percentile(window, 0.30f).coerceAtLeast(0.004f)
        val peak = window.maxOrNull() ?: return emptyList()
        if (peak < 0.006f) return emptyList()
        val minHeight = max(floor, peak * 0.22f)
        val found = ArrayList<Int>()
        for (i in 1 until window.size) {
            val rise = window[i] - window[i - 1]
            if (window[i] >= minHeight && rise > minHeight * 0.28f && window[i] > window[i - 1] * 1.20f) {
                val frame = offset + i
                if (found.isEmpty() || frame - found.last() >= 4) found.add(frame)
            }
        }
        return found
    }

    private fun mergeOnsets(primary: List<Int>, fallback: List<Int>): List<Int> {
        if (primary.isEmpty()) return fallback
        if (fallback.isEmpty()) return primary
        val merged = (primary + fallback).sorted()
        val dedup = ArrayList<Int>(merged.size)
        for (frame in merged) {
            if (dedup.isEmpty() || frame - dedup.last() >= 4) dedup.add(frame)
        }
        return dedup
    }

    private fun activeRange(energy: FloatArray, start: Int, end: Int): Pair<Int, Int> {
        if (energy.isEmpty()) return 0 to 1
        val from = start.coerceIn(0, energy.lastIndex)
        val to = end.coerceIn(from + 1, energy.size)
        val slice = energy.copyOfRange(from, to)
        val peak = slice.maxOrNull() ?: 0f
        if (peak <= 0.004f) return from to to
        val floor = max(percentile(slice, 0.35f), peak * 0.16f).coerceAtLeast(0.006f)
        var first = from
        while (first < to - 1 && energy[first] < floor) first++
        var last = to
        while (last > first + 1 && energy[last - 1] < floor) last--
        return first to last
    }

    private fun percentile(values: FloatArray, fraction: Float): Float {
        if (values.isEmpty()) return 0f
        val copy = values.copyOf()
        copy.sort()
        val index = ((copy.size - 1) * fraction).toInt().coerceIn(0, copy.lastIndex)
        return copy[index]
    }

    private fun lineLanguage(line: LyricLine, fallback: AiWordLanguage): AiWordLanguage {
        val detected = AiWordLyrics.detectLanguage(listOf(line))
        return if (detected == AiWordLanguage.OTHER) fallback else detected
    }
}
