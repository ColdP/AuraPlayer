// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.audio.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.AuraFfmpegDecoderBridge
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import btm.m.auraplayer.playback.AuraExtractorsFactory
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque

/**
 * Pull-based track decoder that reuses Aura Player's shared Media3 [DataSource.Factory]
 * (auth resolution + SimpleCache + local content URIs) and [AuraExtractorsFactory]
 * (default containers + AIFF + CAF + DSF/DSD), decoding via:
 *   1. Direct PCM pass-through (WAV, AIFF, CAF, DSF/DSD)
 *   2. Jellyfin FFmpeg 32-bit float decoder ([AuraFfmpegDecoderBridge])
 *   3. Android [MediaCodec] fallback
 */
@UnstableApi
class NativeTrackDecoder(
    private val context: Context,
    val mediaId: String,
    val uri: Uri,
    private val dataSourceFactory: DataSource.Factory,
    private val extractorsFactory: AuraExtractorsFactory = AuraExtractorsFactory(),
) : Closeable {

    data class PcmChunk(
        val buffer: ByteBuffer,
        val timeUs: Long,
        val encoding: Int,
        val channels: Int,
        val sampleRate: Int,
    )

    @Volatile var format: Format? = null; private set
    @Volatile var outputSampleRate: Int = 48000; private set
    @Volatile var outputChannels: Int = 2; private set
    @Volatile var outputEncoding: Int = C.ENCODING_PCM_FLOAT; private set
    @Volatile var durationUs: Long = C.TIME_UNSET; private set
    @Volatile var isSeekable: Boolean = false; private set
    @Volatile var replayGain: ReplayGainInfo = ReplayGainInfo(); private set
    @Volatile var isEof: Boolean = false; private set

    private var dataSource: DataSource? = null
    private var extractor: Extractor? = null
    private var extractorInput: ExtractorInput? = null
    private var currentStreamPos: Long = 0L
    private var streamLength: Long = C.LENGTH_UNSET.toLong()
    private var seekMap: SeekMap? = null
    private val positionHolder = PositionHolder()

    private var audioTrackId: Int? = null
    private var tracksEnded = false
    private var pendingSeekTargetUs: Long = C.TIME_UNSET

    // Encoded sample queue produced by TrackOutput
    private data class EncodedSample(val data: ByteArray, val timeUs: Long)
    private val encodedQueue = ArrayDeque<EncodedSample>(32)
    private var sampleBuffer = ByteArray(16384)
    private var sampleBufferSize = 0

    // Decoded PCM queue ready for consumer
    private val pcmQueue = ArrayDeque<PcmChunk>(16)

    // Decoders (at most one active)
    private var ffmpegDecoder: AuraFfmpegDecoderBridge? = null
    private var mediaCodec: MediaCodec? = null
    private var mediaCodecInfo: MediaCodec.BufferInfo? = null
    private var isRawPcm = false
    private var decoderInitialized = false
    private var decoderEosSent = false
    private var released = false

    private val trackOutput = object : TrackOutput {
        override fun format(fmt: Format) {
            val mime = fmt.sampleMimeType
            if (mime != null && MimeTypes.isAudio(mime) && format == null) {
                format = fmt
                if (fmt.sampleRate > 0) outputSampleRate = fmt.sampleRate
                if (fmt.channelCount > 0) outputChannels = fmt.channelCount
                if (mime == MimeTypes.AUDIO_RAW && fmt.pcmEncoding != Format.NO_VALUE) {
                    outputEncoding = fmt.pcmEncoding
                }
            }
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            ensureSampleCapacity(sampleBufferSize + length)
            val read = input.read(sampleBuffer, sampleBufferSize, length)
            if (read == C.RESULT_END_OF_INPUT) {
                return if (allowEndOfInput) C.RESULT_END_OF_INPUT else throw IOException("Unexpected EOF")
            }
            sampleBufferSize += read
            return read
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            ensureSampleCapacity(sampleBufferSize + length)
            data.readBytes(sampleBuffer, sampleBufferSize, length)
            sampleBufferSize += length
        }

        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            if (size <= 0 || offset < 0 || size + offset > sampleBufferSize) {
                sampleBufferSize = 0
                return
            }
            val start = (sampleBufferSize - offset - size).coerceAtLeast(0)
            val copy = sampleBuffer.copyOfRange(start, start + size)
            // Keep any trailing bytes after offset if present (rare)
            val remain = offset.coerceAtLeast(0)
            if (remain > 0 && sampleBufferSize >= remain) {
                System.arraycopy(sampleBuffer, sampleBufferSize - remain, sampleBuffer, 0, remain)
                sampleBufferSize = remain
            } else {
                sampleBufferSize = 0
            }
            encodedQueue.addLast(EncodedSample(copy, timeUs))
        }

        private fun ensureSampleCapacity(needed: Int) {
            if (needed <= sampleBuffer.size) return
            var next = sampleBuffer.size.coerceAtLeast(16384)
            while (next < needed) next *= 2
            sampleBuffer = sampleBuffer.copyOf(next)
        }
    }

    private val dummyTrackOutput = object : TrackOutput {
        private val discard = ByteArray(4096)
        override fun format(format: Format) = Unit
        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val read = input.read(discard, 0, minOf(length, discard.size))
            return if (read == C.RESULT_END_OF_INPUT && allowEndOfInput) C.RESULT_END_OF_INPUT else read
        }
        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            data.skipBytes(length)
        }
        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) = Unit
    }

    private val extractorOutput = object : ExtractorOutput {
        override fun track(id: Int, type: Int): TrackOutput {
            return if (type == C.TRACK_TYPE_AUDIO && (audioTrackId == null || audioTrackId == id)) {
                audioTrackId = id
                trackOutput
            } else {
                dummyTrackOutput
            }
        }

        override fun endTracks() {
            tracksEnded = true
        }

        override fun seekMap(map: SeekMap) {
            seekMap = map
            durationUs = map.durationUs
            isSeekable = map.isSeekable
        }
    }

    @Throws(IOException::class)
    fun open(): Boolean {
        if (released) return false
        val ds = dataSourceFactory.createDataSource()
        dataSource = ds
        val len = openAtPosition(ds, 0L)
        streamLength = len
        val sniffInput = DefaultExtractorInput(ds, 0L, len)
        val candidates = extractorsFactory.createExtractors(uri, mutableMapOf())
        var matched: Extractor? = null
        for (ext in candidates) {
            try {
                if (ext.sniff(sniffInput)) {
                    matched = ext
                    break
                }
            } catch (_: Throwable) {
                // Try next extractor
            } finally {
                sniffInput.resetPeekPosition()
            }
        }
        if (matched == null) {
            throw IOException("UNSUPPORTED_CONTAINER:$uri")
        }
        extractor = matched
        matched.init(extractorOutput)
        // Reuse sniffInput so bytes peeked during sniff remain readable from position 0!
        if (sniffInput.position != 0L) {
            val resetLen = openAtPosition(ds, 0L)
            extractorInput = DefaultExtractorInput(ds, 0L, resetLen)
        } else {
            extractorInput = sniffInput
        }

        // Probe until format and seekMap are discovered (with safety cap)
        var probeReads = 0
        while ((!tracksEnded || format == null || seekMap == null) && probeReads < 512 && !released) {
            val status = stepExtractor()
            probeReads++
            if (status == Extractor.RESULT_END_OF_INPUT) break
            if (format != null && seekMap != null && encodedQueue.isNotEmpty()) break
        }
        val probed = format ?: throw IOException("NO_AUDIO_TRACK:$uri")
        replayGain = ReplayGainReader.read(context, uri, probed)
        initDecoder(probed)
        return true
    }

    private fun openAtPosition(ds: DataSource, position: Long): Long {
        runCatching { ds.close() }
        val spec = DataSpec.Builder()
            .setUri(uri)
            .setPosition(position.coerceAtLeast(0L))
            .build()
        val len = ds.open(spec)
        currentStreamPos = position.coerceAtLeast(0L)
        streamLength = if (len == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else position + len
        return streamLength
    }

    private fun stepExtractor(): Int {
        val ext = extractor ?: return Extractor.RESULT_END_OF_INPUT
        val input = extractorInput ?: return Extractor.RESULT_END_OF_INPUT
        positionHolder.position = input.position
        val res = ext.read(input, positionHolder)
        if (res == Extractor.RESULT_SEEK) {
            val target = positionHolder.position.coerceAtLeast(0L)
            val ds = dataSource ?: return Extractor.RESULT_END_OF_INPUT
            val totalLen = openAtPosition(ds, target)
            extractorInput = DefaultExtractorInput(ds, target, totalLen)
        }
        return res
    }

    private fun initDecoder(fmt: Format) {
        if (decoderInitialized) return
        val mime = fmt.sampleMimeType.orEmpty()
        if (mime == MimeTypes.AUDIO_RAW) {
            isRawPcm = true
            outputSampleRate = fmt.sampleRate.coerceIn(8000, 384000)
            outputChannels = fmt.channelCount.coerceIn(1, 8)
            outputEncoding = fmt.pcmEncoding.takeIf { it != Format.NO_VALUE } ?: C.ENCODING_PCM_16BIT
            decoderInitialized = true
            return
        }

        // Prefer Jellyfin FFmpeg decoder in 32-bit float mode for maximum precision and codec coverage
        if (AuraFfmpegDecoderBridge.supportsFormat(mime)) {
            val bridge = AuraFfmpegDecoderBridge.create(fmt, outputFloat = true)
            if (bridge != null) {
                ffmpegDecoder = bridge
                decoderInitialized = true
                return
            }
        }

        // Fallback to Android MediaCodec
        try {
            val codec = MediaCodec.createDecoderByType(mime)
            val mf = MediaFormat.createAudioFormat(
                mime,
                fmt.sampleRate.takeIf { it > 0 } ?: 48000,
                fmt.channelCount.takeIf { it > 0 } ?: 2,
            )
            mf.setInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_FLOAT)
            fmt.initializationData.forEachIndexed { idx, bytes ->
                mf.setByteBuffer("csd-$idx", ByteBuffer.wrap(bytes))
            }
            if (fmt.averageBitrate > 0) mf.setInteger(MediaFormat.KEY_BIT_RATE, fmt.averageBitrate)
            codec.configure(mf, null, null, 0)
            codec.start()
            mediaCodec = codec
            mediaCodecInfo = MediaCodec.BufferInfo()
            decoderInitialized = true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize MediaCodec for $mime: ${t.message}")
            throw IOException("DECODER_INIT_FAILED:$mime", t)
        }
    }

    fun seekTo(targetMs: Long) {
        if (released) return
        val targetUs = (targetMs.coerceAtLeast(0L) * 1000L).let { req ->
            if (durationUs != C.TIME_UNSET && durationUs > 0L) req.coerceAtMost(durationUs) else req
        }
        val map = seekMap
        val ext = extractor ?: return
        val ds = dataSource ?: return
        if (map != null && map.isSeekable) {
            val pt = map.getSeekPoints(targetUs).first
            val filePos = pt.position.coerceAtLeast(0L)
            val totalLen = openAtPosition(ds, filePos)
            extractorInput = DefaultExtractorInput(ds, filePos, totalLen)
            ext.seek(filePos, pt.timeUs)
            encodedQueue.clear()
            pcmQueue.clear()
            sampleBufferSize = 0
            ffmpegDecoder?.flush()
            runCatching { mediaCodec?.flush() }
            decoderEosSent = false
            isEof = false
            pendingSeekTargetUs = targetUs
        }
    }

    /**
     * Pre-decodes up to [targetChunks] PCM chunks into [pcmQueue] ahead of playback promotion,
     * discarding any pre-roll chunks strictly before [pendingSeekTargetUs].
     */
    fun warmUp(targetChunks: Int = 4) {
        val goal = targetChunks.coerceAtLeast(1)
        val kept = ArrayDeque<PcmChunk>(goal)
        while (!released && kept.size < goal) {
            val chunk = nextChunk() ?: break
            kept.addLast(chunk)
        }
        while (kept.isNotEmpty()) {
            pcmQueue.addFirst(kept.removeLast())
        }
    }

    /** Returns next decoded PCM chunk, or null when EOF is reached. */
    fun nextChunk(): PcmChunk? {
        while (!released) {
            if (pcmQueue.isNotEmpty()) {
                val chunk = pcmQueue.removeFirst()
                val skipTarget = pendingSeekTargetUs
                if (skipTarget != C.TIME_UNSET && chunk.timeUs != C.TIME_UNSET) {
                    val frameBytes = bytesPerSample(chunk.encoding) * chunk.channels.coerceAtLeast(1)
                    val chunkFrames = if (frameBytes > 0) chunk.buffer.remaining() / frameBytes else 0
                    val chunkEndUs = chunk.timeUs + (chunkFrames.toLong() * 1_000_000L) / chunk.sampleRate.coerceAtLeast(1)
                    if (chunkEndUs <= skipTarget) {
                        continue
                    }
                    pendingSeekTargetUs = C.TIME_UNSET
                } else if (skipTarget != C.TIME_UNSET && chunk.timeUs == C.TIME_UNSET) {
                    pendingSeekTargetUs = C.TIME_UNSET
                }
                return chunk
            }

            if (isEof) return null

            // Pump encoded samples through decoder
            if (encodedQueue.isNotEmpty()) {
                val sample = encodedQueue.removeFirst()
                decodeSample(sample)
                continue
            }

            // Read more from extractor
            val status = stepExtractor()
            if (status == Extractor.RESULT_END_OF_INPUT) {
                if (!decoderEosSent) {
                    decoderEosSent = true
                    flushDecoderEos()
                }
                if (pcmQueue.isEmpty()) {
                    isEof = true
                    return null
                }
            }
        }
        return null
    }

    private fun decodeSample(sample: EncodedSample) {
        if (isRawPcm) {
            val direct = ByteBuffer.allocateDirect(sample.data.size).order(ByteOrder.LITTLE_ENDIAN)
            direct.put(sample.data)
            direct.flip()
            pcmQueue.addLast(PcmChunk(direct, sample.timeUs, outputEncoding, outputChannels, outputSampleRate))
            return
        }
        val ff = ffmpegDecoder
        if (ff != null) {
            ff.decode(sample.data, 0, sample.data.size, sample.timeUs) { buf, pts, enc, ch, sr ->
                if (sr > 0) outputSampleRate = sr
                if (ch > 0) outputChannels = ch
                outputEncoding = enc
                val copy = ByteBuffer.allocateDirect(buf.remaining()).order(ByteOrder.LITTLE_ENDIAN)
                copy.put(buf.duplicate())
                copy.flip()
                pcmQueue.addLast(PcmChunk(copy, pts, enc, ch, sr))
            }
            return
        }
        val codec = mediaCodec ?: return
        val info = mediaCodecInfo ?: return
        var queued = false
        var retries = 0
        while (!queued && !released && retries < 10) {
            val inIdx = codec.dequeueInputBuffer(5_000L)
            if (inIdx >= 0) {
                val inBuf = codec.getInputBuffer(inIdx)
                inBuf?.clear()
                inBuf?.put(sample.data)
                codec.queueInputBuffer(inIdx, 0, sample.data.size, sample.timeUs, 0)
                queued = true
            } else {
                drainMediaCodec(codec, info, false)
                retries++
            }
        }
        drainMediaCodec(codec, info, false)
    }

    private fun flushDecoderEos() {
        val ff = ffmpegDecoder
        if (ff != null) {
            ff.sendEndOfStream { buf, pts, enc, ch, sr ->
                if (sr > 0) outputSampleRate = sr
                if (ch > 0) outputChannels = ch
                outputEncoding = enc
                val copy = ByteBuffer.allocateDirect(buf.remaining()).order(ByteOrder.LITTLE_ENDIAN)
                copy.put(buf.duplicate())
                copy.flip()
                pcmQueue.addLast(PcmChunk(copy, pts, enc, ch, sr))
            }
            return
        }
        val codec = mediaCodec ?: return
        val info = mediaCodecInfo ?: return
        val inIdx = codec.dequeueInputBuffer(5_000L)
        if (inIdx >= 0) {
            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
        drainMediaCodec(codec, info, true)
    }

    private fun drainMediaCodec(codec: MediaCodec, info: MediaCodec.BufferInfo, untilEos: Boolean) {
        var attempts = 0
        while (attempts < if (untilEos) 40 else 8) {
            val outIdx = codec.dequeueOutputBuffer(info, if (untilEos) 5_000L else 0L)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val outFmt = codec.outputFormat
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        outputSampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        outputChannels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        outputEncoding = when (outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)) {
                            android.media.AudioFormat.ENCODING_PCM_FLOAT -> C.ENCODING_PCM_FLOAT
                            android.media.AudioFormat.ENCODING_PCM_24BIT_PACKED -> C.ENCODING_PCM_24BIT
                            android.media.AudioFormat.ENCODING_PCM_32BIT -> C.ENCODING_PCM_32BIT
                            else -> C.ENCODING_PCM_16BIT
                        }
                    } else {
                        outputEncoding = C.ENCODING_PCM_16BIT
                    }
                }
                outIdx >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset).limit(info.offset + info.size)
                        val copy = ByteBuffer.allocateDirect(info.size).order(ByteOrder.LITTLE_ENDIAN)
                        copy.put(outBuf)
                        copy.flip()
                        pcmQueue.addLast(PcmChunk(copy, info.presentationTimeUs, outputEncoding, outputChannels, outputSampleRate))
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                }
                else -> {
                    if (!untilEos) return
                    attempts++
                }
            }
        }
    }

    @Synchronized
    override fun close() {
        if (released) return
        released = true
        ffmpegDecoder?.release()
        ffmpegDecoder = null
        mediaCodec?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        mediaCodec = null
        mediaCodecInfo = null
        extractor?.let { runCatching { it.release() } }
        extractor = null
        dataSource?.let { runCatching { it.close() } }
        dataSource = null
        encodedQueue.clear()
        pcmQueue.clear()
    }

    companion object {
        private const val TAG = "NativeTrackDecoder"

        fun bytesPerSample(encoding: Int): Int = when (encoding) {
            C.ENCODING_PCM_8BIT -> 1
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 2
            C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 3
            else -> 4
        }
    }
}
