package btm.m.auraplayer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SplashScreenSettingsTest {
    @Test
    fun normalizesBoundsAndSnapsDurationTo100Ms() {
        val raw = SplashScreenConfig(
            durationMs = 1360,
            imageBlurDp = 99,
            imageScrimPercent = -12,
            customAccentColor = 0x00112233,
            customTitle = "A".repeat(80),
            customTagline = "B".repeat(120),
        ).normalized()

        assertEquals(1400, raw.durationMs)
        assertEquals(SPLASH_IMAGE_BLUR_DP_RANGE.last, raw.imageBlurDp)
        assertEquals(SPLASH_IMAGE_SCRIM_PERCENT_RANGE.first, raw.imageScrimPercent)
        assertEquals(0xFF112233.toInt(), raw.customAccentColor)
        assertEquals(40, raw.customTitle.length)
        assertEquals(64, raw.customTagline.length)
    }

    @Test
    fun applyingPresetPreservesPersonalCopyDurationAndImage() {
        val initial = SplashScreenConfig(
            enabled = true,
            durationMs = 2400,
            customTitle = "My Aura",
            customTagline = "Night Session",
            customImagePath = "file:///tmp/poster.jpg",
            customAccentColor = 0xFF3480FC.toInt(),
        )

        val editorial = initial.applyPreset(SplashPreset.EDITORIAL_MINIMAL)
        assertEquals(SplashPreset.EDITORIAL_MINIMAL, editorial.preset)
        assertEquals(SplashBackgroundMode.SOLID, editorial.resolvedBackgroundMode())
        assertEquals(SplashLayoutStyle.EDITORIAL_LEFT, editorial.resolvedLayoutStyle())
        assertFalse(editorial.showLogo)
        assertTrue(editorial.showVersion)
        assertEquals(2400, editorial.durationMs)
        assertEquals("My Aura", editorial.customTitle)
        assertEquals("Night Session", editorial.customTagline)
        assertEquals("file:///tmp/poster.jpg", editorial.customImagePath)
        assertEquals(0xFF3480FC.toInt(), editorial.customAccentColor)
    }

    @Test
    fun jsonRoundTripPreservesAllFields() {
        val original = SplashScreenConfig(
            enabled = false,
            preset = SplashPreset.VINYL_STAGE,
            durationMs = 2800,
            exitTransition = SplashExitTransition.SLIDE_UP,
            tapToSkip = false,
            showSkipHint = true,
            themeMode = SplashThemeMode.DARK,
            backgroundMode = SplashBackgroundMode.CUSTOM_IMAGE,
            accentMode = SplashAccentMode.CUSTOM,
            customAccentColor = 0xFFAD6E85.toInt(),
            customImagePath = "file:///splash/bg.jpg",
            livePhotoPlayMode = SplashLivePhotoPlayMode.PING_PONG,
            imageBlurDp = 12,
            imageScrimPercent = 45,
            layoutStyle = SplashLayoutStyle.BOTTOM_ANCHORED,
            showLogo = true,
            showTitle = false,
            customTitle = "Studio",
            showTagline = true,
            customTagline = "Spin the wax",
            showVersion = true,
            showProgressBar = true,
        )

        val encoded = SplashScreenConfig.encode(original)
        val decoded = SplashScreenConfig.decode(encoded)
        assertEquals(original.normalized(), decoded)
    }
}
