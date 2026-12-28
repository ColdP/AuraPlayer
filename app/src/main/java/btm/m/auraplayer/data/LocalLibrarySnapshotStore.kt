// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Persists the merged local music library list so cold starts can render songs immediately
 * while the MediaStore rescan reconciles changes in the background.
 */
internal class LocalLibrarySnapshotStore(private val context: Context) {
    companion object {
        private const val FILE_NAME = "local-library-snapshot.json"
        private const val SCHEMA_VERSION = 1

        fun filterSignature(settings: Appearance, blockedUris: Set<String>): String {
            val payload = buildString {
                append("v=").append(SCHEMA_VERSION).append('\n')
                append("wl=").append(settings.whitelist).append('\n')
                append("wlf=").append(settings.whitelistFolders.sorted().joinToString("|")).append('\n')
                append("bl=").append(settings.blacklist.sorted().joinToString("|")).append('\n')
                append("fbr_en=").append(settings.filenameBlockRules.enabled).append('\n')
                append("fbr_kw=").append(settings.filenameBlockRules.keywords).append('\n')
                append("fbr_pt=").append(settings.filenameBlockRules.patterns).append('\n')
                append("df=").append(settings.durationFilter).append('\n')
                append("ms=").append(settings.minimumSeconds).append('\n')
                append("bu=").append(blockedUris.sorted().joinToString("|")).append('\n')
            }
            return MessageDigest.getInstance("SHA-256")
                .digest(payload.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }

    private fun file(): File = File(context.noBackupFilesDir, FILE_NAME)

    fun load(expectedSignature: String): List<Song>? = runCatching {
        val target = file()
        if (!target.isFile) return null
        val root = JSONObject(target.readText())
        if (root.optInt("version", 0) != SCHEMA_VERSION) return null
        if (root.optString("signature") != expectedSignature) return null
        val array = root.optJSONArray("songs") ?: return null
        val result = ArrayList<Song>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val uri = obj.optString("uri")
            if (uri.isEmpty()) continue
            val artistsJson = obj.optJSONArray("artists")
            val artists = if (artistsJson != null && artistsJson.length() > 0) {
                ArrayList<SongArtist>(artistsJson.length()).apply {
                    for (j in 0 until artistsJson.length()) {
                        val a = artistsJson.optJSONObject(j) ?: continue
                        add(
                            SongArtist(
                                id = a.optLong("id", 0L),
                                name = a.optString("name"),
                                artwork = a.optString("artwork"),
                                remoteId = a.optString("remoteId"),
                            ),
                        )
                    }
                }
            } else {
                emptyList()
            }
            result.add(
                Song(
                    id = obj.optLong("id", 0L),
                    title = obj.optString("title"),
                    artist = obj.optString("artist"),
                    album = obj.optString("album"),
                    albumId = obj.optLong("albumId", 0L),
                    artistId = obj.optLong("artistId", 0L),
                    duration = obj.optLong("duration", 0L),
                    uri = uri,
                    artwork = obj.optString("artwork"),
                    relativePath = obj.optString("relativePath"),
                    added = obj.optLong("added", 0L),
                    track = obj.optInt("track", 0),
                    cloud = obj.optBoolean("cloud", false),
                    volume = obj.optString("volume", "external_primary"),
                    year = obj.optInt("year", 0),
                    modified = obj.optLong("modified", 0L),
                    composer = obj.optString("composer"),
                    albumArtist = obj.optString("albumArtist"),
                    artists = artists,
                    playCount = obj.optInt("playCount", 0),
                    provider = obj.optString("provider"),
                    fileName = obj.optString("fileName"),
                    vip = obj.optBoolean("vip", false),
                    albumRemoteId = obj.optString("albumRemoteId"),
                ),
            )
        }
        result
    }.getOrNull()

    fun save(signature: String, songs: List<Song>) {
        runCatching {
            val array = JSONArray()
            for (song in songs) {
                val obj = JSONObject()
                    .put("id", song.id)
                    .put("title", song.title)
                    .put("artist", song.artist)
                    .put("album", song.album)
                    .put("albumId", song.albumId)
                    .put("artistId", song.artistId)
                    .put("duration", song.duration)
                    .put("uri", song.uri)
                    .put("artwork", song.artwork)
                    .put("relativePath", song.relativePath)
                    .put("added", song.added)
                    .put("track", song.track)
                    .put("cloud", song.cloud)
                    .put("volume", song.volume)
                    .put("year", song.year)
                    .put("modified", song.modified)
                    .put("composer", song.composer)
                    .put("albumArtist", song.albumArtist)
                    .put("playCount", song.playCount)
                    .put("provider", song.provider)
                    .put("fileName", song.fileName)
                    .put("vip", song.vip)
                    .put("albumRemoteId", song.albumRemoteId)
                if (song.artists.isNotEmpty()) {
                    val artistsArray = JSONArray()
                    for (artist in song.artists) {
                        artistsArray.put(
                            JSONObject()
                                .put("id", artist.id)
                                .put("name", artist.name)
                                .put("artwork", artist.artwork)
                                .put("remoteId", artist.remoteId),
                        )
                    }
                    obj.put("artists", artistsArray)
                }
                array.put(obj)
            }
            val payload = JSONObject()
                .put("version", SCHEMA_VERSION)
                .put("signature", signature)
                .put("savedAt", System.currentTimeMillis())
                .put("songs", array)
                .toString()
            val target = file()
            target.parentFile?.mkdirs()
            val pending = File(target.parentFile, "${target.name}.tmp")
            pending.writeText(payload)
            Files.move(pending.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun clear() {
        runCatching {
            val target = file()
            target.delete()
            File(target.parentFile, "${target.name}.tmp").delete()
        }
    }
}
