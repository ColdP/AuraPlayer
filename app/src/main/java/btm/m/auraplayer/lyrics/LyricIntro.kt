// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

/** Apple Music-style waiting dots before the first sung lyric line. */
internal object LyricIntro {
    const val MIN_INTRO_MS = 1200
    const val HANDOFF_MS = 420
    const val BREATH_MS = 4300f

    fun firstSungStartMs(lines: List<LyricLine>): Int {
        val sung = lines.firstOrNull { AiWordLyrics.isSungLine(it) } ?: lines.firstOrNull()
        return sung?.start ?: 0
    }

    fun enabled(lines: List<LyricLine>): Boolean = firstSungStartMs(lines) >= MIN_INTRO_MS

    fun active(lines: List<LyricLine>, positionMs: Int): Boolean {
        if (!enabled(lines)) return false
        return positionMs < firstSungStartMs(lines)
    }

    fun handoff(lines: List<LyricLine>, positionMs: Int): Boolean {
        if (!enabled(lines)) return false
        val start = firstSungStartMs(lines)
        return positionMs >= start - HANDOFF_MS && positionMs < start
    }
}
