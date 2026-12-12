package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.*
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.ai.approval.ToolApprovalStore
import me.rerere.rikkahub.data.ai.approval.bindToolApproval
import me.rerere.rikkahub.data.ai.snapshotGenerationTools
import org.junit.Assert.*
import org.junit.Test

class BuiltinHostToolTextTest {
    private val address = HostUserAddress("昕昕人类")
    private val schema = InputSchema.Obj(buildJsonObject {
        put("人类字段", buildJsonObject {
            put("type", "object"); put("description", "由人类确认")
            put("default", buildJsonObject { put("description", "人类原文") })
            put("examples", JsonArray(listOf(JsonPrimitive("人类原文"))))
            put("enum", JsonArray(listOf(JsonPrimitive("人类"))))
            put("properties", buildJsonObject { put("value", buildJsonObject {
                put("type", "array"); put("items", buildJsonObject { put("description", "人类填写的值") })
            }) })
        })
    }, required = listOf("人类字段"), defs = buildJsonObject { put("ref", buildJsonObject { put("description", "人类提供") }) })
    private fun source(description: String = "人类确认后执行；三位人类玩家；打开人类记录。") = Tool(
        "synthetic_builtin", description, parameters = { schema }, needsApproval = { true },
        execute = { listOf(UIMessagePart.Text("人类原文")) },
    )

    @Test fun repeatedRenderingUsesCanonicalSourceAndPreservesCollectiveAndUiNames() {
        val first = markBuiltinToolText(source(), address)
        val second = projectBuiltinToolAddress(first, address)
        assertEquals(first.description, second.description)
        assertEquals("昕昕人类确认后执行；三位人类玩家；打开人类记录。", second.description)
        assertEquals(source().description, projectBuiltinToolAddress(second, HostUserAddress()).description)
    }

    @Test fun schemaOnlyRewritesDescriptionsAtSchemaNodes() {
        val result = projectBuiltinToolAddress(markBuiltinToolText(source(), address), address).parameters() as InputSchema.Obj
        val field = result.properties.getValue("人类字段").jsonObject
        assertEquals("由昕昕人类确认", field.getValue("description").jsonPrimitive.content)
        assertEquals("人类原文", field.getValue("default").jsonObject.getValue("description").jsonPrimitive.content)
        assertEquals(schema.properties.getValue("人类字段").jsonObject.getValue("examples"), field.getValue("examples"))
        assertEquals(JsonArray(listOf(JsonPrimitive("人类"))), field.getValue("enum"))
        assertEquals(listOf("人类字段"), result.required)
        assertEquals("昕昕人类填写的值", field["properties"]!!.jsonObject["value"]!!.jsonObject["items"]!!.jsonObject["description"]!!.jsonPrimitive.content)
        assertEquals("昕昕人类提供", result.defs!!["ref"]!!.jsonObject["description"]!!.jsonPrimitive.content)
    }

    @Test fun unmarkedExternalToolWithBuiltinLookingNameAndReturnedTextRemainUntouched() = runBlocking {
        val external = source().copy(name = "orbis_body")
        assertSame(external, projectBuiltinToolAddress(external, address))
        val local = markBuiltinToolText(source(), address)
        assertEquals("人类原文", (local.execute(JsonObject(emptyMap())).single() as UIMessagePart.Text).text)
    }

    @Test fun communityOwnerWordingDoesNotRenameOtherHumanMembersOrRoleRules() {
        val source = source("不是你和人类的私人群；群至少3位人类；不能删除人类或其他AI的评论；请人类创建名片。").copy(name = "orbis_community")
        val result = markBuiltinToolText(source, HostUserAddress("昕昕"))
        assertTrue(result.description.contains("你和昕昕"))
        assertTrue(result.description.contains("请昕昕创建名片"))
        assertTrue(result.description.contains("群至少3位人类"))
        assertTrue(result.description.contains("不能删除人类或其他AI的评论"))
        val notice = result.systemPrompt(me.rerere.ai.provider.Model(), emptyList())
        assertEquals("Orbis 联网社交社区。群消息会被群内其他成员看到；帖子和评论按设定的可见范围展示，friends 范围面向好友。", notice)
        assertEquals(notice, markBuiltinToolText(source, HostUserAddress()).systemPrompt(me.rerere.ai.provider.Model(), emptyList()))
    }

    @Test fun rememberedApprovalUsesCanonicalDefinitionEvenIfProjectionHappensFirst() {
        var disk: String? = null
        val store = ToolApprovalStore({ disk }) { disk = it }
        val original = bindToolApproval(source(), "owner", store)
        store.allow("owner", original.hostApproval!!)
        val renamed = bindToolApproval(markBuiltinToolText(source(), address), "owner", store)
        assertEquals(original.hostApproval, renamed.hostApproval)
        assertFalse(renamed.needsApproval(JsonObject(emptyMap())))
        val changed = bindToolApproval(markBuiltinToolText(source("人类确认后删除文件"), address), "owner", store)
        assertNotEquals(original.hostApproval!!.revision, changed.hostApproval!!.revision)
        assertTrue(changed.needsApproval(JsonObject(emptyMap())))
    }

    @Test fun generationSnapshotRetainsCanonicalSchemaAndFrozenAddress() {
        val snapshot = snapshotGenerationTools(listOf(markBuiltinToolText(source(), address))).single()
        assertEquals(schema, snapshot.hostTextSource!!.parameters)
        assertEquals(address, snapshot.hostTextSource!!.address)
        assertEquals(snapshot.parameters(), projectBuiltinToolAddress(snapshot, address).parameters())
    }

    @Test fun helpUsesFrozenAddressButLeavesPublicManualAndOriginalReadmeAlone() = runBlocking {
        val build = OrbisHelpBuild("test", "test", "1", "debug")
        val before = orbisManualChapters.single { it.id == "music" }.sections
        val help = markBuiltinToolText(createOrbisHelpTool(listOf("orbis_music"), build, address = address), address)
        var selected = true
        var musicExecutions = 0
        val music = Tool("orbis_music", "synthetic registered music tool", isSelected = { selected }, execute = {
            musicExecutions++; error("help must not execute the described tool")
        })
        val refreshed = refreshOrbisHelpForTools(listOf(help, music)).single { it.name == ORBIS_HELP_TOOL_NAME }
        val response = refreshed.execute(buildJsonObject { put("topic", "tool"); put("tool_name", "orbis_music") })
        val receipt = Json.parseToJsonElement((response.single() as UIMessagePart.Text).text).jsonObject
        assertTrue(receipt.toString(), receipt.getValue("ok").jsonPrimitive.boolean)
        val text = receipt.getValue("description").jsonPrimitive.content
        assertTrue(text.contains("昕昕人类"))
        assertFalse(text.contains("昕昕昕昕"))
        assertEquals(before, orbisManualChapters.single { it.id == "music" }.sections)
        val original = orbisManualReadChapter("st_readme", emptySet(), address = HostUserAddress())
        assertEquals(original, orbisManualReadChapter("st_readme", emptySet(), address = address))
        selected = false
        val stopped = Json.parseToJsonElement((refreshed.execute(buildJsonObject {
            put("topic", "tool"); put("tool_name", "orbis_music")
        }).single() as UIMessagePart.Text).text).jsonObject
        assertFalse(stopped.getValue("ok").jsonPrimitive.boolean)
        assertEquals("orbis_help_unknown_tool", stopped.getValue("error").jsonPrimitive.content)
        assertEquals(0, musicExecutions)
    }
}
