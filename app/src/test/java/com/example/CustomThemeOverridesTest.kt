package com.example

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import com.example.ui.theme.CustomThemeOverrides
import com.example.ui.theme.ThemeColorSlot
import com.example.ui.theme.applyCustomThemeOverrides
import com.example.ui.theme.baseColorSchemeFor
import com.example.ui.theme.contrastingForeground
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomThemeOverridesTest {

    @Test
    fun serializeAndDeserialize_roundTripsLightAndDarkSlots() {
        val original = CustomThemeOverrides()
            .withColor(isDark = false, slot = ThemeColorSlot.PRIMARY, argb = 0x002B6CB0)
            .withColor(isDark = false, slot = ThemeColorSlot.POPUP_SURFACE, argb = 0xFFF4F6F9.toInt())
            .withColor(isDark = true, slot = ThemeColorSlot.BACKGROUND, argb = 0xFF0D1117.toInt())
            .withColor(isDark = true, slot = ThemeColorSlot.ERROR, argb = 0xFFFF8A80.toInt())

        val serialized = original.serialize()
        val restored = CustomThemeOverrides.deserialize(serialized)

        assertEquals(0xFF2B6CB0.toInt(), restored.light[ThemeColorSlot.PRIMARY])
        assertEquals(0xFFF4F6F9.toInt(), restored.light[ThemeColorSlot.POPUP_SURFACE])
        assertEquals(0xFF0D1117.toInt(), restored.dark[ThemeColorSlot.BACKGROUND])
        assertEquals(0xFFFF8A80.toInt(), restored.dark[ThemeColorSlot.ERROR])
        assertTrue(restored.hasOverrides(isDark = false))
        assertTrue(restored.hasOverrides(isDark = true))
    }

    @Test
    fun deserialize_ignoresMalformedAndUnknownEntries() {
        val raw = "light.unknown=#112233;invalid;dark.primary=nothex;sepia.surface=#FFFFFF;dark.outline=#6B6256;"
        val parsed = CustomThemeOverrides.deserialize(raw)

        assertTrue(parsed.light.isEmpty())
        assertEquals(1, parsed.dark.size)
        assertEquals(0xFF6B6256.toInt(), parsed.dark[ThemeColorSlot.OUTLINE])
    }

    @Test
    fun parseHexColor_handlesPrefixWhitespaceCaseAndRejectsInvalid() {
        assertEquals(0xFF1A2B3C.toInt(), CustomThemeOverrides.parseHexColor(" #1a2b3c "))
        assertEquals(0xFFABCDEF.toInt(), CustomThemeOverrides.parseHexColor("abcdef"))
        assertNull(CustomThemeOverrides.parseHexColor("#123"))
        assertNull(CustomThemeOverrides.parseHexColor("#12345678"))
        assertNull(CustomThemeOverrides.parseHexColor("#GGGGGG"))
        assertNull(CustomThemeOverrides.parseHexColor(""))
    }

    @Test
    fun withColorAndResetTheme_isolateLightAndDark() {
        var overrides = CustomThemeOverrides()
            .withColor(isDark = false, slot = ThemeColorSlot.SURFACE, argb = 0xFFE6ECF2.toInt())
            .withColor(isDark = true, slot = ThemeColorSlot.SURFACE, argb = 0xFF161B22.toInt())

        overrides = overrides.withColor(isDark = false, slot = ThemeColorSlot.SURFACE, argb = null)
        assertFalse(overrides.hasOverrides(isDark = false))
        assertTrue(overrides.hasOverrides(isDark = true))

        overrides = overrides.resetTheme(isDark = true)
        assertFalse(overrides.hasOverrides(isDark = true))
        assertEquals("", overrides.serialize())
    }

    @Test
    fun applyCustomThemeOverrides_updatesPopupSurfaceAndComputesReadableForegrounds() {
        val baseDark = baseColorSchemeFor(isDark = true)
        val brightPrimary = Color(0xFFF5F5DC).toArgb()
        val popupColor = Color(0xFF223344).toArgb()
        val updated = applyCustomThemeOverrides(
            base = baseDark,
            overrides = mapOf(
                ThemeColorSlot.PRIMARY to brightPrimary,
                ThemeColorSlot.POPUP_SURFACE to popupColor
            ),
            isDark = true
        )

        assertEquals(brightPrimary, updated.primary.toArgb())
        assertEquals(popupColor, updated.surfaceContainerHighest.toArgb())
        assertTrue(
            "Bright primary should get dark onPrimary foreground",
            updated.onPrimary.luminance() < 0.2f
        )

        val lightOnDark = contrastingForeground(Color(0xFF101010))
        val darkOnLight = contrastingForeground(Color(0xFFFAFAFA))
        assertNotNull(lightOnDark)
        assertTrue(lightOnDark.luminance() > 0.7f)
        assertTrue(darkOnLight.luminance() < 0.2f)
    }
}
