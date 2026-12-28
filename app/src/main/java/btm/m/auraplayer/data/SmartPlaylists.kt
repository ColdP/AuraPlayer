// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

internal object SmartPlaylists {
    const val NEVER_PLAYED = "smart:never_played"
    const val WEEK_FREQUENT = "smart:week_frequent"
    const val HIGH_PLAY = "smart:high_play"
    private const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
    private const val HIGH_PLAY_MIN = 5
    private const val HIGH_PLAY_LIMIT = 80
    private const val WEEK_LIMIT = 80

    fun isSmartKey(key: String): Boolean =
        key == NEVER_PLAYED || key == WEEK_FREQUENT || key == HIGH_PLAY

    fun neverPlayed(songs: List<Song>, lastPlayed: (Song) -> Long, playCount: (Song) -> Int): List<Song> =
        songs.filter { playCount(it) <= 0 && lastPlayed(it) <= 0L }
            .sortedWith(compareByDescending<Song> { it.added }.thenBy { it.title.lowercase() })

    fun weekFrequent(
        songs: List<Song>,
        lastPlayed: (Song) -> Long,
        playCount: (Song) -> Int,
        nowMs: Long = System.currentTimeMillis(),
    ): List<Song> {
        val cutoff = nowMs - WEEK_MS
        return songs.asSequence()
            .filter { lastPlayed(it) >= cutoff && playCount(it) > 0 }
            .sortedWith(compareByDescending<Song> { playCount(it) }.thenByDescending { lastPlayed(it) })
            .take(WEEK_LIMIT)
            .toList()
    }

    fun highPlay(songs: List<Song>, playCount: (Song) -> Int): List<Song> =
        songs.asSequence()
            .filter { playCount(it) >= HIGH_PLAY_MIN }
            .sortedByDescending { playCount(it) }
            .take(HIGH_PLAY_LIMIT)
            .toList()
}
