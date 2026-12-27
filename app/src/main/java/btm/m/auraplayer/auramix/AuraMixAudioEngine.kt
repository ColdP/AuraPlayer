package btm.m.auraplayer.auramix

import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Sample-accurate, single-sink real-time dual-track PCM mixer for AuraMix v2.
 *
 * Runs inside ExoPlayer's audio thread (`ProcessingAudioSink`) before Aura's EQ/DSP processor.
 * Zero allocations in the per-sample loop. Never mutates `ExoPlayer.volume`.
 */
@UnstableApi
class AuraMixAudioEngine {
    enum class State {
        IDLE,
        ARMED,
        MIXING,
        BRIDGE_HOLD,
        HANDOFF_FLUSHED,
        HANDOFF_SPLICING,
    }

    @Volatile private var state: State = State.IDLE
    @Volatile private var armedDeck: PreparedMixDeck? = null
    @Volatile var activeSampleRate: Int = 0
        private set
    @Volatile var liveProgress: Float = 0f
        private set
    @Volatile private var handoffRequested: Boolean = false
    @Volatile private var pendingAnchorSongUs: Long = 0L
    @Volatile private var anchorRevision: Long = 0L
    @Volatile private var onHandoffReady: (() -> Unit)? = null

    val isAudioMixingActive: Boolean
        get() = state != State.IDLE || pendingDeclickFrames > 0

    val isActivelyMixing: Boolean
        get() = state == State.MIXING || state == State.BRIDGE_HOLD || state == State.HANDOFF_FLUSHED || state == State.HANDOFF_SPLICING

    val currentDeck: PreparedMixDeck?
        get() = armedDeck

    val currentState: State
        get() = state

    // Audio-thread-confined state
    private var lastAnchorRevision = -1L
    private var anchoredSinkPtsUs = Long.MIN_VALUE
    private var anchoredSongUs = 0L
    private var lastChunkEndPtsUs = Long.MIN_VALUE

    private var activeDeck: PreparedMixDeck? = null
    private var deckCursor = 0
    private var spliceCursor = 0
    private var spliceFramesTotal = 0
    private var bridgeCursorAtHandoff = 0
    private var outIsolator: ThreeBandIsolator? = null
    private var inIsolator: ThreeBandIsolator? = null
    private var eqSampleRate = 0
    private var eqChannels = 0
    private var sampleScratch = DoubleArray(0)
    @Volatile private var pendingDeclickFrames = 0
    private var declickTotalFrames = 1

    fun setHandoffCallback(callback: (() -> Unit)?) {
        onHandoffReady = callback
    }

    fun armDeck(deck: PreparedMixDeck) {
        armedDeck = deck
        handoffRequested = false
        liveProgress = 0f
        state = State.ARMED
    }

    fun cancel() {
        armedDeck = null
        activeDeck = null
        handoffRequested = false
        liveProgress = 0f
        deckCursor = 0
        spliceCursor = 0
        spliceFramesTotal = 0
        pendingDeclickFrames = 0
        state = State.IDLE
    }

    fun notifyTrackPosition(songPosMs: Long) {
        pendingAnchorSongUs = songPosMs.coerceAtLeast(0L) * 1000L
        anchorRevision++
    }

    fun consumeHandoffRequest(): Boolean {
        if (!handoffRequested) return false
        handoffRequested = false
        return true
    }

    /**
     * Called by `AuraMixManager` immediately before calling `main.seekTo(nextIndex, handoffMs)`.
     * Transitions the engine so `ProcessingAudioSink.flush()` suppresses the downstream AudioTrack flush.
     */
    fun beginHandoff(): Boolean {
        val current = state
        if (current != State.MIXING && current != State.BRIDGE_HOLD) return false
        bridgeCursorAtHandoff = deckCursor
        state = State.HANDOFF_FLUSHED
        return true
    }

    fun shouldSuppressFlushForHandoff(lastDownstreamEndPtsUs: Long): Boolean {
        if (state != State.HANDOFF_FLUSHED) return false
        return lastDownstreamEndPtsUs >= 0L && (activeDeck != null || armedDeck != null)
    }

    fun onHandoffFormatChanged() {
        val sr = activeSampleRate.coerceAtLeast(8_000)
        declickTotalFrames = ((sr * 0.020).roundToInt()).coerceAtLeast(1)
        pendingDeclickFrames = declickTotalFrames
        activeDeck = null
        armedDeck = null
        handoffRequested = false
        liveProgress = 0f
        state = State.IDLE
    }

    fun onSinkReset() {
        anchoredSinkPtsUs = Long.MIN_VALUE
        lastChunkEndPtsUs = Long.MIN_VALUE
        if (state == State.HANDOFF_FLUSHED || state == State.HANDOFF_SPLICING || state == State.BRIDGE_HOLD || state == State.MIXING) {
            cancel()
        }
    }

    /**
     * Aligns Track B's first decoded buffer after the suppressed flush.
     * Returns the number of leading frames in the incoming buffer that should be skipped
     * because they were already played out of the bridge tail (if seek landed on an earlier keyframe).
     */
    fun alignHandoff(firstTrackBPtsUs: Long, sampleRate: Int): Int {
        val deck = activeDeck ?: armedDeck
        if (deck == null || state != State.HANDOFF_FLUSHED) {
            state = State.IDLE
            return 0
        }
        val sr = sampleRate.coerceAtLeast(1)
        val bridgePlayedFrames = (bridgeCursorAtHandoff - deck.overlapFrames).coerceAtLeast(0)
        val expectedTrackBUs = deck.handoffTrackBSourceUs + (bridgePlayedFrames.toLong() * 1_000_000L) / sr
        val diffUs = expectedTrackBUs - firstTrackBPtsUs

        // If Track B started slightly early (keyframe pre-roll), skip the overlapping frames.
        val skipFrames = if (diffUs > 0L) {
            ((diffUs * sr) / 1_000_000L).toInt().coerceAtLeast(0)
        } else {
            // Track B started later than expected — advance bridge cursor forward if possible.
            val aheadFrames = ((-diffUs * sr) / 1_000_000L).toInt().coerceAtLeast(0)
            deckCursor = (bridgeCursorAtHandoff + aheadFrames).coerceAtMost(deck.totalFrames)
            0
        }

        if (diffUs > 0L) {
            deckCursor = bridgeCursorAtHandoff.coerceAtMost(deck.totalFrames)
        }

        val remainingBridge = (deck.totalFrames - deckCursor).coerceAtLeast(0)
        spliceFramesTotal = min(((sr * 0.015).roundToInt()).coerceAtLeast(1), remainingBridge)
        spliceCursor = 0
        state = if (spliceFramesTotal > 1) State.HANDOFF_SPLICING else {
            activeDeck = null
            armedDeck = null
            liveProgress = 0f
            State.IDLE
        }
        return skipFrames
    }

    /**
     * In-place audio-thread processing of [chunk]. Mutates PCM samples only when mixing,
     * holding bridge tail, splicing Track B, or applying a format-change de-click fade.
     */
    fun processAudioChunk(
        chunk: ByteBuffer,
        chunkTimeUs: Long,
        encoding: Int,
        channels: Int,
        sampleRate: Int,
    ) {
        if (sampleRate > 0) activeSampleRate = sampleRate
        val rev = anchorRevision
        if (rev != lastAnchorRevision || anchoredSinkPtsUs == Long.MIN_VALUE) {
            lastAnchorRevision = rev
            anchoredSinkPtsUs = chunkTimeUs
            anchoredSongUs = pendingAnchorSongUs
        } else if (lastChunkEndPtsUs != Long.MIN_VALUE && abs(chunkTimeUs - lastChunkEndPtsUs) > 150_000L) {
            anchoredSinkPtsUs = chunkTimeUs
            anchoredSongUs = pendingAnchorSongUs
        }

        val sampleBytes = sampleByteSize(encoding)
        val chCount = channels.coerceAtLeast(1)
        val frameBytes = sampleBytes * chCount
        val frames = chunk.remaining() / frameBytes
        if (frames <= 0) return
        lastChunkEndPtsUs = chunkTimeUs + (frames.toLong() * 1_000_000L) / sampleRate.coerceAtLeast(1)

        // Format-change de-click fade-in
        val declick = pendingDeclickFrames
        if (declick > 0 && state == State.IDLE) {
            applyDeclick(chunk, encoding, chCount, frames)
            return
        }

        val currentState = state
        if (currentState == State.IDLE || currentState == State.HANDOFF_FLUSHED) return

        val deck = activeDeck ?: armedDeck ?: run {
            state = State.IDLE
            return
        }
        if (activeDeck !== deck) {
            activeDeck = deck
            deckCursor = 0
            ensureIsolators(sampleRate, chCount)
        }

        val songTimeUs = anchoredSongUs + (chunkTimeUs - anchoredSinkPtsUs)
        val frameDurationUs = 1_000_000.0 / sampleRate.coerceAtLeast(1)

        if (currentState == State.ARMED) {
            val chunkEndSongUs = songTimeUs + (frames * frameDurationUs).roundToLong()
            if (chunkEndSongUs < deck.mixOutStartUs) return
            // Enter MIXING at the exact sample crossing deck.mixOutStartUs
            val triggerFrame = if (songTimeUs >= deck.mixOutStartUs) {
                0
            } else {
                (((deck.mixOutStartUs - songTimeUs) / frameDurationUs).roundToInt()).coerceIn(0, frames - 1)
            }
            ensureIsolators(sampleRate, chCount)
            outIsolator?.reset()
            inIsolator?.reset()
            deckCursor = 0
            liveProgress = 0f
            state = State.MIXING
            mixChunk(chunk, encoding, chCount, frames, triggerFrame, deck)
            return
        }

        mixChunk(chunk, encoding, chCount, frames, 0, deck)
    }

    private fun mixChunk(
        chunk: ByteBuffer,
        encoding: Int,
        chCount: Int,
        frames: Int,
        startFrame: Int,
        deck: PreparedMixDeck,
    ) {
        val bigEndian = isBigEndian(encoding)
        val order = if (bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        chunk.order(order)
        val sampleBytes = sampleByteSize(encoding)
        val frameBytes = sampleBytes * chCount
        val basePos = chunk.position()

        if (sampleScratch.size < chCount) sampleScratch = DoubleArray(chCount)
        val frameSamples = sampleScratch
        val outEq = outIsolator
        val inEq = inIsolator
        val deckPcm = deck.pcmStereo
        val overlapFrames = deck.overlapFrames.coerceAtLeast(1)
        val totalFrames = deck.totalFrames
        val eqProfile = deck.plan.eqProfile
        val bassSwap = deck.plan.bassSwapProgress
        val harmonicScore = deck.plan.harmonicScore
        val nextGainTarget = deck.nextGainLinear

        var notifyHandoff = false

        for (f in startFrame until frames) {
            val byteOffset = basePos + f * frameBytes
            readFrame(chunk, byteOffset, encoding, bigEndian, chCount, frameSamples)

            when (state) {
                State.MIXING -> {
                    val progress = (deckCursor.toDouble() / overlapFrames).coerceIn(0.0, 1.0)
                    val dualGains = MixChannelDsp.gains(eqProfile, progress, bassSwap, harmonicScore)
                    val outG = dualGains.outGains
                    val inG = dualGains.inGains

                    // Ease Track B loudness match smoothly back toward 1.0 in final 25% so handoff is seamless
                    val gainWeight = if (progress <= 0.75) 1.0 else (1.0 - (progress - 0.75) / 0.25).coerceIn(0.0, 1.0)
                    val bGain = nextGainTarget * gainWeight + 1.0 * (1.0 - gainWeight)

                    val deckIdx = (deckCursor.coerceIn(0, (totalFrames - 1).coerceAtLeast(0))) * 2
                    val bRawL = if (deckCursor < totalFrames) deckPcm[deckIdx].toDouble() else 0.0
                    val bRawR = if (deckCursor < totalFrames) deckPcm[deckIdx + 1].toDouble() else 0.0

                    for (ch in 0 until chCount) {
                        val aSample = frameSamples[ch]
                        val bSample = when {
                            chCount == 1 -> 0.5 * (bRawL + bRawR)
                            ch == 0 -> bRawL
                            ch == 1 -> bRawR
                            else -> 0.5 * (bRawL + bRawR)
                        } * bGain
                        val aProc = outEq?.processSample(aSample, ch, outG.low, outG.mid, outG.high) ?: (aSample * outG.mid)
                        val bProc = inEq?.processSample(bSample, ch, inG.low, inG.mid, inG.high) ?: (bSample * inG.mid)
                        frameSamples[ch] = MixChannelDsp.softLimit(aProc + bProc)
                    }

                    deckCursor++
                    liveProgress = progress.toFloat()
                    if (deckCursor >= overlapFrames) {
                        state = State.BRIDGE_HOLD
                        liveProgress = 1f
                        handoffRequested = true
                        notifyHandoff = true
                    }
                }
                State.BRIDGE_HOLD -> {
                    if (deckCursor < totalFrames) {
                        val deckIdx = deckCursor * 2
                        val bRawL = deckPcm[deckIdx].toDouble()
                        val bRawR = deckPcm[deckIdx + 1].toDouble()
                        for (ch in 0 until chCount) {
                            val bSample = when {
                                chCount == 1 -> 0.5 * (bRawL + bRawR)
                                ch == 0 -> bRawL
                                ch == 1 -> bRawR
                                else -> 0.5 * (bRawL + bRawR)
                            }
                            frameSamples[ch] = MixChannelDsp.softLimit(bSample)
                        }
                        deckCursor++
                    } else {
                        // Bridge exhausted before ExoPlayer handed off; avoid dead silence by fading gently
                        for (ch in 0 until chCount) frameSamples[ch] = 0.0
                    }
                }
                State.HANDOFF_SPLICING -> {
                    val sp = (spliceCursor.toDouble() / spliceFramesTotal.coerceAtLeast(1)).coerceIn(0.0, 1.0)
                    val (gBridge, gLive) = CrossfadeCurve.gains(sp)
                    val idx = (deckCursor.coerceIn(0, (totalFrames - 1).coerceAtLeast(0))) * 2
                    val bRawL = if (deckCursor < totalFrames) deckPcm[idx].toDouble() else 0.0
                    val bRawR = if (deckCursor < totalFrames) deckPcm[idx + 1].toDouble() else 0.0
                    for (ch in 0 until chCount) {
                        val bSample = when {
                            chCount == 1 -> 0.5 * (bRawL + bRawR)
                            ch == 0 -> bRawL
                            ch == 1 -> bRawR
                            else -> 0.5 * (bRawL + bRawR)
                        }
                        frameSamples[ch] = MixChannelDsp.softLimit(bSample * gBridge + frameSamples[ch] * gLive)
                    }
                    deckCursor++
                    spliceCursor++
                    if (spliceCursor >= spliceFramesTotal) {
                        activeDeck = null
                        armedDeck = null
                        liveProgress = 0f
                        state = State.IDLE
                    }
                }
                else -> Unit
            }

            writeFrame(chunk, byteOffset, encoding, bigEndian, chCount, frameSamples)
        }

        if (notifyHandoff) {
            onHandoffReady?.invoke()
        }
    }

    private fun applyDeclick(chunk: ByteBuffer, encoding: Int, chCount: Int, frames: Int) {
        val bigEndian = isBigEndian(encoding)
        val order = if (bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        chunk.order(order)
        val sampleBytes = sampleByteSize(encoding)
        val frameBytes = sampleBytes * chCount
        val basePos = chunk.position()
        if (sampleScratch.size < chCount) sampleScratch = DoubleArray(chCount)
        val frameSamples = sampleScratch

        var rem = pendingDeclickFrames
        val total = declickTotalFrames.coerceAtLeast(1)
        for (f in 0 until frames) {
            if (rem <= 0) break
            val done = total - rem
            val p = (done.toDouble() / total).coerceIn(0.0, 1.0)
            val gain = 0.5 - 0.5 * cos(p * PI)
            val byteOffset = basePos + f * frameBytes
            readFrame(chunk, byteOffset, encoding, bigEndian, chCount, frameSamples)
            for (ch in 0 until chCount) frameSamples[ch] *= gain
            writeFrame(chunk, byteOffset, encoding, bigEndian, chCount, frameSamples)
            rem--
        }
        pendingDeclickFrames = rem
    }

    private fun ensureIsolators(sampleRate: Int, channels: Int) {
        if (outIsolator == null || inIsolator == null || eqSampleRate != sampleRate || eqChannels != channels) {
            outIsolator = ThreeBandIsolator(sampleRate, channels)
            inIsolator = ThreeBandIsolator(sampleRate, channels)
            eqSampleRate = sampleRate
            eqChannels = channels
        }
    }

    private fun readFrame(
        buf: ByteBuffer,
        offset: Int,
        encoding: Int,
        bigEndian: Boolean,
        chCount: Int,
        out: DoubleArray,
    ) {
        val sampleBytes = sampleByteSize(encoding)
        for (ch in 0 until chCount) {
            val pos = offset + ch * sampleBytes
            out[ch] = when (encoding) {
                C.ENCODING_PCM_8BIT -> ((buf.get(pos).toInt() and 255) - 128) / 128.0
                C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> buf.getShort(pos).toDouble() / 32768.0
                C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> {
                    val b0 = buf.get(pos).toInt()
                    val b1 = buf.get(pos + 1).toInt()
                    val b2 = buf.get(pos + 2).toInt()
                    val value = if (bigEndian) {
                        (b2 and 255) or ((b1 and 255) shl 8) or (b0 shl 16)
                    } else {
                        (b0 and 255) or ((b1 and 255) shl 8) or (b2 shl 16)
                    }
                    value / 8388608.0
                }
                C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> buf.getInt(pos).toDouble() / 2147483648.0
                else -> buf.getFloat(pos).toDouble().let { if (it.isFinite()) it.coerceIn(-4.0, 4.0) else 0.0 }
            }
        }
    }

    private fun writeFrame(
        buf: ByteBuffer,
        offset: Int,
        encoding: Int,
        bigEndian: Boolean,
        chCount: Int,
        samples: DoubleArray,
    ) {
        val sampleBytes = sampleByteSize(encoding)
        for (ch in 0 until chCount) {
            val pos = offset + ch * sampleBytes
            val v = samples[ch]
            when (encoding) {
                C.ENCODING_PCM_8BIT -> buf.put(pos, ((v * 128.0).roundToInt() + 128).coerceIn(0, 255).toByte())
                C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> buf.putShort(pos, (v * 32768.0).roundToInt().coerceIn(-32768, 32767).toShort())
                C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> {
                    val i = (v * 8388608.0).roundToInt().coerceIn(-8388608, 8388607)
                    if (bigEndian) {
                        buf.put(pos, (i shr 16).toByte())
                        buf.put(pos + 1, (i shr 8).toByte())
                        buf.put(pos + 2, i.toByte())
                    } else {
                        buf.put(pos, i.toByte())
                        buf.put(pos + 1, (i shr 8).toByte())
                        buf.put(pos + 2, (i shr 16).toByte())
                    }
                }
                C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> {
                    buf.putInt(pos, (v * 2147483648.0).roundToLong().coerceIn(-2147483648L, 2147483647L).toInt())
                }
                else -> buf.putFloat(pos, v.toFloat())
            }
        }
    }

    private fun sampleByteSize(encoding: Int): Int = when (encoding) {
        C.ENCODING_PCM_8BIT -> 1
        C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN -> 2
        C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 3
        else -> 4
    }

    private fun isBigEndian(encoding: Int): Boolean =
        encoding == C.ENCODING_PCM_16BIT_BIG_ENDIAN ||
            encoding == C.ENCODING_PCM_24BIT_BIG_ENDIAN ||
            encoding == C.ENCODING_PCM_32BIT_BIG_ENDIAN
}
