package me.rerere.rikkahub.ui.floating

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.MessageQueueState
import me.rerere.rikkahub.service.OrbisFloatingChatTracker.Action
import me.rerere.rikkahub.service.OrbisFloatingChatTracker.TrackingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisFloatingChatTest {

    @Test
    fun trackerState_tracksStartedConversation_keepsAfterFinish_andResetsOnDismiss() {
        val chatA = Uuid.random()
        val chatB = Uuid.random()

        var state = TrackingState()
        assertNull(state.window)

        // Background enters with chatA generating -> bubble shown collapsed
        state = state.reduce(Action.JobsChanged(setOf(chatA)))
        assertEquals(chatA, state.window?.conversationId)
        assertFalse(state.window!!.expanded)

        // Expand panel
        state = state.reduce(Action.Expand)
        assertTrue(state.window!!.expanded)

        // Generation finishes -> window stays visible for quick reply
        state = state.reduce(Action.JobsChanged(emptySet()))
        assertEquals(chatA, state.window?.conversationId)
        assertTrue(state.window!!.expanded)

        // Collapse -> back to edge AI avatar bubble
        state = state.reduce(Action.Collapse)
        assertEquals(chatA, state.window?.conversationId)
        assertFalse(state.window!!.expanded)

        // Dismiss -> hidden until next newly started job
        state = state.reduce(Action.Dismiss)
        assertNull(state.window)

        // Next conversation chatB starts -> takes over
        state = state.reduce(Action.JobsChanged(setOf(chatB)))
        assertEquals(chatB, state.window?.conversationId)
        assertFalse(state.window!!.expanded)
    }

    @Test
    fun buildUiState_usesCurrentConversationAssistantAvatar_andFallsBackCleanly() {
        val assistantId = Uuid.random()
        val assistant = Assistant(
            id = assistantId,
            name = "沈止戈",
            avatar = Avatar.Image("file:///avatars/azhi.png"),
        )
        val conversation = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "简单问候",
            messageNodes = listOf(
                MessageNode.of(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("你好")))),
                MessageNode.of(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("你好呀，在呢。")))),
            ),
        )

        val withAssistant = buildOrbisFloatingChatUiState(
            conversation = conversation,
            assistant = assistant,
            generating = false,
            processingStatus = null,
            queue = MessageQueueState(),
            error = null,
        )
        assertEquals(Avatar.Image("file:///avatars/azhi.png"), withAssistant.assistantAvatar)
        assertEquals("沈止戈", withAssistant.assistantName)
        assertEquals("你好呀，在呢。", withAssistant.preview)
        assertFalse(withAssistant.previewIsReasoning)
        assertEquals("回复完成", withAssistant.statusText())

        // When assistant is missing, never leaks another assistant; falls back to Dummy (Orbis logo)
        val missingAssistant = buildOrbisFloatingChatUiState(
            conversation = conversation,
            assistant = null,
            generating = false,
            processingStatus = null,
            queue = MessageQueueState(),
            error = null,
        )
        assertEquals(Avatar.Dummy, missingAssistant.assistantAvatar)
        assertEquals("", missingAssistant.assistantName)
    }

    @Test
    fun buildUiState_handlesReasoning_pendingTools_orbisToolNames_andErrors() {
        assertEquals("Orbis 身体状态", orbisFloatingToolDisplayName("body"))
        assertEquals("Orbis 记忆星图", orbisFloatingToolDisplayName("mcp__orbis_memory"))
        assertEquals("向你提问", orbisFloatingToolDisplayName("ask_user"))
        assertEquals("网络搜索", orbisFloatingToolDisplayName("search_web"))

        val pendingTool = UIMessagePart.Tool(
            toolCallId = "call_1",
            toolName = "body",
            input = "{\"action\":\"state\"}",
            approvalState = ToolApprovalState.Pending,
        )
        val conv = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "",
            messageNodes = listOf(
                MessageNode.of(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("查一下")))),
                MessageNode.of(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Reasoning("先看看当前状态"),
                            pendingTool,
                        ),
                    )
                ),
            ),
        )

        val waitingApproval = buildOrbisFloatingChatUiState(
            conversation = conv,
            assistant = Assistant(name = "炽", avatar = Avatar.Emoji("✨")),
            generating = false,
            processingStatus = null,
            queue = MessageQueueState(),
            error = null,
        )
        assertEquals("先看看当前状态", waitingApproval.preview)
        assertTrue(waitingApproval.previewIsReasoning)
        assertEquals(1, waitingApproval.pendingTools.size)
        assertEquals("等待确认工具调用", waitingApproval.statusText())

        val failedState = buildOrbisFloatingChatUiState(
            conversation = conv,
            assistant = null,
            generating = false,
            processingStatus = null,
            queue = MessageQueueState(),
            error = ChatError(title = "网络超时", error = IllegalStateException("timeout"), conversationId = conv.id),
        )
        assertTrue(failedState.failed)
        assertEquals("网络超时", failedState.statusText())
    }

    @Test
    fun customBubbleAvatarOverridesBubbleWhilePreservingAssistantAvatarAndFileProtection() {
        val conv = Conversation.ofId(id = Uuid.random())
        val assistant = Assistant(name = "阿止", avatar = Avatar.Image("file:///assistant.jpg"))

        val defaultState = buildOrbisFloatingChatUiState(
            conversation = conv,
            assistant = assistant,
            generating = false,
            processingStatus = null,
            queue = MessageQueueState(),
            error = null,
            customBubbleAvatarUri = null,
        )
        assertEquals(Avatar.Image("file:///assistant.jpg"), defaultState.assistantAvatar)
        assertEquals(Avatar.Image("file:///assistant.jpg"), defaultState.bubbleAvatar)

        val blankCustomState = buildOrbisFloatingChatUiState(
            conversation = conv,
            assistant = assistant,
            generating = false,
            processingStatus = null,
            queue = MessageQueueState(),
            error = null,
            customBubbleAvatarUri = "   ",
        )
        assertEquals(Avatar.Image("file:///assistant.jpg"), blankCustomState.bubbleAvatar)

        val customState = buildOrbisFloatingChatUiState(
            conversation = conv,
            assistant = assistant,
            generating = false,
            processingStatus = null,
            queue = MessageQueueState(),
            error = null,
            customBubbleAvatarUri = "file:///custom_bubble.jpg",
        )
        assertEquals(Avatar.Image("file:///assistant.jpg"), customState.assistantAvatar)
        assertEquals(Avatar.Image("file:///custom_bubble.jpg"), customState.bubbleAvatar)

        val root = java.nio.file.Files.createTempDirectory("orbis-bubble-protect-").toFile()
        try {
            val uploadDir = java.io.File(root, "upload").apply { mkdirs() }
            val bubbleFile = java.io.File(uploadDir, "bubble_custom.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val protected = me.rerere.rikkahub.data.files.protectedAppearancePaths(
                root = root,
                settings = me.rerere.rikkahub.data.datastore.Settings(
                    displaySetting = me.rerere.rikkahub.data.datastore.DisplaySetting(
                        floatingChatBubbleAvatarUri = bubbleFile.toURI().toString(),
                    ),
                ),
            )
            assertTrue(protected.contains("upload/bubble_custom.jpg"))
        } finally {
            root.deleteRecursively()
        }
    }
}
