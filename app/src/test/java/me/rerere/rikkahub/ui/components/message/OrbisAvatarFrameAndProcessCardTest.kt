package me.rerere.rikkahub.ui.components.message

import androidx.compose.ui.graphics.Color
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.model.OrbisAppearance
import me.rerere.rikkahub.data.model.OrbisProcessCardStyle
import me.rerere.rikkahub.data.orbis.theme.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OrbisAvatarFrameAndProcessCardTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun liquidGlassWhiteTextUsesRealBubbleMaterialInsteadOfOpaqueWhiteSlab() {
        val liquidBubble = ThemeBubble(
            bg = "#EEF7FF",
            text = "#FFFFFF",
            opacity = 1f,
            material = ThemeBubbleMaterial(type = "liquid", blur = 4f, tintOpacity = 0.16f),
        )
        val surface = resolveAdaptiveProcessSurface(
            appearance = OrbisAppearance(),
            customAssistant = liquidBubble,
            themeProcessCard = null,
            panelColor = Color(0xFFFFFFFF),
            defaultInk = Color(0xFF263342),
            darkTheme = false,
            expanded = false,
            frostedOverWallpaper = true,
        )
        assertTrue("Expected real ThemeBubbleMaterialBackground on liquid glass theme", surface.useMaterialBackdrop)
        assertNotNull(surface.materialBubble?.material)
        assertTrue("Expected white text preserved on translucent glass", orbisColorLuminance(surface.contentInk) > 0.9)
    }

    @Test
    fun highOpacityLightProcessCardFlipsWhiteTextToReadableDarkInk() {
        val liquidBubble = ThemeBubble(
            bg = "#EEF7FF",
            text = "#FFFFFF",
            opacity = 1f,
            material = ThemeBubbleMaterial(type = "frosted", blur = 18f, tintOpacity = 0.25f),
        )
        val surface = resolveAdaptiveProcessSurface(
            appearance = OrbisAppearance(
                processCardStyle = OrbisProcessCardStyle.FROSTED,
                processCardOpacity = 0.88f,
            ),
            customAssistant = liquidBubble,
            themeProcessCard = null,
            panelColor = Color(0xFFFFFFFF),
            defaultInk = Color(0xFF263342),
            darkTheme = false,
            expanded = true,
            frostedOverWallpaper = true,
        )
        assertFalse(surface.useMaterialBackdrop)
        val bgOpaque = surface.backgroundColor.copy(alpha = 1f)
        val fgOpaque = surface.contentInk.copy(alpha = 1f)
        val contrast = orbisColorContrastRatio(fgOpaque, bgOpaque)
        assertTrue("Expected readable contrast >= 4.5, got $contrast", contrast >= 4.5)
        assertTrue("Expected dark ink on bright #EEF7FF slab", orbisColorLuminance(fgOpaque) < 0.2)
    }

    @Test
    fun darkProcessCardFlipsDarkTextToReadableLightInk() {
        val processCard = ThemeProcessCard(
            bg = "#1D2230",
            text = "#222530",
            style = "solid",
            opacity = 0.9f,
            radius = 16,
        )
        val surface = resolveAdaptiveProcessSurface(
            appearance = OrbisAppearance(),
            customAssistant = null,
            themeProcessCard = processCard,
            panelColor = Color(0xFF1E222D),
            defaultInk = Color(0xFFF0F2F7),
            darkTheme = true,
            expanded = true,
            frostedOverWallpaper = true,
        )
        assertFalse(surface.useMaterialBackdrop)
        val bgOpaque = surface.backgroundColor.copy(alpha = 1f)
        val fgOpaque = surface.contentInk.copy(alpha = 1f)
        val contrast = orbisColorContrastRatio(fgOpaque, bgOpaque)
        assertTrue("Expected contrast >= 4.5 on dark card, got $contrast", contrast >= 4.5)
        assertTrue("Expected light ink on dark #1D2230 card", orbisColorLuminance(fgOpaque) > 0.7)
        assertEquals(16, surface.cardCornerDp)
    }

    @Test
    fun borderlessAndZeroOpacityRemoveGlassBackdropAndBorderAcrossAllThemes() {
        val liquidBubble = ThemeBubble(
            bg = "#EEF7FF",
            text = "#FFFFFF",
            opacity = 1f,
            material = ThemeBubbleMaterial(type = "liquid", blur = 8f, tintOpacity = 0.22f),
        )
        val themedCard = ThemeProcessCard(
            bg = "#1D2230",
            text = "#F0F2F7",
            border = "#D4AF37",
            style = "frosted",
            opacity = 0.85f,
        )
        // 1) Explicit BORDERLESS style overrides liquid glass & theme processCard border/bg
        for (expanded in listOf(false, true)) {
            val borderless = resolveAdaptiveProcessSurface(
                appearance = OrbisAppearance(processCardStyle = OrbisProcessCardStyle.BORDERLESS),
                customAssistant = liquidBubble,
                themeProcessCard = themedCard,
                panelColor = Color(0xFFFFFFFF),
                defaultInk = Color(0xFF263342),
                darkTheme = false,
                expanded = expanded,
                frostedOverWallpaper = true,
            )
            assertFalse("Borderless must disable glass material backdrop", borderless.useMaterialBackdrop)
            assertNull(borderless.materialBubble)
            assertEquals(0f, borderless.backgroundColor.alpha, 0.001f)
            assertEquals(0f, borderless.borderColor.alpha, 0.001f)
        }
        // 2) Dragging processCardOpacity to 0% on a liquid glass theme also removes glass backdrop & border
        val zeroOpacity = resolveAdaptiveProcessSurface(
            appearance = OrbisAppearance(
                processCardStyle = OrbisProcessCardStyle.MATCH_BUBBLE,
                processCardOpacity = 0f,
            ),
            customAssistant = liquidBubble,
            themeProcessCard = themedCard,
            panelColor = Color(0xFFFFFFFF),
            defaultInk = Color(0xFF263342),
            darkTheme = false,
            expanded = true,
            frostedOverWallpaper = true,
        )
        assertFalse(zeroOpacity.useMaterialBackdrop)
        assertNull(zeroOpacity.materialBubble)
        assertEquals(0f, zeroOpacity.backgroundColor.alpha, 0.001f)
        assertEquals(0f, zeroOpacity.borderColor.alpha, 0.001f)

        // 3) BORDERLESS + explicit nonzero opacity gives borderless soft tint without glass rim
        val borderlessTinted = resolveAdaptiveProcessSurface(
            appearance = OrbisAppearance(
                processCardStyle = OrbisProcessCardStyle.BORDERLESS,
                processCardOpacity = 0.30f,
            ),
            customAssistant = liquidBubble,
            themeProcessCard = themedCard,
            panelColor = Color(0xFFFFFFFF),
            defaultInk = Color(0xFF263342),
            darkTheme = false,
            expanded = true,
            frostedOverWallpaper = true,
        )
        assertFalse(borderlessTinted.useMaterialBackdrop)
        assertEquals(0.30f, borderlessTinted.backgroundColor.alpha, 0.01f)
        assertEquals(0f, borderlessTinted.borderColor.alpha, 0.001f)

        // 4) Theme-level processCard style="borderless" validates and applies cleanly under MATCH_BUBBLE
        val themeBorderless = ThemeProcessCard(style = "borderless")
        themeBorderless.validate()
        val fromTheme = resolveAdaptiveProcessSurface(
            appearance = OrbisAppearance(processCardStyle = OrbisProcessCardStyle.MATCH_BUBBLE),
            customAssistant = liquidBubble,
            themeProcessCard = themeBorderless,
            panelColor = Color(0xFFFFFFFF),
            defaultInk = Color(0xFF263342),
            darkTheme = false,
            expanded = false,
            frostedOverWallpaper = true,
        )
        assertFalse(fromTheme.useMaterialBackdrop)
        assertEquals(0f, fromTheme.backgroundColor.alpha, 0.001f)
        assertEquals(0f, fromTheme.borderColor.alpha, 0.001f)
    }

    @Test
    fun avatarFrameBoxSizeMatchesExactScaleContractWithoutClampingToTouchTarget() {
        assertEquals(38.34f, computeOrbisAvatarFrameBoxSizeDp(27f, 1.42f), 0.001f)
        assertEquals(49.95f, computeOrbisAvatarFrameBoxSizeDp(27f, 1.85f), 0.001f)
        assertEquals(27.0f, computeOrbisAvatarFrameBoxSizeDp(27f, 0.5f), 0.001f)
        assertEquals(49.95f, computeOrbisAvatarFrameBoxSizeDp(27f, 3.0f), 0.001f)
    }

    @Test
    fun ordinaryThemePackageOmitsAvatarFramesAndProcessCardForOldClientCompatibility() {
        val encoded = themeJson.encodeToString(ThemePackage(name = "普通向后兼容主题"))
        assertFalse("Old strict decoders must not see avatarFrames key when null", encoded.contains("avatarFrames"))
        assertFalse("Old strict decoders must not see processCard key when null", encoded.contains("processCard"))
    }

    @Test
    fun avatarFrameValidationAcceptsVectorImageAndCombinedAndRejectsMalformed() {
        val validAsset = "a".repeat(64) + ".png"
        val validDrawing = ThemeDrawing(
            layers = listOf(
                ThemeVectorLayer(
                    path = "M 50 6 C 74 6 94 26 94 50 C 94 74 74 94 50 94 C 26 94 6 74 6 50 C 6 26 26 6 50 6 Z",
                    stroke = "#D4AF37",
                    strokeWidth = 2f,
                ),
            ),
        )
        ThemeAvatarFrame(drawing = validDrawing).validate()
        ThemeAvatarFrame(asset = validAsset, scale = 1.6f, shape = "circle").validate()
        ThemeAvatarFrame(asset = validAsset, drawing = validDrawing, scale = 1.85f, offsetX = 5f, offsetY = -5f).validate()

        assertThrows(IllegalArgumentException::class.java) { ThemeAvatarFrame().validate() }
        assertThrows(IllegalArgumentException::class.java) {
            ThemeAvatarFrame(drawing = validDrawing.copy(outline = "M 0 0 L 100 0 L 100 100 Z")).validate()
        }
        assertThrows(IllegalArgumentException::class.java) { ThemeAvatarFrame(drawing = validDrawing, scale = 2.0f).validate() }
        assertThrows(IllegalArgumentException::class.java) { ThemeAvatarFrame(drawing = validDrawing, offsetX = 25f).validate() }
        assertThrows(IllegalArgumentException::class.java) { ThemeAvatarFrame(drawing = validDrawing, shape = "hexagon").validate() }
    }

    @Test
    fun themeToolAvatarFrameRespectsAuthorizationAndProtectsAssets() {
        val repo = ThemeRepository(File(temp.root, "orbis-themes/owner"))
        val asset = repo.importAsset(byteArrayOf(1, 2, 3, 4), "png")
        val frame = ThemeAvatarFrame(asset = asset, scale = 1.42f, shape = "circle")
        val frameJson = themeJson.encodeToString(frame)

        // Default allowAiApply = false -> pending preview
        val pendingReceipt = executeThemeTool(
            repo,
            buildJsonObject {
                put("action", "avatar_frame")
                put("target", "assistant")
                put("body", frameJson)
            },
        )
        assertEquals("awaiting_human_preview", pendingReceipt["status"]?.jsonPrimitive?.content)
        assertEquals(false, pendingReceipt["applied"]?.jsonPrimitive?.boolean)
        assertEquals(frame, repo.snapshot().pendingAvatarFrames?.assistant)
        assertNull(repo.snapshot().standaloneAvatarFrames?.assistant)
        assertThrows(IllegalStateException::class.java) { repo.deleteAsset(asset) }

        // Human confirms pending frame
        repo.confirmPendingAvatarFrames()
        assertEquals(frame, repo.snapshot().standaloneAvatarFrames?.assistant)
        assertNull(repo.snapshot().pendingAvatarFrames)

        // Allow AI apply -> immediate apply & clear
        repo.allowAiApply(true)
        val preset = ORBIS_BUILTIN_AVATAR_FRAME_PRESETS.first().frame
        val appliedReceipt = executeThemeTool(
            repo,
            buildJsonObject {
                put("action", "avatar_frame")
                put("target", "both")
                put("body", themeJson.encodeToString(preset))
            },
        )
        assertEquals("avatar_frame_applied", appliedReceipt["status"]?.jsonPrimitive?.content)
        assertEquals(preset, repo.snapshot().standaloneAvatarFrames?.assistant)
        assertEquals(preset, repo.snapshot().standaloneAvatarFrames?.user)

        // Old asset is now unreferenced -> can be deleted cleanly
        assertTrue(repo.deleteAsset(asset))

        val listReceipt = executeThemeTool(repo, buildJsonObject { put("action", "list") })
        assertNotNull(listReceipt["standalone_avatar_frames"])
        val guideReceipt = executeThemeTool(repo, buildJsonObject { put("action", "guide") })
        assertTrue(guideReceipt["avatar_frames"]?.jsonPrimitive?.content.orEmpty().contains("ThemeAvatarFrame"))
        assertTrue(guideReceipt["process_card"]?.jsonPrimitive?.content.orEmpty().contains("processCard"))

        val clearedReceipt = executeThemeTool(
            repo,
            buildJsonObject {
                put("action", "avatar_frame")
                put("target", "both")
                put("body", "")
            },
        )
        assertEquals("avatar_frame_cleared", clearedReceipt["status"]?.jsonPrimitive?.content)
        assertNull(repo.snapshot().standaloneAvatarFrames)
    }

    @Test
    fun orphanThoughtTagSafePresentationMergesFracturedToolStripsAndDropsEmptyBubbles() {
        val now = kotlin.time.Clock.System.now()
        fun reasoning(text: String) = me.rerere.ai.ui.UIMessagePart.Reasoning(
            reasoning = text,
            createdAt = now,
            finishedAt = now,
        )
        fun doneTool(id: String) = me.rerere.ai.ui.UIMessagePart.Tool(
            toolCallId = id,
            toolName = "orbis_tool_discover",
            input = "{}",
            output = listOf(me.rerere.ai.ui.UIMessagePart.Text("{\"ok\":true}")),
        )
        val fractured = me.rerere.ai.ui.UIMessage(
            role = me.rerere.ai.core.MessageRole.ASSISTANT,
            parts = listOf(
                reasoning("<thought>**Step 1**"),
                me.rerere.ai.ui.UIMessagePart.Text("</thought>"),
                doneTool("t1"),
                doneTool("t2"),
                doneTool("t3"),
                reasoning("<thought>**Step 2**"),
                me.rerere.ai.ui.UIMessagePart.Text("</thought></thought>"),
                doneTool("t4"),
                doneTool("t5"),
                reasoning("<thought>**Step 3**"),
                me.rerere.ai.ui.UIMessagePart.Text("</thought></thought>"),
                doneTool("t6"),
                reasoning("<thought>**Step 4**"),
                me.rerere.ai.ui.UIMessagePart.Text("</thought></thought>来，测！"),
            ),
        )

        val cleaned = fractured.orphanThoughtTagSafePresentation()
        val split = splitLeadingOrbisProcessParts(cleaned.parts)
        assertEquals(10, split.leadingSteps.size) // 4 reasoning + 6 tools merged into one strip
        val summary = buildOrbisCompactProcessSummary(split.leadingSteps, loading = false)
        assertEquals("已思考，调用6个工具", summary.primaryText)
        assertEquals(1, split.bodyParts.size)
        assertEquals("来，测！", (split.bodyParts.single() as me.rerere.ai.ui.UIMessagePart.Text).text)
        assertEquals("**Step 1**", (split.leadingSteps.first() as ThinkingStep.ReasoningStep).reasoning.reasoning)

        // Unrelated message without <thought>-prefixed reasoning stays untouched
        val literal = me.rerere.ai.ui.UIMessage(
            role = me.rerere.ai.core.MessageRole.ASSISTANT,
            parts = listOf(
                reasoning("普通思考"),
                me.rerere.ai.ui.UIMessagePart.Text("</thought>字面内容"),
            ),
        )
        assertEquals(literal, literal.orphanThoughtTagSafePresentation())
    }
}
