package me.rerere.rikkahub.data.orbis.agentwork

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.approval.ToolApprovalStore
import me.rerere.rikkahub.data.ai.approval.bindToolApproval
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
    fun approvalScopedBindingRemainsDirectAndChecksTheRemoteName() {
        val store = ToolApprovalStore(read = { null }, write = {})
        val owner = kotlin.uuid.Uuid.random().toString()
        val bound = bindToolApproval(mcp("test", "stbrain_open"), owner, store)
        val other = bindToolApproval(plain, owner, store)
        val config = OrbisToolFoldingConfig(foldedTools = setOf(bound.name))
        val partition = partitionDeferredTools(listOf(bound, other), true, foldingConfig = config)
        assertEquals(listOf(other), partition.deferred)
        assertSame(bound, (partition.resolve(bound.name, false) as ResolvedToolInvocation.Target).definition)
        assertTrue(partition.resolve(bound.name, true) is ResolvedToolInvocation.ProxyError)
        assertTrue(bound.needsApproval(args))
        assertFalse(bindToolApproval(mcp(marker = "wrong"), owner, store).requiresStDirectCall())
        assertFalse(bindToolApproval(mcp(contract = "other"), owner, store).requiresStDirectCall())
        assertFalse(bound.copy(hostApproval = bound.hostApproval!!.copy(
            stableId = "$owner:local:mcp:fixture:stbrain_open",
        )).requiresStDirectCall())
    }

    @Test
    fun foldingStatusAndPresetUseOnlyThisGenerationsFinalSelectedCatalog() = runTest {
        var state = OrbisToolFoldingSnapshot(true, OrbisToolFoldingConfig())
        val st = bindToolApproval(mcp("test", "stbrain_open"), kotlin.uuid.Uuid.random().toString(),
            ToolApprovalStore(read = { null }, write = {}))
        val controller = createOrbisToolFoldingTool(
            readState = { state },
            saveState = { enabled, config -> state = OrbisToolFoldingSnapshot(enabled, config); true },
            catalogProvider = { listOf(st, plain) },
        )
        val context = listOf("compact", "context_compaction_status", "context_compaction_history", "orbis_model_timeline")
            .map { name -> Tool(name, "test", execute = { error("catalog only") }) }
        fun turn(extra: List<Tool>): Tool {
            val tools = listOf(controller, st, plain.copy(isSelected = { false })) + extra
            val part = partitionDeferredTools(bindToolFoldingCatalog(tools), enabled = true)
            return (part.resolve(TOOL_FOLDING_TOOL, false) as ResolvedToolInvocation.Target).definition
        }
        val first = turn(context)
        val second = turn(emptyList())
        suspend fun call(tool: Tool, input: JsonObject) = Json.parseToJsonElement(
            (tool.execute(input).single() as UIMessagePart.Text).text
        ).jsonObject
        val status = buildJsonObject { put("action", "status") }
        assertEquals(2, call(second, status).getValue("total_tools").jsonPrimitive.int)
        val report = call(first, status)
        assertEquals(6, report.getValue("total_tools").jsonPrimitive.int)
        assertEquals(6, report.getValue("direct_count").jsonPrimitive.int)
        assertEquals(0, report.getValue("folded_count").jsonPrimitive.int)
        assertEquals(2, call(second, status).getValue("total_tools").jsonPrimitive.int)
        val saved = call(first, buildJsonObject { put("action", "set"); put("preset", "fold_all") })
        assertTrue(saved.getValue("saved").jsonPrimitive.boolean)
        assertEquals(context.drop(1).map { it.name }.toSet(), state.config.foldedTools)
        assertEquals(3, call(first, status).getValue("folded_count").jsonPrimitive.int)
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

    @Test
    fun foldingOnlyLockedToolWithMasterSwitchOffPreservesDisabledStateAndStatusQueriesLongAsciiOriginalName() = runTest {
        val longAsciiServer = "stvs".repeat(14)
        val stOpen = mcp(server = longAsciiServer, name = "stbrain_open")
        val raw = requireNotNull(stOpen.originalMcpName)
        val alias = stOpen.name
        assertFalse(raw == alias)
        assertFalse("Hashed alias should truncate remote tool suffix", alias.contains("stbrain_open"))

        // 1. Master switch OFF + default preset ON: folding ONLY locked stbrain_open (by raw OR alias)
        //    must report skipped_locked_direct WITHOUT turning enabled=true (ordinary tools stay direct).
        for (target in listOf(raw, alias)) {
            var state = OrbisToolFoldingSnapshot(enabled = false, config = OrbisToolFoldingConfig(useDefaultPreset = true))
            val controller = createOrbisToolFoldingTool(
                readState = { state },
                saveState = { enabled, config -> state = OrbisToolFoldingSnapshot(enabled, config); true },
                catalogProvider = { listOf(stOpen, plain) },
            )
            val result = Json.parseToJsonElement(
                (controller.execute(buildJsonObject {
                    put("action", "set")
                    put("fold", JsonArray(listOf(JsonPrimitive(target))))
                }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertTrue(result["ok"]!!.jsonPrimitive.boolean)
            assertFalse("Master switch must remain OFF when every fold target was skipped as locked", state.enabled)
            assertFalse(result["enabled"]!!.jsonPrimitive.boolean)
            assertEquals(0, result["folded_count"]!!.jsonPrimitive.int)
            assertEquals(listOf(target), result["skipped_locked_direct"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertTrue(partitionDeferredTools(listOf(stOpen, plain), enabled = state.enabled, foldingConfig = state.config).deferred.isEmpty())
        }

        // 2. status query finds legal >64-char ASCII MCP tool by BOTH original tool name ("stbrain_open") and model alias.
        val state = OrbisToolFoldingSnapshot(enabled = false, config = OrbisToolFoldingConfig(useDefaultPreset = true))
        val controller = createOrbisToolFoldingTool(
            readState = { state },
            saveState = { _, _ -> true },
            catalogProvider = { listOf(stOpen, plain) },
        )
        for (q in listOf("stbrain_open", alias)) {
            val statusRes = Json.parseToJsonElement(
                (controller.execute(buildJsonObject {
                    put("action", "status")
                    put("query", q)
                }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals("Query '$q' should match exactly 1 tool", 1, statusRes["matched"]!!.jsonPrimitive.int)
            val item = statusRes["tools"]!!.jsonArray.single().jsonObject
            assertEquals(alias, item["name"]!!.jsonPrimitive.content)
            assertEquals(raw, item["original_name"]!!.jsonPrimitive.content)
            assertFalse(item["folded"]!!.jsonPrimitive.boolean)
            assertTrue(item["locked_direct"]!!.jsonPrimitive.boolean)
        }
    }

    @Test
    fun unfoldingLockedStToolDoesNotConsumePinnedDirectQuotaEvenAt500Cap() = runTest {
        val longAsciiServer = "stvs".repeat(14)
        val stOpen = mcp(server = longAsciiServer, name = "stbrain_open")
        val raw = requireNotNull(stOpen.originalMcpName)
        val alias = stOpen.name
        val existing500Pins = (1..500).map { "mcp__other__tool_$it" }.toSet()

        for (target in listOf(raw, alias)) {
            var state = OrbisToolFoldingSnapshot(
                enabled = true,
                config = OrbisToolFoldingConfig(
                    useDefaultPreset = true,
                    pinnedDirectTools = existing500Pins,
                    compactDirectDescriptions = false,
                ),
            )
            val controller = createOrbisToolFoldingTool(
                readState = { state },
                saveState = { enabled, config -> state = OrbisToolFoldingSnapshot(enabled, config); true },
                catalogProvider = { listOf(stOpen, plain) },
            )
            val result = Json.parseToJsonElement(
                (controller.execute(buildJsonObject {
                    put("action", "set")
                    put("compact_direct", true)
                    put("unfold", JsonArray(listOf(JsonPrimitive(target))))
                }).single() as UIMessagePart.Text).text
            ).jsonObject
            assertTrue("Unfolding locked ST tool ($target) must not blow 500 pinned cap", result["ok"]!!.jsonPrimitive.boolean)
            assertTrue(result["saved"]!!.jsonPrimitive.boolean)
            assertTrue(state.config.compactDirectDescriptions)
            assertEquals(500, state.config.pinnedDirectTools.size)
            assertFalse(raw in state.config.pinnedDirectTools)
            assertFalse(alias in state.config.pinnedDirectTools)
            assertFalse(isToolFolded(stOpen, state.config))
        }
    }
}
