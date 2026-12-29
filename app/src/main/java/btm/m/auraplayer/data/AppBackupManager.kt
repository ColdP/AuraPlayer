// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.OpenableColumns
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.audio.EffectsStateCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class BackupModule(val id: String) {
    APPEARANCE_UI("appearance_ui"),
    AUDIO_DSP("audio_dsp"),
    LIBRARY_PLAYLISTS("library_playlists"),
    LYRICS_AND_BOOKMARKS("lyrics_bookmarks"),
    LISTENING_ARCHIVE("listening_archive"),
    LLM_CONFIG("llm_config"),
}

enum class BackupRestoreMode {
    MERGE,
    OVERWRITE,
}

data class LiveDataSummary(
    val playlistCount: Int,
    val favoriteCount: Int,
    val blockedCount: Int,
    val customPresetCount: Int,
    val lyricBookmarkCount: Int,
    val lyricOffsetCount: Int,
    val listeningRecordCount: Int,
)

data class BackupInspection(
    val uri: Uri,
    val displayName: String,
    val formatVersion: Int,
    val appVersion: String,
    val exportedAtMs: Long,
    val availableModules: Set<BackupModule>,
    val moduleStats: Map<BackupModule, BackupModuleStat>,
    val rawJson: String,
)

data class BackupModuleStat(
    val prefCount: Int = 0,
    val playlistCount: Int = 0,
    val favoriteCount: Int = 0,
    val blockedCount: Int = 0,
    val customPresetCount: Int = 0,
    val lyricBookmarkCount: Int = 0,
    val lyricOffsetCount: Int = 0,
    val listeningRecordCount: Int = 0,
)

data class RestoreResult(
    val restoredModules: Int,
    val bookmarkCount: Int,
    val listeningRecordCount: Int,
)

/**
 * Modular local backup & restore engine.
 * Explicitly excludes all credentials, cloud cookies/tokens, API keys, and caches.
 */
object AppBackupManager {
    private const val FORMAT_ID = "aura_player_backup"
    private const val FORMAT_VERSION = 1

    private val appearancePrefNames = listOf(
        "aura.settings",
        "aura.global-material.v1",
        "aura.navigation-material.v1",
        "aura.now-playing.v1",
        "aura.cutout_ring",
        "aura.desktop-widget.v1",
        "rear_screen",
        "aura.launcher_shortcuts",
        "aura.lyric-share.v1",
    )

    private val audioDspPrefNames = listOf(
        "aura.audio.effects.v1",
        "aura.mix.v1",
        "aura.ambient_soundscape",
        "aura.playback",
    )

    private val libraryPrefNames = listOf(
        "aura.library",
        "aura.blocked_songs",
        "aura.song.sort",
        "aura.playlist.sort",
    )

    private val lyricsPrefNames = listOf(
        "aura.lyrics",
        "aura.lyric_reader",
        "aura.lyric.offset",
        "aura.floating_lyrics",
        "aura.hyper_island_lyrics",
    )

    private const val LLM_CONFIG_PREF_NAME = "aura.llm.translation"

    // Explicitly forbidden secret/session/cache prefs (defense in depth).
    private val forbiddenPrefNames = setOf(
        "aura.cloud",
        "aura.llm.secret",
        "aura.listenbrainz",
        "aura.workshop.sources.v1",
        "aura.playback.stream_meta",
        "aura.playback.queue",
        "aura.downloads",
        "aura.downloaded",
    )

    fun defaultBackupFileName(): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        return "AuraPlayer-Backup-$stamp.aurabak.json"
    }

    fun inspectLiveSummary(app: AuraApplication): LiveDataSummary {
        val playlists = app.history.playlists().size
        val favorites = app.history.favorites().size
        val blocked = BlockedSongsStore(app).load().size
        val customPresets = app.effects.state.value.imported.size
        val lyricBookmarks = app.lyricBookmarks.count()
        val lyricOffsets = app.lyricOffsets.count()
        val listeningRecords = app.listeningProfileStore.count()
        return LiveDataSummary(
            playlistCount = playlists,
            favoriteCount = favorites,
            blockedCount = blocked,
            customPresetCount = customPresets,
            lyricBookmarkCount = lyricBookmarks,
            lyricOffsetCount = lyricOffsets,
            listeningRecordCount = listeningRecords,
        )
    }

    suspend fun exportBackup(
        app: AuraApplication,
        uri: Uri,
        selectedModules: Set<BackupModule>,
    ): Long = withContext(Dispatchers.IO) {
        require(selectedModules.isNotEmpty()) { "NO_MODULES_SELECTED" }
        val modulesObj = JSONObject()
        if (BackupModule.APPEARANCE_UI in selectedModules) {
            modulesObj.put(
                BackupModule.APPEARANCE_UI.id,
                JSONObject().put("prefs", encodePrefGroup(app, appearancePrefNames)),
            )
        }
        if (BackupModule.AUDIO_DSP in selectedModules) {
            modulesObj.put(
                BackupModule.AUDIO_DSP.id,
                JSONObject().put("prefs", encodePrefGroup(app, audioDspPrefNames)),
            )
        }
        if (BackupModule.LIBRARY_PLAYLISTS in selectedModules) {
            modulesObj.put(
                BackupModule.LIBRARY_PLAYLISTS.id,
                JSONObject().put("prefs", encodePrefGroup(app, libraryPrefNames)),
            )
        }
        if (BackupModule.LYRICS_AND_BOOKMARKS in selectedModules) {
            modulesObj.put(
                BackupModule.LYRICS_AND_BOOKMARKS.id,
                JSONObject()
                    .put("prefs", encodePrefGroup(app, lyricsPrefNames))
                    .put("lyricBookmarksJson", app.lyricBookmarks.exportJson()),
            )
        }
        if (BackupModule.LISTENING_ARCHIVE in selectedModules) {
            modulesObj.put(
                BackupModule.LISTENING_ARCHIVE.id,
                JSONObject().put("listeningProfileJson", app.listeningProfileStore.exportJson()),
            )
        }
        if (BackupModule.LLM_CONFIG in selectedModules) {
            modulesObj.put(
                BackupModule.LLM_CONFIG.id,
                JSONObject().put("prefs", encodePrefGroup(app, listOf(LLM_CONFIG_PREF_NAME))),
            )
        }

        val appVersion = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName.orEmpty()
        }.getOrDefault("")
        val root = JSONObject()
            .put("format", FORMAT_ID)
            .put("version", FORMAT_VERSION)
            .put("appVersion", appVersion)
            .put("exportedAt", System.currentTimeMillis())
            .put("modules", modulesObj)
        val bytes = root.toString(2).toByteArray(Charsets.UTF_8)
        val output = app.contentResolver.openOutputStream(uri, "wt")
            ?: throw IllegalStateException("CANNOT_OPEN_OUTPUT")
        output.use { stream ->
            stream.write(bytes)
            stream.flush()
        }
        bytes.size.toLong()
    }

    suspend fun inspectBackupFile(context: Context, uri: Uri): BackupInspection = withContext(Dispatchers.IO) {
        val raw = context.contentResolver.openInputStream(uri)?.use { stream ->
            stream.readBytes().toString(Charsets.UTF_8)
        } ?: throw IllegalStateException("CANNOT_OPEN_INPUT")
        val root = JSONObject(raw)
        require(root.optString("format") == FORMAT_ID) { "INVALID_FORMAT" }
        val version = root.optInt("version", 0)
        require(version in 1..FORMAT_VERSION) { "UNSUPPORTED_VERSION" }
        val modulesObj = root.optJSONObject("modules") ?: throw IllegalArgumentException("MISSING_MODULES")
        val available = linkedSetOf<BackupModule>()
        val stats = linkedMapOf<BackupModule, BackupModuleStat>()
        for (module in BackupModule.entries) {
            val section = modulesObj.optJSONObject(module.id) ?: continue
            available += module
            stats[module] = computeModuleStat(module, section)
        }
        require(available.isNotEmpty()) { "EMPTY_BACKUP" }
        val displayName = queryDisplayName(context, uri).ifBlank { "backup.aurabak.json" }
        BackupInspection(
            uri = uri,
            displayName = displayName,
            formatVersion = version,
            appVersion = root.optString("appVersion"),
            exportedAtMs = root.optLong("exportedAt", 0L),
            availableModules = available,
            moduleStats = stats,
            rawJson = raw,
        )
    }

    suspend fun restoreBackup(
        app: AuraApplication,
        inspection: BackupInspection,
        selectedModules: Set<BackupModule>,
        mode: BackupRestoreMode,
    ): RestoreResult {
        val modulesToRestore = selectedModules.intersect(inspection.availableModules)
        require(modulesToRestore.isNotEmpty()) { "NO_MODULES_SELECTED" }
        val merge = mode == BackupRestoreMode.MERGE

        var restoredBookmarks = 0
        var restoredRecords = 0

        withContext(Dispatchers.IO) {
            val root = JSONObject(inspection.rawJson)
            val modulesObj = root.optJSONObject("modules") ?: throw IllegalArgumentException("MISSING_MODULES")

            if (BackupModule.APPEARANCE_UI in modulesToRestore) {
                val prefsObj = modulesObj.optJSONObject(BackupModule.APPEARANCE_UI.id)?.optJSONObject("prefs")
                if (prefsObj != null) {
                    restorePrefGroup(app, prefsObj, appearancePrefNames, clearExisting = !merge)
                }
            }

            if (BackupModule.AUDIO_DSP in modulesToRestore) {
                val prefsObj = modulesObj.optJSONObject(BackupModule.AUDIO_DSP.id)?.optJSONObject("prefs")
                if (prefsObj != null) {
                    for (name in audioDspPrefNames) {
                        val incoming = prefsObj.optJSONObject(name) ?: continue
                        if (name == "aura.audio.effects.v1" && merge) {
                            mergeEffectsPrefs(app, incoming)
                        } else {
                            restorePrefs(app, name, incoming, clearExisting = !merge)
                        }
                    }
                }
            }

            if (BackupModule.LIBRARY_PLAYLISTS in modulesToRestore) {
                val prefsObj = modulesObj.optJSONObject(BackupModule.LIBRARY_PLAYLISTS.id)?.optJSONObject("prefs")
                if (prefsObj != null) {
                    for (name in libraryPrefNames) {
                        val incoming = prefsObj.optJSONObject(name) ?: continue
                        when {
                            name == "aura.library" && merge -> mergeLibraryPrefs(app, incoming)
                            name == "aura.blocked_songs" && merge -> mergeBlockedSongsPrefs(app, incoming)
                            else -> restorePrefs(app, name, incoming, clearExisting = !merge)
                        }
                    }
                }
            }

            if (BackupModule.LYRICS_AND_BOOKMARKS in modulesToRestore) {
                val section = modulesObj.optJSONObject(BackupModule.LYRICS_AND_BOOKMARKS.id)
                val prefsObj = section?.optJSONObject("prefs")
                if (prefsObj != null) {
                    for (name in lyricsPrefNames) {
                        val incoming = prefsObj.optJSONObject(name) ?: continue
                        if (name == "aura.lyric.offset" && merge) {
                            mergeLyricOffsetPrefs(app, incoming)
                        } else {
                            restorePrefs(app, name, incoming, clearExisting = !merge)
                        }
                    }
                }
                val bookmarksJson = section?.optString("lyricBookmarksJson").orEmpty()
                if (bookmarksJson.isNotBlank()) {
                    restoredBookmarks = if (merge) {
                        app.lyricBookmarks.importJson(bookmarksJson)
                    } else {
                        app.lyricBookmarks.replaceJson(bookmarksJson)
                    }
                }
            }

            if (BackupModule.LISTENING_ARCHIVE in modulesToRestore) {
                val archiveJson = modulesObj
                    .optJSONObject(BackupModule.LISTENING_ARCHIVE.id)
                    ?.optString("listeningProfileJson")
                    .orEmpty()
                if (archiveJson.isNotBlank()) {
                    restoredRecords = app.listeningProfileStore.restoreJson(archiveJson, merge = merge)
                }
            }

            if (BackupModule.LLM_CONFIG in modulesToRestore) {
                val prefsObj = modulesObj.optJSONObject(BackupModule.LLM_CONFIG.id)?.optJSONObject("prefs")
                if (prefsObj != null) {
                    restorePrefGroup(app, prefsObj, listOf(LLM_CONFIG_PREF_NAME), clearExisting = !merge)
                }
            }
        }

        withContext(Dispatchers.Main) {
            if (BackupModule.APPEARANCE_UI in modulesToRestore) {
                app.settings.reload()
                app.globalMaterial.reload()
                app.navigationMaterial.reload()
                app.nowPlaying.reload()
                app.cutoutRing.reload()
                app.desktopWidget.reload()
                app.rearScreen.reload()
            }
            if (BackupModule.AUDIO_DSP in modulesToRestore) {
                app.effects.reload()
                app.auraMix.reload()
                app.ambientSoundscape.reload()
            }
            if (BackupModule.LIBRARY_PLAYLISTS in modulesToRestore) {
                app.history.notifyChanged()
            }
            if (BackupModule.LYRICS_AND_BOOKMARKS in modulesToRestore) {
                app.lyricOffsets.reload()
                app.floatingLyrics.reload()
                app.hyperIslandLyrics.reload()
            }
            if (BackupModule.LLM_CONFIG in modulesToRestore) {
                app.llmTranslation.reload()
            }
        }

        return RestoreResult(
            restoredModules = modulesToRestore.size,
            bookmarkCount = restoredBookmarks,
            listeningRecordCount = restoredRecords,
        )
    }

    private fun encodePrefGroup(context: Context, names: List<String>): JSONObject = JSONObject().apply {
        for (name in names) {
            if (name in forbiddenPrefNames || name.startsWith("aura.secure") || name.contains("secret", ignoreCase = true)) {
                continue
            }
            val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val encoded = encodePrefs(prefs)
            if (encoded.length() > 0) {
                put(name, encoded)
            }
        }
    }

    private fun encodePrefs(prefs: SharedPreferences): JSONObject {
        val out = JSONObject()
        for ((key, value) in prefs.all) {
            if (key.isNullOrBlank() || value == null) continue
            val entry = when (value) {
                is Boolean -> JSONObject().put("t", "bool").put("v", value)
                is Int -> JSONObject().put("t", "int").put("v", value)
                is Long -> JSONObject().put("t", "long").put("v", value)
                is Float -> if (value.isFinite()) JSONObject().put("t", "float").put("v", value.toDouble()) else null
                is String -> JSONObject().put("t", "string").put("v", value)
                is Set<*> -> {
                    val arr = JSONArray()
                    value.filterIsInstance<String>().forEach(arr::put)
                    JSONObject().put("t", "string_set").put("v", arr)
                }
                else -> null
            }
            if (entry != null) out.put(key, entry)
        }
        return out
    }

    private fun restorePrefGroup(
        context: Context,
        prefsObj: JSONObject,
        allowedNames: List<String>,
        clearExisting: Boolean,
    ) {
        for (name in allowedNames) {
            if (name in forbiddenPrefNames) continue
            val section = prefsObj.optJSONObject(name) ?: continue
            restorePrefs(context, name, section, clearExisting = clearExisting)
        }
    }

    private fun restorePrefs(
        context: Context,
        prefName: String,
        obj: JSONObject,
        clearExisting: Boolean,
    ) {
        if (prefName in forbiddenPrefNames) return
        val prefs = context.getSharedPreferences(prefName, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        if (clearExisting) editor.clear()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val entry = obj.optJSONObject(key) ?: continue
            writeTypedEntry(editor, key, entry)
        }
        editor.commit()
    }

    private fun writeTypedEntry(editor: SharedPreferences.Editor, key: String, entry: JSONObject) {
        when (entry.optString("t")) {
            "bool" -> if (entry.has("v")) editor.putBoolean(key, entry.optBoolean("v"))
            "int" -> if (entry.has("v")) editor.putInt(key, entry.optInt("v"))
            "long" -> if (entry.has("v")) editor.putLong(key, entry.optLong("v"))
            "float" -> {
                val d = entry.optDouble("v", Double.NaN)
                if (d.isFinite()) editor.putFloat(key, d.toFloat())
            }
            "string" -> if (entry.has("v")) editor.putString(key, entry.optString("v"))
            "string_set" -> {
                val arr = entry.optJSONArray("v") ?: return
                val set = linkedSetOf<String>()
                for (i in 0 until arr.length()) {
                    arr.optString(i)?.let(set::add)
                }
                editor.putStringSet(key, set)
            }
        }
    }

    private fun mergeEffectsPrefs(context: Context, incoming: JSONObject) {
        val prefs = context.getSharedPreferences("aura.audio.effects.v1", Context.MODE_PRIVATE)
        val incomingState = incoming.optJSONObject("state")?.optString("v")
        val incomingLib = incoming.optJSONObject("library")?.optString("v")
        val existingDecoded = EffectsStateCodec.decode(
            prefs.getString("state", "{}").orEmpty(),
            prefs.getString("library", null),
        )
        val incomingDecoded = EffectsStateCodec.decode(
            incomingState.orEmpty().ifBlank { "{}" },
            incomingLib,
        )
        val mergedImported = (existingDecoded.imported + incomingDecoded.imported)
            .distinctBy { it.id }
            .take(100)
        val editor = prefs.edit()
        if (!incomingState.isNullOrBlank()) {
            editor.putString("state", EffectsStateCodec.encode(incomingDecoded.copy(imported = mergedImported)))
        }
        editor.putString("library", EffectsStateCodec.encodeLibrary(mergedImported))
        editor.commit()
    }

    private fun mergeLibraryPrefs(context: Context, incoming: JSONObject) {
        val prefs = context.getSharedPreferences("aura.library", Context.MODE_PRIVATE)
        val editor = prefs.edit()
        val keys = incoming.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val entry = incoming.optJSONObject(key) ?: continue
            when {
                key == "favorites" || key == "favorite_albums" -> {
                    val existingSet = prefs.getStringSet(key, emptySet()).orEmpty().toMutableSet()
                    val arr = entry.optJSONArray("v") ?: continue
                    for (i in 0 until arr.length()) {
                        arr.optString(i)?.takeIf { it.isNotBlank() }?.let(existingSet::add)
                    }
                    editor.putStringSet(key, existingSet)
                }
                key == "playlists" -> {
                    val existing = runCatching { JSONArray(prefs.getString("playlists", "[]")) }.getOrDefault(JSONArray())
                    val added = runCatching { JSONArray(entry.optString("v", "[]")) }.getOrDefault(JSONArray())
                    val byId = linkedMapOf<String, JSONObject>()
                    val byName = hashSetOf<String>()
                    for (i in 0 until existing.length()) {
                        val obj = existing.optJSONObject(i) ?: continue
                        val id = obj.optString("id")
                        if (id.isNotBlank()) {
                            byId[id] = obj
                            byName += obj.optString("name").trim().lowercase(Locale.ROOT)
                        }
                    }
                    for (i in 0 until added.length()) {
                        val obj = added.optJSONObject(i) ?: continue
                        val id = obj.optString("id")
                        val normName = obj.optString("name").trim().lowercase(Locale.ROOT)
                        if (id.isNotBlank() && id !in byId && normName !in byName) {
                            byId[id] = obj
                            byName += normName
                        }
                    }
                    val merged = JSONArray()
                    byId.values.forEach(merged::put)
                    editor.putString("playlists", merged.toString())
                }
                key == "search_history" -> {
                    val existing = runCatching { JSONArray(prefs.getString("search_history", "[]")) }.getOrDefault(JSONArray())
                    val added = runCatching { JSONArray(entry.optString("v", "[]")) }.getOrDefault(JSONArray())
                    val mergedList = linkedSetOf<String>()
                    for (i in 0 until existing.length()) existing.optString(i).trim().takeIf { it.isNotEmpty() }?.let(mergedList::add)
                    for (i in 0 until added.length()) added.optString(i).trim().takeIf { it.isNotEmpty() }?.let(mergedList::add)
                    val out = JSONArray()
                    mergedList.forEach(out::put)
                    editor.putString("search_history", out.toString())
                }
                key.startsWith("recent.") -> {
                    val existingVal = prefs.getLong(key, 0L)
                    val incomingVal = entry.optLong("v", 0L)
                    if (incomingVal > existingVal) editor.putLong(key, incomingVal)
                }
                key.startsWith("count.") -> {
                    val existingVal = prefs.getInt(key, 0)
                    val incomingVal = entry.optInt("v", 0)
                    if (incomingVal > existingVal) editor.putInt(key, incomingVal)
                }
                else -> writeTypedEntry(editor, key, entry)
            }
        }
        editor.commit()
    }

    private fun mergeBlockedSongsPrefs(context: Context, incoming: JSONObject) {
        val prefs = context.getSharedPreferences("aura.blocked_songs", Context.MODE_PRIVATE)
        val existingArr = runCatching { JSONArray(prefs.getString("items", "[]")) }.getOrDefault(JSONArray())
        val incomingRaw = incoming.optJSONObject("items")?.optString("v").orEmpty()
        val incomingArr = runCatching { JSONArray(incomingRaw.ifBlank { "[]" }) }.getOrDefault(JSONArray())
        val byUri = linkedMapOf<String, JSONObject>()
        for (i in 0 until existingArr.length()) {
            val obj = existingArr.optJSONObject(i) ?: continue
            val uri = obj.optString("uri")
            if (uri.isNotBlank()) byUri[uri] = obj
        }
        for (i in 0 until incomingArr.length()) {
            val obj = incomingArr.optJSONObject(i) ?: continue
            val uri = obj.optString("uri")
            if (uri.isNotBlank() && uri !in byUri) byUri[uri] = obj
        }
        val merged = JSONArray()
        byUri.values.forEach(merged::put)
        prefs.edit().putString("items", merged.toString()).commit()
    }

    private fun mergeLyricOffsetPrefs(context: Context, incoming: JSONObject) {
        val prefs = context.getSharedPreferences("aura.lyric.offset", Context.MODE_PRIVATE)
        val existing = runCatching { JSONObject(prefs.getString("offsets", "{}").orEmpty()) }.getOrDefault(JSONObject())
        val incomingRaw = incoming.optJSONObject("offsets")?.optString("v").orEmpty()
        val added = runCatching { JSONObject(incomingRaw.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val keys = added.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (!existing.has(key)) {
                existing.put(key, added.optInt(key, 0))
            }
        }
        prefs.edit().putString("offsets", existing.toString()).commit()
    }

    private fun computeModuleStat(module: BackupModule, section: JSONObject): BackupModuleStat {
        val prefsObj = section.optJSONObject("prefs")
        val prefCount = prefsObj?.length() ?: 0
        return when (module) {
            BackupModule.APPEARANCE_UI, BackupModule.LLM_CONFIG -> BackupModuleStat(prefCount = prefCount)
            BackupModule.AUDIO_DSP -> {
                val libRaw = prefsObj?.optJSONObject("aura.audio.effects.v1")
                    ?.optJSONObject("library")?.optString("v").orEmpty()
                val customCount = runCatching {
                    if (libRaw.isBlank()) 0 else JSONArray(libRaw).length()
                }.getOrDefault(0)
                BackupModuleStat(prefCount = prefCount, customPresetCount = customCount)
            }
            BackupModule.LIBRARY_PLAYLISTS -> {
                val lib = prefsObj?.optJSONObject("aura.library")
                val playlists = runCatching {
                    val raw = lib?.optJSONObject("playlists")?.optString("v").orEmpty()
                    if (raw.isBlank()) 0 else JSONArray(raw).length()
                }.getOrDefault(0)
                val favs = lib?.optJSONObject("favorites")?.optJSONArray("v")?.length() ?: 0
                val blocked = runCatching {
                    val raw = prefsObj?.optJSONObject("aura.blocked_songs")
                        ?.optJSONObject("items")?.optString("v").orEmpty()
                    if (raw.isBlank()) 0 else JSONArray(raw).length()
                }.getOrDefault(0)
                BackupModuleStat(
                    prefCount = prefCount,
                    playlistCount = playlists,
                    favoriteCount = favs,
                    blockedCount = blocked,
                )
            }
            BackupModule.LYRICS_AND_BOOKMARKS -> {
                val rawBookmarks = section.optString("lyricBookmarksJson").trim()
                val bmCount = runCatching {
                    when {
                        rawBookmarks.startsWith("{") -> JSONObject(rawBookmarks).optJSONArray("items")?.length() ?: 0
                        rawBookmarks.startsWith("[") -> JSONArray(rawBookmarks).length()
                        else -> 0
                    }
                }.getOrDefault(0)
                val offsetsCount = runCatching {
                    val raw = prefsObj?.optJSONObject("aura.lyric.offset")
                        ?.optJSONObject("offsets")?.optString("v").orEmpty()
                    if (raw.isBlank()) 0 else JSONObject(raw).length()
                }.getOrDefault(0)
                BackupModuleStat(
                    prefCount = prefCount,
                    lyricBookmarkCount = bmCount,
                    lyricOffsetCount = offsetsCount,
                )
            }
            BackupModule.LISTENING_ARCHIVE -> {
                val raw = section.optString("listeningProfileJson").trim()
                val records = runCatching {
                    if (raw.isBlank()) 0 else JSONArray(raw).length()
                }.getOrDefault(0)
                BackupModuleStat(listeningRecordCount = records)
            }
        }
    }

    private fun queryDisplayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx).orEmpty() else ""
            } else ""
        }.orEmpty()
    }.getOrDefault("")
}
