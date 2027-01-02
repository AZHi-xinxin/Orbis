package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ConsultationConversationBinding
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ChatGenerationDoneTest {
    private fun reply(text: String) = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)))
    private fun chat(vararg messages: UIMessage) = Conversation(assistantId = Uuid.random(),
        messageNodes = messages.map { it.toMessageNode() })

    @Test fun completionCarriesExactSnapshotNotThePreviouslyDisplayedMessage() {
        val old = reply("old")
        val current = reply("new")
        val conversation = chat(old, current)
        val done = requireNotNull(completedSpeechReply(conversation, true))
        assertEquals(current.id, done.messageId)
        assertEquals("new", done.text)
        assertTrue(done.matches(conversation))
        assertFalse(done.matches(conversation.copy(messageNodes = listOf(old.toMessageNode()))))
        assertFalse(done.matches(conversation.copy(id = Uuid.random())))
        assertFalse(done.matches(conversation.copy(messageNodes = listOf(current.copy(parts =
            listOf(UIMessagePart.Text("edited"))).toMessageNode()))))
    }

    @Test fun incompleteOrToolWaitingOrVoiceOrConsultationNeverSpeaks() {
        val answer = reply("answer")
        assertNull(completedSpeechReply(chat(answer), false))
        assertNull(completedSpeechReply(chat(answer.copy(orbisVoiceCallId = "call")), true))
        assertNull(completedSpeechReply(chat(answer).copy(consultation =
            ConsultationConversationBinding("session", "subject")), true))
        assertNull(completedSpeechReply(chat(answer.copy(role = MessageRole.USER)), true))
        assertNull(completedSpeechReply(chat(reply("  ")), true))
        val tool = UIMessagePart.Tool("tool-id", "tool-name", "{}")
        val waiting = answer.copy(parts = listOf(tool))
        assertNull(completedSpeechReply(chat(waiting, answer), true))
        assertNotNull(completedSpeechReply(chat(waiting.copy(parts = listOf(tool.copy(output =
            listOf(UIMessagePart.Text("tool output must not be read"))))), answer), true))
    }

    @Test fun oldPendingToolDoesNotSuppressACompletedFreshHumanTurn() {
        val waiting = reply("").copy(parts = listOf(UIMessagePart.Tool("old", "tool", "{}")))
        val human = reply("new question").copy(role = MessageRole.USER)
        assertEquals("new answer", completedSpeechReply(chat(waiting, human, reply("new answer")), true)?.text)
    }

    @Test fun speechOwnershipAndDuplicateEventsNeverCauseReplay() {
        val event = requireNotNull(completedSpeechReply(chat(reply("new")), true))
        val delivery = AutomaticSpeechDelivery()
        assertTrue(delivery.claim(event, true, true, false, false))
        assertFalse(delivery.claim(event, true, true, false, false))
        for (gate in 0..3) {
            val next = event.copy(messageId = Uuid.random())
            assertFalse(delivery.claim(next, gate != 0, gate != 1, gate == 2, gate == 3))
            assertFalse(delivery.claim(next, true, true, false, false))
        }
    }

    @Test fun streamingAutoReadEmitsBySentenceSkipsReasoningAndDeduplicatesDoneEvent() {
        val convId = Uuid.random()
        val oldMsg = reply("旧消息")
        val replyMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("内心思考不应该读出来。"),
                UIMessagePart.Text("亲爱的，我想你啦。"),
            ),
        )
        val emitted = mutableListOf<ChatAutoReadStreamEvent>()
        val driver = NormalChatAutoReadDriver(
            conversationId = convId,
            previousMessageIds = setOf(oldMsg.id),
            onlyReadQuoted = false,
            onlyReadOutsideBrackets = false,
            emitEvent = { emitted += it },
        )

        // First complete sentence flushes immediately during streaming while ignoring reasoning.
        driver.onMessages(listOf(oldMsg, replyMsg))
        assertEquals(1, emitted.size)
        val first = emitted[0] as ChatAutoReadStreamEvent.Sentence
        assertEquals("亲爱的，我想你啦。", first.sentence)
        assertTrue(first.isFirst)
        assertEquals(replyMsg.id, first.messageId)

        // Second partial sentence streams in without punctuation, then finishes on turn end.
        val updatedReply = replyMsg.copy(
            parts = listOf(
                UIMessagePart.Reasoning("内心思考不应该读出来。"),
                UIMessagePart.Text("亲爱的，我想你啦。今晚记得早点睡"),
            ),
        )
        driver.onMessages(listOf(oldMsg, updatedReply))
        assertEquals(1, emitted.size)

        val finished = requireNotNull(driver.finish(listOf(oldMsg, updatedReply), hasPendingTools = false))
        assertEquals(driver.turnId, finished.first)
        assertTrue(replyMsg.id in finished.second)
        assertEquals(3, emitted.size)
        val second = emitted[1] as ChatAutoReadStreamEvent.Sentence
        assertEquals("今晚记得早点睡", second.sentence)
        assertFalse(second.isFirst)
        val finishEv = emitted[2] as ChatAutoReadStreamEvent.Finish
        assertFalse(finishEv.aborted)

        // Delivery claims first sentence (FLUSH), appends second (APPEND), and suppresses generationDoneFlow replay!
        val delivery = AutomaticSpeechDelivery()
        assertEquals(
            StreamSentenceAction.SPEAK_FLUSH,
            delivery.claimStreamSentence(first, true, true, false, false, stopGeneration = 0),
        )
        assertEquals(
            StreamSentenceAction.SPEAK_APPEND,
            delivery.claimStreamSentence(second, true, true, false, false, stopGeneration = 0),
        )
        assertFalse(delivery.onStreamFinish(finishEv, stopGeneration = 0))

        val conversation = Conversation(
            id = convId,
            assistantId = Uuid.random(),
            messageNodes = listOf(oldMsg.toMessageNode(), updatedReply.toMessageNode()),
        )
        val done = requireNotNull(completedSpeechReply(conversation, completed = true, streamedTurnId = driver.turnId))
        assertTrue("matches() must stay true even when streamedTurnId is attached", done.matches(conversation))
        assertFalse("Already streamed turn must never duplicate on generationDoneFlow",
            delivery.claim(done, enabled = true, current = true, voiceActive = false, screenOwnsSpeech = false))
    }

    @Test fun shortSingleClauseAndUnquotedFallbackDeferCleanlyToGenerationDone() {
        val convId = Uuid.random()
        val shortMsg = reply("好的")
        val emitted = mutableListOf<ChatAutoReadStreamEvent>()
        val driver = NormalChatAutoReadDriver(
            conversationId = convId,
            previousMessageIds = emptySet(),
            onlyReadQuoted = false,
            onlyReadOutsideBrackets = false,
            emitEvent = { emitted += it },
        )
        driver.onMessages(listOf(shortMsg))
        assertTrue(emitted.isEmpty())
        assertNull(driver.finish(listOf(shortMsg), hasPendingTools = false))
        assertTrue(emitted.isEmpty())

        // With onlyReadQuoted=true and NO quotes in reply, streaming emits nothing so generationDoneFlow keeps full fallback.
        val unquoted = reply("今天天气真不错。我们出门散步吧。")
        val quotedDriver = NormalChatAutoReadDriver(
            conversationId = convId,
            previousMessageIds = emptySet(),
            onlyReadQuoted = true,
            onlyReadOutsideBrackets = false,
            emitEvent = { emitted += it },
        )
        quotedDriver.onMessages(listOf(unquoted))
        assertNull(quotedDriver.finish(listOf(unquoted), hasPendingTools = false))
        assertTrue(emitted.isEmpty())
    }

    @Test fun streamingRespectsQuotedAndOutsideBracketsRules() {
        val convId = Uuid.random()
        val emitted = mutableListOf<ChatAutoReadStreamEvent>()
        val driver = NormalChatAutoReadDriver(
            conversationId = convId,
            previousMessageIds = emptySet(),
            onlyReadQuoted = false,
            onlyReadOutsideBrackets = true,
            emitEvent = { emitted += it },
        )
        val msg = reply("（轻轻笑着）早上好！今天要开心哦。")
        driver.onMessages(listOf(msg))
        val spoken = emitted.filterIsInstance<ChatAutoReadStreamEvent.Sentence>().map { it.sentence }
        assertEquals(listOf("早上好！", "今天要开心哦。"), spoken)
    }

    @Test fun manualStopMidStreamSilencesRemainderAndBlocksDoneReplay() {
        val convId = Uuid.random()
        val msgId = Uuid.random()
        val turnId = Uuid.random()
        val delivery = AutomaticSpeechDelivery()

        val s1 = ChatAutoReadStreamEvent.Sentence(turnId, convId, msgId, "第一句。", isFirst = true)
        val s2 = ChatAutoReadStreamEvent.Sentence(turnId, convId, msgId, "第二句。", isFirst = false)
        assertEquals(StreamSentenceAction.SPEAK_FLUSH, delivery.claimStreamSentence(s1, true, true, false, false, stopGeneration = 3))
        // User taps Stop (stopGeneration advances 3 -> 4)
        assertEquals(StreamSentenceAction.IGNORE, delivery.claimStreamSentence(s2, true, true, false, false, stopGeneration = 4))
        assertFalse(delivery.onStreamFinish(ChatAutoReadStreamEvent.Finish(turnId, convId, aborted = true), stopGeneration = 4))

        val done = ChatGenerationDone(convId, msgId, "第一句。第二句。", streamedTurnId = turnId)
        assertFalse(delivery.claim(done, enabled = true, current = true, voiceActive = false, screenOwnsSpeech = false))
    }

    @Test fun midStreamDisableOrAbortStopsOwnedTurnOnly() {
        val convId = Uuid.random()
        val msgId = Uuid.random()
        val turnId = Uuid.random()
        val delivery = AutomaticSpeechDelivery()

        val s1 = ChatAutoReadStreamEvent.Sentence(turnId, convId, msgId, "第一句。", isFirst = true)
        val s2 = ChatAutoReadStreamEvent.Sentence(turnId, convId, msgId, "第二句。", isFirst = false)
        assertEquals(StreamSentenceAction.SPEAK_FLUSH, delivery.claimStreamSentence(s1, true, true, false, false, stopGeneration = 1))
        // Aborted mid-stream while still owned -> must request stop!
        assertTrue(delivery.onStreamFinish(ChatAutoReadStreamEvent.Finish(turnId, convId, aborted = true), stopGeneration = 1))
        // Unrelated turn abort -> must NOT stop playback!
        assertFalse(delivery.onStreamFinish(ChatAutoReadStreamEvent.Finish(Uuid.random(), convId, aborted = true), stopGeneration = 1))

        // Mid-stream switch to voice call -> STOP_AND_MUTE
        val turn2 = Uuid.random()
        val s2First = ChatAutoReadStreamEvent.Sentence(turn2, convId, Uuid.random(), "开头。", isFirst = true)
        val s2Next = s2First.copy(sentence = "继续。", isFirst = false)
        assertEquals(StreamSentenceAction.SPEAK_FLUSH, delivery.claimStreamSentence(s2First, true, true, false, false, stopGeneration = 2))
        assertEquals(StreamSentenceAction.STOP_AND_MUTE, delivery.claimStreamSentence(s2Next, true, true, voiceActive = true, screenOwnsSpeech = false, stopGeneration = 2))
    }
}
