package me.rerere.rikkahub.data.orbis.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.rikkahub.ui.pages.chat.VoicePhase
import me.rerere.rikkahub.ui.pages.chat.VoiceSessionController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class VoiceStreamingSentenceChunkerTest {

    @Test
    fun emitsFirstClauseEagerlyFlushesPreToolFillerImmediatelyAndAvoidsDuplicates() {
        val chunker = VoiceStreamingSentenceChunker()

        // 1) Streaming tokens arrive before a lookup tool call (short opener waits, >= 6 chars clause emits eagerly)
        val msg1 = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("嗯，这个问题")),
        )
        assertEquals(emptyList<String>(), chunker.onMessages(listOf(msg1)))

        val msg2 = msg1.copy(
            parts = listOf(UIMessagePart.Text("嗯，这个问题挺细的，我想一下我查一下")),
        )
        // First clause >= 6 chars before comma was emitted eagerly!
        assertEquals(listOf("嗯，这个问题挺细的，"), chunker.onMessages(listOf(msg2)))

        // 2) Model triggers stbrain_open tool call -> remaining pre-tool filler flushes immediately!
        val toolPart = UIMessagePart.Tool(
            toolCallId = "call-st-1",
            toolName = "mcp__StillerBrain__stbrain_open",
            input = """{"view":"recall","query":"火锅","limit":3}""",
        )
        val msgWithTool = msg2.copy(
            parts = listOf(UIMessagePart.Text("嗯，这个问题挺细的，我想一下我查一下"), toolPart),
        )
        assertEquals(listOf("我想一下我查一下"), chunker.onMessages(listOf(msgWithTool)))

        // 3) Tool completes and model continues answering in the next Text part
        val msgAfterTool = msgWithTool.copy(
            parts = listOf(
                UIMessagePart.Text("嗯，这个问题挺细的，我想一下我查一下"),
                toolPart.copy(output = listOf(UIMessagePart.Text("""{"ok":true}"""))),
                UIMessagePart.Text("查到了。上周三咱们吃过火锅"),
            ),
        )
        assertEquals(listOf("查到了。"), chunker.onMessages(listOf(msgAfterTool)))

        // 4) Final turn completion flushes only the un-emitted tail (zero duplicates!)
        assertEquals(listOf("上周三咱们吃过火锅"), chunker.finish(listOf(msgAfterTool)))
        assertEquals(emptyList<String>(), chunker.finish(listOf(msgAfterTool)))
    }

    @Test
    fun respectsOutsideBracketsAndQuotedFiltersWithoutLeakingUnclosedStageDirections() {
        val outsideBrackets = VoiceStreamingSentenceChunker(onlyReadOutsideBrackets = true)
        val partialBracket = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("（轻声笑了一下，")))
        // Unclosed bracket must NOT leak during streaming
        assertEquals(emptyList<String>(), outsideBrackets.onMessages(listOf(partialBracket)))

        val closedAndSpoken = partialBracket.copy(
            parts = listOf(UIMessagePart.Text("（轻声笑了一下，低头看你）在呢，你慢慢说。")),
        )
        assertEquals(listOf("在呢，你慢慢说。"), outsideBrackets.onMessages(listOf(closedAndSpoken)))
        assertEquals(emptyList<String>(), outsideBrackets.finish(listOf(closedAndSpoken)))

        val quotedOnly = VoiceStreamingSentenceChunker(onlyReadQuoted = true)
        val openQuote = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("他笑着说“我想一下")))
        assertEquals(emptyList<String>(), quotedOnly.onMessages(listOf(openQuote)))
        val closedQuote = openQuote.copy(parts = listOf(UIMessagePart.Text("他笑着说“我想一下，这就查。”然后翻开本子")))
        assertEquals(listOf("我想一下，这就查。"), quotedOnly.onMessages(listOf(closedQuote)))
        assertEquals(emptyList<String>(), quotedOnly.finish(listOf(closedQuote)))
    }

    @Test
    fun voiceSessionPlaysStreamingFillerBeforeReplyCompletesAndSupportsMutedTypedInput() = runBlocking {
        val idleAsr = object : ASRController {
            private val s = MutableStateFlow(ASRState(status = ASRStatus.Listening))
            override val state: StateFlow<ASRState> = s
            override val supportsConcurrentPlayback: Boolean = true
            override fun start(onTranscriptChange: (String) -> Unit) {}
            override fun stop() {}
            override fun pauseCapture() {}
            override fun dispose() {}
        }
        val spokenStreamed = CopyOnWriteArrayList<String>()
        val fallbackSpoken = CopyOnWriteArrayList<String>()
        val firstChunkPlayed = CompletableDeferred<Unit>()
        val pendingDeferred = CompletableDeferred<String?>()
        val streamChannel = VoiceStreamingReplyChannel()
        val submittedTexts = CopyOnWriteArrayList<String>()

        val controller = VoiceSessionController(
            scope = this,
            getString = { "" },
            enqueueMessage = { text ->
                submittedTexts += text
                pendingDeferred
            },
        )
        try {
            controller.start(
                createAsr = { idleAsr },
                speak = { fallbackSpoken += it },
                stopSpeaking = {},
                initialMicrophoneEnabled = false, // Muted mic: typed input must still work!
                streamForReply = { reply -> if (reply === pendingDeferred) streamChannel else null },
                speakStream = { chunks ->
                    for (chunk in chunks) {
                        spokenStreamed += chunk
                        if (spokenStreamed.size == 1) firstChunkPlayed.complete(Unit)
                    }
                },
            )
            withTimeout(2_000) {
                while (controller.state.value.phase != VoicePhase.Listening) delay(15)
            }

            // Submit typed message while microphone is muted
            assertTrue(controller.submitTypedUtterance("查一下上周的事"))
            withTimeout(2_000) {
                while (submittedTexts.isEmpty()) delay(15)
            }
            assertEquals(listOf("查一下上周的事"), submittedTexts.toList())

            // Emit pre-tool filler while deferred reply is STILL pending
            streamChannel.updateLiveText("我想一下，我查一下。")
            assertTrue(streamChannel.emitSentence("我想一下，我查一下。"))
            withTimeout(2_000) { firstChunkPlayed.await() }
            assertEquals(listOf("我想一下，我查一下。"), spokenStreamed.toList())
            assertFalse("Deferred reply has not completed yet", pendingDeferred.isCompleted)

            // Emit post-tool answer and complete the turn
            streamChannel.updateLiveText("我想一下，我查一下。\n查到了，是周三。")
            assertTrue(streamChannel.emitSentence("查到了，是周三。"))
            streamChannel.finish()
            pendingDeferred.complete("我想一下，我查一下。\n查到了，是周三。")

            withTimeout(2_000) {
                while (spokenStreamed.size < 2 || controller.state.value.phase != VoicePhase.Listening) delay(15)
            }
            assertEquals(listOf("我想一下，我查一下。", "查到了，是周三。"), spokenStreamed.toList())
            assertTrue("Must not duplicate via whole-reply fallback", fallbackSpoken.isEmpty())
            assertEquals("我想一下，我查一下。\n查到了，是周三。", controller.state.value.lastReplyText)
        } finally {
            controller.stopAndJoin()
        }
    }
}
