package btm.m.auraplayer.lyrics

import org.junit.Assert.*
import org.junit.Test

class AiWordLyricsTest {
    @Test fun detectsChineseJapaneseAndEnglish() {
        assertEquals(AiWordLanguage.ZH, AiWordLyrics.detectLanguage(LyricParse.parse("[00:01.00]月亮代表我的心\n[00:04.00]你问我爱你有多深")))
        assertEquals(AiWordLanguage.JA, AiWordLyrics.detectLanguage(LyricParse.parse("[00:01.00]君が好き\n[00:04.00]夜の中")))
        assertEquals(AiWordLanguage.EN, AiWordLyrics.detectLanguage(LyricParse.parse("[00:01.00]Hello darkness my old friend\n[00:04.00]I've come to talk")))
        assertEquals(AiWordLanguage.OTHER, AiWordLyrics.detectLanguage(LyricParse.parse("[00:01.00]안녕하세요\n[00:04.00]사랑해요")))
    }

    @Test fun tokenizesKaraokeUnitsForThreeLanguages() {
        assertEquals(listOf(0 to 1, 1 to 2, 2 to 3), AiWordLyrics.tokenize("月亮心", AiWordLanguage.ZH).map { it.startChar to it.endChar })
        val japanese = AiWordLyrics.tokenize("きゃっと", AiWordLanguage.JA)
        assertEquals("きゃ", "きゃっと".substring(japanese[0].startChar, japanese[0].endChar))
        assertEquals(listOf("Hello", "world"), AiWordLyrics.tokenize("Hello world", AiWordLanguage.EN).map {
            "Hello world".substring(it.startChar, it.endChar)
        })
    }

    @Test fun hidesAiOptionWhenNativeWordTimingExists() {
        val native = LyricParse.parse("[1000,2000](1000,1000,0)Hello (2000,1000,0)world\n[4000,1000](4000,1000,0)Again")
        assertTrue(AiWordLyrics.hasNativeWordTiming(native))
        val plain = LyricParse.parse("[00:01.00]Hello world\n[00:04.00]Again")
        assertFalse(AiWordLyrics.hasNativeWordTiming(plain))
    }

    @Test fun borrowsNetworkWordTimingOntoLineLyrics() {
        val own = LyricParse.parse("[00:01.00]Hello world\n[00:04.00]Again now")
        val other = LyricParse.parse("[1000,2000](1000,1000,0)Hello (2000,1000,0)world\n[4000,2000](4000,1000,0)Again (5000,1000,0)now")
        val borrowed = AiWordLyrics.borrowWordTiming(own, other)
        assertNotNull(borrowed)
        assertTrue(borrowed!!.all { it.hasWordTiming() })
        assertEquals("Hello world", borrowed[0].text)
    }

    @Test fun alignsTokensToSyntheticOnsets() {
        val sampleRate = 16000
        val samples = FloatArray(sampleRate * 3)
        fun burst(atMs: Int) {
            val start = atMs * sampleRate / 1000
            for (i in 0 until 400) {
                val index = start + i
                if (index in samples.indices) samples[index] = 0.8f
            }
        }
        burst(200); burst(700); burst(1200)
        val pcm = AiWordPcm(samples, sampleRate)
        val lines = listOf(LyricLine("月亮心", null, 0, 1800, false, null, null, null))
        val timing = AiWordLyricAligner.align(lines, pcm, AiWordLanguage.ZH).first()
        assertNotNull(timing)
        assertEquals(3, timing!!.sylStart.size)
        assertTrue(timing.sylStart[1] > timing.sylStart[0])
        assertTrue(timing.sylStart[2] > timing.sylStart[1])
    }

    @Test fun introDotsWaitForTheFirstSungLine() {
        val lines = LyricParse.parse("[00:00.00]作词：Someone\n[00:05.00]第一句歌词\n[00:08.00]第二句")
        assertEquals(5000, LyricIntro.firstSungStartMs(lines))
        assertTrue(LyricIntro.active(lines, 1200))
        assertTrue(LyricIntro.handoff(lines, 4700))
        assertFalse(LyricIntro.active(lines, 5000))
        val immediate = LyricParse.parse("[00:00.40]Too soon")
        assertFalse(LyricIntro.enabled(immediate))
    }

    @Test fun rejectsMismatchedLineAndKeepsMonotonicBorrowedTiming() {
        val own = LyricParse.parse("[00:01.00]Hello world\n[00:03.00]Different lyric\n[00:05.00]Again now")
        val other = LyricParse.parse(
            "[1000,2500](1000,1000,0)Hello (2000,1500,0)world\n" +
                "[3100,2500](3100,1000,0)Unrelated (4100,1500,0)line\n" +
                "[5000,2000](5000,1000,0)Again (6000,1000,0)now",
        )
        val borrowed = AiWordLyrics.borrowWordTiming(own, other)
        assertNotNull(borrowed)
        assertTrue(borrowed!![0].hasWordTiming())
        assertFalse(borrowed[1].hasWordTiming())
        assertTrue(borrowed[2].hasWordTiming())
        assertTrue(borrowed[0].syllableEnds!!.last() <= borrowed[2].syllableStarts!!.first())
    }

    @Test fun sanitizesOverlappingTimingAndPreventsSungCharsRollback() {
        val dirty = AiWordTiming(
            sylStart = intArrayOf(1000, 1200, 1100),
            sylEnd = intArrayOf(1600, 1500, 2500),
            charEnd = intArrayOf(1, 2, 3),
        )
        val clean = AiWordLyrics.sanitizeTiming(dirty, textLength = 3, minStartMs = 1000, maxEndMs = 2000)
        assertNotNull(clean)
        for (i in 1 until clean!!.sylStart.size) {
            assertTrue(clean.sylStart[i] >= clean.sylEnd[i - 1])
        }
        assertTrue(clean.sylEnd.last() <= 2000)

        val line = LyricLine("月亮心", null, 1000, 2500, false, dirty.sylStart, dirty.sylEnd, dirty.charEnd)
        var prev = 0f
        for (ms in 900..2600 step 25) {
            val cur = line.sungCharProgress(ms)
            assertTrue("progress went backwards at $ms: $cur < $prev", cur >= prev)
            prev = cur
        }
    }
}
