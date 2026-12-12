package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.ai.ToolRejectedBeforeExecutionException
import me.rerere.rikkahub.data.orbis.sentinel.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class OrbisSentinelToolsTest {
    @Test fun `address-only update keeps pending even for overdue once and clear follows human preference`() = runTest {
        val fixture = Fixture()
        val old = fixture.store.create(OrbisSentinelRule(id = "address-once", assistantId = AI, conversationId = OLD,
            type = OrbisSentinelType.ONCE, dueAtMs = 2_000, prompt = "用户原文", enabled = true, createdAtMs = 1_000))
        fixture.store.reserveFire(old.id, "pending-address", 2_000)
        fixture.store.stageEventText(old.id, "pending-address", "旧称呼固定正文")
        fixture.store.setHumanAddress(true, "人类全局称呼")
        val pending = fixture.store.get(old.id)!!
        val tools = fixture.tools(editRule = { _, _, _ -> error("wording must not settle pending") })
        val result = call(tools, "update", buildJsonObject { put("rule_id", old.id); put("custom_address", "单条称呼") })["rule"]!!.jsonObject
        assertEquals("单条称呼", result["effective_address"]!!.jsonPrimitive.content)
        assertEquals("rule", result["address_source"]!!.jsonPrimitive.content)
        assertEquals(pending.copy(customAddress = "单条称呼"), fixture.store.get(old.id))
        assertEquals(0, fixture.scheduleRequests)
        fixture.store.setHumanAddress(false, "人类全局称呼")
        assertEquals("单条称呼", call(tools, "read", id(old.id))["rule"]!!.jsonObject["effective_address"]!!.jsonPrimitive.content)
        fixture.store.setHumanAddress(true, "人类全局称呼")
        val cleared = call(tools, "update", buildJsonObject { put("rule_id", old.id); put("custom_address", "") })["rule"]!!.jsonObject
        assertEquals("人类全局称呼", cleared["effective_address"]!!.jsonPrimitive.content)
        assertEquals(pending, fixture.store.get(old.id))
        assertEquals(0, fixture.scheduleRequests)
    }

    @Test fun `address create supports system rules without giving permission to author facts or global preferences`() = runTest {
        val fixture = Fixture(); val tools = fixture.tools()
        val created = call(tools, "create", buildJsonObject { put("type", "geofence"); put("custom_address", "小猫") })["rule"]!!.jsonObject
        assertEquals("小猫", created["effective_address"]!!.jsonPrimitive.content)
        val before = fixture.persisted
        assertTrue(failed { call(tools, "create", buildJsonObject { put("type", "geofence"); put("prompt", "假装到达") }) } is ToolRejectedBeforeExecutionException)
        assertTrue(failed { call(tools, "update", buildJsonObject { put("rule_id", created["rule_id"]!!.jsonPrimitive.content); put("address_settings", "伪造") }) } is ToolRejectedBeforeExecutionException)
        assertEquals(before, fixture.persisted)
    }

    @Test fun `read keeps legacy failure and exposes safe stage without treating staged as accepted`() = runTest {
        val fixture = Fixture(); val rule = fixture.existing()
        fixture.store.reserveFire(rule.id, "diagnostic-event", 2_000)
        fixture.store.stageEventText(rule.id, "diagnostic-event", "synthetic fixed text")
        val diagnostic = OrbisSentinelDiagnostic(2_100, SentinelFailureStage.ACCEPT, "event_inbox_full")
        fixture.store.recordFailure(rule.id, rule.binding, "diagnostic-event", diagnostic, "observation_or_delivery_failed")
        val result = call(fixture.tools(runtimeStatus = {
            OrbisSentinelRuntimeState(true, "rule_failed_check_execution_records", diagnostic)
        }), "read", id(rule.id))
        val saved = result["rule"]!!.jsonObject
        assertEquals("observation_or_delivery_failed", saved["last_error"]!!.jsonPrimitive.content)
        assertEquals("accept", saved["last_diagnostic"]!!.jsonObject["stage"]!!.jsonPrimitive.content)
        assertEquals("event_inbox_full", saved["last_diagnostic"]!!.jsonObject["code"]!!.jsonPrimitive.content)
        val execution = result["executions"]!!.jsonArray.single().jsonObject
        assertEquals("staged", execution["status"]!!.jsonPrimitive.content)
        assertNull(execution["received_at_ms"])
        assertEquals(saved["last_diagnostic"], execution["diagnostic"])
        assertEquals("rule_failed_check_execution_records", result["runtime"]!!.jsonObject["error"]!!.jsonPrimitive.content)
        assertTrue(saved["last_diagnostic"]!!.jsonObject["note"]!!.jsonPrimitive.content.contains("staged仅固定文本"))
        assertFalse(saved["last_diagnostic"].toString().contains(rule.prompt))
    }
    @Test fun `past or current once time is rejected before persistence with clock evidence`() = runTest {
        for (due in listOf(9_999L, 10_000L)) {
            val fixture = Fixture()
            val failure = failed { call(fixture.tools(), "create",
                JsonObject(createArgs("once") + ("due_at_ms" to JsonPrimitive(due)))) }
            assertTrue(failure is ToolRejectedBeforeExecutionException)
            val reason = (failure as ToolRejectedBeforeExecutionException).publicReason
            assertTrue(reason.contains("now_ms=10000"))
            assertTrue(reason.contains("due_at_ms=$due"))
            assertTrue(reason.contains("未来"))
            assertEquals(0, fixture.writes)
            assertEquals(0, fixture.scheduleRequests)
        }
        val fixture = Fixture()
        val created = call(fixture.tools(), "create",
            JsonObject(createArgs("once") + ("timezone" to JsonPrimitive("Asia/Shanghai"))))["rule"]!!.jsonObject
        assertEquals(20_000L, created["due_at_ms"]!!.jsonPrimitive.long)
        assertEquals("1970-01-01T08:00:20+08:00[Asia/Shanghai]", created["due_at_local"]!!.jsonPrimitive.content)
    }

    @Test fun `overdue once update and resume reject before pending settlement`() = runTest {
        val fixture = Fixture()
        val original = fixture.store.create(OrbisSentinelRule(id = "overdue", assistantId = AI,
            conversationId = CURRENT, type = OrbisSentinelType.ONCE, dueAtMs = 2_000,
            prompt = "synthetic", enabled = false, createdAtMs = 1_000))
        val before = fixture.store.refresh(); val writes = fixture.writes
        val tools = fixture.tools(editRule = { _, _, _ -> error("must not settle on invalid time") })
        for ((name, args) in listOf("resume" to id(original.id), "update" to buildJsonObject {
            put("rule_id", original.id); put("enabled", true)
        })) {
            val failure = failed { call(tools, name, args) }
            assertTrue(failure is ToolRejectedBeforeExecutionException)
            assertTrue((failure as ToolRejectedBeforeExecutionException).publicReason.contains("now_ms=10000"))
        }
        assertEquals(before, fixture.store.refresh()); assertEquals(writes, fixture.writes)
        assertEquals(0, fixture.scheduleRequests)
        val renewed = call(fixture.tools(), "update", buildJsonObject {
            put("rule_id", original.id); put("enabled", true); put("due_at_ms", 30_000L)
        })["rule"]!!.jsonObject
        assertEquals(30_000L, renewed["next_due_at_ms"]!!.jsonPrimitive.long)
    }

    @Test fun `legacy once before scheduling baseline is diagnosed without replay or rewriting`() = runTest {
        val fixture = Fixture()
        fixture.store.create(OrbisSentinelRule(id = "legacy", assistantId = AI,
            conversationId = CURRENT, type = OrbisSentinelType.ONCE, dueAtMs = 1_000,
            prompt = "synthetic", enabled = true, createdAtMs = 2_000))
        val before = fixture.store.refresh(); val writes = fixture.writes
        val tools = fixture.tools()
        val listed = call(tools, "list")["rules"]!!.jsonArray.single().jsonObject
        val read = call(tools, "read", id("legacy"))["rule"]!!.jsonObject
        for (rule in listOf(listed, read)) {
            assertEquals("expired_without_replay", rule["schedule_status"]!!.jsonPrimitive.content)
            assertEquals(JsonNull, rule["next_due_at_ms"])
            assertTrue(rule["next_due_note"]!!.jsonPrimitive.content.contains("早于"))
        }
        assertEquals(before, fixture.store.refresh()); assertEquals(writes, fixture.writes)
        assertTrue(fixture.store.executions().isEmpty()); assertEquals(0, fixture.scheduleRequests)
    }

    @Test fun `already accepted once is not relabelled expired by a later human resume`() = runTest {
        val fixture = Fixture()
        val rule = fixture.store.create(OrbisSentinelRule(id = "accepted", assistantId = AI,
            conversationId = CURRENT, type = OrbisSentinelType.ONCE, dueAtMs = 2_000,
            prompt = "synthetic", enabled = true, createdAtMs = 1_000))
        fixture.store.reserveFire(rule.id, "synthetic-event", 2_000)
        fixture.store.stageEventText(rule.id, "synthetic-event", "synthetic")
        fixture.store.completeFire(rule.id, "synthetic-event", 2_001)
        fixture.store.setHumanEnabled(false, 3_000)
        fixture.store.setHumanEnabled(true, 4_000)
        val before = fixture.store.refresh()
        val result = call(fixture.tools(), "read", id(rule.id))["rule"]!!.jsonObject
        assertEquals("accepted", result["schedule_status"]!!.jsonPrimitive.content)
        assertFalse(result["next_due_note"]!!.jsonPrimitive.content.contains("已过期"))
        assertEquals(before, fixture.store.refresh())
    }

    @Test fun `new window create uses live host ID while old rule remains explicitly unavailable`() = runTest {
        val fixture = Fixture()
        fixture.existing()
        val tools = fixture.tools(targetAvailable = { it.conversationId == CURRENT })
        val before = fixture.writes
        val list = call(tools, "list")
        assertEquals(CURRENT, list["current_conversation_id"]!!.jsonPrimitive.content)
        val old = list["rules"]!!.jsonArray.single().jsonObject
        assertEquals(OLD, old["conversation_id"]!!.jsonPrimitive.content)
        assertEquals("unavailable", old["target_status"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, old["next_due_at_ms"])
        assertFalse(old["bound_to_current_conversation"]!!.jsonPrimitive.boolean)
        assertEquals(before, fixture.writes)
        val created = call(tools, "create", createArgs("once"))["rule"]!!.jsonObject
        assertEquals(CURRENT, created["conversation_id"]!!.jsonPrimitive.content)
        assertEquals("available", created["target_status"]!!.jsonPrimitive.content)
        assertEquals(OLD, fixture.store.get("own-rule")!!.conversationId)
    }

    @Test fun `deleted or unreadable invoking window rejects writes before scheduling`() = runTest {
        for (unreadable in listOf(false, true)) {
            val fixture = Fixture(); fixture.existing()
            val before = fixture.writes
            val tools = fixture.tools(targetAvailable = { if (unreadable) error("storage unavailable") else false })
            for ((name, args) in listOf("create" to createArgs("once"), "rebind" to id("own-rule"))) {
                assertTrue(failed { call(tools, name, args) } is ToolRejectedBeforeExecutionException)
            }
            val read = call(tools, "read", id("own-rule"))["rule"]!!.jsonObject
            assertEquals(if (unreadable) "unknown" else "unavailable", read["target_status"]!!.jsonPrimitive.content)
            assertEquals(before, fixture.writes)
            assertEquals(0, fixture.scheduleRequests)
        }
    }

    @Test fun `explicit rebind settles old pending work and preserves prompt history and human master`() = runTest {
        val fixture = Fixture(); val original = fixture.existing()
        fixture.store.reserveFire(original.id, "old-pending", 2_000)
        fixture.store.setHumanEnabled(false, 3_000)
        var settled = 0
        val tools = fixture.tools(targetAvailable = { it.conversationId == CURRENT }, editRule = { id, expected, edit ->
            assertEquals(original.binding, expected)
            fixture.store.abandonPending(id, "old-pending", 4_000, "pending_cancelled_without_replay")
            settled++; edit()
        })
        val result = call(tools, "rebind", id(original.id))
        val rebound = fixture.store.get(original.id)!!
        assertEquals(1, settled)
        assertEquals(original.prompt, rebound.prompt)
        assertEquals(original.enabled, rebound.enabled)
        assertEquals(CURRENT, rebound.conversationId)
        assertEquals(fixture.now, rebound.scheduleSinceMs)
        assertNull(rebound.pendingEventId)
        assertFalse(result["human_master_enabled"]!!.jsonPrimitive.boolean)
        assertEquals(OLD, fixture.store.executions().single().conversationId)
        assertEquals(OrbisSentinelExecutionStatus.CANCELLED, fixture.store.executions().single().status)
    }

    @Test fun `same target rebind is idempotent and never settles an existing pending event`() = runTest {
        val fixture = Fixture(); val original = fixture.existing(window = CURRENT)
        fixture.store.reserveFire(original.id, "pending", 2_000)
        val before = fixture.store.refresh(); val writes = fixture.writes
        call(fixture.tools(editRule = { _, _, _ -> error("must not settle same binding") }), "rebind", id(original.id))
        assertEquals(before, fixture.store.refresh())
        assertEquals(writes, fixture.writes)
    }

    @Test fun `rebind cannot target another assistant arbitrary window or plugin rule`() = runTest {
        val fixture = Fixture()
        fixture.existing(assistant = OTHER)
        val pluginRule = fixture.store.create(OrbisSentinelRule(id = "plugin", assistantId = AI,
            conversationId = OLD, type = OrbisSentinelType.ONCE, dueAtMs = 20_000,
            prompt = "private plugin", plugin = OrbisSentinelPlugin("plugin", "hash", "wake")))
        val before = fixture.store.refresh()
        val tools = fixture.tools(editRule = { _, _, _ -> error("must reject before edit") })
        for (args in listOf(id("own-rule"), id(pluginRule.id), buildJsonObject {
            put("rule_id", "own-rule"); put("conversation_id", CURRENT)
        })) assertTrue(failed { call(tools, "rebind", args) } is ToolRejectedBeforeExecutionException)
        assertEquals(before, fixture.store.refresh())
        assertEquals(0, fixture.scheduleRequests)
    }

    @Test fun `repeated creates and updates do not mutate the sentinel catalog`() = runTest {
        val fixture = Fixture()
        fun catalog() = fixture.tools().map { Triple(it.name, it.description, it.parameters()) }
        val initial = catalog()
        repeat(12) { step ->
            val created = call(fixture.tools(), "create", createArgs("once", "synthetic $step"))
            val id = created.getValue("rule").jsonObject.getValue("rule_id").jsonPrimitive.content
            call(fixture.tools(), "update", buildJsonObject { put("rule_id", id); put("prompt", "updated $step") })
            assertEquals(initial, catalog())
        }
        assertEquals(12, fixture.store.list().size)
    }
    @Test fun `invalid once union fields reject before execution but saved rules are never labelled unexecuted`() = runTest {
        val fixture = Fixture()
        for (extra in listOf("\"duration_seconds\":1", "\"duration_seconds\":0.001", "\"quiet_enabled\":false", "\"app_package\":\"\"")) {
            val raw = Json.parseToJsonElement("""{"type":"once","due_at_ms":20000,"prompt":"test",$extra}""").jsonObject
            val rejected = failed { call(fixture.tools(), "create", raw) }
            assertTrue(rejected is ToolRejectedBeforeExecutionException)
            val reason = (rejected as ToolRejectedBeforeExecutionException).publicReason
            assertTrue(reason.contains("本次未写入或预约"))
            assertTrue(reason.contains("due_at_ms（未来Unix毫秒）"))
        }
        assertEquals(0, fixture.writes); assertEquals(0, fixture.scheduleRequests)
        val schedulingFailure = call(fixture.tools(onChanged = { error("synthetic scheduling failure") }), "create", createArgs("once"))
        assertTrue(schedulingFailure["saved"]!!.jsonPrimitive.boolean)
        assertFalse(schedulingFailure["runtime_reschedule_requested"]!!.jsonPrimitive.boolean)
        assertTrue(fixture.writes > 0)
        var persisted: String? = null
        var writes = 0
        val uncertainStore = OrbisSentinelRuleStore(read = { persisted }, write = {
            persisted = it; writes++; throw java.io.IOException("synthetic failure after commit")
        }, lock = Any())
        val afterCommit = failed { call(createOrbisSentinelTools(uncertainStore, AI, CURRENT, now = { 10_000L }),
            "create", createArgs("once")) }
        assertFalse(afterCommit is ToolRejectedBeforeExecutionException)
        assertEquals(1, writes)
        assertEquals(1, uncertainStore.list().size)
    }
    private class Fixture {
        var persisted: String? = null
        var writes = 0
        var scheduleRequests = 0
        var now = 10_000L
        val store = OrbisSentinelRuleStore(read = { persisted }, write = { persisted = it; writes++ }, lock = Any())
        fun tools(assistant: String = AI, conversation: String = CURRENT,
            onChanged: () -> Unit = { scheduleRequests++ },
            editRule: suspend (String, OrbisSentinelBinding, () -> OrbisSentinelRule?) -> OrbisSentinelRule? = { _, _, edit -> edit() },
            runtimeStatus: () -> OrbisSentinelRuntimeState? = { null },
            targetAvailable: suspend (OrbisSentinelBinding) -> Boolean = { true }) =
            createOrbisSentinelTools(store, assistant, conversation, onChanged = onChanged, now = { now },
                editRule = editRule, runtimeStatus = runtimeStatus, targetAvailable = targetAvailable)
        fun existing(id: String = "own-rule", assistant: String = AI, window: String = OLD) =
            store.create(OrbisSentinelRule(id = id, assistantId = assistant, conversationId = window,
                type = OrbisSentinelType.CHAT_IDLE, prompt = "private raw $id", enabled = true,
                thresholdMs = 120_000L, createdAtMs = 1_000L))
    }

    private suspend fun call(tools: List<Tool>, short: String, args: JsonObject = buildJsonObject {}): JsonObject {
        val parts = tools.single { it.name == "orbis_sentinel_$short" }.execute(args)
        assertEquals(1, parts.size)
        return Json.parseToJsonElement((parts.single() as UIMessagePart.Text).text).jsonObject
    }
    private suspend fun failed(block: suspend () -> Unit): Exception = try {
        block(); throw AssertionError("Expected operation to fail")
    } catch (failure: Exception) { failure }
    private fun id(value: String) = buildJsonObject { put("rule_id", value) }
    private fun createArgs(type: String = "chat_idle", prompt: String = "  原文（不改）\nsecond line  ") = buildJsonObject {
        put("type", type); put("prompt", prompt)
        if (type == "once") put("due_at_ms", 20_000L) else put("duration_seconds", 120)
        if (type == "app_usage") put("app_package", "test.synthetic.app")
    }

    @Test fun `factory exposes rule tools and explicit rebind without opening side effects`() {
        val fixture = Fixture()
        val tools = fixture.tools()
        assertEquals(setOf("guide", "list", "read", "create", "update", "pause", "resume", "delete", "rebind"),
            tools.map { it.name.removePrefix("orbis_sentinel_") }.toSet())
        tools.forEach {
            assertFalse(it.needsApproval(buildJsonObject {}))
            assertFalse(it.requiresFreshApproval(buildJsonObject {}))
            val keys = (it.parameters() as InputSchema.Obj).properties.keys
            assertFalse(keys.contains("assistant_id"))
            assertFalse(keys.contains("conversation_id"))
            assertFalse(keys.contains("human_master_enabled"))
        }
        assertEquals(0, fixture.writes)
        assertEquals(0, fixture.scheduleRequests)
    }

    private fun assertPortableProbabilitySchema(schema: JsonObject) {
        val probability = schema["properties"]!!.jsonObject["probability_percent"]!!.jsonObject
        assertEquals("integer", probability["type"]!!.jsonPrimitive.content)
        assertEquals(10, probability["minimum"]!!.jsonPrimitive.int)
        assertEquals(100, probability["maximum"]!!.jsonPrimitive.int)
        assertFalse("Numeric enums must not reach Google-converting relays", probability.containsKey("enum"))
        assertTrue(probability["description"]!!.jsonPrimitive.content.contains("10、30、50、70、90、100"))
    }

    @Test fun `create and update declare integer probability without numeric wire enums`() {
        val fixture = Fixture()
        fixture.tools().filter { it.name in setOf("orbis_sentinel_create", "orbis_sentinel_update") }.forEach { tool ->
            val schema = tool.parameters() as InputSchema.Obj
            assertPortableProbabilitySchema(buildJsonObject { put("properties", schema.properties) })
            assertFalse(schema.required.orEmpty().contains("probability_percent"))
        }
        assertEquals(0, fixture.writes)
    }

    @Test fun `ordinary chat sends real create and update schemas safely through OpenAI and Google builders`() {
        val fixture = Fixture()
        val tools = fixture.tools().filter { it.name in setOf("orbis_sentinel_create", "orbis_sentinel_update") }
        assertEquals(2, tools.size)
        val params = TextGenerationParams(
            model = Model(modelId = "gemini-test", abilities = listOf(ModelAbility.TOOL)), tools = tools,
        )
        val messages = listOf(UIMessage.user("hello"))
        val client = OkHttpClient()
        val openAiMethod = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest", List::class.java, TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java, Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val openAiBody = openAiMethod.invoke(
            ChatCompletionsAPI(client, KeyRoulette.default()), messages, params,
            ProviderSetting.OpenAI(baseUrl = "https://relay.invalid/v1"), false,
        ) as JsonObject
        val openAiFunctions = openAiBody["tools"]!!.jsonArray.map { it.jsonObject["function"]!!.jsonObject }
        assertEquals(tools.map { it.name }, openAiFunctions.map { it["name"]!!.jsonPrimitive.content })
        openAiFunctions.forEach { assertPortableProbabilitySchema(it["parameters"]!!.jsonObject) }

        val googleMethod = GoogleProvider::class.java.getDeclaredMethod(
            "buildCompletionRequestBody", List::class.java, TextGenerationParams::class.java,
        ).apply { isAccessible = true }
        val googleBody = googleMethod.invoke(GoogleProvider(client), messages, params) as JsonObject
        val googleFunctions = googleBody["tools"]!!.jsonArray.single().jsonObject["functionDeclarations"]!!.jsonArray
        assertEquals(tools.map { it.name }, googleFunctions.map { it.jsonObject["name"]!!.jsonPrimitive.content })
        googleFunctions.forEach { assertPortableProbabilitySchema(it.jsonObject["parameters"]!!.jsonObject) }
        assertEquals(0, fixture.writes)
        assertEquals(0, fixture.scheduleRequests)
    }

    @Test fun `create enables own rule by default while preserving a disabled human master and exact prompt`() = runTest {
        val fixture = Fixture()
        fixture.store.setHumanEnabled(false, 2_000L)
        val args = createArgs()
        val result = call(fixture.tools(), "create", args)
        val stored = fixture.store.list().single()
        assertTrue(stored.enabled)
        assertFalse(fixture.store.refresh().enabled)
        assertEquals(AI, stored.assistantId)
        assertEquals(CURRENT, stored.conversationId)
        assertEquals(args["prompt"]!!.jsonPrimitive.content, stored.prompt)
        assertEquals(stored.prompt, result["rule"]!!.jsonObject["prompt"]!!.jsonPrimitive.content)
        assertFalse(result["human_master_enabled"]!!.jsonPrimitive.boolean)
        assertTrue(result["runtime_reschedule_requested"]!!.jsonPrimitive.boolean)
        assertEquals(1, fixture.scheduleRequests)
    }

    @Test fun `all five trigger types map conditions without unused condition fields`() = runTest {
        listOf("once", "interval", "chat_idle", "chat_left", "app_usage").forEach { type ->
            val fixture = Fixture()
            call(fixture.tools(), "create", createArgs(type))
            val rule = fixture.store.list().single()
            assertEquals(type, rule.type.name.lowercase())
            assertEquals(if (type == "once") 20_000L else null, rule.dueAtMs)
            assertEquals(if (type == "interval") 120_000L else null, rule.intervalMs)
            assertEquals(if (type in listOf("chat_idle", "chat_left", "app_usage")) 120_000L else null, rule.thresholdMs)
            assertEquals(if (type == "app_usage") "test.synthetic.app" else null, rule.appPackage)
        }
    }

    @Test fun `create can explicitly pause rule and configure observation notifications cooldown and rearm`() = runTest {
        val fixture = Fixture()
        call(fixture.tools(), "create", JsonObject(createArgs() + buildJsonObject {
            put("enabled", false); put("action", "screenshot"); put("notification_level", "strong")
            put("cooldown_seconds", 0.25); put("rearm", "after_cooldown")
        }))
        val rule = fixture.store.list().single()
        assertFalse(rule.enabled)
        assertEquals(OrbisSentinelAction.SCREENSHOT, rule.action)
        assertEquals(OrbisSentinelNotificationLevel.STRONG, rule.notificationLevel)
        assertEquals(250L, rule.cooldownMs)
        assertEquals(OrbisSentinelRearm.AFTER_COOLDOWN, rule.rearm)
    }

    @Test fun `list crosses own windows paginates and omits prompt and other assistant data`() = runTest {
        val fixture = Fixture()
        fixture.existing("own-old", window = OLD)
        fixture.existing("own-current", window = CURRENT)
        fixture.existing("foreign", assistant = OTHER)
        val writes = fixture.writes
        val tools = fixture.tools()
        val result = call(tools, "list")
        val rules = result["rules"]!!.jsonArray
        assertEquals(2, rules.size)
        assertEquals(setOf(OLD, CURRENT), rules.map { it.jsonObject["conversation_id"]!!.jsonPrimitive.content }.toSet())
        assertFalse(result.toString().contains("foreign"))
        assertTrue(rules.none { it.jsonObject.containsKey("prompt") })
        val page = call(tools, "list", buildJsonObject { put("offset", 1); put("limit", 1) })
        assertEquals(1, page["rules"]!!.jsonArray.size)
        assertEquals(2, page["next_offset"]!!.jsonPrimitive.int)
        assertEquals(writes, fixture.writes)
        assertEquals(0, fixture.scheduleRequests)
    }

    @Test fun `foreign known id and unknown id refuse read identically without disclosing original prompt`() = runTest {
        val fixture = Fixture()
        fixture.existing("foreign", assistant = OTHER)
        val tools = fixture.tools()
        val foreign = failed { call(tools, "read", id("foreign")) }
        val missing = failed { call(tools, "read", id("missing")) }
        assertEquals(missing.message, foreign.message)
        assertFalse(foreign.message.orEmpty().contains("private raw"))
    }

    @Test fun `foreign rule mutations refuse before the atomic edit callback`() = runTest {
        val fixture = Fixture()
        fixture.existing("foreign", assistant = OTHER)
        val before = fixture.persisted
        var callbacks = 0
        val tools = fixture.tools(editRule = { _, _, action -> callbacks++; action() })
        listOf("update", "pause", "resume", "delete").forEach { name ->
            val args = if (name == "update") buildJsonObject { put("rule_id", "foreign"); put("prompt", "replacement") } else id("foreign")
            assertTrue(failed { call(tools, name, args) } is ToolRejectedBeforeExecutionException)
        }
        assertEquals(0, callbacks)
        assertEquals(before, fixture.persisted)
    }

    @Test fun `caller cannot pass any master or identity mutation as a rule argument`() = runTest {
        val fixture = Fixture()
        fixture.existing()
        val before = fixture.persisted
        val tools = fixture.tools()
        listOf("assistant_id", "conversation_id", "human_master_enabled", "master_enabled", "runtime_state").forEach { forbidden ->
            failed { call(tools, "create", JsonObject(createArgs() + (forbidden to JsonPrimitive("forged")))) }
            failed { call(tools, "update", buildJsonObject { put("rule_id", "own-rule"); put(forbidden, true) }) }
        }
        assertEquals(before, fixture.persisted)
        assertEquals(0, fixture.scheduleRequests)
    }

    @Test fun `update from new window keeps old fixed target and does not trim prompt`() = runTest {
        val fixture = Fixture()
        val initial = fixture.existing()
        val prompt = "  不代笔\n  [保持空格]  "
        call(fixture.tools(conversation = CURRENT), "update", buildJsonObject {
            put("rule_id", initial.id); put("prompt", prompt); put("duration_seconds", 180); put("action", "device_context")
        })
        val updated = fixture.store.get(initial.id)!!
        assertEquals(initial.binding, updated.binding)
        assertEquals(prompt, updated.prompt)
        assertEquals(180_000L, updated.thresholdMs)
        assertEquals(OrbisSentinelAction.DEVICE_CONTEXT, updated.action)
        assertEquals(initial.createdAtMs, updated.createdAtMs)
        assertEquals(fixture.now, updated.updatedAtMs)
    }

    @Test fun `changing type requires new compatible conditions and clears obsolete fields`() = runTest {
        val fixture = Fixture()
        fixture.existing()
        val tools = fixture.tools()
        failed { call(tools, "update", buildJsonObject { put("rule_id", "own-rule"); put("type", "interval") }) }
        call(tools, "update", buildJsonObject { put("rule_id", "own-rule"); put("type", "once"); put("due_at_ms", 40_000L) })
        val result = fixture.store.get("own-rule")!!
        assertEquals(OrbisSentinelType.ONCE, result.type)
        assertEquals(40_000L, result.dueAtMs)
        assertNull(result.intervalMs)
        assertNull(result.thresholdMs)
        assertNull(result.appPackage)
    }

    @Test fun `malformed values never write a rule or request service execution`() = runTest {
        val fixture = Fixture()
        val tools = fixture.tools()
        val invalid = listOf(
            createArgs(prompt = "   "),
            JsonObject(createArgs() - "duration_seconds"),
            JsonObject(createArgs() + ("duration_seconds" to JsonPrimitive(0))),
            JsonObject(createArgs() + ("duration_seconds" to JsonPrimitive(0.0001))),
            JsonObject(createArgs() + ("duration_seconds" to JsonPrimitive(Long.MAX_VALUE))),
            JsonObject(createArgs() + ("type" to JsonPrimitive("unknown"))),
            JsonObject(createArgs() + ("action" to JsonPrimitive("shell"))),
            JsonObject(createArgs() + ("enabled" to JsonPrimitive("false"))),
            JsonObject(createArgs() + ("due_at_ms" to JsonPrimitive(20_000L))),
            JsonObject(createArgs("once") + ("due_at_ms" to JsonPrimitive(-1))),
            JsonObject(createArgs("app_usage") + ("app_package" to JsonPrimitive("../bad"))),
        )
        invalid.forEach { failed { call(tools, "create", it) } }
        assertEquals(0, fixture.writes)
        assertEquals(0, fixture.scheduleRequests)
    }

    @Test fun `malformed update is rejected before any pending event can be settled`() = runTest {
        val fixture = Fixture()
        fixture.existing()
        fixture.store.reserveFire("own-rule", "pending:1", fixture.now)
        val before = fixture.persisted
        var callbacks = 0
        val tools = fixture.tools(editRule = { _, _, action -> callbacks++; action() })
        val failure = failed { call(tools, "update", buildJsonObject { put("rule_id", "own-rule"); put("prompt", "") }) }
        assertTrue(failure is ToolRejectedBeforeExecutionException)
        assertEquals(0, callbacks)
        assertEquals(before, fixture.persisted)
    }

    @Test fun `update of a deleted own rule is rejected before edit write or reschedule`() = runTest {
        val fixture = Fixture()
        var callbacks = 0
        val tools = fixture.tools(editRule = { _, _, action -> callbacks++; action() })
        call(tools, "create", buildJsonObject { put("type", "night_usage") })
        val ruleId = fixture.store.list().single().id
        call(tools, "delete", id(ruleId))
        assertNull(fixture.store.get(ruleId))

        // Isolate the attempted update from the expected create/delete effects above.
        fixture.writes = 0
        fixture.scheduleRequests = 0
        callbacks = 0
        val failure = failed {
            call(tools, "update", buildJsonObject {
                put("rule_id", ruleId)
                put("window_start_local", "23:30")
                put("window_end_local", "07:30")
            })
        }

        assertTrue(failure is ToolRejectedBeforeExecutionException)
        val rejection = failure as ToolRejectedBeforeExecutionException
        assertEquals(
            "该哨兵不存在或不属于当前 AI；未修改任何配置。",
            rejection.publicReason,
        )
        assertFalse(rejection.publicReason.contains(ruleId))
        assertEquals(0, callbacks)
        assertEquals(0, fixture.writes)
        assertEquals(0, fixture.scheduleRequests)
        assertNull(fixture.store.get(ruleId))
    }

    @Test fun `night usage update accepts reported cross midnight window and persists once`() = runTest {
        val fixture = Fixture()
        call(fixture.tools(), "create", buildJsonObject { put("type", "night_usage") })
        val ruleId = fixture.store.list().single().id
        val writesBefore = fixture.writes
        val schedulesBefore = fixture.scheduleRequests

        val result = call(fixture.tools(), "update", buildJsonObject {
            put("rule_id", ruleId)
            put("window_start_local", "23:30")
            put("window_end_local", "07:30")
        })

        val updated = fixture.store.get(ruleId)!!
        assertEquals("23:30", updated.windowStartLocal)
        assertEquals("07:30", updated.windowEndLocal)
        assertEquals("23:30", result["rule"]!!.jsonObject["window_start_local"]!!.jsonPrimitive.content)
        assertEquals("07:30", result["rule"]!!.jsonObject["window_end_local"]!!.jsonPrimitive.content)
        assertEquals(writesBefore + 1, fixture.writes)
        assertEquals(schedulesBefore + 1, fixture.scheduleRequests)
    }

    @Test fun `unsettled pending event refuses update with readable query path and keeps original`() = runTest {
        val fixture = Fixture()
        fixture.existing()
        fixture.store.reserveFire("own-rule", "pending:1", fixture.now)
        val before = fixture.persisted
        val error = failed { call(fixture.tools(), "update", buildJsonObject { put("rule_id", "own-rule"); put("prompt", "new") }) }
        assertTrue(error.message.orEmpty().contains("orbis_sentinel_read"))
        assertEquals(before, fixture.persisted)
    }

    @Test fun `atomic callback settles old reservation and edits once without creating another occurrence`() = runTest {
        val fixture = Fixture()
        val initial = fixture.existing()
        fixture.store.reserveFire(initial.id, "pending:1", fixture.now)
        var callbacks = 0
        val tools = fixture.tools(editRule = { ruleId, binding, action ->
            callbacks++
            assertEquals(initial.binding, binding)
            val pending = fixture.store.get(ruleId)!!.pendingEventId!!
            fixture.store.abandonPending(ruleId, pending, fixture.now, "configuration_changed")
            fixture.store.rearm(ruleId, fixture.now)
            action()
        })
        call(tools, "update", buildJsonObject { put("rule_id", initial.id); put("prompt", "updated exactly") })
        assertEquals(1, callbacks)
        assertEquals("updated exactly", fixture.store.get(initial.id)!!.prompt)
        assertNull(fixture.store.get(initial.id)!!.pendingEventId)
        assertEquals(1, fixture.store.executions().size)
        assertEquals(OrbisSentinelExecutionStatus.CANCELLED, fixture.store.executions().single().status)
    }

    @Test fun `pause and resume change only selected rule and never turn on human master`() = runTest {
        val fixture = Fixture()
        val selected = fixture.existing("selected")
        val sibling = fixture.existing("sibling")
        fixture.store.setHumanEnabled(false, 3_000L)
        val tools = fixture.tools()
        call(tools, "pause", id(selected.id))
        assertFalse(fixture.store.get(selected.id)!!.enabled)
        call(tools, "resume", id(selected.id))
        assertTrue(fixture.store.get(selected.id)!!.enabled)
        assertFalse(fixture.store.refresh().enabled)
        assertEquals(sibling, fixture.store.get(sibling.id))
        assertTrue(fixture.store.executions().isEmpty())
    }

    @Test fun `deleting rule keeps execution archive readable only by its original assistant`() = runTest {
        val fixture = Fixture()
        val selected = fixture.existing()
        fixture.store.reserveFire(selected.id, "archived:1", fixture.now)
        fixture.store.stageEventText(selected.id, "archived:1", selected.prompt)
        fixture.store.completeFire(selected.id, "archived:1", fixture.now + 1)
        val tools = fixture.tools()
        call(tools, "delete", id(selected.id))
        assertNull(fixture.store.get(selected.id))
        val archive = call(tools, "read", id(selected.id))
        assertTrue(archive["rule_deleted"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, archive["rule"])
        assertEquals("archived:1", archive["executions"]!!.jsonArray.single().jsonObject["event_id"]!!.jsonPrimitive.content)
        failed { call(fixture.tools(assistant = OTHER), "read", id(selected.id)) }
        assertTrue(call(tools, "list")["rules"]!!.jsonArray.isEmpty())
    }

    @Test fun `saved rule survives a scheduling exception and reply does not falsely report running`() = runTest {
        val fixture = Fixture()
        val result = call(fixture.tools(onChanged = { error("synthetic_start_blocked") }), "create", createArgs())
        assertTrue(result["saved"]!!.jsonPrimitive.boolean)
        assertFalse(result["runtime_reschedule_requested"]!!.jsonPrimitive.boolean)
        assertEquals(1, fixture.store.list().size)
        assertFalse(result["runtime"]!!.jsonObject["status_known"]!!.jsonPrimitive.boolean)
        assertFalse(result["runtime"]!!.jsonObject.containsKey("running"))
        assertFalse(result.containsKey("runtime_reschedule_confirmed"))
    }

    @Test fun `runtime failure remains visible even when reschedule call itself returned normally`() = runTest {
        val fixture = Fixture()
        val tools = fixture.tools(runtimeStatus = { OrbisSentinelRuntimeState(false, "background_start_not_allowed") })
        val result = call(tools, "create", createArgs())
        assertTrue(result["runtime_reschedule_requested"]!!.jsonPrimitive.boolean)
        val runtime = result["runtime"]!!.jsonObject
        assertTrue(runtime["status_known"]!!.jsonPrimitive.boolean)
        assertFalse(runtime["running"]!!.jsonPrimitive.boolean)
        assertEquals("background_start_not_allowed", runtime["error"]!!.jsonPrimitive.content)
        assertEquals(runtime, call(tools, "list")["runtime"])
    }

    @Test fun `read execution pagination is scoped preserves exact prompt and does not mutate`() = runTest {
        val fixture = Fixture()
        val selected = fixture.existing()
        listOf("event:1", "event:2", "event:3").forEachIndexed { index, event ->
            val time = fixture.now + index * 100_000L
            fixture.store.reserveFire(selected.id, event, time)
            fixture.store.stageEventText(selected.id, event, selected.prompt)
            fixture.store.completeFire(selected.id, event, time + 1)
            fixture.store.rearm(selected.id, time + 2)
        }
        val writes = fixture.writes
        val result = call(fixture.tools(), "read", buildJsonObject { put("rule_id", selected.id); put("offset", 1); put("limit", 1) })
        assertEquals(selected.prompt, result["rule"]!!.jsonObject["prompt"]!!.jsonPrimitive.content)
        assertEquals(3, result["total_executions"]!!.jsonPrimitive.int)
        assertEquals("event:2", result["executions"]!!.jsonArray.single().jsonObject["event_id"]!!.jsonPrimitive.content)
        assertEquals(2, result["next_offset"]!!.jsonPrimitive.int)
        assertEquals(writes, fixture.writes)
        assertEquals(0, fixture.scheduleRequests)
    }

    @Test fun `bad host identities and bad pagination fail instead of silently choosing latest`() = runTest {
        val fixture = Fixture()
        failed { fixture.tools(assistant = "") }
        failed { fixture.tools(conversation = "not-a-uuid") }
        val tools = fixture.tools()
        failed { call(tools, "list", buildJsonObject { put("offset", -1) }) }
        failed { call(tools, "list", buildJsonObject { put("limit", 51) }) }
        assertEquals(0, fixture.writes)
    }

    @Test fun `guide covers every type with directly usable example and never starts observation`() = runTest {
        val fixture = Fixture()
        val guide = call(fixture.tools(), "guide")
        val entries = guide["categories"]!!.jsonArray
        assertEquals(OrbisSentinelType.entries.map { it.name.lowercase() }.toSet(), entries.map { it.jsonObject["type"]!!.jsonPrimitive.content }.toSet())
        assertTrue(guide["common"]!!.jsonPrimitive.content.contains("时区"))
        assertEquals(0, fixture.writes)
        assertEquals(0, fixture.scheduleRequests)
        entries.forEach { entry ->
            val sampleFixture = Fixture()
            val args = entry.jsonObject["create_example"]!!.jsonObject
            call(sampleFixture.tools(), "create", args)
            assertEquals(1, sampleFixture.store.list().size)
        }
    }

    @Test fun `system fact categories need only type use simple defaults and never accept authored text`() = runTest {
        listOf("screen_observation", "night_usage", "screen_on", "low_battery", "geofence").forEach { type ->
            val fixture = Fixture()
            val result = call(fixture.tools(), "create", buildJsonObject { put("type", type) })
            val rule = fixture.store.list().single()
            assertEquals("", rule.prompt)
            assertEquals(OrbisSentinelAction.WAKE, rule.action)
            assertTrue(rule.enabled)
            assertTrue(result.containsKey("usage"))
            assertEquals("system_observed_facts", result["rule"]!!.jsonObject["content_source"]!!.jsonPrimitive.content)
            val before = fixture.persisted
            failed { call(fixture.tools(), "update", buildJsonObject { put("rule_id", rule.id); put("prompt", "invented observations") }) }
            failed { call(fixture.tools(), "update", buildJsonObject { put("rule_id", rule.id); put("action", "screenshot") }) }
            assertEquals(before, fixture.persisted)
            when (type) {
                "screen_observation" -> assertEquals(1_800_000L, rule.intervalMs)
                "night_usage" -> { assertEquals(300_000L, rule.thresholdMs); assertEquals("00:00", rule.windowStartLocal); assertEquals("07:30", rule.windowEndLocal) }
                "screen_on" -> assertEquals(600_000L, rule.thresholdMs)
                "low_battery" -> assertEquals(100, rule.probabilityPercent)
            }
        }
    }

    @Test fun `agreement creates one call defaults allows opt out quiet and preserves authored escalation`() = runTest {
        val fixture = Fixture()
        val result = call(fixture.tools(), "create", buildJsonObject { put("type", "agreement"); put("prompt", "  原文  ") })
        val rule = fixture.store.list().single()
        assertEquals(1_800_000L, rule.thresholdMs)
        assertEquals(50, rule.probabilityPercent)
        assertEquals("23:30", rule.quietStartLocal)
        assertEquals("07:30", rule.quietEndLocal)
        assertEquals("  原文  ", rule.prompt)
        assertEquals(JsonNull, result["rule"]!!.jsonObject["next_due_at_ms"])
        call(fixture.tools(), "update", buildJsonObject {
            put("rule_id", rule.id); put("quiet_enabled", false); put("escalation_after", 3); put("escalation_prompt", "  留给自己的提示  ")
        })
        val updated = fixture.store.get(rule.id)!!
        assertNull(updated.quietStartLocal); assertNull(updated.quietEndLocal)
        assertEquals(3, updated.escalationAfter)
        assertEquals("  留给自己的提示  ", updated.escalationPrompt)
        call(fixture.tools(), "update", buildJsonObject { put("rule_id", rule.id); put("name", "不重开静默"); put("escalation_after", 0) })
        assertNull(fixture.store.get(rule.id)!!.quietStartLocal)
        assertNull(fixture.store.get(rule.id)!!.escalationPrompt)
    }

    @Test fun `ritual supports fixed daily and random end midnight without editing prompt`() = runTest {
        val fixture = Fixture()
        call(fixture.tools(), "create", buildJsonObject {
            put("type", "ritual"); put("name", "晚安"); put("prompt", "  晚安内容  ")
            put("daily_at_local", "23:30"); put("daily_window_end_local", "24:00"); put("timezone", "Asia/Shanghai")
        })
        val rule = fixture.store.list().single()
        assertEquals("23:30", rule.dailyAtLocal); assertEquals("24:00", rule.dailyWindowEndLocal)
        assertEquals("Asia/Shanghai", rule.timezone)
        call(fixture.tools(), "update", buildJsonObject { put("rule_id", rule.id); put("daily_window_end_local", ""); put("timezone", "") })
        assertNull(fixture.store.get(rule.id)!!.dailyWindowEndLocal)
        assertNull(fixture.store.get(rule.id)!!.timezone)
        assertEquals("  晚安内容  ", fixture.store.get(rule.id)!!.prompt)
    }

    @Test fun `invalid category settings fail before pending callback and cause no writes`() = runTest {
        val fixture = Fixture()
        call(fixture.tools(), "create", buildJsonObject { put("type", "agreement"); put("prompt", "original") })
        val rule = fixture.store.list().single()
        val before = fixture.persisted
        var callbacks = 0
        val tools = fixture.tools(editRule = { _, _, edit -> callbacks++; edit() })
        listOf(
            buildJsonObject { put("probability_percent", 20) },
            buildJsonObject { put("duration_seconds", 599) },
            buildJsonObject { put("duration_seconds", 86401) },
            buildJsonObject { put("quiet_start_local", "07:30") },
            buildJsonObject { put("escalation_after", 3) },
            buildJsonObject { put("daily_at_local", "08:00") },
            buildJsonObject { put("timezone", "made/up") },
        ).forEach { patch -> failed { call(tools, "update", JsonObject(patch + ("rule_id" to JsonPrimitive(rule.id)))) } }
        assertEquals(before, fixture.persisted)
        assertEquals(0, callbacks)
    }

    @Test fun `probability and observation options accept only documented discrete values`() = runTest {
        listOf(10,30,50,70,90,100).forEach { percent ->
            val fixture = Fixture()
            call(fixture.tools(), "create", buildJsonObject { put("type", "low_battery"); put("probability_percent", percent) })
            assertEquals(percent, fixture.store.list().single().probabilityPercent)
            call(fixture.tools(), "update", buildJsonObject {
                put("rule_id", fixture.store.list().single().id); put("probability_percent", percent)
            })
            assertEquals(percent, fixture.store.list().single().probabilityPercent)
        }
        listOf(1800,3600,5400,7200,9000,10800).forEach { seconds ->
            call(Fixture().tools(), "create", buildJsonObject { put("type", "screen_observation"); put("duration_seconds", seconds) })
        }
        listOf(1799,1801,10801).forEach { seconds ->
            val fixture = Fixture()
            failed { call(fixture.tools(), "create", buildJsonObject { put("type", "screen_observation"); put("duration_seconds", seconds) }) }
            assertEquals(0, fixture.writes)
        }
    }

    @Test fun `portable probability declaration does not relax create or update validation`() = runTest {
        val fixture = Fixture()
        call(fixture.tools(), "create", buildJsonObject { put("type", "low_battery") })
        val ruleId = fixture.store.list().single().id
        val before = fixture.persisted
        val writesBefore = fixture.writes
        val schedulesBefore = fixture.scheduleRequests
        listOf(JsonPrimitive(20), JsonPrimitive(0), JsonPrimitive(101), JsonPrimitive(50.5),
            JsonPrimitive("50"), JsonPrimitive(true), JsonNull).forEach { value ->
            failed { call(fixture.tools(), "create", buildJsonObject {
                put("type", "low_battery"); put("probability_percent", value)
            }) }
            failed { call(fixture.tools(), "update", buildJsonObject {
                put("rule_id", ruleId); put("probability_percent", value)
            }) }
        }
        assertEquals(before, fixture.persisted)
        assertEquals(writesBefore, fixture.writes)
        assertEquals(schedulesBefore, fixture.scheduleRequests)
    }

    @Test fun `changing authored rule to fact rule clears prompt and changing back requires authored content`() = runTest {
        val fixture = Fixture()
        fixture.existing()
        call(fixture.tools(), "update", buildJsonObject { put("rule_id", "own-rule"); put("type", "low_battery") })
        assertEquals("", fixture.store.get("own-rule")!!.prompt)
        failed { call(fixture.tools(), "update", buildJsonObject { put("rule_id", "own-rule"); put("type", "touch") }) }
        call(fixture.tools(), "update", buildJsonObject { put("rule_id", "own-rule"); put("type", "touch"); put("prompt", "  触摸原文  ") })
        assertEquals("  触摸原文  ", fixture.store.get("own-rule")!!.prompt)
    }

    private companion object {
        const val AI = "00000000-0000-4000-8000-000000000001"
        const val OTHER = "00000000-0000-4000-8000-000000000002"
        const val CURRENT = "00000000-0000-4000-8000-000000000003"
        const val OLD = "00000000-0000-4000-8000-000000000004"
    }
}
