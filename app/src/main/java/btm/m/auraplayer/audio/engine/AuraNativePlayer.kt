// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.audio.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import btm.m.auraplayer.audio.AudioEngineMode
import btm.m.auraplayer.audio.EffectsStore
import btm.m.auraplayer.auramix.AuraMixAudioEngine
import btm.m.auraplayer.playback.AuraPlaybackEngine
import btm.m.auraplayer.sing.AuraSingEngine
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * High-performance standalone audio engine implementing Media3's [SimpleBasePlayer]
 * and [AuraPlaybackEngine]. Runs native C++17 64-bit DSP, polyphase Sinc resampling,
 * Float32 WSOLA time-stretching, ReplayGain 2.0/R128, TPDF dither, and AAudio
 * MMAP/Exclusive output (with automatic fallback to AudioTrack Float32 and direct USB DAC).
 */
@UnstableApi
class AuraNativePlayer(
    private val context: Context,
    private val dataSourceFactory: DataSource.Factory,
    private val effects: EffectsStore,
    private val auraSing: AuraSingEngine?,
    private val auraMix: AuraMixAudioEngine?,
    initialSpeed: Float = 1f,
) : SimpleBasePlayer(Looper.getMainLooper()), AuraPlaybackEngine {

    private class QueueEntry(
        val uid: Any = Any(),
        var mediaItem: MediaItem,
        var durationUs: Long = C.TIME_UNSET,
        var isSeekable: Boolean = true,
        var tracks: Tracks = Tracks.EMPTY,
    )

    private sealed class EngineCommand {
        data class LoadTrack(
            val index: Int,
            val positionMs: Long,
            val generation: Long,
            val mixHandoff: Boolean = false,
        ) : EngineCommand()
        data class SeekInTrack(val positionMs: Long, val generation: Long) : EngineCommand()
        object Stop : EngineCommand()
        object Shutdown : EngineCommand()
    }

    override val mode: AudioEngineMode = AudioEngineMode.AURA_NATIVE
    override val player: Player get() = this

    private val audioManager = context.getSystemService(AudioManager::class.java)
    override val engineAudioSessionId: Int = runCatching { audioManager?.generateAudioSessionId() ?: 0 }.getOrDefault(0)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val output = NativeAudioOutputController(context, effects, engineAudioSessionId)

    // Player state (mutated on main thread, read snapshot-safely from render thread via lock)
    private val stateLock = Any()
    private val queue = ArrayList<QueueEntry>()
    private var currentIndex: Int = 0
    private var playWhenReadyState: Boolean = false
    private var playbackStateValue: Int = Player.STATE_IDLE
    private var suppressionReason: Int = Player.PLAYBACK_SUPPRESSION_REASON_NONE
    private var repeatModeState: Int = Player.REPEAT_MODE_ALL
    private var shuffleEnabledState: Boolean = false
    private var playbackParams: PlaybackParameters = PlaybackParameters(initialSpeed.coerceIn(0.25f, 4f), 1f)
    private var volumeState: Float = 1f
    private var audioAttrs: AudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()
    private var handleAudioFocusState: Boolean = !effects.state.value.alwaysPlay
    private var playerErrorState: PlaybackException? = null
    @Volatile private var pauseAtEndFlag: Boolean = false
    override val pauseAtEndOfMediaItems: Boolean get() = pauseAtEndFlag

    // Pending discontinuity pushed to next getState() call
    private var pendingDiscontinuityReason: Int? = null
    private var pendingDiscontinuityPosMs: Long = 0L

    // Position tracking anchored to hardware framesPlayed
    private val anchorPosMs = AtomicLong(0L)
    private val anchorFrameOffset = AtomicLong(0L)
    private val anchorElapsedMs = AtomicLong(SystemClock.elapsedRealtime())
    private val anchorPlaying = AtomicBoolean(false)
    private val anchorSpeedBits = AtomicLong(playbackParams.speed.toRawBits().toLong())
    private val bufferedPosMs = AtomicLong(0L)

    // Command channel to worker thread
    private val cmdLock = Object()
    private val cmdQueue = ArrayDeque<EngineCommand>()
    private val loadGeneration = AtomicLong(0L)
    private val workerRunning = AtomicBoolean(true)
    private val workerPaused = AtomicBoolean(true)
    private var released = false

    // Early mix preload state (guarded by cmdLock)
    private val mixPreloadToken = AtomicLong(0L)
    private val pendingSeekOverrideMs = AtomicLong(C.TIME_UNSET)
    private var mixPreloadedDecoder: NativeTrackDecoder? = null
    private var mixPreloadedIndex: Int = -1
    private var mixPreloadedMediaId: String? = null
    private var mixPreloadedPositionMs: Long = -1L
    private var mixPreloadGeneration: Long = -1L
    private var mixPreloadThread: Thread? = null
    private var mixPreloadTargetKey: String? = null

    // Audio focus & noisy receiver
    private var focusRequest: AudioFocusRequest? = null
    private var resumeOnFocusGain = false
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        mainHandler.post {
            if (released) return@post
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    resumeOnFocusGain = false
                    output.setVolume(volumeState)
                    setPlayWhenReadyInternal(false)
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    resumeOnFocusGain = playWhenReadyState
                    output.setVolume(volumeState)
                    suppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
                    workerPaused.set(true)
                    output.pause()
                    updateAnchorFrozen()
                    invalidateState()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    output.setVolume(volumeState * 0.25f)
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    output.setVolume(volumeState)
                    if (suppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) {
                        suppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
                        if (resumeOnFocusGain && playWhenReadyState) {
                            resumeOnFocusGain = false
                            workerPaused.set(false)
                            output.start()
                            updateAnchorPlaying()
                        }
                        invalidateState()
                    }
                }
            }
        }
    }

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                mainHandler.post {
                    if (!released && playWhenReadyState) {
                        setPlayWhenReadyInternal(false)
                    }
                }
            }
        }
    }

    private val workerThread = Thread({ runWorkerLoop() }, "AuraNativeRender").apply {
        isDaemon = true
    }

    init {
        if (!output.isAvailable) {
            throw UnsatisfiedLinkError("libaura_audio_engine.so unavailable")
        }
        effects.audioSessionId = engineAudioSessionId
        output.setVolume(volumeState)
        output.setPlaybackParams(playbackParams.speed, playbackParams.pitch)
        runCatching {
            context.registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        }
        workerThread.start()
    }

    private val supportedCommands: Player.Commands = Player.Commands.Builder()
        .addAll(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_PREPARE,
            Player.COMMAND_STOP,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SEEK_BACK,
            Player.COMMAND_SEEK_FORWARD,
            Player.COMMAND_SET_SPEED_AND_PITCH,
            Player.COMMAND_SET_SHUFFLE_MODE,
            Player.COMMAND_SET_REPEAT_MODE,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_GET_TRACKS,
            Player.COMMAND_SET_MEDIA_ITEM,
            Player.COMMAND_CHANGE_MEDIA_ITEMS,
            Player.COMMAND_SET_VOLUME,
            Player.COMMAND_GET_VOLUME,
            Player.COMMAND_SET_AUDIO_ATTRIBUTES,
            Player.COMMAND_RELEASE,
        )
        .build()

    override fun getState(): State {
        val snapshotEntries: List<MediaItemData>
        val curIdx: Int
        val pwr: Boolean
        val stateVal: Int
        val sup: Int
        val rep: Int
        val shuf: Boolean
        val params: PlaybackParameters
        val vol: Float
        val attrs: AudioAttributes
        val err: PlaybackException?
        val discReason: Int?
        val discPos: Long

        synchronized(stateLock) {
            snapshotEntries = queue.map { entry ->
                MediaItemData.Builder(entry.uid)
                    .setMediaItem(entry.mediaItem)
                    .setMediaMetadata(entry.mediaItem.mediaMetadata)
                    .setDurationUs(entry.durationUs)
                    .setIsSeekable(entry.isSeekable)
                    .setTracks(entry.tracks)
                    .build()
            }
            curIdx = if (snapshotEntries.isEmpty()) C.INDEX_UNSET else currentIndex.coerceIn(0, snapshotEntries.lastIndex)
            pwr = playWhenReadyState
            stateVal = playbackStateValue
            sup = suppressionReason
            rep = repeatModeState
            shuf = shuffleEnabledState
            params = playbackParams
            vol = volumeState
            attrs = audioAttrs
            err = playerErrorState
            discReason = pendingDiscontinuityReason
            discPos = pendingDiscontinuityPosMs
            pendingDiscontinuityReason = null
        }

        val builder = State.Builder()
            .setAvailableCommands(supportedCommands)
            .setPlayWhenReady(pwr, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(stateVal)
            .setPlaybackSuppressionReason(sup)
            .setPlayerError(err)
            .setRepeatMode(rep)
            .setShuffleModeEnabled(shuf)
            .setPlaybackParameters(params)
            .setVolume(vol)
            .setAudioAttributes(attrs)
            .setAudioSessionId(engineAudioSessionId)
            .setPlaylist(snapshotEntries)
            .setCurrentMediaItemIndex(curIdx)
            .setContentPositionMs(PositionSupplier { currentEstimatedPositionMs() })
            .setContentBufferedPositionMs(PositionSupplier { bufferedPosMs.get().coerceAtLeast(currentEstimatedPositionMs()) })
            .setSeekBackIncrementMs(5_000L)
            .setSeekForwardIncrementMs(15_000L)
            .setMaxSeekToPreviousPositionMs(3_000L)

        if (discReason != null) {
            builder.setPositionDiscontinuity(discReason, discPos)
        }
        return builder.build()
    }

    private fun currentEstimatedPositionMs(): Long {
        val base = anchorPosMs.get()
        if (!anchorPlaying.get()) return base
        val sr = output.outputSampleRate().coerceAtLeast(1)
        val deltaFrames = (output.framesPlayed() - anchorFrameOffset.get()).coerceAtLeast(0L)
        val speed = Float.fromBits(anchorSpeedBits.get().toInt()).coerceIn(0.25f, 4f)
        val deltaMs = if (deltaFrames > 0L) {
            ((deltaFrames.toDouble() * 1000.0 / sr.toDouble()) * speed).roundToLong()
        } else {
            ((SystemClock.elapsedRealtime() - anchorElapsedMs.get()).coerceAtLeast(0L) * speed).roundToLong()
        }
        return (base + deltaMs + output.skippedSilenceMs()).coerceAtLeast(0L)
    }

    private fun updateAnchorPlaying() {
        anchorFrameOffset.set(output.framesPlayed())
        anchorElapsedMs.set(SystemClock.elapsedRealtime())
        anchorSpeedBits.set(playbackParams.speed.toRawBits().toLong())
        anchorPlaying.set(true)
    }

    private fun updateAnchorFrozen(explicitMs: Long? = null) {
        val pos = explicitMs ?: currentEstimatedPositionMs()
        anchorPlaying.set(false)
        anchorPosMs.set(pos.coerceAtLeast(0L))
        anchorFrameOffset.set(output.framesPlayed())
        anchorElapsedMs.set(SystemClock.elapsedRealtime())
    }

    // --- AuraPlaybackEngine implementation ---

    override fun setPauseAtEndOfMediaItems(enabled: Boolean) {
        pauseAtEndFlag = enabled
    }

    override fun updateAudioAttributes(audioAttributes: AudioAttributes, handleAudioFocus: Boolean) {
        synchronized(stateLock) {
            audioAttrs = audioAttributes
            handleAudioFocusState = handleAudioFocus
        }
        if (!handleAudioFocus) {
            abandonAudioFocus()
        } else if (playWhenReadyState) {
            requestAudioFocus()
        }
        mainHandler.post { if (!released) invalidateState() }
    }

    override fun onUsbAttached() = output.onUsbAttached()
    override fun onUsbDetached(device: UsbDevice?) = output.onUsbDetached(device)
    override fun onUsbExclusiveToggled(enabled: Boolean) = output.onSettingsChanged()
    override fun onUsbTuningChanged() = output.onSettingsChanged()
    override fun onUsbVolumeChanged(volume: Float) = output.onUsbVolumeChanged(volume)
    override fun onNativeSettingsChanged() = output.onSettingsChanged()
    override fun outputLatencyMs(): Long = output.bufferedLatencyMs()

    override fun preloadNextForMix(index: Int, mediaId: String, startPositionMs: Long) {
        if (released || !workerRunning.get()) return
        val item = synchronized(stateLock) {
            queue.getOrNull(index)?.mediaItem?.takeIf { it.mediaId == mediaId }
        } ?: return
        val uri = item.localConfiguration?.uri ?: return
        val safePosMs = startPositionMs.coerceAtLeast(0L)
        val gen = loadGeneration.get()
        val token = mixPreloadToken.get()
        val targetKey = "$token:$index:$mediaId:$safePosMs"
        synchronized(cmdLock) {
            if (mixPreloadTargetKey == targetKey) return
            mixPreloadedDecoder?.close()
            mixPreloadedDecoder = null
            mixPreloadedIndex = -1
            mixPreloadedMediaId = null
            mixPreloadedPositionMs = -1L
            mixPreloadGeneration = -1L
            mixPreloadTargetKey = targetKey
            val thread = Thread({
                var opened: NativeTrackDecoder? = null
                try {
                    val dec = NativeTrackDecoder(context, mediaId, uri, dataSourceFactory)
                    dec.open()
                    if (safePosMs > 0L) dec.seekTo(safePosMs)
                    dec.warmUp(8)
                    opened = dec
                } catch (t: Throwable) {
                    Log.w(TAG, "Mix preload failed for $mediaId: ${t.message}")
                    opened?.close()
                    opened = null
                }
                synchronized(cmdLock) {
                    if (opened != null &&
                        mixPreloadTargetKey == targetKey &&
                        mixPreloadToken.get() == token &&
                        workerRunning.get()
                    ) {
                        mixPreloadedDecoder?.close()
                        mixPreloadedDecoder = opened
                        mixPreloadedIndex = index
                        mixPreloadedMediaId = mediaId
                        mixPreloadedPositionMs = safePosMs
                        mixPreloadGeneration = gen
                    } else {
                        opened?.close()
                        if (mixPreloadTargetKey == targetKey) {
                            mixPreloadTargetKey = null
                        }
                    }
                    cmdLock.notifyAll()
                }
            }, "AuraNativeMixPreload").apply { isDaemon = true }
            mixPreloadThread = thread
            thread.start()
        }
    }

    override fun cancelMixPreload() {
        mixPreloadToken.incrementAndGet()
        synchronized(cmdLock) {
            mixPreloadedDecoder?.close()
            mixPreloadedDecoder = null
            mixPreloadedIndex = -1
            mixPreloadedMediaId = null
            mixPreloadedPositionMs = -1L
            mixPreloadGeneration = -1L
            mixPreloadTargetKey = null
            cmdLock.notifyAll()
        }
    }

    override fun handlePrepare(): ListenableFuture<*> {
        val hasItems: Boolean
        val idx: Int
        val pos: Long
        synchronized(stateLock) {
            hasItems = queue.isNotEmpty()
            idx = currentIndex.coerceIn(0, (queue.size - 1).coerceAtLeast(0))
            pos = anchorPosMs.get()
            playerErrorState = null
            if (hasItems && playbackStateValue == Player.STATE_IDLE) {
                playbackStateValue = Player.STATE_BUFFERING
            }
        }
        if (hasItems) {
            val gen = loadGeneration.incrementAndGet()
            enqueueCommand(EngineCommand.LoadTrack(idx, pos, gen))
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        setPlayWhenReadyInternal(playWhenReady)
        return Futures.immediateVoidFuture()
    }

    private fun setPlayWhenReadyInternal(playWhenReady: Boolean) {
        synchronized(stateLock) {
            if (playWhenReadyState == playWhenReady && (!playWhenReady || playbackStateValue != Player.STATE_ENDED)) {
                return
            }
            playWhenReadyState = playWhenReady
            if (playWhenReady) {
                playerErrorState = null
                suppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
            }
        }
        if (playWhenReady) {
            if (handleAudioFocusState && !requestAudioFocus()) {
                synchronized(stateLock) {
                    playWhenReadyState = false
                }
                return
            }
            val needsPrepare = synchronized(stateLock) {
                queue.isNotEmpty() && (playbackStateValue == Player.STATE_IDLE || playbackStateValue == Player.STATE_ENDED)
            }
            workerPaused.set(false)
            if (needsPrepare) {
                val restartPos = synchronized(stateLock) {
                    if (playbackStateValue == Player.STATE_ENDED) 0L else anchorPosMs.get()
                }
                synchronized(stateLock) {
                    playbackStateValue = Player.STATE_BUFFERING
                    anchorPosMs.set(restartPos)
                }
                enqueueCommand(EngineCommand.LoadTrack(currentIndex, restartPos, loadGeneration.incrementAndGet()))
            } else {
                output.start()
                if (playbackStateValue == Player.STATE_READY) {
                    updateAnchorPlaying()
                }
            }
        } else {
            resumeOnFocusGain = false
            workerPaused.set(true)
            output.pause()
            updateAnchorFrozen()
            abandonAudioFocus()
        }
        invalidateState()
    }

    override fun handleStop(): ListenableFuture<*> {
        synchronized(stateLock) {
            playWhenReadyState = false
            playbackStateValue = Player.STATE_IDLE
            playerErrorState = null
        }
        workerPaused.set(true)
        updateAnchorFrozen()
        loadGeneration.incrementAndGet()
        enqueueCommand(EngineCommand.Stop)
        abandonAudioFocus()
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        releaseEngine()
        return Futures.immediateVoidFuture()
    }

    override fun releaseEngine() {
        if (released) return
        released = true
        workerRunning.set(false)
        workerPaused.set(true)
        loadGeneration.incrementAndGet()
        enqueueCommand(EngineCommand.Shutdown)
        runCatching { context.unregisterReceiver(noisyReceiver) }
        abandonAudioFocus()
        runCatching { workerThread.join(1200) }
        output.close()
    }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> {
        synchronized(stateLock) { repeatModeState = repeatMode }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> {
        synchronized(stateLock) { shuffleEnabledState = shuffleModeEnabled }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        val currentPos = currentEstimatedPositionMs()
        synchronized(stateLock) { playbackParams = playbackParameters }
        anchorPosMs.set(currentPos)
        anchorFrameOffset.set(output.framesPlayed())
        anchorElapsedMs.set(SystemClock.elapsedRealtime())
        anchorSpeedBits.set(playbackParameters.speed.toRawBits().toLong())
        output.setPlaybackParams(playbackParameters.speed, playbackParameters.pitch)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetVolume(volume: Float): ListenableFuture<*> {
        val clamped = volume.coerceIn(0f, 1f)
        synchronized(stateLock) { volumeState = clamped }
        output.setVolume(clamped)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetAudioAttributes(audioAttributes: AudioAttributes, handleAudioFocus: Boolean): ListenableFuture<*> {
        updateAudioAttributes(audioAttributes, handleAudioFocus)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        val resolvedIdx = if (mediaItems.isEmpty()) 0 else {
            if (startIndex == C.INDEX_UNSET) 0 else startIndex.coerceIn(0, mediaItems.lastIndex)
        }
        val resolvedPos = if (startPositionMs == C.TIME_UNSET) 0L else startPositionMs.coerceAtLeast(0L)
        val shouldReload: Boolean
        synchronized(stateLock) {
            queue.clear()
            mediaItems.forEach { item ->
                val hintUs = item.mediaMetadata.durationMs?.takeIf { it > 0L }?.times(1000L) ?: C.TIME_UNSET
                queue.add(QueueEntry(mediaItem = item, durationUs = hintUs))
            }
            currentIndex = resolvedIdx
            anchorPlaying.set(false)
            anchorPosMs.set(resolvedPos)
            bufferedPosMs.set(resolvedPos)
            playerErrorState = null
            shouldReload = queue.isNotEmpty() && (playbackStateValue != Player.STATE_IDLE || playWhenReadyState)
            if (queue.isEmpty()) {
                playbackStateValue = Player.STATE_IDLE
            } else if (shouldReload) {
                playbackStateValue = Player.STATE_BUFFERING
            }
        }
        if (queue.isEmpty()) {
            loadGeneration.incrementAndGet()
            enqueueCommand(EngineCommand.Stop)
        } else if (shouldReload) {
            enqueueCommand(EngineCommand.LoadTrack(resolvedIdx, resolvedPos, loadGeneration.incrementAndGet()))
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>): ListenableFuture<*> {
        synchronized(stateLock) {
            val safeIdx = index.coerceIn(0, queue.size)
            val entries = mediaItems.map { item ->
                val hintUs = item.mediaMetadata.durationMs?.takeIf { it > 0L }?.times(1000L) ?: C.TIME_UNSET
                QueueEntry(mediaItem = item, durationUs = hintUs)
            }
            queue.addAll(safeIdx, entries)
            if (queue.size > entries.size && safeIdx <= currentIndex) {
                currentIndex += entries.size
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> {
        synchronized(stateLock) {
            val size = queue.size
            val from = fromIndex.coerceIn(0, size)
            val to = toIndex.coerceIn(from, size)
            val count = to - from
            if (count == 0) return Futures.immediateVoidFuture()
            val moved = ArrayList(queue.subList(from, to))
            val currentUid = queue.getOrNull(currentIndex)?.uid
            queue.subList(from, to).clear()
            val target = newIndex.coerceIn(0, queue.size)
            queue.addAll(target, moved)
            if (currentUid != null) {
                val updated = queue.indexOfFirst { it.uid === currentUid }
                if (updated >= 0) currentIndex = updated
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleReplaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: List<MediaItem>): ListenableFuture<*> {
        val currentChanged: Boolean
        val reloadIdx: Int
        val reloadPos: Long
        synchronized(stateLock) {
            val from = fromIndex.coerceIn(0, queue.size)
            val to = toIndex.coerceIn(from, queue.size)
            currentChanged = currentIndex in from until to
            queue.subList(from, to).clear()
            val entries = mediaItems.map { item ->
                val hintUs = item.mediaMetadata.durationMs?.takeIf { it > 0L }?.times(1000L) ?: C.TIME_UNSET
                QueueEntry(mediaItem = item, durationUs = hintUs)
            }
            queue.addAll(from, entries)
            if (queue.isEmpty()) {
                currentIndex = 0
                playbackStateValue = Player.STATE_IDLE
            } else {
                currentIndex = currentIndex.coerceIn(0, queue.lastIndex)
            }
            reloadIdx = currentIndex
            reloadPos = anchorPosMs.get()
        }
        if (currentChanged && queue.isNotEmpty() && playbackStateValue != Player.STATE_IDLE) {
            enqueueCommand(EngineCommand.LoadTrack(reloadIdx, reloadPos, loadGeneration.incrementAndGet()))
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        val needsReload: Boolean
        val targetIdx: Int
        synchronized(stateLock) {
            val from = fromIndex.coerceIn(0, queue.size)
            val to = toIndex.coerceIn(from, queue.size)
            if (from == to) return Futures.immediateVoidFuture()
            val removedCurrent = currentIndex in from until to
            queue.subList(from, to).clear()
            if (queue.isEmpty()) {
                currentIndex = 0
                playbackStateValue = Player.STATE_IDLE
                needsReload = false
                targetIdx = 0
            } else {
                if (removedCurrent) {
                    currentIndex = from.coerceIn(0, queue.lastIndex)
                    anchorPosMs.set(0L)
                    needsReload = playbackStateValue != Player.STATE_IDLE
                } else if (to <= currentIndex) {
                    currentIndex -= (to - from)
                    needsReload = false
                } else {
                    needsReload = false
                }
                targetIdx = currentIndex
            }
        }
        if (queue.isEmpty()) {
            loadGeneration.incrementAndGet()
            enqueueCommand(EngineCommand.Stop)
        } else if (needsReload) {
            enqueueCommand(EngineCommand.LoadTrack(targetIdx, 0L, loadGeneration.incrementAndGet()))
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val idx: Int
        val pos: Long
        val sameTrack: Boolean
        synchronized(stateLock) {
            if (queue.isEmpty()) return Futures.immediateVoidFuture()
            idx = if (mediaItemIndex == C.INDEX_UNSET) currentIndex else mediaItemIndex.coerceIn(0, queue.lastIndex)
            pos = if (positionMs == C.TIME_UNSET) 0L else positionMs.coerceAtLeast(0L)
            sameTrack = (idx == currentIndex) && playbackStateValue != Player.STATE_IDLE && playbackStateValue != Player.STATE_ENDED
            currentIndex = idx
            pendingDiscontinuityReason = Player.DISCONTINUITY_REASON_SEEK
            pendingDiscontinuityPosMs = pos
            playerErrorState = null
            anchorPlaying.set(false)
            anchorPosMs.set(pos)
            bufferedPosMs.set(pos)
            val mixHandoff = !sameTrack && auraMix?.isHandoffInProgress == true
            if (!sameTrack && !mixHandoff) {
                playbackStateValue = Player.STATE_BUFFERING
            }
        }
        if (sameTrack) {
            pendingSeekOverrideMs.set(pos)
            enqueueCommand(EngineCommand.SeekInTrack(pos, loadGeneration.get()))
        } else {
            pendingSeekOverrideMs.set(C.TIME_UNSET)
            val mixHandoff = auraMix?.isHandoffInProgress == true
            enqueueCommand(EngineCommand.LoadTrack(idx, pos, loadGeneration.incrementAndGet(), mixHandoff))
        }
        return Futures.immediateVoidFuture()
    }

    // --- Worker thread: decoding, DSP push, gapless preload ---

    private fun enqueueCommand(cmd: EngineCommand) {
        synchronized(cmdLock) {
            if (cmd is EngineCommand.LoadTrack || cmd is EngineCommand.Stop || cmd is EngineCommand.Shutdown) {
                cmdQueue.removeAll { it is EngineCommand.LoadTrack || it is EngineCommand.SeekInTrack }
            } else if (cmd is EngineCommand.SeekInTrack) {
                cmdQueue.removeAll { it is EngineCommand.SeekInTrack }
                val last = cmdQueue.lastOrNull()
                if (last is EngineCommand.LoadTrack && last.generation == cmd.generation) {
                    cmdQueue.removeLast()
                    cmdQueue.addLast(last.copy(positionMs = cmd.positionMs, mixHandoff = false))
                    cmdLock.notifyAll()
                    return
                }
            }
            cmdQueue.addLast(cmd)
            cmdLock.notifyAll()
        }
    }

    private fun pollCommand(): EngineCommand? = synchronized(cmdLock) {
        if (cmdQueue.isEmpty()) null else cmdQueue.removeFirst()
    }

    private fun waitForWork(timeoutMs: Long) {
        synchronized(cmdLock) {
            if (cmdQueue.isEmpty()) {
                runCatching { cmdLock.wait(timeoutMs) }
            }
        }
    }

    private fun runWorkerLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var activeDecoder: NativeTrackDecoder? = null
        var activeIndex = -1
        var activeGen = -1L
        var preloadedDecoder: NativeTrackDecoder? = null
        var preloadedIndex = -1
        var preloadingStarted = false
        var preloadThread: Thread? = null
        var lastChunkEncoding = C.ENCODING_PCM_FLOAT
        var lastChunkChannels = 2
        var lastChunkSampleRate = 48_000
        var lastChunkTimeUs = 0L
        var lastChunkFrames = 0
        var awaitingMixHandoffAlign = false
        var mixHandoffStartedMs = 0L
        var mixHandoffSkippedUs = 0L
        var mixHoldStartedMs = 0L

        fun closeRegularDecoders() {
            activeDecoder?.close()
            activeDecoder = null
            preloadedDecoder?.close()
            preloadedDecoder = null
            preloadedIndex = -1
            preloadingStarted = false
        }

        fun closeAllDecoders() {
            closeRegularDecoders()
            cancelMixPreload()
        }

        fun takeMatchingMixPreload(index: Int, mediaId: String, positionMs: Long): NativeTrackDecoder? =
            synchronized(cmdLock) {
                val dec = mixPreloadedDecoder
                if (dec != null &&
                    mixPreloadedIndex == index &&
                    mixPreloadedMediaId == mediaId &&
                    abs(mixPreloadedPositionMs - positionMs) <= 80L
                ) {
                    mixPreloadedDecoder = null
                    mixPreloadedIndex = -1
                    mixPreloadedMediaId = null
                    mixPreloadedPositionMs = -1L
                    mixPreloadGeneration = -1L
                    mixPreloadTargetKey = null
                    dec
                } else {
                    null
                }
            }

        fun isMixPreloadInFlight(index: Int, mediaId: String, positionMs: Long): Boolean =
            synchronized(cmdLock) {
                val t = mixPreloadThread
                val key = mixPreloadTargetKey
                t != null && t.isAlive && key != null && key.contains(":$index:$mediaId:") &&
                    key.substringAfterLast(':').toLongOrNull()?.let { abs(it - positionMs) <= 80L } == true
            }

        fun applyTrackMetadata(index: Int, decoder: NativeTrackDecoder, seekPosMs: Long, isAutoTransition: Boolean) {
            val probedFormat = decoder.format
            val builtTracks = if (probedFormat != null) {
                val enriched = probedFormat.buildUpon()
                    .setSampleRate(decoder.outputSampleRate.takeIf { it > 0 } ?: probedFormat.sampleRate)
                    .setChannelCount(decoder.outputChannels.takeIf { it > 0 } ?: probedFormat.channelCount)
                    .build()
                Tracks(listOf(Tracks.Group(TrackGroup(enriched), false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true))))
            } else {
                Tracks.EMPTY
            }
            val rgMode = effects.nativeReplayGainMode
            val rgDb = decoder.replayGain.computeDb(rgMode).toFloat()
            val rgLin = decoder.replayGain.computeLinear(rgMode)
            output.setReplayGain(rgLin, rgDb)

            mainHandler.post {
                if (released) return@post
                synchronized(stateLock) {
                    queue.getOrNull(index)?.let { entry ->
                        if (decoder.durationUs != C.TIME_UNSET && decoder.durationUs > 0L) {
                            entry.durationUs = decoder.durationUs
                        }
                        entry.isSeekable = decoder.isSeekable
                        entry.tracks = builtTracks
                    }
                    if (isAutoTransition) {
                        currentIndex = index
                        pendingDiscontinuityReason = Player.DISCONTINUITY_REASON_AUTO_TRANSITION
                        pendingDiscontinuityPosMs = seekPosMs
                    }
                    playbackStateValue = Player.STATE_READY
                    anchorPosMs.set(seekPosMs)
                    if (playWhenReadyState && suppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                        updateAnchorPlaying()
                    }
                }
                invalidateState()
            }
        }

        while (workerRunning.get()) {
            when (val cmd = pollCommand()) {
                is EngineCommand.Shutdown -> {
                    closeAllDecoders()
                    return
                }
                is EngineCommand.Stop -> {
                    closeAllDecoders()
                    output.pause()
                    output.flush()
                    activeIndex = -1
                    continue
                }
                is EngineCommand.SeekInTrack -> {
                    pendingSeekOverrideMs.set(C.TIME_UNSET)
                    val dec = activeDecoder
                    if (dec != null && cmd.generation == activeGen) {
                        output.flush()
                        auraSing?.onAudioSinkFlush()
                        auraMix?.onSinkReset()
                        awaitingMixHandoffAlign = false
                        dec.seekTo(cmd.positionMs)
                        preloadedDecoder?.close()
                        preloadedDecoder = null
                        preloadedIndex = -1
                        preloadingStarted = false
                        mainHandler.post {
                            if (released) return@post
                            anchorPosMs.set(cmd.positionMs)
                            if (playWhenReadyState && suppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
                                updateAnchorPlaying()
                            }
                            invalidateState()
                        }
                    } else if (dec == null && cmd.generation == loadGeneration.get()) {
                        val fallbackIdx = synchronized(stateLock) { currentIndex }
                        enqueueCommand(EngineCommand.LoadTrack(fallbackIdx, cmd.positionMs, loadGeneration.incrementAndGet()))
                    }
                    continue
                }
                is EngineCommand.LoadTrack -> {
                    val staleActiveForMix: NativeTrackDecoder?
                    val stalePreloadForMix: NativeTrackDecoder?
                    if (!cmd.mixHandoff) {
                        staleActiveForMix = null
                        stalePreloadForMix = null
                        closeAllDecoders()
                    } else {
                        // Detach old decoders without blocking Track B handoff on close().
                        staleActiveForMix = activeDecoder
                        activeDecoder = null
                        stalePreloadForMix = preloadedDecoder
                        preloadedDecoder = null
                        preloadedIndex = -1
                        preloadingStarted = false
                    }
                    activeGen = cmd.generation
                    activeIndex = cmd.index
                    val entry = synchronized(stateLock) { queue.getOrNull(cmd.index)?.mediaItem }
                    val uri = entry?.localConfiguration?.uri
                    if (entry == null || uri == null) {
                        cancelMixPreload()
                        mainHandler.post {
                            if (!released) {
                                synchronized(stateLock) { playbackStateValue = Player.STATE_IDLE }
                                invalidateState()
                            }
                        }
                        continue
                    }
                    try {
                        var bridgePumpedMs = 0L
                        val dec: NativeTrackDecoder? = if (cmd.mixHandoff) {
                            var readyDec = takeMatchingMixPreload(cmd.index, entry.mediaId, cmd.positionMs)
                            if (readyDec == null) {
                                val fallbackLock = Any()
                                var fallbackDec: NativeTrackDecoder? = null
                                var fallbackErr: Throwable? = null
                                var fallbackDone = false
                                val waitingForPreload = isMixPreloadInFlight(cmd.index, entry.mediaId, cmd.positionMs)
                                if (!waitingForPreload) {
                                    Thread({
                                        try {
                                            val d = NativeTrackDecoder(context, entry.mediaId, uri, dataSourceFactory)
                                            d.open()
                                            if (cmd.positionMs > 0L) d.seekTo(cmd.positionMs)
                                            d.warmUp(2)
                                            synchronized(fallbackLock) {
                                                fallbackDec = d
                                                fallbackDone = true
                                            }
                                        } catch (t: Throwable) {
                                            synchronized(fallbackLock) {
                                                fallbackErr = t
                                                fallbackDone = true
                                            }
                                        }
                                    }, "AuraNativeMixHandoffOpen").apply { isDaemon = true; start() }
                                }
                                val waitStartMs = SystemClock.elapsedRealtime()
                                while (workerRunning.get() && cmd.generation == loadGeneration.get()) {
                                    readyDec = takeMatchingMixPreload(cmd.index, entry.mediaId, cmd.positionMs)
                                    if (readyDec != null) break
                                    val fb = synchronized(fallbackLock) {
                                        if (fallbackDone) fallbackDec.also { fallbackDec = null } else null
                                    }
                                    if (fb != null) {
                                        readyDec = fb
                                        break
                                    }
                                    val err = synchronized(fallbackLock) { fallbackErr }
                                    if (err != null) throw err
                                    if (SystemClock.elapsedRealtime() - waitStartMs >= MIX_HANDOFF_OPEN_WAIT_MS) {
                                        break
                                    }
                                    val hold = mixHoldChunk(
                                        encoding = lastChunkEncoding,
                                        channels = lastChunkChannels,
                                        sampleRate = lastChunkSampleRate,
                                        lastTimeUs = lastChunkTimeUs,
                                        lastFrames = lastChunkFrames,
                                    )
                                    if (hold != null) {
                                        writeProcessedChunk(hold, allowSilenceSkip = false, timeUs = hold.timeUs)
                                        lastChunkTimeUs = hold.timeUs
                                        lastChunkFrames = holdFrames(hold)
                                        bridgePumpedMs += 10L
                                        runCatching { Thread.sleep(6L) }
                                    } else {
                                        runCatching { Thread.sleep(4L) }
                                    }
                                }
                                // Close any late fallback decoder if generation changed or timed out.
                                synchronized(fallbackLock) {
                                    fallbackDec?.close()
                                    fallbackDec = null
                                }
                            }
                            if (readyDec == null && cmd.generation == loadGeneration.get() && workerRunning.get()) {
                                // Last resort synchronous open only if preload & async open both stalled
                                val d = NativeTrackDecoder(context, entry.mediaId, uri, dataSourceFactory)
                                d.open()
                                if (cmd.positionMs > 0L) d.seekTo(cmd.positionMs)
                                readyDec = d
                            }
                            readyDec
                        } else {
                            val d = NativeTrackDecoder(context, entry.mediaId, uri, dataSourceFactory)
                            d.open()
                            if (cmd.positionMs > 0L) {
                                d.seekTo(cmd.positionMs)
                            }
                            d
                        }
                        if (dec == null || cmd.generation != loadGeneration.get() || !workerRunning.get()) {
                            dec?.close()
                            continue
                        }
                        var keptRunningStream = false
                        if (cmd.mixHandoff) {
                            auraMix?.onHandoffFlushBoundary()
                            val canKeepStream = (dec.outputChannels == lastChunkChannels) &&
                                (dec.outputSampleRate == lastChunkSampleRate || !output.isUsbExclusiveActive())
                            if (canKeepStream) {
                                // Keep the running AAudio/AudioTrack stream alive across AuraMix Track A -> B.
                                if (dec.outputSampleRate != lastChunkSampleRate) {
                                    output.updateSourceSampleRateSeamless(dec.outputSampleRate)
                                }
                                awaitingMixHandoffAlign = true
                                mixHandoffStartedMs = SystemClock.elapsedRealtime()
                                keptRunningStream = true
                            } else {
                                auraMix?.onHandoffFormatChanged()
                                awaitingMixHandoffAlign = false
                                output.configure(dec.outputSampleRate, dec.outputChannels)
                                output.flush()
                                auraSing?.onAudioSinkFlush()
                            }
                        } else {
                            auraMix?.onSinkReset()
                            awaitingMixHandoffAlign = false
                            output.configure(dec.outputSampleRate, dec.outputChannels)
                            output.flush()
                            auraSing?.onAudioSinkFlush()
                        }
                        if (!workerPaused.get() && !keptRunningStream) {
                            output.start()
                        }
                        val overridePos = pendingSeekOverrideMs.getAndSet(C.TIME_UNSET)
                        var effectivePosMs = (cmd.positionMs + bridgePumpedMs).coerceAtLeast(0L)
                        if (overridePos != C.TIME_UNSET && !cmd.mixHandoff) {
                            dec.seekTo(overridePos)
                            synchronized(cmdLock) {
                                cmdQueue.removeAll { it is EngineCommand.SeekInTrack && it.generation == cmd.generation }
                            }
                            effectivePosMs = overridePos.coerceAtLeast(0L)
                        }
                        activeDecoder = dec
                        mixHoldStartedMs = 0L
                        if (cmd.mixHandoff) {
                            lastChunkTimeUs = effectivePosMs * 1000L
                            lastChunkFrames = 0
                            mixHandoffSkippedUs = 0L
                            if (staleActiveForMix != null || stalePreloadForMix != null) {
                                Thread({
                                    runCatching { staleActiveForMix?.close() }
                                    runCatching { stalePreloadForMix?.close() }
                                }, "AuraNativeCloseOld").apply { isDaemon = true; start() }
                            }
                        }
                        applyTrackMetadata(cmd.index, dec, effectivePosMs, isAutoTransition = false)
                    } catch (t: Throwable) {
                        runCatching { staleActiveForMix?.close() }
                        runCatching { stalePreloadForMix?.close() }
                        Log.e(TAG, "Failed to load track ${entry.mediaId}: ${t.message}", t)
                        if (cmd.generation == loadGeneration.get()) {
                            mainHandler.post {
                                if (released) return@post
                                synchronized(stateLock) {
                                    playerErrorState = PlaybackException(
                                        t.message ?: "Aura Native decode error",
                                        t,
                                        PlaybackException.ERROR_CODE_DECODING_FAILED,
                                    )
                                    playbackStateValue = Player.STATE_IDLE
                                    playWhenReadyState = false
                                }
                                workerPaused.set(true)
                                output.pause()
                                invalidateState()
                            }
                        }
                    }
                    continue
                }
                null -> Unit
            }

            val dec = activeDecoder
            if (dec == null || workerPaused.get()) {
                waitForWork(25L)
                continue
            }

            // Trigger gapless preload ~4 seconds before track end (skip when AuraMix owns the transition)
            val curPosMs = currentEstimatedPositionMs()
            val durMs = if (dec.durationUs != C.TIME_UNSET && dec.durationUs > 0L) dec.durationUs / 1000L else -1L
            val mixOwnsTransition = auraMix?.currentState != null && auraMix.currentState != AuraMixAudioEngine.State.IDLE
            if (!preloadingStarted && !pauseAtEndFlag && !mixOwnsTransition && durMs > 0L && durMs - curPosMs <= 4_000L) {
                val nextIdx = computeNextIndex(activeIndex)
                if (nextIdx != C.INDEX_UNSET) {
                    val nextItem = synchronized(stateLock) { queue.getOrNull(nextIdx)?.mediaItem }
                    val nextUri = nextItem?.localConfiguration?.uri
                    if (nextItem != null && nextUri != null) {
                        preloadingStarted = true
                        val capturedGen = activeGen
                        preloadThread = Thread({
                            runCatching {
                                val nextDec = NativeTrackDecoder(context, nextItem.mediaId, nextUri, dataSourceFactory)
                                nextDec.open()
                                if (capturedGen == loadGeneration.get() && workerRunning.get()) {
                                    synchronized(cmdLock) {
                                        preloadedDecoder?.close()
                                        preloadedDecoder = nextDec
                                        preloadedIndex = nextIdx
                                    }
                                } else {
                                    nextDec.close()
                                }
                            }
                        }, "AuraNativePreload").apply {
                            isDaemon = true
                            start()
                        }
                    }
                }
            }

            val chunk = try {
                dec.nextChunk()
            } catch (t: Throwable) {
                Log.e(TAG, "Decode error: ${t.message}", t)
                null
            }

            if (chunk == null) {
                // Keep feeding AuraMix bridge audio instead of auto-advancing in normal/gapless mode.
                if (auraMix?.isActivelyMixing == true) {
                    val nowMs = SystemClock.elapsedRealtime()
                    if (mixHoldStartedMs == 0L) mixHoldStartedMs = nowMs
                    if (nowMs - mixHoldStartedMs <= MIX_HOLD_TIMEOUT_MS) {
                        val hold = mixHoldChunk(
                            encoding = lastChunkEncoding,
                            channels = lastChunkChannels,
                            sampleRate = lastChunkSampleRate,
                            lastTimeUs = lastChunkTimeUs,
                            lastFrames = lastChunkFrames,
                        )
                        if (hold != null) {
                            writeProcessedChunk(hold, allowSilenceSkip = false)
                            lastChunkTimeUs = hold.timeUs
                            lastChunkFrames = holdFrames(hold)
                        } else {
                            waitForWork(8L)
                        }
                        continue
                    }
                    auraMix.cancel()
                    mixHoldStartedMs = 0L
                }
                // EOF reached: check sleep timer / pauseAtEndOfMediaItems first
                if (pauseAtEndFlag) {
                    activeDecoder?.close()
                    activeDecoder = null
                    mainHandler.post {
                        if (released) return@post
                        synchronized(stateLock) {
                            playWhenReadyState = false
                            playbackStateValue = Player.STATE_ENDED
                        }
                        workerPaused.set(true)
                        output.pause()
                        updateAnchorFrozen()
                        invalidateState()
                    }
                    continue
                }

                // Attempt seamless gapless transition to preloaded next track
                val nextIdx = computeNextIndex(activeIndex)
                if (nextIdx == C.INDEX_UNSET) {
                    activeDecoder?.close()
                    activeDecoder = null
                    mainHandler.post {
                        if (released) return@post
                        synchronized(stateLock) {
                            playWhenReadyState = false
                            playbackStateValue = Player.STATE_ENDED
                        }
                        workerPaused.set(true)
                        output.pause()
                        updateAnchorFrozen()
                        invalidateState()
                    }
                    continue
                }

                // Wait briefly if preload thread is nearly done
                preloadThread?.let { if (it.isAlive) runCatching { it.join(150) } }
                val readyPreload: NativeTrackDecoder?
                val readyIdx: Int
                synchronized(cmdLock) {
                    if (preloadedDecoder != null && preloadedIndex == nextIdx) {
                        readyPreload = preloadedDecoder
                        readyIdx = preloadedIndex
                        preloadedDecoder = null
                        preloadedIndex = -1
                    } else {
                        readyPreload = null
                        readyIdx = nextIdx
                    }
                }
                preloadingStarted = false
                activeDecoder?.close()
                activeDecoder = null

                if (readyPreload != null) {
                    // Seamless zero-gap handoff: keep running AAudio/USB stream alive if format matches!
                    output.configure(readyPreload.outputSampleRate, readyPreload.outputChannels)
                    activeDecoder = readyPreload
                    activeIndex = readyIdx
                    applyTrackMetadata(readyIdx, readyPreload, seekPosMs = 0L, isAutoTransition = true)
                } else {
                    val nextItem = synchronized(stateLock) { queue.getOrNull(readyIdx)?.mediaItem }
                    val nextUri = nextItem?.localConfiguration?.uri
                    if (nextItem != null && nextUri != null) {
                        try {
                            val nextDec = NativeTrackDecoder(context, nextItem.mediaId, nextUri, dataSourceFactory)
                            nextDec.open()
                            output.configure(nextDec.outputSampleRate, nextDec.outputChannels)
                            activeDecoder = nextDec
                            activeIndex = readyIdx
                            applyTrackMetadata(readyIdx, nextDec, seekPosMs = 0L, isAutoTransition = true)
                        } catch (t: Throwable) {
                            Log.e(TAG, "Auto-advance load failed: ${t.message}", t)
                            mainHandler.post {
                                if (!released) {
                                    synchronized(stateLock) {
                                        playWhenReadyState = false
                                        playbackStateValue = Player.STATE_ENDED
                                    }
                                    workerPaused.set(true)
                                    output.pause()
                                    invalidateState()
                                }
                            }
                        }
                    }
                }
                continue
            }

            mixHoldStartedMs = 0L
            lastChunkEncoding = chunk.encoding
            lastChunkChannels = chunk.channels
            lastChunkSampleRate = chunk.sampleRate
            lastChunkTimeUs = resolvedChunkTimeUs(chunk, lastChunkTimeUs, lastChunkFrames, chunk.sampleRate)
            lastChunkFrames = holdFrames(chunk)

            if (awaitingMixHandoffAlign) {
                val elapsed = SystemClock.elapsedRealtime() - mixHandoffStartedMs
                if (elapsed > MIX_HANDOFF_WATCHDOG_MS) {
                    awaitingMixHandoffAlign = false
                    mixHandoffSkippedUs = 0L
                    auraMix?.onSinkReset()
                    output.flush()
                } else if (!alignMixHandoffChunk(chunk, lastChunkTimeUs)) {
                    val skippedUs = (lastChunkFrames.toLong() * 1_000_000L) / chunk.sampleRate.coerceAtLeast(1)
                    mixHandoffSkippedUs += skippedUs
                    if (mixHandoffSkippedUs > 1_500_000L) {
                        auraMix?.forceStartSpliceAtCurrentPosition(chunk.sampleRate)
                        awaitingMixHandoffAlign = false
                        mixHandoffSkippedUs = 0L
                    } else {
                        continue
                    }
                } else {
                    awaitingMixHandoffAlign = false
                    mixHandoffSkippedUs = 0L
                }
            }

            writeProcessedChunk(chunk, allowSilenceSkip = auraMix?.isAudioMixingActive != true, timeUs = lastChunkTimeUs)
        }
        closeAllDecoders()
    }

    private fun resolvedChunkTimeUs(
        chunk: NativeTrackDecoder.PcmChunk,
        lastTimeUs: Long,
        lastFrames: Int,
        sampleRate: Int,
    ): Long {
        if (chunk.timeUs != C.TIME_UNSET) return chunk.timeUs
        val advanceUs = (lastFrames.coerceAtLeast(0).toLong() * 1_000_000L) / sampleRate.coerceAtLeast(1)
        return (lastTimeUs + advanceUs).coerceAtLeast(0L)
    }

    private fun holdFrames(chunk: NativeTrackDecoder.PcmChunk): Int {
        val frameBytes = NativeTrackDecoder.bytesPerSample(chunk.encoding) * chunk.channels.coerceAtLeast(1)
        return if (frameBytes > 0) chunk.buffer.remaining() / frameBytes else 0
    }

    private fun mixHoldChunk(
        encoding: Int,
        channels: Int,
        sampleRate: Int,
        lastTimeUs: Long,
        lastFrames: Int,
    ): NativeTrackDecoder.PcmChunk? {
        val safeRate = sampleRate.coerceAtLeast(8_000)
        val safeCh = channels.coerceAtLeast(1)
        val frames = (safeRate / 100).coerceAtLeast(1)
        val bytes = frames * safeCh * NativeTrackDecoder.bytesPerSample(encoding)
        if (bytes <= 0) return null
        val buffer = java.nio.ByteBuffer.allocateDirect(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val advanceUs = (lastFrames.coerceAtLeast(frames).toLong() * 1_000_000L) / safeRate
        return NativeTrackDecoder.PcmChunk(
            buffer = buffer,
            timeUs = lastTimeUs + advanceUs,
            encoding = encoding,
            channels = safeCh,
            sampleRate = safeRate,
        )
    }

    private fun alignMixHandoffChunk(chunk: NativeTrackDecoder.PcmChunk, timeUs: Long): Boolean {
        val mix = auraMix ?: return true
        val chunkFrames = holdFrames(chunk).coerceAtLeast(1)
        val skipFrames = mix.alignHandoff(timeUs, chunk.sampleRate, chunkFrames)
        val frameBytes = NativeTrackDecoder.bytesPerSample(chunk.encoding) * chunk.channels.coerceAtLeast(1)
        val skipBytes = skipFrames * frameBytes
        if (skipBytes >= chunk.buffer.remaining()) {
            chunk.buffer.position(chunk.buffer.limit())
            return false
        }
        if (skipBytes > 0) {
            chunk.buffer.position(chunk.buffer.position() + skipBytes)
        }
        return chunk.buffer.hasRemaining()
    }

    private fun writeProcessedChunk(
        chunk: NativeTrackDecoder.PcmChunk,
        allowSilenceSkip: Boolean,
        timeUs: Long = chunk.timeUs.let { if (it != C.TIME_UNSET) it else 0L },
    ) {
        auraSing?.processAudioChunk(chunk.buffer, timeUs, chunk.encoding, chunk.channels, chunk.sampleRate)
        auraMix?.processAudioChunk(chunk.buffer, timeUs, chunk.encoding, chunk.channels, chunk.sampleRate, ptsIsSongTime = true)
        while (workerRunning.get() && !workerPaused.get()) {
            val ok = output.writeChunk(
                chunk.buffer,
                chunk.encoding,
                chunk.channels,
                chunk.sampleRate,
                allowSilenceSkip = allowSilenceSkip,
            )
            if (ok) {
                val endMs = (timeUs / 1000L).coerceAtLeast(0L)
                if (endMs > bufferedPosMs.get()) bufferedPosMs.set(endMs)
                return
            }
            runCatching { Thread.sleep(4L) }
        }
    }

    private fun computeNextIndex(fromIndex: Int): Int = synchronized(stateLock) {
        if (queue.isEmpty()) return C.INDEX_UNSET
        if (repeatModeState == Player.REPEAT_MODE_ONE) return fromIndex.coerceIn(0, queue.lastIndex)
        if (shuffleEnabledState && queue.size > 1) {
            var next = kotlin.random.Random.nextInt(queue.size)
            if (next == fromIndex) next = (fromIndex + 1) % queue.size
            return next
        }
        val next = fromIndex + 1
        return when {
            next in queue.indices -> next
            repeatModeState == Player.REPEAT_MODE_ALL -> 0
            else -> C.INDEX_UNSET
        }
    }

    private fun requestAudioFocus(): Boolean {
        val am = audioManager ?: return true
        val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AndroidAudioAttributes.Builder()
                    .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
                    .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setOnAudioFocusChangeListener(focusListener, mainHandler)
            .build()
            .also { focusRequest = it }
        return am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        focusRequest?.let { runCatching { am.abandonAudioFocusRequest(it) } }
    }

    companion object {
        private const val TAG = "AuraNativePlayer"
        private const val MIX_HANDOFF_OPEN_WAIT_MS = 2_800L
        private const val MIX_HANDOFF_WATCHDOG_MS = 3_000L
        private const val MIX_HOLD_TIMEOUT_MS = 5_500L
    }
}
