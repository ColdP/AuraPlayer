// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import android.content.Context
import btm.m.auraplayer.data.Song
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Builds word-timed lyrics from network copies or on-device acoustic alignment. */
internal class AiWordLyricEngine(private val context: Context) {
    companion object {
        private const val CACHE_VERSION = 2
    }

    private val mutex = Mutex()
    private val memory = object : LinkedHashMap<String, List<LyricLine>>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<LyricLine>>) = size > 16
    }
    private val memoryBySong = object : LinkedHashMap<String, List<LyricLine>>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<LyricLine>>) = size > 16
    }
    private val cacheDir by lazy { context.cacheDir.resolve("ai-word-lyrics") }

    fun cached(song: Song, lines: List<LyricLine>): List<LyricLine>? {
        if (lines.isEmpty()) return null
        val key = song.key + ":" + AiWordLyrics.fingerprint(lines)
        synchronized(memory) { memory[key] }?.let { cachedLines ->
            reuseTimed(lines, cachedLines)?.let { return it }
        }
        synchronized(memoryBySong) { memoryBySong[song.key] }?.let { timed ->
            reuseTimed(lines, timed)?.let { return it }
        }
        readDisk(key)?.let { timed ->
            remember(song, key, timed)
            reuseTimed(lines, timed)?.let { return it }
        }
        readDisk(song.key)?.let { timed ->
            remember(song, key, timed)
            reuseTimed(lines, timed)?.let { return it }
        }
        return null
    }

    suspend fun enhance(song: Song, lines: List<LyricLine>): List<LyricLine> = withContext(Dispatchers.IO) {
        if (lines.isEmpty() || AiWordLyrics.hasNativeWordTiming(lines) || !AiWordLyrics.supports(lines)) {
            return@withContext lines
        }
        cached(song, lines)?.let { return@withContext it }
        val key = song.key + ":" + AiWordLyrics.fingerprint(lines)
        mutex.withLock {
            cached(song, lines)?.let { return@withLock it }
            val candidates = AiWordLyricNetwork.searchAll(context, song)
            val bestBorrow = candidates
                .mapNotNull { AiWordLyrics.borrowWordTimingResult(lines, it) }
                .maxWithOrNull(
                    compareBy<AiWordBorrowResult> { it.exactLines }
                        .thenBy { it.matchedLines }
                        .thenBy { -it.medianAbsErrorMs },
                )
            val aligned = bestBorrow?.lines ?: alignFromAudio(song, lines)
            val result = aligned ?: lines
            if (result !== lines && AiWordLyrics.hasNativeWordTiming(result)) {
                remember(song, key, result)
                writeDisk(key, result)
                writeDisk(song.key, result)
            }
            result
        }
    }

    private fun remember(song: Song, key: String, lines: List<LyricLine>) {
        synchronized(memory) { memory[key] = lines }
        synchronized(memoryBySong) { memoryBySong[song.key] = lines }
    }

    private fun reuseTimed(lines: List<LyricLine>, timed: List<LyricLine>): List<LyricLine>? {
        if (!AiWordLyrics.hasNativeWordTiming(timed)) return null
        if (lines.size == timed.size && lines.indices.all { lines[it].text == timed[it].text }) {
            return lines.mapIndexed { index, line ->
                val source = timed[index]
                if (line.hasWordTiming() || !source.hasWordTiming()) return@mapIndexed line
                val starts = source.syllableStarts ?: return@mapIndexed line
                val ends = source.syllableEnds ?: return@mapIndexed line
                val chars = source.characterEnds ?: return@mapIndexed line
                val maxEnd = AiWordLyrics.nextStrictlyLaterStart(lines, index)
                val sanitized = AiWordLyrics.sanitizeTiming(
                    AiWordTiming(starts, ends, chars),
                    line.text.length,
                    line.start.coerceAtLeast(0),
                    maxEnd,
                ) ?: return@mapIndexed line
                AiWordLyrics.withWordTiming(line, sanitized)
            }.takeIf { AiWordLyrics.hasNativeWordTiming(it) }
        }
        return AiWordLyrics.borrowWordTiming(lines, timed)
    }

    fun enhanceResolved(resolved: ResolvedLyrics, primary: List<LyricLine>): ResolvedLyrics {
        if (primary === resolved.primaryLines &&
            resolved.llmLines == null &&
            resolved.networkLines == null
        ) {
            return resolved.copy(primaryLines = primary)
        }
        return resolved.copy(
            primaryLines = remap(resolved.primaryLines, primary),
            llmLines = resolved.llmLines?.let { remap(it, primary) },
            networkLines = resolved.networkLines?.let { remap(it, primary) },
            nativeWordTiming = resolved.nativeWordTiming,
        )
    }

    private fun alignFromAudio(song: Song, lines: List<LyricLine>): List<LyricLine>? {
        val pcm = AiWordLyricAudio.decode(context, song) ?: return null
        val timings = AiWordLyricAligner.align(lines, pcm)
        val applied = AiWordLyrics.applyTiming(lines, timings)
        return applied.takeIf { AiWordLyrics.hasNativeWordTiming(it) }
    }

    private fun remap(lines: List<LyricLine>, timed: List<LyricLine>): List<LyricLine> {
        if (lines.size != timed.size) {
            return AiWordLyrics.borrowWordTiming(lines, timed) ?: lines
        }
        return lines.mapIndexed { index, line ->
            val source = timed[index]
            if (line.hasWordTiming() || !source.hasWordTiming() || line.text != source.text) return@mapIndexed line
            val starts = source.syllableStarts ?: return@mapIndexed line
            val ends = source.syllableEnds ?: return@mapIndexed line
            val chars = source.characterEnds ?: return@mapIndexed line
            val maxEnd = AiWordLyrics.nextStrictlyLaterStart(lines, index)
            val sanitized = AiWordLyrics.sanitizeTiming(
                AiWordTiming(starts, ends, chars),
                line.text.length,
                line.start.coerceAtLeast(0),
                maxEnd,
            ) ?: return@mapIndexed line
            AiWordLyrics.withWordTiming(line, sanitized)
        }
    }

    private fun cacheFile(key: String): File {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(cacheDir, "$digest.json")
    }

    private fun readDisk(key: String): List<LyricLine>? = runCatching {
        val file = cacheFile(key)
        if (!file.isFile) return@runCatching null
        val obj = JSONObject(file.readText())
        if (obj.optInt("v", 1) < CACHE_VERSION) {
            file.delete()
            return@runCatching null
        }
        val age = System.currentTimeMillis() - obj.optLong("savedAt", 0L)
        if (age < 0L || age > 30L * 24 * 60 * 60 * 1000) {
            file.delete()
            return@runCatching null
        }
        val arr = obj.getJSONArray("lines")
        List(arr.length()) { decodeLine(arr.getJSONObject(it)) }
            .takeIf { AiWordLyrics.hasNativeWordTiming(it) }
    }.getOrNull()

    private fun writeDisk(key: String, lines: List<LyricLine>) {
        runCatching {
            cacheDir.mkdirs()
            val target = cacheFile(key)
            val tmp = File(cacheDir, "${target.name}.tmp")
            val arr = JSONArray().apply { lines.forEach { put(encodeLine(it)) } }
            val payload = JSONObject()
                .put("v", CACHE_VERSION)
                .put("savedAt", System.currentTimeMillis())
                .put("lines", arr)
            tmp.writeText(payload.toString())
            java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun encodeLine(line: LyricLine): JSONObject = JSONObject().apply {
        put("t", line.text)
        line.translation?.let { put("tr", it) }
        line.roma?.let { put("r", it) }
        put("s", line.start)
        put("e", line.end)
        if (line.opposite) put("o", true)
        line.syllableStarts?.let { arr -> put("ss", JSONArray().apply { arr.forEach(::put) }) }
        line.syllableEnds?.let { arr -> put("se", JSONArray().apply { arr.forEach(::put) }) }
        line.characterEnds?.let { arr -> put("ce", JSONArray().apply { arr.forEach(::put) }) }
    }

    private fun decodeLine(obj: JSONObject): LyricLine {
        fun ints(key: String): IntArray? {
            val arr = obj.optJSONArray(key) ?: return null
            return IntArray(arr.length()) { arr.getInt(it) }
        }
        return LyricLine(
            obj.getString("t"),
            if (obj.has("tr")) obj.optString("tr").takeIf { it.isNotEmpty() } else null,
            if (obj.has("r")) obj.optString("r").takeIf { it.isNotEmpty() } else null,
            obj.getInt("s"),
            obj.getInt("e"),
            obj.optBoolean("o", false),
            ints("ss"),
            ints("se"),
            ints("ce"),
        )
    }
}
