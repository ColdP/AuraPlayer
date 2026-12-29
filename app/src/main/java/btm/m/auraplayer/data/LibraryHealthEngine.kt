// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import btm.m.auraplayer.playback.AudioDetails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.roundToInt

enum class AudioQualityTier(val rank: Int) {
    DSD(6),
    HI_RES_LOSSLESS(5),
    LOSSLESS(4),
    HIGH_LOSSY(3),
    STANDARD_LOSSY(2),
    LOW_LOSSY(1),
    UNKNOWN(0),
}

enum class HealthMissingTag {
    COVER,
    TITLE,
    ARTIST,
    ALBUM,
}

data class InspectedTrack(
    val song: Song,
    val details: AudioDetails,
    val fileSizeBytes: Long,
    val tier: AudioQualityTier,
    val qualityScore: Long,
    val missingTags: List<HealthMissingTag>,
    val isAbnormal: Boolean,
) {
    val hasIncompleteTags: Boolean get() = missingTags.isNotEmpty()
}

data class DuplicateTrackGroup(
    val id: String,
    val title: String,
    val artist: String,
    val tracks: List<InspectedTrack>,
    val recommendedKeepKey: String,
) {
    val redundantCount: Int get() = (tracks.size - 1).coerceAtLeast(0)
}

data class LibraryHealthReport(
    val totalScanned: Int,
    val healthScore: Int,
    val duplicateGroups: List<DuplicateTrackGroup>,
    val lowBitrateTracks: List<InspectedTrack>,
    val incompleteTagTracks: List<InspectedTrack>,
    val abnormalTracks: List<InspectedTrack>,
) {
    val redundantDuplicateCount: Int
        get() = duplicateGroups.sumOf { it.redundantCount }

    val redundantDuplicateKeys: Set<String>
        get() = duplicateGroups.flatMapTo(linkedSetOf()) { group ->
            group.tracks.asSequence()
                .map { it.song.key }
                .filter { it != group.recommendedKeepKey }
        }

    val totalIssueCount: Int
        get() = duplicateGroups.size + lowBitrateTracks.size + incompleteTagTracks.size + abnormalTracks.size
}

object LibraryHealthEngine {
    private const val DURATION_CLUSTER_TOLERANCE_MS = 5_000L
    private const val LOW_BITRATE_THRESHOLD_BPS = 128_000
    private const val HIGH_BITRATE_THRESHOLD_BPS = 256_000

    private val losslessCodecs = setOf("FLAC", "ALAC", "PCM", "APE", "WAVPACK")
    private val losslessExtensions = setOf("flac", "wav", "aif", "aiff", "alac", "ape", "wv")
    private val placeholderTags = setOf(
        "unknown",
        "unknown artist",
        "unknown album",
        "unknown title",
        "<unknown>",
        "未知",
        "未知歌曲",
        "未知艺术家",
        "未知歌手",
        "未知专辑",
    )

    suspend fun scan(
        context: Context,
        songs: List<Song>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): LibraryHealthReport = withContext(Dispatchers.IO) {
        val localSongs = songs.filter { !it.cloud }
        if (localSongs.isEmpty()) {
            return@withContext LibraryHealthReport(
                totalScanned = 0,
                healthScore = 100,
                duplicateGroups = emptyList(),
                lowBitrateTracks = emptyList(),
                incompleteTagTracks = emptyList(),
                abnormalTracks = emptyList(),
            )
        }
        val semaphore = Semaphore(4)
        val inspected = ArrayList<InspectedTrack>(localSongs.size)
        var done = 0
        coroutineScope {
            localSongs.map { song ->
                async {
                    semaphore.withPermit {
                        coroutineContext.ensureActive()
                        val track = inspectTrack(context, song)
                        synchronized(inspected) {
                            inspected += track
                            done++
                            onProgress(done, localSongs.size)
                        }
                    }
                }
            }.awaitAll()
        }
        buildReport(inspected)
    }

    fun removeBlockedTracks(
        report: LibraryHealthReport,
        blockedKeys: Set<String>,
    ): LibraryHealthReport {
        if (blockedKeys.isEmpty()) return report
        val updatedGroups = report.duplicateGroups.mapNotNull { group ->
            val remaining = group.tracks.filterNot { it.song.key in blockedKeys }
            if (remaining.size < 2) null
            else group.copy(
                tracks = remaining,
                recommendedKeepKey = remaining.maxBy { it.qualityScore }.song.key,
            )
        }
        val updatedLow = report.lowBitrateTracks.filterNot { it.song.key in blockedKeys }
        val updatedTags = report.incompleteTagTracks.filterNot { it.song.key in blockedKeys }
        val updatedAbnormal = report.abnormalTracks.filterNot { it.song.key in blockedKeys }
        val total = (report.totalScanned - blockedKeys.size).coerceAtLeast(0)
        val score = computeHealthScore(
            totalScanned = total,
            redundantDuplicates = updatedGroups.sumOf { it.redundantCount },
            lowBitrateCount = updatedLow.size,
            incompleteTagCount = updatedTags.size,
            abnormalCount = updatedAbnormal.size,
        )
        return LibraryHealthReport(
            totalScanned = total,
            healthScore = score,
            duplicateGroups = updatedGroups,
            lowBitrateTracks = updatedLow,
            incompleteTagTracks = updatedTags,
            abnormalTracks = updatedAbnormal,
        )
    }

    fun formatAudioSpec(track: InspectedTrack): String {
        val parts = ArrayList<String>(4)
        val codec = track.details.codec.ifBlank {
            track.song.fileName.substringAfterLast('.', "").uppercase(Locale.US)
        }
        if (codec.isNotBlank()) parts += codec
        val depthRate = buildList {
            if (track.details.bits > 0) add("${track.details.bits}bit")
            if (track.details.sampleRate > 0) {
                val khz = track.details.sampleRate / 1000.0
                val formatted = if (khz % 1.0 == 0.0) {
                    "${khz.roundToInt()}kHz"
                } else {
                    String.format(Locale.US, "%.1fkHz", khz)
                }
                add(formatted)
            }
        }.joinToString(" / ")
        if (depthRate.isNotBlank()) parts += depthRate
        if (track.details.bitrate > 0 && track.tier !in setOf(AudioQualityTier.LOSSLESS, AudioQualityTier.HI_RES_LOSSLESS, AudioQualityTier.DSD)) {
            parts += "${(track.details.bitrate / 1000)} kbps"
        } else if (track.details.bitrate > 0 && depthRate.isBlank()) {
            parts += "${(track.details.bitrate / 1000)} kbps"
        }
        if (track.fileSizeBytes > 0L) {
            parts += formatFileSize(track.fileSizeBytes)
        }
        return parts.joinToString(" · ").ifBlank { "—" }
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        return when {
            bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> "${bytes / 1024L} KB"
            else -> "$bytes B"
        }
    }

    private fun inspectTrack(context: Context, song: Song): InspectedTrack {
        val details = runCatching { AudioDetails.inspect(context, song) }.getOrDefault(AudioDetails())
        val fileSize = queryFileSize(context, song.uri)
        val extension = song.fileName
            .ifBlank { song.uri.substringAfterLast('/') }
            .substringAfterLast('.', "")
            .lowercase(Locale.US)
        val tier = classifyTier(details, extension)
        val missingTags = buildList {
            if (song.artwork.isBlank()) add(HealthMissingTag.COVER)
            if (isPlaceholder(song.title)) add(HealthMissingTag.TITLE)
            if (isPlaceholder(song.artist)) add(HealthMissingTag.ARTIST)
            if (isPlaceholder(song.album)) add(HealthMissingTag.ALBUM)
        }
        val metadataBonus =
            (if (song.artwork.isNotBlank()) 50L else 0L) +
                (if (!isPlaceholder(song.album)) 25L else 0L) +
                (if (song.year > 0) 15L else 0L)
        val qualityScore =
            tier.rank.toLong() * 1_000_000_000_000L +
                details.bits.coerceAtLeast(0).toLong() * 1_000_000_000L +
                details.sampleRate.coerceAtLeast(0).toLong() * 1_000L +
                (details.bitrate / 1000).coerceAtLeast(0).toLong() * 100L +
                (fileSize / 1024L).coerceAtMost(500_000L) +
                metadataBonus
        val isAbnormal = song.duration <= 0L || (details.codec.isBlank() && fileSize <= 0L)
        return InspectedTrack(
            song = song,
            details = details,
            fileSizeBytes = fileSize,
            tier = tier,
            qualityScore = qualityScore,
            missingTags = missingTags,
            isAbnormal = isAbnormal,
        )
    }

    private fun classifyTier(details: AudioDetails, extension: String): AudioQualityTier {
        val codec = details.codec.uppercase(Locale.US)
        if (codec == "DSD" || extension in setOf("dsf", "dff")) return AudioQualityTier.DSD
        if (codec in losslessCodecs || extension in losslessExtensions) {
            return if (details.sampleRate > 48_000 || details.bits >= 24) {
                AudioQualityTier.HI_RES_LOSSLESS
            } else {
                AudioQualityTier.LOSSLESS
            }
        }
        val bitrate = details.bitrate
        return when {
            bitrate >= HIGH_BITRATE_THRESHOLD_BPS -> AudioQualityTier.HIGH_LOSSY
            bitrate >= LOW_BITRATE_THRESHOLD_BPS -> AudioQualityTier.STANDARD_LOSSY
            bitrate in 1 until LOW_BITRATE_THRESHOLD_BPS -> AudioQualityTier.LOW_LOSSY
            else -> AudioQualityTier.UNKNOWN
        }
    }

    private fun buildReport(tracks: List<InspectedTrack>): LibraryHealthReport {
        val duplicateGroups = detectDuplicates(tracks)
        val lowBitrate = tracks.asSequence()
            .filter { it.tier == AudioQualityTier.LOW_LOSSY && !it.isAbnormal }
            .sortedWith(compareBy<InspectedTrack> { it.details.bitrate }.thenBy { it.song.title.lowercase(Locale.ROOT) })
            .toList()
        val incompleteTags = tracks.asSequence()
            .filter { it.hasIncompleteTags }
            .sortedWith(
                compareByDescending<InspectedTrack> { it.missingTags.size }
                    .thenBy { it.song.artist.lowercase(Locale.ROOT) }
                    .thenBy { it.song.title.lowercase(Locale.ROOT) },
            )
            .toList()
        val abnormal = tracks.asSequence()
            .filter { it.isAbnormal }
            .sortedBy { it.song.title.lowercase(Locale.ROOT) }
            .toList()
        val score = computeHealthScore(
            totalScanned = tracks.size,
            redundantDuplicates = duplicateGroups.sumOf { it.redundantCount },
            lowBitrateCount = lowBitrate.size,
            incompleteTagCount = incompleteTags.size,
            abnormalCount = abnormal.size,
        )
        return LibraryHealthReport(
            totalScanned = tracks.size,
            healthScore = score,
            duplicateGroups = duplicateGroups,
            lowBitrateTracks = lowBitrate,
            incompleteTagTracks = incompleteTags,
            abnormalTracks = abnormal,
        )
    }

    private fun detectDuplicates(tracks: List<InspectedTrack>): List<DuplicateTrackGroup> {
        val buckets = LinkedHashMap<Pair<String, String>, MutableList<InspectedTrack>>()
        for (track in tracks) {
            val normTitle = normalizeTrackText(track.song.title)
            if (normTitle.isEmpty() || isPlaceholder(normTitle)) continue
            val normArtist = normalizeTrackText(track.song.artist).let {
                if (isPlaceholder(it)) "" else it
            }
            buckets.getOrPut(normTitle to normArtist) { mutableListOf() } += track
        }
        val groups = ArrayList<DuplicateTrackGroup>()
        for ((key, bucket) in buckets) {
            if (bucket.size < 2) continue
            val sorted = bucket.sortedBy { it.song.duration }
            val clusters = ArrayList<MutableList<InspectedTrack>>()
            for (track in sorted) {
                val matchedCluster = clusters.firstOrNull { cluster ->
                    val rep = cluster.first()
                    if (track.song.duration > 0L && rep.song.duration > 0L) {
                        abs(track.song.duration - rep.song.duration) <= DURATION_CLUSTER_TOLERANCE_MS
                    } else if (track.song.duration <= 0L && rep.song.duration <= 0L) {
                        val aStem = fileStem(track.song.fileName)
                        val bStem = fileStem(rep.song.fileName)
                        aStem.isNotEmpty() && aStem == bStem
                    } else {
                        false
                    }
                }
                if (matchedCluster != null) {
                    matchedCluster += track
                } else {
                    clusters += mutableListOf(track)
                }
            }
            clusters.forEachIndexed { index, cluster ->
                if (cluster.size < 2) return@forEachIndexed
                val ranked = cluster.sortedWith(
                    compareByDescending<InspectedTrack> { it.qualityScore }
                        .thenByDescending { it.fileSizeBytes }
                        .thenBy { it.song.uri },
                )
                val keep = ranked.first()
                val id = "${key.first}|${key.second}|$index"
                groups += DuplicateTrackGroup(
                    id = id,
                    title = keep.song.title,
                    artist = keep.song.artist,
                    tracks = ranked,
                    recommendedKeepKey = keep.song.key,
                )
            }
        }
        return groups.sortedWith(
            compareByDescending<DuplicateTrackGroup> { it.redundantCount }
                .thenBy { it.title.lowercase(Locale.ROOT) },
        )
    }

    private fun computeHealthScore(
        totalScanned: Int,
        redundantDuplicates: Int,
        lowBitrateCount: Int,
        incompleteTagCount: Int,
        abnormalCount: Int,
    ): Int {
        if (totalScanned <= 0) return 100
        val issueRatio = (
            redundantDuplicates * 1.4 +
                lowBitrateCount * 0.8 +
                incompleteTagCount * 0.5 +
                abnormalCount * 1.5
            ) / totalScanned.toDouble()
        return (100.0 - (issueRatio * 65.0).coerceAtMost(100.0)).roundToInt().coerceIn(0, 100)
    }

    private fun normalizeTrackText(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val sb = StringBuilder(trimmed.length)
        var lastSpace = false
        for (ch in trimmed) {
            val mapped = when (ch) {
                '\u3000' -> ' '
                in '\uFF01'..'\uFF5E' -> (ch.code - 0xFEE0).toChar()
                else -> ch
            }.lowercaseChar()
            if (mapped.isWhitespace()) {
                if (!lastSpace && sb.isNotEmpty()) {
                    sb.append(' ')
                    lastSpace = true
                }
            } else {
                sb.append(mapped)
                lastSpace = false
            }
        }
        return sb.toString().trim()
    }

    private fun fileStem(fileName: String): String {
        val trimmed = fileName.trim()
        if (trimmed.isEmpty()) return ""
        val stem = trimmed.substringBeforeLast('.')
        return normalizeTrackText(stem)
    }

    private fun isPlaceholder(value: String): Boolean {
        val normalized = normalizeTrackText(value)
        return normalized.isEmpty() || normalized in placeholderTags
    }

    private fun queryFileSize(context: Context, rawUri: String): Long {
        val uri = runCatching { Uri.parse(rawUri) }.getOrNull() ?: return 0L
        if (uri.scheme == "file") {
            return uri.path?.let(::File)?.takeIf { it.isFile }?.length() ?: 0L
        }
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx).coerceAtLeast(0L) else 0L
                } else 0L
            } ?: 0L
        }.getOrDefault(0L)
    }
}
