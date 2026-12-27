// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.player

import android.content.Context
import android.graphics.Matrix
import android.net.Uri
import android.os.Handler
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.FileDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.metadata.MetadataOutput
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextOutput
import kotlinx.coroutines.delay
import java.io.File
import java.util.ArrayList
import kotlin.math.abs
import kotlin.math.max

/**
 * Video-only RenderersFactory for silent looping motion covers.
 * Skips audio, subtitle, metadata, camera-motion, and extension audio decoders to reduce
 * startup latency, memory footprint, and teardown overhead.
 */
@OptIn(UnstableApi::class)
private class MotionCoverRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    init {
        setEnableDecoderFallback(true)
    }

    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) = Unit

    override fun buildTextRenderers(
        context: Context,
        output: TextOutput,
        outputLooper: android.os.Looper,
        extensionRendererMode: Int,
        out: ArrayList<Renderer>,
    ) = Unit

    override fun buildMetadataRenderers(
        context: Context,
        output: MetadataOutput,
        outputLooper: android.os.Looper,
        extensionRendererMode: Int,
        out: ArrayList<Renderer>,
    ) = Unit

    override fun buildCameraMotionRenderers(
        context: Context,
        extensionRendererMode: Int,
        out: ArrayList<Renderer>,
    ) = Unit
}

private class MotionVideoTransformState {
    val matrix = Matrix()
    var videoWidth: Int = 0
    var videoHeight: Int = 0
    private var lastViewW: Int = 0
    private var lastViewH: Int = 0
    private var lastVideoW: Int = 0
    private var lastVideoH: Int = 0

    fun resetApplied() {
        lastViewW = 0
        lastViewH = 0
        lastVideoW = 0
        lastVideoH = 0
    }

    fun applyIfNeeded(view: TextureView?) {
        if (view == null) return
        val vw = videoWidth
        val vh = videoHeight
        val viewW = view.width
        val viewH = view.height
        if (vw <= 0 || vh <= 0 || viewW <= 0 || viewH <= 0) return
        if (viewW == lastViewW && viewH == lastViewH && vw == lastVideoW && vh == lastVideoH) return
        lastViewW = viewW
        lastViewH = viewH
        lastVideoW = vw
        lastVideoH = vh

        val viewWf = viewW.toFloat()
        val viewHf = viewH.toFloat()
        val scale = max(viewWf / vw.toFloat(), viewHf / vh.toFloat())
        val postScaleX = (vw * scale) / viewWf
        val postScaleY = (vh * scale) / viewHf
        matrix.reset()
        matrix.setScale(postScaleX, postScaleY, viewWf * 0.5f, viewHf * 0.5f)
        view.setTransform(matrix)
    }
}

private const val MOTION_COVER_IDLE_STOP_DELAY_MS = 350L

/**
 * Renders a cached Apple Music motion cover video inside Compose with TextureView + CENTER_CROP
 * matrix scaling so parent rounded clipping, blur effects, and immersive feather masks apply.
 */
@OptIn(UnstableApi::class)
@Composable
internal fun AnimatedMotionCoverVideo(
    videoPath: String,
    playing: Boolean,
    visibleAlpha: Float = 1f,
    releaseWhenPaused: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    var lifecycleResumed by remember { mutableStateOf(true) }
    LifecycleResumeEffect(Unit) {
        lifecycleResumed = true
        onPauseOrDispose { lifecycleResumed = false }
    }

    var firstFrameRendered by remember(videoPath) { mutableStateOf(false) }
    val transformState = remember { MotionVideoTransformState() }
    val textureViewHolder = remember { arrayOfNulls<TextureView>(1) }
    var loadedPath by remember { mutableStateOf<String?>(null) }
    var stoppedForIdle by remember { mutableStateOf(false) }

    val exoPlayer = remember(appContext) {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 1500,
                /* maxBufferMs = */ 3000,
                /* bufferForPlaybackMs = */ 100,
                /* bufferForPlaybackAfterRebufferMs = */ 250,
            )
            .setTargetBufferBytes(2 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        ExoPlayer.Builder(appContext, MotionCoverRenderersFactory(appContext))
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(FileDataSource.Factory()))
            .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF)
            .setHandleAudioBecomingNoisy(false)
            .build()
            .apply {
                repeatMode = Player.REPEAT_MODE_ONE
                volume = 0f
            }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                firstFrameRendered = true
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                transformState.videoWidth = videoSize.width
                transformState.videoHeight = videoSize.height
                transformState.applyIfNeeded(textureViewHolder[0])
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.setVideoTextureView(null)
            textureViewHolder[0] = null
            exoPlayer.release()
        }
    }

    val effectivePlaying = playing && lifecycleResumed
    val isHidden = visibleAlpha <= 0.001f

    LaunchedEffect(videoPath, effectivePlaying, isHidden, lifecycleResumed, releaseWhenPaused) {
        if (effectivePlaying) {
            val needsLoad = loadedPath != videoPath
            if (needsLoad) {
                firstFrameRendered = false
                transformState.videoWidth = 0
                transformState.videoHeight = 0
                transformState.resetApplied()
                exoPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(File(videoPath))))
                loadedPath = videoPath
                stoppedForIdle = false
                exoPlayer.prepare()
            } else if (stoppedForIdle || exoPlayer.playbackState == Player.STATE_IDLE) {
                firstFrameRendered = false
                stoppedForIdle = false
                exoPlayer.prepare()
            }
            exoPlayer.playWhenReady = true
        } else {
            exoPlayer.playWhenReady = false
            if (!lifecycleResumed) {
                if (loadedPath != null && !stoppedForIdle) {
                    exoPlayer.stop()
                    stoppedForIdle = true
                    firstFrameRendered = false
                }
            } else if (isHidden || releaseWhenPaused) {
                delay(MOTION_COVER_IDLE_STOP_DELAY_MS)
                if (loadedPath != null && !stoppedForIdle) {
                    exoPlayer.stop()
                    stoppedForIdle = true
                    firstFrameRendered = false
                }
            }
        }
    }

    val videoAlphaState = animateFloatAsState(
        targetValue = if (firstFrameRendered) 1f else 0f,
        animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
        label = "motionCoverVideoAlpha",
    )

    Box(modifier) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    isOpaque = false
                    alpha = 0f
                    addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                        transformState.applyIfNeeded(v as TextureView)
                    }
                    textureViewHolder[0] = this
                    transformState.resetApplied()
                    exoPlayer.setVideoTextureView(this)
                }
            },
            update = { view ->
                if (textureViewHolder[0] !== view) {
                    textureViewHolder[0] = view
                    transformState.resetApplied()
                    exoPlayer.setVideoTextureView(view)
                }
                val effectiveAlpha = (videoAlphaState.value * visibleAlpha).coerceIn(0f, 1f)
                if (abs(view.alpha - effectiveAlpha) > 0.0005f) {
                    view.alpha = effectiveAlpha
                }
                transformState.applyIfNeeded(view)
            },
        )
    }
}
