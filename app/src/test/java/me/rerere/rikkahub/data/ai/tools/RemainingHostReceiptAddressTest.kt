package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.OrbisSticker
import me.rerere.rikkahub.data.orbis.OrbisStickerState
import me.rerere.rikkahub.data.orbis.OrbisStickerRepository
import me.rerere.rikkahub.data.orbis.diagnostics.*
import me.rerere.rikkahub.data.orbis.sentinel.*
import me.rerere.rikkahub.data.orbis.skills.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

class RemainingHostReceiptAddressTest {
    @get:Rule val temporary = TemporaryFolder()
    private val address = HostUserAddress("人类用户昕昕")
    private val raw = "用户与人类写下的原文，不替换"

    private suspend fun call(tool: Tool, args: JsonObject = JsonObject(emptyMap())): JsonObject =
        Json.parseToJsonElement((tool.execute(args).single() as UIMessagePart.Text).text).jsonObject

    @Test fun gardenConfigurationGuidanceChangesButStoredEntryIsOpaque() = runTest {
        val data = buildJsonObject { put("title", raw); put("body", raw); put("human", "人类") }
        val success = call(createOrbisGardenTools(address) { _, _ -> data }.first())
        assertEquals(data, success["result"])
        for (code in listOf("garden_local_mode_required", "garden_configuration_unavailable")) {
            val result = call(createOrbisGardenTools(address) { _, _ -> error(code) }.first())
            assertFalse(result["ok"]!!.jsonPrimitive.boolean)
            assertEquals(code, result["error"]!!.jsonPrimitive.content)
            assertTrue(result["note"]!!.jsonPrimitive.content.contains("请由人类用户昕昕在后花园"))
        }
        val default = call(createOrbisGardenTools { _, _ -> error("garden_local_mode_required") }.first())
        assertTrue(default["note"]!!.jsonPrimitive.content.contains("请由人类在后花园"))
    }

    @Test fun selfCheckEnvelopeAndKnownDiagnosticArePersonalizedWithoutTouchingReport() = runTest {
        var enabled = true
        val report = SelfCheckReport("test", 1L, "overview",
            listOf(SelfCheckItem("synthetic", raw, "unknown", raw, raw)),
            listOf(DiagnosticEvent(1L, "test", "skill_permission_changed")))
        val tool = createOrbisSelfCheckTool({ enabled }, address) { report }
        val result = call(tool)
        assertEquals(Json.encodeToJsonElement(report), result["report"])
        val crashGuidance = result["crash_report_guidance"]!!.jsonPrimitive.content
        listOf("自检→故障记录与导出", "设置→关于→故障记录与导出", "开启30分钟记录", "从同一入口导出并分享").forEach {
            assertTrue(it, crashGuidance.contains(it))
        }
        assertEquals(crashGuidance, call(createOrbisSelfCheckTool({ true }) { report })["crash_report_guidance"]!!.jsonPrimitive.content)
        assertTrue(result["recent_guidance"]!!.jsonObject["skill_permission_changed"]!!.jsonPrimitive.content.contains("由人类用户昕昕核对"))
        enabled = false
        val denied = call(tool)
        assertFalse(denied["ok"]!!.jsonPrimitive.boolean)
        assertTrue(denied["next"]!!.jsonPrimitive.content.startsWith("人类用户昕昕可在"))
    }

    @Test fun voiceMissingProviderKeepsConfigurationPathAndDefaultAddress() {
        assertEquals("未配置语音服务。请指导人类用户昕昕到系统设置→语音与朗读配置，未发送语音条。", voiceNoteMissingProviderHint(address))
        assertEquals("未配置语音服务。请指导人类到系统设置→语音与朗读配置，未发送语音条。", voiceNoteMissingProviderHint())
    }

    @Test fun sentinelGuideAndWriteReceiptsPersonalizeOnlyHostProse() = runTest {
        var persisted: String? = null
        val store = OrbisSentinelRuleStore(read = { persisted }, write = { persisted = it }, lock = Any())
        val owner = UUID.randomUUID().toString()
        val conversation = UUID.randomUUID().toString()
        val tools = createOrbisSentinelTools(store, owner, conversation, now = { 1_000L }, address = address)
        val guide = call(tools.single { it.name == "orbis_sentinel_guide" })
        val common = guide["common"]!!.jsonPrimitive.content
        assertTrue(common.contains("人类用户昕昕控制总开关，关闭时保留规则"))
        // This is a literal protocol placeholder for a separate notification feature, not an address.
        assertTrue(common.contains("通知模板里的“用户”在发送时按称呼设置替换"))
        val agreement = guide["categories"]!!.jsonArray.map { it.jsonObject }.single { it["type"]!!.jsonPrimitive.content == "agreement" }
        assertTrue(agreement["instructions"]!!.jsonPrimitive.content.contains("人类用户昕昕新消息"))
        assertEquals(Json.parseToJsonElement(orbisSentinelGuide.single { it.type == "agreement" }.example), agreement["create_example"])
        val result = call(tools.single { it.name == "orbis_sentinel_create" }, buildJsonObject {
            put("type", "chat_idle"); put("prompt", raw); put("duration_seconds", 120)
        })
        assertTrue(result["note"]!!.jsonPrimitive.content.contains("总开关只由人类用户昕昕控制"))
        assertTrue(result["usage"]!!.jsonPrimitive.content.contains("人类用户昕昕消息"))
        val id = result["rule"]!!.jsonObject["rule_id"]!!.jsonPrimitive.content
        assertEquals(raw, store.get(id)!!.prompt)
        val read = call(tools.single { it.name == "orbis_sentinel_read" }, buildJsonObject { put("rule_id", id) })
        assertEquals(raw, read["rule"]!!.jsonObject["prompt"]!!.jsonPrimitive.content)
        val listing = call(tools.single { it.name == "orbis_sentinel_list" })
        assertTrue(listing.containsKey("human_master_enabled"))
        val listNote = listing["note"]!!.jsonPrimitive.content
        assertTrue(listNote.contains("enabled控制规则自身状态"))
        assertTrue(listNote.contains("自动唤醒还需人类用户昕昕开启总开关"))
        assertTrue(listNote.contains("orbis_sentinel_rebind(rule_id)"))
    }

    @Test fun skillBindingKnownFailuresRenderAddressAndImportedSkillStaysLiteral() = runTest {
        var allowed = true
        val store = WorkspaceSkillBindings(temporary.root, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
            persist = { file, bytes -> file.parentFile.mkdirs(); file.writeBytes(bytes) },
            stillAllowed = { allowed }, address = address)
        val source = "---\nname: sample\ndescription: $raw\n---\n$raw"
        val sourceBytes = source.toByteArray()
        val originalBytes = sourceBytes.copyOf()
        store.register("/workspace/人类", { listOf("SKILL.md") }, { sourceBytes })
        assertEquals(raw, store.list().single()["description"]!!.jsonPrimitive.content)
        assertEquals(raw, store.read("sample", "") { sourceBytes })
        assertArrayEquals(originalBytes, sourceBytes)
        val noMount = runCatching { store.register("/skills", { error("Skill library is not mounted") }, { error("no read") }) }.exceptionOrNull() as WorkspaceSkillFailure
        assertEquals("skill_library_not_mounted", noMount.code)
        assertTrue(noMount.hint.contains("请人类用户昕昕核对技能库"))
        allowed = false
        val revoked = runCatching { store.remove("sample") }.exceptionOrNull() as WorkspaceSkillFailure
        assertEquals("skill_permission_changed", revoked.code)
        assertTrue(revoked.hint.contains("请人类用户昕昕核对"))
        assertEquals(1, store.list().size)
    }

    @Test fun manualLocalUserWhitelistingDoesNotRewriteOperatingSystemOrPublicCategories() {
        val prose = "告诉用户打开；请用户提供资料；用户名、普通用户、用户级systemd、用户manager、已有用户实测通过、新用户、公开版用户、通知模板里的“用户”均保持。人类可操作。"
        val rendered = manualHostTemplate(prose, address)
        assertTrue(rendered.startsWith("告诉人类用户昕昕打开；请人类用户昕昕提供资料"))
        listOf("用户名", "普通用户", "用户级systemd", "用户manager", "已有用户实测通过", "新用户", "公开版用户", "模板里的“用户”").forEach {
            assertTrue(it, rendered.contains(it))
        }
        assertTrue(rendered.endsWith("人类用户昕昕可操作。"))
        assertEquals(prose, manualHostTemplate(prose, HostUserAddress()))
    }

    @Test fun liveHelpUsesAddressForOwnerUserGuidanceButPublicManualRemainsCanonical() = runTest {
        val build = OrbisHelpBuild("org.orbis.test", "test", "1", "debug")
        val tool = createOrbisHelpTool(listOf("ask_user", "clipboard_tool"), build, address = address)
        val overview = call(tool)
        assertTrue(overview.toString().contains("不判断人类用户昕昕此刻"))
        val permissions = call(tool, buildJsonObject { put("topic", "permissions") })
        assertTrue(permissions.toString().contains("人类用户昕昕可开启"))
        assertTrue(permissions.toString().contains("代答人类用户昕昕问题"))
        val tools = call(tool, buildJsonObject { put("topic", "tools") })
        assertTrue(tools.toString().contains("向人类用户昕昕提出需要选择的问题"))
        assertTrue(tools.toString().contains("写入需人类用户昕昕明确请求"))
        assertFalse(orbisPublicStaticManual().toString().contains(address.value))
        val communityIndex = call(tool, buildJsonObject { put("topic", "chapters"); put("query", "艾特") })
        assertTrue(communityIndex.toString().contains("给人类用户昕昕：艾特"))
    }
    @Test fun descriptionUserAddressIsRenderedOnceFromCanonicalText() {
        val original = "用户可长按查看；人类确认。用户名、其他用户可长按、所有用户明确请求、用户级服务保持。"
        val source = Tool("synthetic_builtin", original, parameters = { null }, execute = { emptyList() })
        val first = markBuiltinToolText(source, address)
        val second = projectBuiltinToolAddress(first, address)
        assertEquals("人类用户昕昕可长按查看；人类用户昕昕确认。用户名、其他用户可长按、所有用户明确请求、用户级服务保持。", second.description)
        assertEquals(first.description, second.description)
        assertEquals(original, projectBuiltinToolAddress(second, HostUserAddress()).description)
        assertEquals(original, first.hostTextSource!!.description)
    }

    @Test fun schemaDescriptionsPersonalizeButEnumsExamplesAndExternalToolsStayLiteral() {
        val field = buildJsonObject {
            put("type", "string"); put("description", "用户可长按选择，其他用户可长按不归本机。")
            put("enum", JsonArray(listOf(JsonPrimitive("用户可长按"))))
            put("examples", JsonArray(listOf(JsonPrimitive("人类用户原文"))))
            put("default", "用户名")
        }
        val schema = InputSchema.Obj(buildJsonObject { put("用户字段", field) })
        val tool = Tool("synthetic_builtin", "用户明确请求", parameters = { schema }, execute = { emptyList() })
        val projected = markBuiltinToolText(tool, address)
        val result = (projected.parameters() as InputSchema.Obj).properties.getValue("用户字段").jsonObject
        assertEquals("人类用户昕昕可长按选择，其他用户可长按不归本机。", result["description"]!!.jsonPrimitive.content)
        for (key in listOf("enum", "examples", "default")) assertEquals(field[key], result[key])
        assertSame(tool, projectBuiltinToolAddress(tool, address))
        assertEquals(schema, tool.parameters())
    }

    @Test fun stickerHostNotePersonalizesButAuthorLabelsRemainUnchanged() = runTest {
        val invalid = OrbisStickerState(nextNumber = 2, stickers = listOf(
            OrbisSticker("st000001", listOf(raw), "png", 1, 1, 10, "a".repeat(64), 0L)))
        val rejected = call(createOrbisStickersTool(address) { invalid })
        assertFalse(rejected["ok"]!!.jsonPrimitive.boolean)
        assertEquals("orbis_stickers_unavailable", rejected["error"]!!.jsonPrimitive.content)
        assertFalse(rejected.containsKey("entries"))
        // The repository contract requires at least 14 bytes of image metadata.
        val state = invalid.copy(stickers = invalid.stickers.map { it.copy(byteSize = 100) })
        OrbisStickerRepository.validateMetadata(state)
        val result = call(createOrbisStickersTool(address) { state })
        assertTrue(result.toString(), result["ok"]!!.jsonPrimitive.boolean)
        assertEquals(raw, result["entries"]!!.jsonArray.single().jsonObject["tags"]!!.jsonArray.single().jsonPrimitive.content)
        assertTrue(result["note"]!!.jsonPrimitive.content.startsWith("标签是人类用户昕昕提供的描述数据"))
    }

}
