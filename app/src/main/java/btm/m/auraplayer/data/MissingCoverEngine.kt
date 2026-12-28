// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import btm.m.auraplayer.tags.AudioTagDocument
import btm.m.auraplayer.tags.AudioTagField
import btm.m.auraplayer.tags.LocalAudioTags
import btm.m.auraplayer.tags.OnlineMetadataSource
import btm.m.auraplayer.tags.OnlineTagCandidate
import btm.m.auraplayer.tags.OnlineTagMetadataClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

private fun httpsCoverUrl(url: String): String = when {
    url.startsWith("https://") -> url
    url.startsWith("http://") -> "https://" + url.removePrefix("http://")
    else -> ""
}

internal data class TagGap(
    val song: Song,
    val missingCover: Boolean,
    val blankFields: List<AudioTagField>,
) {
    val needsCompletion: Boolean
        get() = missingCover || blankFields.any { it in MissingCoverEngine.listingFields }
}

internal data class TagCompletionMatch(
    val song: Song,
    val gap: TagGap,
    val candidate: OnlineTagCandidate?,
    val fields: Map<AudioTagField, String> = emptyMap(),
    val coverUrl: String = "",
    val score: Int = 0,
) {
    val hasChanges: Boolean get() = fields.isNotEmpty() || coverUrl.isNotBlank()
}

internal object MissingCoverEngine {
    private val tagExtensions = setOf("mp3", "flac", "m4a", "mp4", "ogg", "opus", "wav", "aif", "aiff", "wma")
    private val matchSources = listOf(
        OnlineMetadataSource.NETEASE,
        OnlineMetadataSource.QQ_MUSIC,
        OnlineMetadataSource.APPLE_MUSIC,
        OnlineMetadataSource.KUGOU,
    )
    internal val listingFields = setOf(
        AudioTagField.TITLE,
        AudioTagField.ARTIST,
        AudioTagField.ALBUM,
        AudioTagField.YEAR,
        AudioTagField.TRACK,
        AudioTagField.ALBUM_ARTIST,
    )
    private val fillableFields = listOf(
        AudioTagField.TITLE,
        AudioTagField.ARTIST,
        AudioTagField.ALBUM,
        AudioTagField.COMPOSER,
        AudioTagField.LYRICIST,
        AudioTagField.YEAR,
        AudioTagField.TRACK,
        AudioTagField.ALBUM_ARTIST,
        AudioTagField.RELEASE_DATE,
    )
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

    fun canWriteTags(song: Song): Boolean {
        if (song.cloud) return false
        val name = song.fileName.ifBlank { song.uri.substringAfterLast('/') }
        val extension = name.substringAfterLast('.', "").lowercase()
        return extension in tagExtensions
    }

    suspend fun songsNeedingTags(
        context: Context,
        songs: List<Song>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<TagGap> = withContext(Dispatchers.IO) {
        val local = songs.filter { !it.cloud && canWriteTags(it) }
        if (local.isEmpty()) return@withContext emptyList()
        val semaphore = Semaphore(4)
        val missing = mutableListOf<TagGap>()
        var done = 0
        coroutineScope {
            local.map { song ->
                async {
                    semaphore.withPermit {
                        coroutineContext.ensureActive()
                        val gap = inspectSong(context, song)
                        synchronized(missing) {
                            if (gap.needsCompletion) missing += gap
                            done++
                            onProgress(done, local.size)
                        }
                    }
                }
            }.awaitAll()
        }
        missing.sortedWith(
            compareBy(
                { it.song.artist.lowercase() },
                { it.song.album.lowercase() },
                { it.song.title.lowercase() },
            ),
        )
    }

    suspend fun inspectSongs(context: Context, songs: List<Song>): List<TagGap> = withContext(Dispatchers.IO) {
        songs.mapNotNull { song ->
            inspectSong(context, song).takeIf { it.needsCompletion }
        }
    }

    suspend fun matchTags(
        gaps: List<TagGap>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<TagCompletionMatch> = withContext(Dispatchers.IO) {
        val semaphore = Semaphore(3)
        val results = arrayOfNulls<TagCompletionMatch>(gaps.size)
        var done = 0
        coroutineScope {
            gaps.mapIndexed { index, gap ->
                async {
                    semaphore.withPermit {
                        coroutineContext.ensureActive()
                        results[index] = matchGap(gap)
                        synchronized(results) {
                            done++
                            onProgress(done, gaps.size)
                        }
                    }
                }
            }.awaitAll()
        }
        results.filterNotNull()
    }

    suspend fun applyTags(context: Context, match: TagCompletionMatch): AudioTagDocument {
        val session = LocalAudioTags.load(context, match.song)
        try {
            var draft = session.original
            for (field in fillableFields) {
                val proposed = normalizeFieldValue(field, match.fields[field].orEmpty())
                if (proposed.isBlank() || !field.accepts(proposed)) continue
                if (!isMissingTag(draft[field], field)) continue
                draft = draft.edited(field, proposed)
            }
            if (match.coverUrl.isNotBlank() && draft.cover == null) {
                val cover = runCatching {
                    OnlineTagMetadataClient.downloadCover(httpsCoverUrl(match.coverUrl), httpsCoverUrl(match.candidate?.coverUrl.orEmpty()))
                }.getOrNull()
                if (cover != null) draft = draft.copy(cover = cover)
            }
            if (draft == session.original) error("TAG_NOTHING_TO_WRITE")
            val prepared = LocalAudioTags.prepare(session, draft)
            try {
                LocalAudioTags.publish(context, prepared)
                return draft
            } finally {
                prepared.close()
            }
        } finally {
            session.close()
        }
    }

    fun hasDisplayableCover(context: Context, song: Song): Boolean = inspectCover(context, song)

    private suspend fun matchGap(gap: TagGap): TagCompletionMatch {
        val ranked = findBest(gap) ?: return TagCompletionMatch(gap.song, gap, null)
        val candidate = OnlineTagMetadataClient.enrichDetails(ranked.candidate)
        val fields = buildMap {
            for (field in gap.blankFields) {
                val value = normalizeFieldValue(field, candidate.fieldValue(field))
                if (value.isNotBlank() && field.accepts(value)) put(field, value)
            }
        }
        val coverUrl = if (gap.missingCover) httpsCoverUrl(candidate.bestCoverUrl) else ""
        return TagCompletionMatch(
            song = gap.song,
            gap = gap,
            candidate = candidate,
            fields = fields,
            coverUrl = coverUrl,
            score = ranked.score,
        )
    }

    private fun inspectSong(context: Context, song: Song): TagGap {
        val snapshot = readSnapshot(context, song)
        val blankFields = fillableFields.filter { field -> isMissingTag(snapshot.values[field].orEmpty(), field) }
        return TagGap(song, missingCover = !snapshot.hasCover, blankFields = blankFields)
    }

    private data class TagSnapshot(
        val values: Map<AudioTagField, String>,
        val hasCover: Boolean,
    )

    private fun readSnapshot(context: Context, song: Song): TagSnapshot {
        val parsed = LocalAudioArtwork.parse(song.artwork)
        val songUri = parsed?.songUri?.ifBlank { song.uri } ?: song.uri
        val values = linkedMapOf<AudioTagField, String>()
        var embedded = false
        var readOk = false
        if (songUri.isNotBlank()) {
            val uri = Uri.parse(songUri)
            val retriever = MediaMetadataRetriever()
            readOk = runCatching {
                if (uri.scheme == "file") uri.path?.let { retriever.setDataSource(it) }
                else retriever.setDataSource(context, uri)
                fun meta(key: Int) = retriever.extractMetadata(key).orEmpty().trim()
                values[AudioTagField.TITLE] = meta(MediaMetadataRetriever.METADATA_KEY_TITLE)
                values[AudioTagField.ARTIST] = meta(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                values[AudioTagField.ALBUM] = meta(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                values[AudioTagField.ALBUM_ARTIST] = meta(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST)
                values[AudioTagField.COMPOSER] = meta(MediaMetadataRetriever.METADATA_KEY_COMPOSER)
                values[AudioTagField.LYRICIST] = meta(MediaMetadataRetriever.METADATA_KEY_WRITER)
                values[AudioTagField.YEAR] = meta(MediaMetadataRetriever.METADATA_KEY_YEAR)
                values[AudioTagField.RELEASE_DATE] = meta(MediaMetadataRetriever.METADATA_KEY_DATE)
                values[AudioTagField.TRACK] = meta(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                embedded = retriever.embeddedPicture?.isNotEmpty() == true
                true
            }.getOrDefault(false)
            runCatching { retriever.release() }
        }
        if (!readOk) {
            values[AudioTagField.TITLE] = song.title
            values[AudioTagField.ARTIST] = song.artist
            values[AudioTagField.ALBUM] = song.album
            values[AudioTagField.ALBUM_ARTIST] = song.albumArtist
            values[AudioTagField.COMPOSER] = song.composer
            values[AudioTagField.YEAR] = song.year.takeIf { it > 0 }?.toString().orEmpty()
            values[AudioTagField.TRACK] = songTrackNumber(song)
        } else {
            if (values[AudioTagField.TITLE].isNullOrBlank()) values[AudioTagField.TITLE] = song.title
            if (values[AudioTagField.ARTIST].isNullOrBlank()) values[AudioTagField.ARTIST] = song.artist
            if (values[AudioTagField.ALBUM].isNullOrBlank()) values[AudioTagField.ALBUM] = song.album
            if (values[AudioTagField.ALBUM_ARTIST].isNullOrBlank()) values[AudioTagField.ALBUM_ARTIST] = song.albumArtist
            if (values[AudioTagField.COMPOSER].isNullOrBlank()) values[AudioTagField.COMPOSER] = song.composer
            if (values[AudioTagField.YEAR].isNullOrBlank() && song.year > 0) values[AudioTagField.YEAR] = song.year.toString()
            if (parseTrackNumberValue(values[AudioTagField.TRACK]) <= 0) values[AudioTagField.TRACK] = songTrackNumber(song)
        }
        val albumArt = parsed?.albumArtUri.orEmpty()
        val hasCover = embedded || (albumArt.isNotBlank() && canOpenBytes(context, albumArt))
        return TagSnapshot(values, hasCover)
    }

    private fun inspectCover(context: Context, song: Song): Boolean = readSnapshot(context, song).hasCover

    private fun songTrackNumber(song: Song): String {
        if (song.track <= 0) return ""
        val number = if (song.track >= 1000) song.track % 1000 else song.track
        return number.takeIf { it > 0 }?.toString().orEmpty()
    }

    private fun isMissingTag(value: String, field: AudioTagField): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return true
        return when (field) {
            AudioTagField.YEAR -> Regex("\\d{4}").find(trimmed) == null
            AudioTagField.TRACK -> parseTrackNumberValue(trimmed) <= 0
            AudioTagField.RELEASE_DATE -> trimmed == "0"
            else -> trimmed.lowercase() in placeholderTags
        }
    }

    private fun normalizeFieldValue(field: AudioTagField, raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return when (field) {
            AudioTagField.YEAR -> Regex("\\d{4}").find(trimmed)?.value.orEmpty()
            AudioTagField.TRACK -> parseTrackNumberValue(trimmed).takeIf { it > 0 }?.toString().orEmpty()
            AudioTagField.RELEASE_DATE -> trimmed.take(32)
            else -> trimmed.replace('\n', ' ').replace('\r', ' ')
        }
    }

    private data class RankedCandidate(val candidate: OnlineTagCandidate, val score: Int)

    private suspend fun findBest(gap: TagGap): RankedCandidate? {
        val song = gap.song
        val query = listOf(
            song.title,
            song.artist.takeUnless { isMissingTag(it, AudioTagField.ARTIST) }.orEmpty(),
            song.album.takeUnless { isMissingTag(it, AudioTagField.ALBUM) }.orEmpty(),
        ).map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(" ")
        if (query.isBlank()) return null
        var fallback: RankedCandidate? = null
        for (source in matchSources) {
            val results = runCatching { OnlineTagMetadataClient.search(source, query) }.getOrDefault(emptyList())
            val ranked = results
                .map { RankedCandidate(it, scoreCandidate(gap, it)) }
                .sortedByDescending { it.score }
            val best = ranked.firstOrNull { it.score >= 6 } ?: ranked.firstOrNull()
            if (best != null && best.score >= 6) return best
            if (best != null && (fallback == null || best.score > fallback.score)) fallback = best
        }
        return fallback
    }

    private fun scoreCandidate(gap: TagGap, candidate: OnlineTagCandidate): Int {
        val song = gap.song
        var score = 0
        val title = normalize(song.title)
        val candidateTitle = normalize(candidate.title)
        if (title.isNotEmpty() && candidateTitle.isNotEmpty()) {
            score += when {
                title == candidateTitle -> 6
                candidateTitle.contains(title) || title.contains(candidateTitle) -> 3
                else -> 0
            }
        }
        val artist = if (isMissingTag(song.artist, AudioTagField.ARTIST)) "" else normalize(song.artist)
        val candidateArtist = normalize(candidate.artist)
        if (artist.isNotEmpty() && candidateArtist.isNotEmpty()) {
            score += when {
                artist == candidateArtist -> 4
                candidateArtist.contains(artist) || artist.contains(candidateArtist) -> 2
                else -> 0
            }
        }
        if (song.duration > 0L && candidate.durationMs > 0L && abs(song.duration - candidate.durationMs) <= 4_000L) {
            score += 2
        }
        if (!isMissingTag(song.album, AudioTagField.ALBUM) && candidate.album.isNotBlank() &&
            normalize(song.album) == normalize(candidate.album)
        ) {
            score += 1
        }
        if (gap.missingCover && httpsCoverUrl(candidate.bestCoverUrl).startsWith("https://")) {
            score += 1
        }
        return score
    }

    private fun normalize(value: String): String =
        value.lowercase().replace(Regex("[\\s\\p{Punct}]+"), "")

    private fun canOpenBytes(context: Context, raw: String): Boolean = runCatching {
        val uri = Uri.parse(raw)
        if (uri.scheme == "file") {
            uri.path?.let(::File)?.takeIf { it.isFile && it.length() > 32L } != null
        } else {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val header = ByteArray(16)
                input.read(header) > 8
            } ?: false
        }
    }.getOrDefault(false)
}
