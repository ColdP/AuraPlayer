// SPDX-License-Identifier: AGPL-3.0-or-later
@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package btm.m.auraplayer.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.neverEqualPolicy
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.node.DelegatableNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import btm.m.auraplayer.ui.navigation.NavigationMaterial
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.BackdropEffectScope
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow
import com.kyant.backdrop.shadow.Shadow
import com.kyant.shapes.RoundedRectangularShape
import top.yukonga.miuix.kmp.theme.MiuixTheme
import ui.feice.mochi.effect.glass.MochiBackdrop
import ui.feice.mochi.effect.glass.MotionKeyedBackdrop
import ui.feice.mochi.effect.glass.mochiBackdropSource
import ui.feice.mochi.effect.glass.mochiLayerBackdrop
import ui.feice.mochi.effect.glass.motionKey as backdropMotionKey
import ui.feice.mochi.effect.glass.rememberMochiBackdrop
import ui.feice.mochi.effect.glass.engine.LiquidFrame
import ui.feice.mochi.effect.glass.engine.LiquidLook
import ui.feice.mochi.effect.glass.engine.LiquidShape
import ui.feice.mochi.effect.glass.engine.liquidNode
import ui.feice.mochi.effect.glass.engine.liquidRecipe
import ui.feice.mochi.shape.MochiCapsule
import ui.feice.mochi.theme.MochiGlassStyle
import top.yukonga.miuix.kmp.blur.Backdrop as MiuixBackdrop
import kotlin.math.ceil

private val NoOpMochiAdapt: (Boolean?) -> Unit = {}
private val RectangleShapeProvider: () -> Shape = { RectangleShape }
private val NoOpBackdropEffects: BackdropEffectScope.() -> Unit = {}

/** Exposes Mochi's internal LayerBackdrop anchor registration to Aura's page/root hosts. */
internal fun Modifier.auraMochiLayerBackdrop(backdrop: LayerBackdrop): Modifier =
    mochiLayerBackdrop(backdrop)

internal class AuraRecordOnce {
    var replay: Boolean = false
}

internal class AuraLayerBackdrop(
    val backdrop: LayerBackdrop,
    internal val once: AuraRecordOnce,
)

private class AuraRecordOnceNode(var once: AuraRecordOnce) : Modifier.Node(), DrawModifierNode {
    private var layer: GraphicsLayer? = null

    override fun onAttach() {
        layer = requireGraphicsContext().createGraphicsLayer()
    }

    override fun onDetach() {
        layer?.let { requireGraphicsContext().releaseGraphicsLayer(it) }
        layer = null
    }

    override fun ContentDrawScope.draw() {
        val current = layer
        if (current == null || size.width < 1f || size.height < 1f) {
            drawContent()
            return
        }
        if (!once.replay) {
            current.record { this@draw.drawContent() }
        }
        drawLayer(current)
    }
}

private data class AuraRecordOnceElement(
    private val once: AuraRecordOnce,
) : ModifierNodeElement<AuraRecordOnceNode>() {
    override fun create(): AuraRecordOnceNode = AuraRecordOnceNode(once)

    override fun update(node: AuraRecordOnceNode) {
        node.once = once
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "auraRecordOnce"
    }
}

/**
 * Single-pass LayerBackdrop paired with Mochi's anchor registration so content
 * is recorded once and replayed into the backdrop without a second draw pass.
 */
@Composable
internal fun rememberAuraLayerBackdrop(background: Color? = null): AuraLayerBackdrop {
    val bgState = rememberUpdatedState(background)
    val once = remember { AuraRecordOnce() }
    val layer = rememberLayerBackdrop {
        bgState.value?.let { drawRect(it) }
        once.replay = true
        try {
            drawContent()
        } finally {
            once.replay = false
        }
    }
    return remember(layer, once) { AuraLayerBackdrop(layer, once) }
}

internal fun Modifier.auraLayerBackdrop(source: AuraLayerBackdrop): Modifier =
    graphicsLayer()
        .mochiLayerBackdrop(source.backdrop)
        .then(AuraRecordOnceElement(source.once))

private class MutableAnchorRef {
    var coordinates: LayoutCoordinates? = null
}

private class MotionKeyedLayerBackdrop(
    private val target: LayerBackdrop,
    private val anchorRef: MutableAnchorRef,
) : Backdrop, MotionKeyedBackdrop {
    override val isCoordinatesDependent: Boolean get() = target.isCoordinatesDependent

    override fun motionKey(coordinates: LayoutCoordinates, out: MutableList<Any>): Boolean {
        val anchor = anchorRef.coordinates?.takeIf { it.isAttached } ?: return false
        val local = runCatching { anchor.localPositionOf(coordinates, Offset.Zero) }.getOrNull() ?: return false
        out.add(local)
        return true
    }

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
    ) {
        with(target) { drawBackdrop(density, coordinates, layerBlock) }
    }
}

private class CaptureOnlyBlurredBackdropNode(
    var source: Backdrop,
    var target: LayerBackdrop,
    var blurRadiusPx: Float,
    var backgroundColor: Color,
    var anchorRef: MutableAnchorRef,
) : Modifier.Node(), DrawModifierNode, GlobalPositionAwareModifierNode {
    private var cachedBlurRadiusPx: Float = -1f
    private var lastPosition: Offset = Offset.Unspecified

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (coordinates.isAttached) {
            target.layerCoordinates = coordinates
            anchorRef.coordinates = coordinates
            val pos = coordinates.positionInWindow()
            if (pos != lastPosition) {
                lastPosition = pos
                invalidateDraw()
            }
        }
    }

    override fun onDetach() {
        target.layerCoordinates = null
        anchorRef.coordinates = null
        lastPosition = Offset.Unspecified
        cachedBlurRadiusPx = -1f
    }

    override fun ContentDrawScope.draw() {
        val width = ceil(size.width).toInt()
        val height = ceil(size.height).toInt()
        if (width < 1 || height < 1) return
        val coords = (this@CaptureOnlyBlurredBackdropNode as DelegatableNode).requireLayoutCoordinates()
        if (!coords.isAttached) return
        target.layerCoordinates = coords
        anchorRef.coordinates = coords
        val radius = if (blurRadiusPx > 0.1f) blurRadiusPx else 0f
        if (radius != cachedBlurRadiusPx) {
            cachedBlurRadiusPx = radius
            target.graphicsLayer.renderEffect = if (radius > 0f) {
                BlurEffect(radius, radius, TileMode.Clamp)
            } else {
                null
            }
        }
        target.graphicsLayer.clip = true
        target.graphicsLayer.record(IntSize(width, height)) {
            drawRect(backgroundColor)
            with(source) { drawBackdrop(this@record, coords, null) }
        }
    }
}

private data class CaptureOnlyBlurredBackdropElement(
    private val source: Backdrop,
    private val target: LayerBackdrop,
    private val blurRadiusPx: Float,
    private val backgroundColor: Color,
    private val anchorRef: MutableAnchorRef,
) : ModifierNodeElement<CaptureOnlyBlurredBackdropNode>() {
    override fun create(): CaptureOnlyBlurredBackdropNode =
        CaptureOnlyBlurredBackdropNode(source, target, blurRadiusPx, backgroundColor, anchorRef)

    override fun update(node: CaptureOnlyBlurredBackdropNode) {
        val changed = node.source != source ||
            node.target != target ||
            node.blurRadiusPx != blurRadiusPx ||
            node.backgroundColor != backgroundColor ||
            node.anchorRef != anchorRef
        if (node.target != target) {
            node.target.layerCoordinates = null
            node.anchorRef.coordinates = null
        }
        node.source = source
        node.target = target
        node.blurRadiusPx = blurRadiusPx
        node.backgroundColor = backgroundColor
        node.anchorRef = anchorRef
        if (changed) node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "captureOnlyBlurredBackdrop"
    }
}

private fun Shape.mochiCornerRadiusPx(size: Size, direction: LayoutDirection, density: Density): Float = when (this) {
    RectangleShape -> 0f
    CircleShape, MochiCapsule -> size.minDimension * .5f
    is RoundedRectangularShape -> {
        val corners = corners(size, direction, density)
        minOf(corners.topLeft, corners.topRight, corners.bottomLeft, corners.bottomRight)
    }
    is CornerBasedShape -> minOf(
        topStart.toPx(size, density),
        topEnd.toPx(size, density),
        bottomEnd.toPx(size, density),
        bottomStart.toPx(size, density),
    )
    else -> (createOutline(size, direction, density) as? Outline.Rounded)?.roundRect?.let { rect ->
        minOf(
            rect.topLeftCornerRadius.x,
            rect.topRightCornerRadius.x,
            rect.bottomLeftCornerRadius.x,
            rect.bottomRightCornerRadius.x,
        )
    } ?: 0f
}

private class MochiWrappedBackdrop(
    private val backdrop: Backdrop,
    var surfaceTransform: (GraphicsLayerScope.() -> Unit)?,
    private val blurLayer: GraphicsLayer?,
    private val extraBlurPercent: Int,
) : Backdrop, MotionKeyedBackdrop {
    private var cachedBlurRadiusPx: Float = -1f

    override val isCoordinatesDependent: Boolean get() = backdrop.isCoordinatesDependent

    override fun motionKey(coordinates: LayoutCoordinates, out: MutableList<Any>): Boolean =
        backdrop.backdropMotionKey(coordinates, out)

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
    ) {
        val transform = layerBlock ?: surfaceTransform
        if (blurLayer == null || extraBlurPercent <= 0 || size.width < 1f || size.height < 1f) {
            with(backdrop) { drawBackdrop(density, coordinates, transform) }
            return
        }
        val radius = extraBlurPercent * density.density * .042f
        if (radius != cachedBlurRadiusPx) {
            cachedBlurRadiusPx = radius
            blurLayer.renderEffect = BlurEffect(radius, radius, TileMode.Clamp)
        }
        blurLayer.record(density, layoutDirection, IntSize(ceil(size.width).toInt(), ceil(size.height).toInt())) {
            with(backdrop) { drawBackdrop(density, coordinates, transform) }
        }
        drawLayer(blurLayer)
    }
}

internal fun liquidNavigationSurfaceTint(dark: Boolean): Color =
    (if (dark) Color(0xFF121212) else Color(0xFFFAFAFA)).copy(alpha = .4f)

@Composable
internal fun rememberMochiNavigationBackdrop(
    backdrop: Backdrop,
    blurPercent: Int,
    width: Dp,
    height: Dp,
    modifier: Modifier,
): MochiBackdrop {
    if (blurPercent <= 0 && backdrop is LayerBackdrop) {
        return remember(backdrop) { MochiBackdrop(backdrop) }
    }
    val target = rememberLayerBackdrop()
    val anchorRef = remember { MutableAnchorRef() }
    val backgroundColor = MiuixTheme.colorScheme.surface
    Box(
        modifier.navigationBackdropSample(
            source = backdrop,
            target = target,
            blurPercent = blurPercent,
            width = width,
            height = height,
            backgroundColor = backgroundColor,
            anchorRef = anchorRef,
        ),
    )
    return remember(target) { MochiBackdrop(target) }
}

@Composable
internal fun NavigationBlurredBackdrop(
    backdrop: Backdrop,
    blurPercent: Int,
    width: Dp,
    height: Dp,
    modifier: Modifier,
): Backdrop {
    if (blurPercent <= 0) return backdrop
    val blurredPage = rememberLayerBackdrop()
    val anchorRef = remember { MutableAnchorRef() }
    val backgroundColor = MiuixTheme.colorScheme.surface
    Box(
        modifier.navigationBackdropSample(
            source = backdrop,
            target = blurredPage,
            blurPercent = blurPercent,
            width = width,
            height = height,
            backgroundColor = backgroundColor,
            anchorRef = anchorRef,
        ),
    )
    return remember(blurredPage, anchorRef) { MotionKeyedLayerBackdrop(blurredPage, anchorRef) }
}

@Composable
private fun Modifier.navigationBackdropSample(
    source: Backdrop,
    target: LayerBackdrop,
    blurPercent: Int,
    width: Dp,
    height: Dp,
    backgroundColor: Color = MiuixTheme.colorScheme.surface,
    anchorRef: MutableAnchorRef,
): Modifier {
    val density = LocalDensity.current
    // Size the overscan margin to Mochi's actual lens reach (+12dp headroom for press/stretch)
    // so morphing surfaces do not allocate a screen-sized offscreen blur layer every frame.
    val samplePadding = remember(height) {
        val reach = liquidRecipe(MochiGlassStyle.Regular, dark = false, h = height.value.coerceAtLeast(1f)).reach
        (ceil(reach) + 12f).dp
    }
    val blurRadiusPx = if (blurPercent <= 0) 0f else with(density) { (4.2f * blurPercent / 100f).dp.toPx() }
    return size(width, height)
        .wrapContentSize(unbounded = true)
        .requiredSize(width + samplePadding * 2, height + samplePadding * 2)
        .then(CaptureOnlyBlurredBackdropElement(source, target, blurRadiusPx, backgroundColor, anchorRef))
}

@Composable
internal fun Modifier.drawLiquidGlassBackdrop(
    backdrop: Backdrop,
    shape: () -> Shape,
    effects: BackdropEffectScope.(NavigationMaterial) -> Unit,
    highlight: (() -> Highlight?)? = { Highlight.Default },
    shadow: (() -> Shadow?)? = { Shadow.Default },
    innerShadow: (() -> InnerShadow?)? = null,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    exportedBackdrop: LayerBackdrop? = null,
    exportedMochiLayer: GraphicsLayer? = null,
    onDrawSurface: (DrawScope.(NavigationMaterial) -> Unit)? = null,
    foregroundBackdrop: Backdrop? = null,
    useMochi: Boolean = true,
    thick: Boolean = false,
    glassAlpha: Float = 1f,
    followAppGlassMaterial: Boolean = true,
    mochiTint: Color? = null,
    recordForeground: Boolean = true,
    clipContent: Boolean = true,
    parameters: NavigationMaterial = if (followAppGlassMaterial) globalMaterialParameters() else DefaultGlobalMaterialParameters,
    shadowMaterial: NavigationMaterial = parameters,
): Modifier {
    val surface: (DrawScope.() -> Unit)? = remember(onDrawSurface, parameters) {
        onDrawSurface?.let { draw -> { draw(parameters) } }
    }
    val materialHighlight = remember(highlight, parameters) {
        highlight?.let { draw ->
            { draw()?.let { it.copy(alpha = parameters.light(it.alpha)) } }
        }
    }
    if (followAppGlassMaterial && usesSoftGlass()) {
        return softGlassSurface(
            backdrop, shape(), thick = thick, alpha = glassAlpha, highlight = highlight != null,
            shadow = shadow, layerBlock = layerBlock, onDrawSurface = surface, navigationMaterial = parameters,
        )
    }
    if (useMochi && usesMochiGlass(followAppGlassMaterial)) {
        val glass = mochiGlassBackdrop(
            backdrop, shape(), thick = thick, alpha = glassAlpha, tint = mochiTint,
            shadow = shadow,
            layerBlock = layerBlock, onDrawSurface = surface,
            exportedBackdrop = exportedBackdrop, exportedLayer = exportedMochiLayer,
            foregroundBackdrop = foregroundBackdrop,
            recordForeground = recordForeground,
            clipContent = clipContent,
            parameters = parameters,
            shadowMaterial = shadowMaterial,
        )
        return if (materialHighlight == null) glass else glass.hdrGlassHighlight(shape) { materialHighlight()?.alpha ?: 0f }
    }
    val materialEffects = remember(effects, parameters) {
        { scope: BackdropEffectScope -> scope.effects(parameters) }
    }
    val materialShadow = remember(shadow, shadowMaterial) {
        shadow?.takeIf { shadowMaterial.shadowOpacity > 0 }?.let { draw ->
            { draw()?.withMaterialShadow(shadowMaterial) }
        }
    }
    val materialInnerShadow = remember(innerShadow, shadowMaterial) {
        innerShadow?.takeIf { shadowMaterial.shadowOpacity > 0 }?.let { draw ->
            { draw()?.withMaterialShadow(shadowMaterial) }
        }
    }
    val glass = drawBackdrop(
        backdrop = backdrop, shape = shape, effects = materialEffects, highlight = materialHighlight, shadow = materialShadow,
        innerShadow = materialInnerShadow, layerBlock = layerBlock, exportedBackdrop = exportedBackdrop,
        onDrawSurface = surface,
    )
    return if (materialHighlight == null) glass else glass.hdrGlassHighlight(shape) { materialHighlight()?.alpha ?: 0f }
}

/** Mochi 0.3.0 exposes its renderer through Box-based components. Its draw node also
 * accepts Aura's existing backdrop sources, so the same shader can render inside a modifier.
 */
@Composable
internal fun Modifier.mochiGlassBackdrop(
    backdrop: Backdrop,
    shape: Shape,
    thick: Boolean = false,
    alpha: Float = 1f,
    tint: Color? = null,
    dark: Boolean = MiuixTheme.colorScheme.surface.luminance() < .5f,
    shadow: (() -> Shadow?)? = null,
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    onDrawSurface: (DrawScope.() -> Unit)? = null,
    exportedBackdrop: LayerBackdrop? = null,
    exportedLayer: GraphicsLayer? = null,
    foregroundBackdrop: Backdrop? = null,
    recordForeground: Boolean = true,
    clipContent: Boolean = true,
    parameters: NavigationMaterial = globalMaterialParameters(),
    shadowMaterial: NavigationMaterial = parameters,
): Modifier {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val style = if (thick) MochiGlassStyle.Thick else MochiGlassStyle.Regular
    val customShadow = if (shadowMaterial.hasCustomShadowGeometry) {
        shadow?.invoke()?.withMaterialShadow(shadowMaterial)
    } else null
    val effectiveShadow = if (shadowMaterial.hasCustomShadowGeometry) 0f
        else (shadow?.invoke()?.alpha ?: 0f) * (shadowMaterial.shadowOpacity / 100f)
    val effectiveAlpha = alpha * (.55f + parameters.blur.coerceAtMost(100) * .0045f)
    val look = remember(thick, dark, tint, parameters.opacity) {
        LiquidLook(style, dark, tint?.withMaterialOpacity(parameters), adaptive = false)
    }
    val foreground = if (recordForeground) rememberGraphicsLayer() else null
    val foregroundCoordinates = if (foregroundBackdrop != null) {
        remember { mutableStateOf<LayoutCoordinates?>(null, neverEqualPolicy()) }
    } else null
    // The V27 renderer owns its lens. Sample a blurred recording when the app blur is customized.
    val extraBlurPercent = (parameters.blur - 100).coerceAtLeast(0)
    val blurLayer = if (extraBlurPercent > 0) rememberGraphicsLayer() else null
    val hasLayerBlock = layerBlock != null
    val source = remember(backdrop, hasLayerBlock, blurLayer, extraBlurPercent) {
        if (!hasLayerBlock && blurLayer == null) backdrop
        else MochiWrappedBackdrop(backdrop, layerBlock, blurLayer, extraBlurPercent)
    }
    if (source is MochiWrappedBackdrop) {
        source.surfaceTransform = layerBlock
    }
    val frameProvider = remember(shape, density, direction, look, effectiveAlpha, effectiveShadow) {
        var lastSize = Size.Unspecified
        var lastScale = Float.NaN
        var cachedFrame: LiquidFrame? = null
        { size: Size, scale: Float ->
            val cached = cachedFrame
            if (cached != null && size == lastSize && scale == lastScale) {
                cached
            } else {
                val radius = shape.mochiCornerRadiusPx(size, direction, density)
                val halfWidth = size.width / scale / 2f
                val halfHeight = size.height / scale / 2f
                LiquidFrame(
                    look = look,
                    shapes = listOf(
                        LiquidShape(
                            cx = halfWidth, cy = halfHeight, hw = halfWidth, hh = halfHeight,
                            r = (radius / scale).coerceIn(0f, minOf(halfWidth, halfHeight)),
                            k = 0f, w0 = halfWidth * 2f, h0 = halfHeight * 2f,
                        ),
                    ),
                    press = null,
                    alpha = effectiveAlpha,
                    shadow = effectiveShadow,
                ).also {
                    lastSize = size
                    lastScale = scale
                    cachedFrame = it
                }
            }
        }
    }

    val capture = if (exportedBackdrop != null && exportedLayer != null) Modifier.layerBackdrop(exportedBackdrop) else Modifier
    return this
        .then(if (layerBlock == null) Modifier else Modifier.graphicsLayer(layerBlock))
        .then(capture)
        .then(if (customShadow == null) Modifier else Modifier.materialDropShadow(shape, customShadow))
        .then(if (foregroundCoordinates != null) {
            Modifier.onGloballyPositioned { foregroundCoordinates.value = it }
        } else Modifier)
        .drawWithCache {
            val outline = if (clipContent) shape.createOutline(size, layoutDirection, this) else null
            val isRectangle = outline is Outline.Rectangle
            val clipGlass = when (outline) {
                null, is Outline.Rectangle -> false
                is Outline.Rounded -> with(outline.roundRect) {
                    topLeftCornerRadius != topRightCornerRadius ||
                        topLeftCornerRadius != bottomLeftCornerRadius ||
                        topLeftCornerRadius != bottomRightCornerRadius
                }
                is Outline.Generic -> shape !is RoundedRectangularShape
            }
            val surfacePath = when (outline) {
                null, is Outline.Rectangle -> null
                is Outline.Rounded -> Path().apply { addRoundRect(outline.roundRect) }
                is Outline.Generic -> outline.path
            }
            val shadowInset = if (exportedLayer == null) 0 else {
                val recipe = liquidRecipe(style, dark, (size.minDimension / density.density).coerceAtLeast(1f))
                ceil(recipe.reach * density.density).toInt()
            }
            onDrawWithContent {
                val hasValidSize = size.width >= 1f && size.height >= 1f
                val drawForeground = foreground != null && hasValidSize
                val coordinates = foregroundCoordinates?.value
                val drawForegroundBackdrop = foregroundBackdrop != null && coordinates?.isAttached == true
                if (exportedLayer != null) {
                    // Rasterize the bar once for both the screen and the selector's backdrop.
                    // The extra space keeps Mochi's shadow outside the bar bounds.
                    val drawGlass: DrawScope.() -> Unit = {
                        if (clipGlass && surfacePath != null) clipPath(surfacePath) { this@onDrawWithContent.drawContent() }
                        else this@onDrawWithContent.drawContent()
                        if (onDrawSurface != null) {
                            if (surfacePath != null) clipPath(surfacePath) { onDrawSurface() }
                            else clipRect { onDrawSurface() }
                        }
                    }
                    exportedLayer.compositingStrategy = CompositingStrategy.Offscreen
                    exportedLayer.topLeft = IntOffset(-shadowInset, -shadowInset)
                    val layerSize = IntSize(
                        size.width.toInt() + 2 * shadowInset,
                        size.height.toInt() + 2 * shadowInset,
                    )
                    exportedLayer.record(size = layerSize) {
                        translate(shadowInset.toFloat(), shadowInset.toFloat()) {
                            this@onDrawWithContent.drawGlass()
                        }
                    }
                    drawLayer(exportedLayer)
                    if (drawForeground || drawForegroundBackdrop) {
                        if (surfacePath != null) {
                            clipPath(surfacePath) {
                                if (drawForeground) drawLayer(foreground!!)
                                if (drawForegroundBackdrop) {
                                    with(foregroundBackdrop!!) { drawBackdrop(this@onDrawWithContent, coordinates, layerBlock) }
                                }
                            }
                        } else {
                            clipRect {
                                if (drawForeground) drawLayer(foreground!!)
                                if (drawForegroundBackdrop) {
                                    with(foregroundBackdrop!!) { drawBackdrop(this@onDrawWithContent, coordinates, layerBlock) }
                                }
                            }
                        }
                    }
                } else {
                    // Mochi draws after drawContent. Its child records only the foreground.
                    if (clipGlass && surfacePath != null) clipPath(surfacePath) { this@onDrawWithContent.drawContent() }
                    else this@onDrawWithContent.drawContent()
                    if (onDrawSurface != null || drawForeground || drawForegroundBackdrop) {
                        val drawOverlay: DrawScope.() -> Unit = {
                            onDrawSurface?.invoke(this)
                            if (drawForeground) drawLayer(foreground!!)
                            if (drawForegroundBackdrop) {
                                with(foregroundBackdrop!!) { drawBackdrop(this@onDrawWithContent, coordinates, layerBlock) }
                            }
                        }
                        if (surfacePath != null) clipPath(surfacePath, block = drawOverlay)
                        else if (isRectangle) clipRect(block = drawOverlay)
                        else drawOverlay()
                    }
                }
            }
        }
        .liquidNode(source, source, frame = frameProvider, onAdapt = NoOpMochiAdapt)
        .then(
            if (foreground != null) {
                Modifier.drawWithContent {
                    if (size.width >= 1f && size.height >= 1f) foreground.record { this@drawWithContent.drawContent() }
                }
            } else {
                Modifier
            },
        )
}

@Composable
internal fun rememberKyantBackdropFromMiuix(backdrop: MiuixBackdrop): Backdrop = remember(backdrop) {
    object : Backdrop {
        override val isCoordinatesDependent: Boolean get() = backdrop.isCoordinatesDependent

        override fun DrawScope.drawBackdrop(
            density: Density,
            coordinates: LayoutCoordinates?,
            layerBlock: (GraphicsLayerScope.() -> Unit)?,
        ) {
            with(backdrop) { drawBackdrop(density, coordinates, layerBlock, downscaleFactor = 1f) }
        }
    }
}
