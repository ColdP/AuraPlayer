// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class NeteaseStartupSnapshot(
    val homeItems: List<CloudHomeItem> = emptyList(),
    val discoverAlbums: List<CloudHomeItem> = emptyList(),
    val recommendedPlaylists: List<CloudHomeItem> = emptyList(),
    val publicBanners: List<CloudHomeItem> = emptyList(),
    val followedAlbums: List<CloudHomeItem> = emptyList(),
    val playlists: List<CloudPlaylist> = emptyList(),
)

internal data class QqStartupSnapshot(
    val playlists: List<CloudPlaylist> = emptyList(),
    val recommended: List<CloudPlaylist> = emptyList(),
)

/**
 * Stores compact, account-scoped cloud home and playlist snapshots so cold starts paint
 * content immediately without waiting for network responses or 15-minute metadata TTLs.
 */
internal object CloudStartupSnapshotStore {
    private const val DIR_NAME = "cloud-startup"
    private const val SCHEMA_VERSION = 1
    private const val RETAIN_MS = 7L * 24 * 60 * 60 * 1000L
    private const val MAX_PLAYLISTS = 50

    private fun dir(context: Context): File = context.cacheDir.resolve(DIR_NAME)

    private fun sanitizeScope(scope: String): String =
        scope.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "guest" }

    private fun neteaseFile(context: Context, scope: String): File =
        File(dir(context), "netease_${sanitizeScope(scope)}.json")

    private fun qqFile(context: Context, scope: String): File =
        File(dir(context), "qq_${sanitizeScope(scope)}.json")

    fun loadNetease(context: Context, scope: String): NeteaseStartupSnapshot? = runCatching {
        val file = neteaseFile(context, scope)
        if (!file.isFile) return null
        val root = JSONObject(file.readText())
        if (root.optInt("version", 0) != SCHEMA_VERSION) return null
        val age = System.currentTimeMillis() - root.optLong("savedAt", 0L)
        if (age < 0L || age > RETAIN_MS) return null
        NeteaseStartupSnapshot(
            homeItems = decodeHomeItems(root.optJSONArray("homeItems")),
            discoverAlbums = decodeHomeItems(root.optJSONArray("discoverAlbums")),
            recommendedPlaylists = decodeHomeItems(root.optJSONArray("recommendedPlaylists")),
            publicBanners = decodeHomeItems(root.optJSONArray("publicBanners")),
            followedAlbums = decodeHomeItems(root.optJSONArray("followedAlbums")),
            playlists = decodePlaylists(root.optJSONArray("playlists")),
        )
    }.getOrNull()

    fun saveNetease(context: Context, scope: String, snapshot: NeteaseStartupSnapshot) {
        runCatching {
            val payload = JSONObject()
                .put("version", SCHEMA_VERSION)
                .put("savedAt", System.currentTimeMillis())
                .put("homeItems", encodeHomeItems(snapshot.homeItems))
                .put("discoverAlbums", encodeHomeItems(snapshot.discoverAlbums))
                .put("recommendedPlaylists", encodeHomeItems(snapshot.recommendedPlaylists))
                .put("publicBanners", encodeHomeItems(snapshot.publicBanners))
                .put("followedAlbums", encodeHomeItems(snapshot.followedAlbums))
                .put("playlists", encodePlaylists(snapshot.playlists.take(MAX_PLAYLISTS)))
                .toString()
            writeAtomic(neteaseFile(context, scope), payload)
        }
    }

    fun loadQq(context: Context, scope: String): QqStartupSnapshot? = runCatching {
        val file = qqFile(context, scope)
        if (!file.isFile) return null
        val root = JSONObject(file.readText())
        if (root.optInt("version", 0) != SCHEMA_VERSION) return null
        val age = System.currentTimeMillis() - root.optLong("savedAt", 0L)
        if (age < 0L || age > RETAIN_MS) return null
        QqStartupSnapshot(
            playlists = decodePlaylists(root.optJSONArray("playlists")),
            recommended = decodePlaylists(root.optJSONArray("recommended")),
        )
    }.getOrNull()

    fun saveQq(context: Context, scope: String, snapshot: QqStartupSnapshot) {
        runCatching {
            val payload = JSONObject()
                .put("version", SCHEMA_VERSION)
                .put("savedAt", System.currentTimeMillis())
                .put("playlists", encodePlaylists(snapshot.playlists.take(MAX_PLAYLISTS)))
                .put("recommended", encodePlaylists(snapshot.recommended.take(MAX_PLAYLISTS)))
                .toString()
            writeAtomic(qqFile(context, scope), payload)
        }
    }

    fun clear(context: Context) {
        runCatching {
            dir(context).listFiles().orEmpty().filter { it.isFile }.forEach { it.delete() }
        }
    }

    fun sizeBytes(context: Context): Long {
        val directory = dir(context)
        if (!directory.isDirectory) return 0L
        return runCatching {
            directory.listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
    }

    private fun writeAtomic(target: File, payload: String) {
        target.parentFile?.mkdirs()
        val pending = File(target.parentFile, "${target.name}.tmp")
        pending.writeText(payload)
        Files.move(pending.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    private fun encodeHomeItems(items: List<CloudHomeItem>): JSONArray = JSONArray().apply {
        for (item in items) {
            put(
                JSONObject()
                    .put("id", item.id)
                    .put("title", item.title)
                    .put("subtitle", item.subtitle)
                    .put("artwork", item.artwork)
                    .put("kind", item.kind)
                    .put("sourceId", item.sourceId)
                    .put("section", item.section)
                    .put("actionType", item.actionType)
                    .put("actionId", item.actionId),
            )
        }
    }

    private fun decodeHomeItems(array: JSONArray?): List<CloudHomeItem> {
        if (array == null || array.length() == 0) return emptyList()
        val out = ArrayList<CloudHomeItem>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val id = obj.optLong("id", 0L)
            out.add(
                CloudHomeItem(
                    id = id,
                    title = obj.optString("title"),
                    subtitle = obj.optString("subtitle"),
                    artwork = obj.optString("artwork"),
                    kind = obj.optString("kind", "playlist"),
                    sourceId = obj.optLong("sourceId", id),
                    section = obj.optString("section"),
                    actionType = obj.optString("actionType"),
                    actionId = obj.optLong("actionId", id),
                ),
            )
        }
        return out
    }

    private fun encodePlaylists(items: List<CloudPlaylist>): JSONArray = JSONArray().apply {
        for (item in items) {
            put(
                JSONObject()
                    .put("id", item.id)
                    .put("name", item.name)
                    .put("count", item.count)
                    .put("artwork", item.artwork)
                    .put("specialType", item.specialType)
                    .put("creatorId", item.creatorId)
                    .put("provider", item.provider),
            )
        }
    }

    private fun decodePlaylists(array: JSONArray?): List<CloudPlaylist> {
        if (array == null || array.length() == 0) return emptyList()
        val out = ArrayList<CloudPlaylist>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            out.add(
                CloudPlaylist(
                    id = obj.optLong("id", 0L),
                    name = obj.optString("name"),
                    count = obj.optInt("count", 0),
                    artwork = obj.optString("artwork"),
                    specialType = obj.optInt("specialType", 0),
                    creatorId = obj.optLong("creatorId", 0L),
                    provider = obj.optString("provider"),
                ),
            )
        }
        return out
    }
}
