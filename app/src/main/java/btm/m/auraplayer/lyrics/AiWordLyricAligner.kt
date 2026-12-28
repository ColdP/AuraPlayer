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
        val energy = energyFrames(pcm.samples, hop)
        val onsets = onsetFrames(energy)
        return lines.mapIndexed { index, line ->
            if (line.hasWordTiming() || !AiWordLyrics.isSungLine(line)) return@mapIndexed null
            val lineLanguage = lineLanguage(line, language)
            val tokens = AiWordLyrics.tokenize(line.text, lineLanguage)
            if (tokens.isEmpty()) return@mapIndexed null
            val start = line.start.coerceAtLeast(0)
            val nextStart = lines.getOrNull(index + 1)?.start ?: (start + 4000)
            val end = max(line.end, start + tokens.size * MIN_TOKEN_MS)
                .coerceAtMost(max(nextStart, start + tokens.size * MIN_TOKEN_MS))
                .coerceAtMost(pcm.durationMs.coerceAtLeast(start + tokens.size * MIN_TOKEN_MS))
            alignLine(tokens, start, end, energy, onsets)
        }
    }

    internal fun alignLine(
        tokens: List<AiWordToken>,
        startMs: Int,
        endMs: Int,
        energy: FloatArray,
        onsets: IntArray,
    ): AiWordTiming {
        val count = tokens.size
        val windowStart = (startMs / HOP_MS).coerceIn(0, energy.lastIndex.coerceAtLeast(0))
        val windowEnd = (endMs / HOP_MS).coerceIn(windowStart + 1, energy.size)
        val active = activeRange(energy, windowStart, windowEnd)
        val activeStartMs = active.first * HOP_MS
        val activeEndMs = max(active.second * HOP_MS, activeStartMs + count * MIN_TOKEN_MS)
        val localOnsets = onsets.filter { it in active.first until active.second }
        val starts = IntArray(count)
        val ends = IntArray(count)
        val chars = IntArray(count) { tokens[it].endChar }
        if (localOnsets.size >= count) {
            for (i in 0 until count) {
                val pick = localOnsets[i * localOnsets.size / count]
                starts[i] = pick * HOP_MS
            }
        } else {
            val weights = FloatArray((active.second - active.first).coerceAtLeast(1)) { offset ->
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
                starts[i] = (active.first + cursor) * HOP_MS
            }
            localOnsets.forEachIndexed { onsetIndex, frame ->
                val token = (onsetIndex * count / localOnsets.size.coerceAtLeast(1)).coerceIn(0, count - 1)
                val snapped = frame * HOP_MS
                if (abs(snapped - starts[token]) <= 80) starts[token] = snapped
            }
        }
        starts[0] = starts[0].coerceIn(startMs, activeEndMs)
        for (i in 1 until count) {
            starts[i] = starts[i].coerceAtLeast(starts[i - 1] + MIN_TOKEN_MS)
        }
        val lastLimit = max(endMs, starts.last() + MIN_TOKEN_MS)
        for (i in 0 until count) {
            val next = if (i + 1 < count) starts[i + 1] else lastLimit.coerceAtMost(activeEndMs.coerceAtLeast(starts[i] + MIN_TOKEN_MS))
            ends[i] = max(starts[i] + MIN_TOKEN_MS, next)
        }
        if (ends.last() < endMs && endMs - ends.last() < 1200) ends[count - 1] = endMs
        return AiWordTiming(starts, ends, chars)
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

    private fun activeRange(energy: FloatArray, start: Int, end: Int): Pair<Int, Int> {
        if (energy.isEmpty()) return 0 to 1
        val from = start.coerceIn(0, energy.lastIndex)
        val to = end.coerceIn(from + 1, energy.size)
        val floor = percentile(energy.copyOfRange(from, to), 0.4f).coerceAtLeast(0.01f)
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
