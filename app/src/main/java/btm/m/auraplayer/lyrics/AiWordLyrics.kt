// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

internal enum class AiWordLanguage { ZH, JA, EN, OTHER }

internal data class AiWordToken(val startChar: Int, val endChar: Int)

internal data class AiWordTiming(
    val sylStart: IntArray,
    val sylEnd: IntArray,
    val charEnd: IntArray,
)

/** Language detection, karaoke tokenization, and word-timing helpers for AI lyrics. */
internal object AiWordLyrics {
    private val credit = Regex(
        """^(?:(?:作[詞词曲]|[編编]曲|演唱|和聲|和声|混音|制作人|製作人|歌[詞词]翻[譯译]|lyrics|music|vocals?|arrangement|producer|translation)\s*[:：]|(?:written|composed|produced|performed)\s+by\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val sectionLabel = Regex("""^\[[^\]]+]$""")
    private val smallKana = setOf(
        'ぁ', 'ぃ', 'ぅ', 'ぇ', 'ぉ', 'ゃ', 'ゅ', 'ょ', 'ゎ',
        'ァ', 'ィ', 'ゥ', 'ェ', 'ォ', 'ャ', 'ュ', 'ョ', 'ヮ', 'ヵ', 'ヶ',
    )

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

    fun tokenize(text: String, language: AiWordLanguage = detectLanguage(listOf(
        LyricLine(text, null, 0, 1, false, null, null, null),
    ))): List<AiWordToken> {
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
            if (timing == null || line.hasWordTiming() || !isSungLine(line)) line
            else withWordTiming(line, timing)
        }
    }

    fun borrowWordTiming(own: List<LyricLine>, other: List<LyricLine>): List<LyricLine>? {
        if (own.isEmpty() || other.isEmpty() || !hasNativeWordTiming(other)) return null
        val gaps = ArrayList<Int>()
        for (line in own) {
            val key = letters(line.text)
            if (key.length < 2) continue
            var best = Int.MAX_VALUE
            for (candidate in other) {
                val delta = candidate.start - line.start
                if (abs(delta) <= 5000 && abs(delta) < abs(best) && sameWords(key, letters(candidate.text))) {
                    best = delta
                }
            }
            if (best != Int.MAX_VALUE) gaps.add(best)
        }
        if (gaps.size * 5 < own.size * 2) return null
        gaps.sort()
        val shift = gaps[gaps.size / 2]
        var borrowed = 0
        val out = own.map { line ->
            if (line.hasWordTiming() || !isSungLine(line)) return@map line
            val match = other.minByOrNull { abs((it.start - shift) - line.start) }
                ?.takeIf { abs((it.start - shift) - line.start) <= 1500 && it.hasWordTiming() }
                ?: return@map line
            val remapped = remapTiming(line, match, shift) ?: return@map line
            borrowed++
            withWordTiming(line, remapped)
        }
        return if (borrowed * 2 >= own.count { isSungLine(it) }) out else null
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
            val ch = text[i]
            if (ch.isWhitespace()) {
                i++
                continue
            }
            if (isLatinWordChar(ch)) {
                val start = i
                i++
                while (i < text.length && isLatinWordChar(text[i])) i++
                tokens.add(AiWordToken(start, i))
                continue
            }
            val start = i
            i++
            while (i < text.length && isAttachPunctuation(text[i])) i++
            tokens.add(AiWordToken(start, i))
        }
        return tokens
    }

    private fun tokenizeJapanese(text: String): List<AiWordToken> {
        val tokens = ArrayList<AiWordToken>()
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (ch.isWhitespace()) {
                i++
                continue
            }
            if (isLatinWordChar(ch)) {
                val start = i
                i++
                while (i < text.length && isLatinWordChar(text[i])) i++
                tokens.add(AiWordToken(start, i))
                continue
            }
            val start = i
            i++
            while (i < text.length && (text[i] in smallKana || isAttachPunctuation(text[i]) || text[i] == 'ー')) i++
            tokens.add(AiWordToken(start, i))
        }
        return tokens
    }

    private fun remapTiming(own: LyricLine, other: LyricLine, shift: Int): AiWordTiming? {
        val starts = other.syllableStarts ?: return null
        val ends = other.syllableEnds ?: return null
        val chars = other.characterEnds ?: return null
        if (starts.isEmpty()) return null
        val shiftedStart = IntArray(starts.size) { (starts[it] - shift).coerceAtLeast(0) }
        val shiftedEnd = IntArray(ends.size) { index ->
            (ends[index] - shift).coerceAtLeast(shiftedStart[index] + 1)
        }
        if (own.text == other.text) {
            return AiWordTiming(shiftedStart, shiftedEnd, chars.copyOf())
        }
        val ownTokens = tokenize(own.text)
        if (ownTokens.isEmpty()) return null
        if (ownTokens.size == starts.size) {
            return AiWordTiming(shiftedStart, shiftedEnd, IntArray(ownTokens.size) { ownTokens[it].endChar })
        }
        val durationStart = shiftedStart.first()
        val durationEnd = shiftedEnd.last().coerceAtLeast(durationStart + ownTokens.size)
        return evenTiming(ownTokens, durationStart, durationEnd)
    }

    fun evenTiming(tokens: List<AiWordToken>, start: Int, end: Int): AiWordTiming {
        val count = tokens.size.coerceAtLeast(1)
        val span = (end - start).coerceAtLeast(count)
        val sylStart = IntArray(count)
        val sylEnd = IntArray(count)
        val charEnd = IntArray(count)
        for (i in 0 until count) {
            sylStart[i] = start + span * i / count
            sylEnd[i] = start + span * (i + 1) / count
            charEnd[i] = tokens.getOrNull(i)?.endChar ?: tokens.lastOrNull()?.endChar ?: 0
        }
        return AiWordTiming(sylStart, sylEnd, charEnd)
    }

    private fun letters(text: String): String =
        text.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun sameWords(a: String, b: String): Boolean {
        if (a == b) return true
        val short = if (a.length <= b.length) a else b
        val long = if (a.length <= b.length) b else a
        return short.length >= 4 && short.length * 2 >= long.length && long.contains(short)
    }

    private fun isLatinWordChar(ch: Char): Boolean =
        ch.isLetterOrDigit() && ch.code <= 0x024F || ch == '\'' || ch == '’'

    private fun isAttachPunctuation(ch: Char): Boolean =
        !ch.isLetterOrDigit() && !ch.isWhitespace()
}
