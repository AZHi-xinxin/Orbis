package me.rerere.rikkahub.data.orbis.agentwork

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.mcp.withMcpModelName
import me.rerere.rikkahub.data.model.OrbisToolFoldingConfig
import org.junit.Assert.*
import org.junit.Test

class StExecutionFoldingTest {
    private fun mcp(
        server: String = "stvs",
        name: String = "stbrain_manage",
        marker: String? = name,
        contract: String? = "st-execution/1",
    ) = Tool(
        name = "mcp__${server}__${name}",
        description = "test",
        parameters = { InputSchema.Obj(buildJsonObject {
            put("execution_ref", buildJsonObject {
                put("type", "string")
                marker?.let { put("x-stbrain-execution-tool", it) }
                contract?.let { put("x-stbrain-execution-contract", it) }
            })
        }) },
        hostApproval = HostToolApproval("mcp:fixture:${name}", "1", "MCP $server · $name"),
        needsApproval = { true },
        execute = { error("resolution only") },
    ).withMcpModelName()

    private val plain = mcp(name = "lookup", contract = null, marker = null)
    private val args = buildJsonObject { put("action", "sample") }
    private fun DeferredToolPartition.resolve(name: String, proxy: Boolean): ResolvedToolInvocation {
        val input = if (!proxy) args else buildJsonObject { put("name", name); put("arguments", args) }
        val part = UIMessagePart.Tool(toolCallId = "call", toolName = if (proxy) DEFERRED_CALL_TOOL else name, input = input.toString())
        return resolveEffectiveToolInvocation(part, advertised, fullCatalog, Json)
    }

    @Test
    fun directBindingWinsAcrossPresetsAliasesAndCompactDescriptions() {
        for (st in listOf(mcp(), mcp("StillerBrain"), mcp("自定义一号", "revise_work_memory"))) {
            for (compact in listOf(true, false)) {
                for (pin in listOf(true, false)) {
                    val aliases = setOfNotNull(st.name, st.originalMcpName)
                    val config = OrbisToolFoldingConfig(
                        pinnedDirectTools = if (pin) aliases else emptySet(),
                        foldedTools = if (pin) emptySet() else aliases,
                        compactDirectDescriptions = compact,
                    )
                    val p = partitionDeferredTools(listOf(st, plain), true, foldingConfig = config)
                    assertEquals(listOf(plain), p.deferred)
                    assertTrue(p.advertised.single { it.name == st.name }.requiresStDirectCall())
                    for (name in aliases) {
                        val direct = p.resolve(name, false) as ResolvedToolInvocation.Target
                        assertSame(st, direct.definition)
                        assertEquals(args, direct.arguments)
                        assertTrue(direct.definition.needsApproval(direct.arguments))
                        val via = p.resolve(name, true) as ResolvedToolInvocation.ProxyError
                        assertEquals(JsonPrimitive("deferred_direct_only"), Json.parseToJsonElement(via.errorJson).jsonObject["code"])
                        assertTrue(via.errorJson.contains(st.name))
                    }
                    assertSame(plain, (p.resolve(plain.name, true) as ResolvedToolInvocation.Target).definition)
                }
            }
        }
    }

    @Test
    fun pendingWrapperReturnsDirectNameWithoutCallingTarget() {
        val st = mcp()
        val p = partitionDeferredTools(listOf(st), enabled = false, forceIncludeProxy = true)
        assertTrue(p.resolve(st.name, true) is ResolvedToolInvocation.ProxyError)
        assertTrue(p.resolve(st.name, false) is ResolvedToolInvocation.Target)
    }

    @Test
    fun fieldAloneOrWrongContractOrToolDoesNotLock() {
        listOf(plain, mcp(marker = null), mcp(contract = null), mcp(contract = "other/1"),
            mcp(marker = "other_tool"), mcp().copy(hostApproval = null)).forEach {
            assertFalse(isSystemRequiredDirectTool(it))
            assertTrue(isToolFolded(it, OrbisToolFoldingConfig()))
        }
        val st = mcp().copy(isSelected = { false })
        val p = partitionDeferredTools(listOf(st, plain), enabled = true)
        assertFalse(p.advertised.any { it.name == st.name })
        assertSame(ResolvedToolInvocation.NotProvided, p.resolve(st.name, false))
    }

    @Test
    fun controlToolSkipsBothModelAndOriginalNamesAndReportsTheLock() = runTest {
        val st = mcp("中文")
        val names = listOf(st.name, requireNotNull(st.originalMcpName))
        var state = OrbisToolFoldingSnapshot(true, OrbisToolFoldingConfig())
        val controller = createOrbisToolFoldingTool(
            readState = { state },
            saveState = { enabled, config -> state = OrbisToolFoldingSnapshot(enabled, config); true },
            catalogProvider = { listOf(st, plain) },
        )
        suspend fun invoke(input: JsonObject) = Json.parseToJsonElement(
            (controller.execute(input).single() as UIMessagePart.Text).text
        ).jsonObject
        val result = invoke(buildJsonObject {
            put("action", "set")
            put("preset", "fold_all")
            put("fold", JsonArray(names.map(::JsonPrimitive)))
        })
        assertEquals(names, result["skipped_locked_direct"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(setOf(plain.name), state.config.foldedTools)
        val item = invoke(buildJsonObject { put("action", "status"); put("filter", "direct") })["tools"]!!.jsonArray.single().jsonObject
        assertEquals(st.name, item["name"]!!.jsonPrimitive.content)
        assertTrue(item["locked_direct"]!!.jsonPrimitive.boolean)
        assertFalse(item["folded"]!!.jsonPrimitive.boolean)
    }
}
