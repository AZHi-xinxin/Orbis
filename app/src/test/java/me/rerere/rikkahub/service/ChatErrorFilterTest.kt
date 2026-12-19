package me.rerere.rikkahub.service

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class ChatErrorFilterTest {
    @Test
    fun `filters errors to target conversation and global null-target errors only`() {
        val currentId = Uuid.random()
        val otherId = Uuid.random()
        val ownError = ChatError(
            title = "消息生成失败",
            error = IllegalStateException("current"),
            conversationId = currentId,
        )
        val otherError = ChatError(
            title = "消息生成失败",
            error = IllegalStateException("HTTP 409"),
            conversationId = otherId,
        )
        val globalError = ChatError(
            title = "手动总结未完成",
            error = IllegalStateException("global"),
            conversationId = null,
        )

        val visible = filterChatErrorsForConversation(listOf(ownError, otherError, globalError), currentId)
        assertEquals(listOf(ownError, globalError), visible)
    }
}
