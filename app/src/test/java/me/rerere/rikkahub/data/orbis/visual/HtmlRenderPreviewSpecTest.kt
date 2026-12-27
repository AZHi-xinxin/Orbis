package me.rerere.rikkahub.data.orbis.visual

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkahub.ui.pages.orbis.OrbisGalleryHtmlPolicy
import org.junit.Assert.*
import org.junit.Test

class HtmlRenderPreviewSpecTest {
    @Test fun parsesViewportFullPageAndStructuredActionsSafely() {
        val raw = buildJsonObject {
            put("mode", "full_page")
            put("scroll_y", 420)
            put("viewport_width_dp", 390)
            put("viewport_height_dp", 720)
            put("actions", JsonArray(listOf(
                buildJsonObject {
                    put("type", "input")
                    put("selector", "#sample-input")
                    put("value", "字体试打'\"\\\n测试")
                },
                buildJsonObject {
                    put("type", "click")
                    put("selector", "button.apply")
                },
                buildJsonObject {
                    put("type", "wait_ms")
                    put("ms", 300)
                },
            )))
        }
        val spec = parseHtmlRenderPreviewSpec(raw)
        assertTrue(spec.isFullPage)
        assertEquals(420, spec.scrollY)
        assertEquals(390, spec.viewportWidthDp)
        assertEquals(720, spec.viewportHeightDp)
        assertEquals(3, spec.actions.size)

        // Action scripts JSON-encode selectors/values so quotes/newlines cannot inject JS.
        val inputJs = buildSafeActionScript(spec.actions[0])
        assertTrue(inputJs.contains("document.querySelector(\"#sample-input\")"))
        assertTrue(inputJs.contains("dispatchEvent(new Event('input'"))
        val clickJs = buildSafeActionScript(spec.actions[1])
        assertTrue(clickJs.contains("document.querySelector(\"button.apply\")"))
    }

    @Test fun rejectsArbitraryEvalOverBudgetActionsAndInvalidBounds() {
        assertTrue(runCatching {
            parseHtmlRenderPreviewSpec(buildJsonObject { put("mode", "arbitrary") })
        }.isFailure)
        assertTrue(runCatching {
            parseHtmlRenderPreviewSpec(buildJsonObject { put("viewport_width_dp", 100) })
        }.isFailure)
        assertTrue(runCatching {
            parseHtmlRenderPreviewSpec(buildJsonObject {
                put("actions", JsonArray(listOf(buildJsonObject { put("type", "eval"); put("code", "alert(1)") })))
            })
        }.isFailure)
        // >8 actions rejected
        assertTrue(runCatching {
            parseHtmlRenderPreviewSpec(buildJsonObject {
                put("actions", JsonArray((1..9).map { buildJsonObject { put("type", "click"); put("selector", "#b$it") } }))
            })
        }.isFailure)
        // Total wait_ms > 3000 rejected
        assertTrue(runCatching {
            parseHtmlRenderPreviewSpec(buildJsonObject {
                put("actions", JsonArray(listOf(
                    buildJsonObject { put("type", "wait_ms"); put("ms", 1500) },
                    buildJsonObject { put("type", "wait_ms"); put("ms", 1500) },
                    buildJsonObject { put("type", "wait_ms"); put("ms", 1) },
                )))
            })
        }.isFailure)
    }

    @Test fun workspaceAssetPolicyResolvesFontsAndBlocksTraversalOrDisallowedExtensions() {
        assertEquals("/workspace/fonts/preview.html", WorkspaceHtmlAssetPolicy.validateWorkspaceHtmlPath("/workspace/fonts/preview.html"))
        assertTrue(runCatching { WorkspaceHtmlAssetPolicy.validateWorkspaceHtmlPath("/etc/passwd.html") }.isFailure)
        assertTrue(runCatching { WorkspaceHtmlAssetPolicy.validateWorkspaceHtmlPath("/workspace/../secret.html") }.isFailure)
        assertTrue(runCatching { WorkspaceHtmlAssetPolicy.validateWorkspaceHtmlPath("/workspace/script.sh") }.isFailure)

        val fontAsset = WorkspaceHtmlAssetPolicy.resolveSubresource("/workspace/fonts/try.html", "/zhige.ttf?v=2")
        assertEquals("/workspace/fonts/zhige.ttf" to "font/ttf", fontAsset)

        val otfAsset = WorkspaceHtmlAssetPolicy.resolveSubresource("/workspace/fonts/try.html", "/sub/zhige.otf")
        assertEquals("/workspace/fonts/sub/zhige.otf" to "font/otf", otfAsset)

        val rootRel = WorkspaceHtmlAssetPolicy.resolveSubresource("/workspace/fonts/try.html", "/workspace/shared/base.css")
        assertEquals("/workspace/shared/base.css" to "text/css; charset=utf-8", rootRel)

        // Parent traversal inside /workspace/ is allowed only while staying inside /workspace/.
        val parentInside = WorkspaceHtmlAssetPolicy.resolveSubresource("/workspace/fonts/sub/try.html", "/../zhige.ttf")
        assertEquals("/workspace/fonts/zhige.ttf" to "font/ttf", parentInside)

        // Escaping /workspace/ must return null.
        assertNull(WorkspaceHtmlAssetPolicy.resolveSubresource("/workspace/try.html", "/../etc/passwd.css"))
        assertNull(WorkspaceHtmlAssetPolicy.resolveSubresource("/workspace/fonts/try.html", "/../../secret.ttf"))
        // Non-allowlisted file extensions (e.g. .json, .db, .txt, .sh) must be blocked.
        assertNull(WorkspaceHtmlAssetPolicy.resolveSubresource("/workspace/try.html", "/secrets.json"))
        assertNull(WorkspaceHtmlAssetPolicy.resolveSubresource("/workspace/try.html", "/notes.txt"))
    }

    @Test fun policyBlocksExternalSubresourcesAndAllowsSameOriginOnlyWhenOptedIn() {
        val strict = OrbisGalleryHtmlPolicy(nonce = "abc123", allowSameOriginStaticSubresources = false)
        assertNull(strict.sameOriginSubresourcePath("${strict.origin}/zhige.ttf", mainFrame = false, method = "GET"))

        val workspacePolicy = OrbisGalleryHtmlPolicy(nonce = "abc123", allowSameOriginStaticSubresources = true)
        assertEquals("/zhige.ttf", workspacePolicy.sameOriginSubresourcePath("${workspacePolicy.origin}/zhige.ttf", mainFrame = false, method = "GET"))
        assertNull(workspacePolicy.sameOriginSubresourcePath("https://evil.example/zhige.ttf", mainFrame = false, method = "GET"))
        assertNull(workspacePolicy.sameOriginSubresourcePath("${workspacePolicy.origin}/zhige.ttf", mainFrame = false, method = "POST"))
        assertNull(workspacePolicy.sameOriginSubresourcePath("${workspacePolicy.origin}/artwork.html", mainFrame = false, method = "GET"))
        assertTrue(workspacePolicy.csp.contains("connect-src 'none'"))
        assertTrue(workspacePolicy.csp.contains("font-src 'self' data:"))
    }

    @Test fun consoleCollectorCapturesErrorsWarningsWithCapsAndSanitization() {
        val collector = HtmlConsoleCollector()
        collector.record("LOG", "ignored ordinary log", 1)
        collector.record("ERROR", "TypeError: x is undefined\u0000\n", 42)
        collector.record("WARN", "font fallback used", 7)
        repeat(40) { i -> collector.record("ERROR", "err-$i-" + "a".repeat(350), i) }

        val entries = collector.snapshot()
        assertEquals(HTML_PREVIEW_MAX_CONSOLE_LOGS, entries.size)
        assertEquals("ERROR", entries[0].level)
        assertEquals(42, entries[0].line)
        assertFalse(entries[0].message.contains('\u0000'))
        assertEquals("WARNING", entries[1].level)
        assertTrue(entries.all { it.message.length <= HTML_PREVIEW_MAX_CONSOLE_CHARS })

        val diag = formatPreviewDiagnosticsJson(
            sourceKind = "gallery",
            targetLabel = "试打页",
            spec = HtmlRenderPreviewSpec(mode = "viewport", scrollY = 100),
            metrics = HtmlLayoutMetrics(scrollWidth = 480, clientWidth = 360, scrollHeight = 1200, clientHeight = 760, scrollY = 100, horizontalOverflow = true, actionsExecuted = 2),
            consoleLogs = entries.take(2),
            imageAttached = false,
        )
        assertEquals(true, diag["horizontal_overflow"]?.jsonPrimitive?.content?.toBoolean())
        assertEquals(1, diag["js_error_count"]?.jsonPrimitive?.content?.toInt())
        assertEquals(2, diag["console_logs"]?.jsonArray?.size)
        assertEquals(false, diag["image_attached"]?.jsonPrimitive?.content?.toBoolean())
    }

    @Test fun preservesLiteralPlusAndNestedDirectoryHierarchyForWorkspacePreviewUrls() {
        val htmlPath = "/workspace/cards/letter/index.html"
        val docUrlPath = WorkspaceHtmlAssetPolicy.workspaceDocumentUrlPath(htmlPath)
        assertEquals("/workspace/cards/letter/index.html", docUrlPath)

        val policy = OrbisGalleryHtmlPolicy(
            nonce = "abc123",
            allowSameOriginStaticSubresources = true,
            documentPath = docUrlPath,
        )
        assertEquals("${policy.origin}/workspace/cards/letter/index.html", policy.pageUrl)
        // Browser resolving `../fonts/a+b.ttf` from `/workspace/cards/letter/index.html` requests `/workspace/cards/fonts/a+b.ttf`.
        val subPath = policy.sameOriginSubresourcePath("${policy.origin}/workspace/cards/fonts/a+b.ttf", mainFrame = false, method = "GET")
        assertEquals("/workspace/cards/fonts/a+b.ttf", subPath)
        assertEquals(
            "/workspace/cards/fonts/a+b.ttf" to "font/ttf",
            WorkspaceHtmlAssetPolicy.resolveWorkspaceRootSubresource(subPath!!),
        )
        // Nested subdirectory literally named "workspace" preserves all path segments cleanly.
        val nestedDoc = WorkspaceHtmlAssetPolicy.workspaceDocumentUrlPath("/workspace/workspace/cards/index.html")
        assertEquals("/workspace/workspace/cards/index.html", nestedDoc)
        assertEquals(
            "/workspace/workspace/cards/a+b.ttf" to "font/ttf",
            WorkspaceHtmlAssetPolicy.resolveWorkspaceRootSubresource("/workspace/workspace/cards/a+b.ttf"),
        )
        assertEquals(
            "/workspace/workspace/fonts/a+b.ttf" to "font/ttf",
            WorkspaceHtmlAssetPolicy.resolveWorkspaceRootSubresource("/workspace/workspace/fonts/a+b.ttf"),
        )
        assertEquals(
            "/workspace/shared/base.css" to "text/css; charset=utf-8",
            WorkspaceHtmlAssetPolicy.resolveWorkspaceRootSubresource("/workspace/shared/base.css"),
        )
        // Browser traversal escaping above /workspace/ loses the /workspace/ prefix and fails closed.
        assertNull(WorkspaceHtmlAssetPolicy.resolveWorkspaceRootSubresource("/etc/passwd.css"))
        assertNull(WorkspaceHtmlAssetPolicy.resolveWorkspaceRootSubresource("/workspace/../etc/passwd.css"))
        // Percent-encoded %2B and spaces also decode accurately without turning + into space.
        assertEquals(
            "/workspace/cards/fonts/a+b c.ttf" to "font/ttf",
            WorkspaceHtmlAssetPolicy.resolveWorkspaceRootSubresource("/workspace/cards/fonts/a%2Bb%20c.ttf"),
        )
        // Direct relative resolver also preserves literal '+'.
        assertEquals(
            "/workspace/cards/fonts/a+b.ttf" to "font/ttf",
            WorkspaceHtmlAssetPolicy.resolveSubresource(htmlPath, "../fonts/a+b.ttf"),
        )
        // Document itself is rejected as a subresource.
        assertNull(policy.sameOriginSubresourcePath(policy.pageUrl, mainFrame = false, method = "GET"))
    }

    @Test fun fullPageStitchPlanOutputsExactCoveredHeightAndSkipsOutOfRangeAndGappedTiles() {
        // Case 1: 3 px/CSS px, viewport 360dp (1080px), content 1600dp (4800px), 4 tiles cover 0..4320px only.
        val planShortTiles = computeFullPageStitchPlan(
            tileScrollYsCss = listOf(0, 360, 720, 1080),
            tileHeightsPx = listOf(1080, 1080, 1080, 1080),
            viewportCssH = 360,
            contentCssH = 1600,
            maxCombinedPx = 4800,
        )
        assertEquals(4320, planShortTiles.outputHeightPx)
        assertEquals(4, planShortTiles.placements.size)
        assertTrue(planShortTiles.truncated)

        // Case 2: 3 px/CSS px, viewport 760dp (2280px), content 3000dp (9000px), 4th tile at 2240dp (6720px >= 4800px) must be skipped.
        val planOverMax = computeFullPageStitchPlan(
            tileScrollYsCss = listOf(0, 760, 1520, 2240),
            tileHeightsPx = listOf(2280, 2280, 2280, 2280),
            viewportCssH = 760,
            contentCssH = 3000,
            maxCombinedPx = 4800,
        )
        assertEquals(4800, planOverMax.outputHeightPx)
        assertEquals(3, planOverMax.placements.size)
        assertEquals(listOf(0, 1, 2), planOverMax.placements.map { it.tileIndex })
        assertEquals(240, planOverMax.placements.last().drawHeightPx)
        assertTrue(planOverMax.truncated)

        // Case 3: Mid-page gap [0, 480] with viewport 360dp (1080px) & content 840dp (2520px) stops at 1080px and marks truncated.
        val planMidGap = computeFullPageStitchPlan(
            tileScrollYsCss = listOf(0, 480),
            tileHeightsPx = listOf(1080, 1080),
            viewportCssH = 360,
            contentCssH = 840,
            maxCombinedPx = 4800,
        )
        assertEquals(1080, planMidGap.outputHeightPx)
        assertEquals(1, planMidGap.placements.size)
        assertTrue(planMidGap.truncated)

        // Case 4: Top gap [120, 480] refuses to emit a disconnected stitch and marks truncated.
        val planTopGap = computeFullPageStitchPlan(
            tileScrollYsCss = listOf(120, 480),
            tileHeightsPx = listOf(1080, 1080),
            viewportCssH = 360,
            contentCssH = 840,
            maxCombinedPx = 4800,
        )
        assertEquals(0, planTopGap.outputHeightPx)
        assertTrue(planTopGap.placements.isEmpty())
        assertTrue(planTopGap.truncated)

        // Case 5: Contiguous overlapping tiles [0, 360, 480] cover full 2520px cleanly with truncated=false.
        val planContiguous = computeFullPageStitchPlan(
            tileScrollYsCss = listOf(0, 360, 480),
            tileHeightsPx = listOf(1080, 1080, 1080),
            viewportCssH = 360,
            contentCssH = 840,
            maxCombinedPx = 4800,
        )
        assertEquals(2520, planContiguous.outputHeightPx)
        assertEquals(3, planContiguous.placements.size)
        assertFalse(planContiguous.truncated)
    }

    @Test fun visualRendererTimeoutProducesStructuredNonCancellingErrors() {
        val wsParts = me.rerere.rikkahub.data.ai.tools.formatWorkspaceHtmlPreviewFailure(
            IllegalStateException("visual_renderer_timeout"),
        )
        val wsJson = htmlPreviewJson.parseToJsonElement(
            (wsParts.single() as me.rerere.ai.ui.UIMessagePart.Text).text,
        ).jsonObject
        assertEquals("false", wsJson["ok"]?.jsonPrimitive?.content)
        assertEquals("visual_renderer_timeout", wsJson["code"]?.jsonPrimitive?.content)
        assertTrue(wsJson["message"]?.jsonPrimitive?.content.orEmpty().contains("未中断对话"))

        val galleryMsg = me.rerere.rikkahub.data.orbis.gallery.galleryErrorText(
            IllegalStateException("visual_renderer_timeout"),
        )
        assertTrue(galleryMsg.contains("离屏渲染预览超时"))
    }
}
