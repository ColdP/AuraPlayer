// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui

import android.content.pm.ActivityInfo
import android.graphics.Color as AndroidColor
import android.graphics.ColorSpace
import android.os.Build
import android.view.Window
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp

internal const val HDR_HIGHLIGHT_GAIN = 1.65f
internal val LocalHdrHighlights = compositionLocalOf { false }

@Composable
internal fun ProvideHdrHighlights(window: Window, requested: Boolean, content: @Composable () -> Unit) {
    val configuration = LocalConfiguration.current
    val display = LocalView.current.display
    val enabled = requested && Build.VERSION.SDK_INT >= 34 && configuration.isScreenWideColorGamut &&
        display?.isHdrSdrRatioAvailable == true
    SideEffect {
        val mode = if (enabled) ActivityInfo.COLOR_MODE_HDR else ActivityInfo.COLOR_MODE_DEFAULT
        if (Build.VERSION.SDK_INT >= 35) {
            val headroom = if (enabled) HDR_HIGHLIGHT_GAIN else 0f
            if (window.desiredHdrHeadroom != headroom) window.desiredHdrHeadroom = headroom
        }
        if (window.colorMode != mode) window.colorMode = mode
    }
    CompositionLocalProvider(LocalHdrHighlights provides enabled, content = content)
}

internal fun Color.hdrHighlight(enabled: Boolean, strength: Float = 1f): Color {
    if (!enabled) return this
    val linear = convert(ColorSpaces.LinearExtendedSrgb)
    val gain = 1f + (HDR_HIGHLIGHT_GAIN - 1f) * strength.coerceIn(0f, 1f)
    return linear.copy(red = linear.red * gain, green = linear.green * gain, blue = linear.blue * gain)
}

private val linearExtendedSrgb = ColorSpace.get(ColorSpace.Named.LINEAR_EXTENDED_SRGB)

internal fun Color.toHdrColorLong(strength: Float = 1f): Long {
    val linear = hdrHighlight(enabled = true, strength = strength)
    return AndroidColor.pack(linear.red, linear.green, linear.blue, linear.alpha, linearExtendedSrgb)
}

@Composable
internal fun Modifier.hdrGlassHighlight(shape: () -> Shape, strength: () -> Float): Modifier {
    if (!LocalHdrHighlights.current) return this
    return drawWithCache {
        val outline = shape().createOutline(size, layoutDirection, this)
        val light = Color.White.hdrHighlight(enabled = true)
        val brush = Brush.verticalGradient(
            0f to light,
            .16f to light.copy(alpha = .65f),
            .45f to light.copy(alpha = 0f),
        )
        val stroke = Stroke(.75.dp.toPx())
        onDrawWithContent {
            drawContent()
            val alpha = (strength() * 1.4f).coerceIn(0f, 1f)
            if (alpha > 0f) drawOutline(outline, brush, alpha = alpha, style = stroke)
        }
    }
}
