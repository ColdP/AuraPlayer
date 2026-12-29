package btm.m.auraplayer.audio

import android.os.SystemClock
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.*
import btm.m.auraplayer.auramix.AuraMixAudioEngine
import btm.m.auraplayer.sing.AuraSingEngine
import java.nio.ByteBuffer

@UnstableApi
internal class ProcessingAudioSink(
    sink: AudioSink,
    private val waveform: OutputWaveform? = null,
    private val auraSing: AuraSingEngine? = null,
    private val auraMix: AuraMixAudioEngine? = null,
    smartStyle: () -> SoundStyle? = { null },
    trackGeneration: () -> Long = { 0L },
    onSmartConfig: (DspConfig) -> Unit = {},
    antiClipping: () -> Boolean = { false },
    private val skipSilence: () -> Boolean = { false },
    private val monoDownmix: () -> Boolean = { false },
    private val bypassProcessing: () -> Boolean = { false },
    config: () -> DspConfig,
) : ForwardingAudioSink(sink) {
    // Process before DefaultAudioSink's format conversion, so 24/32-bit sources are not
    // needlessly reduced to 16-bit to enter Media3's integer-only processor chain.
    private val processor = AuraAudioProcessor(config, smartStyle, trackGeneration, onSmartConfig, antiClipping)
    private val silenceSkip = SilenceSkipGate()
    private var pendingInput: ByteBuffer? = null
    private var pendingOutput: ByteBuffer? = null
    private var singScratch: ByteBuffer? = null
    private var readPosition = 0
    private var startPosition = 0
    private var bufferBasePtsUs = 0L
    private var frameSize = 1
    private var chunkBytes = 1
    private var sampleRate = 1
    private var encoding = 0
    private var channels = 1
    private var chunkTimeUs = 0L
    private var configured = false

    // Seamless AuraMix zero-gap handoff state
    private var ptsOffsetUs = 0L
    private var awaitingHandoffFirstBuffer = false
    private var handoffFlushElapsedMs = 0L
    private var seamSinkPtsUs = 0L
    private var lastDownstreamEndPtsUs = Long.MIN_VALUE

    override fun getFormatSupport(format: Format): Int =
        if (format.sampleMimeType == MimeTypes.AUDIO_RAW && format.pcmEncoding in AuraAudioProcessor.encodings && format.channelCount in 1..32 && format.sampleRate in 8000..384000)
            super.getFormatSupport(format) else AudioSink.SINK_FORMAT_UNSUPPORTED
    override fun supportsFormat(format: Format): Boolean = getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED
    override fun getFormatOffloadSupport(format: Format): AudioOffloadSupport = AudioOffloadSupport.Builder().build()

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (awaitingHandoffFirstBuffer) return AudioSink.CURRENT_POSITION_NOT_SET
        val raw = super.getCurrentPositionUs(sourceEnded)
        if (raw == AudioSink.CURRENT_POSITION_NOT_SET) return raw
        return (raw - ptsOffsetUs + silenceSkip.skippedUs(sampleRate)).coerceAtLeast(0L)
    }

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val sameFormat = configured &&
            inputFormat.sampleRate == sampleRate &&
            inputFormat.channelCount == channels &&
            inputFormat.pcmEncoding == encoding
        if (awaitingHandoffFirstBuffer && sameFormat) {
            // Keep the running AudioTrack / USB stream alive across Track A -> Track B handoff!
            pendingInput = null
            pendingOutput = null
            return
        }
        if (awaitingHandoffFirstBuffer) {
            // Format changed across tracks: fall back to a clean flush + 20 ms cosine de-click fade-in.
            awaitingHandoffFirstBuffer = false
            ptsOffsetUs = 0L
            lastDownstreamEndPtsUs = Long.MIN_VALUE
            auraMix?.onHandoffFormatChanged()
            super.flush()
        } else {
            ptsOffsetUs = 0L
            lastDownstreamEndPtsUs = Long.MIN_VALUE
        }
        try { processor.configure(AudioProcessor.AudioFormat(inputFormat)) }
        catch (error: AudioProcessor.UnhandledAudioFormatException) { throw AudioSink.ConfigurationException(error, inputFormat) }
        processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        frameSize = AudioProcessor.AudioFormat(inputFormat).bytesPerFrame
        sampleRate = inputFormat.sampleRate
        encoding = inputFormat.pcmEncoding
        channels = inputFormat.channelCount
        waveform?.reset()
        silenceSkip.reset()
        chunkBytes = (sampleRate / 100).coerceAtLeast(1) * frameSize
        configured = true
        pendingInput = null; pendingOutput = null
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
    }

    override fun handleDiscontinuity() {
        auraSing?.onAudioSinkDiscontinuity()
        super.handleDiscontinuity()
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (pendingInput == null) {
            if (!buffer.hasRemaining()) return true
            require(buffer.remaining() % frameSize == 0) { "PCM_FRAME_ALIGNMENT" }

            var basePtsUs = presentationTimeUs
            if (awaitingHandoffFirstBuffer) {
                val elapsed = SystemClock.elapsedRealtime() - handoffFlushElapsedMs
                if (elapsed > HANDOFF_WATCHDOG_MS) {
                    awaitingHandoffFirstBuffer = false
                    ptsOffsetUs = 0L
                    lastDownstreamEndPtsUs = Long.MIN_VALUE
                    auraMix?.onSinkReset()
                    super.flush()
                } else {
                    val chunkFrames = (buffer.remaining() / frameSize).coerceAtLeast(1)
                    val skipFrames = auraMix?.alignHandoff(presentationTimeUs, sampleRate, chunkFrames) ?: 0
                    val skipBytes = skipFrames * frameSize
                    if (skipBytes >= buffer.remaining()) {
                        // Entire buffer was pre-roll before our exact bridge handoff timestamp.
                        buffer.position(buffer.limit())
                        return true
                    }
                    val alignedPtsUs = presentationTimeUs + (skipFrames.toLong() * 1_000_000L) / sampleRate.coerceAtLeast(1)
                    basePtsUs = alignedPtsUs
                    ptsOffsetUs = seamSinkPtsUs - alignedPtsUs
                    awaitingHandoffFirstBuffer = false
                    if (skipBytes > 0) {
                        buffer.position(buffer.position() + skipBytes)
                    }
                }
            }

            pendingInput = buffer
            readPosition = buffer.position()
            startPosition = readPosition
            bufferBasePtsUs = basePtsUs
        }
        check(pendingInput === buffer) { "AudioSink input changed before consumption" }
        while (readPosition < buffer.limit() || pendingOutput != null) {
            if (pendingOutput == null) {
                // Only process what AudioTrack is about to receive. A decoder may return seconds
                // of PCM in one buffer; pending backpressure must not freeze all of it to old EQ.
                val end = readPosition + minOf(chunkBytes, buffer.limit() - readPosition)
                val chunk = buffer.duplicate().apply { position(readPosition); limit(end) }
                chunkTimeUs = bufferBasePtsUs + (readPosition - startPosition).toLong() / frameSize * 1_000_000 / sampleRate
                val needCopyForSing = auraSing != null && auraSing.isAudioMixingActive
                val needCopyForMix = auraMix != null && auraMix.isAudioMixingActive
                val inputForProcessor = if (needCopyForSing || needCopyForMix) {
                    val len = chunk.remaining()
                    var scratch = singScratch
                    if (scratch == null || scratch.capacity() < len) {
                        scratch = ByteBuffer.allocateDirect(len)
                        singScratch = scratch
                    }
                    scratch.clear()
                    scratch.put(chunk)
                    scratch.flip()
                    if (needCopyForSing) {
                        auraSing!!.processAudioChunk(scratch, chunkTimeUs, encoding, channels, sampleRate)
                    }
                    if (needCopyForMix) {
                        auraMix!!.processAudioChunk(scratch, chunkTimeUs, encoding, channels, sampleRate)
                    }
                    scratch
                } else {
                    auraSing?.processAudioChunk(chunk, chunkTimeUs, encoding, channels, sampleRate)
                    auraMix?.processAudioChunk(chunk, chunkTimeUs, encoding, channels, sampleRate)
                    chunk
                }
                val bypass = bypassProcessing()
                if (bypass) {
                    waveform?.offer(chunk, encoding, channels, sampleRate)
                    pendingOutput = chunk
                    readPosition = end
                } else {
                    processor.queueInput(inputForProcessor)
                    pendingOutput = processor.output
                    val processed = pendingOutput!!
                    if (monoDownmix() && channels >= 2) {
                        downmixPcmToMono(processed, encoding, channels)
                    }
                    val mixActive = auraMix?.isAudioMixingActive == true
                    if (skipSilence() && !mixActive && silenceSkip.shouldDrop(processed, encoding, channels, sampleRate)) {
                        pendingOutput = null
                        readPosition = end
                        continue
                    }
                    waveform?.offer(processed, encoding, channels, sampleRate)
                    readPosition = end
                }
            }
            val outBuf = pendingOutput!!
            val outFrames = outBuf.remaining() / frameSize.coerceAtLeast(1)
            val downstreamPtsUs = chunkTimeUs + ptsOffsetUs
            // Preserve the same processed chunk and timestamp across partial AudioTrack writes.
            if (!super.handleBuffer(outBuf, downstreamPtsUs, encodedAccessUnitCount)) return false
            lastDownstreamEndPtsUs = downstreamPtsUs + (outFrames.toLong() * 1_000_000L) / sampleRate.coerceAtLeast(1)
            pendingOutput = null
        }
        buffer.position(buffer.limit())
        pendingInput = null; pendingOutput = null
        return true
    }

    override fun flush() {
        if (auraMix?.shouldSuppressFlushForHandoff(lastDownstreamEndPtsUs) == true) {
            auraMix.onHandoffFlushBoundary()
            pendingInput = null
            pendingOutput = null
            awaitingHandoffFirstBuffer = true
            seamSinkPtsUs = lastDownstreamEndPtsUs
            handoffFlushElapsedMs = SystemClock.elapsedRealtime()
            return
        }
        ptsOffsetUs = 0L
        awaitingHandoffFirstBuffer = false
        lastDownstreamEndPtsUs = Long.MIN_VALUE
        waveform?.reset()
        silenceSkip.reset()
        auraSing?.onAudioSinkFlush()
        auraMix?.onSinkReset()
        pendingInput = null; pendingOutput = null
        if (configured) processor.flush(AudioProcessor.StreamMetadata.DEFAULT)
        super.flush()
    }

    override fun reset() {
        ptsOffsetUs = 0L
        awaitingHandoffFirstBuffer = false
        lastDownstreamEndPtsUs = Long.MIN_VALUE
        waveform?.reset()
        silenceSkip.reset()
        auraSing?.onAudioSinkFlush()
        auraMix?.onSinkReset()
        pendingInput = null; pendingOutput = null; configured = false
        processor.reset(); super.reset()
    }

    companion object {
        private const val HANDOFF_WATCHDOG_MS = 3_000L
    }
}
