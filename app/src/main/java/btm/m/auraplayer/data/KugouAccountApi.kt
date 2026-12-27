// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.net.Uri
import btm.m.auraplayer.playback.DownloadSource
import btm.m.auraplayer.playback.StreamQuality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal data class KugouSession(val userId: Long, val token: String)
internal data class KugouQrStatus(val status: Int, val session: KugouSession? = null)
internal data class KugouProfile(val name: String, val vip: Boolean, val membershipKnown: Boolean, val expires: String = "")
internal data class KugouCloudPlaylist(val id: Long, val type: Int, val title: String, val artwork: String, val globalId: String = "")
internal data class KugouFavorites(val listId: Long, val records: Map<String, Long>)

internal class KugouAccountApi(private val creds: WorkshopSourceCredentials, deviceId: String) {
    private val direct = if (creds.baseUrl.isBlank()) KugouDirectApi(deviceId) else null
    private val base = endpoint(creds.baseUrl)

    private fun request(
        path: String,
        session: KugouSession? = null,
        vararg params: Pair<String, String>,
    ): JSONObject {
        val url = (base ?: throw IOException("KUGOU_HTTPS_REQUIRED")).newBuilder().addPathSegments(path)
            .addQueryParameter("timestamp", System.currentTimeMillis().toString())
            .apply { params.forEach { (name, value) -> addQueryParameter(name, value) } }.build()
        val request = Request.Builder().url(url).cacheControl(CacheControl.FORCE_NETWORK)
            .header("Accept", "application/json")
            .apply {
                if (creds.token.isNotBlank()) {
                    header("Authorization", "Bearer " + creds.token.trim().removePrefix("Bearer ").trim())
                }
                if (session != null) header("Cookie", "userid=${session.userId}; token=${session.token}")
            }.build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("KUGOU_HTTP_${response.code}")
            val body = response.body ?: throw IOException("KUGOU_RESPONSE_REQUIRED")
            val bytes = body.byteStream().readLimited(4 * 1024 * 1024)
            JSONObject(bytes.decodeToString())
        }
    }

    private fun JSONObject.requireSuccess(): JSONObject {
        if (optInt("status", 1) != 1 || optInt("error_code") != 0 || optInt("errcode") != 0) {
            throw IOException("KUGOU_REQUEST_FAILED")
        }
        return this
    }

    suspend fun qrKey(): String = withContext(Dispatchers.IO) {
        val key = (direct?.qrKey() ?: request("login/qr/key")).requireSuccess().getJSONObject("data").optString("qrcode")
        key.takeIf(credentialPattern::matches) ?: throw IOException("KUGOU_QR_INVALID")
    }

    fun qrUrl(key: String): String = "https://h5.kugou.com/apps/loginQRCode/html/index.html"
        .toHttpUrlOrNull()!!.newBuilder().addQueryParameter("qrcode", key).build().toString()

    suspend fun qrStatus(key: String): KugouQrStatus = withContext(Dispatchers.IO) {
        val data = (direct?.qrStatus(key) ?: request("login/qr/check", null, "key" to key)).requireSuccess().getJSONObject("data")
        val status = data.optInt("status", -1)
        val session = if (status == 4) {
            val id = data.optLong("userid")
            val token = data.optString("token")
            if (id <= 0 || !credentialPattern.matches(token)) throw IOException("KUGOU_SESSION_INVALID")
            KugouSession(id, token)
        } else null
        if (status !in setOf(0, 1, 2, 4)) throw IOException("KUGOU_QR_INVALID")
        KugouQrStatus(status, session)
    }

    suspend fun profile(session: KugouSession): KugouProfile = withContext(Dispatchers.IO) {
        val user = (direct?.profile(session) ?: request("user/detail", session)).requireSuccess().getJSONObject("data")
        val name = user.optString("nickname").ifBlank { user.optString("username") }
        try {
            val data = (direct?.membership(session) ?: request("user/vip/detail", session)).requireSuccess().getJSONObject("data")
            val products = data.optJSONArray("busi_vip")?.objects().orEmpty()
            val active = products.filter { it.optInt("is_vip") == 1 }
            val vip = active.isNotEmpty() || data.optInt("is_vip") == 1
            val expires = active.map { it.optString("vip_end_time").take(10) }
                .filter { it.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")) }.maxOrNull().orEmpty()
            KugouProfile(name, vip, data.has("is_vip") || data.has("busi_vip"), expires)
        } catch (_: IOException) {
            KugouProfile(name, user.optInt("vip_type") > 0, user.has("vip_type"))
        }
    }

    suspend fun playlists(session: KugouSession, page: Int): CloudPage<KugouCloudPlaylist> = withContext(Dispatchers.IO) {
        val data = (direct?.playlists(session, page, 30)
            ?: request("user/playlist", session, "page" to page.toString(), "pagesize" to "30"))
            .requireSuccess().getJSONObject("data")
        val rows = data.rows("info", "list", "lists")
        val items = rows.objects().mapNotNull { row ->
            if (row.optInt("type") == 2 || row.optInt("source") == 2) return@mapNotNull null
            val id = row.optLong("listid", row.optLong("list_id", row.optLong("list_create_listid")))
            val title = row.optString("name").ifBlank { row.optString("specialname") }.ifBlank { row.optString("listname") }
            val global = row.optString("list_create_gid").ifBlank { row.optString("global_collection_id") }
                .takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,160}")) }.orEmpty()
            if ((id <= 0 && global.isBlank()) || title.isBlank()) return@mapNotNull null
            val cover = KugouSource.cover(row.optString("sizable_cover").ifBlank { row.optString("imgurl") }
                .ifBlank { row.optString("cover_url") }.ifBlank { row.optString("pic") })
            KugouCloudPlaylist(id, row.optInt("type").coerceIn(0, 1), title, cover, global)
        }
        val total = data.optInt("total", data.optInt("count", -1)).takeIf { it >= 0 }
        CloudPage(items, page + 1, rows.length() == 30 && (total == null || page * 30 < total), total)
    }

    suspend fun playlistTracks(
        session: KugouSession, pluginId: String, id: Long, type: Int, offset: Int, globalId: String = "",
    ): CloudPage<Song> = withContext(Dispatchers.IO) {
        val size = 100
        val page = offset / size + 1
        val data = if (direct != null) {
            val owned = if (id > 0) direct.playlist(session, id, page, size) else null
            val ownedData = owned?.takeIf { it.optInt("status", 1) == 1 }?.optJSONObject("data")
            if (globalId.isNotBlank() && (ownedData == null || ownedData.rows("info", "songs", "list", "files", "tracks").length() == 0)) {
                direct.publicPlaylist(session, globalId, offset, size).requireSuccess().getJSONObject("data")
            } else requireNotNull(owned).requireSuccess().getJSONObject("data")
        } else {
            request("playlist/track/all/new", session, "listid" to id.toString(), "type" to type.toString(),
                "page" to page.toString(), "pagesize" to size.toString()).requireSuccess().getJSONObject("data")
        }
        val rows = data.rows("info", "songs", "list", "files", "tracks")
        val total = data.optInt("total", data.optInt("count", -1)).takeIf { it >= 0 }
        val next = offset + size
        CloudPage(KugouSource.tracks(rows).map { it.toSong(pluginId) }, next,
            rows.length() == size && (total == null || next < total), total)
    }

    fun stream(session: KugouSession, hash: String, quality: String, albumId: String?, audioId: String?): String {
        val params = buildList {
            add("hash" to hash)
            add("quality" to quality)
            albumId?.let { add("album_id" to it) }
            audioId?.let { add("album_audio_id" to it) }
        }
        val result = (direct?.track(session, hash, quality, albumId, audioId)
            ?: request("song/url", session, *params.toTypedArray())).requireSuccess()
        val data = result.optJSONObject("data") ?: result.optJSONArray("data")?.optJSONObject(0) ?: result
        if (data.optBoolean("is_free_part") || data.optInt("is_free_part") == 1 ||
            data.optString("fail_process").contains("buy", ignoreCase = true)
        ) throw IOException("KUGOU_UNAVAILABLE")
        return KugouSource.streamUrl(result) ?: throw IOException("KUGOU_UNAVAILABLE")
    }

    suspend fun download(session: KugouSession, song: Song, quality: StreamQuality): DownloadSource = withContext(Dispatchers.IO) {
        val level = when (quality) {
            StreamQuality.STANDARD -> "128"
            StreamQuality.HIGH -> "320"
            StreamQuality.LOSSLESS -> "flac"
            else -> throw IOException("KUGOU_QUALITY_UNAVAILABLE")
        }
        val uri = Uri.parse(song.uri)
        val hash = KugouSource.hash(uri)
        if (direct != null) throw IOException("KUGOU_DOWNLOAD_NOT_AUTHORIZED")
        val result = request("song/download", session, "hash" to hash, "quality" to level,
            "album_id" to song.albumId.toString(), "album_audio_id" to song.albumRemoteId).requireSuccess()
        val data = result.optJSONObject("data") ?: result
        if (!data.optBoolean("downloadAllowed", false) || data.optString("quality") != level) {
            throw IOException("KUGOU_DOWNLOAD_NOT_AUTHORIZED")
        }
        val url = data.optString("url").toHttpUrlOrNull()
            ?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() } ?: throw IOException("KUGOU_UNAVAILABLE")
        val codec = data.optString("codec").lowercase().takeIf { it in setOf("mp3", "ogg", "aac", "m4a", "flac") }
            ?: throw IOException("KUGOU_CODEC_UNAVAILABLE")
        DownloadSource(url.toString(), codec, quality)
    }

    suspend fun favorites(session: KugouSession): KugouFavorites = withContext(Dispatchers.IO) {
        val api = direct ?: throw IOException("KUGOU_DIRECT_REQUIRED")
        val data = api.playlists(session, 1, 50).requireSuccess().getJSONObject("data")
        val listId = data.rows("info", "list", "lists").objects().firstOrNull {
            it.optInt("type") == 0 && (it.optInt("is_def") == 2 || it.optString("name") == "我喜欢")
        }?.optLong("listid")?.takeIf { it > 0 } ?: throw IOException("KUGOU_FAVORITES_NOT_FOUND")
        val records = linkedMapOf<String, Long>()
        val size = 100
        for (page in 1..100) {
            val detail = api.playlist(session, listId, page, size).requireSuccess().getJSONObject("data")
            val rows = detail.rows("info", "songs", "list", "files", "tracks")
            val before = records.size
            for (row in rows.objects()) {
                val mapped = KugouSource.tracks(JSONArray().put(row)).singleOrNull() ?: continue
                records[mapped.id] = row.optLong("fileid", row.optLong("file_id",
                    row.optJSONObject("audio_info")?.optLong("fileid") ?: 0L))
            }
            val total = detail.optInt("total", detail.optInt("total_count", detail.optInt("count", -1)))
            if (rows.length() < size || total >= 0 && page * size >= total) return@withContext KugouFavorites(listId, records)
            if (records.size == before) throw IOException("KUGOU_FAVORITES_INCOMPLETE")
        }
        throw IOException("KUGOU_FAVORITES_INCOMPLETE")
    }

    suspend fun setFavorite(session: KugouSession, list: KugouFavorites, song: Song, liked: Boolean) = withContext(Dispatchers.IO) {
        val api = direct ?: throw IOException("KUGOU_DIRECT_REQUIRED")
        val hash = KugouSource.hash(Uri.parse(song.uri))
        val reply = if (liked) {
            api.addFavorite(session, list.listId, song, hash)
        } else {
            val fileId = list.records[hash]?.takeIf { it > 0 } ?: throw IOException("KUGOU_FAVORITE_RECORD_MISSING")
            api.removeFavorite(session, list.listId, fileId)
        }
        reply.requireSuccess()
        Unit
    }

    private fun JSONObject.rows(vararg names: String): JSONArray =
        names.firstNotNullOfOrNull(::optJSONArray)
            ?: if (optInt("count", optInt("total", -1)) == 0) JSONArray() else throw IOException("KUGOU_PLAYLIST_FORMAT")

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull(::optJSONObject)

    companion object {
        private val credentialPattern = Regex("[A-Za-z0-9._~+/=%-]{1,1024}")
        private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build()

        fun scope(raw: String): String? = if (raw.isBlank()) "builtin" else endpoint(raw)?.toString()

        fun endpoint(raw: String): HttpUrl? = raw.trim().trimEnd('/').toHttpUrlOrNull()?.takeIf {
            it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
        }
    }
}
