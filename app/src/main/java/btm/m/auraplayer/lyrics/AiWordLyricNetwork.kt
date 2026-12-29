// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import android.content.Context
import android.os.SystemClock
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.isQq
import btm.m.auraplayer.data.qqMid

/** Looks up existing word-timed lyrics from the same catalogues the player already uses. */
internal object AiWordLyricNetwork {
    fun search(context: Context, song: Song): List<LyricLine> =
        searchAll(context, song).firstOrNull().orEmpty()

    fun searchAll(context: Context, song: Song): List<List<LyricLine>> {
        val query = queryOf(song)
        val candidates = ArrayList<List<LyricLine>>()
        fun consider(lines: List<LyricLine>) {
            if (AiWordLyrics.hasNativeWordTiming(lines)) candidates.add(lines)
        }
        if (song.cloud && !song.isQq) {
            listOf(
                "https://raw.githubusercontent.com/amll-dev/amll-ttml-db/main/ncm-lyrics/${song.id}.ttml",
                "https://cdn.jsdelivr.net/gh/amll-dev/amll-ttml-db@main/ncm-lyrics/${song.id}.ttml",
            ).forEach { url ->
                runCatching { Http.get(url, "AuraTtml").body?.let(LyricParse::parse).orEmpty() }
                    .getOrDefault(emptyList())
                    .let(::consider)
            }
            runCatching { TtmlHub.lookup(context, "ncm-lyrics", song.id.toString())?.let(LyricParse::parse).orEmpty() }
                .getOrDefault(emptyList())
                .let(::consider)
            runCatching {
                NcmLyrics.lyricsOf(song.id.toString(), SystemClock.uptimeMillis())?.let {
                    consider(LyricParse.parse(it.body, it.translation, it.roma))
                }
            }
        }
        val order = if (song.isQq) {
            listOf(OnlineLyrics.Src.QQ, OnlineLyrics.Src.NETEASE, OnlineLyrics.Src.KUWO, OnlineLyrics.Src.KUGOU)
        } else {
            listOf(OnlineLyrics.Src.NETEASE, OnlineLyrics.Src.QQ, OnlineLyrics.Src.KUGOU, OnlineLyrics.Src.KUWO)
        }
        for (source in order) {
            val found = runCatching { OnlineLyrics.ask(source, query) }.getOrNull() ?: continue
            if (!found.words) continue
            consider(LyricParse.parse(found.body, found.translation, found.roma))
            if (candidates.size >= 3) break
        }
        return candidates
    }

    private fun queryOf(song: Song): NcmLyrics.Query {
        val base = NcmLyrics.build(song.title, song.artist, song.album, song.duration)
        return if (song.isQq) {
            NcmLyrics.Query(base.title, base.artist, base.album, base.durationMs, song.qqMid())
        } else base
    }
}
