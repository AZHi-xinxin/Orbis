package me.rerere.rikkahub.data.orbis.agentwork

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.withMcpModelName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeferredDiscoveryClarityTest {
    private fun tool(name: String, description: String, required: String? = null) = Tool(
        name = name,
        description = description,
        parameters = {
            InputSchema.Obj(buildJsonObject {
                if (required != null) {
                    put(required, buildJsonObject { put("type", "string") })
                    put("limit", buildJsonObject { put("type", "integer") })
                }
            }, listOfNotNull(required))
        },
        execute = { error("Discovery must not execute the target") },
    )

    private suspend fun Tool.search(query: String): JsonObject {
        val reply = execute(buildJsonObject { put("query", query) }).single() as UIMessagePart.Text
        return Json.parseToJsonElement(reply.text).jsonObject
    }

    @Test
    fun exactAliasAndOriginalMcpNameBeatDescriptionReferencesAndReturnFullSchema() = runTest {
        val raw = "mcp__Docs__sheet.read"
        val target = tool(raw, "读取表格", "sheetId").withMcpModelName()
        val others = List(11) { tool("a_reference_$it", "参考 $raw 或 ${target.name}") }
        val existing = discoveryTool { emptyList() }
        val partition = partitionDeferredTools(others + target + existing, enabled = true)
        val discover = partition.advertised.single { it.name == DISCOVERY_TOOL }

        for (term in listOf(raw, target.name)) {
            val reply = discover.search(term)
            assertFalse("if_missing" in reply)
            val hit = reply.getValue("tools").jsonArray.first().jsonObject
            assertEquals(JsonPrimitive(target.name), hit["name"])
            assertEquals(JsonPrimitive(DEFERRED_CALL_TOOL), hit["invoke_via"])
            assertEquals(Json.encodeToJsonElement(InputSchema.serializer(), target.parameters()!!), hit["parameters"])
        }
    }

    @Test
    fun broadSearchListsOnlyActualRequiredKeysAndReservesMissHintForNoResults() = runTest {
        val items = List(4) { tool("sheet_$it", "表格", "id$it") } + tool("list_sheets", "表格")
        val discover = partitionDeferredTools(items, enabled = true).advertised.single { it.name == DISCOVERY_TOOL }
        val reply = discover.search("表格")
        assertFalse("if_missing" in reply)
        val required = reply.getValue("tools").jsonArray.associate {
            val item = it.jsonObject
            val name = item.getValue("name").jsonPrimitive.content
            name to item.getValue("required").jsonArray.map { key -> key.jsonPrimitive.content }
        }
        assertEquals(items.associate { it.name to (it.parameters() as InputSchema.Obj).required }, required)
        val miss = discover.search("无此能力")
        assertTrue(miss.getValue("tools").jsonArray.isEmpty())
        assertTrue("if_missing" in miss)
    }

    @Test
    fun chineseMcpGroupKeepsServiceNameAndUsesModelAliasForCalls() = runTest {
        val raw = "mcp__腾讯文档__sheet.read"
        val target = tool(raw, "读取表格", "sheetId").withMcpModelName()
        val folded = partitionDeferredTools(listOf(target), true)
        val proxy = folded.advertised.single { it.name == DEFERRED_CALL_TOOL }
        assertTrue("腾讯文档" in proxy.description)
        assertTrue("${target.name}(sheetId)" in proxy.description)
        val discover = folded.advertised.single { it.name == DISCOVERY_TOOL }
        val hit = discover.search("腾讯文档").getValue("tools").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(target.name), hit["name"])
    }

    @Test
    fun wideResultKeepsLargeSchemasForExactLookup() = runTest {
        val fields = List(40) { "required_field_$it" }
        val large = tool("large", "表格").copy(parameters = {
            InputSchema.Obj(buildJsonObject {
                fields.forEach { put(it, agentProperty("string", it)) }
            }, fields)
        })
        val tools = List(4) { tool("other_$it", "表格") } + large
        val discover = partitionDeferredTools(tools, true).advertised.single { it.name == DISCOVERY_TOOL }
        val overview = discover.search("表格").getValue("tools").jsonArray.first().jsonObject
        assertTrue("parameters_lookup" in overview)
        assertFalse("required" in overview)
        val exact = discover.search("large").getValue("tools").jsonArray.first().jsonObject
        assertEquals(fields.size, exact.getValue("parameters").jsonObject.getValue("required").jsonArray.size)
    }

    @Test
    fun largeDirectoryKeepsCompleteNamesAndUnlistedEntriesAreSearchable() = runTest {
        val tools = List(600) { tool("sheet_read_single_value_${it.toString().padStart(4, '0')}", "单元格", "sheetId") }
        val folded = partitionDeferredTools(tools, true)
        val index = buildDeferredCatalogIndex(folded.deferred)
        assertTrue(index.length <= 16_000)
        assertFalse(index.contains(tools.last().name))
        val entryNames = index.split(' ', '\n').filter { it.startsWith("sheet_") }
        assertEquals(tools.take(entryNames.size).map { it.name }, entryNames)
        val discover = folded.advertised.single { it.name == DISCOVERY_TOOL }
        val reply = discover.search(tools.last().name)
        assertTrue("parameters" in reply.getValue("tools").jsonArray.single().jsonObject)
    }

    @Test
    fun parameterHintIsIndependentOfOptionalDefaultsAndFreeText() {
        fun entry(default: String) = tool("sheet_read", default).copy(parameters = {
            InputSchema.Obj(buildJsonObject {
                put("range", buildJsonObject { put("type","string"); put("default",default) })
            })
        })
        val index = buildDeferredCatalogIndex(listOf(entry("A1")))
        assertEquals(index, buildDeferredCatalogIndex(listOf(entry("B2"))))
        assertTrue("sheet_read(?)" in index)
        assertFalse("A1" in index)
    }

    @Test
    fun visibleSignaturesStayStableAndDisabledFoldingPreservesDescriptions() {
        val existing = discoveryTool { emptyList() }
        val source = listOf(
            existing, tool("read_sheet", "读表", "sheetId"), tool("list_sheets", "列出表格"),
            tool("hidden_sheet", "隐藏").copy(isSelected = { false }),
        )
        fun proxy(tools: List<Tool>) = partitionDeferredTools(tools, enabled = true)
            .advertised.single { it.name == DEFERRED_CALL_TOOL }.description
        val text = proxy(source)
        assertEquals(text, proxy(source.reversed()))
        assertTrue("read_sheet" in text && "sheetId" in text)
        assertTrue("list_sheets()" in text)
        assertFalse("hidden_sheet" in text)
        val unfolded = partitionDeferredTools(source, enabled = false).advertised
        assertEquals(source.map { it.description }, unfolded.map { it.description })
    }
}
