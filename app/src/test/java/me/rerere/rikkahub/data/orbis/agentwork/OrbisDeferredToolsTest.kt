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
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.approval.awaitHostApproval
import me.rerere.rikkahub.data.ai.approval.matchesHostApproval
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.OrbisToolFoldingConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisDeferredToolsTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun sampleTool(
        name: String,
        description: String = "desc of $name",
        label: String? = null,
        needsApproval: Boolean = false,
        selected: Boolean = true,
    ): Tool = Tool(
        name = name,
        description = description,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("q", buildJsonObject { put("type", "string") })
                },
                required = listOf("q"),
            )
        },
        hostApproval = label?.let { HostToolApproval(stableId = "id:$name", label = it, revision = "r1") },
        needsApproval = { needsApproval },
        isSelected = { selected },
        execute = { input -> listOf(UIMessagePart.Text("ran:$name:$input")) },
    )

    @Test
    fun disabledPartitionPassesAllToolsThroughWithoutDeferredProxy() {
        val all = listOf(
            sampleTool("orbis_memory"),
            sampleTool("mcp__MDLmcp__order_food", label = "MCP MDLmcp · order_food"),
            sampleTool("cloud_reading_open"),
        )
        val result = partitionDeferredTools(all, enabled = false)
        assertEquals(all.map { it.name }, result.advertised.map { it.name })
        assertTrue(result.deferred.isEmpty())
        assertEquals(all.size, result.fullCatalog.size)
    }

    @Test
    fun enabledPartitionKeepsCoreStillerBrainPrivateAndPendingDirectAndFoldsOthers() {
        val all = listOf(
            sampleTool("orbis_memory"),
            sampleTool("compact"),
            sampleTool("orbis_private_room_write"),
            sampleTool("mcp__StillerBrain__recall", label = "MCP StillerBrain · recall"),
            sampleTool("mcp__MDLmcp__menu", label = "MCP MDLmcp · menu"),
            sampleTool("mcp__TencentDocs__create", label = "MCP TencentDocs · create"),
            sampleTool("cloud_reading_open"),
            sampleTool("companion_send_gift"),
            sampleTool("orbis_gallery_list"),
            sampleTool("mcp__AzhiVPS__run", label = "MCP AzhiVPS · run"),
        )
        val result = partitionDeferredTools(
            allTools = all,
            enabled = true,
            pendingToolNames = setOf("mcp__AzhiVPS__run"),
        )
        val advertisedNames = result.advertised.map { it.name }.toSet()
        val deferredNames = result.deferredNames

        assertTrue("orbis_memory" in advertisedNames)
        assertTrue("compact" in advertisedNames)
        assertTrue("orbis_private_room_write" in advertisedNames)
        assertTrue("mcp__StillerBrain__recall" in advertisedNames)
        assertTrue("mcp__AzhiVPS__run" in advertisedNames)
        assertTrue(DISCOVERY_TOOL in advertisedNames)
        assertTrue(DEFERRED_CALL_TOOL in advertisedNames)

        assertTrue("mcp__MDLmcp__menu" in deferredNames)
        assertTrue("mcp__TencentDocs__create" in deferredNames)
        assertTrue("cloud_reading_open" in deferredNames)
        assertTrue("companion_send_gift" in deferredNames)
        assertTrue("orbis_gallery_list" in deferredNames)
        assertFalse("mcp__MDLmcp__menu" in advertisedNames)
        assertEquals(all.size, result.fullCatalog.size)
    }

    @Test
    fun deferredCatalogIndexIsDeterministicAcrossInputOrdersForPrefixCacheStability() {
        val deferredA = listOf(
            sampleTool("mcp__TencentDocs__edit", label = "MCP TencentDocs · edit"),
            sampleTool("mcp__MDLmcp__menu", label = "MCP MDLmcp · menu"),
            sampleTool("cloud_reading_open"),
            sampleTool("companion_send_gift"),
            sampleTool("orbis_gallery_list"),
        )
        val deferredB = deferredA.reversed()
        assertEquals(buildDeferredCatalogIndex(deferredA), buildDeferredCatalogIndex(deferredB))
        assertEquals(
            buildDeferredCallTool(deferredA).description,
            buildDeferredCallTool(deferredB).description,
        )
    }

    @Test
    fun discoveryReturnsInvokeViaAndInlineSchemaForNarrowMatches() = runTest {
        val all = listOf(
            sampleTool("orbis_memory", description = "读取核心便签"),
            sampleTool("mcp__MDLmcp__coupon_list", description = "查看麦当劳优惠券", label = "MCP MDLmcp · coupon_list"),
            sampleTool("mcp__TencentDocs__sheet_read", description = "读取腾讯文档表格", label = "MCP TencentDocs · sheet_read"),
        )
        val partition = partitionDeferredTools(all, enabled = true)
        val discover = partition.advertised.first { it.name == DISCOVERY_TOOL }

        val narrow = json.parseToJsonElement(
            (discover.execute(buildJsonObject { put("query", "麦当劳") }).single() as UIMessagePart.Text).text
        ).jsonObject
        assertEquals(JsonPrimitive(true), narrow["ok"])
        assertEquals(JsonPrimitive(1), narrow["matches"])
        assertEquals(JsonPrimitive(2), narrow["deferred_count"])
        val hit = narrow["tools"]!!.jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("mcp__MDLmcp__coupon_list"), hit["name"])
        assertEquals(JsonPrimitive(DEFERRED_CALL_TOOL), hit["invoke_via"])
        assertNotNull("Narrow match (<=3) should inline parameters schema to save a round-trip", hit["parameters"])

        val directHit = json.parseToJsonElement(
            (discover.execute(buildJsonObject { put("name", "orbis_memory") }).single() as UIMessagePart.Text).text
        ).jsonObject["tools"]!!.jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("direct"), directHit["invoke_via"])
    }

    @Test
    fun resolveDeferredInvocationBindsApprovalToTargetAndRejectsUnsafeCalls() {
        val target = sampleTool(
            name = "mcp__AzhiVPS__exec",
            label = "MCP AzhiVPS · exec",
            needsApproval = true,
        )
        val privateTool = sampleTool("orbis_private_room_write")
        val compactTool = sampleTool("compact")
        val partition = partitionDeferredTools(listOf(target, privateTool, compactTool), enabled = true)

        val proxyCall = UIMessagePart.Tool(
            toolCallId = "call_1",
            toolName = DEFERRED_CALL_TOOL,
            input = """{"name":"mcp__AzhiVPS__exec","arguments":{"q":"uptime"}}""",
        )
        val resolved = resolveEffectiveToolInvocation(proxyCall, partition.advertised, partition.fullCatalog, json)
        assertTrue(resolved is ResolvedToolInvocation.Target)
        val resolvedTarget = resolved as ResolvedToolInvocation.Target
        assertTrue(resolvedTarget.isDeferredProxy)
        assertEquals("mcp__AzhiVPS__exec", resolvedTarget.definition.name)
        assertEquals("uptime", (resolvedTarget.arguments as JsonObject)["q"]?.jsonPrimitive?.content)

        // Host approval binds to the REAL target tool's identity and full proxy input (name + args)
        val pending = proxyCall.awaitHostApproval(resolvedTarget.definition)
        assertEquals(ToolApprovalState.Pending, pending.approvalState)
        assertEquals("MCP AzhiVPS · exec", pending.hostApproval?.label)
        assertTrue(pending.copy(approvalState = ToolApprovalState.Approved).matchesHostApproval(resolvedTarget.definition))
        // Tampering with target name or arguments invalidates the approval fingerprint
        val tampered = pending.copy(
            approvalState = ToolApprovalState.Approved,
            input = """{"name":"mcp__AzhiVPS__exec","arguments":{"q":"rm -rf /"}}""",
        )
        assertFalse(tampered.matchesHostApproval(resolvedTarget.definition))

        // Stringified JSON arguments fallback works gracefully
        val stringArgsCall = UIMessagePart.Tool(
            toolCallId = "call_str",
            toolName = DEFERRED_CALL_TOOL,
            input = """{"name":"mcp__AzhiVPS__exec","arguments":"{\"q\":\"date\"}"}""",
        )
        val resolvedStr = resolveEffectiveToolInvocation(stringArgsCall, partition.advertised, partition.fullCatalog, json)
        assertTrue(resolvedStr is ResolvedToolInvocation.Target)
        assertEquals("date", ((resolvedStr as ResolvedToolInvocation.Target).arguments as JsonObject)["q"]?.jsonPrimitive?.content)

        // Guardrails: recursion, private room, compact, unknown tool
        val recursiveCall = UIMessagePart.Tool("c2", DEFERRED_CALL_TOOL, """{"name":"$DEFERRED_CALL_TOOL"}""")
        val recursiveRes = resolveEffectiveToolInvocation(recursiveCall, partition.advertised, partition.fullCatalog, json)
        assertTrue(recursiveRes is ResolvedToolInvocation.ProxyError)
        assertTrue((recursiveRes as ResolvedToolInvocation.ProxyError).errorJson.contains("deferred_recursion_forbidden"))

        val privateProxyCall = UIMessagePart.Tool("c3", DEFERRED_CALL_TOOL, """{"name":"orbis_private_room_write","arguments":{}}""")
        val privateRes = resolveEffectiveToolInvocation(privateProxyCall, partition.advertised, partition.fullCatalog, json)
        assertTrue(privateRes is ResolvedToolInvocation.ProxyError)
        assertTrue((privateRes as ResolvedToolInvocation.ProxyError).errorJson.contains("deferred_private_tool_direct_only"))

        val compactProxyCall = UIMessagePart.Tool("c4", DEFERRED_CALL_TOOL, """{"name":"compact","arguments":{}}""")
        val compactRes = resolveEffectiveToolInvocation(compactProxyCall, partition.advertised, partition.fullCatalog, json)
        assertTrue(compactRes is ResolvedToolInvocation.ProxyError)
        assertTrue((compactRes as ResolvedToolInvocation.ProxyError).errorJson.contains("deferred_direct_only"))

        val unknownProxyCall = UIMessagePart.Tool("c5", DEFERRED_CALL_TOOL, """{"name":"nonexistent_tool"}""")
        val unknownRes = resolveEffectiveToolInvocation(unknownProxyCall, partition.advertised, partition.fullCatalog, json)
        assertTrue(unknownRes is ResolvedToolInvocation.ProxyError)
        assertTrue((unknownRes as ResolvedToolInvocation.ProxyError).errorJson.contains("deferred_tool_not_found"))

        // Direct call to a selected folded tool resolves cleanly with full approval binding,
        // while unselected or unknown tools still fail with NotProvided.
        val directFoldedCall = UIMessagePart.Tool("c6", "mcp__AzhiVPS__exec", """{"q":"whoami"}""")
        val directFoldedRes = resolveEffectiveToolInvocation(directFoldedCall, partition.advertised, partition.fullCatalog, json)
        assertTrue(directFoldedRes is ResolvedToolInvocation.Target)
        val directFoldedTarget = directFoldedRes as ResolvedToolInvocation.Target
        assertFalse(directFoldedTarget.isDeferredProxy)
        assertEquals("mcp__AzhiVPS__exec", directFoldedTarget.definition.name)
        assertEquals("whoami", (directFoldedTarget.arguments as JsonObject)["q"]?.jsonPrimitive?.content)

        val disabledTool = sampleTool("mcp__AzhiVPS__disabled", selected = false)
        val partitionWithDisabled = partitionDeferredTools(listOf(target, disabledTool), enabled = true)
        val directDisabledRes = resolveEffectiveToolInvocation(
            UIMessagePart.Tool("c7", "mcp__AzhiVPS__disabled", """{"q":"x"}"""),
            partitionWithDisabled.advertised,
            partitionWithDisabled.fullCatalog,
            json,
        )
        assertTrue(directDisabledRes is ResolvedToolInvocation.NotProvided)

        val directUnknownRes = resolveEffectiveToolInvocation(
            UIMessagePart.Tool("c8", "totally_unknown_tool", "{}"),
            partition.advertised,
            partition.fullCatalog,
            json,
        )
        assertTrue(directUnknownRes is ResolvedToolInvocation.NotProvided)
    }

    @Test
    fun pendingDeferredProxySurvivesToggleOffDuringApprovalResume() {
        val target = sampleTool("mcp__AzhiVPS__exec", label = "MCP AzhiVPS · exec", needsApproval = true)
        val pendingProxy = UIMessagePart.Tool(
            toolCallId = "call_resume",
            toolName = DEFERRED_CALL_TOOL,
            input = """{"name":"mcp__AzhiVPS__exec","arguments":{"q":"ok"}}""",
            approvalState = ToolApprovalState.Approved,
        )
        val messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pendingProxy)))
        assertTrue(hasPendingDeferredProxyCall(messages))

        val partition = partitionDeferredTools(
            allTools = listOf(target),
            enabled = false,
            forceIncludeProxy = hasPendingDeferredProxyCall(messages),
        )
        val resolved = resolveEffectiveToolInvocation(pendingProxy, partition.advertised, partition.fullCatalog, json)
        assertTrue(resolved is ResolvedToolInvocation.Target)
        assertEquals("mcp__AzhiVPS__exec", (resolved as ResolvedToolInvocation.Target).definition.name)
    }

    @Test
    fun approvalResolutionUnwrapsFoldedProxyAndHonorsMatchesHostApproval() {
        val themeTool = sampleTool("orbis_theme", label = "编辑与预览 AI 主题装扮", needsApproval = true)
        val mcpTool = sampleTool("mcp__AzhiVPS__exec", label = "MCP AzhiVPS · exec", needsApproval = true)
        val fullCatalog = listOf(themeTool, mcpTool)

        // Folded proxy call awaiting approval (orbis_tool_call -> orbis_theme)
        val pendingThemeProxy = UIMessagePart.Tool(
            toolCallId = "call_theme",
            toolName = DEFERRED_CALL_TOOL,
            input = """{"name":"orbis_theme","arguments":{"action":"apply"}}""",
        ).awaitHostApproval(themeTool)
        val resolvedTheme = resolveToolDefinitionForApproval(
            pending = pendingThemeProxy,
            fullCatalog = fullCatalog,
            deferLowFrequencyTools = true,
            json = json,
        )
        assertNotNull(resolvedTheme)
        assertEquals("orbis_theme", resolvedTheme!!.name)
        assertTrue(pendingThemeProxy.matchesHostApproval(resolvedTheme))

        // Survives even if the user toggled deferred folding off while the card was pending
        val resolvedAfterToggleOff = resolveToolDefinitionForApproval(
            pending = pendingThemeProxy,
            fullCatalog = fullCatalog,
            deferLowFrequencyTools = false,
            json = json,
        )
        assertNotNull(resolvedAfterToggleOff)
        assertEquals("orbis_theme", resolvedAfterToggleOff!!.name)
        assertTrue(pendingThemeProxy.matchesHostApproval(resolvedAfterToggleOff))

        // Custom user folding config folding a direct tool also unwraps cleanly
        val customConfig = OrbisToolFoldingConfig(useDefaultPreset = false, foldedTools = setOf("mcp__AzhiVPS__exec"))
        val pendingMcpProxy = UIMessagePart.Tool(
            toolCallId = "call_mcp",
            toolName = DEFERRED_CALL_TOOL,
            input = """{"name":"mcp__AzhiVPS__exec","arguments":{"q":"ls"}}""",
        ).awaitHostApproval(mcpTool)
        val resolvedMcp = resolveToolDefinitionForApproval(
            pending = pendingMcpProxy,
            fullCatalog = fullCatalog,
            deferLowFrequencyTools = true,
            foldingConfig = customConfig,
            json = json,
        )
        assertNotNull(resolvedMcp)
        assertEquals("mcp__AzhiVPS__exec", resolvedMcp!!.name)
        assertTrue(pendingMcpProxy.matchesHostApproval(resolvedMcp))

        // Unknown target inside proxy still returns null so approval safely fails closed
        val missingProxy = UIMessagePart.Tool(
            toolCallId = "call_missing",
            toolName = DEFERRED_CALL_TOOL,
            input = """{"name":"removed_tool","arguments":{}}""",
        )
        assertNull(resolveToolDefinitionForApproval(missingProxy, fullCatalog, deferLowFrequencyTools = true, json = json))
    }

    @Test
    fun legacyProxyCallAfterFoldingDisabledOrAllDirectStillUnwrapsSafely() {
        val shell = sampleTool("workspace_shell", label = "工作区终端", needsApproval = true)
        val time = sampleTool("get_time_info", label = "获取当前时间", needsApproval = false)
        val disabled = Tool(
            name = "mcp__AzhiVPS__disabled",
            description = "已停用工具",
            isSelected = { false },
            execute = { emptyList() },
        )
        val allTools = listOf(shell, time, disabled)

        // Case 1: Folding turned off (`enabled = false`) -> `orbis_tool_call` is not advertised.
        val offPartition = partitionDeferredTools(allTools, enabled = false)
        assertFalse(offPartition.advertised.any { it.name == DEFERRED_CALL_TOOL })

        val resolvedShell = resolveEffectiveToolInvocation(
            UIMessagePart.Tool("c_shell", DEFERRED_CALL_TOOL, """{"name":"workspace_shell","arguments":{"cmd":"ls"}}"""),
            offPartition.advertised,
            offPartition.fullCatalog,
            json,
        )
        assertTrue(resolvedShell is ResolvedToolInvocation.Target)
        assertEquals("workspace_shell", (resolvedShell as ResolvedToolInvocation.Target).definition.name)
        assertTrue(resolvedShell.isDeferredProxy)

        // Case 2: Folding enabled with `useDefaultPreset = false` and 0 folded tools (all-direct).
        val allDirectPartition = partitionDeferredTools(
            allTools,
            enabled = true,
            foldingConfig = OrbisToolFoldingConfig(useDefaultPreset = false),
        )
        assertFalse(allDirectPartition.advertised.any { it.name == DEFERRED_CALL_TOOL })
        val resolvedTime = resolveEffectiveToolInvocation(
            UIMessagePart.Tool("c_time", DEFERRED_CALL_TOOL, """{"name":"get_time_info","arguments":{}}"""),
            allDirectPartition.advertised,
            allDirectPartition.fullCatalog,
            json,
        )
        assertTrue(resolvedTime is ResolvedToolInvocation.Target)
        assertEquals("get_time_info", (resolvedTime as ResolvedToolInvocation.Target).definition.name)

        // Guardrails remain intact: disabled/unknown tools, private room, compact, and empty-tool turns are blocked.
        val disabledRes = resolveEffectiveToolInvocation(
            UIMessagePart.Tool("c_dis", DEFERRED_CALL_TOOL, """{"name":"mcp__AzhiVPS__disabled","arguments":{}}"""),
            offPartition.advertised,
            offPartition.fullCatalog,
            json,
        )
        assertTrue(disabledRes is ResolvedToolInvocation.ProxyError)

        val privateRes = resolveEffectiveToolInvocation(
            UIMessagePart.Tool("c_priv", DEFERRED_CALL_TOOL, """{"name":"orbis_private_room_write","arguments":{}}"""),
            offPartition.advertised,
            offPartition.fullCatalog,
            json,
        )
        assertTrue(privateRes is ResolvedToolInvocation.ProxyError)

        val emptyTurnRes = resolveEffectiveToolInvocation(
            UIMessagePart.Tool("c_empty", DEFERRED_CALL_TOOL, """{"name":"get_time_info","arguments":{}}"""),
            emptyList(),
            emptyList(),
            json,
        )
        assertTrue(emptyTurnRes is ResolvedToolInvocation.NotProvided)
    }

    @Test
    fun settingsAndAssistantDeserializeCleanlyWithBackwardCompatibleDefaults() {
        val display = json.decodeFromString(DisplaySetting.serializer(), "{}")
        assertTrue(display.enableInAppGlobalFloatingChat)

        val assistant = json.decodeFromString(Assistant.serializer(), "{}")
        assertFalse(assistant.orbisDeferredToolsEnabled)
    }
}
