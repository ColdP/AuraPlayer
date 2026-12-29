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
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sqrt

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
        HANDOFF_PENDING,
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
        get() = state == State.MIXING ||
            state == State.BRIDGE_HOLD ||
            state == State.HANDOFF_PENDING ||
            state == State.HANDOFF_FLUSHED ||
            state == State.HANDOFF_SPLICING

    val isHandoffInProgress: Boolean
        get() = state == State.HANDOFF_PENDING ||
            state == State.HANDOFF_FLUSHED ||
            state == State.HANDOFF_SPLICING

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
    private var spliceDeckPos = 0.0
    private var spliceDeckStep = 1.0
    private var bridgeCursorAtHandoff = 0
    private var outIsolator: ThreeBandIsolator? = null
    private var inIsolator: ThreeBandIsolator? = null
    private var outSweepFilter: SweepingDjFilter? = null
    private var inSweepFilter: SweepingDjFilter? = null
    private var echoTail: BeatSyncEchoTail? = null
    private var loudnessLeveler: AutoMixLoudnessLeveler? = null
    private var prewarmRmsSq = 0.0
    private var prewarmSamples = 0L
    private var outIsolatorWarmed = false
    private var mixEntryRampFrames = 1
    private var mixExitRampFrames = 1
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
        outIsolatorWarmed = false
        prewarmRmsSq = 0.0
        prewarmSamples = 0L
        state = State.ARMED
    }

    /**
     * Returns visual transition progress compensated for downstream audio buffering latency
     * so cover/metadata crossfade lines up with what the listener actually hears.
     */
    fun visualProgress(outputLatencyMs: Long): Float {
        val deck = activeDeck ?: armedDeck ?: return liveProgress.coerceIn(0f, 1f)
        val current = state
        if (current == State.MIXING ||
            current == State.BRIDGE_HOLD ||
            current == State.HANDOFF_PENDING ||
            current == State.HANDOFF_FLUSHED ||
            current == State.HANDOFF_SPLICING
        ) {
            val sr = activeSampleRate.coerceAtLeast(deck.sampleRate.coerceAtLeast(8_000))
            val lagFrames = ((outputLatencyMs.coerceIn(0L, 1_200L) * sr) / 1000L).toInt()
            return ((deckCursor - lagFrames).coerceAtLeast(0).toDouble() / deck.overlapFrames.coerceAtLeast(1))
                .toFloat()
                .coerceIn(0f, 1f)
        }
        return liveProgress.coerceIn(0f, 1f)
    }

    /**
     * Breaks out of an extended pre-roll skip loop by splicing immediately from the current
     * bridge position so the audio worker thread never starves the output stream.
     */
    fun forceStartSpliceAtCurrentPosition(sampleRate: Int) {
        val deck = activeDeck ?: armedDeck ?: run {
            state = State.IDLE
            return
        }
        val deckSr = deck.sampleRate.coerceAtLeast(1)
        val liveSr = sampleRate.coerceAtLeast(1)
        deckCursor = bridgeCursorAtHandoff.coerceAtMost(deck.totalFrames)
        spliceDeckPos = deckCursor.toDouble()
        spliceDeckStep = deckSr.toDouble() / liveSr.toDouble()
        val remainingLiveSpliceFrames = ((deck.totalFrames - deckCursor).coerceAtLeast(0) / spliceDeckStep).toInt()
        spliceFramesTotal = min(((liveSr * 0.035).roundToInt()).coerceAtLeast(1), remainingLiveSpliceFrames)
        spliceCursor = 0
        state = if (spliceFramesTotal > 1) {
            State.HANDOFF_SPLICING
        } else {
            activeDeck = null
            armedDeck = null
            outIsolatorWarmed = false
            liveProgress = 1f
            State.IDLE
        }
    }

    fun cancel() {
        val current = state
        val wasAudiblyActive = current == State.MIXING ||
            current == State.BRIDGE_HOLD ||
            current == State.HANDOFF_PENDING ||
            current == State.HANDOFF_FLUSHED ||
            current == State.HANDOFF_SPLICING
        armedDeck = null
        activeDeck = null
        handoffRequested = false
        liveProgress = 0f
        deckCursor = 0
        spliceCursor = 0
        spliceFramesTotal = 0
        spliceDeckPos = 0.0
        spliceDeckStep = 1.0
        outIsolatorWarmed = false
        if (wasAudiblyActive) {
            val sr = activeSampleRate.coerceAtLeast(8_000)
            declickTotalFrames = ((sr * 0.015).roundToInt()).coerceAtLeast(1)
            pendingDeclickFrames = declickTotalFrames
        } else {
            pendingDeclickFrames = 0
        }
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
     * Called by `AuraMixManager` on the main thread immediately before calling `main.seekTo(nextIndex, handoffMs)`.
     * Moves to `HANDOFF_PENDING` so the audio thread keeps outputting Track B's bridge tail seamlessly
     * until [onHandoffFlushBoundary] snapshots the exact bridge cursor on the audio thread.
     */
    fun beginHandoff(): Boolean {
        val current = state
        if (current != State.MIXING && current != State.BRIDGE_HOLD) return false
        state = State.HANDOFF_PENDING
        return true
    }

    /**
     * Called on the audio/render thread at the exact moment Track A stops and the sink awaits Track B.
     * Snapshots [deckCursor] without any cross-thread race or Track A pop-back.
     */
    fun onHandoffFlushBoundary(): Boolean {
        val current = state
        if (current != State.HANDOFF_PENDING && current != State.BRIDGE_HOLD) return false
        bridgeCursorAtHandoff = deckCursor
        state = State.HANDOFF_FLUSHED
        return true
    }

    fun shouldSuppressFlushForHandoff(lastDownstreamEndPtsUs: Long): Boolean {
        if (state != State.HANDOFF_PENDING && state != State.HANDOFF_FLUSHED) return false
        return lastDownstreamEndPtsUs >= 0L && (activeDeck != null || armedDeck != null)
    }

    fun onHandoffFormatChanged() {
        val sr = activeSampleRate.coerceAtLeast(8_000)
        declickTotalFrames = ((sr * 0.020).roundToInt()).coerceAtLeast(1)
        pendingDeclickFrames = declickTotalFrames
        activeDeck = null
        armedDeck = null
        handoffRequested = false
        outIsolatorWarmed = false
        liveProgress = 1f
        state = State.IDLE
    }

    fun onSinkReset() {
        anchoredSinkPtsUs = Long.MIN_VALUE
        lastChunkEndPtsUs = Long.MIN_VALUE
        val current = state
        if (current == State.HANDOFF_PENDING ||
            current == State.HANDOFF_FLUSHED ||
            current == State.HANDOFF_SPLICING ||
            current == State.BRIDGE_HOLD ||
            current == State.MIXING
        ) {
            cancel()
        }
    }

    /**
     * Aligns Track B's first decoded buffer after the suppressed flush.
     * Returns the number of leading frames in the incoming buffer that should be skipped
     * because they were already played out of the bridge tail (if seek landed on an earlier keyframe).
     *
     * When [chunkFrames] is provided and the entire chunk precedes the target timestamp,
     * stays in `HANDOFF_FLUSHED` and returns [chunkFrames] so the caller discards it and retries
     * with the next decoded chunk.
     */
    fun alignHandoff(firstTrackBPtsUs: Long, sampleRate: Int, chunkFrames: Int = Int.MAX_VALUE): Int {
        val deck = activeDeck ?: armedDeck
        val current = state
        if (deck == null || (current != State.HANDOFF_FLUSHED && current != State.HANDOFF_PENDING)) {
            state = State.IDLE
            return 0
        }
        if (current == State.HANDOFF_PENDING) {
            bridgeCursorAtHandoff = deckCursor
            state = State.HANDOFF_FLUSHED
        }
        val deckSr = deck.sampleRate.coerceAtLeast(1)
        val liveSr = sampleRate.coerceAtLeast(1)
        val bridgePlayedUs = ((bridgeCursorAtHandoff - deck.overlapFrames).coerceAtLeast(0).toLong() * 1_000_000L) / deckSr
        val expectedTrackBUs = deck.handoffTrackBSourceUs + bridgePlayedUs
        val diffUs = expectedTrackBUs - firstTrackBPtsUs

        // If Track B started slightly early (keyframe pre-roll), skip the overlapping frames.
        val skipFrames = if (diffUs > 0L) {
            val computed = ((diffUs * liveSr) / 1_000_000L).toInt().coerceAtLeast(0)
            if (chunkFrames != Int.MAX_VALUE && computed >= chunkFrames) {
                // Entire chunk is still pre-roll; stay in HANDOFF_FLUSHED and align on the next chunk.
                state = State.HANDOFF_FLUSHED
                return chunkFrames
            }
            deckCursor = bridgeCursorAtHandoff.coerceAtMost(deck.totalFrames)
            computed
        } else {
            // Only advance bridge cursor forward for minor container timestamp rounding;
            // larger gaps are smoothed by the 35 ms crossfade without jumping ahead.
            if (-diffUs <= 25_000L) {
                val aheadDeckFrames = ((-diffUs * deckSr) / 1_000_000L).toInt().coerceAtLeast(0)
                deckCursor = (bridgeCursorAtHandoff + aheadDeckFrames).coerceAtMost(deck.totalFrames)
            } else {
                deckCursor = bridgeCursorAtHandoff.coerceAtMost(deck.totalFrames)
            }
            0
        }

        spliceDeckPos = deckCursor.toDouble()
        spliceDeckStep = deckSr.toDouble() / liveSr.toDouble()
        val remainingLiveSpliceFrames = ((deck.totalFrames - deckCursor).coerceAtLeast(0) / spliceDeckStep).toInt()
        spliceFramesTotal = min(((liveSr * 0.035).roundToInt()).coerceAtLeast(1), remainingLiveSpliceFrames)
        spliceCursor = 0
        state = if (spliceFramesTotal > 1) State.HANDOFF_SPLICING else {
            activeDeck = null
            armedDeck = null
            outIsolatorWarmed = false
            liveProgress = 1f
            State.IDLE
        }
        return skipFrames
    }

    /**
     * In-place audio-thread processing of [chunk]. Mutates PCM samples only when mixing,
     * holding bridge tail, splicing Track B, or applying a format-change de-click fade.
     *
     * When [ptsIsSongTime] is true (e.g. `AuraNativePlayer`), [chunkTimeUs] is used directly as
     * song time to avoid sink ring-buffer lag drift.
     */
    fun processAudioChunk(
        chunk: ByteBuffer,
        chunkTimeUs: Long,
        encoding: Int,
        channels: Int,
        sampleRate: Int,
        ptsIsSongTime: Boolean = false,
    ) {
        if (sampleRate > 0) activeSampleRate = sampleRate
        if (!ptsIsSongTime) {
            val rev = anchorRevision
            if (rev != lastAnchorRevision || anchoredSinkPtsUs == Long.MIN_VALUE) {
                lastAnchorRevision = rev
                anchoredSinkPtsUs = chunkTimeUs
                anchoredSongUs = pendingAnchorSongUs
            } else if (lastChunkEndPtsUs != Long.MIN_VALUE && abs(chunkTimeUs - lastChunkEndPtsUs) > 150_000L) {
                anchoredSinkPtsUs = chunkTimeUs
                anchoredSongUs = pendingAnchorSongUs
            }
        }

        val sampleBytes = sampleByteSize(encoding)
        val chCount = channels.coerceAtLeast(1)
        val frameBytes = sampleBytes * chCount
        val frames = chunk.remaining() / frameBytes
        if (frames <= 0) return
        lastChunkEndPtsUs = chunkTimeUs + (frames.toLong() * 1_000_000L) / sampleRate.coerceAtLeast(1)

        // Format-change or mid-mix cancel de-click fade-in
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
            outIsolatorWarmed = false
            ensureIsolators(sampleRate, chCount)
        }

        val songTimeUs = if (ptsIsSongTime) chunkTimeUs else anchoredSongUs + (chunkTimeUs - anchoredSinkPtsUs)
        val frameDurationUs = 1_000_000.0 / sampleRate.coerceAtLeast(1)

        if (currentState == State.ARMED) {
            val chunkDurUs = (frames * frameDurationUs).roundToLong()
            val chunkEndSongUs = songTimeUs + chunkDurUs
            if (chunkEndSongUs < deck.mixOutStartUs) {
                // Pre-warm outgoing LR4 isolator during the 60 ms leading into the mix point.
                if (chunkEndSongUs >= deck.mixOutStartUs - 60_000L) {
                    ensureIsolators(sampleRate, chCount)
                    prewarmOutIsolator(chunk, encoding, chCount, frames)
                }
                return
            }

            ensureIsolators(sampleRate, chCount)
            if (!outIsolatorWarmed) outIsolator?.reset()
            inIsolator?.reset()
            outSweepFilter?.reset()
            inSweepFilter?.reset()
            mixEntryRampFrames = (sampleRate * 0.040).roundToInt().coerceAtLeast(1)
            mixExitRampFrames = (sampleRate * 0.060).roundToInt().coerceAtLeast(1)

            val triggerFrame: Int
            if (songTimeUs > deck.mixOutStartUs + 250_000L) {
                val lateFrames = ((songTimeUs - deck.mixOutStartUs) / frameDurationUs).roundToInt().coerceAtLeast(0)
                if (deck.overlapFrames - lateFrames < (sampleRate * 0.6).toInt()) {
                    armedDeck = null
                    activeDeck = null
                    outIsolatorWarmed = false
                    liveProgress = 0f
                    state = State.IDLE
                    return
                }
                deckCursor = lateFrames.coerceAtMost((deck.overlapFrames - 1).coerceAtLeast(0))
                mixEntryRampFrames = (sampleRate * 0.050).roundToInt().coerceAtLeast(1)
                triggerFrame = 0
            } else {
                triggerFrame = if (songTimeUs >= deck.mixOutStartUs) {
                    0
                } else {
                    (((deck.mixOutStartUs - songTimeUs) / frameDurationUs).roundToInt()).coerceIn(0, frames - 1)
                }
                deckCursor = 0
            }
            liveProgress = (deckCursor.toDouble() / deck.overlapFrames.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)
            val trackARms = if (prewarmSamples > 0L) sqrt(prewarmRmsSq / prewarmSamples) else 0.14
            val trackBRms = estimateDeckTailRms(deck)
            echoTail?.reset(deck.plan.fromBpm)
            loudnessLeveler?.reset(trackARms, trackBRms)
            state = State.MIXING
            mixChunk(chunk, encoding, chCount, frames, triggerFrame, deck)
            return
        }

        mixChunk(chunk, encoding, chCount, frames, 0, deck)
    }

    private fun estimateDeckTailRms(deck: PreparedMixDeck): Double {
        val pcm = deck.pcmStereo
        val end = min(deck.overlapFrames, deck.totalFrames).coerceAtLeast(1)
        val start = (end - (deck.sampleRate.coerceAtLeast(8_000) * 2)).coerceAtLeast(0)
        var sq = 0.0
        var count = 0
        var i = start
        while (i < end) {
            val idx = i * 2
            val l = pcm[idx].toDouble()
            val r = pcm[idx + 1].toDouble()
            sq += 0.5 * (l * l + r * r)
            count++
            i += 8
        }
        return if (count > 0) sqrt(sq / count).coerceIn(0.02, 0.70) else 0.14
    }

    private fun prewarmOutIsolator(chunk: ByteBuffer, encoding: Int, chCount: Int, frames: Int) {
        val outEq = outIsolator ?: return
        val bigEndian = isBigEndian(encoding)
        val order = if (bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        chunk.order(order)
        val sampleBytes = sampleByteSize(encoding)
        val frameBytes = sampleBytes * chCount
        val basePos = chunk.position()
        if (sampleScratch.size < chCount) sampleScratch = DoubleArray(chCount)
        val frameSamples = sampleScratch
        for (f in 0 until frames) {
            val byteOffset = basePos + f * frameBytes
            readFrame(chunk, byteOffset, encoding, bigEndian, chCount, frameSamples)
            for (ch in 0 until chCount) {
                val s = frameSamples[ch]
                outEq.processSample(s, ch, 1.0, 1.0, 1.0)
                prewarmRmsSq += s * s
                prewarmSamples++
            }
        }
        outIsolatorWarmed = true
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
        val outSweep = outSweepFilter
        val inSweep = inSweepFilter
        val echo = echoTail
        val leveler = loudnessLeveler
        val deckPcm = deck.pcmStereo
        val overlapFrames = deck.overlapFrames.coerceAtLeast(1)
        val totalFrames = deck.totalFrames
        val eqProfile = deck.plan.eqProfile
        val bassSwap = deck.plan.bassSwapProgress
        val cueP = deck.plan.cueProgress
        val vocalOutEndP = deck.plan.vocalOutEndProgress
        val harmonicScore = deck.plan.harmonicScore
        val nextGainTarget = deck.nextGainLinear
        val nextGainDb = deck.plan.nextLoudnessGainDb.coerceIn(-6.0, 6.0)
        val entryRamp = mixEntryRampFrames.coerceAtLeast(1)
        val exitRamp = mixExitRampFrames.coerceAtLeast(1)
        val useEchoAndFilter = eqProfile == MixEqProfile.BASS_SWAP || eqProfile == MixEqProfile.FILTER_SWEEP

        var notifyHandoff = false

        for (f in startFrame until frames) {
            val byteOffset = basePos + f * frameBytes
            readFrame(chunk, byteOffset, encoding, bigEndian, chCount, frameSamples)

            when (state) {
                State.MIXING -> {
                    val progress = (deckCursor.toDouble() / overlapFrames).coerceIn(0.0, 1.0)
                    val dualGains = MixChannelDsp.gains(
                        profile = eqProfile,
                        progress = progress,
                        bassSwapProgress = bassSwap,
                        harmonicScore = harmonicScore,
                        cueProgress = cueP,
                        vocalOutEndProgress = vocalOutEndP,
                    )
                    val outG = dualGains.outGains
                    val inG = dualGains.inGains

                    // Smooth perceptual cosine dB loudness curve easing back to 1.0 over the second half.
                    val bGain = if (abs(nextGainDb) <= 0.05) {
                        1.0
                    } else if (progress <= 0.50) {
                        nextGainTarget
                    } else {
                        val t = ((progress - 0.50) / 0.50).coerceIn(0.0, 1.0)
                        val dbWeight = 0.5 * (1.0 + cos(t * PI))
                        10.0.pow((nextGainDb * dbWeight) / 20.0)
                    }

                    val deckIdx = (deckCursor.coerceIn(0, (totalFrames - 1).coerceAtLeast(0))) * 2
                    val bRawL = if (deckCursor < totalFrames) deckPcm[deckIdx].toDouble() else 0.0
                    val bRawR = if (deckCursor < totalFrames) deckPcm[deckIdx + 1].toDouble() else 0.0

                    val useEntryBlend = deckCursor < entryRamp
                    val entryWet = if (useEntryBlend) deckCursor.toDouble() / entryRamp else 1.0
                    val remainingOverlap = overlapFrames - deckCursor
                    val useExitBlend = remainingOverlap <= exitRamp
                    val exitWet = if (useExitBlend) (remainingOverlap.toDouble() / exitRamp).coerceIn(0.0, 1.0) else 1.0
                    val outHpfWashAmount = when (eqProfile) {
                        // Pioneer DJM Color-FX HPF wash lifts Track A off the beat into rhythmic echoes.
                        MixEqProfile.FILTER_SWEEP -> ((progress - 0.14) / 0.72).coerceIn(0.0, 1.0) * 0.94
                        MixEqProfile.BASS_SWAP -> ((progress - (cueP - 0.04)) / (1.0 - (cueP - 0.04)).coerceAtLeast(0.20))
                            .coerceIn(0.0, 1.0) * 0.80
                        else -> 0.0
                    }
                    val inHpfOpenAmount = when (eqProfile) {
                        // Incoming track opens through a resonant HPF bloom right into the bass drop.
                        MixEqProfile.FILTER_SWEEP -> (1.0 - (progress / 0.56)).coerceIn(0.0, 1.0) * 0.92
                        MixEqProfile.BASS_SWAP -> (1.0 - (progress / (cueP + 0.04).coerceIn(0.25, 0.75)))
                            .coerceIn(0.0, 1.0) * 0.82
                        else -> 0.0
                    }
                    val echoIntensity = if (eqProfile == MixEqProfile.FILTER_SWEEP) 1.35 else 1.0

                    var mixedPowerSq = 0.0
                    for (ch in 0 until chCount) {
                        val aSample = frameSamples[ch]
                        val bSample = when {
                            chCount == 1 -> 0.5 * (bRawL + bRawR)
                            ch == 0 -> bRawL
                            ch == 1 -> bRawR
                            else -> 0.5 * (bRawL + bRawR)
                        } * bGain
                        var aProc = outEq?.processSample(aSample, ch, outG.low, outG.mid, outG.high) ?: (aSample * outG.mid)
                        var bProc = inEq?.processSample(bSample, ch, inG.low, inG.mid, inG.high) ?: (bSample * inG.mid)
                        val echoContribution = if (useEchoAndFilter && echo != null && ch < 2) {
                            val midHigh = if (outEq != null) (outEq.lastMid + outEq.lastHigh * 0.72) else aSample
                            echo.processAndFeed(midHigh, ch, progress, vocalOutEndP, echoIntensity)
                        } else {
                            0.0
                        }
                        if (useEchoAndFilter) {
                            aProc = outSweep?.processOutgoingHighPass(aProc, ch, outHpfWashAmount) ?: aProc
                            bProc = inSweep?.processIncomingHighPass(bProc, ch, inHpfOpenAmount) ?: bProc
                        }
                        val aFinal = if (useEntryBlend) aSample * (1.0 - entryWet) + aProc * entryWet else aProc
                        val bFinal = if (useExitBlend) bSample * (1.0 - exitWet) + bProc * exitWet else bProc
                        val sum = aFinal + bFinal + echoContribution
                        frameSamples[ch] = sum
                        mixedPowerSq += sum * sum
                    }
                    val contourGain = leveler?.nextGain(mixedPowerSq / chCount.coerceAtLeast(1), progress) ?: 1.0
                    for (ch in 0 until chCount) {
                        frameSamples[ch] = MixChannelDsp.softLimit(frameSamples[ch] * contourGain)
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
                State.BRIDGE_HOLD, State.HANDOFF_PENDING -> {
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
                        // Bridge exhausted before handoff completed; keep silent rather than popping.
                        for (ch in 0 until chCount) frameSamples[ch] = 0.0
                    }
                }
                State.HANDOFF_SPLICING -> {
                    val sp = (spliceCursor.toDouble() / spliceFramesTotal.coerceAtLeast(1)).coerceIn(0.0, 1.0)
                    val (gBridge, gLive) = CrossfadeCurve.gains(sp)
                    val maxIdx = (totalFrames - 1).coerceAtLeast(0)
                    val idx0 = spliceDeckPos.toInt().coerceIn(0, maxIdx)
                    val idx1 = min(idx0 + 1, maxIdx)
                    val frac = (spliceDeckPos - idx0).coerceIn(0.0, 1.0)
                    val bRawL = if (totalFrames > 0) {
                        deckPcm[idx0 * 2].toDouble() * (1.0 - frac) + deckPcm[idx1 * 2].toDouble() * frac
                    } else {
                        0.0
                    }
                    val bRawR = if (totalFrames > 0) {
                        deckPcm[idx0 * 2 + 1].toDouble() * (1.0 - frac) + deckPcm[idx1 * 2 + 1].toDouble() * frac
                    } else {
                        0.0
                    }
                    for (ch in 0 until chCount) {
                        val bSample = when {
                            chCount == 1 -> 0.5 * (bRawL + bRawR)
                            ch == 0 -> bRawL
                            ch == 1 -> bRawR
                            else -> 0.5 * (bRawL + bRawR)
                        }
                        frameSamples[ch] = MixChannelDsp.softLimit(bSample * gBridge + frameSamples[ch] * gLive)
                    }
                    spliceDeckPos += spliceDeckStep
                    deckCursor = spliceDeckPos.toInt().coerceAtMost(totalFrames)
                    spliceCursor++
                    if (spliceCursor >= spliceFramesTotal) {
                        activeDeck = null
                        armedDeck = null
                        outIsolatorWarmed = false
                        // Keep liveProgress latched at 1f so UI never flashes back to Cover A before clearing.
                        liveProgress = 1f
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
        if (outIsolator == null || inIsolator == null || outSweepFilter == null || inSweepFilter == null || echoTail == null || loudnessLeveler == null || eqSampleRate != sampleRate || eqChannels != channels) {
            outIsolator = ThreeBandIsolator(sampleRate, channels)
            inIsolator = ThreeBandIsolator(sampleRate, channels)
            outSweepFilter = SweepingDjFilter(sampleRate, channels)
            inSweepFilter = SweepingDjFilter(sampleRate, channels)
            echoTail = BeatSyncEchoTail(sampleRate, channels)
            loudnessLeveler = AutoMixLoudnessLeveler(sampleRate)
            outIsolatorWarmed = false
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
