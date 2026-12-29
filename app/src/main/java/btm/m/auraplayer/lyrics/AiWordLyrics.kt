// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal enum class AiWordLanguage { ZH, JA, EN, OTHER }

internal data class AiWordToken(val startChar: Int, val endChar: Int)

internal data class AiWordTiming(
    val sylStart: IntArray,
    val sylEnd: IntArray,
    val charEnd: IntArray,
)

internal data class AiWordBorrowResult(
    val lines: List<LyricLine>,
    val matchedLines: Int,
    val exactLines: Int,
    val medianAbsErrorMs: Int,
)

/** Language detection, karaoke tokenization, and word-timing helpers for AI lyrics. */
internal object AiWordLyrics {
    private val credit = Regex(
        """^(?:(?:作\s*[詞词曲]|[編编]\s*曲|演\s*唱|和\s*[聲声]|混\s*音|制\s*作\s*人|製\s*作\s*人|歌\s*[詞词]\s*翻\s*[譯译]|lyrics|music|vocals?|arrangement|producer|translation)\s*[:：]|(?:written|composed|produced|performed)\s+by\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val sectionLabel = Regex("""^\[[^\]]+]$""")
    private val smallKana = setOf(
        'ぁ', 'ぃ', 'ぅ', 'ぇ', 'ぉ', 'ゃ', 'ゅ', 'ょ', 'ゎ',
        'ァ', 'ィ', 'ゥ', 'ェ', 'ォ', 'ャ', 'ュ', 'ョ', 'ヮ', 'ヵ', 'ヶ',
        'っ', 'ッ',
    )
    private val openingPunct = setOf(
        '(', '（', '[', '［', '{', '｛', '<', '＜', '「', '『', '《', '〈', '【', '〖', '“', '‘', '"', '\'', '«', '‹',
    )
    private const val OFFSET_SEARCH_MS = 5000
    private const val OFFSET_INLIER_MS = 1200
    private const val MATCH_WINDOW_MS = 1500
    private const val MIN_SIMILARITY = 0.65

    fun hasNativeWordTiming(lines: List<LyricLine>): Boolean {
        val sung = lines.filter { isSungLine(it) }
        if (sung.isEmpty()) return false
        val timed = sung.count { it.hasWordTiming() }
        return timed * 2 >= sung.size
    }

    fun detectLanguage(lines: List<LyricLine>): AiWordLanguage {
        var kana = 0
        var han = 0
        var latin = 0
        var hangul = 0
        var other = 0
        for (line in lines) {
            if (!isSungLine(line)) continue
            val text = Normalizer.normalize(line.text, Normalizer.Form.NFKC)
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                i += Character.charCount(cp)
                if (!Character.isLetter(cp)) continue
                when (Character.UnicodeScript.of(cp)) {
                    Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> kana++
                    Character.UnicodeScript.HAN -> han++
                    Character.UnicodeScript.LATIN -> latin++
                    Character.UnicodeScript.HANGUL -> hangul++
                    else -> other++
                }
            }
        }
        val letters = kana + han + latin + hangul + other
        if (letters == 0) return AiWordLanguage.OTHER
        if (kana > 0 && kana * 8 >= letters) return AiWordLanguage.JA
        if (han > latin && han > hangul && han * 2 >= letters) return AiWordLanguage.ZH
        if (latin > han && latin > hangul && latin * 2 >= letters) return AiWordLanguage.EN
        if (kana > 0) return AiWordLanguage.JA
        return AiWordLanguage.OTHER
    }

    fun supports(lines: List<LyricLine>): Boolean =
        detectLanguage(lines) != AiWordLanguage.OTHER

    fun isSungLine(line: LyricLine): Boolean {
        val text = line.text.trim()
        if (text.isEmpty()) return false
        if (credit.containsMatchIn(text) || sectionLabel.matches(text)) return false
        return text.any { it.isLetterOrDigit() }
    }

    fun tokenize(
        text: String,
        language: AiWordLanguage = detectLanguage(
            listOf(LyricLine(text, null, 0, 1, false, null, null, null)),
        ),
    ): List<AiWordToken> {
        if (text.isEmpty()) return emptyList()
        return when (language) {
            AiWordLanguage.EN -> tokenizeEnglish(text)
            AiWordLanguage.JA -> tokenizeJapanese(text)
            AiWordLanguage.ZH -> tokenizeChinese(text)
            AiWordLanguage.OTHER -> emptyList()
        }
    }

    fun withWordTiming(line: LyricLine, timing: AiWordTiming): LyricLine {
        val copy = LyricLine(
            line.text, line.translation, line.roma, line.start, line.end, line.opposite,
            timing.sylStart, timing.sylEnd, timing.charEnd,
        )
        copy.bg = line.bg
        return copy
    }

    fun applyTiming(lines: List<LyricLine>, timings: List<AiWordTiming?>): List<LyricLine> {
        if (lines.size != timings.size) return lines
        return lines.mapIndexed { index, line ->
            val timing = timings[index]
            if (timing == null || line.hasWordTiming() || !isSungLine(line)) return@mapIndexed line
            val nextStart = nextStrictlyLaterStart(lines, index)
            val sanitized = sanitizeTiming(timing, line.text.length, line.start.coerceAtLeast(0), nextStart)
                ?: return@mapIndexed line
            withWordTiming(line, sanitized)
        }
    }

    fun borrowWordTiming(own: List<LyricLine>, other: List<LyricLine>): List<LyricLine>? =
        borrowWordTimingResult(own, other)?.lines

    fun borrowWordTimingResult(own: List<LyricLine>, other: List<LyricLine>): AiWordBorrowResult? {
        if (own.isEmpty() || other.isEmpty() || !hasNativeWordTiming(other)) return null
        val sungCount = own.count { isSungLine(it) }
        if (sungCount == 0) return null

        val rawMatches = ArrayList<Int>()
        for (line in own) {
            if (!isSungLine(line)) continue
            val key = letters(line.text)
            if (key.length < 2) continue
            var bestDelta = Int.MAX_VALUE
            var bestScore = 0.0
            for (candidate in other) {
                val delta = candidate.start - line.start
                if (abs(delta) > OFFSET_SEARCH_MS) continue
                val sim = similarity(key, letters(candidate.text))
                if (sim < MIN_SIMILARITY) continue
                if (sim > bestScore + 0.05 || (abs(sim - bestScore) <= 0.05 && abs(delta) < abs(bestDelta))) {
                    bestScore = sim
                    bestDelta = delta
                }
            }
            if (bestDelta != Int.MAX_VALUE) rawMatches.add(bestDelta)
        }
        val minRequired = if (sungCount == 1) 1 else max(2, (sungCount * 2 + 4) / 5)
        if (rawMatches.size < minRequired) return null

        rawMatches.sort()
        val initialShift = rawMatches[rawMatches.size / 2]
        val inliers = rawMatches.filter { abs(it - initialShift) <= OFFSET_INLIER_MS }
        if (inliers.size < minRequired) return null
        val shift = inliers[inliers.size / 2]

        val songLanguage = detectLanguage(own)
        var minOtherIndex = 0
        var borrowed = 0
        var exact = 0
        val errors = ArrayList<Int>()

        val out = own.mapIndexed { index, line ->
            if (line.hasWordTiming() || !isSungLine(line)) return@mapIndexed line
            val ownKey = letters(line.text)
            if (ownKey.isEmpty()) return@mapIndexed line

            var bestIdx = -1
            var bestRank = Double.NEGATIVE_INFINITY
            var bestAbsErr = Int.MAX_VALUE
            for (j in minOtherIndex until other.size) {
                val candidate = other[j]
                val absErr = abs((candidate.start - shift) - line.start)
                if (absErr > MATCH_WINDOW_MS) {
                    if (candidate.start - shift > line.start + MATCH_WINDOW_MS) break
                    continue
                }
                if (!candidate.hasWordTiming()) continue
                val candKey = letters(candidate.text)
                val sim = similarity(ownKey, candKey)
                if (sim < MIN_SIMILARITY) continue
                val rank = sim * 1000.0 - absErr * 0.25
                if (rank > bestRank) {
                    bestRank = rank
                    bestIdx = j
                    bestAbsErr = absErr
                }
            }
            if (bestIdx < 0) return@mapIndexed line

            val match = other[bestIdx]
            val maxEndMs = nextStrictlyLaterStart(own, index)
            val remapped = remapTiming(line, match, shift, maxEndMs, songLanguage) ?: return@mapIndexed line
            minOtherIndex = bestIdx + 1
            borrowed++
            if (line.text == match.text) exact++
            errors.add(bestAbsErr)
            withWordTiming(line, remapped)
        }

        if (borrowed * 2 < sungCount) return null
        errors.sort()
        val medianErr = if (errors.isEmpty()) 0 else errors[errors.size / 2]
        return AiWordBorrowResult(out, borrowed, exact, medianErr)
    }

    /**
     * Ensures every syllable has strictly increasing character ranges covering 1..textLength and
     * strictly monotonic, non-overlapping timestamps bounded inside [minStartMs, maxEndMs].
     */
    internal fun sanitizeTiming(
        timing: AiWordTiming,
        textLength: Int,
        minStartMs: Int,
        maxEndMs: Int? = null,
    ): AiWordTiming? {
        if (textLength <= 0) return null
        val n = min(timing.sylStart.size, min(timing.sylEnd.size, timing.charEnd.size))
        if (n <= 0) return null

        val rawStarts = ArrayList<Int>(n)
        val rawEnds = ArrayList<Int>(n)
        val rawChars = ArrayList<Int>(n)
        var prevChar = 0
        for (i in 0 until n) {
            val cEnd = timing.charEnd[i].coerceIn(0, textLength)
            if (cEnd <= prevChar) continue
            val s = timing.sylStart[i].coerceAtLeast(0)
            val e = max(timing.sylEnd[i], s + 1)
            rawStarts.add(s)
            rawEnds.add(e)
            rawChars.add(cEnd)
            prevChar = cEnd
        }
        if (rawChars.isEmpty()) return null
        rawChars[rawChars.lastIndex] = textLength

        val count = rawStarts.size
        val starts = IntArray(count)
        val ends = IntArray(count)
        val chars = IntArray(count) { rawChars[it] }

        val floorMs = minStartMs.coerceAtLeast(0)
        // First pass: clamp to floor and enforce monotonic non-overlapping order while
        // pulling the previous end back to keep the next syllable's attack on beat.
        var prevStart = floorMs
        for (i in 0 until count) {
            val s = rawStarts[i].coerceAtLeast(prevStart)
            val e = max(rawEnds[i], s + 1)
            if (i > 0 && s < ends[i - 1]) {
                if (s > starts[i - 1]) {
                    ends[i - 1] = s
                    starts[i] = s
                } else {
                    starts[i] = ends[i - 1]
                }
            } else {
                starts[i] = s
            }
            ends[i] = max(e, starts[i] + 1)
            prevStart = starts[i]
        }

        // Second pass: if the line spills past the next line's start, compress smoothly into
        // [floorMs, maxEndMs] so focus and sweep never cross backwards or overlap lines.
        if (maxEndMs != null && maxEndMs > floorMs && ends.last() > maxEndMs) {
            val available = maxEndMs - floorMs
            if (available >= count) {
                val oldStart = starts.first()
                val oldSpan = (ends.last() - oldStart).coerceAtLeast(1)
                for (i in 0 until count) {
                    val minPos = if (i == 0) floorMs else ends[i - 1]
                    val maxStart = maxEndMs - (count - i)
                    val mappedStart = floorMs + ((starts[i] - oldStart).toLong() * available / oldSpan).toInt()
                    val s = mappedStart.coerceIn(minPos, max(minPos, maxStart))
                    val maxEnd = maxEndMs - (count - 1 - i)
                    val mappedEnd = floorMs + ((ends[i] - oldStart).toLong() * available / oldSpan).toInt()
                    val e = mappedEnd.coerceIn(s + 1, max(s + 1, maxEnd))
                    starts[i] = s
                    ends[i] = e
                }
            } else {
                // Fewer milliseconds than syllables: pack tightly without spilling backwards.
                val startBase = (maxEndMs - count).coerceAtLeast(0)
                for (i in 0 until count) {
                    starts[i] = startBase + i
                    ends[i] = startBase + i + 1
                }
            }
        }

        return AiWordTiming(starts, ends, chars)
    }

    internal fun nextStrictlyLaterStart(lines: List<LyricLine>, index: Int): Int? {
        val currentStart = lines.getOrNull(index)?.start ?: return null
        for (i in index + 1 until lines.size) {
            if (!isSungLine(lines[i])) continue
            if (lines[i].start > currentStart) return lines[i].start
        }
        return null
    }

    fun fingerprint(lines: List<LyricLine>): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        for (line in lines) {
            digest.update(line.start.toString().toByteArray())
            digest.update(0)
            digest.update(line.text.toByteArray())
            digest.update(0)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun tokenizeEnglish(text: String): List<AiWordToken> {
        val tokens = ArrayList<AiWordToken>()
        var i = 0
        while (i < text.length) {
            while (i < text.length && text[i].isWhitespace()) i++
            if (i >= text.length) break
            val start = i
            while (i < text.length && !text[i].isWhitespace()) i++
            tokens.add(AiWordToken(start, i))
        }
        return tokens.ifEmpty { listOf(AiWordToken(0, text.length)) }
    }

    private fun tokenizeChinese(text: String): List<AiWordToken> {
        val tokens = ArrayList<AiWordToken>()
        var i = 0
        while (i < text.length) {
            while (i < text.length && text[i].isWhitespace()) i++
            if (i >= text.length) break
            val start = i
            while (i < text.length && text[i] in openingPunct) i++
            if (i >= text.length) {
                if (tokens.isNotEmpty()) {
                    val last = tokens.removeAt(tokens.lastIndex)
                    tokens.add(AiWordToken(last.startChar, i))
                } else {
                    tokens.add(AiWordToken(start, i))
                }
                break
            }
            val cp = text.codePointAt(i)
            val ch = text[i]
            if (isLatinWordChar(ch)) {
                i += Character.charCount(cp)
                while (i < text.length && isLatinWordChar(text[i])) i++
                while (i < text.length && isAttachPunctuation(text[i])) i++
                tokens.add(AiWordToken(start, i))
                continue
            }
            i += Character.charCount(cp)
            while (i < text.length && isAttachPunctuation(text[i]) && text[i] !in openingPunct) i++
            tokens.add(AiWordToken(start, i))
        }
        return tokens
    }

    private fun tokenizeJapanese(text: String): List<AiWordToken> {
        val tokens = ArrayList<AiWordToken>()
        var i = 0
        while (i < text.length) {
            while (i < text.length && text[i].isWhitespace()) i++
            if (i >= text.length) break
            val start = i
            while (i < text.length && text[i] in openingPunct) i++
            if (i >= text.length) {
                if (tokens.isNotEmpty()) {
                    val last = tokens.removeAt(tokens.lastIndex)
                    tokens.add(AiWordToken(last.startChar, i))
                } else {
                    tokens.add(AiWordToken(start, i))
                }
                break
            }
            val cp = text.codePointAt(i)
            val ch = text[i]
            if (isLatinWordChar(ch)) {
                i += Character.charCount(cp)
                while (i < text.length && isLatinWordChar(text[i])) i++
                while (i < text.length && isAttachPunctuation(text[i]) && text[i] !in openingPunct) i++
                tokens.add(AiWordToken(start, i))
                continue
            }
            i += Character.charCount(cp)
            while (
                i < text.length &&
                (text[i] in smallKana || text[i] == 'ー' || (isAttachPunctuation(text[i]) && text[i] !in openingPunct))
            ) i++
            tokens.add(AiWordToken(start, i))
        }
        return tokens
    }

    private fun remapTiming(
        own: LyricLine,
        other: LyricLine,
        shift: Int,
        maxEndMs: Int?,
        language: AiWordLanguage,
    ): AiWordTiming? {
        val starts = other.syllableStarts ?: return null
        val ends = other.syllableEnds ?: return null
        val chars = other.characterEnds ?: return null
        val count = min(starts.size, min(ends.size, chars.size))
        if (count == 0) return null

        val shiftedStart = IntArray(count) { (starts[it] - shift).coerceAtLeast(0) }
        val shiftedEnd = IntArray(count) { index ->
            max(ends[index] - shift, shiftedStart[index] + 1)
        }
        val floorMs = own.start.coerceAtLeast(0)
        val upperBound = maxEndMs ?: max(own.end, shiftedEnd.last())

        if (own.text == other.text) {
            return sanitizeTiming(
                AiWordTiming(shiftedStart, shiftedEnd, chars.copyOf(count)),
                own.text.length,
                floorMs,
                upperBound,
            )
        }

        val lineLang = detectLanguage(listOf(own)).let { if (it == AiWordLanguage.OTHER) language else it }
        val ownTokens = tokenize(own.text, lineLang)
        if (ownTokens.isEmpty()) return null

        if (ownTokens.size == count) {
            return sanitizeTiming(
                AiWordTiming(shiftedStart, shiftedEnd, IntArray(count) { ownTokens[it].endChar }),
                own.text.length,
                floorMs,
                upperBound,
            )
        }

        // Interpolate token boundaries along the source syllable timing curve so pauses and
        // phrasing are preserved even when punctuation or tokenization differs.
        val srcLen = other.text.length.coerceAtLeast(1).toDouble()
        val ownLen = own.text.length.coerceAtLeast(1).toDouble()
        val cleanSrc = sanitizeTiming(
            AiWordTiming(shiftedStart, shiftedEnd, chars.copyOf(count)),
            other.text.length,
            floorMs,
            upperBound,
        ) ?: return null

        fun timeAtFraction(frac: Double): Int {
            val targetChar = frac.coerceIn(0.0, 1.0) * srcLen
            var prevChar = 0.0
            for (k in cleanSrc.charEnd.indices) {
                val cEnd = cleanSrc.charEnd[k].toDouble()
                if (targetChar <= cEnd || k == cleanSrc.charEnd.lastIndex) {
                    val span = (cEnd - prevChar).coerceAtLeast(1.0)
                    val local = ((targetChar - prevChar) / span).coerceIn(0.0, 1.0)
                    return cleanSrc.sylStart[k] + ((cleanSrc.sylEnd[k] - cleanSrc.sylStart[k]) * local).toInt()
                }
                prevChar = cEnd
            }
            return cleanSrc.sylEnd.last()
        }

        val outStart = IntArray(ownTokens.size)
        val outEnd = IntArray(ownTokens.size)
        val outChar = IntArray(ownTokens.size)
        for (i in ownTokens.indices) {
            val fStart = ownTokens[i].startChar / ownLen
            val fEnd = ownTokens[i].endChar / ownLen
            outStart[i] = timeAtFraction(fStart)
            outEnd[i] = max(outStart[i] + 1, timeAtFraction(fEnd))
            outChar[i] = ownTokens[i].endChar
        }
        return sanitizeTiming(AiWordTiming(outStart, outEnd, outChar), own.text.length, floorMs, upperBound)
    }

    fun evenTiming(tokens: List<AiWordToken>, start: Int, end: Int): AiWordTiming {
        val count = tokens.size.coerceAtLeast(1)
        val span = (end - start).coerceAtLeast(count).toLong()
        val sylStart = IntArray(count)
        val sylEnd = IntArray(count)
        val charEnd = IntArray(count)
        for (i in 0 until count) {
            sylStart[i] = start + (span * i / count).toInt()
            sylEnd[i] = start + (span * (i + 1) / count).toInt()
            charEnd[i] = tokens.getOrNull(i)?.endChar ?: tokens.lastOrNull()?.endChar ?: 0
        }
        return AiWordTiming(sylStart, sylEnd, charEnd)
    }

    private fun letters(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC)
            .lowercase(Locale.ROOT)
            .filter { it.isLetterOrDigit() }

    private fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val short = if (a.length <= b.length) a else b
        val long = if (a.length <= b.length) b else a
        if (short.length >= 4 && short.length * 2 >= long.length && long.contains(short)) {
            return short.length.toDouble() / long.length.toDouble() * 0.5 + 0.5
        }
        if (short.length < 2 || long.length < 2) return 0.0
        val aBigrams = HashMap<String, Int>(a.length)
        for (i in 0 until a.length - 1) {
            val g = a.substring(i, i + 2)
            aBigrams[g] = (aBigrams[g] ?: 0) + 1
        }
        var overlap = 0
        for (i in 0 until b.length - 1) {
            val g = b.substring(i, i + 2)
            val left = aBigrams[g] ?: 0
            if (left > 0) {
                overlap++
                aBigrams[g] = left - 1
            }
        }
        return (2.0 * overlap) / ((a.length - 1) + (b.length - 1))
    }

    private fun isLatinWordChar(ch: Char): Boolean =
        ch.isLetterOrDigit() && ch.code <= 0x024F || ch == '\'' || ch == '’'

    private fun isAttachPunctuation(ch: Char): Boolean =
        !ch.isLetterOrDigit() && !ch.isWhitespace()
}
