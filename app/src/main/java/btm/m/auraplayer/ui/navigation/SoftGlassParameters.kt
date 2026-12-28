// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.navigation

import btm.m.softglass.SoftGlassTuning
import btm.m.softglass.softGlassTuningParameters
import kotlin.math.roundToInt

/**
 * HyperChanger's 15 glass controls: refraction blur, then the fourteen MiGlass adjustments
 * in `softGlassParameters` order.
 *
 * The translucency slider keeps the existing piecewise mapping (0 = clearest, 50 = the stock
 * token, 100 = most veiled). Only the eight controls that change veiling move with it, and each
 * default sits on the segment from its clear end to its opaque end so the thumb position is the
 * inverse of that shared slider. Saturation, refractive index, sampled saturation, edge, feather,
 * reflection offset, and highlight stay put.
 */
internal data class SoftGlassControl(
    val key: String,
    val titleKey: String,
    val fallback: String,
    val clear: Int? = null,
    val opaque: Int? = null,
) {
    val drivesTranslucency: Boolean get() = clear != null && opaque != null

    val defaultValue: Int
        get() = when (key) {
            "refraction_blur" -> 100
            "darker" -> -100
            else -> 0
        }

    fun range(): IntRange = when (key) {
        "refraction_blur" -> 0..200
        else -> softGlassTuningParameters.first { it.key == key }.adjustmentRange
    }
}

internal val softGlassControls = listOf(
    SoftGlassControl("refraction_blur", "soft_glass_blur", "玻璃模糊", clear = 0, opaque = 200),
    SoftGlassControl("luminance", "soft_glass_luminance", "明度混合强度", clear = -100, opaque = 200),
    SoftGlassControl("saturation", "soft_glass_saturation", "材质饱和度"),
    SoftGlassControl("brightness", "soft_glass_brightness", "混合亮度", clear = 200, opaque = -100),
    SoftGlassControl("alpha", "soft_glass_alpha", "内层不透明度", clear = -100, opaque = 200),
    SoftGlassControl("refraction", "soft_glass_refraction", "折射率"),
    SoftGlassControl("thickness", "soft_glass_thickness", "光学厚度", clear = -100, opaque = 200),
    SoftGlassControl("background_saturation", "soft_glass_background_saturation", "采样背景饱和度"),
    SoftGlassControl("background_brightness", "soft_glass_background_brightness", "采样背景亮度", clear = 200, opaque = -100),
    SoftGlassControl("burn", "soft_glass_burn", "背景烧灼强度", clear = -100, opaque = 200),
    SoftGlassControl("edge", "soft_glass_edge", "边缘宽度"),
    SoftGlassControl("edge_feather", "soft_glass_edge_feather", "边缘羽化"),
    SoftGlassControl("reflection_offset", "soft_glass_reflection_offset", "反射偏移"),
    SoftGlassControl("light", "soft_glass_light", "高光强度"),
    SoftGlassControl("darker", "soft_glass_darker", "压暗强度", clear = -100, opaque = 200),
)

internal fun NavigationMaterial.softGlassValue(key: String): Int = when (key) {
    "refraction_blur" -> softGlassBlur
    "luminance" -> softGlassLuminance
    "saturation" -> softGlassSaturation
    "brightness" -> softGlassBrightness
    "alpha" -> softGlassAlpha
    "refraction" -> softGlassRefraction
    "thickness" -> softGlassThickness
    "background_saturation" -> softGlassBackgroundSaturation
    "background_brightness" -> softGlassBackgroundBrightness
    "burn" -> softGlassBurn
    "edge" -> softGlassEdge
    "edge_feather" -> softGlassEdgeFeather
    "reflection_offset" -> softGlassReflectionOffset
    "light" -> softGlassLight
    "darker" -> softGlassDarker
    else -> 0
}

internal fun NavigationMaterial.assignSoftGlassValue(key: String, value: Int): NavigationMaterial {
    val control = softGlassControls.first { it.key == key }
    val coerced = value.coerceIn(control.range().first, control.range().last)
    return when (key) {
        "refraction_blur" -> copy(softGlassBlur = coerced)
        "luminance" -> copy(softGlassLuminance = coerced)
        "saturation" -> copy(softGlassSaturation = coerced)
        "brightness" -> copy(softGlassBrightness = coerced)
        "alpha" -> copy(softGlassAlpha = coerced)
        "refraction" -> copy(softGlassRefraction = coerced)
        "thickness" -> copy(softGlassThickness = coerced)
        "background_saturation" -> copy(softGlassBackgroundSaturation = coerced)
        "background_brightness" -> copy(softGlassBackgroundBrightness = coerced)
        "burn" -> copy(softGlassBurn = coerced)
        "edge" -> copy(softGlassEdge = coerced)
        "edge_feather" -> copy(softGlassEdgeFeather = coerced)
        "reflection_offset" -> copy(softGlassReflectionOffset = coerced)
        "light" -> copy(softGlassLight = coerced)
        "darker" -> copy(softGlassDarker = coerced)
        else -> this
    }
}

internal fun NavigationMaterial.withSoftGlassValue(key: String, value: Int): NavigationMaterial {
    val updated = assignSoftGlassValue(key, value)
    // Keep the older blur/opacity readers (page blur, sidebar, sheet motion) on the same slider.
    return when (key) {
        "refraction_blur" -> updated.copy(blur = updated.softGlassLegacyBlur())
        "alpha" -> updated.copy(opacity = updated.softGlassLegacyOpacity())
        else -> updated
    }
}

internal fun NavigationMaterial.withSoftGlassTranslucency(position: Int): NavigationMaterial {
    val progress = position.coerceIn(0, 100) / 50f
    var next = this
    for (control in softGlassControls) {
        val clear = control.clear ?: continue
        val opaque = control.opaque ?: continue
        val default = control.defaultValue
        val raw = if (progress <= 1f) clear + (default - clear) * progress
        else default + (opaque - default) * (progress - 1f)
        next = next.withSoftGlassValue(control.key, raw.roundToInt())
    }
    return next
}

internal fun NavigationMaterial.softGlassTranslucencyPosition(): Int {
    var density = 0.0
    var defaultDensity = 0.0
    var count = 0
    for (control in softGlassControls) {
        val clear = control.clear ?: continue
        val opaque = control.opaque ?: continue
        val span = (opaque - clear).toDouble()
        if (span == 0.0) continue
        density += (softGlassValue(control.key) - clear) / span
        defaultDensity += (control.defaultValue - clear) / span
        count++
    }
    if (count == 0) return 50
    density /= count
    defaultDensity /= count
    val position = if (density <= defaultDensity) {
        if (defaultDensity == 0.0) 0.0 else 50.0 * density / defaultDensity
    } else {
        val remaining = 1.0 - defaultDensity
        if (remaining == 0.0) 100.0 else 50.0 + 50.0 * (density - defaultDensity) / remaining
    }
    return position.roundToInt().coerceIn(0, 100)
}

/** Map a saved blur/opacity translucency position onto the eight linked SoftGlass controls. */
internal fun NavigationMaterial.migrateLegacySoftGlass(): NavigationMaterial =
    withSoftGlassTranslucency(translucencyPosition(NavigationMaterial()))

internal fun NavigationMaterial.toSoftGlassTuning(): SoftGlassTuning = SoftGlassTuning(
    refractionBlur = softGlassBlur,
    adjustments = softGlassTuningParameters.associate { it.key to softGlassValue(it.key) },
).normalized()

/** 0..200 glass blur onto the 0..300 blur percent still read by non-shader surfaces. */
internal fun NavigationMaterial.softGlassLegacyBlur(): Int {
    val soft = softGlassBlur.coerceIn(0, 200)
    return if (soft <= 100) soft else 100 + (soft - 100) * 2
}

/** -100..200 inner-opacity adjustment onto the 0..250 opacity percent. */
internal fun NavigationMaterial.softGlassLegacyOpacity(): Int {
    val alpha = softGlassAlpha.coerceIn(-100, 200)
    return if (alpha <= 0) alpha + 100 else (100 + alpha * 150f / 200f).roundToInt()
}
