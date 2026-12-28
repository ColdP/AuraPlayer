// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.playback

import btm.m.auraplayer.data.CloudHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal data class ListenBrainzTrack(
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
)

internal object ListenBrainzClient {
    private val jsonType = "application/json; charset=utf-8".toMediaType()

    fun validateToken(apiRoot: String, token: String): String {
        val request = Request.Builder()
            .url("${apiRoot.trimEnd('/')}/1/validate-token")
            .header("Authorization", "Token $token")
            .get()
            .build()
        CloudHttpClient.media.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("LISTENBRAINZ_VALIDATE_FAILED")
            val json = JSONObject(body)
            if (!json.optBoolean("valid", false)) throw IOException("LISTENBRAINZ_TOKEN_INVALID")
            return json.optString("user_name")
        }
    }

    fun submitPlayingNow(apiRoot: String, token: String, track: ListenBrainzTrack) {
        submit(apiRoot, token, "playing_now", track, listenedAtSec = null)
    }

    fun submitListen(apiRoot: String, token: String, track: ListenBrainzTrack, listenedAtSec: Long) {
        submit(apiRoot, token, "single", track, listenedAtSec)
    }

    private fun submit(
        apiRoot: String,
        token: String,
        listenType: String,
        track: ListenBrainzTrack,
        listenedAtSec: Long?,
    ) {
        val metadata = JSONObject()
            .put("artist_name", track.artist.ifBlank { "Unknown artist" })
            .put("track_name", track.title.ifBlank { "Unknown track" })
        if (track.album.isNotBlank()) metadata.put("release_name", track.album)
        val extra = JSONObject()
            .put("media_player", "Aura Player")
            .put("submission_client", "Aura Player")
        if (track.durationMs > 0L) extra.put("duration_ms", track.durationMs)
        metadata.put("additional_info", extra)
        val payloadItem = JSONObject().put("track_metadata", metadata)
        if (listenedAtSec != null) payloadItem.put("listened_at", listenedAtSec)
        val body = JSONObject()
            .put("listen_type", listenType)
            .put("payload", JSONArray().put(payloadItem))
            .toString()
            .toRequestBody(jsonType)
        val request = Request.Builder()
            .url("${apiRoot.trimEnd('/')}/1/submit-listens")
            .header("Authorization", "Token $token")
            .post(body)
            .build()
        CloudHttpClient.media.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("LISTENBRAINZ_SUBMIT_FAILED:${response.code}")
        }
    }
}
