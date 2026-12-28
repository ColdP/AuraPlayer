package btm.m.auraplayer.auramix

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import btm.m.auraplayer.audio.engine.NativeTrackDecoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Pre-decoded, resampled, and optionally WSOLA tempo-stretched stereo PCM deck for Track B.
 * Includes a short 1.0x unstretched bridge tail so the Media3 item handoff has zero silence gap.
 */
data class PreparedMixDeck(
    val currentMediaId: String,
    val nextMediaId: String,
    val plan: TransitionPlan,
    val sampleRate: Int,
    val pcmStereo: FloatArray,
    val overlapFrames: Int,
    val totalFrames: Int,
    val mixOutStartUs: Long,
    val handoffTrackBSourceUs: Long,
    val nextGainLinear: Double,
) {
    val handoffTrackBSourceMs: Long
        get() = (handoffTrackBSourceUs / 1000L).coerceAtLeast(0L)
}

@UnstableApi
object MixDeckDecoder {
    private const val BRIDGE_TAIL_MS = 5_000L
    private const val MAX_DECK_OUTPUT_SECONDS = 24

    suspend fun prepare(
        context: Context,
        currentMediaId: String,
        nextMediaId: String,
        nextUri: Uri,
        plan: TransitionPlan,
        targetSampleRate: Int,
        dataSourceFactory: DataSource.Factory?,
        isMetered: Boolean = false,
        preferNativeDecoder: Boolean = false,
    ): PreparedMixDeck? = withContext(Dispatchers.Default) {
        runCatching {
            val sr = targetSampleRate.coerceIn(8_000, 192_000)
            val ratio = plan.tempoRatio.coerceIn(0.80, 1.25)
            val needsStretch = abs(ratio - 1.0) > 0.004
            val maxOverlapMs = ((MAX_DECK_OUTPUT_SECONDS * 1000L) - BRIDGE_TAIL_MS).coerceAtLeast(1_000L)
            val effectiveOverlapMs = plan.overlapMs.coerceIn(240L, maxOverlapMs)
            val avgRatio = if (needsStretch) {
                val gs = plan.tempoGlideStartProgress.coerceIn(0.25, 0.98)
                gs * ratio + (1.0 - gs) * (0.5 * (ratio + 1.0))
            } else {
                1.0
            }
            val neededSourceMs = (effectiveOverlapMs * avgRatio + BRIDGE_TAIL_MS + 600L).roundToLong()

            val decoded = decodeStereoWindow(
                context = context,
                mediaId = nextMediaId,
                uri = nextUri,
                startMs = plan.nextStartMs.coerceAtLeast(0L),
                durationMs = neededSourceMs,
                dataSourceFactory = dataSourceFactory,
                isMetered = isMetered,
                preferNativeDecoder = preferNativeDecoder,
            ) ?: return@runCatching null

            val resampled = WsolaTimeStretcher.resampleStereo(decoded.pcmStereo, decoded.sampleRate, sr)
            val resampledFrames = resampled.size / 2
            if (resampledFrames < 256) return@runCatching null

            val targetOverlapFrames = ((effectiveOverlapMs * sr) / 1000L).toInt().coerceIn(1, resampledFrames)
            val bridgeTailTargetFrames = ((BRIDGE_TAIL_MS * sr) / 1000L).toInt()
            val maxTotalFrames = MAX_DECK_OUTPUT_SECONDS * sr

            val deckPcm: FloatArray
            val overlapFrames: Int
            val totalFrames: Int
            val consumedSourceFramesAtOverlapEnd: Int

            if (needsStretch) {
                val stretched = WsolaTimeStretcher.stretchStereo(
                    input = resampled,
                    sampleRate = sr,
                    targetOverlapFrames = targetOverlapFrames,
                    initialTempoRatio = ratio,
                    glideStartProgress = plan.tempoGlideStartProgress,
                )
                overlapFrames = stretched.overlapFrames
                consumedSourceFramesAtOverlapEnd = stretched.consumedInputFrames
                val remainingSource = (resampledFrames - consumedSourceFramesAtOverlapEnd).coerceAtLeast(0)
                val tailFrames = min(remainingSource, min(bridgeTailTargetFrames, (maxTotalFrames - overlapFrames).coerceAtLeast(0)))
                totalFrames = overlapFrames + tailFrames
                deckPcm = FloatArray(totalFrames * 2)
                System.arraycopy(stretched.pcm, 0, deckPcm, 0, overlapFrames * 2)

                // Exact COLA overlap-add bridge seam between WSOLA falling-Hann tail and 1.0x unstretched Track B.
                val colaFrames = min(stretched.tailPcm.size / 2, tailFrames)
                for (i in 0 until tailFrames) {
                    val srcIdx = (consumedSourceFramesAtOverlapEnd + i) * 2
                    val dstIdx = (overlapFrames + i) * 2
                    if (i < colaFrames) {
                        val wIn = (0.5 * (1.0 - cos(PI * i / colaFrames.coerceAtLeast(1)))).toFloat()
                        deckPcm[dstIdx] = stretched.tailPcm[i * 2] + resampled[srcIdx] * wIn
                        deckPcm[dstIdx + 1] = stretched.tailPcm[i * 2 + 1] + resampled[srcIdx + 1] * wIn
                    } else {
                        deckPcm[dstIdx] = resampled[srcIdx]
                        deckPcm[dstIdx + 1] = resampled[srcIdx + 1]
                    }
                }
            } else {
                overlapFrames = targetOverlapFrames
                consumedSourceFramesAtOverlapEnd = overlapFrames
                val remainingSource = (resampledFrames - overlapFrames).coerceAtLeast(0)
                val tailFrames = min(remainingSource, min(bridgeTailTargetFrames, (maxTotalFrames - overlapFrames).coerceAtLeast(0)))
                totalFrames = overlapFrames + tailFrames
                deckPcm = resampled.copyOf(totalFrames * 2)
            }

            if (overlapFrames < 256) return@runCatching null

            val handoffSourceOffsetUs = (consumedSourceFramesAtOverlapEnd.toLong() * 1_000_000L) / sr
            val handoffSourceUs = (decoded.actualStartUs + handoffSourceOffsetUs).coerceAtLeast(0L)
            val mixOutStartUs = ((plan.fadeStartMs ?: 0L) * 1000L).coerceAtLeast(0L)
            val nextGainLinear = 10.0.pow(plan.nextLoudnessGainDb.coerceIn(-6.0, 6.0) / 20.0)

            PreparedMixDeck(
                currentMediaId = currentMediaId,
                nextMediaId = nextMediaId,
                plan = plan,
                sampleRate = sr,
                pcmStereo = deckPcm,
                overlapFrames = overlapFrames,
                totalFrames = totalFrames,
                mixOutStartUs = mixOutStartUs,
                handoffTrackBSourceUs = handoffSourceUs,
                nextGainLinear = nextGainLinear,
            )
        }.getOrNull()
    }

    private data class DecodedWindow(
        val pcmStereo: FloatArray,
        val sampleRate: Int,
        val actualStartUs: Long,
    )

    private fun decodeStereoWindow(
        context: Context,
        mediaId: String,
        uri: Uri,
        startMs: Long,
        durationMs: Long,
        dataSourceFactory: DataSource.Factory?,
        isMetered: Boolean,
        preferNativeDecoder: Boolean = false,
    ): DecodedWindow? {
        if (preferNativeDecoder && dataSourceFactory != null) {
            val nativeDecoded = runCatching {
                decodeWithNativeDecoder(context, mediaId, uri, startMs, durationMs, dataSourceFactory)
            }.getOrNull()
            if (nativeDecoded != null) return nativeDecoded
        }
        val codecDecoded = runCatching {
            decodeWithMediaCodec(context, uri, startMs, durationMs, dataSourceFactory, isMetered)
        }.getOrNull()
        if (codecDecoded != null) return codecDecoded
        if (preferNativeDecoder) return null
        val factory = dataSourceFactory ?: return null
        return runCatching {
            decodeWithNativeDecoder(context, mediaId, uri, startMs, durationMs, factory)
        }.getOrNull()
    }

    private fun decodeWithNativeDecoder(
        context: Context,
        mediaId: String,
        uri: Uri,
        startMs: Long,
        durationMs: Long,
        dataSourceFactory: DataSource.Factory,
    ): DecodedWindow? {
        val decoder = NativeTrackDecoder(context, mediaId, uri, dataSourceFactory)
        try {
            if (!decoder.open()) return null
            if (startMs > 0L) decoder.seekTo(startMs)
            val targetStartUs = startMs.coerceAtLeast(0L) * 1000L
            var sampleRate = decoder.outputSampleRate.coerceIn(8_000, 192_000)
            var out = FloatArray(min(((durationMs + 1000L) * sampleRate / 1000L).toInt() * 2, sampleRate * 2 * 26).coerceAtLeast(8192))
            var outLen = 0
            var actualStartUs = -1L

            while (true) {
                val chunk = decoder.nextChunk() ?: break
                val sr = chunk.sampleRate.coerceIn(8_000, 192_000)
                if (outLen == 0) sampleRate = sr
                val ch = chunk.channels.coerceAtLeast(1)
                val enc = chunk.encoding
                val bps = NativeTrackDecoder.bytesPerSample(enc)
                val data = chunk.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                val frames = data.remaining() / (bps * ch)
                if (frames <= 0) continue
                val chunkUs = chunk.timeUs.takeIf { it != C.TIME_UNSET } ?: (if (actualStartUs >= 0L) actualStartUs + ((outLen / 2).toLong() * 1_000_000L) / sr else targetStartUs)
                val chunkEndUs = chunkUs + (frames.toLong() * 1_000_000L) / sr
                val skipFrames = if (actualStartUs < 0L && chunkEndUs <= targetStartUs) {
                    frames
                } else if (actualStartUs < 0L && chunkUs < targetStartUs) {
                    (((targetStartUs - chunkUs) * sr) / 1_000_000L).toInt().coerceIn(0, frames)
                } else {
                    0
                }
                if (skipFrames >= frames) continue
                if (actualStartUs < 0L) {
                    actualStartUs = chunkUs + (skipFrames.toLong() * 1_000_000L) / sr
                }
                val keepFrames = frames - skipFrames
                val needed = outLen + keepFrames * 2
                if (needed > out.size) {
                    out = out.copyOf(maxOf(needed, out.size + sr * 2 * 4))
                }
                if (skipFrames > 0) {
                    data.position(data.position() + skipFrames * bps * ch)
                }
                outLen = appendStereoFloats(data, enc, ch, keepFrames, out, outLen)
                val accumulatedMs = (outLen / 2) * 1000L / sampleRate
                if (accumulatedMs >= durationMs) break
            }
            if (outLen <= 0) return null
            return DecodedWindow(out.copyOf(outLen), sampleRate, actualStartUs.coerceAtLeast(0L))
        } finally {
            decoder.close()
        }
    }

    private fun decodeWithMediaCodec(
        context: Context,
        uri: Uri,
        startMs: Long,
        durationMs: Long,
        dataSourceFactory: DataSource.Factory?,
        isMetered: Boolean,
    ): DecodedWindow? {
        val extractor = MediaExtractor()
        val isCloud = uri.scheme == "aura" || uri.scheme == "http" || uri.scheme == "https"
        val mediaDataSource = if (isCloud) {
            val factory = dataSourceFactory ?: return null
            val maxBytes = if (isMetered) 6L * 1024L * 1024L else 14L * 1024L * 1024L
            Media3MediaDataSource(factory, uri, maxBytes)
        } else {
            null
        }
        try {
            if (mediaDataSource != null) extractor.setDataSource(mediaDataSource)
            else extractor.setDataSource(context, uri, null)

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
            if (index < 0 || inputFormat == null) return null
            val mime = inputFormat.getString(MediaFormat.KEY_MIME) ?: return null
            var sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var pcmEncoding = if (inputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                inputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                C.ENCODING_PCM_16BIT
            }

            val startUs = startMs * 1000L
            val endUs = startUs + durationMs * 1000L
            extractor.selectTrack(index)
            if (startUs > 0L) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var actualStartUs = -1L

            val maxSamplesCap = ((durationMs + 1000L) * sampleRate.coerceAtLeast(8000) / 1000L).toInt() * 2
            var out = FloatArray(min(maxSamplesCap.coerceAtLeast(8192), sampleRate * 2 * 24))
            var outLen = 0
            val targetStartUs = startUs

            val codec = MediaCodec.createDecoderByType(mime)
            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var outputEnded = false
            codec.configure(inputFormat, null, null, 0)
            codec.start()
            try {
                while (!outputEnded) {
                    if (!inputEnded) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx) ?: continue
                            val sampleTime = extractor.sampleTime
                            val size = if (sampleTime < 0L || sampleTime >= endUs + 500_000L) {
                                -1
                            } else {
                                extractor.readSampleData(inBuf, 0)
                            }
                            if (size < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEnded = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, size, sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    when (val outIdx = codec.dequeueOutputBuffer(info, 10_000)) {
                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val fmt = codec.outputFormat
                            if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                        else -> if (outIdx >= 0) {
                            val buf = codec.getOutputBuffer(outIdx)
                            if (buf != null && info.size > 0) {
                                val data = buf.duplicate().order(ByteOrder.LITTLE_ENDIAN)
                                data.position(info.offset).limit(info.offset + info.size)
                                val chunkUs = info.presentationTimeUs
                                val bytesPerSample = when (pcmEncoding) {
                                    C.ENCODING_PCM_8BIT -> 1
                                    C.ENCODING_PCM_16BIT -> 2
                                    C.ENCODING_PCM_24BIT -> 3
                                    else -> 4
                                }
                                val ch = channels.coerceAtLeast(1)
                                val frames = data.remaining() / (bytesPerSample * ch)
                                if (frames > 0) {
                                    val chunkEndUs = chunkUs + (frames.toLong() * 1_000_000L) / sampleRate
                                    // Skip sync pre-roll frames prior to requested startUs
                                    val skipFrames = if (actualStartUs < 0L && chunkEndUs <= targetStartUs) {
                                        frames
                                    } else if (actualStartUs < 0L && chunkUs < targetStartUs) {
                                        (((targetStartUs - chunkUs) * sampleRate) / 1_000_000L).toInt().coerceIn(0, frames)
                                    } else {
                                        0
                                    }
                                    if (skipFrames < frames) {
                                        if (actualStartUs < 0L) {
                                            actualStartUs = chunkUs + (skipFrames.toLong() * 1_000_000L) / sampleRate
                                        }
                                        val keepFrames = frames - skipFrames
                                        val needed = outLen + keepFrames * 2
                                        if (needed > out.size) {
                                            val grow = maxOf(needed, out.size + sampleRate * 2 * 4)
                                            out = out.copyOf(grow)
                                        }
                                        if (skipFrames > 0) {
                                            data.position(data.position() + skipFrames * bytesPerSample * ch)
                                        }
                                        outLen = appendStereoFloats(data, pcmEncoding, ch, keepFrames, out, outLen)
                                        val accumulatedMs = (outLen / 2) * 1000L / sampleRate
                                        if (accumulatedMs >= durationMs) {
                                            outputEnded = true
                                        }
                                    }
                                }
                            }
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputEnded = true
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                    }
                }
            } finally {
                runCatching { codec.stop() }
                runCatching { codec.release() }
            }
            if (outLen <= 0) return null
            return DecodedWindow(out.copyOf(outLen), sampleRate, actualStartUs.coerceAtLeast(0L))
        } finally {
            runCatching { extractor.release() }
            runCatching { mediaDataSource?.close() }
        }
    }

    private fun appendStereoFloats(
        data: ByteBuffer,
        encoding: Int,
        channels: Int,
        frames: Int,
        dst: FloatArray,
        dstOffset: Int,
    ): Int {
        var idx = dstOffset
        for (f in 0 until frames) {
            var left = 0f
            var right = 0f
            for (c in 0 until channels) {
                val sample = when (encoding) {
                    C.ENCODING_PCM_8BIT -> ((data.get().toInt() and 255) - 128) / 128f
                    C.ENCODING_PCM_16BIT -> data.short / 32768f
                    C.ENCODING_PCM_24BIT -> {
                        val v = (data.get().toInt() and 255) or
                            ((data.get().toInt() and 255) shl 8) or
                            (data.get().toInt() shl 16)
                        v / 8388608f
                    }
                    C.ENCODING_PCM_32BIT -> data.int / 2147483648f
                    else -> {
                        val v = data.float
                        if (v.isFinite()) v.coerceIn(-4f, 4f) else 0f
                    }
                }
                when {
                    channels == 1 -> { left = sample; right = sample }
                    c == 0 -> left = sample
                    c == 1 -> right = sample
                    else -> { left += sample * 0.25f; right += sample * 0.25f }
                }
            }
            dst[idx++] = left.coerceIn(-1.5f, 1.5f)
            dst[idx++] = right.coerceIn(-1.5f, 1.5f)
        }
        return idx
    }
}
