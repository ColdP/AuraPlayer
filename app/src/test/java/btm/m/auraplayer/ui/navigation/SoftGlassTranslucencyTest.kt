// SPDX-License-Identifier: AGPL-3.0-or-later
package btm.m.auraplayer.ui.navigation

import org.junit.Assert.assertEquals
import org.junit.Test

class SoftGlassTranslucencyTest {
    @Test fun masterSliderRoundTripsAndLeavesUnlinkedParameters() {
        val styled = NavigationMaterial(softGlassSaturation = 40, softGlassLight = 25, softGlassEdge = 12, selectionOpacity = 169)
        for (position in listOf(0, 25, 50, 75, 100)) {
            val tuned = styled.withSoftGlassTranslucency(position)
            assertEquals(position, tuned.softGlassTranslucencyPosition())
            assertEquals(40, tuned.softGlassSaturation)
            assertEquals(25, tuned.softGlassLight)
            assertEquals(12, tuned.softGlassEdge)
            assertEquals(169, tuned.selectionOpacity)
        }
        val clear = styled.withSoftGlassTranslucency(0)
        assertEquals(0, clear.softGlassBlur)
        assertEquals(0, clear.blur)
        assertEquals(0, clear.opacity)
        assertEquals(-100, clear.softGlassAlpha)
        assertEquals(-100, clear.softGlassLuminance)
        assertEquals(-100, clear.softGlassThickness)
        assertEquals(-100, clear.softGlassBurn)
        assertEquals(-100, clear.softGlassDarker)
        assertEquals(200, clear.softGlassBrightness)
        assertEquals(200, clear.softGlassBackgroundBrightness)
        val stock = styled.withSoftGlassTranslucency(50)
        assertEquals(100, stock.softGlassBlur)
        assertEquals(100, stock.blur)
        assertEquals(100, stock.opacity)
        assertEquals(0, stock.softGlassAlpha)
        assertEquals(0, stock.softGlassBrightness)
        assertEquals(-100, stock.softGlassDarker)
        val dense = styled.withSoftGlassTranslucency(100)
        assertEquals(200, dense.softGlassBlur)
        assertEquals(300, dense.blur)
        assertEquals(250, dense.opacity)
        assertEquals(200, dense.softGlassAlpha)
        assertEquals(200, dense.softGlassDarker)
        assertEquals(-100, dense.softGlassBrightness)
        assertEquals(-100, dense.softGlassBackgroundBrightness)
    }

    @Test fun legacyBlurAndOpacityMigrateOntoTheSoftGlassSlider() {
        val clear = NavigationMaterialCodec.decode("""{"soft_glass":{"blur":0,"opacity":0,"selectionOpacity":169}}""")
            .getValue(NavigationStyle.SOFT_GLASS)
        assertEquals(0, clear.softGlassTranslucencyPosition())
        assertEquals(0, clear.softGlassBlur)
        assertEquals(-100, clear.softGlassAlpha)
        assertEquals(169, clear.selectionOpacity)

        val stock = NavigationMaterialCodec.decode("""{"soft_glass":{"blur":100,"opacity":100,"selectionOpacity":169}}""")
            .getValue(NavigationStyle.SOFT_GLASS)
        assertEquals(50, stock.softGlassTranslucencyPosition())
        assertEquals(100, stock.softGlassBlur)
        assertEquals(-100, stock.softGlassDarker)
        assertEquals(100, stock.blur)
        assertEquals(100, stock.opacity)

        val dense = NavigationMaterialCodec.decode("""{"soft_glass":{"blur":300,"opacity":250}}""")
            .getValue(NavigationStyle.SOFT_GLASS)
        assertEquals(100, dense.softGlassTranslucencyPosition())
        assertEquals(200, dense.softGlassBlur)
        assertEquals(200, dense.softGlassAlpha)
    }

    @Test fun savedSoftGlassRecipeOverridesLegacyBlur() {
        val decoded = NavigationMaterialCodec.decode(
            """{"soft_glass":{"blur":300,"opacity":250,"selectionOpacity":169,"softGlass":{"refraction_blur":40,"alpha":-20,"darker":-100}}}""",
        ).getValue(NavigationStyle.SOFT_GLASS)
        assertEquals(40, decoded.softGlassBlur)
        assertEquals(300, decoded.blur)
        assertEquals(-20, decoded.softGlassAlpha)
        assertEquals(250, decoded.opacity)
        assertEquals(-100, decoded.softGlassDarker)
        assertEquals(169, decoded.selectionOpacity)
    }

    @Test fun otherStylesDoNotAdoptTheSoftGlassSlider() {
        val decoded = NavigationMaterialCodec.decode("""{"harmony_os_floating":{"blur":25,"opacity":40}}""")
        val harmony = decoded.getValue(NavigationStyle.HARMONY_OS_FLOATING)
        assertEquals(25, harmony.blur)
        assertEquals(100, harmony.softGlassBlur)
        assertEquals(-100, harmony.softGlassDarker)
    }

    @Test fun fifteenControlsMatchTheHyperChangerOrder() {
        assertEquals(15, softGlassControls.size)
        assertEquals(
            listOf(
                "refraction_blur", "luminance", "saturation", "brightness", "alpha", "refraction", "thickness",
                "background_saturation", "background_brightness", "burn", "edge", "edge_feather",
                "reflection_offset", "light", "darker",
            ),
            softGlassControls.map { it.key },
        )
        assertEquals(-200..100, softGlassControls.first { it.key == "edge_feather" }.range())
        assertEquals(8, softGlassControls.count { it.drivesTranslucency })
    }
}
