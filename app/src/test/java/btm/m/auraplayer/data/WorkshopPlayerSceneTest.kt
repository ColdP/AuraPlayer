// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import btm.m.auraplayer.playback.NowPlayingConfig
import btm.m.auraplayer.playback.PlayerTheme
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkshopPlayerSceneTest {
    private fun parse(items: String) = parsePlayerScenes(JSONObject("""{"scenes":[$items]}"""))

    @Test
    fun firstMatchUsesMillisecondsAndLeavesBaseUntouched() {
        val scenes = parse(
            """
            {"when":{"minSeconds":600,"artist":"aura"},"appearance":{"playerTheme":"ONE"}},
            {"when":{"landscape":true},"shortcuts":[{"seekSeconds":-15},{"seekSeconds":-15}]},
            {"shortcuts":[{"sleepMinutes":20}]}
            """,
        )
        val track = Song(1L, "Track", "Aura Band", "", duration = 600_000L, uri = "")
        val base = NowPlayingConfig(theme = PlayerTheme.BLUR)
        val first = scenes.first { it.matches(track, true, true) }
        assertEquals(PlayerTheme.ONE, first.resolve(base).theme)
        assertEquals(PlayerTheme.BLUR, base.theme)
        val short = track.copy(duration = 599_999L)
        assertEquals(listOf(WorkshopShortcut.Seek(-15)), scenes.first { it.matches(short, true, true) }.shortcuts)
        assertEquals(listOf(WorkshopShortcut.Sleep(20)), scenes.first { it.matches(short, false, true) }.shortcuts)
    }

    @Test
    fun rejectsAmbiguousOrOutOfBoundsActions() {
        for (invalid in listOf(
            """{"seekSeconds":0}""", """{"seekSeconds":-121}""", """{"sleepMinutes":121}""",
            """{"speedPercent":49}""", """{"speedPercent":"125"}""", """{"unknown":1}""",
            """{"sleepMinutes":5,"seekSeconds":1}""",
        )) {
            assertTrue(runCatching { parse("""{"shortcuts":[$invalid]}""") }.isFailure)
        }
        val fallback = """{"appearance":{"showVolume":false}}"""
        assertTrue(runCatching { parse("$fallback,$fallback") }.isFailure)
    }
}
