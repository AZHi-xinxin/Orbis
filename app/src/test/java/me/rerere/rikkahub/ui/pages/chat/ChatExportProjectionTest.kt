package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.*
import org.junit.Assert.*
import org.junit.Test

class ChatExportProjectionTest {
    private fun source()=UIMessage(role=MessageRole.ASSISTANT,parts=listOf(
        UIMessagePart.Reasoning("不要默认分享"),
        UIMessagePart.Tool("call","text_to_speech","{secret:1}",listOf(UIMessagePart.Text("工具回执"))),
        UIMessagePart.Text("给人类的正文"), UIMessagePart.Image("file:///synthetic.png")))
    @Test fun ordinaryShareHasOnlyBodyAndAttachmentsWithoutChangingOriginal() {
        val original=source();val shared=original.forChatExport()
        assertEquals(listOf(original.parts[2],original.parts[3]),shared.parts)
        assertEquals(4,original.parts.size)
        assertEquals(original.id,shared.id)
    }
    @Test fun includingReasoningStillNeverIncludesToolRecords() {
        val shared=source().forChatExport(true)
        assertEquals(3,shared.parts.size);assertTrue(shared.parts.first() is UIMessagePart.Reasoning)
        assertFalse(shared.parts.any {it is UIMessagePart.Tool})
    }
    @Test fun privateDriveReasoningStaysPrivateEvenWhenReasoningIsIncluded() {
        val shared=source().copy(orbisBodyDriveReply=true).forChatExport(true)
        assertFalse(shared.parts.any {it is UIMessagePart.Reasoning || it is UIMessagePart.Tool})
        assertTrue(shared.parts.any {it is UIMessagePart.Text && it.text=="给人类的正文"})
    }
    @Test fun usesPeopleNamesInsteadOfModelNames() {
        assertEquals("昕昕",exportSpeakerName(MessageRole.USER,"昕昕","阿止"))
        assertEquals("阿止",exportSpeakerName(MessageRole.ASSISTANT,"昕昕","阿止"))
        assertEquals("我",exportSpeakerName(MessageRole.USER,"",null))
    }
}
