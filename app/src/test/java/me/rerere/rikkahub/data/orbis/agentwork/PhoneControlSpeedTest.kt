package me.rerere.rikkahub.data.orbis.agentwork

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class PhoneControlSpeedTest {
    private val pkg = "com.example.notes"
    private val hostPkg = "org.orbis.agent.dev"

    private fun decode(parts: List<UIMessagePart>): JsonObject =
        Json.parseToJsonElement((parts.single() as UIMessagePart.Text).text).jsonObject

    private fun baseElements(clockText: String = "10:00", draftText: String = ""): List<PhoneElement> = listOf(
        PhoneElement(0, listOf(0), clockText, "", "tv_clock", "0 0 120 40", false, false, false, true, false, false),
        PhoneElement(1, listOf(1), "笔记标题", "", "tv_title", "0 50 300 100", false, false, false, true, false, false),
        PhoneElement(2, listOf(2), "状态：正常", "", "tv_status", "0 100 300 140", false, false, false, true, false, false),
        PhoneElement(3, listOf(3), "字数 12", "", "tv_words", "0 140 300 180", false, false, false, true, false, false),
        PhoneElement(4, listOf(4), "同步完成", "", "tv_sync", "0 180 300 220", false, false, false, true, false, false),
        PhoneElement(5, listOf(5), "今日", "", "tv_date", "0 220 300 260", false, false, false, true, false, false),
        PhoneElement(6, listOf(6), draftText, "输入框", "et_body", "0 300 800 420", true, true, false, true, false, false),
        PhoneElement(7, listOf(7), "保存", "", "btn_save", "600 440 800 520", true, false, false, true, false, false),
    )

    private fun projectedPage(
        token: String,
        elements: List<PhoneElement>,
        at: Long = 1_000L,
        packageName: String = pkg,
        truncated: Boolean = false,
    ): PhonePage = PhonePageProjection.project(
        PhonePage(token, packageName, at, elements, truncated)
    )

    @Test fun dynamicPageAllowsNonInteractiveClockTickButRejectsButtonChangesOrModals() {
        val before = projectedPage("tok-1", baseElements(clockText = "10:00"))
        val clockTicked = projectedPage("tok-2", baseElements(clockText = "10:01"))
        val allowed = setOf(pkg)

        // Strict validate still fails as before; dynamic validation allows the harmless clock tick.
        assertThrows(IllegalStateException::class.java) {
            PhoneControlPolicy.validate(before, before.token, clockTicked, allowed, 2_000L)
        }
        val relaxed = PhoneControlPolicy.validateForAction(
            page = before,
            token = before.token,
            current = clockTicked,
            allowed = allowed,
            now = 2_000L,
            action = "click",
            elementId = 7,
            allowDynamicPage = true,
        )
        assertTrue(relaxed.relaxedDynamicMatch)
        assertEquals("保存", relaxed.element?.text)

        // Relabeling ANY clickable button must still fail closed!
        val relabeled = baseElements(clockText = "10:01").map {
            if (it.viewId == "btn_save") it.copy(text = "删除") else it
        }
        assertThrows(IllegalStateException::class.java) {
            PhoneControlPolicy.validateForAction(before, before.token, projectedPage("tok-3", relabeled), allowed, 2_000L, "click", 7, true)
        }

        // Adding a new clickable modal button must fail closed!
        val withPopup = baseElements(clockText = "10:01") + PhoneElement(
            8, listOf(8), "确认扣费", "", "btn_pay", "100 500 700 600", true, false, false, true, false, false
        )
        assertThrows(IllegalStateException::class.java) {
            PhoneControlPolicy.validateForAction(before, before.token, projectedPage("tok-4", withPopup), allowed, 2_000L, "click", 7, true)
        }

        // Back action always requires strict match.
        assertThrows(IllegalStateException::class.java) {
            PhoneControlPolicy.validateForAction(before, before.token, clockTicked, allowed, 2_000L, "back", -1, true)
        }

        // Truncated pages never relax dynamically.
        assertThrows(IllegalStateException::class.java) {
            PhoneControlPolicy.validateForAction(
                before.copy(truncated = true), before.token, clockTicked.copy(truncated = true), allowed, 2_000L, "click", 7, true
            )
        }
    }

    @Test fun actionReturnsFreshPageAndLeaseAllowsImmediateFollowUpWithoutRead() = runTest {
        var now = 1_000L
        var currentElements = baseElements(clockText = "10:00", draftText = "")
        var tokenCounter = 0
        val actions = mutableListOf<String>()

        val backend = object : PhoneControlBackend {
            override fun page(allowed: Set<String>, phase: String): PhonePage {
                PhoneControlPolicy.requireAllowedPackage(pkg, allowed, hostPkg, phase)
                tokenCounter++
                return projectedPage("t-$tokenCounter", currentElements, at = now)
            }

            override fun actDispatch(
                page: PhonePage,
                token: String,
                allowed: Set<String>,
                action: String,
                id: Int,
                text: String,
                allowDynamicPage: Boolean,
            ): PhoneActionDispatchResult {
                val live = page(allowed, "before_$action")
                val validated = PhoneControlPolicy.validateForAction(page, token, live, allowed, now, action, id, allowDynamicPage)
                actions += "$action:$id:$text"
                if (action == "input") {
                    currentElements = baseElements(clockText = "10:01", draftText = text)
                } else if (action == "click") {
                    currentElements = baseElements(clockText = "10:02", draftText = "已保存")
                }
                return PhoneActionDispatchResult(accepted = true, relaxedDynamicMatch = validated.relaxedDynamicMatch)
            }
        }

        val host = PhoneControlHost(
            owner = "assistant-a",
            conversation = UUID.randomUUID().toString(),
            hostPackageName = hostPkg,
            enabledProvider = { true },
            grantsProvider = { setOf(pkg) },
            backendProvider = { backend },
            isKeyguardLocked = { false },
            clock = { now },
            settleDelay = { now += it },
            executionDispatcher = Dispatchers.Unconfined,
        )
        val tool = host.tool()

        // 1. Initial read
        val readRes = decode(tool.execute(buildJsonObject { put("action", "read") }))
        val firstToken = readRes["result"]!!.jsonObject["page"]!!.jsonObject["token"]!!.jsonPrimitive.content

        // Clock ticks right before input (dynamic relaxation kicks in!)
        currentElements = baseElements(clockText = "10:01", draftText = "")
        val inputRes = decode(tool.execute(buildJsonObject {
            put("action", "input")
            put("token", firstToken)
            put("element", 6)
            put("text", "明天买牛奶")
        }))
        assertTrue(inputRes["ok"]!!.jsonPrimitive.boolean)
        val inputResult = inputRes["result"]!!.jsonObject
        assertTrue(inputResult["page_refreshed"]!!.jsonPrimitive.boolean)
        assertTrue(inputResult["dynamic_page_relaxed"]!!.jsonPrimitive.boolean)
        val nextToken = inputResult["page"]!!.jsonObject["token"]!!.jsonPrimitive.content
        assertNotEquals(firstToken, nextToken)

        // 2. Immediately click save using the refreshed token WITHOUT a separate read!
        val clickRes = decode(tool.execute(buildJsonObject {
            put("action", "click")
            put("token", nextToken)
            put("element", 7)
        }))
        assertTrue(clickRes["ok"]!!.jsonPrimitive.boolean)
        val clickPage = clickRes["result"]!!.jsonObject["page"]!!.jsonObject
        assertTrue(clickPage.toString().contains("已保存"))
        assertEquals(listOf("input:6:明天买牛奶", "click:7:"), actions)
    }

    @Test fun actionNeverLeaksUnauthorizedForegroundAfterNavigation() = runTest {
        var foregroundPkg = pkg
        var tokenCounter = 0
        val backend = object : PhoneControlBackend {
            override fun page(allowed: Set<String>, phase: String): PhonePage {
                PhoneControlPolicy.requireAllowedPackage(foregroundPkg, allowed, hostPkg, phase)
                tokenCounter++
                return projectedPage("t-$tokenCounter", baseElements(), at = 1_000L, packageName = foregroundPkg)
            }

            override fun actDispatch(
                page: PhonePage,
                token: String,
                allowed: Set<String>,
                action: String,
                id: Int,
                text: String,
                allowDynamicPage: Boolean,
            ): PhoneActionDispatchResult {
                foregroundPkg = "com.android.settings"
                return PhoneActionDispatchResult(accepted = true)
            }
        }
        val host = PhoneControlHost(
            owner = "assistant-a",
            conversation = UUID.randomUUID().toString(),
            hostPackageName = hostPkg,
            enabledProvider = { true },
            grantsProvider = { setOf(pkg) },
            backendProvider = { backend },
            isKeyguardLocked = { false },
            clock = { 1_500L },
            settleDelay = {},
            executionDispatcher = Dispatchers.Unconfined,
        )
        val tool = host.tool()
        val firstToken = decode(tool.execute(buildJsonObject { put("action", "read") }))["result"]!!
            .jsonObject["page"]!!.jsonObject["token"]!!.jsonPrimitive.content

        val clickRes = decode(tool.execute(buildJsonObject {
            put("action", "click")
            put("token", firstToken)
            put("element", 7)
        }))
        assertTrue(clickRes["ok"]!!.jsonPrimitive.boolean)
        val result = clickRes["result"]!!.jsonObject
        assertFalse(result["page_refreshed"]!!.jsonPrimitive.boolean)
        assertNull(result["page"])
        assertEquals("phone_app_not_allowed", result["post_action_reason"]!!.jsonPrimitive.content)
        assertEquals("protected_or_system_window", result["reason"]!!.jsonPrimitive.content)
    }

    @Test fun shortChainExecutesUpToThreeStepsAndFailsClosedOnMidChainMismatch() = runTest {
        var now = 1_000L
        var stage = 0
        var tokenCounter = 0
        val dispatched = mutableListOf<String>()

        fun pageForStage(): List<PhoneElement> = when (stage) {
            0 -> baseElements(draftText = "")
            1 -> baseElements(draftText = "购物清单")
            else -> listOf(
                PhoneElement(0, listOf(0), "已保存成功", "", "tv_done", "0 0 400 80", false, false, false, true, false, false),
                PhoneElement(1, listOf(1), "继续编辑", "", "btn_edit", "0 100 300 180", true, false, false, true, false, false),
            )
        }

        val backend = object : PhoneControlBackend {
            override fun page(allowed: Set<String>, phase: String): PhonePage {
                PhoneControlPolicy.requireAllowedPackage(pkg, allowed, hostPkg, phase)
                tokenCounter++
                return projectedPage("t-$tokenCounter", pageForStage(), at = now)
            }

            override fun actDispatch(
                page: PhonePage,
                token: String,
                allowed: Set<String>,
                action: String,
                id: Int,
                text: String,
                allowDynamicPage: Boolean,
            ): PhoneActionDispatchResult {
                val live = page(allowed, "before_$action")
                PhoneControlPolicy.validateForAction(page, token, live, allowed, now, action, id, allowDynamicPage)
                dispatched += "$action:$id:$text"
                stage++
                return PhoneActionDispatchResult(accepted = true)
            }
        }

        val host = PhoneControlHost(
            owner = "assistant-b",
            conversation = UUID.randomUUID().toString(),
            hostPackageName = hostPkg,
            enabledProvider = { true },
            grantsProvider = { setOf(pkg) },
            backendProvider = { backend },
            isKeyguardLocked = { false },
            clock = { now },
            settleDelay = { now += it },
            executionDispatcher = Dispatchers.Unconfined,
        )
        val tool = host.tool()
        val tok = decode(tool.execute(buildJsonObject { put("action", "read") }))["result"]!!
            .jsonObject["page"]!!.jsonObject["token"]!!.jsonPrimitive.content

        // Reject > 3 steps before touching anything.
        val tooMany = decode(tool.execute(buildJsonObject {
            put("action", "chain")
            put("token", tok)
            put("steps", buildJsonArray {
                repeat(4) { add(buildJsonObject { put("action", "back") }) }
            })
        }))
        assertFalse(tooMany["ok"]!!.jsonPrimitive.boolean)
        assertEquals("phone_chain_invalid", tooMany["code"]!!.jsonPrimitive.content)
        assertTrue(dispatched.isEmpty())

        // Execute 2-step chain: input(element=6) -> click(match_text="保存")
        val chainOk = decode(tool.execute(buildJsonObject {
            put("action", "chain")
            put("token", tok)
            put("steps", buildJsonArray {
                add(buildJsonObject {
                    put("action", "input")
                    put("element", 6)
                    put("text", "购物清单")
                    put("wait_ms", 100)
                })
                add(buildJsonObject {
                    put("action", "click")
                    put("match_text", "保存")
                    put("wait_ms", 100)
                })
            })
        }))
        assertTrue(chainOk.toString(), chainOk["ok"]!!.jsonPrimitive.boolean)
        val result = chainOk["result"]!!.jsonObject
        assertEquals(2, result["completed_steps"]!!.jsonPrimitive.int)
        assertTrue(result["page_refreshed"]!!.jsonPrimitive.boolean)
        assertTrue(result["page"]!!.jsonObject.toString().contains("已保存成功"))
        assertEquals(listOf("input:6:购物清单", "click:7:"), dispatched)

        // Mid-chain failure: step 1 succeeds, step 2 targets nonexistent button -> aborts cleanly & reports completed_steps=1.
        val nextTok = result["page"]!!.jsonObject["token"]!!.jsonPrimitive.content
        val chainFail = decode(tool.execute(buildJsonObject {
            put("action", "chain")
            put("token", nextTok)
            put("steps", buildJsonArray {
                add(buildJsonObject { put("action", "click"); put("element", 1) })
                add(buildJsonObject { put("action", "click"); put("match_text", "不存在的按钮") })
                add(buildJsonObject { put("action", "back") })
            })
        }))
        assertFalse(chainFail["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1, chainFail["completed_steps"]!!.jsonPrimitive.int)
        assertEquals(2, chainFail["failed_step"]!!.jsonPrimitive.int)
        assertEquals("phone_element_missing", chainFail["code"]!!.jsonPrimitive.content)
        assertFalse(chainFail["page_refreshed"]!!.jsonPrimitive.boolean)
        assertNull(chainFail["page"])
        assertEquals(3, dispatched.size) // step 3 never executed!
    }

    @Test fun dynamicPageAllowsNumericTickersButRejectsArbitraryTextOrCurrencyChanges() {
        val allowed = setOf(pkg)
        val before = projectedPage("tok-1", baseElements(clockText = "01:23 / 04:10"))
        val mediaTicked = projectedPage("tok-2", baseElements(clockText = "01:24 / 04:10"))
        assertTrue(
            PhoneControlPolicy.validateForAction(before, before.token, mediaTicked, allowed, 2_000L, "click", 7, true)
                .relaxedDynamicMatch
        )

        val percentBefore = projectedPage("tok-p1", baseElements(clockText = "42%"))
        val percentAfter = projectedPage("tok-p2", baseElements(clockText = "43%"))
        assertTrue(
            PhoneControlPolicy.validateForAction(percentBefore, percentBefore.token, percentAfter, allowed, 2_000L, "click", 7, true)
                .relaxedDynamicMatch
        )

        // Changing a non-interactive recipient/status text or currency amount MUST fail closed!
        val recipientChanged = baseElements(clockText = "10:00").map {
            if (it.viewId == "tv_title") it.copy(text = "转给陌生人") else it
        }
        assertThrows(IllegalStateException::class.java) {
            PhoneControlPolicy.validateForAction(
                projectedPage("tok-r1", baseElements(clockText = "10:00")),
                "tok-r1",
                projectedPage("tok-r2", recipientChanged),
                allowed,
                2_000L,
                "click",
                7,
                true,
            )
        }

        val amountBefore = baseElements(clockText = "¥10")
        val amountAfter = baseElements(clockText = "¥1000")
        assertThrows(IllegalStateException::class.java) {
            PhoneControlPolicy.validateForAction(
                projectedPage("tok-a1", amountBefore),
                "tok-a1",
                projectedPage("tok-a2", amountAfter),
                allowed,
                2_000L,
                "click",
                7,
                true,
            )
        }
        assertFalse(PhoneControlPolicy.isSafeDynamicTickerText("¥100"))
        assertFalse(PhoneControlPolicy.isSafeDynamicTickerText("\$9.99"))
        assertFalse(PhoneControlPolicy.isSafeDynamicTickerText("10.00"))
        assertFalse(PhoneControlPolicy.isSafeDynamicTickerText("90.00"))
        assertFalse(PhoneControlPolicy.isSafeDynamicTickerText("100"))
        assertFalse(PhoneControlPolicy.isSafeDynamicTickerText("张三"))
        assertTrue(PhoneControlPolicy.isSafeDynamicTickerText("10:05"))
        assertTrue(PhoneControlPolicy.isSafeDynamicTickerText("30秒"))

        // Split-column currency ("¥" in one node, "10.00" -> "90.00" in sibling node) MUST fail closed!
        val splitAmountBefore = baseElements(clockText = "10.00")
        val splitAmountAfter = baseElements(clockText = "90.00")
        assertThrows(IllegalStateException::class.java) {
            PhoneControlPolicy.validateForAction(
                projectedPage("tok-sp1", splitAmountBefore),
                "tok-sp1",
                projectedPage("tok-sp2", splitAmountAfter),
                allowed,
                2_000L,
                "click",
                7,
                true,
            )
        }

        // Cross-kind ticker change ("10:00" -> "42%") must also fail closed!
        assertThrows(IllegalStateException::class.java) {
            PhoneControlPolicy.validateForAction(
                projectedPage("tok-ck1", baseElements(clockText = "10:00")),
                "tok-ck1",
                projectedPage("tok-ck2", baseElements(clockText = "42%")),
                allowed,
                2_000L,
                "click",
                7,
                true,
            )
        }

        // Duplicate identical buttons on step 2 MUST throw phone_chain_target_ambiguous EVEN WITH element=7!
        val dupButtonsPage = projectedPage(
            "tok-dup",
            baseElements() + PhoneElement(8, listOf(8), "保存", "", "btn_save", "600 540 800 620", true, false, false, true, false, false),
        )
        val stepWithHint = PhoneControlChainStep(
            action = "click",
            element = 7,
            matchText = "保存",
            matchViewId = "btn_save",
        )
        val err = assertThrows(IllegalStateException::class.java) {
            PhoneControlPolicy.resolveChainStepTarget(dupButtonsPage, stepWithHint, isFirstStep = false)
        }
        assertEquals("phone_chain_target_ambiguous", err.message)

        // Truncated post-step page (e.g. 152 nodes with "保存"/btn_save at head and tail, projected down below 152)
        // MUST fail closed on step 2 non-back because global uniqueness cannot be proven past the 20 KiB cap!
        val bigRaw = buildList {
            add(PhoneElement(0, listOf(0), "保存", "", "btn_save", "0 0 120 40", true, false, false, true, false, false))
            for (i in 1..150) {
                add(PhoneElement(i, listOf(i), "列表条目_$i-${"填充".repeat(28)}", "", "item_$i", "0 ${i * 10} 800 ${i * 10 + 10}", true, false, false, true, false, false))
            }
            add(PhoneElement(151, listOf(151), "保存", "", "btn_save", "0 1600 120 1640", true, false, false, true, false, false))
        }
        val truncatedProjected = projectedPage("tok-trunc", bigRaw)
        assertTrue(truncatedProjected.truncated)
        assertTrue(truncatedProjected.elements.size < bigRaw.size)
        val truncErr = assertThrows(IllegalStateException::class.java) {
            PhoneControlPolicy.resolveChainStepTarget(
                truncatedProjected,
                PhoneControlChainStep(action = "click", matchText = "保存", matchViewId = "btn_save"),
                isFirstStep = false,
            )
        }
        assertEquals("phone_chain_truncated_page_read_again", truncErr.message)
        // `back` on a truncated page does not target an element and remains allowed.
        assertNull(
            PhoneControlPolicy.resolveChainStepTarget(
                truncatedProjected,
                PhoneControlChainStep(action = "back"),
                isFirstStep = false,
            )
        )
    }

    @Test fun chainRequiresIdentityOnLaterStepsNeverReturnsStalePageAndExposesValidStepsSchema() = runTest {
        var now = 1_000L
        var foregroundPkg = pkg
        var tokenCounter = 0
        val dispatched = mutableListOf<String>()

        val backend = object : PhoneControlBackend {
            override fun page(allowed: Set<String>, phase: String): PhonePage {
                PhoneControlPolicy.requireAllowedPackage(foregroundPkg, allowed, hostPkg, phase)
                tokenCounter++
                return projectedPage("t-$tokenCounter", baseElements(), at = now, packageName = foregroundPkg)
            }

            override fun actDispatch(
                page: PhonePage,
                token: String,
                allowed: Set<String>,
                action: String,
                id: Int,
                text: String,
                allowDynamicPage: Boolean,
            ): PhoneActionDispatchResult {
                val live = page(allowed, "before_$action")
                PhoneControlPolicy.validateForAction(page, token, live, allowed, now, action, id, allowDynamicPage)
                dispatched += "$action:$id:$text"
                if (action == "click" && id == 7) {
                    // Simulate leaving allowlist after step 2 clicks save!
                    foregroundPkg = "com.android.settings"
                }
                return PhoneActionDispatchResult(accepted = true)
            }
        }
        val host = PhoneControlHost(
            owner = "assistant-c",
            conversation = UUID.randomUUID().toString(),
            hostPackageName = hostPkg,
            enabledProvider = { true },
            grantsProvider = { setOf(pkg) },
            backendProvider = { backend },
            isKeyguardLocked = { false },
            clock = { now },
            settleDelay = { now += it },
            executionDispatcher = Dispatchers.Unconfined,
        )
        val tool = host.tool()

        // 1. Verify steps JSON Schema includes items.properties so strict providers accept chain schema.
        val schemaObj = tool.parameters() as me.rerere.ai.core.InputSchema.Obj
        val stepsSchema = schemaObj.properties["steps"]!!.jsonObject
        val itemsSchema = stepsSchema["items"]!!.jsonObject
        assertEquals("object", itemsSchema["type"]!!.jsonPrimitive.content)
        val itemProps = itemsSchema["properties"]!!.jsonObject
        assertTrue(setOf("action", "element", "match_text", "match_view_id", "text", "wait_ms").all { it in itemProps })

        val tok1 = decode(tool.execute(buildJsonObject { put("action", "read") }))["result"]!!
            .jsonObject["page"]!!.jsonObject["token"]!!.jsonPrimitive.content

        // 2. Step 2 with bare element (missing match_text & match_view_id) fails closed immediately.
        val bareLaterStep = decode(tool.execute(buildJsonObject {
            put("action", "chain")
            put("token", tok1)
            put("steps", buildJsonArray {
                add(buildJsonObject { put("action", "input"); put("element", 6); put("text", "hi") })
                add(buildJsonObject { put("action", "click"); put("element", 7) })
            })
        }))
        assertFalse(bareLaterStep["ok"]!!.jsonPrimitive.boolean)
        assertEquals("phone_chain_identity_required", bareLaterStep["code"]!!.jsonPrimitive.content)
        assertTrue(dispatched.isEmpty())

        // 3. Step 2 leaves allowlist -> ok=false, page_refreshed=false, page=null (NEVER returns step 1's stale page!).
        val leftAllowlist = decode(tool.execute(buildJsonObject {
            put("action", "chain")
            put("token", tok1)
            put("steps", buildJsonArray {
                add(buildJsonObject { put("action", "input"); put("element", 6); put("text", "hi") })
                add(buildJsonObject { put("action", "click"); put("match_view_id", "btn_save") })
            })
        }))
        assertFalse(leftAllowlist["ok"]!!.jsonPrimitive.boolean)
        assertEquals("phone_app_not_allowed", leftAllowlist["code"]!!.jsonPrimitive.content)
        assertFalse(leftAllowlist["page_refreshed"]!!.jsonPrimitive.boolean)
        assertNull(leftAllowlist["page"])

        // 4. Chain with include_page=false clears lease and NEVER revives step 1's token!
        foregroundPkg = pkg
        val tok2 = decode(tool.execute(buildJsonObject { put("action", "read") }))["result"]!!
            .jsonObject["page"]!!.jsonObject["token"]!!.jsonPrimitive.content
        val noPageChain = decode(tool.execute(buildJsonObject {
            put("action", "chain")
            put("token", tok2)
            put("include_page", false)
            put("steps", buildJsonArray {
                add(buildJsonObject { put("action", "input"); put("element", 6); put("text", "a") })
                add(buildJsonObject { put("action", "input"); put("match_view_id", "et_body"); put("text", "b") })
            })
        }))
        assertTrue(noPageChain["ok"]!!.jsonPrimitive.boolean)
        val noPageResult = noPageChain["result"]!!.jsonObject
        assertFalse(noPageResult["page_refreshed"]!!.jsonPrimitive.boolean)
        assertNull(noPageResult["page"])

        val reuseAttempt = decode(tool.execute(buildJsonObject {
            put("action", "click")
            put("token", tok2)
            put("element", 7)
        }))
        assertFalse(reuseAttempt["ok"]!!.jsonPrimitive.boolean)
        assertEquals("phone_read_required", reuseAttempt["code"]!!.jsonPrimitive.content)
    }

    @Test fun chainMidTruncatedPageReturnsExplicitTruncatedReadAgainGuidance() = runTest {
        var now = 1_000L
        var stepDone = false
        var tokenCounter = 0
        val bigRaw = buildList {
            add(PhoneElement(0, listOf(0), "保存", "", "btn_save", "0 0 120 40", true, false, false, true, false, false))
            for (i in 1..150) {
                add(PhoneElement(i, listOf(i), "列表条目_$i-${"填充".repeat(28)}", "", "item_$i", "0 ${i * 10} 800 ${i * 10 + 10}", true, false, false, true, false, false))
            }
            add(PhoneElement(151, listOf(151), "保存", "", "btn_save", "0 1600 120 1640", true, false, false, true, false, false))
        }
        val backend = object : PhoneControlBackend {
            override fun page(allowed: Set<String>, phase: String): PhonePage {
                tokenCounter++
                return projectedPage("t-$tokenCounter", if (!stepDone) baseElements() else bigRaw, at = now)
            }
            override fun actDispatch(
                page: PhonePage, token: String, allowed: Set<String>, action: String, id: Int, text: String, allowDynamicPage: Boolean,
            ): PhoneActionDispatchResult {
                stepDone = true
                return PhoneActionDispatchResult(accepted = true)
            }
        }
        val host = PhoneControlHost(
            owner = "assistant-d",
            conversation = UUID.randomUUID().toString(),
            hostPackageName = hostPkg,
            enabledProvider = { true },
            grantsProvider = { setOf(pkg) },
            backendProvider = { backend },
            isKeyguardLocked = { false },
            clock = { now },
            settleDelay = { now += it },
            executionDispatcher = Dispatchers.Unconfined,
        )
        val tool = host.tool()
        val tok = decode(tool.execute(buildJsonObject { put("action", "read") }))["result"]!!
            .jsonObject["page"]!!.jsonObject["token"]!!.jsonPrimitive.content

        val res = decode(tool.execute(buildJsonObject {
            put("action", "chain")
            put("token", tok)
            put("steps", buildJsonArray {
                add(buildJsonObject { put("action", "input"); put("element", 6); put("text", "hi") })
                add(buildJsonObject { put("action", "click"); put("match_text", "保存"); put("match_view_id", "btn_save") })
            })
        }))
        assertFalse(res["ok"]!!.jsonPrimitive.boolean)
        assertEquals("phone_chain_truncated_page_read_again", res["code"]!!.jsonPrimitive.content)
        assertEquals(2, res["failed_step"]!!.jsonPrimitive.int)
        val nextMsg = res["next"]!!.jsonPrimitive.content
        assertTrue(nextMsg, nextMsg.contains("截断") && nextMsg.contains("read"))
    }
}
