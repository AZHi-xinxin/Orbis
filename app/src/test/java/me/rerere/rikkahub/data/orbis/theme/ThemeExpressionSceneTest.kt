package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ThemeExpressionSceneTest {
    private fun withStore(block: (ThemeRepository, File) -> Unit) {
        val root = Files.createTempDirectory("expression-scene-test").toFile()
        try { block(ThemeRepository(root.resolve("files/orbis-themes/owner")), root) }
        finally { root.deleteRecursively() }
    }
    private fun rejected(block: () -> Unit) = assertThrows(IllegalArgumentException::class.java) { block() }

    @Test fun oldPackagesKeepLegacyTypographyAndLatestLoopDefaults() {
        val original = parseTheme("""{"name":"old","expression":{"textGlow":"#345678","breathe":true}}""")
        val expression = original.expression!!
        assertEquals(ThemeExpressionPlayback(), expression.playback)
        assertEquals("latest", expression.playback.target); assertEquals("loop", expression.playback.mode)
        assertEquals(6000, expression.playback.durationMs); assertFalse(expression.playback.restartOnEnter)
        assertTrue(expression.textStyles.isEmpty()); assertTrue(expression.scene.isEmpty())
        assertNull(expression.textStyle); assertNull(expression.textVariation)
        assertEquals(ThemeTypography(), original.typography)
    }

    @Test fun namedStylesAreAuthoredKeysWithNoBuiltInEmotionTaxonomy() {
        val theme = parseTheme("""{"name":"authored","expression":{"textStyles":{"my_quiet":{"scale":0.4,"opacity":0.25},"my-flare":{"scale":5.5,"color":"#CC1133","glow":"#FF8844","glowStrength":0.9,"shake":0.2}},"textStyle":{"color":"#654321"}}}""")
        assertEquals(setOf("my_quiet", "my-flare"), theme.expression!!.textStyles.keys)
        assertEquals(.4f, theme.expression!!.textStyles.getValue("my_quiet").scale, 0f)
        assertEquals("#654321", theme.expression!!.textStyle!!.color)
        assertEquals(ThemeTypography(), theme.typography)
        for (key in listOf("", "UPPER", "1first", "with space", "a".repeat(33), "../path"))
            rejected { ThemeExpression(textStyles = mapOf(key to ThemeExpressiveTextStyle())).validate() }
        ThemeExpression(textStyles = (0..23).associate { "s$it" to ThemeExpressiveTextStyle() }).validate()
        rejected { ThemeExpression(textStyles = (0..24).associate { "s$it" to ThemeExpressiveTextStyle() }).validate() }
    }

    @Test fun expressiveTextBoundsAllowStrongAndFaintStylesButRejectNonfiniteAndOutOfBounds() {
        ThemeExpressiveTextStyle(.25f, 0f, blur = 0f, glowStrength = 0f, shake = 0f).validate()
        ThemeExpressiveTextStyle(6f, 1f, color = "#FFFFFF", blur = 16f, glow = "#000000", glowStrength = 1f, shake = .3f).validate()
        val bad = listOf(ThemeExpressiveTextStyle(scale = .249f), ThemeExpressiveTextStyle(scale = 6.01f),
            ThemeExpressiveTextStyle(opacity = -.01f), ThemeExpressiveTextStyle(opacity = 1.01f),
            ThemeExpressiveTextStyle(blur = 16.01f), ThemeExpressiveTextStyle(shake = .301f),
            ThemeExpressiveTextStyle(glowStrength = 1.01f), ThemeExpressiveTextStyle(color = "red"),
            ThemeExpressiveTextStyle(glow = "#12345678"), ThemeExpressiveTextStyle(scale = Float.NaN),
            ThemeExpressiveTextStyle(opacity = Float.NaN), ThemeExpressiveTextStyle(blur = Float.POSITIVE_INFINITY),
            ThemeExpressiveTextStyle(glowStrength = Float.NaN), ThemeExpressiveTextStyle(shake = Float.NaN))
        bad.forEach { rejected { it.validate() } }
    }

    @Test fun originalGlowStrengthNowSupportsFullIntensityWithoutChangingDefaults() {
        assertEquals(.35f, ThemeExpression().glowStrength, 0f)
        ThemeExpression(glowStrength = 1f).validate()
        rejected { ThemeExpression(glowStrength = 1.01f).validate() }
        rejected { ThemeExpression(glowStrength = Float.NaN).validate() }
    }

    @Test fun variationSupportsStaticAndLowFrequencySeededCharacterOrWordPlans() {
        ThemeTextVariation().validate()
        ThemeTextVariation("word", .25f, 6f, Int.MIN_VALUE, 120).validate()
        ThemeTextVariation("character", 1f, 1f, Int.MAX_VALUE, 60000).validate()
        listOf(ThemeTextVariation(unit = "paragraph"), ThemeTextVariation(minScale = 2f, maxScale = 1f),
            ThemeTextVariation(minScale = .2f), ThemeTextVariation(maxScale = 7f),
            ThemeTextVariation(minScale = Float.NaN), ThemeTextVariation(maxScale = Float.POSITIVE_INFINITY),
            ThemeTextVariation(refreshMs = -1), ThemeTextVariation(refreshMs = 119),
            ThemeTextVariation(refreshMs = 60001)).forEach { rejected { it.validate() } }
    }

    @Test fun sceneTextAndNoiseAreExclusiveAndLayersHaveStableUniqueIds() {
        ThemeSceneLayer("text", text = "front\nline", scope = "message", plane = "front").validate()
        ThemeSceneLayer("noise", noise = ThemeNoiseText()).validate()
        rejected { ThemeSceneLayer("missing").validate() }
        rejected { ThemeSceneLayer("both", text = "x", noise = ThemeNoiseText()).validate() }
        rejected { ThemeSceneLayer("empty", text = "").validate() }
        rejected { ThemeSceneLayer("../bad", text = "x").validate() }
        rejected { ThemeExpression(scene = List(2) { ThemeSceneLayer("same", text = "x") }).validate() }
        ThemeExpression(scene = List(24) { ThemeSceneLayer("s$it", text = "x") }).validate()
        rejected { ThemeExpression(scene = List(25) { ThemeSceneLayer("s$it", text = "x") }).validate() }
    }

    @Test fun scenePlacementCanLeaveBoundsButAlwaysHasBoundedSizeAndVisualParameters() {
        ThemeSceneLayer("min", text = "x", x = -50f, y = -50f, width = 1f, fontSize = 8f,
            opacity = 0f, rotation = -720f).validate()
        ThemeSceneLayer("max", text = "x", x = 150f, y = 150f, width = 200f, fontSize = 320f,
            opacity = 1f, rotation = 720f, blur = 16f).validate()
        val base = ThemeSceneLayer("layer", text = "x")
        listOf(base.copy(x = -50.1f), base.copy(y = 150.1f), base.copy(width = 0f), base.copy(width = 201f),
            base.copy(fontSize = 7f), base.copy(fontSize = 321f), base.copy(opacity = 1.1f),
            base.copy(rotation = 721f), base.copy(blur = 17f), base.copy(x = Float.NaN),
            base.copy(y = Float.NaN), base.copy(width = Float.NaN), base.copy(fontSize = Float.NaN),
            base.copy(opacity = Float.NaN), base.copy(rotation = Float.NaN), base.copy(blur = Float.NaN),
            base.copy(scope = "system"), base.copy(plane = "above_input"), base.copy(color = "blue"))
            .forEach { rejected { it.validate() } }
    }

    @Test fun textAndNoiseAreSizeBoundedAndNoiseCanBeStatic() {
        ThemeSceneLayer("text", text = "字".repeat(256)).validate()
        rejected { ThemeSceneLayer("text", text = "字".repeat(257)).validate() }
        ThemeNoiseText(alphabet = "abc", length = 96, seed = Int.MIN_VALUE, refreshMs = 0).validate()
        ThemeNoiseText(alphabet = "a".repeat(128), length = 1, refreshMs = 60000).validate()
        listOf(ThemeNoiseText(alphabet = ""), ThemeNoiseText(alphabet = "a\n"), ThemeNoiseText(alphabet = "a".repeat(129)),
            ThemeNoiseText(length = 0), ThemeNoiseText(length = 97), ThemeNoiseText(refreshMs = 119),
            ThemeNoiseText(refreshMs = 60001)).forEach { rejected { it.validate() } }
    }

    @Test fun sceneMotionUsesExistingValidatedKeyframes() {
        val motion = ThemeMotion(durationMs = 2000, frames = listOf(ThemeKeyframe(0f, x = -50f), ThemeKeyframe(1f, x = 50f)))
        ThemeSceneLayer("moving", text = "signal", motion = motion).validate()
        rejected { ThemeSceneLayer("moving", text = "signal", motion = motion.copy(durationMs = 999)).validate() }
        rejected { ThemeSceneLayer("moving", text = "signal", motion = motion.copy(frames = listOf(ThemeKeyframe(.5f)))).validate() }
    }

    @Test fun playbackCanTargetVisibleMessagesAndRunOnceOrLoopWithinBoundedDuration() {
        ThemeExpressionPlayback().validate()
        ThemeExpressionPlayback("visible", "once", 1000, true).validate()
        ThemeExpressionPlayback("latest", "loop", 60000, false).validate()
        listOf(ThemeExpressionPlayback(target = "all_history"), ThemeExpressionPlayback(mode = "script"),
            ThemeExpressionPlayback(durationMs = 999), ThemeExpressionPlayback(durationMs = 60001))
            .forEach { rejected { it.validate() } }
    }

    @Test fun motionDiscoveryCoversAllNewAnimatedSourcesAndHonorsMasterSwitch() {
        val motion = ThemeMotion(frames = listOf(ThemeKeyframe(0f), ThemeKeyframe(1f, x = 20f)))
        val animated = listOf(ThemeExpression(textStyle = ThemeExpressiveTextStyle(shake = .1f)),
            ThemeExpression(textStyles = mapOf("authored" to ThemeExpressiveTextStyle(shake = .1f))),
            ThemeExpression(textVariation = ThemeTextVariation(refreshMs = 120)),
            ThemeExpression(scene = listOf(ThemeSceneLayer("noise", noise = ThemeNoiseText()))),
            ThemeExpression(scene = listOf(ThemeSceneLayer("moving", text = "x", motion = motion))))
        animated.forEach { expression ->
            assertTrue(expression.hasMotion()); assertFalse(expression.copy(animate = false).hasMotion())
            assertTrue(ThemePackage(name = "animated", expression = expression).hasMotion())
        }
        val static = ThemeExpression(textStyle = ThemeExpressiveTextStyle(scale = 4f, opacity = .3f, blur = 6f),
            textVariation = ThemeTextVariation(),
            scene = listOf(ThemeSceneLayer("noise", noise = ThemeNoiseText(refreshMs = 0))))
        assertFalse(static.hasMotion())
    }

    @Test fun sceneCannotRequestScriptsRemoteSourcesAssetsOrClickHandlers() {
        for (field in listOf("script", "url", "asset", "onClick", "html")) {
            rejected { parseTheme("""{"name":"invalid","expression":{"scene":[{"id":"text","text":"x","$field":"payload"}]}}""") }
        }
        // Text is literal drawing data, even when it resembles code. No executable field exists.
        val literal = ThemePackage(name = "literal", expression = ThemeExpression(
            scene = listOf(ThemeSceneLayer("literal", text = "<script>literal</script>"))))
        assertEquals(literal, parseTheme(themeJson.encodeToString(literal)))
    }

    @Test fun guideExposesFeatureVersionValidExampleAndAuthorDefinedFxUsageWithoutMutatingStore() = withStore { store, _ ->
        val before = store.snapshot()
        val guide = executeThemeTool(store, buildJsonObject { put("action", "guide") })
        assertEquals(2, guide.getValue("expression_capabilities").jsonObject.getValue("version").jsonPrimitive.int)
        val example = parseTheme(guide.getValue("expression_example").toString())
        assertTrue(example.expression!!.textStyles.isNotEmpty())
        assertTrue(guide.getValue("expression_example_usage").jsonPrimitive.content.contains("[fx=quiet_custom]"))
        assertEquals(before, store.snapshot())
        val list = executeThemeTool(store, buildJsonObject { put("action", "list") })
        assertEquals(2, list.getValue("expression_capability_version").jsonPrimitive.int)
    }

    @Test fun strongExpressionRoundTripsPublishPatchAndBackupWithoutGrantingMoodPermission() = withStore { store, root ->
        val theme = themeExpressionExample()
        val draft = store.write(themeJson.encodeToString(theme))
        val published = store.publish(draft.id, draft.revision)
        val ref = ThemeRef(published.id, published.revision)
        assertEquals(theme.expression, store.snapshot().resolve(ref)!!.expression)
        assertFalse(store.snapshot().allowMoodEffects)
        val changed = store.patch("""{"name":"renamed"}""", published.id, published.revision)
        assertEquals(theme.expression, changed.draft!!.expression)
        ThemeBackup.stageSnapshot(root.resolve("files"), root.resolve("stage"))
        val restored = ThemeRepository(root.resolve("stage/orbis-themes/owner")).snapshot()
        assertEquals(theme.expression, restored.resolve(ref)!!.expression)
        assertFalse(restored.allowMoodEffects)
    }
}
