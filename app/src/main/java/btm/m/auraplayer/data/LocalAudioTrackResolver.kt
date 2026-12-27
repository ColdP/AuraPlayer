// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.flac.FlacTag
import org.jaudiotagger.tag.vorbiscomment.VorbisCommentTag
import java.io.File

internal object LocalAudioTrackResolver {
    private val cache = LruCache<String, Int>(512)

    suspend fun resolveMissingTracks(context: Context, songs: List<Song>): Map<String, Int> =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            val overrides = HashMap<String, Int>()
            for (song in songs) {
                currentCoroutineContext().ensureActive()
                if (song.cloud || song.uri.isBlank() || decodeAlbumTrackOrder(song.track) != null) continue
                val cacheKey = "${song.uri}|${song.modified}"
                val resolved = synchronized(cache) { cache.get(cacheKey) } ?: readTrack(appContext, song).also {
                    synchronized(cache) { cache.put(cacheKey, it) }
                }
                if (resolved > 0) overrides[song.key] = resolved
            }
            overrides
        }

    private fun readTrack(context: Context, song: Song): Int {
        val uri = runCatching { Uri.parse(song.uri) }.getOrNull() ?: return 0
        val retriever = MediaMetadataRetriever()
        val fromRetriever = try {
            if (uri.scheme.equals("file", ignoreCase = true)) {
                uri.path?.let { retriever.setDataSource(it) }
            } else {
                retriever.setDataSource(context, uri)
            }
            val cdTrack = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
            val disc = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER)
            resolveMediaStoreTrack(0, cdTrack, disc)
        } catch (_: Exception) {
            0
        } finally {
            runCatching { retriever.release() }
        }
        if (fromRetriever > 0) return fromRetriever

        val file = resolveReadableFile(context, uri) ?: return 0
        return readTrackFromFile(file)
    }

    internal fun readTrackFromFile(file: File): Int = runCatching {
        if (!file.isFile || !file.canRead()) return 0
        val tag = AudioFileIO.read(file).tag ?: return 0
        var rawTrack = runCatching { tag.getFirst(FieldKey.TRACK) }.getOrDefault("")
        var rawDisc = runCatching { tag.getFirst(FieldKey.DISC_NO) }.getOrDefault("")
        val vorbis = (tag as? FlacTag)?.vorbisCommentTag ?: (tag as? VorbisCommentTag)
        if (vorbis != null) {
            if (rawTrack.isBlank()) {
                rawTrack = runCatching { vorbis.getFirst("TRACKNUMBER") }.getOrDefault("")
                    .ifBlank { runCatching { vorbis.getFirst("TRACK") }.getOrDefault("") }
            }
            if (rawDisc.isBlank()) {
                rawDisc = runCatching { vorbis.getFirst("DISCNUMBER") }.getOrDefault("")
                    .ifBlank { runCatching { vorbis.getFirst("DISC") }.getOrDefault("") }
            }
        }
        resolveMediaStoreTrack(0, rawTrack, rawDisc)
    }.getOrDefault(0)

    private fun resolveReadableFile(context: Context, uri: Uri): File? {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            return uri.path?.let(::File)?.takeIf { it.isFile && it.canRead() }
        }
        if (uri.scheme.equals("content", ignoreCase = true)) {
            val path = runCatching {
                context.contentResolver.query(uri, arrayOf(MediaStore.Audio.Media.DATA), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
            return path?.let(::File)?.takeIf { it.isFile && it.canRead() }
        }
        return null
    }
}
