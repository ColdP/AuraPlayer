package btm.m.auraplayer.lyrics

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

internal const val LYRIC_OFFSET_STEP_MS = 100
internal const val LYRIC_OFFSET_COARSE_STEP_MS = 500
internal val LYRIC_OFFSET_RANGE_MS = -8_000..8_000

/**
 * Per-song lyric timing offsets. Positive values delay lyrics; negative values show them earlier.
 * Stored separately from appearance settings so library-sized maps stay out of the main prefs blob.
 */
class LyricOffsetStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("aura.lyric.offset", Context.MODE_PRIVATE)
    private val offsets = load()
    var revision by mutableIntStateOf(0)
        private set

    fun offsetMs(songKey: String?): Int {
        if (songKey.isNullOrBlank()) return 0
        return offsets[songKey] ?: 0
    }

    fun count(): Int = offsets.size

    fun reload() {
        val loaded = load()
        offsets.clear()
        offsets.putAll(loaded)
        revision++
    }

    fun setOffsetMs(songKey: String?, offsetMs: Int) {
        if (songKey.isNullOrBlank()) return
        val clamped = offsetMs.coerceIn(LYRIC_OFFSET_RANGE_MS)
        val previous = offsets[songKey] ?: 0
        if (clamped == 0) offsets.remove(songKey) else offsets[songKey] = clamped
        if ((offsets[songKey] ?: 0) == previous) return
        persist()
        revision++
    }

    fun adjust(songKey: String?, deltaMs: Int): Int {
        val next = (offsetMs(songKey) + deltaMs).coerceIn(LYRIC_OFFSET_RANGE_MS)
        setOffsetMs(songKey, next)
        return offsetMs(songKey)
    }

    private fun persist() {
        val json = JSONObject()
        offsets.forEach { (key, value) -> json.put(key, value) }
        prefs.edit().putString("offsets", json.toString()).apply()
    }

    private fun load(): MutableMap<String, Int> {
        val raw = prefs.getString("offsets", "{}").orEmpty()
        return runCatching {
            val json = JSONObject(raw)
            buildMap {
                json.keys().forEach { key ->
                    val value = json.optInt(key, 0).coerceIn(LYRIC_OFFSET_RANGE_MS)
                    if (key.isNotBlank() && value != 0) put(key, value)
                }
            }.toMutableMap()
        }.getOrDefault(mutableMapOf())
    }
}

internal fun lyricLookupPositionMs(playbackPositionMs: Long, offsetMs: Int): Long =
    (playbackPositionMs - offsetMs).coerceAtLeast(0L)

internal fun playbackSeekForLyricMs(lyricTimestampMs: Long, offsetMs: Int, durationMs: Long = 0L): Long {
    val target = (lyricTimestampMs + offsetMs).coerceAtLeast(0L)
    return if (durationMs > 0L) target.coerceAtMost(durationMs) else target
}
