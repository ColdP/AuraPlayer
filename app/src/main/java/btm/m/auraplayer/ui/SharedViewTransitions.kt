// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.os.Build
import android.os.SystemClock
import android.view.RoundedCorner
import android.view.ViewTreeObserver
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.ui.player.PLAYER_MORPH_STIFFNESS
import btm.m.auraplayer.ui.player.morphBackProgress
import btm.m.auraplayer.ui.player.playerMorphCornerRadius
import btm.m.auraplayer.ui.player.playerMorphReleaseSpring
import btm.m.auraplayer.ui.player.playerMorphSpring
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// Mochi / Apple Music / MIUIX calibrated physical spring parameters:
// responsive initial lift, critically-leaning organic deceleration, zero jitter.
private const val SEAMLESS_OPEN_STIFFNESS = 290f
private const val SEAMLESS_CLOSE_STIFFNESS = 330f
private const val SEAMLESS_RECOVER_STIFFNESS = 320f
// Progress maps to a screen-sized rect; a tight threshold prevents visible end-of-motion snaps.
private const val SEAMLESS_VISIBILITY_THRESHOLD = .0001f
private const val SEAMLESS_SOURCE_TTL_MS = 600L

private val seamlessOpenSpring = spring<Float>(
    dampingRatio = .89f,
    stiffness = SEAMLESS_OPEN_STIFFNESS,
    visibilityThreshold = SEAMLESS_VISIBILITY_THRESHOLD,
)
private val seamlessCloseSpring = spring<Float>(
    dampingRatio = .91f,
    stiffness = SEAMLESS_CLOSE_STIFFNESS,
    visibilityThreshold = SEAMLESS_VISIBILITY_THRESHOLD,
)
private val seamlessRecoverSpring = spring<Float>(
    dampingRatio = .88f,
    stiffness = SEAMLESS_RECOVER_STIFFNESS,
    visibilityThreshold = SEAMLESS_VISIBILITY_THRESHOLD,
)
private val seamlessDragRecoverSpring = spring<Float>(
    dampingRatio = .88f,
    stiffness = 340f,
    visibilityThreshold = .25f,
)

internal const val SEAMLESS_BACKGROUND_MIN_SCALE = .935f
internal const val SEAMLESS_BACKGROUND_MAX_BLUR_DP = 16f
internal const val SEAMLESS_FOREGROUND_MAX_BLUR_DP = 14f

internal fun seamlessBackgroundScale(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    return 1f - (1f - SEAMLESS_BACKGROUND_MIN_SCALE) * p
}

internal fun seamlessBackgroundBlurDp(progress: Float, advancedMaterial: Boolean): Float {
    if (!advancedMaterial) return 0f
    return SEAMLESS_BACKGROUND_MAX_BLUR_DP * progress.coerceIn(0f, 1f)
}

internal fun seamlessBackgroundScrimAlpha(progress: Float, isDark: Boolean): Float {
    val p = progress.coerceIn(0f, 1f)
    return p * if (isDark) .24f else .11f
}

internal fun seamlessBackgroundCornerRatio(progress: Float): Float =
    seamlessSmoothStep(0f, .35f, progress.coerceIn(0f, 1f))

internal fun seamlessForegroundBlurDp(progress: Float, advancedMaterial: Boolean): Float {
    if (!advancedMaterial) return 0f
    return SEAMLESS_FOREGROUND_MAX_BLUR_DP * (1f - seamlessSmoothStep(.05f, .58f, progress.coerceIn(0f, 1f)))
}

internal fun seamlessForegroundAlpha(progress: Float): Float =
    seamlessSmoothStep(.04f, .52f, progress.coerceIn(0f, 1f))

internal fun seamlessContainerVeilAlpha(progress: Float): Float =
    seamlessSmoothStep(0f, .24f, progress.coerceIn(0f, 1f))

internal fun seamlessRimAlpha(progress: Float): Float {
    val p = progress.coerceIn(0f, 1f)
    return sin(p * PI).toFloat().coerceIn(0f, 1f) * .16f
}

/** One source and one animation owner per navigation entry, within the existing Activity. */
internal class SeamlessSource(
    val bounds: () -> Rect?,
    val card: SeamlessCardGeometry? = null,
    val cornerRadiusPx: (() -> Float)? = null,
    val squircle: (() -> Boolean)? = null,
    val containerColor: (() -> Color)? = null,
    val isLiveSource: Boolean = false,
    val isSynthetic: Boolean = false,
)

private data class SeamlessCorners(
    val topLeft: Float,
    val topRight: Float,
    val bottomRight: Float,
    val bottomLeft: Float,
) {
    constructor(radius: Float) : this(radius, radius, radius, radius)
}

/** Insets are already adjusted for the current window; do not reuse one top corner for all four. */
@Composable
private fun rememberScreenCorners(): SeamlessCorners {
    val view = LocalView.current
    val fallback = with(LocalDensity.current) { 28.dp.toPx() }
    fun read(): SeamlessCorners {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return SeamlessCorners(fallback)
        val insets = view.rootWindowInsets ?: return SeamlessCorners(fallback)
        fun radius(position: Int) = insets.getRoundedCorner(position)?.radius?.toFloat() ?: 0f
        val tl = radius(RoundedCorner.POSITION_TOP_LEFT)
        val tr = radius(RoundedCorner.POSITION_TOP_RIGHT)
        val br = radius(RoundedCorner.POSITION_BOTTOM_RIGHT)
        val bl = radius(RoundedCorner.POSITION_BOTTOM_LEFT)
        return if (tl == 0f && tr == 0f && br == 0f && bl == 0f) SeamlessCorners(fallback)
        else SeamlessCorners(tl, tr, br, bl)
    }
    var corners by remember(view, fallback) { mutableStateOf(read()) }
    DisposableEffect(view, fallback) {
        val listener = ViewTreeObserver.OnGlobalLayoutListener { corners = read() }
        val observer = view.viewTreeObserver
        observer.addOnGlobalLayoutListener(listener)
        corners = read()
        onDispose { if (observer.isAlive) observer.removeOnGlobalLayoutListener(listener) }
    }
    return corners
}

private fun mix(start: Float, end: Float, progress: Float) = start + (end - start) * progress

private fun mix(start: Rect, end: Rect, progress: Float) = Rect(
    mix(start.left, end.left, progress),
    mix(start.top, end.top, progress),
    mix(start.right, end.right, progress),
    mix(start.bottom, end.bottom, progress),
)

/** Match the card's G2 continuous corners at the source and physical screen corners at the endpoint. */
private fun Path.seamlessMask(rect: Rect, corners: SeamlessCorners, squircle: Float) {
    reset()
    val limit = min(rect.width, rect.height).coerceAtLeast(0f) / 2f
    val extension = mix(1f, 1.1f, squircle)
    val control = mix(.5522848f, .643f, squircle)
    val tl = (corners.topLeft * extension).coerceIn(0f, limit)
    val tr = (corners.topRight * extension).coerceIn(0f, limit)
    val br = (corners.bottomRight * extension).coerceIn(0f, limit)
    val bl = (corners.bottomLeft * extension).coerceIn(0f, limit)
    val l = rect.left; val t = rect.top; val r = rect.right; val b = rect.bottom
    moveTo(l + tl, t)
    lineTo(r - tr, t)
    cubicTo(r - tr * (1f - control), t, r, t + tr * (1f - control), r, t + tr)
    lineTo(r, b - br)
    cubicTo(r, b - br * (1f - control), r - br * (1f - control), b, r - br, b)
    lineTo(l + bl, b)
    cubicTo(l + bl * (1f - control), b, l, b - bl * (1f - control), l, b - bl)
    lineTo(l, t + tl)
    cubicTo(l, t + tl * (1f - control), l + tl * (1f - control), t, l + tl, t)
    close()
}

internal class SeamlessEntry(
    val source: SeamlessSource,
    val initialBounds: Rect,
    val initialCardBounds: Rect? = source.card?.bounds(),
    val initialWindowBounds: Rect? = null,
) {
    val usesLiveSource = source.isLiveSource
    val openSpring = if (usesLiveSource) playerMorphSpring else seamlessOpenSpring
    val closeSpring = if (usesLiveSource) playerMorphSpring else seamlessCloseSpring
    val releaseSpring = if (usesLiveSource) playerMorphReleaseSpring else seamlessRecoverSpring
    val progress = Animatable(0f, visibilityThreshold = SEAMLESS_VISIBILITY_THRESHOLD)
    val dragOffsetX = Animatable(0f, visibilityThreshold = .25f)
    val dragOffsetY = Animatable(0f, visibilityThreshold = .25f)
    var gesturing by mutableStateOf(false)
    var closing by mutableStateOf(false)
    var returnBounds by mutableStateOf<Rect?>(null)
    var pageBounds by mutableStateOf<Rect?>(null)
    var releaseVelocity = 0f
    var returnEffectOrigin by mutableStateOf<Float?>(null)

    internal fun resolveReturnBounds(): Rect {
        // Underlying pages are scaled down while covered; reuse the unscaled initialBounds
        // unless the source is live outside the page stack (Search FAB) or the window resized.
        val frame = pageBounds
        val windowUnchanged = initialWindowBounds != null && frame != null &&
            kotlin.math.abs(initialWindowBounds.width - frame.width) < 2f &&
            kotlin.math.abs(initialWindowBounds.height - frame.height) < 2f
        if (!usesLiveSource && windowUnchanged) return initialBounds
        val fresh = source.bounds()?.takeIf { it.width > 1f && it.height > 1f }
        if (fresh != null && frame != null) {
            val visible = fresh.right > frame.left && fresh.left < frame.right &&
                fresh.bottom > frame.top && fresh.top < frame.bottom
            if (visible) return fresh
        }
        return fresh ?: initialBounds
    }

    suspend fun close(initialVelocity: Float = 0f, effectOrigin: Float? = null) {
        if (effectOrigin == null || returnBounds == null) returnBounds = resolveReturnBounds()
        returnEffectOrigin = effectOrigin?.coerceAtLeast(.001f)
        closing = true
        progress.stop()
        if (usesLiveSource && progress.value == 0f) return
        val stiffness = if (usesLiveSource) PLAYER_MORPH_STIFFNESS else SEAMLESS_CLOSE_STIFFNESS
        val closingVelocity = initialVelocity.coerceIn(-sqrt(stiffness) * progress.value.coerceAtLeast(0f), 0f)
        coroutineScope {
            launch { dragOffsetX.animateTo(0f, seamlessDragRecoverSpring) }
            launch { dragOffsetY.animateTo(0f, seamlessDragRecoverSpring) }
            launch {
                progress.animateTo(
                    0f,
                    if (effectOrigin == null) closeSpring else releaseSpring,
                    initialVelocity = closingVelocity,
                )
            }
        }
    }
}

internal fun SeamlessEntry.searchMorphBounds(progress: Float): Rect {
    val sourceBounds = returnBounds ?: initialBounds
    return mix(sourceBounds, pageBounds ?: sourceBounds, progress)
}

internal const val SEARCH_BUTTON_MATERIAL_END = .24f

internal class SeamlessNavigationState {
    val entries = mutableStateMapOf<Int, SeamlessEntry>()
    var pendingSource: SeamlessSource? = null
    private var pendingSourceTimestampMs: Long = 0L
    private var lastTapOffset: Offset? = null
    private var lastTapTimestampMs: Long = 0L
    var windowBounds: Rect? = null
    var rootWasSeamless = false

    fun arm(source: SeamlessSource) {
        pendingSource = source
        pendingSourceTimestampMs = SystemClock.uptimeMillis()
    }

    fun recordTap(windowOffset: Offset) {
        lastTapOffset = windowOffset
        lastTapTimestampMs = SystemClock.uptimeMillis()
    }

    private fun consumePendingSource(): SeamlessSource? {
        val candidate = pendingSource ?: return null
        val fresh = (SystemClock.uptimeMillis() - pendingSourceTimestampMs) <= SEAMLESS_SOURCE_TTL_MS
        pendingSource = null
        return candidate.takeIf { fresh }
    }

    private fun buildFallbackSource(densityPx: Float): SeamlessSource? {
        val frame = windowBounds?.takeIf { it.width > 1f && it.height > 1f } ?: return null
        val tap = lastTapOffset?.takeIf {
            (SystemClock.uptimeMillis() - lastTapTimestampMs) <= SEAMLESS_SOURCE_TTL_MS
        }
        val rect = if (tap != null) {
            val halfW = min(frame.width * .21f, 84f * densityPx).coerceAtLeast(28f * densityPx)
            val halfH = min(frame.height * .055f, 34f * densityPx).coerceAtLeast(22f * densityPx)
            val cx = tap.x.coerceIn(frame.left + halfW, frame.right - halfW)
            val cy = tap.y.coerceIn(frame.top + halfH, frame.bottom - halfH)
            Rect(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
        } else {
            val insetX = frame.width * .07f
            val insetY = frame.height * .07f
            Rect(frame.left + insetX, frame.top + insetY, frame.right - insetX, frame.bottom - insetY)
        }
        val cornerPx = (if (tap != null) 24f else 32f) * densityPx
        return SeamlessSource(
            bounds = { rect },
            cornerRadiusPx = { cornerPx },
            squircle = { true },
            isSynthetic = true,
        )
    }

    fun open(
        index: Int,
        enabled: Boolean,
        explicitSource: SeamlessSource? = null,
        densityPx: Float = 3f,
        allowSyntheticFallback: Boolean = true,
    ) {
        val consumedPending = if (explicitSource == null) consumePendingSource() else {
            pendingSource = null
            null
        }
        if (!enabled) {
            if (index == 0) rootWasSeamless = false
            entries.remove(index)
            return
        }
        val resolvedSource = explicitSource
            ?: consumedPending
            ?: if (allowSyntheticFallback) buildFallbackSource(densityPx) else null
        val bounds = resolvedSource?.bounds()?.takeIf { it.width > 0f && it.height > 0f }
            ?: if (allowSyntheticFallback && resolvedSource != null && !resolvedSource.isSynthetic) {
                buildFallbackSource(densityPx)?.bounds()
            } else null
        val finalSource = if (bounds != null && resolvedSource != null && resolvedSource.bounds()?.takeIf { it.width > 0f && it.height > 0f } != null) {
            resolvedSource
        } else if (allowSyntheticFallback) {
            buildFallbackSource(densityPx)
        } else null
        val finalBounds = finalSource?.bounds()?.takeIf { it.width > 0f && it.height > 0f }
        if (index == 0) rootWasSeamless = finalBounds != null
        if (finalSource != null && finalBounds != null) {
            entries[index] = SeamlessEntry(
                source = finalSource,
                initialBounds = finalBounds,
                initialCardBounds = finalSource.card?.bounds(),
                initialWindowBounds = windowBounds,
            )
        } else {
            entries.remove(index)
        }
    }
}

internal val LocalSeamlessNavigation = compositionLocalOf<SeamlessNavigationState?> { null }

/**
 * Zero-idle-overhead seamless source hook.
 * Tracks only window bounds on layout placement and arms the navigation state right on click.
 */
@Composable
internal fun rememberSeamlessClick(
    cornerRadius: Dp = 18.dp,
    squircle: Boolean? = null,
    containerColor: Color = Color.Unspecified,
    useAmbientCard: Boolean = false,
    onClick: () -> Unit,
): Pair<Modifier, () -> Unit> {
    val navigation = LocalSeamlessNavigation.current
    val currentOnClick by rememberUpdatedState(onClick)
    if (navigation == null) return Modifier to currentOnClick
    val density = LocalDensity.current
    val uiStyle = LocalAppUiStyle.current
    val ambientCard = if (useAmbientCard) LocalSeamlessCard.current else null
    val cornerPx by rememberUpdatedState(with(density) { cornerRadius.toPx() })
    val isSquircle by rememberUpdatedState(squircle ?: (ambientCard?.squircle ?: (uiStyle == AppUiStyle.HYPER)))
    val tintColor by rememberUpdatedState(
        if (containerColor != Color.Unspecified) containerColor
        else ambientCard?.color ?: Color.Transparent,
    )
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val source = remember(ambientCard) {
        SeamlessSource(
            bounds = {
                coordinates?.takeIf { it.isAttached }
                    ?.boundsInWindow(clipBounds = false)
                    ?.takeIf { it.width > 0f && it.height > 0f }
            },
            card = ambientCard,
            cornerRadiusPx = { ambientCard?.radius?.takeIf { it > 0f } ?: cornerPx },
            squircle = { isSquircle },
            containerColor = { tintColor },
        )
    }
    val modifier = remember { Modifier.onGloballyPositioned { coordinates = it } }
    val wrappedClick = remember(navigation, source) {
        {
            navigation.arm(source)
            currentOnClick()
        }
    }
    return modifier to wrappedClick
}

/** Interpolate source rect into full page, including the inverse path for predictive back. */
@Composable
internal fun SeamlessPageFrame(
    entry: SeamlessEntry?,
    content: @Composable () -> Unit,
) {
    if (entry == null) { content(); return }
    LaunchedEffect(entry) {
        if (!entry.closing && !entry.gesturing) entry.progress.animateTo(1f, entry.openSpring)
    }
    if (entry.usesLiveSource) {
        LiveSourcePageFrame(entry, content)
        return
    }
    ContainerMorphPageFrame(entry, content)
}

/**
 * One-shot continuous container morph (Apple Music iOS + Mochi Compose + MIUIX).
 * Reads animation progress strictly in draw/graphicsLayer phases for zero per-frame recomposition.
 */
@Composable
private fun ContainerMorphPageFrame(
    entry: SeamlessEntry,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val screenCorners = rememberScreenCorners()
    val advancedMaterial = LocalAdvancedMaterialEnabled.current
    val destinationSurface = searchPageSurfaceColor()
    val isDark = destinationSurface.luminance() < .5f
    val rimColor = if (isDark) Color.White else MiuixTheme.colorScheme.outline
    val clipPath = remember { Path() }
    val fallbackSourceRadiusPx = with(density) { 20.dp.toPx() }
    val rimStrokePx = with(density) { 1.dp.toPx() }
    var frameBounds by remember { mutableStateOf<Rect?>(null) }

    Box(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned {
                val bounds = it.boundsInWindow(clipBounds = false)
                frameBounds = bounds
                entry.pageBounds = bounds
            }
            .drawWithContent {
                val progress = entry.progress.value.coerceIn(0f, 1f)
                val settled = progress >= .9995f && !entry.gesturing && !entry.closing
                if (settled) {
                    drawContent()
                    return@drawWithContent
                }
                if (progress <= .0005f) return@drawWithContent
                val full = frameBounds ?: return@drawWithContent
                val sourceBounds = entry.returnBounds ?: entry.initialBounds
                val dx = entry.dragOffsetX.value
                val dy = entry.dragOffsetY.value
                val rect = Rect(
                    left = (sourceBounds.left - full.left) * (1f - progress) + dx,
                    top = (sourceBounds.top - full.top) * (1f - progress) + dy,
                    right = (sourceBounds.right - full.left) * (1f - progress) + full.width * progress + dx,
                    bottom = (sourceBounds.bottom - full.top) * (1f - progress) + full.height * progress + dy,
                )
                val card = entry.source.card
                val sourceRadius = entry.source.cornerRadiusPx?.invoke()?.takeIf { it > 0f }
                    ?: card?.radius?.takeIf { it > 0f }
                    ?: fallbackSourceRadiusPx
                val cardBounds = entry.initialCardBounds ?: sourceBounds
                // For grouped MIUIX cards, smoothly morph from the card's clipped row slice to the row bounds.
                val sourceMask = mix(cardBounds, sourceBounds, seamlessSmoothStep(0f, .22f, progress))
                val maskRect = mix(sourceMask, full, progress).translate(Offset(-full.left + dx, -full.top + dy))
                val corners = SeamlessCorners(
                    mix(sourceRadius, screenCorners.topLeft, progress),
                    mix(sourceRadius, screenCorners.topRight, progress),
                    mix(sourceRadius, screenCorners.bottomRight, progress),
                    mix(sourceRadius, screenCorners.bottomLeft, progress),
                )
                val squircle = if (entry.source.squircle?.invoke() ?: (card?.squircle == true)) 1f - progress else 0f
                clipPath.seamlessMask(maskRect, corners, squircle)

                val effectProgress = when {
                    entry.closing && entry.returnEffectOrigin != null ->
                        (progress / entry.returnEffectOrigin!!).coerceIn(0f, 1f)
                    entry.gesturing -> 1f
                    else -> progress
                }
                val sourceTint = entry.source.containerColor?.invoke()?.takeIf { it.alpha > .01f }
                val containerColor = if (sourceTint != null) {
                    lerp(sourceTint, destinationSurface, seamlessSmoothStep(0f, .42f, effectProgress))
                } else {
                    destinationSurface
                }
                val veilAlpha = seamlessContainerVeilAlpha(effectProgress)

                drawContext.canvas.save()
                drawContext.canvas.clipRect(rect.left, rect.top, rect.right, rect.bottom)
                drawContext.canvas.clipPath(clipPath)
                if (veilAlpha > .001f) {
                    drawRect(containerColor.copy(alpha = containerColor.alpha * veilAlpha))
                }
                drawContent()
                drawContext.canvas.restore()

                val rimAlpha = seamlessRimAlpha(progress)
                if (rimAlpha > .005f) {
                    drawPath(clipPath, color = rimColor.copy(alpha = rimAlpha), style = Stroke(width = rimStrokePx))
                }
            },
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val progress = entry.progress.value.coerceIn(0f, 1f)
                    val settled = progress >= .9995f && !entry.gesturing && !entry.closing
                    if (settled) {
                        scaleX = 1f
                        scaleY = 1f
                        translationX = 0f
                        translationY = 0f
                        alpha = 1f
                        renderEffect = null
                        return@graphicsLayer
                    }
                    val full = frameBounds
                    val sourceBounds = entry.returnBounds ?: entry.initialBounds
                    val dx = entry.dragOffsetX.value
                    val dy = entry.dragOffsetY.value
                    val effectProgress = when {
                        entry.closing && entry.returnEffectOrigin != null ->
                            (progress / entry.returnEffectOrigin!!).coerceIn(0f, 1f)
                        entry.gesturing -> 1f
                        else -> progress
                    }
                    if (full != null && full.width > 0f && full.height > 0f) {
                        val rectLeft = (sourceBounds.left - full.left) * (1f - progress) + dx
                        val rectTop = (sourceBounds.top - full.top) * (1f - progress) + dy
                        val rectRight = (sourceBounds.right - full.left) * (1f - progress) + full.width * progress + dx
                        val rectBottom = (sourceBounds.bottom - full.top) * (1f - progress) + full.height * progress + dy
                        val rectW = (rectRight - rectLeft).coerceAtLeast(1f)
                        val rectH = (rectBottom - rectTop).coerceAtLeast(1f)
                        // Continuous, strictly monotonic scale matching the morphing container
                        // so shrinking never jumps or snaps into clipping mid-transition.
                        val widthScale = rectW / full.width
                        val heightScale = rectH / full.height
                        val contentScale = maxOf(widthScale, heightScale).coerceIn(.05f, 1f)
                        transformOrigin = TransformOrigin(0f, 0f)
                        scaleX = contentScale
                        scaleY = contentScale
                        translationX = rectLeft + (rectW - full.width * contentScale) * .5f
                        translationY = rectTop
                    }
                    alpha = seamlessForegroundAlpha(effectProgress)
                    val blurPx = seamlessForegroundBlurDp(effectProgress, advancedMaterial).dp.toPx()
                    renderEffect = if (blurPx > .1f && alpha > .01f) {
                        BlurEffect(blurPx, blurPx, TileMode.Clamp)
                    } else null
                },
        ) {
            content()
        }
    }
}

/** Keep the page layout measured at full size and scale it to fit the morphing container. */
@Composable
private fun LiveSourcePageFrame(entry: SeamlessEntry, content: @Composable () -> Unit) {
    val screenCorner = rememberBottomScreenCornerRadius(0.dp)
    val advancedMaterial = LocalAdvancedMaterialEnabled.current
    val clipPath = remember { Path() }
    val surface = searchPageSurfaceColor()
    Box(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned { entry.pageBounds = it.boundsInWindow(clipBounds = false) }
            .drawWithContent {
                val progress = entry.progress.value.coerceIn(0f, 1f)
                if (progress >= .9995f && !entry.gesturing && !entry.closing) {
                    drawContent()
                } else if (progress > 0f) {
                    val frame = entry.pageBounds ?: return@drawWithContent
                    val source = entry.returnBounds ?: entry.initialBounds
                    val rect = entry.searchMorphBounds(progress)
                        .translate(Offset(-frame.left + entry.dragOffsetX.value, -frame.top + entry.dragOffsetY.value))
                    val radius = playerMorphCornerRadius(progress, (source.minDimension / 2f).toDp(), screenCorner).toPx()
                    clipPath.seamlessMask(rect, SeamlessCorners(radius), 0f)
                    drawContext.canvas.save()
                    drawContext.canvas.clipPath(clipPath)
                    drawRect(surface, alpha = seamlessSmoothStep(.14f, SEARCH_BUTTON_MATERIAL_END, progress))
                    drawContent()
                    drawContext.canvas.restore()
                }
            },
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val progress = entry.progress.value.coerceIn(0f, 1f)
                    val reveal = seamlessSmoothStep(SEARCH_BUTTON_MATERIAL_END, .9f, progress)
                    val frame = entry.pageBounds
                    if (progress < .9995f && frame != null && frame.width > 0f && frame.height > 0f) {
                        val rect = entry.searchMorphBounds(progress)
                        val scale = min(rect.width / frame.width, rect.height / frame.height)
                        scaleX = scale
                        scaleY = scale
                        translationX = rect.center.x - frame.center.x + entry.dragOffsetX.value
                        translationY = rect.center.y - frame.center.y + entry.dragOffsetY.value
                    } else {
                        scaleX = 1f
                        scaleY = 1f
                        translationX = 0f
                        translationY = 0f
                    }
                    alpha = reveal
                    val radius = if (advancedMaterial) 12.dp.toPx() * (1f - reveal) else 0f
                    renderEffect = if (radius > .1f && reveal > 0f && reveal < 1f) {
                        BlurEffect(radius, radius, TileMode.Clamp)
                    } else null
                },
        ) { content() }
    }
}

@Composable
internal fun searchPageSurfaceColor(): Color = when (LocalAppUiStyle.current) {
    AppUiStyle.ONE -> Color(rememberActiveOneUiPalette().background)
    AppUiStyle.MATERIAL -> rememberActiveExpressiveScheme().surface
    AppUiStyle.HYPER -> MiuixTheme.colorScheme.surface
}

internal fun searchChromeVisibility(progress: Float): Float = 1f - seamlessSmoothStep(.06f, .92f, progress)

internal fun seamlessSmoothStep(start: Float, end: Float, value: Float): Float {
    val t = ((value - start) / (end - start)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** Commit removes the page only after close(); cancellation expands the same page again with spring physics. */
@Composable
internal fun SeamlessPredictiveBack(
    entry: SeamlessEntry?,
    enabled: Boolean,
    maxProgress: Float,
    onBack: () -> Unit,
) {
    val currentBack by rememberUpdatedState(onBack)
    val density = LocalDensity.current
    val maxDragXPx = with(density) { 26.dp.toPx() }
    val maxDragYPx = with(density) { 48.dp.toPx() }
    PredictiveBackHandler(enabled = enabled && entry != null && !entry.closing) { events ->
        val active = entry ?: return@PredictiveBackHandler
        active.progress.stop()
        active.dragOffsetX.stop()
        active.dragOffsetY.stop()
        val startProgress = active.progress.value
        active.releaseVelocity = 0f
        var lastProgress = startProgress
        var lastTime = 0L
        var firstTouchY: Float? = null
        active.returnBounds = active.resolveReturnBounds()
        active.gesturing = true
        try {
            events.collect { event ->
                val gesture = event.progress.coerceIn(0f, 1f)
                val baseY = firstTouchY ?: event.touchY
                if (firstTouchY == null) firstTouchY = baseY
                val closeProgress = if (active.usesLiveSource) {
                    morphBackProgress(gesture, maxProgress)
                } else {
                    .48f * maxProgress.coerceIn(.1f, 1f) * gesture
                }
                val next = startProgress * (1f - closeProgress)
                val now = System.nanoTime()
                if (lastTime != 0L) {
                    val seconds = (now - lastTime) / 1_000_000_000f
                    if (seconds > .001f) {
                        active.releaseVelocity =
                            (active.releaseVelocity * .65f + (next - lastProgress) / seconds * .35f).coerceIn(-3f, 3f)
                    }
                }
                lastTime = now
                lastProgress = next
                val edgeSign = if (event.swipeEdge == BackEventCompat.EDGE_LEFT) 1f else -1f
                active.progress.snapTo(next)
                if (!active.usesLiveSource) {
                    active.dragOffsetX.snapTo(edgeSign * gesture * maxDragXPx)
                    active.dragOffsetY.snapTo(((event.touchY - baseY) * .28f).coerceIn(-maxDragYPx, maxDragYPx))
                }
            }
            currentBack()
        } catch (_: CancellationException) {
            withContext(NonCancellable) {
                if (!active.closing) {
                    coroutineScope {
                        launch { active.dragOffsetX.animateTo(0f, seamlessDragRecoverSpring) }
                        launch { active.dragOffsetY.animateTo(0f, seamlessDragRecoverSpring) }
                        launch {
                            active.progress.animateTo(
                                1f,
                                active.releaseSpring,
                                initialVelocity = active.releaseVelocity,
                            )
                        }
                    }
                }
            }
        } finally {
            active.gesturing = false
        }
    }
}

/** Legacy convenience wrapper kept for compatibility; delegates to zero-overhead seamless source registration. */
@Composable
internal fun SharedViewArrowPreference(
    title: String,
    summary: String? = null,
    enabled: Boolean = true,
    startAction: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    val (sourceModifier, seamlessClick) = rememberSeamlessClick(
        cornerRadius = 26.dp,
        containerColor = LocalSeamlessCard.current?.color ?: CardDefaults.defaultColors().color,
        useAmbientCard = true,
        onClick = onClick,
    )
    Box(sourceModifier) {
        ArrowPreference(
            title = title,
            summary = summary,
            enabled = enabled,
            startAction = startAction,
            onClick = seamlessClick,
        )
    }
}
