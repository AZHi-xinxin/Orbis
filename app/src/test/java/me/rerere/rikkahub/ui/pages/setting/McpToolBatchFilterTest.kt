package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.data.ai.mcp.McpTool
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpToolBatchFilterTest {
    private val sampleTools = listOf(
        McpTool(name = "doc_read", description = "Read Tencent Doc content", enable = true, needsApproval = false),
        McpTool(name = "doc_write", description = "Write Tencent Doc blocks", enable = false, needsApproval = true),
        McpTool(name = "sheet_list", description = "List spreadsheet tabs", enable = true, needsApproval = false),
        McpTool(name = "calendar_create", description = "Create calendar event", enable = false, needsApproval = true),
    )

    @Test
    fun blankQueryReturnsAllTools() {
        assertEquals(sampleTools, filterMcpTools(sampleTools, ""))
        assertEquals(sampleTools, filterMcpTools(sampleTools, "   "))
    }

    @Test
    fun keywordFilterMatchesNameAndDescriptionCaseInsensitively() {
        val byName = filterMcpTools(sampleTools, "DOC_")
        assertEquals(listOf("doc_read", "doc_write"), byName.map { it.name })

        val byDesc = filterMcpTools(sampleTools, "spreadsheet")
        assertEquals(listOf("sheet_list"), byDesc.map { it.name })

        assertTrue(filterMcpTools(sampleTools, "nonexistent").isEmpty())
    }

    @Test
    fun batchToggleAllAndFilteredPreservesOtherToolsAndApprovalFlags() {
        val allOn = setMcpToolsEnabled(sampleTools, sampleTools.map { it.name }.toSet(), enabled = true)
        assertTrue(allOn.all { it.enable })
        assertEquals(sampleTools.map { it.needsApproval }, allOn.map { it.needsApproval })

        val filteredNames = filterMcpTools(allOn, "doc").map { it.name }.toSet()
        val docsOff = setMcpToolsEnabled(allOn, filteredNames, enabled = false)
        assertFalse(docsOff[0].enable)
        assertFalse(docsOff[1].enable)
        assertTrue(docsOff[2].enable)
        assertTrue(docsOff[3].enable)
        assertEquals(sampleTools.map { it.needsApproval }, docsOff.map { it.needsApproval })
    }
}
