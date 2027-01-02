package me.rerere.rikkahub.ui.components.message.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.agentwork.DEFERRED_CALL_TOOL
import me.rerere.rikkahub.data.orbis.agentwork.DISCOVERY_TOOL
import me.rerere.rikkahub.data.orbis.privateroom.PRIVATE_ROOM_CONTENT_HIDDEN
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisDeferredToolUIsTest {
    private fun ctx(
        toolName: String,
        input: String,
        output: String? = null,
        loading: Boolean = false,
        approvalState: ToolApprovalState = ToolApprovalState.Auto,
    ): ToolUIContext {
        val tool = UIMessagePart.Tool(
            toolCallId = "tc-1",
            toolName = toolName,
            input = input,
            output = if (output == null) emptyList() else listOf(UIMessagePart.Text(output)),
            approvalState = approvalState,
        )
        val args = runCatching { Json.parseToJsonElement(input) }.getOrElse { JsonObject(emptyMap()) }
        val content = output?.let { runCatching { Json.parseToJsonElement(it) }.getOrElse { JsonObject(emptyMap()) } }
        return ToolUIContext(tool = tool, arguments = args, content = content, loading = loading)
    }

    @Test
    fun registryResolvesDedicatedRenderersForDeferredTools() {
        assertSame(DeferredToolCallUI, ToolUIRegistry.resolve(DEFERRED_CALL_TOOL))
        assertSame(DeferredToolDiscoverUI, ToolUIRegistry.resolve(DISCOVERY_TOOL))
    }

    @Test
    fun deferredToolCallFormatsChineseLabelMcpLabelRawNameAndStatus() {
        assertEquals(
            "✓ 调用工具 · 列出格子作品目录",
            formatDeferredToolCallTitle(
                ctx(DEFERRED_CALL_TOOL, """{"name":"orbis_gallery_list","arguments":{}}""", """{"ok":true}""")
            ),
        )
        assertEquals(
            "调用工具 · 读写秘密基地番外故事",
            formatDeferredToolCallTitle(
                ctx(DEFERRED_CALL_TOOL, """{"name":"orbis_secret_base","arguments":{"action":"list"}}""", output = null, loading = true)
            ),
        )
        assertEquals(
            "✗ 调用失败 · 腾讯文档 · sheet.read",
            formatDeferredToolCallTitle(
                ctx(DEFERRED_CALL_TOOL, """{"name":"mcp__腾讯文档__sheet.read"}""", """{"ok":false,"error":"timeout"}""")
            ),
        )
        assertEquals(
            "待确认 · custom_plugin_tool",
            formatDeferredToolCallTitle(
                ctx(DEFERRED_CALL_TOOL, """{"name":"custom_plugin_tool"}""", output = null, approvalState = ToolApprovalState.Pending)
            ),
        )
        assertEquals(
            "⊘ 已拒绝 · 新建或开始编辑格子草稿",
            formatDeferredToolCallTitle(
                ctx(DEFERRED_CALL_TOOL, """{"name":"orbis_gallery_begin"}""", """{"denied":true}""", approvalState = ToolApprovalState.Denied("不要新建"))
            ),
        )
        assertEquals(
            PRIVATE_ROOM_CONTENT_HIDDEN,
            formatDeferredToolCallTitle(
                ctx(DEFERRED_CALL_TOOL, """{"name":"orbis_private_room_write"}""", """{"ok":true}""")
            ),
        )
    }

    @Test
    fun deferredToolDiscoverFormatsQueryCategoryBatchNamesAliasAndRecent() {
        assertEquals(
            "✓ 查找工具 · 番外（2项）",
            formatDeferredToolDiscoverTitle(
                ctx(DISCOVERY_TOOL, """{"query":"番外"}""", """{"ok":true,"matches":2}""")
            ),
        )
        assertEquals(
            "✓ 浏览分类 · 外观与互动（5项）",
            formatDeferredToolDiscoverTitle(
                ctx(DISCOVERY_TOOL, """{"category":"外观与互动"}""", """{"ok":true,"matches":5}""")
            ),
        )
        assertEquals(
            "✓ 批量查参数 · 列出格子作品目录、新建或开始编辑格子草稿 等4个（4项）",
            formatDeferredToolDiscoverTitle(
                ctx(
                    DISCOVERY_TOOL,
                    """{"names":["orbis_gallery_list","orbis_gallery_begin","orbis_gallery_append","orbis_gallery_publish"]}""",
                    """{"ok":true,"matches":4}""",
                )
            ),
        )
        assertEquals(
            "✓ 查最近常用工具（3项）",
            formatDeferredToolDiscoverTitle(
                ctx(DISCOVERY_TOOL, """{"recent":true}""", """{"ok":true,"count":3}""")
            ),
        )
        assertEquals(
            "✓ 保存工具别名 · 读写秘密基地番外故事",
            formatDeferredToolDiscoverTitle(
                ctx(DISCOVERY_TOOL, """{"alias_action":"set","alias_tool":"orbis_secret_base","aliases":["番外"]}""", """{"ok":true,"saved":true}""")
            ),
        )
        val failedTitle = formatDeferredToolDiscoverTitle(
            ctx(DISCOVERY_TOOL, """{"name":"missing_tool"}""", """{"ok":false,"code":"tool_not_in_current_catalog"}""")
        )
        assertTrue(failedTitle.startsWith("✗ "))
        assertTrue(failedTitle.contains("missing_tool"))
    }
}
