package me.rerere.rikkahub.ui.pages.orbis

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.data.ai.mcp.McpCommonOptions
import me.rerere.rikkahub.data.ai.mcp.McpServerConfig
import me.rerere.rikkahub.data.ai.mcp.McpTool
import me.rerere.rikkahub.data.ai.mcp.mcpModelName
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.OrbisToolFoldingConfig
import me.rerere.rikkahub.data.orbis.agentwork.OrbisToolFoldingSnapshot
import me.rerere.rikkahub.data.orbis.agentwork.applyToolFoldingUpdate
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
}
