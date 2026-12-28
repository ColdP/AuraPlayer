package btm.m.auraplayer.auramix

import android.content.Context
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import btm.m.auraplayer.audio.engine.NativeTrackDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class AudioEdge { HEAD, TAIL }

/**
 * Bounded random-access adapter bridging Media3's [DataSource] (including `CacheDataSource`
 * backed by `PlaybackAudioCache`) to Android's [MediaDataSource] for [MediaExtractor].
 */
@UnstableApi
class Media3MediaDataSource(
    private val factory: DataSource.Factory,
    private val uri: Uri,
    private val maxReadBytes: Long = DEFAULT_MAX_READ_BYTES,
) : MediaDataSource() {
    private var dataSource: DataSource? = null
    private var currentPosition = 0L
    private var totalLength = C.LENGTH_UNSET.toLong()
    private var bytesReadTotal = 0L
    private var closed = false

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed || size <= 0) return 0
        if (position < 0L) return -1
        if (totalLength != C.LENGTH_UNSET.toLong() && position >= totalLength) return -1
        if (bytesReadTotal >= maxReadBytes) return -1
        return synchronized(this) {
            if (closed) return -1
            try {
                if (dataSource == null || position != currentPosition) {
                    closeStream()
                    val ds = factory.createDataSource()
                    val spec = DataSpec.Builder().setUri(uri).setPosition(position).build()
                    val remaining = ds.open(spec)
                    dataSource = ds
                    currentPosition = position
                    if (totalLength == C.LENGTH_UNSET.toLong() && remaining != C.LENGTH_UNSET.toLong()) {
                        totalLength = position + remaining
                    }
                }
                val allowed = minOf(size.toLong(), maxReadBytes - bytesReadTotal).toInt()
                if (allowed <= 0) return -1
                val read = dataSource!!.read(buffer, offset, allowed)
                if (read > 0) {
                    currentPosition += read
                    bytesReadTotal += read
                }
                read
            } catch (_: IOException) {
                closeStream()
                -1
            } catch (_: Throwable) {
                closeStream()
                -1
            }
        }
    }

    override fun getSize(): Long {
        if (closed) return -1L
        synchronized(this) {
            if (totalLength != C.LENGTH_UNSET.toLong()) return totalLength
            return try {
                val ds = factory.createDataSource()
                val spec = DataSpec.Builder().setUri(uri).setPosition(0L).build()
                val len = ds.open(spec)
                if (len != C.LENGTH_UNSET.toLong()) {
                    totalLength = len
                }
                dataSource = ds
                currentPosition = 0L
                totalLength
            } catch (_: Throwable) {
                closeStream()
                -1L
            }
        }
    }

    override fun close() {
        synchronized(this) {
            closed = true
            closeStream()
        }
    }

    private fun closeStream() {
        dataSource?.let { runCatching { it.close() } }
        dataSource = null
    }

    companion object {
        const val DEFAULT_MAX_READ_BYTES = 8L * 1024L * 1024L
        const val METERED_MAX_READ_BYTES = 3L * 1024L * 1024L
    }
}

/**
 * MediaCodec-backed audio analyzer supporting both local files and bounded cloud streams
 * (routed through Media3's `CacheDataSource` so analyzed chunks warm `PlaybackAudioCache`).
 */
object AudioAnalyzer {
    private const val HEAD_WINDOW_US = 35_000_000L
    private const val TAIL_WINDOW_US = 45_000_000L
    private const val SHORT_TRACK_US = 75_000_000L

    /** Legacy Phase-1 analyzer API retained for compatibility. */
    suspend fun analyze(context: Context, uri: Uri, edge: AudioEdge): AudioFeatures? =
        analyzeProfile(context, uri.toString(), uri, edge, null)?.toAudioFeatures()

    @UnstableApi
    suspend fun analyzeProfile(
        context: Context,
        mediaId: String,
        uri: Uri,
        edge: AudioEdge,
        dataSourceFactory: DataSource.Factory?,
        knownDurationMs: Long = 0L,
        isMetered: Boolean = false,
    ): TrackMixProfile? = withContext(Dispatchers.IO) {
        val codecProfile = runCatching {
            decodeProfile(context, mediaId, uri, edge, dataSourceFactory, knownDurationMs, isMetered)
        }.getOrNull()
        if (codecProfile != null) return@withContext codecProfile
        val factory = dataSourceFactory ?: return@withContext null
        runCatching {
            decodeProfileWithNativeDecoder(context, mediaId, uri, edge, factory, knownDurationMs, isMetered)
        }.getOrNull()
    }

    @UnstableApi
    private fun decodeProfileWithNativeDecoder(
        context: Context,
        mediaId: String,
        uri: Uri,
        edge: AudioEdge,
        dataSourceFactory: DataSource.Factory,
        knownDurationMs: Long,
        isMetered: Boolean,
    ): TrackMixProfile {
        val decoder = NativeTrackDecoder(context, mediaId, uri, dataSourceFactory)
        try {
            check(decoder.open()) { "NATIVE_OPEN_FAILED" }
            val durationUs = decoder.durationUs.takeIf { it > 0L } ?: (knownDurationMs * 1000L)
            val totalDurationMs = (durationUs / 1000L).coerceAtLeast(knownDurationMs)
            val decodeWhole = durationUs in 1L..SHORT_TRACK_US
            val windowStartUs = when {
                decodeWhole -> 0L
                edge == AudioEdge.TAIL && durationUs > 0L -> (durationUs - TAIL_WINDOW_US).coerceAtLeast(0L)
                else -> 0L
            }
            val windowEndUs = when {
                decodeWhole -> durationUs
                edge == AudioEdge.HEAD -> minOf(durationUs.takeIf { it > 0L } ?: HEAD_WINDOW_US, HEAD_WINDOW_US)
                else -> durationUs
            }
            val maxWindowMs = if (isMetered && (uri.scheme == "aura" || uri.scheme == "http" || uri.scheme == "https")) {
                30_000L
            } else {
                80_000L
            }
            if (windowStartUs > 0L) decoder.seekTo(windowStartUs / 1000L)
            val windowOffsetMs = (windowStartUs / 1000L).coerceAtLeast(0L)
            var sampleRate = decoder.outputSampleRate.coerceIn(8_000, 192_000)
            var channels = decoder.outputChannels.coerceAtLeast(1)
            var extractorObj = AudioFeatureExtractor(mediaId, sampleRate, channels, windowOffsetMs, totalDurationMs)
            var scratch = FloatArray(0)
            var decodedFrames = 0L

            while (true) {
                val chunk = decoder.nextChunk() ?: break
                val sr = chunk.sampleRate.coerceIn(8_000, 192_000)
                val ch = chunk.channels.coerceAtLeast(1)
                if (sr != sampleRate || ch != channels) {
                    sampleRate = sr
                    channels = ch
                    val chunkStartMs = chunk.timeUs.takeIf { it != C.TIME_UNSET }?.div(1000L)?.coerceAtLeast(0L) ?: windowOffsetMs
                    extractorObj = AudioFeatureExtractor(mediaId, sampleRate, channels, chunkStartMs, totalDurationMs)
                    decodedFrames = 0L
                }
                val chunkUs = chunk.timeUs
                if (windowEndUs > 0L && chunkUs != C.TIME_UNSET && chunkUs >= windowEndUs) break
                val data = chunk.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                val bps = NativeTrackDecoder.bytesPerSample(chunk.encoding)
                val frames = data.remaining() / (bps * ch)
                if (frames <= 0) continue
                scratch = acceptPcm(data, extractorObj, chunk.encoding, ch, scratch)
                decodedFrames += frames
                if ((decodedFrames * 1000L) / sampleRate >= maxWindowMs) break
            }
            return extractorObj.finish()
        } finally {
            decoder.close()
        }
    }

    @UnstableApi
    private fun decodeProfile(
        context: Context,
        mediaId: String,
        uri: Uri,
        edge: AudioEdge,
        dataSourceFactory: DataSource.Factory?,
        knownDurationMs: Long,
        isMetered: Boolean,
    ): TrackMixProfile {
        val extractor = MediaExtractor()
        val isCloud = uri.scheme == "aura" || uri.scheme == "http" || uri.scheme == "https"
        val mediaDataSource = if (isCloud) {
            val factory = dataSourceFactory ?: error("MISSING_DATA_SOURCE_FACTORY")
            val maxBytes = if (isMetered) Media3MediaDataSource.METERED_MAX_READ_BYTES else Media3MediaDataSource.DEFAULT_MAX_READ_BYTES
            Media3MediaDataSource(factory, uri, maxBytes)
        } else {
            null
        }
        try {
            if (mediaDataSource != null) {
                extractor.setDataSource(mediaDataSource)
            } else {
                extractor.setDataSource(context, uri, null)
            }

            var index = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val candidate = extractor.getTrackFormat(i)
                if (candidate.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    index = i
                    inputFormat = candidate
                    break
                }
            }
            require(index >= 0 && inputFormat != null)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: error("MISSING_MIME")
            var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = if (inputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                inputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                C.ENCODING_PCM_16BIT
            }
            val durationUs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                inputFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                knownDurationMs * 1000L
            }
            val totalDurationMs = (durationUs / 1000L).coerceAtLeast(knownDurationMs)

            val decodeWhole = durationUs in 1L..SHORT_TRACK_US
            val windowStartUs = when {
                decodeWhole -> 0L
                edge == AudioEdge.TAIL && durationUs > 0L -> (durationUs - TAIL_WINDOW_US).coerceAtLeast(0L)
                else -> 0L
            }
            val windowEndUs = when {
                decodeWhole -> durationUs
                edge == AudioEdge.HEAD -> minOf(durationUs.takeIf { it > 0L } ?: HEAD_WINDOW_US, HEAD_WINDOW_US)
                else -> durationUs
            }

            extractor.selectTrack(index)
            if (windowStartUs > 0L) extractor.seekTo(windowStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val actualStartUs = extractor.sampleTime.takeIf { it >= 0L } ?: windowStartUs
            val windowOffsetMs = (actualStartUs / 1000L).coerceAtLeast(0L)

            val codec = MediaCodec.createDecoderByType(mime)
            var extractorObj = AudioFeatureExtractor(mediaId, sampleRate, channels, windowOffsetMs, totalDurationMs)
            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var outputEnded = false
            var scratch = FloatArray(0)
            codec.configure(inputFormat, null, null, 0)
            codec.start()
            try {
                while (!outputEnded) {
                    if (!inputEnded) {
                        val inputIndex = codec.dequeueInputBuffer(10_000)
                        if (inputIndex >= 0) {
                            val input = codec.getInputBuffer(inputIndex) ?: continue
                            val sampleTime = extractor.sampleTime
                            val size = if (sampleTime < 0L || (windowEndUs > 0L && sampleTime >= windowEndUs)) {
                                -1
                            } else {
                                extractor.readSampleData(input, 0)
                            }
                            if (size < 0) {
                                codec.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEnded = true
                            } else {
                                codec.queueInputBuffer(inputIndex, 0, size, sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    when (val outputIndex = codec.dequeueOutputBuffer(info, 10_000)) {
                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFmt = codec.outputFormat
                            val newRate = if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) else sampleRate
                            val newCh = if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else channels
                            if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                pcmEncoding = outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            }
                            if (newRate != sampleRate || newCh != channels) {
                                sampleRate = newRate
                                channels = newCh
                                extractorObj = AudioFeatureExtractor(mediaId, sampleRate, channels, windowOffsetMs, totalDurationMs)
                            }
                        }
                        else -> if (outputIndex >= 0) {
                            val output = codec.getOutputBuffer(outputIndex)
                            if (output != null && info.size > 0) {
                                val data = output.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                                data.position(info.offset).limit(info.offset + info.size)
                                scratch = acceptPcm(data, extractorObj, pcmEncoding, channels, scratch)
                            }
                            outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            codec.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }
            return extractorObj.finish()
        } finally {
            runCatching { extractor.release() }
            runCatching { mediaDataSource?.close() }
        }
    }

    internal fun acceptPcm(
        buffer: ByteBuffer,
        extractor: AudioFeatureExtractor,
        encoding: Int,
        channels: Int,
        reuse: FloatArray,
    ): FloatArray {
        val bytes = when (encoding) {
            C.ENCODING_PCM_8BIT -> 1
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            else -> 4
        }
        val sampleCount = buffer.remaining() / bytes
        if (sampleCount <= 0) return reuse
        val samples = if (reuse.size >= sampleCount) reuse else FloatArray(sampleCount)
        when (encoding) {
            C.ENCODING_PCM_8BIT -> for (i in 0 until sampleCount) {
                samples[i] = ((buffer.get().toInt() and 255) - 128) / 128f
            }
            C.ENCODING_PCM_16BIT -> for (i in 0 until sampleCount) {
                samples[i] = buffer.short / 32768f
            }
            C.ENCODING_PCM_24BIT -> for (i in 0 until sampleCount) {
                val value = (buffer.get().toInt() and 255) or
                    ((buffer.get().toInt() and 255) shl 8) or
                    (buffer.get().toInt() shl 16)
                samples[i] = value / 8388608f
            }
            C.ENCODING_PCM_32BIT -> for (i in 0 until sampleCount) {
                samples[i] = buffer.int / 2147483648f
            }
            else -> for (i in 0 until sampleCount) {
                val v = buffer.float
                samples[i] = if (v.isFinite()) v.coerceIn(-4f, 4f) else 0f
            }
        }
        val usable = sampleCount - (sampleCount % channels.coerceAtLeast(1))
        if (usable > 0) extractor.acceptInterleaved(samples, 0, usable)
        return samples
    }
}
