// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.data

import org.json.JSONObject
import kotlin.math.roundToInt

internal val SPLASH_DURATION_MS_RANGE = 400..5000
internal const val DEFAULT_SPLASH_DURATION_MS = 1200
internal val SPLASH_IMAGE_BLUR_DP_RANGE = 0..40
internal val SPLASH_IMAGE_SCRIM_PERCENT_RANGE = 0..80
internal const val DEFAULT_SPLASH_CUSTOM_COLOR = 0xFF6E92D8.toInt()

enum class SplashPreset(val key: String) {
    AURA_FLOW("aura_flow"),
    EDITORIAL_MINIMAL("editorial_minimal"),
    VINYL_STAGE("vinyl_stage"),
    COVER_AMBIENT("cover_ambient"),
    GLASS_PRISM("glass_prism"),
    POSTER_IMAGE("poster_image");

    companion object {
        fun fromKey(raw: String?): SplashPreset =
            entries.firstOrNull { it.key == raw } ?: AURA_FLOW
    }
}

enum class SplashThemeMode(val key: String) {
    FOLLOW_APP("follow_app"),
    LIGHT("light"),
    DARK("dark");

    companion object {
        fun fromKey(raw: String?): SplashThemeMode =
            entries.firstOrNull { it.key == raw } ?: FOLLOW_APP
    }
}

enum class SplashBackgroundMode(val key: String) {
    PRESET_DEFAULT("preset_default"),
    AURORA_FLOW("aurora_flow"),
    SOLID("solid"),
    GRADIENT("gradient"),
    TRACK_COVER("track_cover"),
    CUSTOM_IMAGE("custom_image");

    companion object {
        fun fromKey(raw: String?): SplashBackgroundMode =
            entries.firstOrNull { it.key == raw } ?: PRESET_DEFAULT
    }
}

enum class SplashAccentMode(val key: String) {
    THEME("theme"),
    COVER("cover"),
    CUSTOM("custom");

    companion object {
        fun fromKey(raw: String?): SplashAccentMode =
            entries.firstOrNull { it.key == raw } ?: THEME
    }
}

enum class SplashLayoutStyle(val key: String) {
    PRESET_DEFAULT("preset_default"),
    CENTERED("centered"),
    BOTTOM_ANCHORED("bottom_anchored"),
    EDITORIAL_LEFT("editorial_left");

    companion object {
        fun fromKey(raw: String?): SplashLayoutStyle =
            entries.firstOrNull { it.key == raw } ?: PRESET_DEFAULT
    }
}

enum class SplashExitTransition(val key: String) {
    FADE("fade"),
    SCALE_BLUR("scale_blur"),
    SLIDE_UP("slide_up"),
    ZOOM_OUT("zoom_out");

    companion object {
        fun fromKey(raw: String?): SplashExitTransition =
            entries.firstOrNull { it.key == raw } ?: SCALE_BLUR
    }
}

enum class SplashLivePhotoPlayMode(val key: String) {
    OFF("off"),
    ONCE("once"),
    REVERSE("reverse"),
    PING_PONG("ping_pong");

    companion object {
        fun fromKey(raw: String?): SplashLivePhotoPlayMode =
            entries.firstOrNull { it.key == raw } ?: ONCE
    }
}

data class SplashScreenConfig(
    val enabled: Boolean = true,
    val preset: SplashPreset = SplashPreset.AURA_FLOW,
    val durationMs: Int = DEFAULT_SPLASH_DURATION_MS,
    val exitTransition: SplashExitTransition = SplashExitTransition.SCALE_BLUR,
    val tapToSkip: Boolean = true,
    val showSkipHint: Boolean = false,
    val themeMode: SplashThemeMode = SplashThemeMode.FOLLOW_APP,
    val backgroundMode: SplashBackgroundMode = SplashBackgroundMode.PRESET_DEFAULT,
    val accentMode: SplashAccentMode = SplashAccentMode.THEME,
    val customAccentColor: Int = DEFAULT_SPLASH_CUSTOM_COLOR,
    val customImagePath: String = "",
    val livePhotoPlayMode: SplashLivePhotoPlayMode = SplashLivePhotoPlayMode.ONCE,
    val imageBlurDp: Int = 0,
    val imageScrimPercent: Int = 32,
    val layoutStyle: SplashLayoutStyle = SplashLayoutStyle.PRESET_DEFAULT,
    val showLogo: Boolean = true,
    val showTitle: Boolean = true,
    val customTitle: String = "",
    val showTagline: Boolean = true,
    val customTagline: String = "",
    val showVersion: Boolean = false,
    val showProgressBar: Boolean = false,
) {
    fun resolvedBackgroundMode(): SplashBackgroundMode = when (backgroundMode) {
        SplashBackgroundMode.PRESET_DEFAULT -> when (preset) {
            SplashPreset.AURA_FLOW -> SplashBackgroundMode.AURORA_FLOW
            SplashPreset.EDITORIAL_MINIMAL -> SplashBackgroundMode.SOLID
            SplashPreset.VINYL_STAGE -> SplashBackgroundMode.SOLID
            SplashPreset.COVER_AMBIENT -> SplashBackgroundMode.TRACK_COVER
            SplashPreset.GLASS_PRISM -> SplashBackgroundMode.GRADIENT
            SplashPreset.POSTER_IMAGE -> SplashBackgroundMode.CUSTOM_IMAGE
        }
        else -> backgroundMode
    }

    fun resolvedLayoutStyle(): SplashLayoutStyle = when (layoutStyle) {
        SplashLayoutStyle.PRESET_DEFAULT -> when (preset) {
            SplashPreset.AURA_FLOW -> SplashLayoutStyle.CENTERED
            SplashPreset.EDITORIAL_MINIMAL -> SplashLayoutStyle.EDITORIAL_LEFT
            SplashPreset.VINYL_STAGE -> SplashLayoutStyle.CENTERED
            SplashPreset.COVER_AMBIENT -> SplashLayoutStyle.CENTERED
            SplashPreset.GLASS_PRISM -> SplashLayoutStyle.CENTERED
            SplashPreset.POSTER_IMAGE -> SplashLayoutStyle.BOTTOM_ANCHORED
        }
        else -> layoutStyle
    }

    /**
     * Switches to a curated built-in preset while preserving the user's personal
     * timing, theme override, custom copy, custom image, and custom accent color.
     */
    fun applyPreset(target: SplashPreset): SplashScreenConfig = when (target) {
        SplashPreset.AURA_FLOW -> copy(
            preset = target,
            backgroundMode = SplashBackgroundMode.PRESET_DEFAULT,
            layoutStyle = SplashLayoutStyle.PRESET_DEFAULT,
            exitTransition = SplashExitTransition.SCALE_BLUR,
            showLogo = true,
            showTitle = true,
            showTagline = true,
            showVersion = false,
            showProgressBar = false,
        )
        SplashPreset.EDITORIAL_MINIMAL -> copy(
            preset = target,
            backgroundMode = SplashBackgroundMode.PRESET_DEFAULT,
            layoutStyle = SplashLayoutStyle.PRESET_DEFAULT,
            exitTransition = SplashExitTransition.FADE,
            showLogo = false,
            showTitle = true,
            showTagline = true,
            showVersion = true,
            showProgressBar = false,
        )
        SplashPreset.VINYL_STAGE -> copy(
            preset = target,
            backgroundMode = SplashBackgroundMode.PRESET_DEFAULT,
            layoutStyle = SplashLayoutStyle.PRESET_DEFAULT,
            exitTransition = SplashExitTransition.ZOOM_OUT,
            showLogo = true,
            showTitle = true,
            showTagline = true,
            showVersion = false,
            showProgressBar = false,
        )
        SplashPreset.COVER_AMBIENT -> copy(
            preset = target,
            backgroundMode = SplashBackgroundMode.PRESET_DEFAULT,
            layoutStyle = SplashLayoutStyle.PRESET_DEFAULT,
            exitTransition = SplashExitTransition.SCALE_BLUR,
            showLogo = true,
            showTitle = true,
            showTagline = true,
            showVersion = false,
            showProgressBar = false,
        )
        SplashPreset.GLASS_PRISM -> copy(
            preset = target,
            backgroundMode = SplashBackgroundMode.PRESET_DEFAULT,
            layoutStyle = SplashLayoutStyle.PRESET_DEFAULT,
            exitTransition = SplashExitTransition.SCALE_BLUR,
            showLogo = true,
            showTitle = true,
            showTagline = true,
            showVersion = false,
            showProgressBar = true,
        )
        SplashPreset.POSTER_IMAGE -> copy(
            preset = target,
            backgroundMode = SplashBackgroundMode.PRESET_DEFAULT,
            layoutStyle = SplashLayoutStyle.PRESET_DEFAULT,
            exitTransition = SplashExitTransition.SLIDE_UP,
            showLogo = true,
            showTitle = true,
            showTagline = true,
            showVersion = false,
            showProgressBar = false,
        )
    }.normalized()

    fun normalized(): SplashScreenConfig {
        val snappedDuration = ((durationMs.coerceIn(SPLASH_DURATION_MS_RANGE) / 100f).roundToInt() * 100)
            .coerceIn(SPLASH_DURATION_MS_RANGE)
        return copy(
            durationMs = snappedDuration,
            customAccentColor = customAccentColor or 0xFF000000.toInt(),
            imageBlurDp = imageBlurDp.coerceIn(SPLASH_IMAGE_BLUR_DP_RANGE),
            imageScrimPercent = imageScrimPercent.coerceIn(SPLASH_IMAGE_SCRIM_PERCENT_RANGE),
            customTitle = customTitle.take(40),
            customTagline = customTagline.take(64),
        )
    }

    companion object {
        fun decode(raw: String?): SplashScreenConfig {
            val json = raw?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?: return SplashScreenConfig()
            return SplashScreenConfig(
                enabled = json.optBoolean("enabled", true),
                preset = SplashPreset.fromKey(json.optString("preset")),
                durationMs = json.optInt("durationMs", DEFAULT_SPLASH_DURATION_MS),
                exitTransition = SplashExitTransition.fromKey(json.optString("exitTransition")),
                tapToSkip = json.optBoolean("tapToSkip", true),
                showSkipHint = json.optBoolean("showSkipHint", false),
                themeMode = SplashThemeMode.fromKey(json.optString("themeMode")),
                backgroundMode = SplashBackgroundMode.fromKey(json.optString("backgroundMode")),
                accentMode = SplashAccentMode.fromKey(json.optString("accentMode")),
                customAccentColor = json.optInt("customAccentColor", DEFAULT_SPLASH_CUSTOM_COLOR),
                customImagePath = json.optString("customImagePath", ""),
                livePhotoPlayMode = SplashLivePhotoPlayMode.fromKey(json.optString("livePhotoPlayMode")),
                imageBlurDp = json.optInt("imageBlurDp", 0),
                imageScrimPercent = json.optInt("imageScrimPercent", 32),
                layoutStyle = SplashLayoutStyle.fromKey(json.optString("layoutStyle")),
                showLogo = json.optBoolean("showLogo", true),
                showTitle = json.optBoolean("showTitle", true),
                customTitle = json.optString("customTitle", ""),
                showTagline = json.optBoolean("showTagline", true),
                customTagline = json.optString("customTagline", ""),
                showVersion = json.optBoolean("showVersion", false),
                showProgressBar = json.optBoolean("showProgressBar", false),
            ).normalized()
        }

        fun encode(config: SplashScreenConfig): String {
            val n = config.normalized()
            return JSONObject().apply {
                put("enabled", n.enabled)
                put("preset", n.preset.key)
                put("durationMs", n.durationMs)
                put("exitTransition", n.exitTransition.key)
                put("tapToSkip", n.tapToSkip)
                put("showSkipHint", n.showSkipHint)
                put("themeMode", n.themeMode.key)
                put("backgroundMode", n.backgroundMode.key)
                put("accentMode", n.accentMode.key)
                put("customAccentColor", n.customAccentColor)
                put("customImagePath", n.customImagePath)
                put("livePhotoPlayMode", n.livePhotoPlayMode.key)
                put("imageBlurDp", n.imageBlurDp)
                put("imageScrimPercent", n.imageScrimPercent)
                put("layoutStyle", n.layoutStyle.key)
                put("showLogo", n.showLogo)
                put("showTitle", n.showTitle)
                put("customTitle", n.customTitle)
                put("showTagline", n.showTagline)
                put("customTagline", n.customTagline)
                put("showVersion", n.showVersion)
                put("showProgressBar", n.showProgressBar)
            }.toString()
        }
    }
}
