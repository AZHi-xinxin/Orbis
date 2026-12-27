package me.rerere.rikkahub.ui.pages.orbis

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.mcpModelName
import me.rerere.rikkahub.data.ai.mcp.withMcpModelName
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.OrbisToolFoldingConfig
import me.rerere.rikkahub.data.orbis.agentwork.AgentCatalogReceipt
import me.rerere.rikkahub.data.orbis.agentwork.OrbisToolFoldingSnapshot
import me.rerere.rikkahub.data.orbis.agentwork.applyToolFoldingUpdate
import me.rerere.rikkahub.data.orbis.agentwork.partitionDeferredTools
import me.rerere.rikkahub.data.orbis.agentwork.toggleToolFoldingInConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisToolFoldingBindingTest {
    private val manage = McpTool(
        name = "stbrain_manage",
        inputSchema = InputSchema.Obj(buildJsonObject {
            put("execution_ref", buildJsonObject {
                put("type", "string")
                put("x-stbrain-execution-contract", "st-execution/1")
                put("x-stbrain-execution-tool", "stbrain_manage")
            })
        }),
    )

    private fun server(name: String, enabled: Boolean = true, tool: McpTool = manage) =
        McpServerConfig.StreamableHTTPServer(
            commonOptions = McpCommonOptions(name = name, enable = enabled, tools = listOf(tool)),
            url = "https://example.invalid/mcp",
        )

    @Test fun locksOnlyLiveBoundToolsWithExecutionMetadata() {
        val live = server("stvs")
        val plain = server("plain", tool = manage.copy(inputSchema = null))
        val disabled = server("off", enabled = false)
        val muted = server("muted", tool = manage.copy(enable = false))
        val other = server("other")
        val owner = Assistant(mcpServers = setOf(live.id, plain.id, disabled.id, muted.id))
        val selected = Assistant(mcpServers = setOf(other.id))
        val settings = Settings(
            assistants = listOf(owner, selected), assistantId = selected.id,
            mcpServers = listOf(live, plain, disabled, muted, other),
        )
        val locks = collectAssistantLockedDirectNames(owner, settings)
        assertEquals(setOf("mcp__stvs__stbrain_manage"), locks)
        val rows = buildToolFoldingUiEntries(
            listOf("mcp__stvs__stbrain_manage", "mcp__plain__stbrain_manage"),
            true, OrbisToolFoldingConfig(), locks,
        ).associateBy { it.name }
        assertTrue(rows.getValue("mcp__stvs__stbrain_manage").isLockedDirect)
        assertFalse(rows.getValue("mcp__stvs__stbrain_manage").isFolded)
        assertFalse(rows.getValue("mcp__plain__stbrain_manage").isLockedDirect)
        assertTrue(collectAssistantLockedDirectNames(owner.copy(mcpServers = emptySet()), settings).isEmpty())
    }

    @Test fun savedFoldsAndFoldAllRespectBothRawNameAndModelAlias() {
        val namespace = "stvs".repeat(14)
        val live = server(namespace)
        val raw = "mcp__${namespace}__stbrain_manage"
        val alias = mcpModelName(raw)
        assertFalse(raw == alias)
        val legacy = OrbisToolFoldingConfig(useDefaultPreset = false, foldedTools = setOf(alias, raw))
        val owner = Assistant(mcpServers = setOf(live.id), orbisToolFolding = legacy)
        val settings = Settings(assistants = listOf(owner), assistantId = owner.id, mcpServers = listOf(live))
        val locks = collectAssistantLockedDirectNames(owner, settings)
        assertEquals(setOf(raw, alias), locks)
        val ordinary = "mcp__other__read"
        val names = listOf(raw, alias, ordinary)
        for (enabled in listOf(true, false)) {
            val rows = buildToolFoldingUiEntries(names, enabled, legacy, locks)
            assertEquals(locks, rows.filter { it.isLockedDirect }.map { it.name }.toSet())
            assertTrue(rows.none { it.isFolded })
        }
        val next = applyToolFoldingUpdate(
            current = OrbisToolFoldingSnapshot(true, legacy),
            allToolNames = names, preset = "fold_all", lockedDirectNames = locks,
        ).first
        assertEquals(setOf(ordinary), next.config.foldedTools)
        assertEquals(setOf(alias, raw), legacy.foldedTools)
    }

    @Test fun uiAndRuntimeParityAcrossAliasesStillerBrainVariantsAndUnfoldCleanup() {
        val plainTool = McpTool(name = "stbrain_recall", inputSchema = null)
        val serverNames = listOf(
            "stvs",
            "StillerBrain",
            "StillerBrain Pro",
            "StillerBrain 个人",
            "我的ST记忆库",
            "my.custom-server.v2",
            "very_long_server_name_exceeding_sixty_four_characters_boundary_check",
        )
        for (serverName in serverNames) {
            val mcpServer = server(name = serverName, tool = plainTool)
            val raw = "mcp__${serverName}__${plainTool.name}"
            val alias = mcpModelName(raw)
            val runtimeTool = Tool(
                name = raw,
                description = "synthetic mcp recall",
                parameters = { InputSchema.Obj(buildJsonObject {}) },
                hostApproval = HostToolApproval("mcp:${mcpServer.id}:${plainTool.name}", "1", "MCP $serverName · ${plainTool.name}"),
                execute = { emptyList() },
            ).withMcpModelName()
            val receipt = AgentCatalogReceipt(
                at = 1_000L,
                conversation = "conv-1",
                names = listOf(runtimeTool.name),
                fullNames = listOf(runtimeTool.name),
            )

            val configs = listOf(
                OrbisToolFoldingConfig(useDefaultPreset = true),
                OrbisToolFoldingConfig(useDefaultPreset = false),
                OrbisToolFoldingConfig(useDefaultPreset = false, foldedTools = setOf(alias)),
                OrbisToolFoldingConfig(useDefaultPreset = false, foldedTools = setOf(raw)),
                OrbisToolFoldingConfig(useDefaultPreset = true, foldedTools = setOf(alias)),
                OrbisToolFoldingConfig(useDefaultPreset = true, pinnedDirectTools = setOf(alias)),
                OrbisToolFoldingConfig(useDefaultPreset = true, foldedTools = setOf(raw), pinnedDirectTools = setOf(alias)),
            )

            for (config in configs) {
                val owner = Assistant(
                    mcpServers = setOf(mcpServer.id),
                    orbisDeferredToolsEnabled = true,
                    orbisToolFolding = config,
                )
                val settings = Settings(assistants = listOf(owner), assistantId = owner.id, mcpServers = listOf(mcpServer))
                val model = collectAssistantToolFoldingModel(owner, settings, receipt)
                // Receipt hashed alias must collapse into the single readable raw row (no duplicate row).
                if (alias != raw) {
                    assertTrue("Expected canonical raw row for $serverName", raw in model.toolNames)
                    assertFalse("Duplicate alias row leaked for $serverName", alias in model.toolNames)
                }
                val uiRow = buildToolFoldingUiEntries(
                    toolNames = model.toolNames,
                    enabled = true,
                    config = config,
                    lockedDirectNames = model.lockedDirectNames,
                    extraAliasesByName = model.aliasGroups,
                    approvalLabelsByName = model.approvalLabels,
                ).single { it.name == raw }

                val runtimePartition = partitionDeferredTools(
                    allTools = listOf(runtimeTool),
                    enabled = true,
                    foldingConfig = config,
                )
                val runtimeFolded = runtimeTool.name in runtimePartition.deferredNames
                assertEquals(
                    "UI/runtime folding mismatch for server=$serverName config=$config",
                    runtimeFolded,
                    uiRow.isFolded,
                )

                // Toggling from UI MUST flip runtime folding on the very next turn and scrub stale aliases.
                val flippedConfig = toggleToolFoldingInConfig(
                    config = config,
                    toolName = uiRow.name,
                    fold = !uiRow.isFolded,
                    extraAliases = uiRow.aliases,
                )
                val flippedPartition = partitionDeferredTools(
                    allTools = listOf(runtimeTool),
                    enabled = true,
                    foldingConfig = flippedConfig,
                )
                val flippedRuntimeFolded = runtimeTool.name in flippedPartition.deferredNames
                assertEquals(
                    "UI toggle did not take effect at runtime for server=$serverName config=$config",
                    !uiRow.isFolded,
                    flippedRuntimeFolded,
                )
            }
        }
    }

    @Test fun disabledMasterSwitchSeparatesPreselectionFromEffectiveFoldedStateForBothCompactModes() {
        val longAsciiServer = "stvs".repeat(14) // Valid ASCII server name per ChatToolFactory (>64-char full name)
        val plainTool = McpTool(name = "stbrain_recall", inputSchema = null)
        val mcpServer = server(name = longAsciiServer, tool = plainTool)
        val raw = "mcp__${longAsciiServer}__${plainTool.name}"
        val runtimeTool = Tool(
            name = raw,
            description = "synthetic recall",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            hostApproval = HostToolApproval("mcp:${mcpServer.id}:${plainTool.name}", "1", "MCP $longAsciiServer · ${plainTool.name}"),
            execute = { emptyList() },
        ).withMcpModelName()

        for (compact in listOf(false, true)) {
            val config = OrbisToolFoldingConfig(
                useDefaultPreset = true,
                compactDirectDescriptions = compact,
            )
            val owner = Assistant(
                mcpServers = setOf(mcpServer.id),
                orbisDeferredToolsEnabled = false,
                orbisToolFolding = config,
            )
            val settings = Settings(assistants = listOf(owner), assistantId = owner.id, mcpServers = listOf(mcpServer))
            val model = collectAssistantToolFoldingModel(owner, settings, receipt = null)
            val row = buildToolFoldingUiEntries(
                toolNames = model.toolNames,
                enabled = false,
                config = config,
                lockedDirectNames = model.lockedDirectNames,
                extraAliasesByName = model.aliasGroups,
                approvalLabelsByName = model.approvalLabels,
            ).single { it.name == raw }

            val runtimePartition = partitionDeferredTools(
                allTools = listOf(runtimeTool),
                enabled = false,
                foldingConfig = config,
            )
            assertTrue("Runtime folds 0 tools when master switch is OFF (compact=$compact)", runtimePartition.deferredNames.isEmpty())
            assertFalse("UI effective isFolded must match runtime (false) when master switch is OFF", row.isFolded)
            assertTrue("UI preselection flag preserves saved/default fold choice for when master switch turns on", row.isSelectedToFold)
        }
    }

    @Test fun foldAllRespects500OverrideCapEndToEndThroughSettingsScopeWithoutSilentTruncation() {
        val owner = Assistant()
        var settings = Settings(assistants = listOf(owner), assistantId = owner.id)
        val ownerId = owner.id.toString()

        // 500 ordinary tools: exact boundary succeeds and persists all 500 without loss.
        val tools500 = (1..500).map { i ->
            Tool(name = "mcp__srv__tool_$i", description = "d", parameters = { InputSchema.Obj(buildJsonObject {}) }, execute = { emptyList() })
        }
        val controller500 = me.rerere.rikkahub.data.orbis.agentwork.createOrbisToolFoldingTool(
            readState = {
                settings.assistants.single { it.id == owner.id }.let {
                    OrbisToolFoldingSnapshot(it.orbisDeferredToolsEnabled, it.orbisToolFolding)
                }
            },
            saveState = { en, cfg ->
                settings = orbisSettingsWithToolFolding(settings, ownerId, en, cfg)
                true
            },
            catalogProvider = { tools500 },
        )
        val res500 = kotlinx.coroutines.runBlocking {
            kotlinx.serialization.json.Json.parseToJsonElement(
                (controller500.execute(buildJsonObject { put("action", "set"); put("preset", "fold_all") })
                    .single() as me.rerere.ai.ui.UIMessagePart.Text).text
            ).jsonObject
        }
        assertEquals(kotlinx.serialization.json.JsonPrimitive(true), res500["ok"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive(500), res500["folded_count"])
        val saved500 = settings.assistants.single { it.id == owner.id }
        assertEquals(500, saved500.orbisToolFolding.foldedTools.size)
        assertEquals(500, partitionDeferredTools(tools500, enabled = true, foldingConfig = saved500.orbisToolFolding).deferred.size)

        // 501 ordinary tools: must fail closed with override_limit_exceeded instead of silently truncating to 500 and claiming 501.
        val before501 = settings
        val tools501 = tools500 + Tool(
            name = "mcp__srv__tool_501",
            description = "d",
            parameters = { InputSchema.Obj(buildJsonObject {}) },
            execute = { emptyList() },
        )
        val controller501 = me.rerere.rikkahub.data.orbis.agentwork.createOrbisToolFoldingTool(
            readState = {
                settings.assistants.single { it.id == owner.id }.let {
                    OrbisToolFoldingSnapshot(it.orbisDeferredToolsEnabled, it.orbisToolFolding)
                }
            },
            saveState = { en, cfg ->
                settings = orbisSettingsWithToolFolding(settings, ownerId, en, cfg)
                true
            },
            catalogProvider = { tools501 },
        )
        val res501 = kotlinx.coroutines.runBlocking {
            kotlinx.serialization.json.Json.parseToJsonElement(
                (controller501.execute(buildJsonObject { put("action", "set"); put("preset", "fold_all") })
                    .single() as me.rerere.ai.ui.UIMessagePart.Text).text
            ).jsonObject
        }
        assertEquals(kotlinx.serialization.json.JsonPrimitive(false), res501["ok"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive(false), res501["saved"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive("override_limit_exceeded"), res501["code"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive(500), res501["limit"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive(501), res501["requested_count"])
        assertEquals(before501, settings)
    }

    @Test fun recentReceiptCatalogSeparatesActiveCountsAndFoldAllFromUnenabledLocalPreconfig() {
        val owner = Assistant(orbisDeferredToolsEnabled = true, orbisToolFolding = OrbisToolFoldingConfig(useDefaultPreset = true))
        val settings = Settings(assistants = listOf(owner), assistantId = owner.id)

        // 1. Receipt with 358 ordinary tools: UI model keeps only those 358 active items (not 358+143=501),
        //    so fold_all succeeds with 358 and never overflows the 500 override cap.
        val names358 = (1..358).map { "mcp__srv__tool_$it" }
        val receipt358 = AgentCatalogReceipt(at = 1_000L, conversation = "c1", names = names358, fullNames = names358)
        val model358 = collectAssistantToolFoldingModel(owner, settings, receipt358)
        assertTrue(model358.hasRecentCatalog)
        assertEquals(358, model358.toolNames.size)
        assertFalse("workspace_session" in model358.toolNames)
        assertTrue("workspace_session" in model358.preconfigurableLocalToolNames)
        val foldAll358 = applyToolFoldingUpdate(
            current = OrbisToolFoldingSnapshot(true, owner.orbisToolFolding),
            allToolNames = model358.toolNames,
            lockedDirectNames = model358.lockedDirectNames,
            aliasGroups = model358.aliasGroups,
            preset = "fold_all",
        ).first
        assertEquals(358, foldAll358.config.foldedTools.size)
        assertEquals(null, me.rerere.rikkahub.data.orbis.agentwork.toolFoldingOverrideLimitViolation(foldAll358.config))

        // 2. Receipt with 1 ordinary tool: default UI active foldedCount is 1 (matching runtime & AI status), not 95.
        val receipt1 = AgentCatalogReceipt(at = 2_000L, conversation = "c1", names = listOf("mcp__srv__only_one"), fullNames = listOf("mcp__srv__only_one"))
        val model1 = collectAssistantToolFoldingModel(owner, settings, receipt1)
        val entries1 = buildToolFoldingUiEntries(model1.toolNames, enabled = true, config = owner.orbisToolFolding, lockedDirectNames = model1.lockedDirectNames)
        assertEquals(1, entries1.size)
        assertEquals(1, entries1.count { it.isFolded })

        // 3. No receipt yet: pre-configuration catalog still includes built-in local tools.
        val modelNoReceipt = collectAssistantToolFoldingModel(owner, settings, receipt = null)
        assertFalse(modelNoReceipt.hasRecentCatalog)
        assertTrue("orbis_sentinel_read" in modelNoReceipt.toolNames)
        assertTrue(modelNoReceipt.preconfigurableLocalToolNames.isEmpty())
    }

    @Test fun preselectingOutOfReceiptToolsAndLiveMcpNeverInflatesActiveCatalogOrFoldAll() {
        val outOfReceiptLockedServer = server(name = "st_new_bound", tool = manage)
        val outOfReceiptLockedRaw = "mcp__st_new_bound__stbrain_manage"
        val outOfReceiptPlainServer = server(name = "plain_new", tool = McpTool(name = "extra_tool", inputSchema = null))
        val outOfReceiptPlainRaw = "mcp__plain_new__extra_tool"
        val preItem = "workspace_session"

        for (useDefaultPreset in listOf(false, true)) {
            for (count in listOf(1, 500)) {
                val runtimeTools = (0 until count).map { idx ->
                    Tool(
                        name = "mcp__demo__ordinary_$idx",
                        description = "ordinary $idx",
                        parameters = { InputSchema.Obj(buildJsonObject {}) },
                        execute = { emptyList() },
                    )
                }
                val receiptNames = runtimeTools.map { it.name }
                val receipt = AgentCatalogReceipt(
                    at = 1_000L,
                    conversation = "c1",
                    names = receiptNames,
                    fullNames = receiptNames,
                )
                val initialConfig = OrbisToolFoldingConfig(useDefaultPreset = useDefaultPreset)
                var owner = Assistant(
                    mcpServers = setOf(outOfReceiptLockedServer.id, outOfReceiptPlainServer.id),
                    orbisDeferredToolsEnabled = true,
                    orbisToolFolding = initialConfig,
                )
                var settings = Settings(
                    assistants = listOf(owner),
                    assistantId = owner.id,
                    mcpServers = listOf(outOfReceiptLockedServer, outOfReceiptPlainServer),
                )

                // No-receipt mode keeps live MCP + local tools available for pre-configuration.
                val noReceipt = collectAssistantToolFoldingModel(owner, settings, receipt = null)
                assertFalse(noReceipt.hasRecentCatalog)
                assertTrue(preItem in noReceipt.toolNames)
                assertTrue(outOfReceiptLockedRaw in noReceipt.toolNames)
                assertTrue(outOfReceiptPlainRaw in noReceipt.toolNames)

                // With a recent receipt, active catalog strictly equals the canonicalized receipt entries.
                val before = collectAssistantToolFoldingModel(owner, settings, receipt)
                assertTrue(before.hasRecentCatalog)
                assertEquals(count, before.toolNames.size)
                assertTrue(preItem in before.preconfigurableLocalToolNames)
                assertTrue(outOfReceiptLockedRaw in before.preconfigurableLocalToolNames)
                assertTrue(outOfReceiptPlainRaw in before.preconfigurableLocalToolNames)
                assertFalse(preItem in before.toolNames)
                assertFalse(outOfReceiptLockedRaw in before.toolNames)
                assertFalse(outOfReceiptPlainRaw in before.toolNames)

                // Pre-select workspace_session (fold when preset=false, unfold when preset=true) and persist.
                val beforePreRows = buildToolFoldingUiEntries(
                    toolNames = before.preconfigurableLocalToolNames,
                    enabled = false,
                    config = initialConfig,
                    lockedDirectNames = before.lockedDirectNames,
                    extraAliasesByName = before.aliasGroups,
                    approvalLabelsByName = before.approvalLabels,
                ).associateBy { it.name }
                assertTrue(beforePreRows.getValue(outOfReceiptLockedRaw).isLockedDirect)
                assertTrue(beforePreRows.getValue(outOfReceiptLockedRaw).isBindingLocked)
                val targetRow = beforePreRows.getValue(preItem)
                assertFalse(targetRow.isLockedDirect)
                val toggledConfig = toggleToolFoldingInConfig(
                    config = initialConfig,
                    toolName = preItem,
                    fold = !targetRow.isSelectedToFold,
                    extraAliases = targetRow.aliases,
                )
                val (savedSettings, found) = orbisSettingsWithToolFoldingChecked(
                    current = settings,
                    ownerId = owner.id.toString(),
                    enabled = true,
                    config = toggledConfig,
                )
                assertTrue(found)
                settings = savedSettings
                owner = settings.assistants.single { it.id == owner.id }

                // Recompute model after saving preselection: item must remain in preconfigurable, NEVER jump into toolNames.
                val after = collectAssistantToolFoldingModel(owner, settings, receipt)
                assertEquals(count, after.toolNames.size)
                assertFalse(preItem in after.toolNames)
                assertTrue(preItem in after.preconfigurableLocalToolNames)
                assertFalse(outOfReceiptPlainRaw in after.toolNames)
                assertTrue(outOfReceiptPlainRaw in after.preconfigurableLocalToolNames)

                val afterActiveRows = buildToolFoldingUiEntries(
                    toolNames = after.toolNames,
                    enabled = true,
                    config = owner.orbisToolFolding,
                    lockedDirectNames = after.lockedDirectNames,
                    extraAliasesByName = after.aliasGroups,
                    approvalLabelsByName = after.approvalLabels,
                )
                val afterPreRow = buildToolFoldingUiEntries(
                    toolNames = after.preconfigurableLocalToolNames,
                    enabled = false,
                    config = owner.orbisToolFolding,
                    lockedDirectNames = after.lockedDirectNames,
                    extraAliasesByName = after.aliasGroups,
                    approvalLabelsByName = after.approvalLabels,
                ).single { it.name == preItem }
                assertEquals(!targetRow.isSelectedToFold, afterPreRow.isSelectedToFold)
                assertFalse(afterPreRow.isFolded)

                // Active UI folded count matches actual runtime deferred count exactly.
                val runtimeFolded = partitionDeferredTools(
                    allTools = runtimeTools,
                    enabled = true,
                    foldingConfig = owner.orbisToolFolding,
                ).deferredNames.size
                assertEquals(count, afterActiveRows.size)
                assertEquals(runtimeFolded, afterActiveRows.count { it.isFolded })
                assertEquals(if (useDefaultPreset) count else 0, runtimeFolded)

                // UI fold_all matches AI fold_all exactly (500 stays within the 500 override limit).
                val uiFoldAll = applyToolFoldingUpdate(
                    current = OrbisToolFoldingSnapshot(true, owner.orbisToolFolding),
                    allToolNames = after.toolNames,
                    lockedDirectNames = after.lockedDirectNames,
                    aliasGroups = after.aliasGroups,
                    preset = "fold_all",
                ).first
                assertEquals(count, uiFoldAll.config.foldedTools.size)
                assertEquals(null, me.rerere.rikkahub.data.orbis.agentwork.toolFoldingOverrideLimitViolation(uiFoldAll.config))

                val aiController = me.rerere.rikkahub.data.orbis.agentwork.createOrbisToolFoldingTool(
                    readState = {
                        settings.assistants.firstOrNull { it.id == owner.id }?.let {
                            OrbisToolFoldingSnapshot(it.orbisDeferredToolsEnabled, it.orbisToolFolding)
                        }
                    },
                    saveState = { en, cfg ->
                        val (next, ok) = orbisSettingsWithToolFoldingChecked(settings, owner.id.toString(), en, cfg)
                        settings = next
                        ok
                    },
                    catalogProvider = { runtimeTools },
                )
                val aiRes = kotlinx.coroutines.runBlocking {
                    kotlinx.serialization.json.Json.parseToJsonElement(
                        (aiController.execute(buildJsonObject { put("action", "set"); put("preset", "fold_all") })
                            .single() as me.rerere.ai.ui.UIMessagePart.Text).text
                    ).jsonObject
                }
                assertEquals(kotlinx.serialization.json.JsonPrimitive(true), aiRes["ok"])
                assertEquals(kotlinx.serialization.json.JsonPrimitive(count), aiRes["folded_count"])
            }
        }
    }

    @Test fun deletedAssistantDuringSaveNeverReportsSavedTrue() {
        val owner = Assistant()
        var settings = Settings(assistants = listOf(owner), assistantId = owner.id)
        val ownerId = owner.id.toString()
        val tool = Tool(name = "mcp__srv__one", description = "d", parameters = { InputSchema.Obj(buildJsonObject {}) }, execute = { emptyList() })
        var deleteBeforeWrite = true
        val controller = me.rerere.rikkahub.data.orbis.agentwork.createOrbisToolFoldingTool(
            readState = {
                settings.assistants.firstOrNull { it.id == owner.id }?.let {
                    OrbisToolFoldingSnapshot(it.orbisDeferredToolsEnabled, it.orbisToolFolding)
                }
            },
            saveState = { en, cfg ->
                if (deleteBeforeWrite) {
                    settings = settings.copy(assistants = emptyList())
                }
                val (next, found) = orbisSettingsWithToolFoldingChecked(settings, ownerId, en, cfg)
                settings = next
                found
            },
            catalogProvider = { listOf(tool) },
        )
        val res = kotlinx.coroutines.runBlocking {
            kotlinx.serialization.json.Json.parseToJsonElement(
                (controller.execute(buildJsonObject { put("action", "set"); put("enabled", true) })
                    .single() as me.rerere.ai.ui.UIMessagePart.Text).text
            ).jsonObject
        }
        assertEquals(kotlinx.serialization.json.JsonPrimitive(false), res["ok"])
        assertEquals(kotlinx.serialization.json.JsonPrimitive("assistant_unavailable"), res["code"])
        assertEquals(null, res["saved"])
    }
}
