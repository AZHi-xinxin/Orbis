package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.Json
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.HostToolFailure
import me.rerere.rikkahub.data.ai.withHostToolFailure
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.orbis.theme.ThemeBubble
import me.rerere.rikkahub.data.orbis.theme.ThemeImageFrame
import me.rerere.rikkahub.data.orbis.theme.ThemeKeyframe
import me.rerere.rikkahub.data.orbis.theme.ThemeMotion
import me.rerere.rikkahub.data.orbis.theme.ThemeSticker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

class OrbisThemedBubbleInsetTest {
    @Test
    fun `imageFrame bubble with large static corner stickers avoids giant bottom blank gap`() {
        val bubble = ThemeBubble(
            padding = 16,
            decoration = "paw",
            imageFrame = ThemeImageFrame(asset = "frame.png"),
            stickers = listOf(
                ThemeSticker(asset = "daisy.png", anchor = "topStart", size = 56, inset = 12),
                ThemeSticker(asset = "paw.png", anchor = "bottomStart", size = 72, inset = 20),
                ThemeSticker(asset = "olive.png", anchor = "bottomEnd", size = 84, inset = 26),
            ),
        )
        val insets = computeThemedBubbleVerticalInsets(bubble)
        // Static corner stickers must NOT inflate bottom content inset to 84/2 + 26 = 68dp!
        assertEquals(16f, insets.bottomContentInsetDp, 0.01f)
        assertEquals(16f, insets.topContentInsetDp, 0.01f)
        assertEquals(0f, insets.extraDecorationBottomDp, 0.01f)
    }

    @Test
    fun `plain bubble with large static corner sticker caps bottom inset reasonably`() {
        val bubble = ThemeBubble(
            padding = 12,
            stickers = listOf(
                ThemeSticker(asset = "vine.png", anchor = "bottomEnd", size = 80, inset = 24),
            ),
        )
        val insets = computeThemedBubbleVerticalInsets(bubble)
        // Old calculation produced 12 + 64 = 76dp; capped static corner keeps it tidy at 24dp.
        assertEquals(24f, insets.bottomContentInsetDp, 0.01f)
    }

    @Test
    fun `bottomCenter and traveling stickers keep full clearance so prose is never covered`() {
        val centerBubble = ThemeBubble(
            padding = 12,
            stickers = listOf(
                ThemeSticker(asset = "cat.png", anchor = "bottomCenter", size = 60, inset = 10),
            ),
        )
        val centerInsets = computeThemedBubbleVerticalInsets(centerBubble)
        assertEquals(12f + 40f, centerInsets.bottomContentInsetDp, 0.01f)

        val travelingBubble = ThemeBubble(
            padding = 16,
            imageFrame = ThemeImageFrame(asset = "frame.png"),
            stickers = listOf(
                ThemeSticker(
                    asset = "walk.png",
                    anchor = "bottomStart",
                    size = 64,
                    inset = 16,
                    travel = ThemeMotion(
                        durationMs = 4000,
                        frames = listOf(ThemeKeyframe(0f, x = 0f), ThemeKeyframe(1f, x = 1f)),
                    ),
                ),
            ),
        )
        val travelInsets = computeThemedBubbleVerticalInsets(travelingBubble)
        assertEquals(48f, travelInsets.bottomContentInsetDp, 0.01f)
    }

    @Test
    fun `longPressBubbleActions defaults false and preserves backward compatible settings decode`() {
        val json = Json { ignoreUnknownKeys = true }
        assertFalse(DisplaySetting().longPressBubbleActions)
        assertFalse(json.decodeFromString<DisplaySetting>("{}").longPressBubbleActions)
        val enabled = DisplaySetting(longPressBubbleActions = true)
        assertTrue(json.decodeFromString<DisplaySetting>(json.encodeToString(DisplaySetting.serializer(), enabled)).longPressBubbleActions)
    }

    @Test
    fun `compactThinkingAndTools defaults true and preserves backward compatible settings decode`() {
        val json = Json { ignoreUnknownKeys = true }
        assertTrue(DisplaySetting().compactThinkingAndTools)
        assertTrue(json.decodeFromString<DisplaySetting>("{}").compactThinkingAndTools)
        val disabled = DisplaySetting(compactThinkingAndTools = false)
        assertFalse(json.decodeFromString<DisplaySetting>(json.encodeToString(DisplaySetting.serializer(), disabled)).compactThinkingAndTools)
    }

    @Test
    fun `continuation segmented bubble skips traveling cat and clamps corner flower overhang`() {
        val bubble = ThemeBubble(
            padding = 16,
            imageFrame = ThemeImageFrame(asset = "parchment.png"),
            stickers = listOf(
                ThemeSticker(asset = "daisy.png", anchor = "topStart", size = 56, inset = 0),
                ThemeSticker(
                    asset = "cat.png",
                    anchor = "topCenter",
                    size = 48,
                    inset = -8,
                    travel = ThemeMotion(
                        durationMs = 6000,
                        frames = listOf(ThemeKeyframe(0f, x = 0f), ThemeKeyframe(1f, x = 1f)),
                    ),
                ),
            ),
        )
        // Static corner flower (raw overhang = 28dp) is tucked snugly to <= 8dp.
        assertEquals(-8f, computeStickerEffectiveRelEdgeDp(bubble.stickers[0]), 0.01f)
        val primary = computeThemedBubbleVerticalInsets(bubble, continuation = false)
        assertEquals(26f, primary.topBandDp, 0.01f)
        // Continuation bubble skips traveling cat completely so gap stays tight (<= 8dp).
        val continuation = computeThemedBubbleVerticalInsets(bubble, continuation = true)
        assertEquals(8f, continuation.topBandDp, 0.01f)
        // Avatar top offset accounts for primary topBand so side avatar aligns with the first text line.
        assertEquals(30f, computeThemedBubbleAvatarTopOffsetDp(bubble), 0.01f)
        assertEquals(3f, computeThemedBubbleAvatarTopOffsetDp(null), 0.01f)
    }

    @Test
    fun `splitLeadingOrbisProcessParts lifts leading reasoning and tools only when visible body follows`() {
        val t0 = Instant.fromEpochMilliseconds(1_000_000L)
        val r1 = UIMessagePart.Reasoning("先思考", createdAt = t0, finishedAt = t0 + 4000.milliseconds)
        val shellTool = UIMessagePart.Tool(
            toolCallId = "s1",
            toolName = "workspace_shell",
            input = """{"command":"pwd"}""",
            output = listOf(UIMessagePart.Text("""{"exit_code":0,"stdout":"/workspace"}""")),
        )
        val prose = UIMessagePart.Text("调出来了，就刚才那个命令。")

        val split = splitLeadingOrbisProcessParts(listOf(r1, shellTool, prose))
        assertEquals(2, split.leadingSteps.size)
        assertEquals(listOf(prose), split.bodyParts)

        // Tool-only / thinking-only message without visible prose is NOT split into body+header,
        // and is cleanly extracted by extractOrbisProcessOnlySteps for the compact live strip.
        val noProse = splitLeadingOrbisProcessParts(listOf(r1, shellTool))
        assertTrue(noProse.leadingSteps.isEmpty())
        assertEquals(2, noProse.bodyParts.size)
        assertEquals(2, extractOrbisProcessOnlySteps(listOf(r1, shellTool, UIMessagePart.Text("  "))).size)
        assertTrue(extractOrbisProcessOnlySteps(listOf(r1, prose)).isEmpty())

        // Interleaved second thinking block stays in body in exact original order.
        val r2 = UIMessagePart.Reasoning("二次思考", createdAt = t0, finishedAt = t0 + 1000.milliseconds)
        val tail = UIMessagePart.Text("尾段")
        val interleaved = splitLeadingOrbisProcessParts(listOf(r1, prose, r2, tail))
        assertEquals(1, interleaved.leadingSteps.size)
        assertEquals(listOf(prose, r2, tail), interleaved.bodyParts)

        // Multiple parallel tools and multiple reasoning chains separated by blank text unify into ONE strip.
        val shellTool2 = shellTool.copy(toolCallId = "s2")
        val parallelAndMultiChain = splitLeadingOrbisProcessParts(
            listOf(r1, shellTool, shellTool2, UIMessagePart.Text("  \n"), r2, prose),
        )
        assertEquals(4, parallelAndMultiChain.leadingSteps.size)
        assertEquals(listOf(prose), parallelAndMultiChain.bodyParts)
    }

    @Test
    fun `shouldCollapseProcessIntoSingleLine respects opt-in, loading, single reasoning, pending and folds failed tools cleanly`() {
        val t0 = Instant.fromEpochMilliseconds(1_000_000L)
        val doneReasoning = ThinkingStep.ReasoningStep(
            UIMessagePart.Reasoning("思考", createdAt = t0, finishedAt = t0 + 6500.milliseconds),
        )
        val activeReasoning = ThinkingStep.ReasoningStep(
            UIMessagePart.Reasoning("正在思考", createdAt = t0, finishedAt = null),
        )
        val okTool = ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "c1",
                toolName = "orbis_context_prune",
                input = "{}",
                output = listOf(UIMessagePart.Text("""{"ok":true}""")),
            ),
        )
        val pendingTool = ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "c2",
                toolName = "workspace_shell",
                input = "{}",
                output = emptyList(),
                approvalState = ToolApprovalState.Pending,
            ),
        )
        val failedTool = ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "c3",
                toolName = "orbis_body",
                input = "{}",
                output = emptyList(),
            ).withHostToolFailure(HostToolFailure.INTERRUPTED),
        )

        val runningTool = ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "c_run",
                toolName = "workspace_shell",
                input = """{"command":"ls"}""",
                output = emptyList(),
            ),
        )

        // Disabled -> never collapse
        assertFalse(shouldCollapseProcessIntoSingleLine(false, false, listOf(okTool, doneReasoning)))
        // Active auto-running tool & live reasoning -> STAY COLLAPSED in new compact strip (no legacy flash!)
        assertTrue(shouldCollapseProcessIntoSingleLine(true, true, listOf(runningTool)))
        assertTrue(shouldCollapseProcessIntoSingleLine(true, true, listOf(runningTool, activeReasoning)))
        assertTrue(shouldCollapseProcessIntoSingleLine(true, true, listOf(activeReasoning)))
        // Already-finished reasoning + tool while prose streams -> collapse cleanly without layout jump
        assertTrue(shouldCollapseProcessIntoSingleLine(true, true, listOf(okTool, doneReasoning)))
        // Completed single standalone reasoning inside prose -> keep 1-tap slim reasoning header directly
        assertFalse(shouldCollapseProcessIntoSingleLine(true, false, listOf(doneReasoning)))
        // Pending human approval -> MUST stay expanded so approval buttons are visible
        assertFalse(shouldCollapseProcessIntoSingleLine(true, false, listOf(pendingTool)))
        assertFalse(shouldCollapseProcessIntoSingleLine(true, true, listOf(pendingTool, doneReasoning)))
        // Completed failed tool -> collapses into 1 strip carrying dedicated failure count line
        assertTrue(shouldCollapseProcessIntoSingleLine(true, false, listOf(failedTool, doneReasoning)))
        // Completed single tool or multi-step tool + reasoning -> collapse cleanly
        assertTrue(shouldCollapseProcessIntoSingleLine(true, false, listOf(okTool)))
        assertTrue(shouldCollapseProcessIntoSingleLine(true, false, listOf(okTool, doneReasoning)))
        assertTrue(shouldCollapseProcessIntoSingleLine(true, false, listOf(doneReasoning, doneReasoning)))

        // Live running summary phrasing & running spinner flag
        val liveToolSummary = buildOrbisCompactProcessSummary(listOf(doneReasoning, runningTool), loading = true)
        assertEquals("已思考，正在调用1个工具…", liveToolSummary.primaryText)
        assertTrue(liveToolSummary.isRunning)
        assertEquals(null, liveToolSummary.failureBadgeText)

        val liveOnlyToolSummary = buildOrbisCompactProcessSummary(listOf(runningTool), loading = true)
        assertEquals("正在调用1个工具…", liveOnlyToolSummary.primaryText)
        assertTrue(liveOnlyToolSummary.isRunning)

        val liveReasoningSummary = buildOrbisCompactProcessSummary(listOf(activeReasoning), loading = true)
        assertEquals("正在思考…", liveReasoningSummary.primaryText)
        assertTrue(liveReasoningSummary.isRunning)
    }

    @Test
    fun `buildOrbisCompactProcessSummary renders concise multi-tool phrasing and optional failure badge line`() {
        val t0 = Instant.fromEpochMilliseconds(2_000_000L)
        val r1 = ThinkingStep.ReasoningStep(
            UIMessagePart.Reasoning("a", createdAt = t0, finishedAt = t0 + 6500.milliseconds),
        )
        val r2 = ThinkingStep.ReasoningStep(
            UIMessagePart.Reasoning("b", createdAt = t0, finishedAt = t0 + 5900.milliseconds),
        )
        val okTool1 = ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "t1",
                toolName = "orbis_tool_call",
                input = """{"name":"orbis_context_prune"}""",
                output = listOf(UIMessagePart.Text("""{"ok":true}""")),
            ),
        )
        val okTool2 = ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "t2",
                toolName = "mcp__browser__eval_script",
                input = "{}",
                output = listOf(UIMessagePart.Text("""{"ok":true}""")),
            ),
        )
        val failedJsonTool = ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "t3",
                toolName = "workspace_shell",
                input = """{"command":"false"}""",
                output = listOf(UIMessagePart.Text("""{"exitCode":1,"stderr":"command failed"}""")),
            ),
        )
        val failedHostTool = ThinkingStep.ToolStep(
            UIMessagePart.Tool(
                toolCallId = "t4",
                toolName = "search_web",
                input = "{}",
                output = emptyList(),
            ).withHostToolFailure(HostToolFailure.INTERRUPTED),
        )

        val noFail = buildOrbisCompactProcessSummary(listOf(r1, okTool1, okTool2, r2))
        assertEquals("已思考，调用2个工具", noFail.primaryText)
        assertEquals(0, noFail.failedToolCount)
        assertEquals(null, noFail.failureBadgeText)

        val withFailures = buildOrbisCompactProcessSummary(listOf(r1, okTool1, failedJsonTool, failedHostTool, r2))
        assertEquals("已思考，调用3个工具", withFailures.primaryText)
        assertEquals(2, withFailures.failedToolCount)
        assertEquals("2个失败", withFailures.failureBadgeText)

        val toolsOnly = buildOrbisCompactProcessSummary(listOf(okTool1))
        assertEquals("调用1个工具", toolsOnly.primaryText)
        assertEquals(null, toolsOnly.failureBadgeText)

        val multiReasoning = buildOrbisCompactProcessSummary(listOf(r1, r2))
        assertEquals("已思考 · 12.4 秒", multiReasoning.primaryText)

        val singleReasoning = buildOrbisCompactProcessSummary(listOf(r1))
        assertEquals("思考了 6.5 秒", singleReasoning.primaryText)
    }
}
