package btm.m.auraplayer.audio

import androidx.media3.common.C
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

/**
 * Drops long silent PCM stretches while keeping a short pad so consonants and fade-ins survive.
 * Callers must add [skippedFrames] back into the reported playback position.
 */
internal class SilenceSkipGate(
    private val peakThreshold: Float = 0.012f,
    private val minSilenceMs: Int = 700,
    private val keepPadMs: Int = 140,
) {
    var skippedFrames: Long = 0L
        private set
    private var silentFrames = 0
    private var sampleRate = 0

    fun reset() {
        skippedFrames = 0L
        silentFrames = 0
        sampleRate = 0
    }

    fun shouldDrop(
        pcm: ByteBuffer,
        encoding: Int,
        channels: Int,
        sampleRate: Int,
    ): Boolean {
        val frames = frameCount(pcm, encoding, channels)
        if (frames <= 0) return false
        if (this.sampleRate != sampleRate) {
            this.sampleRate = sampleRate.coerceAtLeast(1)
            silentFrames = 0
        }
        val peak = peakAmplitude(pcm, encoding, channels)
        if (peak >= peakThreshold) {
            silentFrames = 0
            return false
        }
        silentFrames += frames
        val minSilenceFrames = msToFrames(minSilenceMs)
        val padFrames = msToFrames(keepPadMs)
        if (silentFrames <= minSilenceFrames + padFrames) return false
        skippedFrames += frames.toLong()
        return true
    }

    fun skippedMs(sampleRate: Int = this.sampleRate): Long {
        val rate = sampleRate.coerceAtLeast(1)
        return skippedFrames * 1000L / rate
    }

    fun skippedUs(sampleRate: Int = this.sampleRate): Long {
        val rate = sampleRate.coerceAtLeast(1)
        return skippedFrames * 1_000_000L / rate
    }

    private fun msToFrames(ms: Int): Int =
        ((sampleRate.coerceAtLeast(1) * ms) / 1000).coerceAtLeast(1)

    private fun frameCount(pcm: ByteBuffer, encoding: Int, channels: Int): Int {
        val bytesPerSample = bytesPerSample(encoding)
        val frameSize = bytesPerSample * channels.coerceAtLeast(1)
        if (frameSize <= 0) return 0
        return pcm.remaining() / frameSize
    }

    private fun peakAmplitude(pcm: ByteBuffer, encoding: Int, channels: Int): Float {
        val dup = pcm.duplicate().order(byteOrder(encoding))
        val channelCount = channels.coerceAtLeast(1)
        val bytesPerSample = bytesPerSample(encoding)
        val frameSize = bytesPerSample * channelCount
        if (frameSize <= 0 || dup.remaining() < frameSize) return 0f
        var peak = 0f
        val frames = dup.remaining() / frameSize
        val step = max(1, frames / 48)
        var frame = 0
        while (frame < frames && dup.remaining() >= frameSize) {
            var framePeak = 0f
            repeat(channelCount) {
                framePeak = max(framePeak, abs(readSample(dup, encoding)))
            }
            peak = max(peak, framePeak)
            if (peak >= peakThreshold) return peak
            val skipFrames = step - 1
            val skipBytes = skipFrames * frameSize
            if (skipBytes > 0 && dup.remaining() >= skipBytes) dup.position(dup.position() + skipBytes)
            frame += step
        }
        return peak
    }

    private fun readSample(buffer: ByteBuffer, encoding: Int): Float = when (encoding) {
        C.ENCODING_PCM_8BIT -> ((buffer.get().toInt() and 255) - 128) / 128f
        C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> buffer.short / 32768f
        C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> {
            val b0 = buffer.get().toInt()
            val b1 = buffer.get().toInt()
            val b2 = buffer.get().toInt()
            val value = if (encoding == C.ENCODING_PCM_24BIT_BIG_ENDIAN) {
                ((b0 and 255) shl 16) or ((b1 and 255) shl 8) or (b2 and 255)
            } else {
                ((b2 and 255) shl 16) or ((b1 and 255) shl 8) or (b0 and 255)
            }
            val signed = if (value and 0x800000 != 0) value or -0x1000000 else value
            signed / 8388608f
        }
        C.ENCODING_PCM_FLOAT -> buffer.float.let { if (it.isFinite()) it else 0f }
        else -> buffer.int / 2147483648f
    }

    private fun bytesPerSample(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_8BIT -> 1
        C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 2
        C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 3
        else -> 4
    }

    private fun byteOrder(encoding: Int): ByteOrder = when (encoding) {
        C.ENCODING_PCM_16BIT_BIG_ENDIAN,
        C.ENCODING_PCM_24BIT_BIG_ENDIAN,
        C.ENCODING_PCM_32BIT_BIG_ENDIAN,
        -> ByteOrder.BIG_ENDIAN
        else -> ByteOrder.LITTLE_ENDIAN
    }
}

internal fun downmixPcmToMono(pcm: ByteBuffer, encoding: Int, channels: Int) {
    if (channels < 2 || !pcm.hasRemaining()) return
    val order = when (encoding) {
        C.ENCODING_PCM_16BIT_BIG_ENDIAN,
        C.ENCODING_PCM_24BIT_BIG_ENDIAN,
        C.ENCODING_PCM_32BIT_BIG_ENDIAN,
        -> ByteOrder.BIG_ENDIAN
        else -> ByteOrder.LITTLE_ENDIAN
    }
    val buffer = pcm.duplicate().order(order)
    val start = pcm.position()
    pcm.order(order)
    when (encoding) {
        C.ENCODING_PCM_8BIT -> {
            while (buffer.remaining() >= channels) {
                var sum = 0
                repeat(channels) { sum += (buffer.get().toInt() and 255) }
                val mixed = (sum / channels).coerceIn(0, 255).toByte()
                repeat(channels) { pcm.put(mixed) }
            }
        }
        C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> {
            while (buffer.remaining() >= channels * 2) {
                var sum = 0
                repeat(channels) { sum += buffer.short.toInt() }
                val mixed = (sum / channels).coerceIn(-32768, 32767).toShort()
                repeat(channels) { pcm.putShort(mixed) }
            }
        }
        C.ENCODING_PCM_FLOAT -> {
            while (buffer.remaining() >= channels * 4) {
                var sum = 0f
                repeat(channels) { sum += buffer.float.let { if (it.isFinite()) it else 0f } }
                val mixed = sum / channels
                repeat(channels) { pcm.putFloat(mixed) }
            }
        }
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> {
            while (buffer.remaining() >= channels * 4) {
                var sum = 0L
                repeat(channels) { sum += buffer.int.toLong() }
                val mixed = (sum / channels).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                repeat(channels) { pcm.putInt(mixed) }
            }
        }
        else -> {
            // 24-bit: average in integer space and rewrite every channel.
            val bytesPerSample = 3
            while (buffer.remaining() >= channels * bytesPerSample) {
                var sum = 0
                repeat(channels) {
                    val b0 = buffer.get().toInt()
                    val b1 = buffer.get().toInt()
                    val b2 = buffer.get().toInt()
                    val value = if (encoding == C.ENCODING_PCM_24BIT_BIG_ENDIAN) {
                        ((b0 and 255) shl 16) or ((b1 and 255) shl 8) or (b2 and 255)
                    } else {
                        ((b2 and 255) shl 16) or ((b1 and 255) shl 8) or (b0 and 255)
                    }
                    sum += if (value and 0x800000 != 0) value or -0x1000000 else value
                }
                val mixed = (sum / channels).coerceIn(-8388608, 8388607)
                repeat(channels) {
                    if (encoding == C.ENCODING_PCM_24BIT_BIG_ENDIAN) {
                        pcm.put((mixed shr 16).toByte())
                        pcm.put((mixed shr 8).toByte())
                        pcm.put(mixed.toByte())
                    } else {
                        pcm.put(mixed.toByte())
                        pcm.put((mixed shr 8).toByte())
                        pcm.put((mixed shr 16).toByte())
                    }
                }
            }
        }
    }
    pcm.position(start)
}
