// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.drawable.Animatable2
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.view.TextureView
import android.widget.ImageView
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import btm.m.auraplayer.BuildConfig
import btm.m.auraplayer.MainActivity
import btm.m.auraplayer.R
import btm.m.auraplayer.data.MotionMediaKind
import btm.m.auraplayer.data.MotionPhotoInfo
import btm.m.auraplayer.data.MotionPhotoSupport
import btm.m.auraplayer.data.SplashAccentMode
import btm.m.auraplayer.data.SplashBackgroundMode
import btm.m.auraplayer.data.SplashExitTransition
import btm.m.auraplayer.data.SplashLayoutStyle
import btm.m.auraplayer.data.SplashLivePhotoPlayMode
import btm.m.auraplayer.data.SplashPreset
import btm.m.auraplayer.data.SplashScreenConfig
import btm.m.auraplayer.data.SplashThemeMode
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.effects.vibrancy
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.Shadow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

private val SplashEaseOut = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

@Composable
internal fun SplashScreenOverlay(
    config: SplashScreenConfig,
    currentArtwork: String,
    isPreview: Boolean = false,
    replayNonce: Int = 0,
    onFinished: () -> Unit,
) {
    val context = LocalContext.current
    val appDark = MiuixTheme.colorScheme.surface.luminance() < 0.5f
    val resolvedBg = config.resolvedBackgroundMode()
    val hasPhotoBg = (resolvedBg == SplashBackgroundMode.CUSTOM_IMAGE && config.customImagePath.isNotBlank()) ||
        (resolvedBg == SplashBackgroundMode.TRACK_COVER && currentArtwork.isNotBlank())
    val darkSurface = when {
        hasPhotoBg -> true
        config.themeMode == SplashThemeMode.DARK -> true
        config.themeMode == SplashThemeMode.LIGHT -> false
        else -> appDark
    }

    DisposableEffect(context, darkSurface) {
        val activity = context as? MainActivity
        val controller = activity?.let { WindowCompat.getInsetsController(it.window, it.window.decorView) }
        val prevLightStatus = controller?.isAppearanceLightStatusBars
        val prevLightNav = controller?.isAppearanceLightNavigationBars
        if (controller != null) {
            controller.isAppearanceLightStatusBars = !darkSurface
            controller.isAppearanceLightNavigationBars = !darkSurface
        }
        onDispose {
            if (controller != null && prevLightStatus != null && prevLightNav != null) {
                controller.isAppearanceLightStatusBars = prevLightStatus
                controller.isAppearanceLightNavigationBars = prevLightNav
            }
        }
    }

    val scope = rememberCoroutineScope()
    val enterProgress = remember(replayNonce) { Animatable(0f) }
    val exitProgress = remember(replayNonce) { Animatable(0f) }
    var elapsedProgress by remember(replayNonce) { mutableFloatStateOf(0f) }
    var remainingMs by remember(replayNonce) { mutableStateOf(config.durationMs) }
    var dismissing by remember(replayNonce) { mutableStateOf(false) }

    fun triggerExit() {
        if (dismissing) return
        dismissing = true
        scope.launch {
            exitProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = 320, easing = SplashEaseOut),
            )
            onFinished()
        }
    }

    BackHandler(enabled = isPreview || config.tapToSkip) {
        triggerExit()
    }

    LaunchedEffect(replayNonce, config.durationMs) {
        val totalMs = config.durationMs.coerceAtLeast(400)
        launch {
            enterProgress.animateTo(
                targetValue = 1f,
                animationSpec = tween(
                    durationMillis = (totalMs * 0.42f).toInt().coerceIn(220, 560),
                    easing = SplashEaseOut,
                ),
            )
        }
        val startNanos = withFrameNanos { it }
        val durationNanos = totalMs * 1_000_000L
        while (isActive && !dismissing) {
            val now = withFrameNanos { it }
            val elapsed = (now - startNanos).coerceAtLeast(0L)
            val fraction = (elapsed.toFloat() / durationNanos.toFloat()).coerceIn(0f, 1f)
            elapsedProgress = fraction
            remainingMs = ((durationNanos - elapsed).coerceAtLeast(0L) / 1_000_000L).toInt()
            if (fraction >= 1f) {
                triggerExit()
                break
            }
        }
    }

    val exit = exitProgress.value
    val advancedMaterial = LocalAdvancedMaterialEnabled.current
    val exitBlurDp = if (advancedMaterial && config.exitTransition == SplashExitTransition.SCALE_BLUR) {
        (exit * 18f).dp
    } else {
        0.dp
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                when (config.exitTransition) {
                    SplashExitTransition.FADE -> {
                        alpha = 1f - exit
                    }
                    SplashExitTransition.SCALE_BLUR -> {
                        alpha = 1f - exit
                        val s = 1f + 0.06f * exit
                        scaleX = s
                        scaleY = s
                    }
                    SplashExitTransition.SLIDE_UP -> {
                        translationY = -size.height * exit * 1.05f
                        alpha = (1f - exit * 0.35f).coerceIn(0f, 1f)
                    }
                    SplashExitTransition.ZOOM_OUT -> {
                        alpha = 1f - exit
                        val s = 1f - 0.08f * exit
                        scaleX = s
                        scaleY = s
                    }
                }
            }
            .then(if (exitBlurDp > 0.1.dp) Modifier.blur(exitBlurDp) else Modifier)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = isPreview || config.tapToSkip,
            ) {
                triggerExit()
            },
    ) {
        SplashScreenStage(
            config = config,
            currentArtwork = currentArtwork,
            enterProgress = enterProgress.value,
            elapsedProgress = elapsedProgress,
            remainingMs = remainingMs,
            animateMotion = true,
            applySafeInsets = true,
            replayNonce = replayNonce,
            isInteractiveSkipVisible = (config.tapToSkip && config.showSkipHint) || isPreview,
            onSkipClick = { triggerExit() },
            modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
internal fun SplashScreenStage(
    config: SplashScreenConfig,
    currentArtwork: String,
    modifier: Modifier = Modifier,
    previewAccentColor: Int? = null,
    enterProgress: Float = 1f,
    elapsedProgress: Float = 0.55f,
    remainingMs: Int = config.durationMs,
    animateMotion: Boolean = true,
    applySafeInsets: Boolean = false,
    replayNonce: Int = 0,
    isInteractiveSkipVisible: Boolean = config.tapToSkip && config.showSkipHint,
    compactThumbnail: Boolean = false,
    onSkipClick: (() -> Unit)? = null,
) {
    val scheme = MiuixTheme.colorScheme
    val appDark = scheme.surface.luminance() < 0.5f
    val isDark = when (config.themeMode) {
        SplashThemeMode.FOLLOW_APP -> appDark
        SplashThemeMode.LIGHT -> false
        SplashThemeMode.DARK -> true
    }

    val coverTheme = if (
        currentArtwork.isNotBlank() &&
        (config.accentMode == SplashAccentMode.COVER || config.resolvedBackgroundMode() == SplashBackgroundMode.TRACK_COVER)
    ) {
        rememberHomeBannerTheme(currentArtwork)
    } else {
        null
    }

    val accent = when (config.accentMode) {
        SplashAccentMode.THEME -> scheme.primary
        SplashAccentMode.COVER -> coverTheme?.takeIf { it.isCustom }?.accent ?: scheme.primary
        SplashAccentMode.CUSTOM -> Color(previewAccentColor ?: config.customAccentColor)
    }

    val resolvedBg = config.resolvedBackgroundMode()
    val resolvedLayout = config.resolvedLayoutStyle()
    val hasCustomImage = resolvedBg == SplashBackgroundMode.CUSTOM_IMAGE && config.customImagePath.isNotBlank()
    val hasCoverImage = resolvedBg == SplashBackgroundMode.TRACK_COVER && currentArtwork.isNotBlank()
    val hasPhotographicBg = hasCustomImage || hasCoverImage

    val inkPrimary = when {
        hasPhotographicBg -> Color.White
        isDark -> Color(0xFFF3F4F8)
        else -> Color(0xFF14161D)
    }
    val inkSecondary = when {
        hasPhotographicBg -> Color.White.copy(alpha = 0.76f)
        isDark -> Color(0xFFF3F4F8).copy(alpha = 0.66f)
        else -> Color(0xFF14161D).copy(alpha = 0.58f)
    }

    val displayTitle = config.customTitle.trim().ifBlank { "Aura Player" }
    val usesDefaultWordmark = config.customTitle.isBlank()
    val displayTagline = config.customTagline.trim().ifBlank {
        tr("splash_default_tagline", "聆听纯粹之声")
    }

    val showSkipPill = isInteractiveSkipVisible && !compactThumbnail
    val advancedMaterial = LocalAdvancedMaterialEnabled.current && isRuntimeShaderSupported()
    val useMochiGlass = usesMochiGlass()
    val splashBackdrop = if (showSkipPill && advancedMaterial) {
        rememberLayerBackdrop { drawContent() }
    } else {
        null
    }

    BoxWithConstraints(modifier = modifier) {
        val scale = (maxWidth / 390.dp).coerceIn(0.20f, 1.25f)
        val contentPaddingH = (28f * scale).dp
        val contentPaddingV = (26f * scale).dp

        // 1. Background canvas layer
        val backgroundModifier = Modifier
            .fillMaxSize()
            .then(
                when {
                    splashBackdrop == null -> Modifier
                    useMochiGlass -> Modifier.auraMochiLayerBackdrop(splashBackdrop)
                    else -> Modifier.layerBackdrop(splashBackdrop)
                },
            )
        SplashBackgroundLayer(
            config = config,
            resolvedBackground = resolvedBg,
            isDark = isDark,
            accent = accent,
            currentArtwork = currentArtwork,
            elapsedProgress = elapsedProgress,
            animateMotion = animateMotion,
            compactThumbnail = compactThumbnail,
            replayNonce = replayNonce,
            scale = scale,
            modifier = backgroundModifier,
        )

        // 2. Foreground composition layer
        val foregroundModifier = Modifier
            .fillMaxSize()
            .then(if (applySafeInsets) Modifier.windowInsetsPadding(WindowInsets.safeDrawing) else Modifier)
            .padding(horizontal = contentPaddingH, vertical = contentPaddingV)

        Box(modifier = foregroundModifier) {
            // Optional top-right skip capsule backed by global app glass material
            if (showSkipPill) {
                val secondsLeft = ceil(remainingMs / 1000.0).toInt().coerceAtLeast(1)
                val darkBackdrop = isDark || hasPhotographicBg
                val pillTint = if (darkBackdrop) {
                    Color(0xFF1E2028).copy(alpha = if (advancedMaterial) 0.36f else 0.72f)
                } else {
                    Color.White.copy(alpha = if (advancedMaterial) 0.56f else 0.88f)
                }
                val pillBorder = if (darkBackdrop) {
                    Color.White.copy(alpha = 0.22f)
                } else {
                    Color.Black.copy(alpha = 0.10f)
                }
                val pillSurfaceModifier = if (splashBackdrop != null) {
                    Modifier.drawAppGlassBackdrop(
                        backdrop = splashBackdrop,
                        shape = { CircleShape },
                        effects = { material ->
                            vibrancy()
                            materialBlur((8f * scale).coerceAtLeast(3f).dp.toPx(), material)
                            materialLens(
                                height = (10f * scale).coerceAtLeast(4f).dp.toPx(),
                                amount = (20f * scale).coerceAtLeast(8f).dp.toPx(),
                                material = material,
                                depthEffect = true,
                                chromaticAberration = true,
                            )
                        },
                        highlight = { Highlight.Default },
                        shadow = { Shadow.Default.copy(radius = (4f * scale).coerceAtLeast(2f).dp, color = Color.Black, alpha = 0.18f) },
                        innerShadow = null,
                        onDrawSurface = { material -> drawRect(pillTint.withMaterialOpacity(material)) },
                    )
                } else {
                    Modifier
                        .clip(CircleShape)
                        .background(pillTint, CircleShape)
                        .border(0.75.dp, pillBorder, CircleShape)
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .then(pillSurfaceModifier)
                        .clip(CircleShape)
                        .then(
                            if (onSkipClick != null) {
                                Modifier.clickable(onClick = onSkipClick)
                            } else {
                                Modifier
                            },
                        )
                        .padding(
                            horizontal = (13f * scale).coerceAtLeast(6f).dp,
                            vertical = (6f * scale).coerceAtLeast(3f).dp,
                        ),
                ) {
                    Text(
                        text = tr("splash_skip_countdown", "跳过 %ds").format(secondsLeft),
                        style = TextStyle(
                            fontSize = (12.5f * scale).coerceAtLeast(7f).sp,
                            fontWeight = FontWeight.Medium,
                            color = inkPrimary.copy(alpha = 0.92f),
                            fontFeatureSettings = "tnum",
                        ),
                        maxLines = 1,
                    )
                }
            }

            // Main brand/hero composition according to layout & preset
            val contentAlpha = enterProgress.coerceIn(0f, 1f)
            val contentSlideY = (1f - contentAlpha) * 20f * scale
            val heroScale = 0.94f + 0.06f * contentAlpha

            when (resolvedLayout) {
                SplashLayoutStyle.PRESET_DEFAULT, SplashLayoutStyle.CENTERED -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .fillMaxWidth()
                            .graphicsLayer {
                                alpha = contentAlpha
                                translationY = contentSlideY
                            },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        if (config.showLogo) {
                            SplashHeroMark(
                                preset = config.preset,
                                isDark = isDark,
                                hasPhotographicBg = hasPhotographicBg,
                                accent = accent,
                                inkPrimary = inkPrimary,
                                currentArtwork = currentArtwork,
                                scale = scale,
                                heroScale = heroScale,
                                animateMotion = animateMotion,
                                compactThumbnail = compactThumbnail,
                            )
                        }
                        if (config.showTitle) {
                            Spacer(Modifier.height((if (config.showLogo) 24f else 0f).times(scale).dp))
                            SplashTitleText(
                                title = displayTitle,
                                usesDefaultWordmark = usesDefaultWordmark && config.preset != SplashPreset.EDITORIAL_MINIMAL,
                                inkPrimary = inkPrimary,
                                scale = scale,
                                centered = true,
                                editorial = config.preset == SplashPreset.EDITORIAL_MINIMAL,
                            )
                        }
                        if (config.showTagline && !compactThumbnail) {
                            Spacer(Modifier.height((10f * scale).dp))
                            Text(
                                text = displayTagline,
                                style = TextStyle(
                                    fontSize = (14f * scale).coerceAtLeast(7.5f).sp,
                                    fontWeight = FontWeight.Normal,
                                    letterSpacing = (0.8f * scale).sp,
                                    color = inkSecondary,
                                ),
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                SplashLayoutStyle.BOTTOM_ANCHORED -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(bottom = (if (config.showProgressBar || config.showVersion) 38f else 18f).times(scale).dp)
                            .graphicsLayer {
                                alpha = contentAlpha
                                translationY = contentSlideY
                            },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (config.showLogo) {
                            SplashHeroMark(
                                preset = config.preset,
                                isDark = isDark,
                                hasPhotographicBg = hasPhotographicBg,
                                accent = accent,
                                inkPrimary = inkPrimary,
                                currentArtwork = currentArtwork,
                                scale = scale * 0.78f,
                                heroScale = heroScale,
                                animateMotion = animateMotion,
                                compactThumbnail = compactThumbnail,
                            )
                            Spacer(Modifier.height((16f * scale).dp))
                        }
                        if (config.showTitle) {
                            SplashTitleText(
                                title = displayTitle,
                                usesDefaultWordmark = usesDefaultWordmark && config.preset == SplashPreset.AURA_FLOW,
                                inkPrimary = inkPrimary,
                                scale = scale * 0.92f,
                                centered = true,
                                editorial = false,
                            )
                        }
                        if (config.showTagline && !compactThumbnail) {
                            Spacer(Modifier.height((8f * scale).dp))
                            Text(
                                text = displayTagline,
                                style = TextStyle(
                                    fontSize = (13.5f * scale).coerceAtLeast(7.5f).sp,
                                    letterSpacing = (0.6f * scale).sp,
                                    color = inkSecondary,
                                ),
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                SplashLayoutStyle.EDITORIAL_LEFT -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .padding(bottom = (if (config.showProgressBar || config.showVersion) 46f else 28f).times(scale).dp)
                            .graphicsLayer {
                                alpha = contentAlpha
                                translationY = contentSlideY
                            },
                        horizontalAlignment = Alignment.Start,
                    ) {
                        if (config.showLogo) {
                            SplashHeroMark(
                                preset = config.preset,
                                isDark = isDark,
                                hasPhotographicBg = hasPhotographicBg,
                                accent = accent,
                                inkPrimary = inkPrimary,
                                currentArtwork = currentArtwork,
                                scale = scale * 0.62f,
                                heroScale = heroScale,
                                animateMotion = animateMotion,
                                compactThumbnail = compactThumbnail,
                            )
                            Spacer(Modifier.height((18f * scale).dp))
                        }
                        // Crisp editorial accent hairline
                        Box(
                            modifier = Modifier
                                .width((32f * scale).coerceAtLeast(10f).dp)
                                .height((2.5f * scale).coerceAtLeast(1.2f).dp)
                                .clip(CircleShape)
                                .background(accent),
                        )
                        if (config.showTitle) {
                            Spacer(Modifier.height((14f * scale).dp))
                            SplashTitleText(
                                title = displayTitle,
                                usesDefaultWordmark = false,
                                inkPrimary = inkPrimary,
                                scale = scale,
                                centered = false,
                                editorial = true,
                            )
                        }
                        if (config.showTagline && !compactThumbnail) {
                            Spacer(Modifier.height((10f * scale).dp))
                            Text(
                                text = displayTagline,
                                style = TextStyle(
                                    fontSize = (14.5f * scale).coerceAtLeast(7.5f).sp,
                                    fontWeight = FontWeight.Normal,
                                    color = inkSecondary,
                                ),
                                textAlign = TextAlign.Start,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // Bottom horizon: version metadata & sleek progress sweep
            if ((config.showVersion || config.showProgressBar) && !compactThumbnail) {
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .graphicsLayer { alpha = contentAlpha },
                    horizontalAlignment = if (resolvedLayout == SplashLayoutStyle.EDITORIAL_LEFT) {
                        Alignment.Start
                    } else {
                        Alignment.CenterHorizontally
                    },
                    verticalArrangement = Arrangement.spacedBy((10f * scale).dp),
                ) {
                    if (config.showProgressBar) {
                        val trackColor = inkPrimary.copy(alpha = 0.14f)
                        val fillFraction = elapsedProgress.coerceIn(0.06f, 1f)
                        Box(
                            modifier = Modifier
                                .width((148f * scale).dp)
                                .height((3f * scale).coerceAtLeast(1.5f).dp)
                                .clip(CircleShape)
                                .background(trackColor),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(fillFraction)
                                    .height((3f * scale).coerceAtLeast(1.5f).dp)
                                    .clip(CircleShape)
                                    .background(accent),
                            )
                        }
                    }
                    if (config.showVersion) {
                        Text(
                            text = "v${BuildConfig.VERSION_NAME}",
                            style = TextStyle(
                                fontSize = (12f * scale).coerceAtLeast(7f).sp,
                                fontWeight = FontWeight.Medium,
                                color = inkSecondary.copy(alpha = 0.72f),
                                fontFeatureSettings = "tnum",
                            ),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SplashBackgroundLayer(
    config: SplashScreenConfig,
    resolvedBackground: SplashBackgroundMode,
    isDark: Boolean,
    accent: Color,
    currentArtwork: String,
    elapsedProgress: Float,
    animateMotion: Boolean,
    compactThumbnail: Boolean,
    replayNonce: Int,
    scale: Float,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val advancedMaterial = LocalAdvancedMaterialEnabled.current
    val baseSurface = if (isDark) Color(0xFF0B0C10) else Color(0xFFF6F6F3)

    when (resolvedBackground) {
        SplashBackgroundMode.AURORA_FLOW, SplashBackgroundMode.PRESET_DEFAULT -> {
            if (advancedMaterial) {
                SplashAuroraShaderCanvas(
                    isDark = isDark,
                    accent = accent,
                    animateMotion = animateMotion,
                    modifier = modifier,
                )
            } else {
                SplashGradientCanvas(
                    isDark = isDark,
                    accent = accent,
                    preset = config.preset,
                    modifier = modifier,
                )
            }
        }

        SplashBackgroundMode.SOLID -> {
            val solidColor = when {
                config.preset == SplashPreset.VINYL_STAGE && isDark -> Color(0xFF0E0E11)
                config.preset == SplashPreset.VINYL_STAGE && !isDark -> Color(0xFFF3F1EC)
                isDark -> Color(0xFF0A0B0E)
                else -> Color(0xFFF7F7F5)
            }
            Box(modifier.background(solidColor))
        }

        SplashBackgroundMode.GRADIENT -> {
            SplashGradientCanvas(
                isDark = isDark,
                accent = accent,
                preset = config.preset,
                modifier = modifier,
            )
        }

        SplashBackgroundMode.TRACK_COVER -> {
            if (currentArtwork.isNotBlank()) {
                val zoom = 1.08f - 0.06f * elapsedProgress.coerceIn(0f, 1f)
                val blurRadius = (30f * scale).coerceAtLeast(8f).dp
                Box(modifier.background(Color(0xFF0D0E13))) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(currentArtwork)
                            .size(512)
                            .build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = zoom
                                scaleY = zoom
                            }
                            .then(if (advancedMaterial) Modifier.blur(blurRadius) else Modifier),
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        Color.Black.copy(alpha = 0.28f),
                                        Color.Black.copy(alpha = 0.42f),
                                        Color.Black.copy(alpha = 0.66f),
                                    ),
                                ),
                            ),
                    )
                }
            } else {
                SplashGradientCanvas(
                    isDark = isDark,
                    accent = accent,
                    preset = config.preset,
                    modifier = modifier,
                )
            }
        }

        SplashBackgroundMode.CUSTOM_IMAGE -> {
            if (config.customImagePath.isNotBlank()) {
                SplashCustomMediaBackground(
                    mediaPath = config.customImagePath,
                    livePhotoPlayMode = config.livePhotoPlayMode,
                    imageBlurDp = config.imageBlurDp,
                    imageScrimPercent = config.imageScrimPercent,
                    baseSurface = baseSurface,
                    elapsedProgress = elapsedProgress,
                    animateMotion = animateMotion,
                    compactThumbnail = compactThumbnail,
                    replayNonce = replayNonce,
                    scale = scale,
                    modifier = modifier,
                )
            } else {
                SplashGradientCanvas(
                    isDark = isDark,
                    accent = accent,
                    preset = SplashPreset.POSTER_IMAGE,
                    modifier = modifier,
                )
            }
        }
    }
}

@Composable
private fun SplashGradientCanvas(
    isDark: Boolean,
    accent: Color,
    preset: SplashPreset,
    modifier: Modifier = Modifier,
) {
    val base = if (isDark) Color(0xFF0A0C12) else Color(0xFFF6F7FB)
    val topGlow = lerp(base, accent, if (isDark) 0.44f else 0.24f)
    val bottomGlow = lerp(
        base,
        if (preset == SplashPreset.GLASS_PRISM) {
            Color(
                red = (accent.red * 0.65f + 0.35f).coerceIn(0f, 1f),
                green = (accent.green * 0.85f).coerceIn(0f, 1f),
                blue = (accent.blue * 0.75f + 0.25f).coerceIn(0f, 1f),
            )
        } else {
            accent
        },
        if (isDark) 0.22f else 0.14f,
    )
    Canvas(modifier) {
        drawRect(color = base)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(topGlow.copy(alpha = if (isDark) 0.90f else 0.85f), Color.Transparent),
                center = Offset(size.width * 0.22f, size.height * 0.22f),
                radius = size.maxDimension * 0.72f,
            ),
            radius = size.maxDimension * 0.72f,
            center = Offset(size.width * 0.22f, size.height * 0.22f),
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(bottomGlow.copy(alpha = if (isDark) 0.85f else 0.75f), Color.Transparent),
                center = Offset(size.width * 0.84f, size.height * 0.78f),
                radius = size.maxDimension * 0.68f,
            ),
            radius = size.maxDimension * 0.68f,
            center = Offset(size.width * 0.84f, size.height * 0.78f),
        )
    }
}

@Composable
private fun SplashAuroraShaderCanvas(
    isDark: Boolean,
    accent: Color,
    animateMotion: Boolean,
    modifier: Modifier = Modifier,
) {
    val surface = if (isDark) Color(0xFF0B0D14) else Color(0xFFF4F6FB)
    val c1 = lerp(surface, accent, if (isDark) 0.68f else 0.42f)
    val c2 = lerp(
        surface,
        Color(
            red = (accent.red * 0.55f + 0.35f).coerceIn(0f, 1f),
            green = (accent.green * 0.72f + 0.12f).coerceIn(0f, 1f),
            blue = (accent.blue * 0.90f + 0.10f).coerceIn(0f, 1f),
        ),
        if (isDark) 0.58f else 0.36f,
    )
    val c3 = lerp(
        surface,
        Color(
            red = (accent.blue * 0.55f + 0.25f).coerceIn(0f, 1f),
            green = (accent.red * 0.45f + 0.25f).coerceIn(0f, 1f),
            blue = (accent.green * 0.45f + 0.45f).coerceIn(0f, 1f),
        ),
        if (isDark) 0.52f else 0.32f,
    )
    val c4 = lerp(surface, accent, if (isDark) 0.24f else 0.14f)
    val colors = remember(c1, c2, c3, c4) {
        floatArrayOf(
            c1.red, c1.green, c1.blue, 1f,
            c2.red, c2.green, c2.blue, 1f,
            c3.red, c3.green, c3.blue, 1f,
            c4.red, c4.green, c4.blue, 1f,
        )
    }
    val shader = remember { RuntimeShader(SPLASH_AURORA_SHADER) }
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG).apply { this.shader = shader } }
    var animTime by remember { mutableFloatStateOf(0.8f) }

    LaunchedEffect(animateMotion) {
        if (!animateMotion) return@LaunchedEffect
        var lastFrame = withFrameNanos { it }
        while (isActive) {
            val frame = withFrameNanos { it }
            animTime += ((frame - lastFrame) * 1e-9f).coerceIn(0f, 0.05f) * 0.85f
            if (animTime > 120f) animTime -= 120f
            lastFrame = frame
        }
    }

    Canvas(modifier) {
        shader.setFloatUniform("uResolution", size.width, size.height)
        shader.setFloatUniform("uAnimTime", animTime)
        shader.setFloatUniform("uColors", colors)
        shader.setFloatUniform("uDark", if (isDark) 1f else 0f)
        drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawRect(0f, 0f, size.width, size.height, paint)
        }
    }
}

@Composable
private fun SplashHeroMark(
    preset: SplashPreset,
    isDark: Boolean,
    hasPhotographicBg: Boolean,
    accent: Color,
    inkPrimary: Color,
    currentArtwork: String,
    scale: Float,
    heroScale: Float,
    animateMotion: Boolean,
    compactThumbnail: Boolean,
) {
    val context = LocalContext.current
    when (preset) {
        SplashPreset.VINYL_STAGE -> {
            val infiniteTransition = rememberInfiniteTransition(label = "vinylSpin")
            val spinAngle by if (animateMotion) {
                infiniteTransition.animateFloat(
                    initialValue = 0f,
                    targetValue = 360f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 12_000, easing = LinearEasing),
                        repeatMode = RepeatMode.Restart,
                    ),
                    label = "vinylAngle",
                )
            } else {
                remember { mutableFloatStateOf(24f) }
            }
            val pulse by if (animateMotion) {
                infiniteTransition.animateFloat(
                    initialValue = 0f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(
                        animation = tween(durationMillis = 2_400, easing = SplashEaseOut),
                        repeatMode = RepeatMode.Restart,
                    ),
                    label = "vinylPulse",
                )
            } else {
                remember { mutableFloatStateOf(0.35f) }
            }

            val discSize = (156f * scale).dp
            Box(
                modifier = Modifier
                    .size(discSize * 1.24f)
                    .graphicsLayer {
                        scaleX = heroScale
                        scaleY = heroScale
                    },
                contentAlignment = Alignment.Center,
            ) {
                // Acoustic pulse rings
                Canvas(Modifier.fillMaxSize()) {
                    val baseR = size.minDimension * 0.39f
                    val maxR = size.minDimension * 0.50f
                    val ringR = baseR + (maxR - baseR) * pulse
                    drawCircle(
                        color = accent.copy(alpha = (1f - pulse) * 0.32f),
                        radius = ringR,
                        style = Stroke(width = (1.5f * scale).coerceAtLeast(0.75f).dp.toPx()),
                    )
                    drawCircle(
                        color = accent.copy(alpha = 0.14f),
                        radius = baseR * 1.07f,
                        style = Stroke(width = (1f * scale).coerceAtLeast(0.5f).dp.toPx()),
                    )
                }
                // Spinning sculpted vinyl record
                Box(
                    modifier = Modifier
                        .size(discSize)
                        .graphicsLayer { rotationZ = spinAngle }
                        .shadow((14f * scale).dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.45f))
                        .clip(CircleShape)
                        .background(
                            Brush.sweepGradient(
                                listOf(
                                    Color(0xFF14151A),
                                    Color(0xFF2B2D36),
                                    Color(0xFF111216),
                                    Color(0xFF282A33),
                                    Color(0xFF14151A),
                                ),
                            ),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        val r = size.minDimension / 2f
                        val grooveStep = r * 0.08f
                        var cur = r * 0.44f
                        while (cur < r * 0.94f) {
                            drawCircle(
                                color = Color.White.copy(alpha = 0.06f),
                                radius = cur,
                                style = Stroke(width = (0.75f * scale).coerceAtLeast(0.4f).dp.toPx()),
                            )
                            cur += grooveStep
                        }
                    }
                    // Center label
                    Box(
                        modifier = Modifier
                            .size(discSize * 0.42f)
                            .clip(CircleShape)
                            .background(accent)
                            .border((1.5f * scale).coerceAtLeast(0.75f).dp, Color.White.copy(alpha = 0.25f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (currentArtwork.isNotBlank() && !compactThumbnail) {
                            AsyncImage(
                                model = ImageRequest.Builder(context)
                                    .data(currentArtwork)
                                    .size(256)
                                    .build(),
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Image(
                                painter = painterResource(R.drawable.ic_auraplayer_sp),
                                contentDescription = null,
                                colorFilter = ColorFilter.tint(Color.White),
                                modifier = Modifier.size(discSize * 0.22f),
                            )
                        }
                    }
                }
            }
        }

        SplashPreset.COVER_AMBIENT -> {
            val cardSize = (132f * scale).dp
            val corner = (28f * scale).coerceAtLeast(8f).dp
            Box(
                modifier = Modifier
                    .size(cardSize)
                    .graphicsLayer {
                        scaleX = heroScale
                        scaleY = heroScale
                    }
                    .shadow((20f * scale).dp, RoundedCornerShape(corner), ambientColor = Color.Black.copy(alpha = 0.42f))
                    .clip(RoundedCornerShape(corner))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(
                                lerp(accent, Color.White, 0.16f),
                                lerp(accent, Color.Black, 0.26f),
                            ),
                        ),
                    )
                    .border(
                        width = (1f * scale).coerceAtLeast(0.5f).dp,
                        color = Color.White.copy(alpha = 0.26f),
                        shape = RoundedCornerShape(corner),
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (currentArtwork.isNotBlank()) {
                    AsyncImage(
                        model = ImageRequest.Builder(context)
                            .data(currentArtwork)
                            .size(512)
                            .build(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Image(
                        painter = painterResource(R.drawable.ic_auraplayer_sp),
                        contentDescription = null,
                        colorFilter = ColorFilter.tint(Color.White),
                        modifier = Modifier.size(cardSize * 0.52f),
                    )
                }
            }
        }

        SplashPreset.GLASS_PRISM -> {
            val tileSize = (108f * scale).dp
            val corner = (30f * scale).coerceAtLeast(9f).dp
            val glassFill = if (isDark || hasPhotographicBg) {
                Color.White.copy(alpha = 0.13f)
            } else {
                Color.White.copy(alpha = 0.68f)
            }
            Box(
                modifier = Modifier
                    .size(tileSize * 1.4f)
                    .graphicsLayer {
                        scaleX = heroScale
                        scaleY = heroScale
                    },
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(accent.copy(alpha = if (isDark) 0.42f else 0.28f), Color.Transparent),
                        ),
                        radius = size.minDimension * 0.5f,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(tileSize)
                        .clip(RoundedCornerShape(corner))
                        .background(glassFill)
                        .border(
                            width = (1.25f * scale).coerceAtLeast(0.6f).dp,
                            brush = Brush.linearGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = if (isDark) 0.45f else 0.90f),
                                    accent.copy(alpha = 0.35f),
                                    Color.White.copy(alpha = 0.12f),
                                ),
                            ),
                            shape = RoundedCornerShape(corner),
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_auraplayer_sp),
                        contentDescription = null,
                        colorFilter = ColorFilter.tint(if (isDark || hasPhotographicBg) Color.White else accent),
                        modifier = Modifier.size(tileSize * 0.56f),
                    )
                }
            }
        }

        else -> {
            val markSize = (96f * scale).dp
            Box(
                modifier = Modifier
                    .size(markSize * 1.32f)
                    .graphicsLayer {
                        scaleX = heroScale
                        scaleY = heroScale
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (preset == SplashPreset.AURA_FLOW) {
                    Canvas(Modifier.fillMaxSize()) {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    accent.copy(alpha = if (isDark) 0.34f else 0.22f),
                                    Color.Transparent,
                                ),
                            ),
                            radius = size.minDimension * 0.5f,
                        )
                    }
                }
                Image(
                    painter = painterResource(R.drawable.ic_auraplayer_sp),
                    contentDescription = null,
                    colorFilter = ColorFilter.tint(inkPrimary),
                    modifier = Modifier.size(markSize),
                )
            }
        }
    }
}

@Composable
private fun SplashTitleText(
    title: String,
    usesDefaultWordmark: Boolean,
    inkPrimary: Color,
    scale: Float,
    centered: Boolean,
    editorial: Boolean,
) {
    if (usesDefaultWordmark) {
        val wordmarkWidth = (182f * scale).dp
        val wordmarkHeight = wordmarkWidth * (105f / 623f)
        Image(
            painter = painterResource(R.drawable.ic_auraplayer_text_sp),
            contentDescription = title,
            colorFilter = ColorFilter.tint(inkPrimary),
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .width(wordmarkWidth)
                .height(wordmarkHeight),
        )
    } else {
        val fontSize = (if (editorial) 34f else 28f) * scale
        Text(
            text = title,
            style = TextStyle(
                fontSize = fontSize.coerceAtLeast(10f).sp,
                lineHeight = (fontSize * 1.08f).coerceAtLeast(11f).sp,
                fontWeight = if (editorial) FontWeight.Bold else FontWeight.SemiBold,
                letterSpacing = (-0.8f * scale).sp,
                color = inkPrimary,
            ),
            textAlign = if (centered) TextAlign.Center else TextAlign.Start,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private val SPLASH_VIDEO_EXTENSIONS = setOf("mp4", "m4v", "mov", "webm", "mkv", "3gp")

internal fun isSplashVideoMedia(uriOrPath: String): Boolean {
    if (uriOrPath.isBlank()) return false
    val clean = uriOrPath.substringBefore('?').substringBefore('#')
    val ext = clean.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return ext in SPLASH_VIDEO_EXTENSIONS
}

internal suspend fun loadSplashVideoThumbnail(
    uriOrPath: String,
    maxEdge: Int = 720,
): Bitmap? = withContext(Dispatchers.IO) {
    val file = MotionPhotoSupport.resolveLocalFile(uriOrPath) ?: return@withContext null
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(file.absolutePath)
        retriever.getScaledFrameAtTime(
            0L,
            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
            maxEdge,
            maxEdge,
        ) ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            ?: retriever.frameAtTime
    } catch (_: Exception) {
        null
    } finally {
        runCatching { retriever.release() }
    }
}

@Composable
private fun SplashCustomMediaBackground(
    mediaPath: String,
    livePhotoPlayMode: SplashLivePhotoPlayMode,
    imageBlurDp: Int,
    imageScrimPercent: Int,
    baseSurface: Color,
    elapsedProgress: Float,
    animateMotion: Boolean,
    compactThumbnail: Boolean,
    replayNonce: Int,
    scale: Float,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val isVideo = remember(mediaPath) { isSplashVideoMedia(mediaPath) }
    val motionInfo by produceState(MotionPhotoInfo(), mediaPath, isVideo) {
        value = if (isVideo) MotionPhotoInfo() else MotionPhotoSupport.inspectAsync(mediaPath)
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val blurDp = (imageBlurDp * scale).dp
    val scrimAlpha = (imageScrimPercent / 100f).coerceIn(0f, 0.85f)
    val shouldPlayLive = !isVideo &&
        !compactThumbnail &&
        animateMotion &&
        motionInfo.isDynamic &&
        livePhotoPlayMode != SplashLivePhotoPlayMode.OFF
    val shouldPlayVideo = isVideo && !compactThumbnail && animateMotion
    val kenBurns = if (!shouldPlayVideo && !shouldPlayLive && animateMotion && !compactThumbnail) {
        1.06f - 0.05f * elapsedProgress.coerceIn(0f, 1f)
    } else {
        1f
    }

    Box(modifier.background(baseSurface)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (kenBurns != 1f) {
                        Modifier.graphicsLayer {
                            scaleX = kenBurns
                            scaleY = kenBurns
                        }
                    } else {
                        Modifier
                    },
                )
                .then(if (blurDp > 0.2.dp) Modifier.blur(blurDp) else Modifier),
        ) {
            if (isVideo) {
                val poster by produceState<ImageBitmap?>(null, mediaPath) {
                    value = loadSplashVideoThumbnail(mediaPath, maxEdge = if (compactThumbnail) 256 else 960)?.asImageBitmap()
                }
                val posterBitmap = poster
                if (posterBitmap != null) {
                    Image(
                        bitmap = posterBitmap,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (shouldPlayVideo) {
                    val localFile = remember(mediaPath) { MotionPhotoSupport.resolveLocalFile(mediaPath) }
                    if (localFile != null) {
                        SplashExoVideoLayer(
                            videoPath = localFile.absolutePath,
                            loop = true,
                            holdLastFrame = false,
                            isResumed = isResumed,
                            replayNonce = replayNonce,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            } else {
                AsyncImage(
                    model = ImageRequest.Builder(context)
                        .data(mediaPath)
                        .apply { if (compactThumbnail) size(320) }
                        .build(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                if (shouldPlayLive) {
                    when (motionInfo.kind) {
                        MotionMediaKind.EMBEDDED_VIDEO -> {
                            val extractedFile by produceState<File?>(
                                null,
                                mediaPath,
                                motionInfo.videoStartOffset,
                                motionInfo.videoLength,
                            ) {
                                value = MotionPhotoSupport.resolveOrExtractVideoFile(context, mediaPath)
                            }
                            val videoFile = extractedFile
                            if (videoFile != null) {
                                when (livePhotoPlayMode) {
                                    SplashLivePhotoPlayMode.OFF -> Unit
                                    SplashLivePhotoPlayMode.ONCE -> {
                                        SplashExoVideoLayer(
                                            videoPath = videoFile.absolutePath,
                                            loop = false,
                                            holdLastFrame = true,
                                            isResumed = isResumed,
                                            replayNonce = replayNonce,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    }
                                    SplashLivePhotoPlayMode.REVERSE -> {
                                        SplashFrameSequenceLayer(
                                            videoFile = videoFile,
                                            pingPong = false,
                                            isResumed = isResumed,
                                            replayNonce = replayNonce,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    }
                                    SplashLivePhotoPlayMode.PING_PONG -> {
                                        SplashFrameSequenceLayer(
                                            videoFile = videoFile,
                                            pingPong = true,
                                            isResumed = isResumed,
                                            replayNonce = replayNonce,
                                            modifier = Modifier.fillMaxSize(),
                                        )
                                    }
                                }
                            }
                        }
                        MotionMediaKind.ANIMATED_RASTER -> {
                            SplashAnimatedRasterLayer(
                                mediaUri = mediaPath,
                                playOnce = livePhotoPlayMode == SplashLivePhotoPlayMode.ONCE,
                                isResumed = isResumed,
                                replayNonce = replayNonce,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        MotionMediaKind.STATIC -> Unit
                    }
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.Black.copy(alpha = scrimAlpha * 0.45f),
                            Color.Black.copy(alpha = scrimAlpha * 0.70f),
                            Color.Black.copy(alpha = (scrimAlpha * 1.25f).coerceAtMost(0.88f)),
                        ),
                    ),
                ),
        )
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun SplashExoVideoLayer(
    videoPath: String,
    loop: Boolean,
    holdLastFrame: Boolean,
    isResumed: Boolean,
    replayNonce: Int,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var firstFrameRendered by remember(videoPath, loop) { mutableStateOf(false) }
    var finishedOnce by remember(videoPath, loop) { mutableStateOf(false) }
    var videoWidth by remember { mutableIntStateOf(0) }
    var videoHeight by remember { mutableIntStateOf(0) }
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }

    val exoPlayer = remember(context) {
        ExoPlayer.Builder(context.applicationContext).build().apply {
            volume = 0f
            trackSelectionParameters = trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                .build()
        }
    }

    fun updateCenterCropTransform(view: TextureView?, vw: Int, vh: Int) {
        if (view == null || vw <= 0 || vh <= 0 || view.width <= 0 || view.height <= 0) return
        val viewW = view.width.toFloat()
        val viewH = view.height.toFloat()
        val scale = max(viewW / vw.toFloat(), viewH / vh.toFloat())
        val matrix = Matrix().apply {
            setScale((vw * scale) / viewW, (vh * scale) / viewH, viewW * 0.5f, viewH * 0.5f)
        }
        view.setTransform(matrix)
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                firstFrameRendered = true
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    finishedOnce = true
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                videoWidth = videoSize.width
                videoHeight = videoSize.height
                updateCenterCropTransform(textureViewRef, videoSize.width, videoSize.height)
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.setVideoTextureView(null)
            exoPlayer.release()
        }
    }

    LaunchedEffect(videoPath, loop) {
        firstFrameRendered = false
        finishedOnce = false
        exoPlayer.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        exoPlayer.setMediaItem(MediaItem.fromUri(Uri.fromFile(File(videoPath))))
        exoPlayer.prepare()
        exoPlayer.playWhenReady = isResumed
    }

    LaunchedEffect(isResumed, finishedOnce, loop) {
        exoPlayer.playWhenReady = isResumed && (loop || !finishedOnce)
    }

    LaunchedEffect(replayNonce) {
        if (replayNonce > 0) {
            finishedOnce = false
            exoPlayer.seekTo(0L)
            exoPlayer.playWhenReady = isResumed
            if (isResumed) exoPlayer.play()
        }
    }

    val keepVisible = firstFrameRendered && (loop || holdLastFrame || !finishedOnce)
    val visibleAlpha by animateFloatAsState(
        targetValue = if (keepVisible) 1f else 0f,
        animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
        label = "splashExoVideoAlpha",
    )

    Box(modifier.graphicsLayer { alpha = visibleAlpha }) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                TextureView(ctx).apply {
                    isOpaque = false
                    alpha = visibleAlpha
                    addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                        updateCenterCropTransform(v as TextureView, videoWidth, videoHeight)
                    }
                    textureViewRef = this
                    exoPlayer.setVideoTextureView(this)
                }
            },
            update = { view ->
                textureViewRef = view
                view.alpha = visibleAlpha
                updateCenterCropTransform(view, videoWidth, videoHeight)
            },
        )
    }
}

private class SplashReverseFramePack(
    val ptsMs: LongArray,
    val jpegs: Array<ByteArray>,
)

@Composable
private fun SplashFrameSequenceLayer(
    videoFile: File,
    pingPong: Boolean,
    isResumed: Boolean,
    replayNonce: Int,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val pack by produceState<SplashReverseFramePack?>(null, videoFile.absolutePath, videoFile.length()) {
        value = withContext(Dispatchers.IO) {
            val packFile = MotionPhotoSupport.resolveOrBuildReversePack(context, videoFile) ?: return@withContext null
            readSplashReversePack(packFile)
        }
    }

    var currentFrame by remember(videoFile.absolutePath) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(pack, pingPong, isResumed, replayNonce) {
        val loaded = pack ?: return@LaunchedEffect
        if (loaded.jpegs.isEmpty()) return@LaunchedEffect
        val slots = arrayOfNulls<Bitmap>(2)
        var slotIdx = 0
        var idx = if (pingPong) 0 else loaded.jpegs.lastIndex
        var direction = if (pingPong) 1 else -1

        while (isActive && isResumed) {
            val bytes = loaded.jpegs[idx]
            val targetReusable = slots[slotIdx]
            val decoded = withContext(Dispatchers.Default) {
                decodeSplashFrameReusable(bytes, targetReusable)
            }
            if (decoded != null) {
                slots[slotIdx] = decoded
                currentFrame = decoded.asImageBitmap()
                slotIdx = 1 - slotIdx
            }

            if (loaded.jpegs.size == 1) {
                delay(120L)
                continue
            }

            val prevIdx = idx
            if (pingPong) {
                if (idx >= loaded.jpegs.lastIndex) {
                    direction = -1
                } else if (idx <= 0) {
                    direction = 1
                }
                idx = (idx + direction).coerceIn(0, loaded.jpegs.lastIndex)
            } else {
                idx = if (idx > 0) idx - 1 else loaded.jpegs.lastIndex
            }

            val delta = kotlin.math.abs(loaded.ptsMs[idx] - loaded.ptsMs[prevIdx])
            val frameDelay = if (delta > 0L) delta.coerceIn(20L, 120L) else 42L
            delay(frameDelay)
        }
    }

    val frameAlpha by animateFloatAsState(
        targetValue = if (currentFrame != null) 1f else 0f,
        animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing),
        label = "splashFrameSequenceAlpha",
    )

    val bitmap = currentFrame
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier.graphicsLayer { alpha = frameAlpha },
        )
    }
}

@Composable
private fun SplashAnimatedRasterLayer(
    mediaUri: String,
    playOnce: Boolean,
    isResumed: Boolean,
    replayNonce: Int,
    modifier: Modifier = Modifier,
) {
    val drawable by produceState<Drawable?>(null, mediaUri, playOnce) {
        value = withContext(Dispatchers.IO) {
            val file = MotionPhotoSupport.resolveLocalFile(mediaUri) ?: return@withContext null
            runCatching { ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) }.getOrNull()
        }
    }
    var finishedOnce by remember(mediaUri, playOnce) { mutableStateOf(false) }

    LaunchedEffect(replayNonce, drawable) {
        if (replayNonce > 0) {
            finishedOnce = false
            val anim = drawable as? AnimatedImageDrawable ?: return@LaunchedEffect
            anim.stop()
            if (isResumed) anim.start()
        }
    }

    val loaded = drawable ?: return
    DisposableEffect(loaded, playOnce) {
        val anim = loaded as? AnimatedImageDrawable
        var cb: Animatable2.AnimationCallback? = null
        if (anim != null) {
            anim.repeatCount = if (playOnce) 0 else AnimatedImageDrawable.REPEAT_INFINITE
            if (playOnce) {
                cb = object : Animatable2.AnimationCallback() {
                    override fun onAnimationEnd(drawable: Drawable?) {
                        finishedOnce = true
                    }
                }
                anim.registerAnimationCallback(cb)
            }
        }
        onDispose {
            if (anim != null) {
                cb?.let { anim.unregisterAnimationCallback(it) }
                anim.stop()
            }
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageDrawable(loaded)
            }
        },
        update = { view ->
            if (view.drawable !== loaded) view.setImageDrawable(loaded)
            val anim = loaded as? AnimatedImageDrawable
            if (anim != null) {
                if (isResumed && !(playOnce && finishedOnce)) {
                    if (!anim.isRunning) anim.start()
                } else if (anim.isRunning) {
                    anim.stop()
                }
            }
        },
    )
}

private fun readSplashReversePack(file: File): SplashReverseFramePack? = runCatching {
    DataInputStream(FileInputStream(file).buffered()).use { input ->
        val magic = ByteArray(4)
        input.readFully(magic)
        if (String(magic, Charsets.US_ASCII) != "AREV") return null
        val count = input.readInt()
        if (count <= 0 || count > 240) return null
        val pts = LongArray(count)
        val jpegs = Array(count) { ByteArray(0) }
        for (i in 0 until count) {
            pts[i] = input.readLong()
            val len = input.readInt()
            if (len <= 0 || len > 4 * 1024 * 1024) return null
            val buf = ByteArray(len)
            input.readFully(buf)
            jpegs[i] = buf
        }
        SplashReverseFramePack(pts, jpegs)
    }
}.getOrNull()

private fun decodeSplashFrameReusable(bytes: ByteArray, previous: Bitmap?): Bitmap? {
    val opts = BitmapFactory.Options().apply {
        inMutable = true
        inPreferredConfig = Bitmap.Config.ARGB_8888
        if (previous != null && !previous.isRecycled) {
            inBitmap = previous
        }
    }
    return runCatching {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }.getOrNull() ?: runCatching {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()
}

private const val SPLASH_AURORA_SHADER = """
uniform float2 uResolution;
uniform float uAnimTime;
uniform half4 uColors[4];
uniform float uDark;

float hash(float2 p) {
    float3 p3 = fract(float3(p.xyx) * 0.13);
    p3 += dot(p3, p3.yzx + 3.333);
    return fract((p3.x + p3.y) * p3.z);
}
float perlin(float2 x) {
    float2 i = floor(x);
    float2 f = fract(x);
    float a = hash(i);
    float b = hash(i + float2(1.0, 0.0));
    float c = hash(i + float2(0.0, 1.0));
    float d = hash(i + float2(1.0, 1.0));
    float2 u = f * f * (3.0 - 2.0 * f);
    return mix(a, b, u.x) + (c - a) * u.y * (1.0 - u.x) + (d - b) * u.x * u.y;
}
float dither(float2 uv) {
    return fract(52.9829189 * fract(dot(uv, float2(0.06711056, 0.00583715))));
}
half4 main(float2 fragCoord) {
    float2 uv = fragCoord / max(uResolution, float2(1.0));
    uv.y = 1.0 - uv.y;
    float n = perlin(uv * 1.45 + float2(uAnimTime * 0.25, -uAnimTime * 0.18));

    float2 p0 = float2(0.22 + sin(uAnimTime * 0.55) * 0.18, 0.24 + cos(uAnimTime * 0.45) * 0.14);
    float2 p1 = float2(0.82 + cos(uAnimTime * 0.50) * 0.16, 0.72 + sin(uAnimTime * 0.60) * 0.16);
    float2 p2 = float2(0.75 + sin(uAnimTime * 0.40) * 0.15, 0.22 + cos(uAnimTime * 0.52) * 0.14);
    float2 p3 = float2(0.24 + cos(uAnimTime * 0.42) * 0.14, 0.80 + sin(uAnimTime * 0.48) * 0.14);

    half3 col = uColors[3].rgb;
    col = mix(col, uColors[0].rgb, smoothstep(0.95, 0.0, distance(uv, p0)));
    col = mix(col, uColors[1].rgb, smoothstep(0.92, 0.0, distance(uv, p1)) * 0.85);
    col = mix(col, uColors[2].rgb, smoothstep(0.85, 0.0, distance(uv, p2)) * 0.75);
    col = mix(col, uColors[3].rgb, smoothstep(0.80, 0.0, distance(uv, p3)) * 0.45);

    float lum = dot(col, half3(0.299, 0.587, 0.114));
    col = mix(col, half3(lum), n * 0.12);
    col += (uDark > 0.5 ? -0.02 : 0.04) * n;
    col += (8.0 / 255.0) * dither(fragCoord) - (4.0 / 255.0);
    return half4(clamp(col, 0.0, 1.0), 1.0);
}
"""
