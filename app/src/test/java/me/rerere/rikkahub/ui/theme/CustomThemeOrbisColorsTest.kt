package me.rerere.rikkahub.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.orbis.theme.LocalThemeFile
import me.rerere.rikkahub.data.orbis.theme.parseLocalThemeFile
import me.rerere.rikkahub.ui.pages.orbis.OrbisPalette
import me.rerere.rikkahub.ui.pages.orbis.OrbisSeason
import me.rerere.rikkahub.ui.pages.orbis.orbisColorsFromColorScheme
import me.rerere.rikkahub.ui.pages.orbis.orbisSeasonColors
import me.rerere.rikkahub.ui.pages.orbis.resolveOrbisVisualColors
import me.rerere.rikkahub.ui.pages.setting.formatThemeHexCode
import me.rerere.rikkahub.ui.pages.setting.parseThemeColorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class CustomThemeOrbisColorsTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun activeCustomThemeSelectionMatchesCustomAndAiNativeThemesOnly() {
        val manual = CustomTheme(id = "user-sakura", name = "樱花粉", primaryColorArgb = 0xFFE87CA3L)
        val aiNative = CustomTheme(id = "orbis-ai-theme:demo", name = "松烟", primaryColorArgb = 0xFF3F8F85L)
        val list = listOf(manual, aiNative)

        assertEquals(manual, activeCustomThemeForAppearance(manual.id, list, orbis = true))
        assertEquals(aiNative, activeCustomThemeForAppearance(aiNative.id, list, orbis = true))
        assertNull(activeCustomThemeForAppearance("orbis", list, orbis = true))
        assertNull(activeCustomThemeForAppearance("deepseek", list, orbis = true))
        assertNull(activeCustomThemeForAppearance("orbis-spring", list, orbis = true))
        assertNull(activeCustomThemeForAppearance("missing-id", list, orbis = true))
    }

    @Test
    fun resolveOrbisVisualColorsAppliesCustomThemeInBothDayAndNightModes() {
        val sakura = CustomTheme(
            id = "sakura-custom",
            name = "樱粉自定义",
            primaryColorArgb = 0xFFE87CA3L,
            secondaryColorArgb = 0xFFB8934AL,
            tertiaryColorArgb = 0xFF3F8F85L,
        )

        listOf(false, true).forEach { dark ->
            val resolved = resolveOrbisVisualColors(
                darkTheme = dark,
                deepSeekStyle = false,
                customTheme = sakura,
            )
            val expectedScheme = sakura.generateColorScheme(dark)
            val expected = orbisColorsFromColorScheme(expectedScheme, dark)
            val defaultPalette = if (dark) OrbisPalette.Dark else OrbisPalette.Light

            assertEquals(expected, resolved)
            assertNotEquals("Night/day accent must not stay hardcoded Orbis default", defaultPalette.accent, resolved.accent)
            assertNotEquals("Night/day page must not stay hardcoded Orbis default", defaultPalette.page, resolved.page)
            assertNotEquals("Night/day panel must not stay hardcoded Orbis default", defaultPalette.panel, resolved.panel)
            assertNotEquals("Night/day dock must not stay hardcoded Orbis default", defaultPalette.dock, resolved.dock)
            assertTrue("Text on page must remain legible (contrast >= 4.5)", contrastRatio(resolved.ink, resolved.page) >= 4.5)
            assertTrue("Text on panel must remain legible (contrast >= 4.5)", contrastRatio(resolved.ink, resolved.panel) >= 4.5)
            assertTrue("Text on accent must remain legible (contrast >= 3.0)", contrastRatio(resolved.onAccent, resolved.accent) >= 3.0)
        }
    }

    @Test
    fun resolveOrbisVisualColorsKeepsBuiltInPresetsUnchangedWhenCustomThemeNull() {
        assertSame(OrbisPalette.Light, resolveOrbisVisualColors(darkTheme = false, deepSeekStyle = false, customTheme = null))
        assertSame(OrbisPalette.Dark, resolveOrbisVisualColors(darkTheme = true, deepSeekStyle = false, customTheme = null))
        assertSame(OrbisPalette.DeepSeekLight, resolveOrbisVisualColors(darkTheme = false, deepSeekStyle = true, customTheme = null))
        assertSame(OrbisPalette.DeepSeekDark, resolveOrbisVisualColors(darkTheme = true, deepSeekStyle = true, customTheme = null))
        assertEquals(
            orbisSeasonColors(OrbisSeason.SPRING, dark = true),
            resolveOrbisVisualColors(darkTheme = true, deepSeekStyle = false, season = OrbisSeason.SPRING, customTheme = null),
        )
    }

    @Test
    fun backgroundColorOverrideControlsPageAndPanelToneAcrossDayAndNight() {
        val base = CustomTheme(id = "base", name = "基线", primaryColorArgb = 0xFF7E64B8L)
        val neutralGray = base.copy(backgroundColorArgb = 0xFF808080L)
        val sageTint = base.copy(backgroundColorArgb = 0xFF5FA36BL)
        val warmAmber = base.copy(backgroundColorArgb = 0xFFD99A4EL)

        listOf(false, true).forEach { dark ->
            val neutralColors = orbisColorsFromColorScheme(neutralGray.generateColorScheme(dark), dark)
            val sageColors = orbisColorsFromColorScheme(sageTint.generateColorScheme(dark), dark)
            val amberColors = orbisColorsFromColorScheme(warmAmber.generateColorScheme(dark), dark)

            assertNotEquals(sageColors.page, amberColors.page)
            assertNotEquals(sageColors.panel, amberColors.panel)
            assertNotEquals(neutralColors.panel, sageColors.panel)

            // Neutral gray background removes chromatic blue-purple cast in both day and night modes.
            assertNeutralGray(neutralColors.page)
            assertNeutralGray(neutralColors.panel)

            listOf(neutralColors, sageColors, amberColors).forEach { c ->
                assertTrue("Page contrast must stay >= 4.5", contrastRatio(c.ink, c.page) >= 4.5)
                assertTrue("Panel contrast must stay >= 4.5", contrastRatio(c.ink, c.panel) >= 4.5)
                assertTrue("Dock contrast must stay >= 4.5", contrastRatio(c.onDock, c.dock) >= 4.5)
            }
        }
    }

    @Test
    fun customThemeJsonAndLocalImportSupportOptionalBackgroundColorBackwardCompatibly() {
        val legacyJson = """{"id":"legacy-1","name":"旧配色","primaryColorArgb":4293426339}"""
        val decodedLegacy = json.decodeFromString<CustomTheme>(legacyJson)
        assertNull(decodedLegacy.backgroundColorArgb)
        assertEquals(0xFFE87CA3L, decodedLegacy.primaryColorArgb)

        val withBackground = CustomTheme(
            id = "custom-bg-1",
            name = "海盐夜色",
            primaryColorArgb = 0xFF4A88B8L,
            secondaryColorArgb = 0xFF3F8F85L,
            backgroundColorArgb = 0xFF808080L,
        )
        val encoded = json.encodeToString(withBackground)
        assertEquals(withBackground, json.decodeFromString<CustomTheme>(encoded))

        val imported = parseLocalThemeFile(encoded.toByteArray())
        assertTrue(imported is LocalThemeFile.Palette)
        val importedTheme = (imported as LocalThemeFile.Palette).theme
        assertEquals("海盐夜色", importedTheme.name)
        assertEquals(0xFF808080L, importedTheme.backgroundColorArgb)

        val invalidJson = """{"name":"坏颜色","primaryColorArgb":4283074744,"backgroundColorArgb":-5}"""
        val failed = runCatching { parseLocalThemeFile(invalidJson.toByteArray()) }
        assertTrue(failed.isFailure)
    }

    @Test
    fun colorCodeParserSupportsHexAndHslFormats() {
        assertEquals(0xFFE87CA3.toInt(), parseThemeColorCode("#E87CA3"))
        assertEquals(0xFFE87CA3.toInt(), parseThemeColorCode("e87ca3"))
        assertEquals(0xFFFF00AA.toInt(), parseThemeColorCode("#f0a"))
        assertEquals(0xFF4A88B8.toInt(), parseThemeColorCode("#804A88B8"))
        assertEquals("#E87CA3", formatThemeHexCode(0xFFE87CA3.toInt()))

        val parsedHsl = parseThemeColorCode("hsl(0 100% 50%)")
        assertEquals(0xFFFF0000.toInt(), parsedHsl)
        val parsedHslComma = parseThemeColorCode("hsl(120, 100%, 50%)")
        assertEquals(0xFF00FF00.toInt(), parsedHslComma)

        assertNull(parseThemeColorCode(""))
        assertNull(parseThemeColorCode("#12345"))
        assertNull(parseThemeColorCode("not-a-color"))
    }

    private fun assertNeutralGray(color: Color) {
        val argb = color.toArgb()
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        assertTrue("Expected neutral gray, got #${formatThemeHexCode(argb)}", abs(r - g) <= 2 && abs(g - b) <= 2 && abs(r - b) <= 2)
    }

    private fun contrastRatio(a: Color, b: Color): Double {
        val l1 = a.luminance().toDouble()
        val l2 = b.luminance().toDouble()
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }
}
