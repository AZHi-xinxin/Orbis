package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.data.orbis.theme.*
import org.junit.Assert.*
import org.junit.Test

class ThemePreviewSamplesTest {
    @Test fun normalPreviewRetainsItsExistingSyntheticProse() {
        assertEquals("风和星光都在这里。", themePreviewAssistantText(ThemePackage(name = "普通")))
    }

    @Test fun previewEnumeratesAuthoredTextStylesButNeverCopiesSceneGlyphsIntoProse() {
        val body = themeExpressionExample().let { it.copy(expression = it.expression!!.copy(
            scene = listOf(ThemeSceneLayer(id = "scene", text = "SCENE_ONLY_MARKER")))) }
        val sample = themePreviewAssistantText(body)
        body.expression!!.textStyles.keys.forEach { assertTrue(sample.contains("[fx=$it]")) }
        assertTrue(sample.contains("风经过窗边")); assertFalse(sample.contains("SCENE_ONLY_MARKER"))
        assertEquals(sample, themePreviewAssistantText(body))
    }

    @Test fun shareableSyntheticFixtureValidatesNewSizesOpacityNoiseAndBothPlanes() {
        val raw = checkNotNull(javaClass.getResourceAsStream("/orbis-theme-expressive-preview.json"))
            .bufferedReader().use { it.readText() }
        val body = themeJson.decodeFromString<ThemePackage>(raw)
        body.validate()
        assertTrue(body.expression!!.textStyle!!.scale > 1.4f)
        assertTrue(body.expression!!.glowStrength > .65f)
        assertTrue(body.expression!!.textStyles.values.any { it.opacity < 1f })
        assertEquals(setOf("back", "front"), body.expression!!.scene.map { it.plane }.toSet())
        assertTrue(body.expression!!.scene.any { it.noise != null })
        assertTrue(body.hasMotion())
        assertTrue(body.assets.isEmpty())
    }
}
