package me.rerere.rikkahub.data.orbis.external

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.orbis.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ExternalChatTest {
    private val owner = Uuid.random().toString()
    private val conversation = Uuid.random().toString()
    private fun input(id: String="same", text: String="hello") = OrbisIncomingEvent(id,
        externalChatSource(conversation,"http","测试来源"),text,externalChat=ExternalChatDelivery(id,text,"http",
            listOf(UIMessagePart.Text(text),UIMessagePart.Image("file:///image.png"))))
    @Test fun attachmentAndOriginSurviveReloadAndDuplicateDoesNotDispatchAgain() {
        var disk: String? = null
        val inbox=OrbisEventInbox({disk},{disk=it})
        val input=input(); val binding=OrbisEventBinding(owner,conversation)
        inbox.bind(setOf(input.source),binding)
        val event=inbox.accept(input,binding,1000,independentDelivery=true).first
        assertTrue(inbox.claimIndependentDispatch(event.id))
        val reloaded=OrbisEventInbox({disk},{disk=it})
        val (same,duplicate)=reloaded.accept(input,binding,1001,independentDelivery=true)
        assertEquals(event.externalChat,same.externalChat); assertTrue(duplicate)
        assertFalse(reloaded.claimIndependentDispatch(event.id))
        assertTrue(runCatching {reloaded.accept(input(text="changed"),binding,1002)}.isFailure)
        assertEquals(1,reloaded.state.value.events.size)
    }
    @Test fun sourceCannotRebindDifferentConversationsOrImpersonateInternalWake() {
        assertNotEquals(externalChatSource(conversation,"http","sensor"),externalChatSource(Uuid.random().toString(),"http","sensor"))
        assertNotEquals(externalChatSource(conversation,"http","sensor"),externalChatSource(conversation,"plugin:one","sensor"))
        val source=externalChatSource(conversation,"http","body_drive.fake")
        assertTrue(isExternalChatSource(source));assertFalse(isBodyDriveEventSource(source))
        assertEquals("body_drive.fake",externalChatSourceLabel(source))
    }
    @Test fun resultIncludesOnlyThisTurnsPublicReplyNotLaterHumanOrPrivateReasoning() {
        val id=Uuid.random()
        val event=OrbisInboxEvent(id=id.toString(),eventId="request",source=input().source,text="hello",wake=true,
            assistantId=owner,conversationId=conversation,receivedAt=1000,state="replied",externalChat=input().externalChat)
        val incoming=UIMessage(id=id,role=MessageRole.USER,parts=input().externalChat!!.parts,
            orbisEvent=OrbisEventMetadata(id.toString(),event.source,"request",1000))
        val answer=UIMessage.assistant("PUBLIC").copy(parts=listOf(UIMessagePart.Text("PUBLIC"),UIMessagePart.Reasoning("PRIVATE")))
        val result=externalChatResult(event,listOf(UIMessage.assistant("OLD"),incoming,answer,
            UIMessage.user("NEXT"),UIMessage.assistant("UNRELATED")))
        assertEquals("PUBLIC",result.text);assertEquals(1,result.replies.size);assertTrue(result.finished)
        assertFalse(Json.encodeToString(result).contains("PRIVATE"));assertFalse(Json.encodeToString(result).contains("UNRELATED"))
        assertTrue(externalChatResult(event,listOf(answer)).replies.isEmpty())
    }
    @Test fun clientRequestIdentityIncludesAttachmentsGenerateAndCallback() {
        val request=ExternalChatRequest(conversation,message="hello",request_id="same")
        assertNotEquals(externalChatFingerprint(request),externalChatFingerprint(request.copy(generate=false)))
        assertNotEquals(externalChatFingerprint(request),externalChatFingerprint(request.copy(attachments=listOf(ExternalChatAttachment(file_id=42)))))
        assertNotEquals(externalChatFingerprint(request),externalChatFingerprint(request.copy(callback_url="https://example.com/done")))
        assertEquals(externalChatFingerprint(request),externalChatFingerprint(request.copy()))
    }
    @Test fun ordinaryLegacyPayloadCannotCarryExternalAttachments() {
        var disk: String?=null;val inbox=OrbisEventInbox({disk},{disk=it});val binding=OrbisEventBinding(owner,conversation)
        inbox.bind(setOf("lc_sentinel"),binding)
        assertTrue(runCatching {inbox.accept(input().copy(source="lc_sentinel"),binding,1000)}.isFailure)
        assertTrue(inbox.state.value.events.isEmpty())
    }
}
