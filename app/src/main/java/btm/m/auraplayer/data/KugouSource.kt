// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

internal object KugouSource {
    private const val catalog = "https://mobileservice.kugou.com/api/v3"
    private const val mobile = "https://m.kugou.com"
    private val hashPattern = Regex("[a-fA-F0-9]{32}")

    private fun get(url: String): JSONObject {
        val response = JSONObject(WorkshopClient.httpGet(url))
        if (response.optInt("status", 1) != 1) throw IOException("KUGOU_UNAVAILABLE")
        return response
    }

    private fun page(path: String, number: Int, size: Int): JSONObject =
        get("$catalog/$path&page=$number&pagesize=$size&version=9108&plat=0").getJSONObject("data")

    internal fun cover(raw: String): String {
        val url = raw.replace("{size}", "400").toHttpUrlOrNull() ?: return ""
        if (!url.host.endsWith(".kugou.com")) return ""
        return url.newBuilder().scheme("https").port(443).build().toString()
    }

    private fun JSONArray?.objects(): List<JSONObject> = buildList {
        for (i in 0 until (this@objects?.length() ?: 0)) this@objects?.optJSONObject(i)?.let(::add)
    }

    private fun JSONObject.value(vararg fields: String): String = fields.firstNotNullOfOrNull { field ->
        optString(field).trim().takeUnless { it.isEmpty() || it == "null" }
    }.orEmpty()

    internal fun tracks(items: JSONArray?): List<WorkshopTrackResult> = items.objects().mapNotNull { row ->
        val meta = row.optJSONObject("audio_info") ?: row.optJSONObject("audio") ?: row
        val hash = meta.value("hash", "audio_hash", "filehash", "FileHash").ifBlank { row.value("hash", "filehash") }.lowercase().takeIf(hashPattern::matches) ?: return@mapNotNull null
        val name = row.value("filename", "file_name", "name", "FileName").ifBlank { meta.value("filename", "file_name") }
        val title = row.value("songname", "song_name", "SongName").ifBlank { name.substringAfter(" - ") }
        if (title.isBlank()) return@mapNotNull null
        val artist = row.value("singername", "singer_name", "SingerName").ifBlank { name.substringBefore(" - ", "") }
        val picture = row.value("album_sizable_cover").ifBlank {
            row.optJSONObject("trans_param")?.value("union_cover").orEmpty()
        }
        val albumId = row.optLong("album_id", row.optLong("albumid"))
        val duration = row.optLong("duration", meta.optLong("duration"))
        val durationMs = row.optLong("timelen", meta.optLong("timelen")).takeIf { it > 0 }
            ?: duration.coerceAtLeast(0) * 1000L
        WorkshopTrackResult(
            id = hash,
            title = title,
            artist = artist,
            album = row.value("album_name", "albumname"),
            durationMs = durationMs,
            streamUrl = "aura://workshop/kugou?mode=kugou&hash=$hash",
            artworkUrl = cover(picture),
            vip = row.optInt("pay_type") in 2..3,
            albumId = albumId,
            albumAudioId = row.value("album_audio_id", "mixsongid").ifBlank { meta.value("album_audio_id", "mixsongid") }
                .takeIf { it.toLongOrNull()?.let { id -> id > 0 } == true }.orEmpty(),
            artistId = row.optJSONArray("authors")?.optJSONObject(0)?.optLong("author_id")
                ?: row.optJSONArray("singerid")?.optLong(0) ?: row.optLong("singerid"),
        )
    }.distinctBy { it.id }

    fun search(query: String, offset: Int, kind: WorkshopSearchKind): WorkshopSearchPage {
        // Song search caps responses at 30 even when the caller requests a larger page.
        val size = 30
        val term = URLEncoder.encode(query.trim(), "UTF-8")
        val type = when (kind) {
            WorkshopSearchKind.ARTIST -> "singer"
            WorkshopSearchKind.ALBUM -> "album"
            WorkshopSearchKind.PLAYLIST -> "special"
            WorkshopSearchKind.SONG -> "song"
        }
        val path = if (query.isBlank()) "rank/song?rankid=8888" else "search/$type?showtype=0&keyword=$term"
        val number = offset / size + 1
        val response = get("$catalog/$path&page=$number&pagesize=$size&version=9108&plat=0")
        // Singer search returns a flat array, without pagination metadata.
        val data = response.optJSONObject("data")
        val rows = data?.getJSONArray("info") ?: response.getJSONArray("data")
        val next = (offset + size).takeIf {
            data != null && rows.length() == size && it < data.optInt("total", Int.MAX_VALUE)
        }
        if (kind == WorkshopSearchKind.SONG) return WorkshopSearchPage(tracks(rows), next)
        val hits = rows.objects().mapNotNull { row ->
            val id = row.optLong(type + "id").takeIf { it > 0 } ?: return@mapNotNull null
            val name = row.value(type + "name").ifEmpty { return@mapNotNull null }
            val subtitle = if (kind == WorkshopSearchKind.ARTIST) "" else row.value("nickname", "singername")
            WorkshopPlaylistResult(id.toString(), name, subtitle, cover(row.value("imgurl")), emptyList())
        }.distinctBy { it.id }
        return WorkshopSearchPage(emptyList(), next, hits)
    }

    suspend fun home(): WorkshopHomeContent = coroutineScope {
        val front = get("$mobile/?json=true")
        val daily = tracks(front.optJSONArray("data"))
        val playlists = front.optJSONObject("special")?.optJSONObject("list")?.optJSONArray("info")
            .objects().mapNotNull { row ->
                val id = row.optLong("specialid").takeIf { it > 0 } ?: return@mapNotNull null
                val name = row.value("specialname").ifBlank { return@mapNotNull null }
                WorkshopPlaylistResult(
                    id.toString(), name, row.value("username", "selected_reason"),
                    cover(row.value("imgurl")), tracks(row.optJSONArray("songs")),
                )
            }.distinctBy { it.id }
        val charts = front.optJSONObject("rank")?.optJSONArray("list").objects()
            .filter { it.optInt("rankid") > 0 }.distinctBy { it.optInt("rankid") }.take(4)
            .map { rank ->
                async {
                    val id = rank.getInt("rankid")
                    try {
                        val result = tracks(page("rank/song?rankid=$id", 1, 100).getJSONArray("info"))
                        result.takeIf { it.isNotEmpty() }?.let {
                            WorkshopFeedSection(id.toString(), rank.value("rankname"), it)
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        null // Each chart is independent of the rest of the home feed.
                    }
                }
            }.awaitAll().filterNotNull()
        if (daily.isEmpty() && charts.isEmpty() && playlists.isEmpty()) throw IOException("KUGOU_EMPTY_HOME")
        val singles = charts.flatMap { it.tracks.take(12) }.distinctBy { it.id }.ifEmpty { daily }
        return@coroutineScope WorkshopHomeContent(daily, singles, playlists, charts)
    }

    suspend fun collectionPage(
        pluginId: String,
        kind: String,
        remoteId: Long,
        offset: Int,
        title: String,
    ): CloudPage<Song> = withContext(Dispatchers.IO) {
        // Song search can omit artist IDs. Only accept an exact, unambiguous name.
        val id = if (kind == "artist" && remoteId == 0L) {
            search(title, 0, WorkshopSearchKind.ARTIST).collections
                .singleOrNull { it.title.equals(title, ignoreCase = true) }?.id?.toLongOrNull()
                ?: return@withContext CloudPage(emptyList(), 0, false, 0)
        } else remoteId
        require(id > 0)
        val path = when (kind) {
            "album" -> "album/song?albumid=$id"
            "artist" -> "singer/song?singerid=$id"
            "playlist" -> "special/song?specialid=$id"
            "chart" -> "rank/song?rankid=$id"
            else -> throw IOException("UNKNOWN_KUGOU_COLLECTION")
        }
        val size = 100
        val data = page(path, offset / size + 1, size)
        val rows = data.getJSONArray("info")
        val total = data.optInt("total", -1).takeIf { it >= 0 }
        val songs = tracks(rows).map { track ->
            when (kind) {
                "album" -> track.copy(album = title, albumId = id)
                "artist" -> track.copy(artistId = id)
                else -> track
            }.toSong(pluginId)
        }
        val next = offset + size
        CloudPage(songs, next, rows.length() == size && next < (total ?: Int.MAX_VALUE), total)
    }

    fun hash(uri: Uri): String = uri.getQueryParameter("hash")?.takeIf(hashPattern::matches)
        ?: throw IOException("INVALID_KUGOU_HASH")

    internal fun streamUrl(result: JSONObject): String? {
        val data = result.optJSONObject("data") ?: result.optJSONArray("data")?.optJSONObject(0) ?: result
        val address = data.optJSONArray("url")?.optString(0) ?: data.value("url", "play_url")
        return address.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }?.toString()
    }

    fun resolve(
        uri: Uri, source: WorkshopSourcePayload, creds: WorkshopSourceCredentials,
        session: KugouSession? = null, api: KugouAccountApi? = null,
    ): String {
        val hash = hash(uri)
        val base = creds.baseUrl.trim().trimEnd('/')
        val quality = uri.getQueryParameter("quality")?.takeIf { it in setOf("128", "320", "flac") } ?: "128"
        val raw = if (session != null && api != null) {
            try {
                api.stream(session, hash, quality, uri.getQueryParameter("albumId"), uri.getQueryParameter("audioId"))
            } catch (failure: IOException) {
                if (base.isNotBlank()) throw failure
                // Guest catalog playback is independent of account and membership availability.
                get("$mobile/app/i/getSongInfo.php?cmd=playInfo&hash=$hash").value("url")
            }
        } else if (base.isBlank()) {
            get("$mobile/app/i/getSongInfo.php?cmd=playInfo&hash=$hash").value("url")
        } else {
            val endpoint = "$base/song/url?hash=$hash&quality=$quality".toHttpUrlOrNull()
                ?: throw IOException("SOURCE_URL_REQUIRED")
            val body = WorkshopClient.httpGet(endpoint.toString(), WorkshopClient.sourceHeaders(source, creds, endpoint))
            val response = JSONObject(body)
            response.optJSONArray("url")?.optString(0) ?: response.value("url")
        }
        val url = raw.toHttpUrlOrNull() ?: throw IOException("KUGOU_UNAVAILABLE")
        if (base.isBlank() && !url.host.endsWith(".kugou.com")) throw IOException("KUGOU_UNAVAILABLE")
        return if (url.host.endsWith(".kugou.com")) url.newBuilder().scheme("https").port(443).build().toString()
            else url.toString()
    }
}
