package btm.m.auraplayer.auramix

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import btm.m.auraplayer.audio.EffectsStore
import btm.m.auraplayer.data.NetworkTrafficPolicy
import btm.m.auraplayer.playback.AuraPlaybackEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Coordinates Apple Music AutoMix-level transitions on top of AuraPlayer's single Media3 ExoPlayer.
 *
 * Responsibilities:
 *  - Pre-analyzes current (TAIL) and next (HEAD) tracks (local and cached/bounded cloud streams)
 *    for BPM, beat/downbeat grids, Camelot musical key, LUFS loudness, and vocal/phrase cues.
 *  - Plans transitions (beat-match mix, harmonic blend, crossfade, or album-continuity gapless pass).
 *  - Pre-decodes & WSOLA time-stretches Track B into a `PreparedMixDeck` ahead of the mix point.
 *  - Arms `AuraMixAudioEngine` inside `ProcessingAudioSink` (never mutating `ExoPlayer.volume`).
 *  - Streams 60 fps visual transition progress and executes the zero-gap `ptsOffsetUs` handoff.
 */
@UnstableApi
class AuraMixManager(
    private val context: Context,
    private val engine: AuraPlaybackEngine,
    private val dataSourceFactory: DataSource.Factory,
    private val effects: EffectsStore,
    val settings: AuraMixSettings,
    val audioEngine: AuraMixAudioEngine,
    private val scope: CoroutineScope,
    private val onAutoMixTransition: () -> Unit = {},
) : Player.Listener {
    private val main: Player get() = engine.player
    private val profileCache = AuraMixProfileCache(context)
    private var watcher: Job? = null
    private var analysisJob: Job? = null
    private var prepareJob: Job? = null
    private var plannedKey: String? = null
    private var plannedPlan: TransitionPlan? = null
    private var armedKey: String? = null
    private var visualActive = false
    private var handoffTargetMediaId: String? = null
    private var handoffTargetSetAtMs: Long = 0L
    private var lastPublishedVisual: AuraMixVisualTransition? = null

    init {
        main.addListener(this)
        audioEngine.setHandoffCallback {
            scope.launch(Dispatchers.Main.immediate) {
                executeHandoffIfPending()
            }
        }
        audioEngine.notifyTrackPosition(main.currentPosition.coerceAtLeast(0L))
        watcher = scope.launch(Dispatchers.Main.immediate) { watch() }
    }

    private fun isTransportActive(): Boolean {
        val playbackState = main.playbackState
        return main.playWhenReady &&
            playbackState != Player.STATE_IDLE &&
            playbackState != Player.STATE_ENDED
    }

    private suspend fun watch() {
        while (kotlin.coroutines.coroutineContext.isActive) {
            val config = settings.state.value
            val effectiveEnabled = config.enabled && config.mode != AuraMixMode.OFF
            if (!effectiveEnabled || !isTransportActive() || engine.pauseAtEndOfMediaItems) {
                if (audioEngine.isActivelyMixing || audioEngine.currentState != AuraMixAudioEngine.State.IDLE) {
                    if (!isTransportActive() || !effectiveEnabled || engine.pauseAtEndOfMediaItems) {
                        cancelAll(clearUpcoming = !effectiveEnabled)
                    }
                } else if (!effectiveEnabled) {
                    settings.publishUpcoming(null)
                }
                delay(100L)
                continue
            }

            // While actively mixing, publish 60 fps visual progress and check for handoff trigger.
            if (audioEngine.isActivelyMixing) {
                executeHandoffIfPending()
                if (handoffTargetMediaId == null) {
                    publishLiveVisual()
                }
                delay(16L)
                continue
            } else if (visualActive) {
                val targetId = handoffTargetMediaId
                if (targetId != null) {
                    val elapsed = android.os.SystemClock.elapsedRealtime() - handoffTargetSetAtMs
                    val switched = main.currentMediaItem?.mediaId == targetId
                    if ((!switched || elapsed < 420L) && elapsed < 1_800L) {
                        delay(16L)
                        continue
                    }
                    handoffTargetMediaId = null
                    handoffTargetSetAtMs = 0L
                }
                visualActive = false
                lastPublishedVisual = null
                settings.publishVisual(null)
            }

            val current = main.currentMediaItem
            val nextIndex = main.nextMediaItemIndex
            val next = if (nextIndex != C.INDEX_UNSET && nextIndex in 0 until main.mediaItemCount) {
                main.getMediaItemAt(nextIndex)
            } else {
                null
            }
            val duration = main.duration
            if (current == null || next == null || duration <= 0L) {
                if (plannedKey != null) cancelAll(clearUpcoming = true)
                delay(150L)
                continue
            }

            val sameAlbum = isSameAlbumSequential(current, next)
            val repeatOne = main.repeatMode == Player.REPEAT_MODE_ONE
            val speed = main.playbackParameters.speed
            val key = buildPlanKey(current.mediaId, next.mediaId, config, sameAlbum, repeatOne, speed)

            if (plannedKey != key) {
                cancelAll(clearUpcoming = true)
                plannedKey = key
                startPlanning(key, config, current, next, duration, sameAlbum, repeatOne, speed)
            }

            val plan = plannedPlan
            val fadeStart = plan?.fadeStartMs
            if (plan != null && plan.enabled && fadeStart != null) {
                val pos = main.currentPosition.coerceAtLeast(0L)
                val leadWindowMs = 30_000L
                if (armedKey != key && prepareJob?.isActive != true && pos >= (fadeStart - leadWindowMs).coerceAtLeast(0L)) {
                    // Only prepare if user playback speed is close to normal (1.0x)
                    if (kotlin.math.abs(speed - 1f) <= 0.05f) {
                        startPreparingDeck(key, current, next, plan)
                    }
                }
            }

            delay(80L)
        }
    }

    private fun startPlanning(
        key: String,
        config: AuraMixConfig,
        current: MediaItem,
        next: MediaItem,
        currentDurationMs: Long,
        sameAlbumSequential: Boolean,
        repeatOne: Boolean,
        userSpeed: Float,
    ) {
        analysisJob?.cancel()
        analysisJob = scope.launch {
            try {
                val contextInfo = TransitionContext(
                    sameAlbumSequential = sameAlbumSequential,
                    repeatOne = repeatOne,
                    userPlaybackSpeed = userSpeed,
                )
                if (repeatOne) {
                    applyPlan(key, TransitionPlan.CUT)
                    return@launch
                }
                if (config.respectAlbumContinuity && sameAlbumSequential) {
                    applyPlan(key, TransitionPlan.GAPLESS)
                    return@launch
                }

                val mode = if (config.autoCalculate) AuraMixMode.SMART else config.mode
                if (mode == AuraMixMode.TRADITIONAL) {
                    val nextDur = next.mediaMetadata.durationMs ?: currentDurationMs
                    val curStub = stubProfile(current.mediaId, currentDurationMs)
                    val nxtStub = stubProfile(next.mediaId, nextDur)
                    val plan = TransitionPlanner.plan(config, curStub, nxtStub, contextInfo)
                    applyPlan(key, plan)
                    return@launch
                }

                val curProfile = loadOrAnalyze(current, AudioEdge.TAIL, currentDurationMs)
                val nextDurationHint = next.mediaMetadata.durationMs ?: 0L
                val nxtProfile = loadOrAnalyze(next, AudioEdge.HEAD, nextDurationHint)
                var plan = TransitionPlanner.plan(config, curProfile, nxtProfile, contextInfo)
                if (!plan.enabled && plan.strategy != TransitionStrategy.GAPLESS_PASS && currentDurationMs > 4_000L) {
                    // Graceful bounded fallback if analysis fails on an unusual codec/container
                    val fallbackConfig = config.copy(autoCalculate = false, mode = AuraMixMode.TRADITIONAL, durationMs = config.durationMs.coerceAtMost(currentDurationMs / 4))
                    val nextDur = next.mediaMetadata.durationMs ?: currentDurationMs
                    plan = TransitionPlanner.plan(fallbackConfig, stubProfile(current.mediaId, currentDurationMs), stubProfile(next.mediaId, nextDur), contextInfo)
                }
                applyPlan(key, plan)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                if (plannedKey == key) applyPlan(key, TransitionPlan.CUT)
            }
        }
    }

    private fun applyPlan(key: String, plan: TransitionPlan) {
        if (plannedKey != key) return
        plannedPlan = plan
        val hint = if (plan.enabled || plan.strategy == TransitionStrategy.GAPLESS_PASS) {
            AuraMixUpcomingHint(
                strategy = plan.strategy,
                fromBpm = plan.fromBpm,
                toBpm = plan.toBpm,
                reason = plan.reason,
            )
        } else {
            null
        }
        settings.publishUpcoming(hint)
    }

    private fun startPreparingDeck(key: String, current: MediaItem, next: MediaItem, plan: TransitionPlan) {
        val nextUri = next.localConfiguration?.uri ?: return
        prepareJob?.cancel()
        prepareJob = scope.launch {
            try {
                val targetSr = audioEngine.activeSampleRate.takeIf { it in 8_000..192_000 } ?: 44_100
                val metered = NetworkTrafficPolicy.isMetered(context)
                val deck = MixDeckDecoder.prepare(
                    context = context,
                    currentMediaId = current.mediaId,
                    nextMediaId = next.mediaId,
                    nextUri = nextUri,
                    plan = plan,
                    targetSampleRate = targetSr,
                    dataSourceFactory = dataSourceFactory,
                    isMetered = metered,
                    preferNativeDecoder = engine.mode == btm.m.auraplayer.audio.AudioEngineMode.AURA_NATIVE,
                ) ?: return@launch
                if (plannedKey != key || !main.playWhenReady || main.currentMediaItem?.mediaId != current.mediaId) return@launch
                audioEngine.armDeck(deck)
                val nextIdx = main.nextMediaItemIndex
                if (isQueuedNext(nextIdx, next.mediaId)) {
                    engine.preloadNextForMix(nextIdx, next.mediaId, deck.handoffTrackBSourceMs)
                }
                armedKey = key
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Throwable) {
                // Keep normal Media3 transition if deck decoding fails.
            }
        }
    }

    private suspend fun loadOrAnalyze(item: MediaItem, edge: AudioEdge, durationHintMs: Long): TrackMixProfile? {
        val cached = profileCache.get(item.mediaId, durationHintMs, edge)
        if (cached != null) return cached
        val uri = item.localConfiguration?.uri ?: return null
        val metered = NetworkTrafficPolicy.isMetered(context)
        val profile = AudioAnalyzer.analyzeProfile(
            context = context,
            mediaId = item.mediaId,
            uri = uri,
            edge = edge,
            dataSourceFactory = dataSourceFactory,
            knownDurationMs = durationHintMs,
            isMetered = metered,
        ) ?: return null
        profileCache.put(item.mediaId, durationHintMs, edge, profile)
        if (profile.durationMs != durationHintMs && profile.durationMs > 0L) {
            profileCache.put(item.mediaId, profile.durationMs, edge, profile)
        }
        return profile
    }

    private fun executeHandoffIfPending() {
        if (!audioEngine.consumeHandoffRequest()) return
        val deck = audioEngine.currentDeck ?: return
        val nextIndex = main.nextMediaItemIndex
        if (!isQueuedNext(nextIndex, deck.nextMediaId)) {
            cancelAll(clearUpcoming = false)
            return
        }
        if (!audioEngine.beginHandoff()) return
        val current = main.currentMediaItem
        val next = main.getMediaItemAt(nextIndex)
        handoffTargetMediaId = deck.nextMediaId
        handoffTargetSetAtMs = android.os.SystemClock.elapsedRealtime()
        val lockedVisual = (lastPublishedVisual ?: AuraMixVisualTransition(
            fromArtwork = current?.mediaMetadata?.artworkUri?.toString().orEmpty(),
            fromTitle = current?.mediaMetadata?.title?.toString().orEmpty(),
            fromArtist = current?.mediaMetadata?.artist?.toString().orEmpty(),
            toArtwork = next.mediaMetadata.artworkUri?.toString().orEmpty(),
            toTitle = next.mediaMetadata.title?.toString().orEmpty(),
            toArtist = next.mediaMetadata.artist?.toString().orEmpty(),
            progress = 1f,
            strategy = deck.plan.strategy,
            fromBpm = deck.plan.fromBpm,
            toBpm = deck.plan.toBpm,
            beatMatched = deck.plan.strategy == TransitionStrategy.BEAT_MATCH_MIX,
            harmonicMatch = deck.plan.harmonicScore >= 0.65,
            fromMediaId = current?.mediaId.orEmpty(),
            toMediaId = next.mediaId,
        )).copy(
            progress = 1f,
            fromMediaId = current?.mediaId.orEmpty().ifBlank { lastPublishedVisual?.fromMediaId.orEmpty() },
            toMediaId = next.mediaId,
        )
        visualActive = true
        lastPublishedVisual = lockedVisual
        settings.publishVisual(lockedVisual)
        onAutoMixTransition()
        main.seekTo(nextIndex, deck.handoffTrackBSourceMs)
    }

    private fun publishLiveVisual() {
        val deck = audioEngine.currentDeck ?: return
        val current = main.currentMediaItem ?: return
        val nextIndex = main.nextMediaItemIndex
        val next = if (isQueuedNext(nextIndex, deck.nextMediaId)) main.getMediaItemAt(nextIndex) else return
        val visual = AuraMixVisualTransition(
            fromArtwork = current.mediaMetadata.artworkUri?.toString().orEmpty(),
            fromTitle = current.mediaMetadata.title?.toString().orEmpty(),
            fromArtist = current.mediaMetadata.artist?.toString().orEmpty(),
            toArtwork = next.mediaMetadata.artworkUri?.toString().orEmpty(),
            toTitle = next.mediaMetadata.title?.toString().orEmpty(),
            toArtist = next.mediaMetadata.artist?.toString().orEmpty(),
            progress = audioEngine.visualProgress(engine.outputLatencyMs()).coerceIn(0f, 1f),
            strategy = deck.plan.strategy,
            fromBpm = deck.plan.fromBpm,
            toBpm = deck.plan.toBpm,
            beatMatched = deck.plan.strategy == TransitionStrategy.BEAT_MATCH_MIX,
            harmonicMatch = deck.plan.harmonicScore >= 0.65,
            fromMediaId = current.mediaId,
            toMediaId = next.mediaId,
        )
        visualActive = true
        lastPublishedVisual = visual
        settings.publishVisual(visual)
    }

    private fun isSameAlbumSequential(current: MediaItem, next: MediaItem): Boolean {
        if (main.shuffleModeEnabled) return false
        val albumA = current.mediaMetadata.albumTitle?.toString()?.trim().orEmpty()
        val albumB = next.mediaMetadata.albumTitle?.toString()?.trim().orEmpty()
        return albumA.isNotBlank() && albumA.equals(albumB, ignoreCase = true)
    }

    private fun isQueuedNext(index: Int, mediaId: String): Boolean =
        index != C.INDEX_UNSET &&
            index in 0 until main.mediaItemCount &&
            main.getMediaItemAt(index).mediaId == mediaId

    private fun stubProfile(mediaId: String, durationMs: Long): TrackMixProfile = TrackMixProfile(
        mediaId = mediaId,
        durationMs = durationMs,
        contentStartMs = 0L,
        contentEndMs = durationMs,
        leadingSilenceMs = 0L,
        trailingSilenceMs = 0L,
        rmsDb = -18.0,
        peakDb = -1.0,
        loudnessLufs = -14.0,
        confidence = 0.5,
    )

    private fun buildPlanKey(
        currentId: String,
        nextId: String,
        config: AuraMixConfig,
        sameAlbum: Boolean,
        repeatOne: Boolean,
        speed: Float,
    ): String = "$currentId->$nextId:${config.mode}:${config.autoCalculate}:${config.durationMs}:" +
        "${config.beatMatch}:${config.eqTransition}:${config.loudnessMatch}:${config.respectAlbumContinuity}:" +
        "$sameAlbum:$repeatOne:${(speed * 100).toInt()}"

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        audioEngine.notifyTrackPosition(main.currentPosition.coerceAtLeast(0L))
        val targetId = handoffTargetMediaId
        val keepVisualForLatch = targetId != null &&
            (android.os.SystemClock.elapsedRealtime() - handoffTargetSetAtMs) < 420L
        if (visualActive && !audioEngine.isActivelyMixing && !keepVisualForLatch) {
            visualActive = false
            handoffTargetMediaId = null
            handoffTargetSetAtMs = 0L
            lastPublishedVisual = null
            settings.publishVisual(null)
        }
        if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_SEEK) {
            plannedKey = null
            plannedPlan = null
            armedKey = null
        }
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK) {
            val isHandoffSeek = audioEngine.isHandoffInProgress ||
                (handoffTargetMediaId != null &&
                    (android.os.SystemClock.elapsedRealtime() - handoffTargetSetAtMs) < 1_500L)
            audioEngine.notifyTrackPosition(newPosition.positionMs.coerceAtLeast(0L))
            if (!isHandoffSeek) {
                // User manually scrubbed — cancel any active/armed mix immediately.
                cancelAll(clearUpcoming = false)
            }
        }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
            plannedKey = null
            plannedPlan = null
            if (!audioEngine.isActivelyMixing) {
                armedKey = null
                audioEngine.cancel()
            }
        }
    }

    override fun onRepeatModeChanged(repeatMode: Int) {
        plannedKey = null
        plannedPlan = null
        if (!audioEngine.isActivelyMixing) audioEngine.cancel()
    }

    override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
        plannedKey = null
        plannedPlan = null
        if (!audioEngine.isActivelyMixing) audioEngine.cancel()
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
            cancelAll(clearUpcoming = true)
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady) {
            cancelAll(clearUpcoming = false)
        }
    }

    private fun cancelAll(clearUpcoming: Boolean) {
        analysisJob?.cancel()
        analysisJob = null
        prepareJob?.cancel()
        prepareJob = null
        plannedKey = null
        plannedPlan = null
        armedKey = null
        visualActive = false
        handoffTargetMediaId = null
        handoffTargetSetAtMs = 0L
        lastPublishedVisual = null
        engine.cancelMixPreload()
        audioEngine.cancel()
        settings.publishVisual(null)
        if (clearUpcoming) settings.publishUpcoming(null)
    }

    fun close() {
        watcher?.cancel()
        watcher = null
        audioEngine.setHandoffCallback(null)
        cancelAll(clearUpcoming = true)
        main.removeListener(this)
    }
}
