// SPDX-License-Identifier: AGPL-3.0-or-later
package androidx.media3.decoder.ffmpeg

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import java.nio.ByteBuffer

/**
 * Package-private bridge exposing Jellyfin Media3's [FfmpegAudioDecoder] directly
 * (no reflection) so Aura Native can reuse libffmpegJNI.so for high-precision 32-bit
 * float decoding across FLAC, ALAC, MP3, AAC, Opus, Vorbis, AC-3, E-AC-3, DTS, TrueHD, etc.
 */
@UnstableApi
class AuraFfmpegDecoderBridge private constructor(
    private val decoder: FfmpegAudioDecoder,
) {
    val sampleRate: Int get() = decoder.sampleRate
    val channelCount: Int get() = decoder.channelCount
    val encoding: Int get() = decoder.encoding

    fun decode(
        data: ByteArray,
        offset: Int,
        size: Int,
        timeUs: Long,
        onOutput: (pcm: ByteBuffer, ptsUs: Long, encoding: Int, channels: Int, sampleRate: Int) -> Unit,
    ) {
        drainOutputs(onOutput)
        var input: DecoderInputBuffer? = null
        var retries = 0
        while (input == null && retries < 200) {
            input = decoder.dequeueInputBuffer()
            if (input == null) {
                if (drainOutputs(onOutput) == 0) {
                    runCatching { Thread.sleep(1L) }
                }
                retries++
            }
        }
        val buf = input ?: return
        buf.clear()
        buf.ensureSpaceForWrite(size + FfmpegLibrary.getInputBufferPaddingSize())
        buf.data?.put(data, offset, size)
        buf.timeUs = timeUs
        buf.flip()
        decoder.queueInputBuffer(buf)
        drainOutputs(onOutput)
    }

    fun sendEndOfStream(
        onOutput: (pcm: ByteBuffer, ptsUs: Long, encoding: Int, channels: Int, sampleRate: Int) -> Unit,
    ) {
        drainOutputs(onOutput)
        var input: DecoderInputBuffer? = null
        var retries = 0
        while (input == null && retries < 100) {
            input = decoder.dequeueInputBuffer()
            if (input == null) {
                drainOutputs(onOutput)
                runCatching { Thread.sleep(1L) }
                retries++
            }
        }
        if (input != null) {
            input.clear()
            input.addFlag(C.BUFFER_FLAG_END_OF_STREAM)
            input.flip()
            decoder.queueInputBuffer(input)
        }
        var waitLoops = 0
        while (waitLoops < 100) {
            val (produced, sawEos) = drainOutputsWithEos(onOutput)
            if (sawEos) return
            if (produced == 0) runCatching { Thread.sleep(1L) }
            waitLoops++
        }
    }

    private fun drainOutputs(
        onOutput: (pcm: ByteBuffer, ptsUs: Long, encoding: Int, channels: Int, sampleRate: Int) -> Unit,
    ): Int = drainOutputsWithEos(onOutput).first

    private fun drainOutputsWithEos(
        onOutput: (pcm: ByteBuffer, ptsUs: Long, encoding: Int, channels: Int, sampleRate: Int) -> Unit,
    ): Pair<Int, Boolean> {
        var count = 0
        var sawEos = false
        while (true) {
            val out: SimpleDecoderOutputBuffer = decoder.dequeueOutputBuffer() ?: break
            try {
                if (out.isEndOfStream) {
                    sawEos = true
                } else {
                    val buf = out.data
                    if (buf != null && buf.hasRemaining()) {
                        onOutput(buf, out.timeUs, decoder.encoding, decoder.channelCount, decoder.sampleRate)
                        count++
                    }
                }
            } finally {
                out.release()
            }
        }
        return count to sawEos
    }

    fun flush() {
        decoder.flush()
    }

    fun release() {
        runCatching { decoder.release() }
    }

    companion object {
        fun isAvailable(): Boolean = runCatching { FfmpegLibrary.isAvailable() }.getOrDefault(false)

        fun supportsFormat(mimeType: String?): Boolean =
            !mimeType.isNullOrBlank() &&
                isAvailable() &&
                runCatching { FfmpegLibrary.supportsFormat(mimeType) }.getOrDefault(false)

        fun create(format: Format, outputFloat: Boolean = true): AuraFfmpegDecoderBridge? =
            if (!supportsFormat(format.sampleMimeType)) null
            else runCatching {
                AuraFfmpegDecoderBridge(
                    FfmpegAudioDecoder(
                        format,
                        /* numInputBuffers = */ 4,
                        /* numOutputBuffers = */ 4,
                        /* initialInputBufferSize = */ 65536,
                        /* outputFloat = */ outputFloat,
                    ),
                )
            }.getOrNull()
    }
}
