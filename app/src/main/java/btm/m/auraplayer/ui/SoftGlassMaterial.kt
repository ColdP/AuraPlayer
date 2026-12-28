// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import com.kyant.shapes.RoundedRectangularShape
import btm.m.auraplayer.ui.navigation.NavigationMaterial
import btm.m.auraplayer.ui.navigation.toSoftGlassTuning
import btm.m.softglass.BloomStroke
import btm.m.softglass.BloomStrokeTokens
import btm.m.softglass.SoftGlassTokens
import btm.m.softglass.Backdrop as SoftBackdrop
import btm.m.softglass.softGlass
import btm.m.softglass.tuned
import com.kyant.backdrop.Backdrop
import com.kyant.backdrop.shadow.Shadow
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme
import btm.m.softglass.shadow.Shadow as GlassShadow

@Composable
internal fun Modifier.softGlassSurface(
    backdrop: Backdrop?,
    shape: Shape,
    fill: Color = MiuixTheme.colorScheme.surfaceContainer,
    thick: Boolean = false,
    alpha: Float = 1f,
    highlight: Boolean = true,
    shadow: (() -> Shadow?)? = { Shadow.Default },
    layerBlock: (GraphicsLayerScope.() -> Unit)? = null,
    onDrawSurface: (DrawScope.() -> Unit)? = null,
    dark: Boolean = MiuixTheme.colorScheme.surface.luminance() < .5f,
    navigationMaterial: NavigationMaterial = globalMaterialParameters(),
): Modifier {
    if (backdrop == null || !LocalAdvancedMaterialEnabled.current || !isRuntimeShaderSupported()) {
        val positioned = if (layerBlock == null) this else graphicsLayer(layerBlock)
        return positioned.background(fill.copy(alpha = alpha), shape)
    }
    val source = remember(backdrop) { KyantSoftGlassBackdrop(backdrop) }
    // SoftGlass only reads Compose corner shapes. Kyant capsules otherwise report a
    // zero radius, so the rim highlight is drawn square and then clipped.
    val layoutDirection = LocalLayoutDirection.current
    val glassShape = remember(shape, layoutDirection) { shape.measurableBySoftGlass(layoutDirection) }
    val tuned = navigationMaterial.toSoftGlassTuning()
    val base = if (dark) SoftGlassTokens.DarkFrosted else SoftGlassTokens.ControlCenterDefault
    val params = base.tuned(tuned).let { resolved ->
        if (alpha == 1f) resolved else resolved.copy(overallAlpha = resolved.overallAlpha * alpha.coerceIn(0f, 1f))
    }
    val lightScale = (1f + navigationMaterial.softGlassLight / 100f).coerceAtLeast(0f)
    val bloom: (() -> BloomStroke?)? = if (highlight && lightScale > 0f) {
        {
            when {
                dark && thick -> BloomStrokeTokens.GlassStrokeMiddleDark
                dark -> BloomStrokeTokens.GlassStrokeSmallDark
                thick -> BloomStrokeTokens.GlassStrokeMiddleLight
                else -> BloomStrokeTokens.GlassStrokeSmallLight
            }
        }
    } else {
        null
    }
    val glassShadow: (() -> GlassShadow?)? = shadow?.let { sourceShadow ->
        {
            sourceShadow()?.withMaterialShadow(navigationMaterial)?.toSoftGlassShadow()
        }
    }
    val veilAlpha = (if (thick) 0.08f else if (dark) 0.06f else 0.07f) *
        (1f + navigationMaterial.softGlassAlpha / 100f).coerceAtLeast(0f) *
        alpha.coerceIn(0f, 1f)
    val surface: DrawScope.() -> Unit = onDrawSurface ?: {
        if (veilAlpha > 0f) drawRect(fill.copy(alpha = veilAlpha.coerceAtMost(0.4f)))
    }
    val glass = this.softGlass(
        backdrop = source,
        shape = { glassShape },
        params = { params },
        bloomStroke = bloom,
        shadow = glassShadow ?: { null },
        layerBlock = layerBlock,
        onDrawSurface = surface,
    )
    return if (highlight && lightScale > 0f) {
        glass.hdrGlassHighlight({ glassShape }) { (lightScale.coerceAtMost(1f) * alpha).coerceIn(0f, 1f) }
    } else {
        glass
    }
}

private class KyantSoftGlassBackdrop(
    private val source: Backdrop,
) : SoftBackdrop {
    override val isCoordinatesDependent: Boolean get() = source.isCoordinatesDependent

    override fun DrawScope.drawBackdrop(
        density: Density,
        coordinates: LayoutCoordinates?,
        layerBlock: (GraphicsLayerScope.() -> Unit)?,
    ) {
        if (isCoordinatesDependent && coordinates?.isAttached != true) return
        with(source) { drawBackdrop(density, coordinates, layerBlock) }
    }
}

private fun Shape.measurableBySoftGlass(layoutDirection: LayoutDirection): Shape = when (this) {
    is CornerBasedShape -> this
    is RoundedRectangularShape -> RoundedCornerShape(
        topStart = KyantCornerSize(this, layoutDirection, KyantCorner.TopStart),
        topEnd = KyantCornerSize(this, layoutDirection, KyantCorner.TopEnd),
        bottomEnd = KyantCornerSize(this, layoutDirection, KyantCorner.BottomEnd),
        bottomStart = KyantCornerSize(this, layoutDirection, KyantCorner.BottomStart),
    )
    else -> this
}

private enum class KyantCorner { TopStart, TopEnd, BottomEnd, BottomStart }

private class KyantCornerSize(
    private val source: RoundedRectangularShape,
    private val layoutDirection: LayoutDirection,
    private val corner: KyantCorner,
) : CornerSize {
    override fun toPx(shapeSize: Size, density: Density): Float {
        val corners = source.corners(shapeSize, layoutDirection, density)
        val ltr = layoutDirection == LayoutDirection.Ltr
        val radius = when (corner) {
            KyantCorner.TopStart -> if (ltr) corners.topLeft else corners.topRight
            KyantCorner.TopEnd -> if (ltr) corners.topRight else corners.topLeft
            KyantCorner.BottomEnd -> if (ltr) corners.bottomRight else corners.bottomLeft
            KyantCorner.BottomStart -> if (ltr) corners.bottomLeft else corners.bottomRight
        }
        return radius.coerceIn(0f, shapeSize.minDimension * 0.5f)
    }
}

private fun Shadow.toSoftGlassShadow(): GlassShadow = GlassShadow(
    radius = radius,
    offset = offset,
    color = color,
    alpha = alpha,
    blendMode = blendMode,
)
