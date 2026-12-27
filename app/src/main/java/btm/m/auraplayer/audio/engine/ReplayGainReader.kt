// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.audio.engine

import android.content.Context
import android.net.Uri
import android.util.LruCache
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import btm.m.auraplayer.audio.NativeReplayGainMode
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.flac.FlacTag
import org.jaudiotagger.tag.vorbiscomment.VorbisCommentTag
import java.io.File
import kotlin.math.min
import kotlin.math.pow

data class ReplayGainInfo(
    val trackGainDb: Double? = null,
    val trackPeak: Double? = null,
    val albumGainDb: Double? = null,
    val albumPeak: Double? = null,
) {
    fun computeDb(mode: NativeReplayGainMode): Double = when (mode) {
        NativeReplayGainMode.OFF -> 0.0
        NativeReplayGainMode.TRACK -> {
            val gain = trackGainDb ?: albumGainDb ?: return 0.0
            applyPeakGuard(gain, trackPeak ?: albumPeak)
        }
        NativeReplayGainMode.ALBUM -> {
            val gain = albumGainDb ?: trackGainDb ?: return 0.0
            applyPeakGuard(gain, albumPeak ?: trackPeak)
        }
    }

    fun computeLinear(mode: NativeReplayGainMode): Float {
        val db = computeDb(mode)
        if (db == 0.0) return 1.0f
        return 10.0.pow(db / 20.0).toFloat().coerceIn(0.125f, 4.0f)
    }

    private fun applyPeakGuard(gainDb: Double, peak: Double?): Double {
        val clamped = gainDb.coerceIn(-18.0, 12.0)
        if (peak == null || !peak.isFinite() || peak <= 0.0) return clamped
        val maxGainDb = -20.0 * kotlin.math.log10(peak.coerceAtLeast(1e-6))
        return min(clamped, maxGainDb).coerceIn(-18.0, 12.0)
    }
}

object ReplayGainReader {
    private val cache = LruCache<String, ReplayGainInfo>(128)

    fun read(context: Context, uri: Uri?, format: Format?): ReplayGainInfo {
        val key = uri?.toString().orEmpty()
        if (key.isNotBlank()) {
            cache.get(key)?.let { return it }
        }
        var info = parseMetadata(format?.metadata)
        if (info.trackGainDb == null && info.albumGainDb == null && uri != null) {
            val scheme = uri.scheme?.lowercase()
            if (scheme == "file" || scheme == "content") {
                info = readLocalFileTags(context, uri)
            }
        }
        if (key.isNotBlank()) {
            cache.put(key, info)
        }
        return info
    }

    private fun parseMetadata(metadata: Metadata?): ReplayGainInfo {
        if (metadata == null) return ReplayGainInfo()
        var trackGain: Double? = null
        var trackPeak: Double? = null
        var albumGain: Double? = null
        var albumPeak: Double? = null

        fun applyEntry(rawKey: String, rawValue: String) {
            val k = rawKey.trim().uppercase()
            val v = rawValue.trim()
            when (k) {
                "REPLAYGAIN_TRACK_GAIN" -> trackGain = parseDb(v) ?: trackGain
                "REPLAYGAIN_TRACK_PEAK" -> trackPeak = parsePeak(v) ?: trackPeak
                "REPLAYGAIN_ALBUM_GAIN" -> albumGain = parseDb(v) ?: albumGain
                "REPLAYGAIN_ALBUM_PEAK" -> albumPeak = parsePeak(v) ?: albumPeak
                // R128 values are stored in Q7.8 dB relative to -23 LUFS; shift by +5 dB for RG2 (-18 LUFS) parity
                "R128_TRACK_GAIN" -> parseR128(v)?.let { if (trackGain == null) trackGain = it }
                "R128_ALBUM_GAIN" -> parseR128(v)?.let { if (albumGain == null) albumGain = it }
            }
        }

        for (i in 0 until metadata.length()) {
            when (val entry = metadata.get(i)) {
                is VorbisComment -> applyEntry(entry.key, entry.value)
                is TextInformationFrame -> {
                    val desc = entry.description.orEmpty()
                    val value = entry.values.firstOrNull().orEmpty()
                    if (entry.id.equals("TXXX", ignoreCase = true) && desc.isNotBlank()) {
                        applyEntry(desc, value)
                    }
                }
            }
        }
        return ReplayGainInfo(trackGain, trackPeak, albumGain, albumPeak)
    }

    private fun readLocalFileTags(context: Context, uri: Uri): ReplayGainInfo = runCatching {
        val path = resolveFilePath(context, uri) ?: return ReplayGainInfo()
        val file = File(path)
        if (!file.isFile || !file.canRead()) return ReplayGainInfo()
        val audioFile = AudioFileIO.read(file)
        val tag = audioFile.tag ?: return ReplayGainInfo()

        var trackGain: Double? = null
        var trackPeak: Double? = null
        var albumGain: Double? = null
        var albumPeak: Double? = null

        fun applyEntry(rawKey: String, rawValue: String) {
            when (rawKey.trim().uppercase()) {
                "REPLAYGAIN_TRACK_GAIN" -> trackGain = parseDb(rawValue) ?: trackGain
                "REPLAYGAIN_TRACK_PEAK" -> trackPeak = parsePeak(rawValue) ?: trackPeak
                "REPLAYGAIN_ALBUM_GAIN" -> albumGain = parseDb(rawValue) ?: albumGain
                "REPLAYGAIN_ALBUM_PEAK" -> albumPeak = parsePeak(rawValue) ?: albumPeak
                "R128_TRACK_GAIN" -> parseR128(rawValue)?.let { if (trackGain == null) trackGain = it }
                "R128_ALBUM_GAIN" -> parseR128(rawValue)?.let { if (albumGain == null) albumGain = it }
            }
        }

        val vorbis = when (tag) {
            is FlacTag -> tag.vorbisCommentTag
            is VorbisCommentTag -> tag
            else -> null
        }
        if (vorbis != null) {
            listOf(
                "REPLAYGAIN_TRACK_GAIN",
                "REPLAYGAIN_TRACK_PEAK",
                "REPLAYGAIN_ALBUM_GAIN",
                "REPLAYGAIN_ALBUM_PEAK",
                "R128_TRACK_GAIN",
                "R128_ALBUM_GAIN",
            ).forEach { key ->
                runCatching { vorbis.getFirst(key) }.getOrNull()?.takeIf { it.isNotBlank() }?.let { applyEntry(key, it) }
            }
        } else {
            runCatching { tag.getFields("TXXX") }.getOrNull()?.forEach { field ->
                val raw = field.toString()
                val match = Regex("""Description="([^"]+)";\s*Text="([^"]+)"""", RegexOption.IGNORE_CASE).find(raw)
                if (match != null) {
                    applyEntry(match.groupValues[1], match.groupValues[2])
                }
            }
            // Fallback FieldKey lookup
            runCatching { tag.getFirst(FieldKey.COMMENT) }.getOrNull()?.let { comment ->
                if (comment.contains("REPLAYGAIN", ignoreCase = true)) {
                    Regex("""(REPLAYGAIN_[A-Z_]+)\s*[:=]\s*([-+]?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
                        .findAll(comment)
                        .forEach { applyEntry(it.groupValues[1], it.groupValues[2]) }
                }
            }
        }
        ReplayGainInfo(trackGain, trackPeak, albumGain, albumPeak)
    }.getOrDefault(ReplayGainInfo())

    private fun resolveFilePath(context: Context, uri: Uri): String? {
        if (uri.scheme.equals("file", ignoreCase = true)) return uri.path
        if (uri.scheme.equals("content", ignoreCase = true)) {
            return runCatching {
                context.contentResolver.query(uri, arrayOf(android.provider.MediaStore.MediaColumns.DATA), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
        }
        return null
    }

    private fun parseDb(raw: String): Double? {
        val cleaned = raw.lowercase().replace("db", "").trim()
        return cleaned.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    private fun parsePeak(raw: String): Double? =
        raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }

    private fun parseR128(raw: String): Double? {
        val q78 = raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
        return (q78 / 256.0) + 5.0
    }
}
