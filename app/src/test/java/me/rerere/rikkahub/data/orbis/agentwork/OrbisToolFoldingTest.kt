package me.rerere.rikkahub.data.orbis.agentwork

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.withMcpModelName
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.OrbisToolFoldingConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisToolFoldingTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun sampleTool(
        name: String,
        description: String = "这是工具 $name 的第一句简介。后面是一大段非常冗长的详细参数说明和示例。",
    ): Tool = Tool(
        name = name,
        description = description,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("title", buildJsonObject {
                        put("type", "string")
                        put("description", "非常长的标题字段说明，不应出现在精简后的参数 schema 里")
                    })
                    put("description", buildJsonObject {
                        put("type", "string")
                        put("description", "参数名本身叫 description，参数键名必须保留，但内层说明应该精简")
                    })
                },
                required = listOf("title"),
            )
        },
        execute = { listOf(UIMessagePart.Text("ok:$name")) },
    )

    @Test
    fun localRemarksCoverOrbisLocalToolsOnlyAndNeverGuessMcpOrPluginTools() {
        assertEquals("读取单条哨兵规则详情", orbisLocalToolRemark("orbis_sentinel_read"))
        assertEquals("读写身体状态与唤醒驱动", orbisLocalToolRemark("orbis_body"))
        assertEquals("自定义工具折叠与精简模式", orbisLocalToolRemark(TOOL_FOLDING_TOOL))
        assertNull(orbisLocalToolRemark("mcp__MDLmcp__coupon_list"))
        assertNull(orbisLocalToolRemark("mcp__StillerBrain__recall"))
        assertNull(orbisLocalToolRemark("plugin_custom_weather"))
        assertNull(orbisLocalToolRemark("totally_unknown_external_tool"))
    }

    @Test
    fun customFoldingPinsFrequentToolsAndFoldsCheckedOnesWhileProtectingSystemRequiredTools() {
        val tools = listOf(
            sampleTool("orbis_memory"),
            sampleTool("orbis_gallery_list"),
            sampleTool("mcp__MDLmcp__menu"),
            sampleTool("compact"),
            sampleTool("orbis_private_room_write"),
            sampleTool(TOOL_FOLDING_TOOL),
        )
        // Start from default preset: pin orbis_gallery_list direct & fold orbis_memory!
        val config = OrbisToolFoldingConfig(
            useDefaultPreset = true,
            foldedTools = setOf("orbis_memory", "compact", "orbis_private_room_write"),
            pinnedDirectTools = setOf("orbis_gallery_list"),
        )
        val part = partitionDeferredTools(tools, enabled = true, foldingConfig = config)
        val directNames = part.advertised.map { it.name }.toSet()
        val deferredNames = part.deferredNames

        assertTrue("Pinned tool must be direct", "orbis_gallery_list" in directNames)
        assertTrue("Checked core tool must be folded", "orbis_memory" in deferredNames)
        assertFalse("orbis_memory" in directNames)
        assertTrue("Default-folded MCP stays folded", "mcp__MDLmcp__menu" in deferredNames)
        assertTrue("System-required compact cannot be folded", "compact" in directNames)
        assertTrue("Private room cannot be folded", "orbis_private_room_write" in directNames)
        assertTrue("Tool folding tool stays direct", TOOL_FOLDING_TOOL in directNames)

        // Custom mode (useDefaultPreset = false): unchecked tools stay direct by default!
        val customConfig = OrbisToolFoldingConfig(
            useDefaultPreset = false,
            foldedTools = setOf("mcp__MDLmcp__menu"),
        )
        val customPart = partitionDeferredTools(tools, enabled = true, foldingConfig = customConfig)
        assertTrue("orbis_gallery_list" in customPart.advertised.map { it.name })
        assertTrue("orbis_memory" in customPart.advertised.map { it.name })
        assertEquals(setOf("mcp__MDLmcp__menu"), customPart.deferredNames)
    }

    @Test
    fun compactDirectModeTrimsUnfoldedToolsWithoutBreakingDescriptionNamedParametersOrFullCatalog() {
        val gameTool = sampleTool("orbis_games_install")
        val mcpTool = sampleTool("mcp__MDLmcp__menu", "Query menu items. Very long extra documentation that should be stripped.")
        val part = partitionDeferredTools(
            allTools = listOf(gameTool, mcpTool),
            enabled = true,
            foldingConfig = OrbisToolFoldingConfig(
                useDefaultPreset = false,
                foldedTools = setOf("mcp__MDLmcp__menu"),
                compactDirectDescriptions = true,
            ),
        )
        val wiredGame = part.advertised.first { it.name == "orbis_games_install" }
        assertTrue(wiredGame.description.length < gameTool.description.length)
        assertTrue(wiredGame.description.contains("安装或更新 HTML 小游戏"))

        // Parameter named "description" MUST survive while its verbose nested metadata "description" is stripped!
        val schema = wiredGame.parameters() as InputSchema.Obj
        assertTrue("title" in schema.properties)
        assertTrue("description" in schema.properties)
        assertEquals(listOf("title"), schema.required)
        assertFalse("description" in schema.properties["title"]!!.jsonObject)
        assertFalse("description" in schema.properties["description"]!!.jsonObject)
        assertEquals(JsonPrimitive("string"), schema.properties["description"]!!.jsonObject["type"])

        // Unabridged fullCatalog retains original full descriptions & schemas for discovery and approval fingerprints.
        val canonicalGame = part.fullCatalog.first { it.name == "orbis_games_install" }
        assertEquals(gameTool.description, canonicalGame.description)
        val canonicalSchema = canonicalGame.parameters() as InputSchema.Obj
        assertTrue("description" in canonicalSchema.properties["title"]!!.jsonObject)

        // Resolution returns canonical definition from fullCatalog so approval fingerprints never drift.
        val resolved = resolveEffectiveToolInvocation(
            toolCall = UIMessagePart.Tool("c1", "orbis_games_install", """{"title":"demo"}"""),
            advertisedTools = part.advertised,
            fullCatalog = part.fullCatalog,
            json = json,
        ) as ResolvedToolInvocation.Target
        assertEquals(gameTool.description, resolved.definition.description)
    }

    @Test
    fun aiToolOrbisToolFoldingHasFullParityWithHumanControlsAndRespectsLocalOnlyRemarks() = runTest {
        var state = OrbisToolFoldingSnapshot(enabled = false, config = OrbisToolFoldingConfig())
        val catalog = listOf(
            sampleTool("orbis_sentinel_read"),
            sampleTool("orbis_gallery_list"),
            sampleTool("mcp__MDLmcp__menu"),
            sampleTool("compact"),
            sampleTool(TOOL_FOLDING_TOOL),
        )
        val tool = createOrbisToolFoldingTool(
            readState = { state },
            saveState = { en, cfg -> state = OrbisToolFoldingSnapshot(en, cfg); true },
            catalogProvider = { catalog },
        )

        // 1. Status lists local remark for built-in tools and omits remark for MCP tools
        val st1 = json.parseToJsonElement(
            (tool.execute(buildJsonObject { put("action", "status") }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(st1["ok"]!!.jsonPrimitive.boolean)
        val items = st1["tools"]!!.jsonArray.associateBy { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertEquals("读取单条哨兵规则详情", items["orbis_sentinel_read"]!!.jsonObject["remark"]!!.jsonPrimitive.content)
        assertNull("MCP tool must never get guessed remark", items["mcp__MDLmcp__menu"]!!.jsonObject["remark"])

        // 2. AI sets custom fold/unfold + enables compact_direct + tries folding locked compact
        val res = json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("action", "set")
                put("preset", "default")
                put("compact_direct", true)
                put("unfold", JsonArray(listOf(JsonPrimitive("orbis_gallery_list"))))
                put("fold", JsonArray(listOf(JsonPrimitive("orbis_sentinel_read"), JsonPrimitive("compact"))))
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(res["ok"]!!.jsonPrimitive.boolean)
        assertTrue(res["saved"]!!.jsonPrimitive.boolean)
        assertEquals("next_turn", res["effective_on"]!!.jsonPrimitive.content)
        assertTrue(state.enabled)
        assertTrue(state.config.compactDirectDescriptions)
        assertTrue("orbis_gallery_list" in state.config.pinnedDirectTools)
        assertTrue("orbis_sentinel_read" in state.config.foldedTools)
        assertFalse("compact" in state.config.foldedTools)
        assertNotNull(res["skipped_locked_direct"])

        // 3. Backward-compatible deserialization on Assistant
        val restored = json.decodeFromString(Assistant.serializer(), "{}")
        assertEquals(OrbisToolFoldingConfig(), restored.orbisToolFolding)
    }

    @Test
    fun aiToolUnfoldAndFoldCleanEquivalentRawAndHashedMcpAliases() = runTest {
        val raw = "mcp__中文记忆服务__stbrain_recall"
        val mcpTool = sampleTool(raw).copy(
            hostApproval = HostToolApproval("mcp:srv-1:stbrain_recall", "1", "MCP 中文记忆服务 · stbrain_recall"),
        ).withMcpModelName()
        val alias = mcpTool.name
        assertFalse(alias == raw)

        var state = OrbisToolFoldingSnapshot(
            enabled = true,
            config = OrbisToolFoldingConfig(
                useDefaultPreset = false,
                foldedTools = setOf(alias),
            ),
        )
        val tool = createOrbisToolFoldingTool(
            readState = { state },
            saveState = { en, cfg -> state = OrbisToolFoldingSnapshot(en, cfg); true },
            catalogProvider = { listOf(mcpTool) },
        )

        // Unfolding by readable raw name must remove the hashed alias from foldedTools so runtime emits it directly.
        val unfoldRes = json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("action", "set")
                put("unfold", JsonArray(listOf(JsonPrimitive(raw))))
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(unfoldRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals(0, unfoldRes["folded_count"]!!.jsonPrimitive.int)
        assertFalse(alias in state.config.foldedTools)
        assertFalse(raw in state.config.foldedTools)
        assertFalse(isToolFolded(mcpTool, state.config))

        // Folding by hashed alias cleans any raw pin and folds at runtime.
        state = state.copy(config = OrbisToolFoldingConfig(useDefaultPreset = true, pinnedDirectTools = setOf(raw)))
        val foldRes = json.parseToJsonElement(
            (tool.execute(buildJsonObject {
                put("action", "set")
                put("fold", JsonArray(listOf(JsonPrimitive(alias))))
            }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertTrue(foldRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1, foldRes["folded_count"]!!.jsonPrimitive.int)
        assertFalse(raw in state.config.pinnedDirectTools)
        assertTrue(isToolFolded(mcpTool, state.config))
    }
}
