package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.executeGenerationTool
import me.rerere.rikkahub.data.orbis.activities.ActivityStorage
import me.rerere.rikkahub.data.orbis.body.*
import org.junit.Assert.*
import org.junit.Test

class OrbisBodyInjectionToolTest {
    private class Fixture {
        var durable: String? = null
        var writes = 0
        val storage = object : ActivityStorage {
            override fun read() = durable
            override fun write(text: String) { durable = text; writes++ }
        }
        val repo = BodyRepository(storage) { BodyClock("fixture", 0, 1000) }
        val tool = bodyTool("chat", { true }) { repo }
        init {
            repo.define(BodyDefinition(listOf(BodyDimension("energy", "活力"),
                BodyDimension("secret", "私密维度", baseline = 37.0, isPrivate = true)),
                listOf(BodyRule("rest", mapOf("energy" to 8.0), listOf("休息"))), triggerMode = "auto"), 0, "define")
            repo.activate(1, "activate")
            repo.setRunningFromTool("chat", true, 2, "resume")
            repo.human("chat", "human", "休息", false)
        }
        suspend fun call(id: String, args: JsonObject, conversation: String? = "chat"): JsonObject = Json.parseToJsonElement(
            (executeGenerationTool(tool, args, id, "model-message", conversation).single() as UIMessagePart.Text).text).jsonObject
        fun writeArgs(action: String, field: String, value: JsonElement, revision: Long = repo.snapshot().revision) = buildJsonObject {
            put("action", action); put("expected_revision", revision); put(field, value)
        }
        suspend fun read(action: String = "injection_rules") = call("read-$action", buildJsonObject { put("action", action) })
        fun config(config: BodyInjectionConfig) = BodyRules.json.encodeToJsonElement(config)
        fun rule(rule: BodyInjectionRule) = BodyRules.json.encodeToJsonElement(rule)
    }
    private fun rule(id: String, text: String = "假设正文输出内容占位") = BodyInjectionRule(id,
        listOf(BodyInjectionCondition("energy", "gte", value = 50.0)), text)
    private fun JsonObject.ok() = getValue("ok").jsonPrimitive.boolean

    @Test fun schemaAndHelpExposeExactOperatorsAndFourActions() {
        val schema = Fixture().tool.parameters() as InputSchema.Obj
        val actions = schema.properties.getValue("action").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content }
        assertTrue(actions.containsAll(listOf("state", "draft", "drive_set", "injection_rules", "injection_save", "injection_rule_set", "injection_rule_delete")))
        val rule = schema.properties.getValue("rule").jsonObject
        assertEquals(listOf("id", "conditions", "text"), rule.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        val properties = rule.getValue("properties").jsonObject
        assertEquals("string", properties.getValue("description").jsonObject.getValue("type").jsonPrimitive.content)
        assertFalse(rule.getValue("required").jsonArray.any { it.jsonPrimitive.content == "description" })
        assertFalse(rule.getValue("additionalProperties").jsonPrimitive.boolean)
        val condition = properties.getValue("conditions").jsonObject.getValue("items").jsonObject.getValue("properties").jsonObject
        assertEquals(listOf("gte", "lte", "range", "delta_gte", "delta_lte"), condition.getValue("op").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content })
        assertFalse(properties.getValue("text").jsonObject.containsKey("maxLength"))
        val full = orbisToolFullDescription("orbis_body")
        assertTrue(full.contains(BODY_INJECTION_TOOL_HELP.trimIndent()))
        assertTrue(full.contains("本轮数值减本会话上次记录的人类输入对应值"))
        assertTrue(full.contains("第一次没有前次值时，差值条件不命中"))
        assertTrue(full.contains("可选description填写备注"))
    }

    @Test fun defaultReadAndFullSavePreserveAuthoredTextPhysicalStateAndDurableConfig() = runBlocking {
        val f = Fixture()
        val before = f.repo.snapshot()
        val initial = f.read()
        assertTrue(initial.ok())
        assertEquals(BodyInjectionConfig(), BodyRules.json.decodeFromJsonElement<BodyInjectionConfig>(initial.getValue("injection")))
        assertEquals(0, initial.getValue("injection_version").jsonPrimitive.int)
        assertEquals(before, f.repo.snapshot())
        val authored = "人类原词、引号\"与换行\n" + "自由填写".repeat(100)
        val config = BodyInjectionConfig(true, listOf(rule("first", authored)))
        val saved = f.call("save", f.writeArgs("injection_save", "injection", f.config(config)))
        assertTrue(saved.ok())
        assertEquals(config, BodyRules.json.decodeFromJsonElement<BodyInjectionConfig>(saved.getValue("injection")))
        assertEquals(before.revision + 1, saved.getValue("revision").jsonPrimitive.long)
        assertEquals(before.versions, f.repo.snapshot().versions)
        assertEquals(before.snapshot, f.repo.snapshot().snapshot)
        assertTrue(f.repo.snapshot().running)
        val state = f.read("state")
        assertEquals(58.0, state.getValue("values").jsonObject.getValue("energy").jsonPrimitive.double, 0.0)
        assertEquals(37.0, state.getValue("values").jsonObject.getValue("secret").jsonPrimitive.double, 0.0)
        assertFalse(state.getValue("privateShared").jsonPrimitive.boolean)
        assertEquals(config, BodyRepository(f.storage) { BodyClock("reload", 0, 1000) }.snapshot().injectionConfig())
        val off = config.copy(enabled = false)
        assertTrue(f.call("off", f.writeArgs("injection_save", "injection", f.config(off))).ok())
        assertEquals(off, f.repo.injectionConfig())
        assertEquals(before.snapshot, f.repo.snapshot().snapshot)
    }

    @Test fun partialEditsReplayOriginalOperationsWithoutRevertingLaterConfiguration() = runBlocking {
        val f = Fixture()
        val physical = f.repo.snapshot().snapshot
        assertTrue(f.call("seed", f.writeArgs("injection_save", "injection", f.config(BodyInjectionConfig(true, listOf(rule("a"), rule("b")))))).ok())
        val set = f.writeArgs("injection_rule_set", "rule", f.rule(rule("a", "first revision")))
        assertTrue(f.call("set-a", set).ok())
        assertEquals(listOf("a", "b"), f.repo.injectionConfig().rules.map { it.id })
        val remove = f.writeArgs("injection_rule_delete", "id", JsonPrimitive("b"))
        assertTrue(f.call("delete-b", remove).ok())
        assertTrue(f.call("later-a", f.writeArgs("injection_rule_set", "rule", f.rule(rule("a", "later revision")))).ok())
        assertTrue(f.call("readd-b", f.writeArgs("injection_rule_set", "rule", f.rule(rule("b", "restored later")))).ok())
        val latest = f.repo.snapshot()
        val writes = f.writes
        assertTrue(f.call("set-a", set).ok())
        assertTrue(f.call("delete-b", remove).ok())
        assertEquals(latest, f.repo.snapshot())
        assertEquals(writes, f.writes)
        assertEquals("body_replay_conflict", f.call("set-a", JsonObject(set + ("rule" to f.rule(rule("a", "different payload"))))).getValue("code").jsonPrimitive.content)
        assertEquals("body_revision_changed", f.call("new-stale-call", set).getValue("code").jsonPrimitive.content)
        assertEquals(latest, f.repo.snapshot())
        assertEquals(physical, f.repo.snapshot().snapshot)
        assertTrue(f.repo.injectionConfig().enabled)
    }

    @Test fun invocationScopeAndArgumentAuthorityRemainEnforcedForInjectionWrites() = runBlocking {
        val f = Fixture()
        val args = f.writeArgs("injection_save", "injection", f.config(BodyInjectionConfig(true)))
        val before = f.repo.snapshot()
        for (scope in listOf(null, "different")) {
            assertEquals("body_invocation_missing", f.call("scope-$scope", args, scope).getValue("code").jsonPrimitive.content)
        }
        for (extra in listOf("owner", "conversation", "privateVisible")) {
            val bad = JsonObject(args + (extra to JsonPrimitive("foreign")))
            assertEquals("body_parameters_invalid", f.call("extra-$extra", bad).getValue("code").jsonPrimitive.content)
        }
        assertEquals(before, f.repo.snapshot())
        assertTrue(f.call("empty-enabled", args).ok())
        assertEquals(BodyInjectionConfig(true), f.repo.injectionConfig())
    }

    @Test fun invalidConditionsFailAtomicallyWhileEmptyAuthoredTextIsAccepted() = runBlocking {
        val f = Fixture()
        val before = f.repo.snapshot()
        val invalid = listOf(
            BodyInjectionCondition("missing", "gte", value = 2.0) to "body_injection_dimension_missing",
            BodyInjectionCondition("energy", "edge", value = 2.0) to "body_injection_operator_invalid",
            BodyInjectionCondition("energy", "gte") to "body_injection_threshold_invalid",
            BodyInjectionCondition("energy", "range", min = 3.0, max = 2.0) to "body_injection_range_invalid")
        invalid.forEachIndexed { index, (condition, code) ->
            val result = f.call("invalid-$index", f.writeArgs("injection_rule_set", "rule", f.rule(rule("bad").copy(conditions = listOf(condition)))))
            assertFalse(result.ok())
            assertEquals(code, result.getValue("code").jsonPrimitive.content)
            assertEquals(before, f.repo.snapshot())
        }
        assertTrue(f.call("empty-text", f.writeArgs("injection_rule_set", "rule", f.rule(rule("empty", "")))).ok())
        assertEquals("", f.repo.injectionConfig().rules.single().text)
        assertEquals(before.snapshot, f.repo.snapshot().snapshot)
    }

    @Test fun storageFailureLeavesConfigRevisionAndRetryKeyAvailable() = runBlocking {
        var value: String? = null
        var fail = true
        val repo = BodyRepository(object : ActivityStorage {
            override fun read() = value
            override fun write(text: String) { if (fail) error("synthetic failure"); value = text }
        }) { BodyClock("fixture", 0, 1000) }
        val tool = bodyTool("chat", { true }) { repo }
        val args = buildJsonObject { put("action", "injection_save"); put("expected_revision", 0); put("injection", buildJsonObject { put("enabled", true) }) }
        suspend fun call() = Json.parseToJsonElement((executeGenerationTool(tool, args, "retry", "message", "chat").single() as UIMessagePart.Text).text).jsonObject
        assertFalse(call().ok())
        assertEquals(BodyState(), repo.snapshot())
        assertNull(value)
        fail = false
        assertTrue(call().ok())
        assertEquals(BodyInjectionConfig(true), repo.injectionConfig())
        assertNotNull(value)
    }

    @Test fun submittedDescriptionsRoundTripButOnlyMatchedTextEntersTheHumanReceipt() = runBlocking {
        val f = Fixture()
        val before = f.repo.snapshot()
        // Same five-rule structure as the reported failure; all names and prose are synthetic.
        val submitted = Json.parseToJsonElement("""{"enabled":true,"rules":[
            {"id":"r1","description":"合成备注一","conditions":[{"dimension":"energy","op":"gte","value":88}],"text":"假设正文输出内容占位"},
            {"id":"r2","description":"合成备注二","conditions":[{"dimension":"energy","op":"gte","value":138}],"text":"假设正文输出内容占位"},
            {"id":"r3","description":"  合成备注三\n原样保存  ","conditions":[{"dimension":"energy","op":"gte","value":55}],"text":"假设正文输出内容占位"},
            {"id":"r4","description":"合成备注四","conditions":[{"dimension":"energy","op":"gte","value":85}],"text":"假设正文输出内容占位"},
            {"id":"r5","description":"合成差值备注","conditions":[{"dimension":"energy","op":"delta_gte","value":30}],"text":"假设正文输出内容占位"}
        ]}""")
        val saved = f.call("with-descriptions", f.writeArgs("injection_save", "injection", submitted))
        assertTrue(saved.toString(), saved.ok())
        val expected = BodyRules.json.decodeFromJsonElement<BodyInjectionConfig>(submitted)
        assertEquals(expected, BodyRules.json.decodeFromJsonElement<BodyInjectionConfig>(f.read().getValue("injection")))
        assertEquals(expected, BodyRepository(f.storage) { BodyClock("reload", 0, 1000) }.injectionConfig())
        assertEquals(before.snapshot, f.repo.snapshot().snapshot)
        assertEquals(before.versions, f.repo.snapshot().versions)
        f.repo.human("chat", "after-descriptions", "合成人类输入", false)
        assertEquals("假设正文输出内容占位", f.repo.statusForHuman("chat", "after-descriptions"))
        assertEquals(listOf("r3"), f.repo.snapshot().logs.last().injection!!.matchedRuleIds)
        assertFalse(f.repo.statusForHuman("chat", "after-descriptions")!!.contains("备注"))

        val updated = expected.rules[2].copy(description = "修改后的合成备注")
        assertTrue(f.call("set-description", f.writeArgs("injection_rule_set", "rule", f.rule(updated))).ok())
        assertEquals(expected.copy(rules = expected.rules.map { if (it.id == updated.id) updated else it }), f.repo.injectionConfig())
        val once = f.repo.snapshot()
        val replay = f.writeArgs("injection_rule_set", "rule", f.rule(updated), once.revision - 1)
        assertTrue(f.call("set-description", replay).ok())
        assertEquals(once, f.repo.snapshot())
        assertEquals("body_replay_conflict", f.call("set-description", JsonObject(replay +
            ("rule" to f.rule(updated.copy(description = "不同的合成备注"))))).getValue("code").jsonPrimitive.content)
    }

    @Test fun descriptionWithStaleZeroRevisionReachesTheRevisionCheckWithoutWriting() = runBlocking {
        val f = Fixture()
        val before = f.repo.snapshot()
        val config = BodyInjectionConfig(true, listOf(rule("sample").copy(description = "合成备注")))
        val result = f.call("stale-zero", f.writeArgs("injection_save", "injection", f.config(config), 0))
        assertFalse(result.ok())
        assertEquals("body_revision_changed", result.getValue("code").jsonPrimitive.content)
        assertEquals(before, f.repo.snapshot())
    }

    @Test fun malformedInjectionFieldsReportSafeSchemaPathsAndLeaveStorageUnchanged() = runBlocking {
        val f = Fixture()
        val secret = "合成敏感原值不应出现在错误中"
        val unknown = "合成敏感未知键不应回显"
        val valid = f.rule(rule("sample", secret).copy(description = secret)).jsonObject
        val condition = valid.getValue("conditions").jsonArray.single().jsonObject
        fun withCondition(value: JsonObject) = JsonObject(valid + ("conditions" to JsonArray(listOf(value))))
        val cases = listOf(
            Triple(JsonObject(valid - "text"), "rule.text", "missing"),
            Triple(JsonObject(valid + ("description" to buildJsonObject { put("private", secret) })), "rule.description", "wrong_type"),
            Triple(JsonObject(valid + ("text" to JsonPrimitive(42))), "rule.text", "wrong_type"),
            Triple(JsonObject(valid + ("conditions" to condition)), "rule.conditions", "wrong_type"),
            Triple(withCondition(JsonObject(condition - "dimension")), "rule.conditions[0].dimension", "missing"),
            Triple(withCondition(JsonObject(condition + ("value" to JsonPrimitive(secret)))), "rule.conditions[0].value", "wrong_type"),
            Triple(withCondition(JsonObject(condition + (unknown to JsonPrimitive(secret)))), "rule.conditions[0]", "unknown_field"),
            Triple(JsonObject(valid + (unknown to JsonPrimitive(secret))), "rule", "unknown_field"),
        )
        val before = f.repo.snapshot()
        val durable = f.durable
        val writes = f.writes
        cases.forEachIndexed { index, (value, path, issue) ->
            val result = f.call("bad-$index", f.writeArgs("injection_rule_set", "rule", value))
            assertFalse(result.ok())
            assertEquals("body_parameters_invalid", result.getValue("code").jsonPrimitive.content)
            val problem = result.getValue("parameter_errors").jsonArray.single().jsonObject
            assertEquals(path, problem.getValue("path").jsonPrimitive.content)
            assertEquals(issue, problem.getValue("issue").jsonPrimitive.content)
            assertTrue(problem.getValue("expected").jsonPrimitive.content.isNotBlank())
            assertFalse(result.toString().contains(secret))
            assertFalse(result.toString().contains(unknown))
        }
        val config = buildJsonObject { put("enabled", secret); put("rules", JsonArray(listOf(valid))) }
        val booleanError = f.call("bad-enabled", f.writeArgs("injection_save", "injection", config))
            .getValue("parameter_errors").jsonArray.single().jsonObject
        assertEquals("injection.enabled", booleanError.getValue("path").jsonPrimitive.content)
        assertEquals("boolean", booleanError.getValue("expected").jsonPrimitive.content)
        val nested = buildJsonObject { put("rules", JsonArray(listOf(JsonObject(valid - "text")))) }
        val missing = f.call("bad-nested", f.writeArgs("injection_save", "injection", nested))
            .getValue("parameter_errors").jsonArray.single().jsonObject
        assertEquals("injection.rules[0].text", missing.getValue("path").jsonPrimitive.content)
        assertEquals(before, f.repo.snapshot())
        assertEquals(durable, f.durable)
        assertEquals(writes, f.writes)
    }

    @Test fun absentDescriptionKeepsLegacyEncodedPayloadAndEmptyTextStillWorks() = runBlocking {
        val f = Fixture()
        val old = """{"id":"sample","conditions":[{"dimension":"energy","op":"gte","value":50.0,"min":null,"max":null}],"text":""}"""
        val decoded = BodyRules.json.decodeFromJsonElement<BodyInjectionRule>(Json.parseToJsonElement(old))
        assertEquals("", decoded.description)
        assertEquals(old, f.rule(decoded).toString())
        assertTrue(f.call("legacy", f.writeArgs("injection_rule_set", "rule", Json.parseToJsonElement(old))).ok())
        assertEquals(decoded, f.repo.injectionConfig().rules.single())
        val withEmptyDescription = JsonObject(Json.parseToJsonElement(old).jsonObject + ("description" to JsonPrimitive("")))
        assertEquals(decoded, decodeBodyInjectionRule(withEmptyDescription))
        assertEquals(old, f.rule(decodeBodyInjectionRule(withEmptyDescription)).toString())
    }

    @Test fun aiControlsHumanVisibilityOfInjectionRulesAndDefaultsToHidden() = runBlocking {
        val f = Fixture()
        assertFalse(f.repo.injectionConfig().visibleToHuman)
        val publishArgs = buildJsonObject {
            put("enabled", true)
            put("visibleToHuman", true)
            put("rules", JsonArray(listOf(f.rule(rule("r1", "公开原句")))))
        }
        assertTrue(f.call("pub", f.writeArgs("injection_save", "injection", publishArgs)).ok())
        assertTrue(f.repo.injectionConfig().visibleToHuman)
        assertTrue(f.read().getValue("injection").jsonObject.getValue("visibleToHuman").jsonPrimitive.boolean)

        val hideArgs = buildJsonObject {
            put("enabled", true)
            put("visibleToHuman", false)
            put("rules", JsonArray(listOf(f.rule(rule("r1", "公开原句")))))
        }
        assertTrue(f.call("hide", f.writeArgs("injection_save", "injection", hideArgs)).ok())
        assertFalse(f.repo.injectionConfig().visibleToHuman)
        assertFalse(f.read().getValue("injection").jsonObject.containsKey("visibleToHuman"))
    }
}
