// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.lyrics

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import btm.m.auraplayer.AuraApplication
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.qqMid
import btm.m.auraplayer.playback.PlaybackAudioCache
import btm.m.auraplayer.playback.PlaybackPreferences
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.floor
import kotlin.math.min

/** Decodes the current song to 16 kHz mono PCM for lyric alignment. */
internal object AiWordLyricAudio {
    private const val TARGET_RATE = 16_000
    private const val MAX_DURATION_MS = 15 * 60 * 1000
    private const val DECODER_TIMEOUT_US = 2_000L

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private class ResampleState(var phase: Double = 0.0, var alignedToPts: Boolean = false)

    fun decode(context: Context, song: Song): AiWordPcm? {
        if (song.duration > MAX_DURATION_MS) return null
        val workDir = context.cacheDir.resolve("ai_word_lyrics_tmp").apply { mkdirs() }
        var temp: File? = null
        return try {
            val uri = resolvePlayableUri(context, song, workDir) { temp = it }
            decodeUri(context, uri)
        } catch (_: Exception) {
            null
        } finally {
            temp?.delete()
        }
    }

    private fun resolvePlayableUri(
        context: Context,
        song: Song,
        workDir: File,
        onTemp: (File) -> Unit,
    ): Uri {
        val parsed = Uri.parse(song.uri)
        if (parsed.scheme != "aura") return parsed
        val app = context.applicationContext as? AuraApplication ?: return parsed
        val host = parsed.host.orEmpty()
        val prefs = PlaybackPreferences(app)
        val tmp = File.createTempFile("ai_word_", ".audio", workDir)
        onTemp(tmp)
        when (host) {
            "netease" -> {
                val id = parsed.lastPathSegment?.toLongOrNull() ?: error("invalid id")
                val quality = parsed.getQueryParameter("quality") ?: prefs.neteaseQuality.level
                if (PlaybackAudioCache.copyIfFullyCached(app, PlaybackAudioCache.key(app, id, quality), tmp)) {
                    return Uri.fromFile(tmp)
                }
                download(app.api.resolveBlocking(id, quality), "https://music.163.com/", tmp)
            }
            "qqmusic" -> {
                val mid = song.qqMid().ifBlank { parsed.lastPathSegment.orEmpty() }
                if (mid.isBlank()) error("invalid qq id")
                val quality = parsed.getQueryParameter("quality") ?: prefs.qqQuality.level
                if (PlaybackAudioCache.copyIfFullyCached(app, PlaybackAudioCache.qqKey(app, mid, quality), tmp)) {
                    return Uri.fromFile(tmp)
                }
                download(app.qq.resolveBlocking(mid, quality), "https://y.qq.com/", tmp)
            }
            else -> {
                tmp.delete()
                return parsed
            }
        }
        return Uri.fromFile(tmp)
    }

    private fun download(url: String, referer: String, target: File) {
        if (url.isBlank()) error("empty url")
        val request = Request.Builder().url(url).header("Referer", referer).build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) error("http ${response.code}")
            val body = response.body ?: error("empty body")
            body.byteStream().use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
            }
        }
    }

    private fun decodeUri(context: Context, uri: Uri): AiWordPcm? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            if (uri.scheme == "file") extractor.setDataSource(uri.path ?: return null)
            else extractor.setDataSource(context, uri, null)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                val mime = candidate.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    track = i
                    format = candidate
                    break
                }
            }
            if (track < 0 || format == null) return null
            extractor.selectTrack(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            var encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else AudioFormat.ENCODING_PCM_16BIT
            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }
            val info = MediaCodec.BufferInfo()
            val collected = ArrayList<Float>(TARGET_RATE * 30)
            val state = ResampleState()
            var inputDone = false
            var outputDone = false
            var decodedMs = 0
            while (!outputDone && decodedMs <= MAX_DURATION_MS) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(DECODER_TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buffer = codec.getInputBuffer(inIndex) ?: continue
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                when (val outIndex = codec.dequeueOutputBuffer(info, DECODER_TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val out = codec.outputFormat
                        sampleRate = out.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = out.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        if (out.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            encoding = out.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> if (outIndex >= 0) {
                        val buffer = codec.getOutputBuffer(outIndex)
                        if (buffer != null && info.size > 0) {
                            // Align initial PCM frame to presentationTimeUs so leading silence/gaps
                            // don't cause systematic offset against lyric timestamps.
                            if (!state.alignedToPts && info.presentationTimeUs > 50_000L && info.presentationTimeUs < 10_000_000L) {
                                val padSamples = (info.presentationTimeUs * TARGET_RATE / 1_000_000L).toInt()
                                repeat(padSamples) { collected.add(0f) }
                            }
                            state.alignedToPts = true
                            appendMono(buffer, info, channels, encoding, sampleRate, state, collected)
                            decodedMs = collected.size * 1000 / TARGET_RATE
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
            }
            if (collected.isEmpty()) return null
            return AiWordPcm(collected.toFloatArray(), TARGET_RATE)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }

    private fun appendMono(
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo,
        channels: Int,
        encoding: Int,
        sampleRate: Int,
        state: ResampleState,
        sink: MutableList<Float>,
    ) {
        if (sampleRate <= 0 || channels <= 0) return
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        val step = sampleRate.toDouble() / TARGET_RATE
        when (encoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val floats = buffer.order(ByteOrder.nativeOrder()).asFloatBuffer()
                val frames = floats.remaining() / channels
                if (frames <= 0) return
                var cursor = state.phase
                while (cursor < frames) {
                    val startFrame = floor(cursor).toInt().coerceIn(0, frames - 1)
                    val endFrame = min(frames, maxOf(startFrame + 1, floor(cursor + step).toInt()))
                    var sum = 0f
                    var count = 0
                    for (f in startFrame until endFrame) {
                        sum += frameSample(floats, f, channels)
                        count++
                    }
                    sink.add((sum / count.coerceAtLeast(1)).coerceIn(-1f, 1f))
                    cursor += step
                }
                state.phase = (cursor - frames).coerceAtLeast(0.0)
            }
            else -> {
                val shorts = buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val frames = shorts.remaining() / channels
                if (frames <= 0) return
                var cursor = state.phase
                while (cursor < frames) {
                    val startFrame = floor(cursor).toInt().coerceIn(0, frames - 1)
                    val endFrame = min(frames, maxOf(startFrame + 1, floor(cursor + step).toInt()))
                    var sum = 0f
                    var count = 0
                    for (f in startFrame until endFrame) {
                        sum += frameSample(shorts, f, channels)
                        count++
                    }
                    sink.add((sum / count.coerceAtLeast(1)).coerceIn(-1f, 1f))
                    cursor += step
                }
                state.phase = (cursor - frames).coerceAtLeast(0.0)
            }
        }
    }

    private fun frameSample(buffer: java.nio.FloatBuffer, frame: Int, channels: Int): Float {
        var sum = 0f
        val base = frame * channels
        for (c in 0 until channels) sum += buffer.get(min(buffer.limit() - 1, base + c))
        return (sum / channels).coerceIn(-1f, 1f)
    }

    private fun frameSample(buffer: java.nio.ShortBuffer, frame: Int, channels: Int): Float {
        var sum = 0f
        val base = frame * channels
        for (c in 0 until channels) sum += buffer.get(min(buffer.limit() - 1, base + c)) / 32768f
        return (sum / channels).coerceIn(-1f, 1f)
    }
}
