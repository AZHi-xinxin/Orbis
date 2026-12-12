package me.rerere.rikkahub.data.model

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.withoutDeletedToolRecordData
import me.rerere.rikkahub.data.ai.contextpruning.CONTEXT_PRUNING_TOOL_NAME
import me.rerere.rikkahub.data.ai.contextpruning.ContextPruningMode
import me.rerere.rikkahub.data.ai.contextpruning.appliedState
import me.rerere.rikkahub.data.ai.contextpruning.projectContextPruningForRequest
import me.rerere.rikkahub.data.ai.contextpruning.pruningTestReply
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisClearedToolSummaryTest {
    private val now = LocalDateTime(2026, 12, 10, 22, 10)

    private fun tool(
        id: String,
        name: String,
        input: String = "{}",
        output: List<UIMessagePart> = listOf(UIMessagePart.Text("""{"ok":true,"secret":"never_leak_me"}""")),
        approvalState: ToolApprovalState = ToolApprovalState.Auto,
    ) = UIMessagePart.Tool(
        toolCallId = id,
        toolName = name,
        input = input,
        output = output,
        approvalState = approvalState,
    )

    @Test
    fun `deferred tool proxy unwraps target tool name and classifies outcomes without leaking payloads`() {
        val discover = tool("c1", "orbis_tool_discover", """{"name":"companion_save_memory","query":"secret query"}""")
        val proxyOk = tool("c2", "orbis_tool_call", """{"name":"companion_save_memory","arguments":{"content":"private secret"}}""")
        val proxyFail = tool(
            "c3",
            "orbis_tool_call",
            """{"name":"orbis_body","arguments":{"note":"secret"}}""",
            output = listOf(UIMessagePart.Text("""{"ok":false,"code":"body_session_limit"}""")),
        )
        val denied = tool(
            "c4",
            "workspace_shell",
            """{"cmd":"rm -rf"}""",
            output = listOf(UIMessagePart.Text("""{"error":"人类拒绝执行工具。原因：不需要"}""")),
            approvalState = ToolApprovalState.Denied("不需要"),
        )
        val control = tool("c5", CONTEXT_PRUNING_TOOL_NAME, """{"action":"apply"}""")

        assertEquals("orbis_tool_discover(companion_save_memory)", resolveClearedToolDisplayName(discover))
        assertEquals("orbis_tool_call→companion_save_memory", resolveClearedToolDisplayName(proxyOk))
        assertEquals("成功", resolveClearedToolOutcome(proxyOk))
        assertEquals("失败", resolveClearedToolOutcome(proxyFail))
        assertEquals("已拒绝", resolveClearedToolOutcome(denied))
        assertNull(summarizeClearedTool(control))

        val formatted = formatClearedToolBriefReceipt(
            listOfNotNull(
                summarizeClearedTool(discover),
                summarizeClearedTool(proxyOk),
                summarizeClearedTool(proxyOk),
                summarizeClearedTool(proxyFail),
                summarizeClearedTool(denied),
                summarizeClearedTool(control),
            )
        )!!
        assertTrue(formatted.contains("orbis_tool_discover(companion_save_memory)(成功)"))
        assertTrue(formatted.contains("orbis_tool_call→companion_save_memory(成功)×2"))
        assertTrue(formatted.contains("orbis_tool_call→orbis_body(失败)"))
        assertTrue(formatted.contains("workspace_shell(已拒绝)"))
        assertFalse(formatted.contains("never_leak_me"))
        assertFalse(formatted.contains("private secret"))
        assertFalse(formatted.contains("secret query"))
        assertFalse(formatted.contains(CONTEXT_PRUNING_TOOL_NAME))
    }

    @Test
    fun `trash-deleted tool emits compact AI brief receipt after reasoning and before prose and stays idempotent`() {
        val original = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("先查记忆再记下来"),
                tool("t1", "orbis_tool_call", """{"name":"companion_save_memory","arguments":{"text":"huge payload"}}"""),
                UIMessagePart.Text("记完了，三条都是新的。"),
            ),
            finishedAt = now,
        )
        val deleted = original.withToolRecordEdit(OrbisToolRecordEdit(original.id, "t1", restore = false), now)
        assertTrue(deleted.getTools().isEmpty())
        assertTrue(deleted.parts.none { it.isClearedToolSummaryPart() })

        val projectedOnce = listOf(UIMessage.user("帮我记一下"), deleted).projectDeletedToolBriefReceipts()
        val projectedTwice = projectedOnce.projectDeletedToolBriefReceipts()
        assertEquals(projectedOnce, projectedTwice)

        val assistant = projectedOnce[1].withoutDeletedToolRecordData()
        assertEquals(3, assistant.parts.size)
        assertTrue(assistant.parts[0] is UIMessagePart.Reasoning)
        assertTrue(assistant.parts[1].isClearedToolSummaryPart())
        val summary = (assistant.parts[1] as UIMessagePart.Text).text
        assertTrue(summary.contains("orbis_tool_call→companion_save_memory(成功)"))
        assertFalse(summary.contains("huge payload"))
        assertFalse(summary.contains("never_leak_me"))
        assertEquals(UIMessagePart.Text("记完了，三条都是新的。"), assistant.parts[2])
        assertTrue(assistant.deletedToolRecords.isEmpty())
    }

    @Test
    fun `batch clear and batch restore handle multi-message window safely while skipping pending and recalled messages`() {
        val m1 = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("思考1"),
                tool("a1", "orbis_tool_discover", """{"name":"orbis_schedule_list"}"""),
                tool("a2", "orbis_tool_call", """{"name":"orbis_schedule_list"}"""),
                UIMessagePart.Text("查好了"),
            ),
            finishedAt = now,
        )
        val m2Pending = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(tool("p1", "search_web", output = emptyList())),
        )
        val m3ToolOnly = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(tool("b1", "companion_save_memory")),
            finishedAt = now,
        )
        val m4Recalled = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(tool("r1", "secret_tool"), UIMessagePart.Text("已撤回")),
            orbisRecalled = true,
            finishedAt = now,
        )
        val conv = Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(
                UIMessage.user("hi").toMessageNode(),
                m1.toMessageNode(),
                m2Pending.toMessageNode(),
                m3ToolOnly.toMessageNode(),
                UIMessage.user("next").toMessageNode(),
                m4Recalled.toMessageNode(),
            ),
        )

        assertEquals(3 to 0, conv.countWindowToolRecords())
        val cleared = conv.applyClearAllToolRecords(now)
        assertEquals(2, cleared.affectedMessages)
        assertEquals(3, cleared.affectedTools)
        assertEquals(0 to 3, cleared.conversation.countWindowToolRecords())

        // m1 keeps reasoning + prose, hides both tool cards
        val clearedM1 = cleared.conversation.currentMessages[1]
        assertTrue(clearedM1.getTools().isEmpty())
        assertEquals(1, clearedM1.parts.filterIsInstance<UIMessagePart.Reasoning>().size)
        assertEquals(1, clearedM1.parts.filterIsInstance<UIMessagePart.Text>().size)
        assertEquals(2, clearedM1.deletedToolRecords.size)

        // pending and recalled messages untouched
        assertEquals(1, cleared.conversation.currentMessages[2].getTools().size)
        assertEquals(1, cleared.conversation.currentMessages[5].getTools().size)

        // Request projection preserves brief receipts for both m1 and tool-only m3 (followed by USER)
        val requestMessages = cleared.conversation.currentMessages.projectDeletedToolBriefReceipts()
        val m1Summary = requestMessages[1].parts.single { it.isClearedToolSummaryPart() } as UIMessagePart.Text
        assertTrue(m1Summary.text.contains("orbis_tool_discover(orbis_schedule_list)(成功)"))
        assertTrue(m1Summary.text.contains("orbis_tool_call→orbis_schedule_list(成功)"))
        val m3Summary = requestMessages[3].parts.single { it.isClearedToolSummaryPart() } as UIMessagePart.Text
        assertTrue(m3Summary.text.contains("companion_save_memory(成功)"))
        assertTrue(requestMessages[5].parts.none { it.isClearedToolSummaryPart() })

        // Lossless batch restore brings exact original parts back
        val restored = cleared.conversation.applyRestoreAllToolRecords(now)
        assertEquals(2, restored.affectedMessages)
        assertEquals(3, restored.affectedTools)
        assertEquals(m1.parts, restored.conversation.currentMessages[1].parts)
        assertEquals(m3ToolOnly.parts, restored.conversation.currentMessages[3].parts)
        assertTrue(restored.conversation.currentMessages[1].deletedToolRecords.isEmpty())
        assertTrue(restored.conversation.currentMessages[3].deletedToolRecords.isEmpty())
    }

    @Test
    fun `context pruning tool-only mode and manual deleted tool merge into one brief receipt without duplication`() {
        val t1 = tool("t1", "search_web")
        val t2 = tool("t2", "companion_save_memory")
        val base = pruningTestReply(listOf(UIMessagePart.Reasoning("思考"), t1, t2, UIMessagePart.Text("完成")))
        val afterManualDelete = base.withToolRecordEdit(OrbisToolRecordEdit(base.id, "t1", restore = false), now)
        val messages = listOf(
            UIMessage.user("old"), afterManualDelete,
            UIMessage.user("mid"), pruningTestReply(),
            UIMessage.user("cur"), pruningTestReply(),
        )
        val state = appliedState(messages, mode = ContextPruningMode.TOOLS)
        val projected = projectContextPruningForRequest(messages, state).projectDeletedToolBriefReceipts()
        val summaryParts = projected[1].parts.filter { it.isClearedToolSummaryPart() }
        assertEquals(1, summaryParts.size)
        val summaryText = (summaryParts.single() as UIMessagePart.Text).text
        assertTrue(summaryText.contains("companion_save_memory(成功)"))
        assertTrue(summaryText.contains("search_web(成功)"))
        assertTrue(projected[1].parts.first() is UIMessagePart.Reasoning)
    }
}
