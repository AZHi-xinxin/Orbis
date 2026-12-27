package me.rerere.rikkahub.data.model

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.ui.components.richtext.markdownDocumentUpdates
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class OrbisReplySlicesTest {
    private val allActions = OrbisChatFlowSettings(
        distinguishActions = true, markers = OrbisActionMarker.entries.toSet(),
    )

    private fun split(text: String, settings: OrbisChatFlowSettings = allActions): List<OrbisReplySlice> =
        splitOrbisReply(text, settings).also { slices ->
            assertTrue(slices.isNotEmpty())
            assertEquals(0, slices.first().start)
            assertEquals(text.length, slices.last().endExclusive)
            slices.zipWithNext().forEach { (left, right) -> assertEquals(left.endExclusive, right.start) }
            slices.forEach { assertTrue(it.endExclusive >= it.start) }
            assertEquals(text, slices.joinToString("") { text.substring(it.start, it.endExclusive) })
        }

    private fun actions(text: String, settings: OrbisChatFlowSettings = allActions): List<String> =
        split(text, settings).filter { it.action }.map { text.substring(it.start, it.endExclusive) }

    private fun pieces(text: String, settings: OrbisChatFlowSettings = allActions): List<String> =
        split(text, settings).map { text.substring(it.start, it.endExclusive) }

    @Test fun disabledLayoutIsExactlyOneOriginalSlice() {
        val text = "（摸头）\n\n正文。\n\n[伸手]"
        assertEquals(listOf(OrbisReplySlice(0, text.length)), split(text, allActions.copy(enabled = false)))
    }

    @Test fun defaultDoesNotInferActionsButStillSplitsParagraphs() {
        val text = "（摸头）\n\n正文。\n\n[伸手]"
        assertEquals(listOf("（摸头）\n\n", "正文。\n\n", "[伸手]"), pieces(text, OrbisChatFlowSettings()))
        assertTrue(actions(text, OrbisChatFlowSettings()).isEmpty())
    }

    @Test fun noMarkersDoesNotInferActions() {
        assertTrue(actions("（摸头）[招手]", allActions.copy(markers = emptySet())).isEmpty())
    }

    @Test fun turningOffDistinctionPreservesRememberedOptionsWithoutApplyingThem() {
        assertTrue(actions("（摸头）[招手]", allActions.copy(distinguishActions = false, collapseActions = true)).isEmpty())
    }

    @Test fun foldingIsPresentationOnlyAndDoesNotChangeRanges() {
        val text = "先说。\n\n（摸头）再说。"
        assertEquals(split(text), split(text, allActions.copy(collapseActions = true)))
    }

    @Test fun softLineBreaksAndSentencesAreNotSeparateBubbles() {
        val text = "第一句。第二句！\n这只是软换行。\n仍是同一段。"
        assertEquals(listOf(text), pieces(text))
    }

    @Test fun hardLineBreaksAlsoRemainWithinParagraph() {
        val text = "one  \ntwo\\\nthree"
        assertEquals(listOf(text), pieces(text))
    }

    @Test fun mixedDialogueAndCompleteActionsPreserveExactOrderAndText() {
        val text = "先说一句。（摸摸头）再说一句。[笑]最后一句。"
        assertEquals(listOf("先说一句。", "（摸摸头）", "再说一句。", "[笑]", "最后一句。"), pieces(text))
        assertEquals(listOf("（摸摸头）", "[笑]"), actions(text))
    }

    @Test fun allSupportedMarkerPairsCanBeChosenIndependently() {
        OrbisActionMarker.entries.forEach { selected ->
            val text = "说话${selected.open}动作${selected.close}说话"
            assertEquals(listOf("${selected.open}动作${selected.close}"),
                actions(text, allActions.copy(markers = setOf(selected))))
            assertEquals(emptyList<String>(), actions(text, allActions.copy(markers = emptySet())))
        }
    }

    @Test fun unselectedMarkersStayNormalText() {
        val text = "（摸头）『招手』[笑]"
        assertEquals(listOf("『招手』"), actions(text,
            allActions.copy(markers = setOf(OrbisActionMarker.DOUBLE_CORNER))))
    }

    @Test fun balancedNestedMarkersAreOneOuterAction() {
        assertEquals(listOf("（伸手[再『笑』一下]）"), actions("说（伸手[再『笑』一下]）好。"))
    }

    @Test fun selectedOuterBalancesUnselectedInnerMarkers() {
        assertEquals(listOf("（伸手[再笑一下]）"), actions("（伸手[再笑一下]）",
            allActions.copy(markers = setOf(OrbisActionMarker.FULLWIDTH_ROUND))))
    }

    @Test fun repeatedBalancedMarkerNestingIsIterative() {
        val text = "（".repeat(2_000) + "笑" + "）".repeat(2_000)
        assertEquals(listOf(text), actions(text))
    }

    @Test fun unclosedAndMismatchedTailIsVisibleAndLossless() {
        listOf("前文（抬手", "前文（外层[已闭合]", "前文（错配]后文）", "[外层（内层]）")
            .forEach { assertTrue(actions(it).isEmpty()) }
    }

    @Test fun validActionBeforeIncompleteTailRemainsIdentified() {
        val text = "（点头）继续说。[还没说完"
        assertEquals(listOf("（点头）"), actions(text))
        assertTrue(pieces(text).last().endsWith("[还没说完"))
    }

    @Test fun streamingPrefixesNeverDropCharactersOrInventClosingMarkers() {
        val text = "😀先说话。（伸手[握住]）再说话。\n\n『点头』"
        for (length in 0..text.length) split(text.take(length))
    }

    @Test fun escapedDelimitersAreNotActions() {
        assertTrue(actions("\\(literal\\) \\[literal\\]").isEmpty())
        assertEquals(listOf("(wave\\) again)"), actions("(wave\\) again)"))
    }

    @Test fun escapingBackslashDoesNotEscapeFollowingRealDelimiter() {
        assertEquals(listOf("(wave)"), actions("\\\\(wave)"))
    }

    @Test fun fencedAndIndentedCodeStayWholeAndNeverBecomeActions() {
        listOf("```kotlin\nfun f() = listOf(\"[x]\")\n\n//（注释）\n```", "    x = (1)\n\n    y = [2]")
            .forEach { assertTrue(actions(it).isEmpty()); assertEquals(listOf(it), pieces(it)) }
    }

    @Test fun listsAndNestedListsAreOneBlock() {
        val text = "- （第一项）\n- [第二项]\n  - 『子项』\n\n  延续这一项。"
        assertTrue(actions(text).isEmpty())
        assertEquals(listOf(text), pieces(text))
    }

    @Test fun quotedParagraphsAndLazyContinuationAreOneBlock() {
        val text = "> （引用）\n延续引用[不是动作]\n>\n> 第二段『仍然引用』"
        assertTrue(actions(text).isEmpty())
        assertEquals(listOf(text), pieces(text))
    }

    @Test fun markdownTableIsOneBlock() {
        val text = "| 项目 | 数值 |\n| --- | --- |\n| （名字） | [值] |\n| 『内容』 | 2 |"
        assertTrue(actions(text).isEmpty())
        assertEquals(listOf(text), pieces(text))
    }

    @Test fun headingsAreNotActions() {
        assertTrue(actions("# （标题）\n\n普通正文").isEmpty())
        assertTrue(actions("（标题）\n===\n\n正文").isEmpty())
    }

    @Test fun distinctStructuralBlocksStayWholeInOriginalOrder() {
        val text = "开头\n\n```\n(a)\n\n[b]\n```\n\n- [one]\n- [two]\n\n末尾"
        assertEquals(listOf("开头\n\n", "```\n(a)\n\n[b]\n```\n\n", "- [one]\n- [two]\n\n", "末尾"), pieces(text))
        assertTrue(actions(text).isEmpty())
    }

    @Test fun inlineCodeAndMathStayVisibleWhileSeparateActionWorks() {
        val text = "`（code）`和\$[x]+(y)\$，然后（点头）"
        assertEquals(listOf("（点头）"), actions(text))
        assertTrue(pieces(text).first().contains("`（code）`"))
    }

    @Test fun incompleteInlineMathAndCodeDoNotBrieflyBecomeActions() {
        assertTrue(actions("代码`[unfinished]").isEmpty())
        assertTrue(actions("公式\$[unfinished]").isEmpty())
    }

    @Test fun displayAndLatexMathRemainTogetherAcrossBlankLines() {
        listOf("before\n\n\$\$\n[x]\n\ny=(1)\n\$\$\n\nafter", "before\n\\[\nx=(1)\n\ny=[2]\n\\]\nafter", "\\((x) + [y]\\)")
            .forEach { assertTrue(actions(it).isEmpty()); assertEquals(listOf(it), pieces(it)) }
    }

    @Test fun linksImagesAutolinksAndCitationsAreNotActions() {
        val text = "[（链接）](https://example.invalid/a(b)) ![图片](https://x/a.png) <https://x/y(z)> [citation,site](1) [1] 【2†source】 （招手）"
        assertEquals(listOf("（招手）"), actions(text))
    }

    @Test fun unclosedLinkDoesNotHideLabelOrDestinationWhileStreaming() {
        listOf("[label](https://example.invalid/a(b", "![image](https://x", "[caption][unfinished")
            .forEach { assertTrue(actions(it).isEmpty()) }
    }

    @Test fun referenceDefinitionsKeepDocumentTogetherAndReferenceMeaningIntact() {
        val text = "[链接][id]\n\n（动作）\n\n[id]: https://example.invalid/path"
        assertEquals(listOf(text), pieces(text))
        assertTrue(actions(text).isEmpty())
    }

    @Test fun unresolvedFullReferencesStillDoNotBecomeActions() {
        assertTrue(actions("[caption][unknown]").isEmpty())
    }

    @Test fun formattingAcrossActionBoundariesStaysUntouched() {
        listOf("（开始**加粗）结束**", "**开始（加粗结束**）", "**正文（点头）正文**",
            "*正文（点头）*", "**（点头）还有话**", "**（点头）（挥手）**", "~~[删除线]~~")
            .forEach { assertTrue(actions(it).isEmpty()) }
        assertEquals(listOf("（挥手）"), actions("**重要**。然后（挥手）"))
    }

    @Test fun completeEmphasisInsideSelectedActionsPreservesActionRecognition() {
        listOf("（**点头**）", "（轻轻**点头**）", "（开始，结束——**加粗。**）",
            "（开始。**中间，结束。**）", "（*点头*）", "（_点头_）", "（__点头__）",
            "（**加粗和*斜体***）", "（***点头***）", "（**点头**并且*挥手*）")
            .forEach { assertEquals(it, listOf(it), actions(it)) }
    }

    @Test fun emphasisWrappingOnlyAnActionIsIncludedWithoutOrphanMarkers() {
        listOf("**（点头）**", "*（点头）*", "__（点头）__", "_（点头）_",
            "***（点头）***", "**（*点头*）**", "*（**点头**）*", "**（点头[微笑]）**")
            .forEach {
                assertEquals(it, listOf(it), actions(it))
                assertEquals(it, listOf(it), pieces(it))
            }
    }

    @Test fun formattedActionsBetweenSpeechRemainLosslessAndOrdered() {
        val text = "先说。**（点头）**再说。（轻轻**挥手**）最后说。\n\n*（微笑）*"
        assertEquals(listOf("先说。", "**（点头）**", "再说。", "（轻轻**挥手**）", "最后说。\n\n", "*（微笑）*"), pieces(text))
        assertEquals(listOf("**（点头）**", "（轻轻**挥手**）", "*（微笑）*"), actions(text))
    }

    @Test fun emphasisDoesNotRemoveNestedCodeLinkMathOrCitationProtection() {
        listOf("（**`code`**）", "（**[链接](https://example.invalid)**）",
            "**[（链接）](https://example.invalid)**", "（**![图片](https://example.invalid/a.png)**）",
            "**`（代码）`**", "（**\$x\$**）", "**[1]**", "**【2†source】**", "~~（点头）~~")
            .forEach { assertTrue(it, actions(it).isEmpty()) }
    }

    @Test fun selectedMarkersAndNonePreferenceStillApplyInsideEmphasis() {
        OrbisActionMarker.entries.forEach { marker ->
            val text = "**${marker.open}动作${marker.close}**"
            assertEquals(listOf(text), actions(text, allActions.copy(markers = setOf(marker))))
            assertTrue(actions(text, allActions.copy(markers = emptySet())).isEmpty())
            assertTrue(actions(text, allActions.copy(distinguishActions = false)).isEmpty())
        }
        assertTrue(actions("**(点头)**", allActions.copy(markers = setOf(OrbisActionMarker.FULLWIDTH_ROUND))).isEmpty())
        assertTrue(actions("**（点头)**").isEmpty())
        assertTrue(actions("**(点头）**").isEmpty())
    }

    @Test fun streamingFormattedPrefixesAreLosslessAndFinalActionsRecognized() {
        listOf("正文（开始，**加粗结束。**）后文", "先说。***（点头）***后说。",
            "（开始**加粗）结束**", "**正文（动作）正文**").forEach { text ->
            for (length in 0..text.length) split(text.take(length))
        }
        assertEquals(listOf("（开始，**加粗结束。**）"), actions("正文（开始，**加粗结束。**）后文"))
        assertEquals(listOf("***（点头）***"), actions("先说。***（点头）***后说。"))
    }

    @Test fun boldOutsideActionDoesNotDisableSameParagraphOrLaterParagraphActions() {
        listOf("**标题**（说明）：\n（点头）", "**标题**。然后（点头）",
            "**标题**\n\n（点头）", "**标题**（说明）：\n说话（点头）结束")
            .forEach { assertTrue(it, "（点头）" in actions(it)) }
    }

    @Test fun literalHtmlInInlineCodeDoesNotDisableOtherParagraphActions() {
        val text = "**标题：**\n\n**第一段**（说明）：\n（点头）\n\n" +
            "**第二段**（说明）：\n（轻轻**挥手**）\n\n**第三段**：\n（**微笑**）\n\n" +
            "（说明——**强调**：示例 `<strong>` 是代码。**结束。**）"
        assertEquals(listOf("（说明）", "（点头）", "（说明）", "（轻轻**挥手**）", "（**微笑**）"), actions(text))
        assertTrue(pieces(text).last().contains("`<strong>`"))
        val actualHtml = text.replace("`<strong>`", "<strong>")
        assertTrue(actions(actualHtml).isEmpty())
        assertEquals(listOf(actualHtml), pieces(actualHtml))
    }

    @Test fun htmlTokensInsideCodeRemainLiteralWithoutDisablingIndependentActions() {
        listOf("`<strong>（代码）</strong>`", "``<span title=\"`\">[代码]</span>``",
            "```html\n<div>\n（代码）\n\n[代码]\n</div>\n```",
            "    <strong>（代码）</strong>").forEach { code ->
            val text = "$code\n\n（**点头**）\n\n**（挥手）**"
            assertEquals(code, listOf("（**点头**）", "**（挥手）**"), actions(text))
            assertEquals(code + "\n\n", pieces(text).first())
        }
    }

    @Test fun realHtmlOutsideLiteralCodeStillPreservesWholeMessageScope() {
        listOf("`<strong>`\n\n<span>（真 HTML）</span>\n\n（点头）",
            "<div>\n\n`<strong>`\n\n（真 HTML 内容）\n\n</div>\n\n（点头）",
            "代码 `<strong>`，实际 <strong>加粗</strong>（点头）").forEach { text ->
            assertTrue(actions(text).isEmpty())
            assertEquals(listOf(text), pieces(text))
        }
    }

    @Test(timeout = 15_000) fun manyInlineFormattedActionsDoNotRescanEveryFormattingSpan() {
        val text = "说话**（点头）**继续（轻轻**挥手**）。".repeat(2_000)
        assertEquals(4_000, actions(text).size)
    }

    @Test fun htmlBlockAndInlineTagsStayUntouched() {
        listOf("<div>\n（内容）\n\n[内容]\n</div>", "<span>（内容）</span>以及[其他]")
            .forEach { assertTrue(actions(it).isEmpty()); assertEquals(listOf(it), pieces(it)) }
    }

    @Test fun blankLinesInsideHtmlDoNotReclassifyItsBodyAsMarkdownActions() {
        val text = "正文\n\n<div class=\"panel\">\n第一行\n\n[标签]\n\n（说明）\n\n</div>\n\n结尾"
        assertTrue(actions(text).isEmpty())
        assertEquals(listOf(text), pieces(text))
    }

    @Test fun closedTopLevelDetailsCoexistsWithSegmentedParagraphsAndActions() {
        val details = "<details>\n<summary>状态栏</summary>\n\n心情：平静\n（内部动作不算外层动作）\n\n</details>"
        val text = "$details\n\n第一段正文。\n\n（微笑）第二段正文。"
        assertEquals(listOf("$details\n\n", "第一段正文。\n\n", "（微笑）", "第二段正文。"), pieces(text))
        assertEquals(listOf("（微笑）"), actions(text))
        assertEquals(listOf("$details\n\n", "第一段正文。\n\n", "（微笑）第二段正文。"), pieces(text, OrbisChatFlowSettings()))
    }

    @Test fun closedDetailsWithoutBlankLineBeforeClosingTagStillCoexists() {
        val details = "<details open>\n<summary>内心独白</summary>\n\n先想想（不算动作）\n</details>"
        val text = "$details\n\n正文第一段。\n\n[挥手]正文第二段。"
        assertEquals(listOf("$details\n\n", "正文第一段。\n\n", "[挥手]", "正文第二段。"), pieces(text))
        assertEquals(listOf("[挥手]"), actions(text))
    }

    @Test fun tightSingleBlockAndTrailingAndMiddleDetailsSplitSurroundingParagraphs() {
        val middle = "<details><summary>折叠</summary><div><b>好感度</b>：95<br>（内部）</div></details>"
        val text = "开头第一段。\n\n$middle\n\n（点头）中间一段。\n\n<DETAILS>\n<summary>结尾卡</summary>\n状态：正常\n</DETAILS>"
        assertEquals(
            listOf("开头第一段。\n\n", "$middle\n\n", "（点头）", "中间一段。\n\n", "<DETAILS>\n<summary>结尾卡</summary>\n状态：正常\n</DETAILS>"),
            pieces(text),
        )
        assertEquals(listOf("（点头）"), actions(text))
    }

    @Test fun nestedDetailsAndInnerCodeOrQuotedAttributesStayProtectedAsOneSlice() {
        val nested = "<details>\n<summary>外层</summary>\n\n" +
            "<div title=\"</details>\">属性里的关闭标签</div>\n\n" +
            "<style>/*</details>*/</style>\n\n" +
            "<textarea></details></textarea>\n\n" +
            "```html\n</details>\n```\n\n" +
            "不要用 `</details>` 提前关闭\n\n" +
            "<!-- </details> -->\n\n" +
            "<details>\n<summary>内层</summary>\n（内层动作）\n</details>\n\n" +
            "</details>"
        val text = "$nested\n\n外层第一段。\n\n（招手）外层第二段。"
        assertEquals(listOf("$nested\n\n", "外层第一段。\n\n", "（招手）", "外层第二段。"), pieces(text))
        assertEquals(listOf("（招手）"), actions(text))
    }

    @Test fun unclosedOrMalformedDetailsOrStrayOutsideHtmlFallsBackToWholeMessage() {
        listOf(
            "<details>\n<summary>流式中</summary>\n\n（还没闭合）\n\n下一段",
            "第一段。\n\n<details>\n<summary>末尾未闭合</summary>\n内容",
            "<details><summary>a</summary>b</details></details>\n\n正文",
            "<details><details><summary>a</summary>b</details>\n\n正文",
            "<details/>\n\n（点头）",
            "<detailsx>内容</detailsx>\n\n（点头）",
            "<details><summary>a</summary>b</details>\n\n<detailsx>x</detailsx>\n\n（点头）",
            "<details><summary>a</summary>b</details>\n\n<span>外面裸标签</span>\n\n（点头）",
            "前文 <details><summary>内联</summary>b</details> 后文\n\n（点头）",
            "<details><summary>a</summary>b</details>紧跟同块文字\n\n（点头）",
            "<details><summary>a</summary><!-- 未闭合注释</details>\n\n（点头）",
            "<details><summary>a</summary><style>/*</details>*/</details>\n\n（点头）",
            "<details><summary>a</summary><div title=\"unclosed></details>\n\n（点头）",
            "<details><summary>a</summary><textarea></details>\n\n（点头）",
            "> <details>\n> <summary>引用内</summary>\n> 内容\n> </details>\n\n（点头）",
            "<details><summary>a</summary>[ref][id]</details>\n\n（点头）\n\n[id]: https://example.invalid",
        ).forEach { text ->
            assertEquals("Expected whole-message fallback for: $text", listOf(text), pieces(text))
            assertTrue("Expected no actions for: $text", actions(text).isEmpty())
        }
    }

    @Test fun streamingPrefixesThroughDetailsNeverFlickerOrLeakInnerActions() {
        val details = "<details>\n<summary>状态栏</summary>\n\n（内部动作）\n\n</details>"
        val text = "$details\n\n第一段。\n\n（外部动作）第二段。"
        val detailsCloseEnd = details.length
        for (length in 0..text.length) {
            val prefix = text.take(length)
            val slices = split(prefix)
            if (length < detailsCloseEnd) {
                assertEquals("Unclosed prefix length=$length must remain single slice", 1, slices.size)
                assertTrue("Unclosed prefix length=$length must not classify inner action", slices.none { it.action })
            }
        }
        assertEquals(listOf("（外部动作）"), actions(text))
    }

    @Test fun detailsWithCrlfAndLeadingWhitespacePreservesExactBytes() {
        val text = "\r\n<details>\r\n<summary>卡</summary>\r\n\r\n内容\r\n</details>\r\n\r\n第一段\r\n\r\n（点头）  \r\n"
        val slices = split(text)
        assertEquals(listOf("（点头）"), actions(text))
        assertTrue(slices.first().start == 0)
        assertTrue(pieces(text).first().startsWith("\r\n<details>"))
        assertTrue(pieces(text).last().endsWith("  \r\n"))
    }

    @Test(timeout = 15_000) fun deeplyNestedDetailsIsIterativeAndLinear() {
        val nested = "<details>".repeat(1_000) + "内容" + "</details>".repeat(1_000)
        val text = "$nested\n\n正文\n\n（点头）"
        assertEquals(listOf("$nested\n\n", "正文\n\n", "（点头）"), pieces(text))
        assertEquals(listOf("（点头）"), actions(text))
    }

    @Test fun markdownEscapedClosingDetailsDoesNotLeakInnerActionsWhileRawHtmlBackslashDoesNotEscape() {
        // CommonMark paragraph: `\</details>` is escaped literal text; details stays unclosed.
        val unclosedEscaped = "<details>\n<summary>卡</summary>\n\n示例 \\</details>\n\n（内部动作）"
        assertEquals(listOf(unclosedEscaped), pieces(unclosedEscaped))
        assertTrue(actions(unclosedEscaped).isEmpty())

        // CommonMark paragraph with real closing tag later: inner action stays inside, outer splits.
        val closedAfterEscaped = "<details>\n<summary>卡</summary>\n\n示例 \\</details>\n\n（内部动作）\n\n</details>\n\n（外部动作）"
        assertEquals(
            listOf("<details>\n<summary>卡</summary>\n\n示例 \\</details>\n\n（内部动作）\n\n</details>\n\n", "（外部动作）"),
            pieces(closedAfterEscaped),
        )
        assertEquals(listOf("（外部动作）"), actions(closedAfterEscaped))

        // Double backslash before `</details>` in paragraph escapes the backslash, so `</details>` closes.
        val doubleBackslash = "<details>\n<summary>卡</summary>\n\n示例 \\\\</details>\n\n（外部动作）"
        assertEquals(listOf("<details>\n<summary>卡</summary>\n\n示例 \\\\</details>\n\n", "（外部动作）"), pieces(doubleBackslash))
        assertEquals(listOf("（外部动作）"), actions(doubleBackslash))

        // Inside raw HTML block (no blank line): backslash does NOT escape HTML tag in CommonMark/HTML5.
        val rawHtmlBackslash = "<details>示例 \\</details>\n\n（外部动作）"
        assertEquals(listOf("<details>示例 \\</details>\n\n", "（外部动作）"), pieces(rawHtmlBackslash))
        assertEquals(listOf("（外部动作）"), actions(rawHtmlBackslash))
    }

    @Test fun rawTextAndPlaintextHtmlElementsInsideDetailsNeverLeakInnerActions() {
        listOf("iframe", "noembed", "noframes", "plaintext", "xmp", "style", "textarea", "script", "title").forEach { tag ->
            val unclosed = "<details><summary>卡</summary><$tag></details>\n\n（内部动作）"
            assertEquals("Unclosed <$tag> must protect entire message", listOf(unclosed), pieces(unclosed))
            assertTrue("Unclosed <$tag> must not leak inner action", actions(unclosed).isEmpty())

            val ambiguousSelfClosing = "<details><summary>卡</summary><$tag/></details>\n\n（内部动作）"
            assertEquals("Ambiguous <$tag/> must fail closed", listOf(ambiguousSelfClosing), pieces(ambiguousSelfClosing))
            assertTrue(actions(ambiguousSelfClosing).isEmpty())
        }
        // Closed raw-text container inside details keeps fake closing tag inside while outer splits.
        val closedIframe = "<details><iframe></details></iframe></details>\n\n（外部动作）"
        assertEquals(listOf("<details><iframe></details></iframe></details>\n\n", "（外部动作）"), pieces(closedIframe))
        assertEquals(listOf("（外部动作）"), actions(closedIframe))

        // `<plaintext>` runs to EOF in HTML5 even if `</plaintext>` appears; always fail closed.
        val plaintextWithClosing = "<details><plaintext></details></plaintext></details>\n\n（外部动作）"
        assertEquals(listOf(plaintextWithClosing), pieces(plaintextWithClosing))
        assertTrue(actions(plaintextWithClosing).isEmpty())
    }

    @Test fun adjacentTopLevelDetailsInSingleHtmlBlockEmitSeparateSlicesForLfAndCrlf() {
        val lf = "<details>甲</details>\n<details>乙</details>\n\n正文"
        assertEquals(listOf("<details>甲</details>\n", "<details>乙</details>\n\n", "正文"), pieces(lf))

        val crlf = "<details>甲</details>\r\n<details>乙</details>\r\n\r\n正文"
        assertEquals(listOf("<details>甲</details>\r\n", "<details>乙</details>\r\n\r\n", "正文"), pieces(crlf))

        val trailingUnclosed = "<details>甲</details>\n<details>乙"
        assertEquals(listOf(trailingUnclosed), pieces(trailingUnclosed))
    }

    @Test fun streamingTrailingDetailsAfterPrecedingContentStaysLosslessAndNeverLeaksInnerActions() {
        val prefix = "（点头）正文\n\n"
        val details = "<details>\n<summary>卡</summary>\n\n（内部动作）\n\n</details>"
        val full = prefix + details
        val openComplete = prefix.length + "<details>".length
        for (len in prefix.length..full.length) {
            val sample = full.take(len)
            val slices = split(sample)
            if (len in openComplete until full.length) {
                assertEquals("Unclosed trailing details at len=$len must stay whole-message", 1, slices.size)
                assertTrue("Unclosed trailing details must not leak inner action", slices.none { it.action })
            }
        }
        assertEquals(listOf("（点头）", "正文\n\n", details), pieces(full))
        assertEquals(listOf("（点头）"), actions(full))
    }

    @Test fun slicedDetailsPreserveWholeMessageDomContainmentAndInnerMarkdownContext() {
        fun dom(text: String) = runBlocking { markdownDocumentUpdates(flowOf(text)).first().getOrThrow() }
        fun assertDomParity(label: String, text: String, checkInnerFormatting: Boolean = false) {
            val slices = split(text)
            val whole = dom(text)
            val partDocs = slices.map { dom(text.substring(it.start, it.endExclusive)) }
            val wholeRetainsInner = whole.select("details").any { it.outerHtml().contains("内部动作") }
            val partsRetainInner = partDocs.any { doc -> doc.select("details").any { it.outerHtml().contains("内部动作") } }
            if (wholeRetainsInner) {
                assertTrue("$label: inner content leaked outside <details>", partsRetainInner)
                assertFalse("$label: inner content became an action slice", actions(text).any { it.contains("内部动作") })
            }
            if (checkInnerFormatting) {
                val selector = "details strong, details code, details a"
                assertEquals(
                    "$label: inner Markdown formatting inside <details> must survive slicing",
                    whole.select(selector).size,
                    partDocs.sumOf { it.select(selector).size },
                )
            }
        }

        val inside = "\n\n（内部动作）"
        val outside = "\n\n（外部动作）"

        // Same-paragraph adjacent <details>: must NOT split mid-paragraph and downgrade Markdown to raw HTML.
        val sameLineEsc = "<details>\n\n甲</details><details>乙 \\</details>（内部动作）</details>$outside"
        assertDomParity("sameLineEsc", sameLineEsc)
        assertEquals(listOf("（外部动作）"), actions(sameLineEsc))

        val sameLineCode = "<details>\n\n甲</details><details>乙 `</details>`（内部动作）</details>$outside"
        assertDomParity("sameLineCode", sameLineCode, checkInnerFormatting = true)
        assertEquals(listOf("（外部动作）"), actions(sameLineCode))

        val sameLineBold = "<details>\n\n甲</details><details>**乙**</details>$outside"
        assertDomParity("sameLineBold", sameLineBold, checkInnerFormatting = true)
        assertEquals(listOf("（外部动作）"), actions(sameLineBold))

        val sameLineLink = "<details>\n\n甲</details><details>[乙](https://example.invalid/)</details>$outside"
        assertDomParity("sameLineLink", sameLineLink, checkInnerFormatting = true)
        assertEquals(listOf("（外部动作）"), actions(sameLineLink))

        // Cross-block raw-text elements with CommonMark-escaped closing tags in PARAGRAPH must stay whole.
        listOf("iframe", "noembed", "noframes", "style", "textarea", "title", "xmp", "script").forEach { raw ->
            val cross = "<details><$raw>\n\n示例 \\</$raw></details>$inside"
            assertDomParity("cross-$raw", cross)
            assertEquals("cross-$raw must stay whole", listOf(cross), pieces(cross))
        }

        // Unclosed table scope, CDATA/bogus comments, and script/foreign scope barriers fail closed.
        listOf(
            "<details><table><tr><td>甲</details>$inside",
            "<details><![CDATA[</details>$inside",
            "<details><?xml version=\"1.0\"?></details>$inside",
            "<details><script><!--<script></script></details>$inside",
            "<details><svg></details>$inside",
            "<details><select><option></details>$inside",
            "<details><template></details>$inside",
        ).forEach { tricky ->
            assertDomParity("failClosed-$tricky", tricky)
            assertEquals("Expected fail-closed whole slice for: $tricky", listOf(tricky), pieces(tricky))
            assertTrue(actions(tricky).isEmpty())
        }

        // Properly closed table inside <details> still coexists with outer segmented paragraphs.
        val closedTable = "<details><table><tr><td>甲</td></tr></table></details>$outside"
        assertDomParity("tableControl", closedTable)
        assertEquals(listOf("<details><table><tr><td>甲</td></tr></table></details>\n\n", "（外部动作）"), pieces(closedTable))
        assertEquals(listOf("（外部动作）"), actions(closedTable))

        // Escaped backslash parities 1..4 inside paragraph match whole-document DOM.
        for (n in 1..4) {
            assertDomParity("escape-$n", "<details>\n\n示例 ${"\\".repeat(n)}</details>$inside")
        }
        assertDomParity("insideList", "<details>\n\n- 一\n- 二 \\</details>$inside")
        assertDomParity("fenced", "<details>\n\n```\n</details>\n```$inside")

        // HTML comments spilling across blank lines into ordinary paragraphs render `--&gt;`: fail closed.
        listOf(
            "<details><!-- 备注\n\n第二行 --></details>$inside",
            "<details><!-- 备注\r\n\r\n第二行 --></details>\r\n\r\n（内部动作）",
            "<details><!-- 备注\n\n第二行 -->\n</details>$inside",
            "<details><!--\n\n--></details>$inside",
            "<details><summary>卡</summary>\n<!-- 一段\n\n另一段 -->\n</details>\n\n普通文字$inside",
        ).forEach { spilledComment ->
            assertDomParity("commentAcross", spilledComment)
            assertEquals("Spilled comment must stay whole: $spilledComment", listOf(spilledComment), pieces(spilledComment))
            assertTrue(actions(spilledComment).isEmpty())
        }

        // Same-block HTML comments (inline, single-newline HTML_BLOCK, or Type-2 comment HTML_BLOCK) stay valid.
        val commentControl = "<details><!-- 备注 第二行 --></details>$outside"
        assertDomParity("commentControl", commentControl)
        assertEquals(listOf("<details><!-- 备注 第二行 --></details>\n\n", "（外部动作）"), pieces(commentControl))
        assertEquals(listOf("（外部动作）"), actions(commentControl))

        val commentSingleNl = "<details><!-- 备注\n第二行 --></details>$outside"
        assertDomParity("commentSingleNl", commentSingleNl)
        assertEquals(listOf("（外部动作）"), actions(commentSingleNl))

        val commentType2Block = "<details>\n\n<!-- 备注\n\n第二行 -->\n\n</details>$outside"
        assertDomParity("commentTrueClose", commentType2Block)
        assertEquals(listOf("（外部动作）"), actions(commentType2Block))

        // `</details>` inside Markdown LINK_DESTINATION, LINK_TITLE, or IMAGE must not decrement details depth.
        listOf(
            "<details><details>\n\n[文档](</details>)</details>$inside",
            "<details><details>\n\n[文档](url \"</details>\")</details>$inside",
            "<details><details>\n\n![图片](</details>)</details>$inside",
            "<details><details>\n\n![</details>](https://example.invalid/a.png)</details>$inside",
        ).forEach { nestedLink ->
            assertDomParity("nestedLinkUnclosed", nestedLink, checkInnerFormatting = true)
            assertEquals("Unclosed outer details with fake link/image close must stay whole", listOf(nestedLink), pieces(nestedLink))
            assertTrue(actions(nestedLink).isEmpty())
        }

        // Adding the real outer `</details>` closes properly and splits outside actions while preserving DOM parity.
        listOf(
            "<details><details>\n\n[文档](</details>)</details>$inside\n\n</details>$outside",
            "<details><details>\n\n[文档](url \"</details>\")</details>$inside\n\n</details>$outside",
            "<details><details>\n\n![图片](</details>)</details>$inside\n\n</details>$outside",
            "<details><details>\n\n[文档](https://example.invalid/)</details>$inside\n\n</details>$outside",
        ).forEach { nestedClosed ->
            assertDomParity("nestedLinkClosed", nestedClosed, checkInnerFormatting = true)
            assertEquals(listOf("（外部动作）"), actions(nestedClosed))
        }
    }

    @Test fun unresolvedImageReferencesKeepNestedDetailsInsideUntilOuterClose() {
        val outside = "\n\n（外部动作）"
        for (reference in listOf("![<details>][missing]", "![<details>][]", "![<details>]")) {
            val pending = "<details>\n\n$reference</details>\n\n（内部动作）"
            val whole = runBlocking { markdownDocumentUpdates(flowOf(pending)).first().getOrThrow() }
            assertTrue(whole.select("details").any { it.text().contains("内部动作") })
            assertEquals(reference, listOf(pending), pieces(pending))
            assertTrue(actions(pending).isEmpty())

            val closed = "$pending\n\n</details>$outside"
            assertEquals(reference, listOf("（外部动作）"), actions(closed))
        }
        val inline = "<details>\n\n![<details>](image.png)\n\n</details>$outside"
        assertEquals(listOf("（外部动作）"), actions(inline))
    }

    @Test fun stickerReferenceAndImmutableTagSnapshotStayTogether() {
        val snapshot = stickerDraftText("st000123", listOf("（拥抱）", "[陪伴]"))
        assertEquals(listOf(snapshot), pieces(snapshot))
        assertTrue(actions(snapshot).isEmpty())
        assertTrue(actions("(表情包:st000123)").isEmpty())
    }

    @Test fun malformedStickerSnapshotIsNotPartiallyHidden() {
        assertTrue(actions("(表情包:st000123)\n[表情标签] {\"tags\": [\"(x)\"]").isEmpty())
    }

    @Test fun leadingTrailingWhitespaceCrlfAndEmojiAreNeverNormalized() {
        val text = "\r\n第一段😀\r\n软换行\r\n\r\n（🫶🏽拥抱）\r\n\r\n末尾  \r\n"
        val slices = split(text)
        assertEquals(listOf("（🫶🏽拥抱）"), actions(text))
        assertTrue(slices.size >= 3)
        assertTrue(pieces(text).first().startsWith("\r\n"))
        assertTrue(pieces(text).last().endsWith("  \r\n"))
    }

    @Test fun emptyAndWhitespaceOnlyContentAreLossless() {
        listOf("", " ", "\r\n\n\t  ").forEach { assertEquals(listOf(it), pieces(it)) }
    }

    @Test(timeout = 15_000) fun largeReplyScanDoesNotSearchEntireSuffixPerBracket() {
        val text = buildString {
            repeat(4_000) { append("正文（点头）还有话[挥手]。\n\n") }
            append("（".repeat(20_000))
        }
        assertEquals(8_000, split(text).count { it.action })
    }

    @Test(timeout = 15_000) fun concurrentConversationsUseIndependentParserState() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 32).map { index ->
                pool.submit<List<String>> { actions("对话$index（点头）\n\n下一段[挥手]") }
            }
            futures.forEach { assertEquals(listOf("（点头）", "[挥手]"), it.get(10, TimeUnit.SECONDS)) }
        } finally {
            pool.shutdownNow()
        }
    }
}
