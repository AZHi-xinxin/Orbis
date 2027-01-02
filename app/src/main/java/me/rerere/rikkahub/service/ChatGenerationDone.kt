package me.rerere.rikkahub.service

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.isCompactionSummary
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomAutomaticSpeechText
import me.rerere.rikkahub.data.orbis.voice.VoiceStreamingSentenceChunker
import kotlin.uuid.Uuid

/** A completed reply, not a signal to read whichever Compose snapshot happens to be visible. */
data class ChatGenerationDone(
    val conversationId: Uuid,
    val messageId: Uuid,
    val text: String,
    val streamedTurnId: Uuid? = null,
)

/**
 * Per-turn incremental auto-read TTS events for normal chats (non-voice-call, non-consultation).
 * Emitted sentence-by-sentence while the assistant is still streaming so any configured TTS provider
 * can speak the first completed sentence immediately and prefetch subsequent sentences concurrently.
 */
sealed interface ChatAutoReadStreamEvent {
    val turnId: Uuid
    val conversationId: Uuid

    data class Sentence(
        override val turnId: Uuid,
        override val conversationId: Uuid,
        val messageId: Uuid,
        val sentence: String,
        val isFirst: Boolean,
    ) : ChatAutoReadStreamEvent

    data class Finish(
        override val turnId: Uuid,
        override val conversationId: Uuid,
        val aborted: Boolean,
    ) : ChatAutoReadStreamEvent
}

internal enum class StreamSentenceAction {
    SPEAK_FLUSH,
    SPEAK_APPEND,
    STOP_AND_MUTE,
    IGNORE,
}

/**
 * Pure-JVM per-turn driver that wraps [VoiceStreamingSentenceChunker] for normal-chat auto-read:
 * - Uses balanced clause thresholds (`firstClauseSoftChars = 18`, `longSentenceSoftChars = 60`) so
 *   real sentence boundaries (`。！？!?\n…`) flush immediately while short greetings aren't over-fragmented.
 * - Only activates tail-draining on [finish] when at least one sentence already streamed during generation;
 *   otherwise leaves short single-clause replies (or no-quote replies under `onlyReadQuoted`) to the
 *   existing `generationDoneFlow` whole-reply path with identical fallback semantics.
 */
internal class NormalChatAutoReadDriver(
    val conversationId: Uuid,
    private val previousMessageIds: Set<Uuid>,
    onlyReadQuoted: Boolean,
    onlyReadOutsideBrackets: Boolean,
    val turnId: Uuid = Uuid.random(),
    private val emitEvent: (ChatAutoReadStreamEvent) -> Unit,
) {
    private val chunker = VoiceStreamingSentenceChunker(
        onlyReadQuoted = onlyReadQuoted,
        onlyReadOutsideBrackets = onlyReadOutsideBrackets,
        firstClauseSoftChars = 18,
        longSentenceSoftChars = 60,
    )
    private var emittedAny = false
    private var finished = false
    private val streamedMessageIds = linkedSetOf<Uuid>()

    fun hasStreamedAny(): Boolean = emittedAny

    fun streamedMessages(): Set<Uuid> = streamedMessageIds.toSet()

    fun onMessages(allMessages: List<UIMessage>) {
        if (finished) return
        val newAssistants = filterTurnAssistants(allMessages)
        val latestId = newAssistants.lastOrNull()?.id ?: return
        val sentences = chunker.onMessages(newAssistants)
        if (sentences.isEmpty()) return
        for (sentence in sentences) {
            val isFirst = !emittedAny
            emittedAny = true
            streamedMessageIds.add(latestId)
            emitEvent(
                ChatAutoReadStreamEvent.Sentence(
                    turnId = turnId,
                    conversationId = conversationId,
                    messageId = latestId,
                    sentence = sentence,
                    isFirst = isFirst,
                )
            )
        }
    }

    /**
     * Completes a turn cleanly. Returns [turnId] paired with the turn's assistant message IDs
     * when at least one sentence was streamed, or `null` if nothing was streamed (letting
     * `generationDoneFlow` speak the whole reply cleanly).
     */
    fun finish(allMessages: List<UIMessage>, hasPendingTools: Boolean): Pair<Uuid, Set<Uuid>>? {
        if (finished) return null
        finished = true
        if (!emittedAny) return null
        val newAssistants = filterTurnAssistants(allMessages)
        val latestId = newAssistants.lastOrNull()?.id
        if (!hasPendingTools && latestId != null) {
            val tailSentences = chunker.finish(newAssistants, fullReplyFallback = null)
            for (sentence in tailSentences) {
                streamedMessageIds.add(latestId)
                emitEvent(
                    ChatAutoReadStreamEvent.Sentence(
                        turnId = turnId,
                        conversationId = conversationId,
                        messageId = latestId,
                        sentence = sentence,
                        isFirst = false,
                    )
                )
            }
            newAssistants.forEach { streamedMessageIds.add(it.id) }
        }
        emitEvent(ChatAutoReadStreamEvent.Finish(turnId = turnId, conversationId = conversationId, aborted = false))
        return turnId to streamedMessageIds.toSet()
    }

    fun abort() {
        if (finished) return
        finished = true
        chunker.abort()
        if (emittedAny) {
            emitEvent(ChatAutoReadStreamEvent.Finish(turnId = turnId, conversationId = conversationId, aborted = true))
        }
    }

    private fun filterTurnAssistants(allMessages: List<UIMessage>): List<UIMessage> =
        allMessages.filter { msg ->
            msg.id !in previousMessageIds &&
                msg.role == MessageRole.ASSISTANT &&
                !msg.isCompactionSummary() &&
                msg.orbisVoiceCallId == null
        }
}

internal fun completedSpeechReply(
    conversation: Conversation,
    completed: Boolean,
    streamedTurnId: Uuid? = null,
): ChatGenerationDone? {
    if (!completed || conversation.isConsultation) return null
    val messages = conversation.currentMessages
    val reply = messages.lastOrNull() ?: return null
    if (reply.role != MessageRole.ASSISTANT || reply.orbisVoiceCallId != null) return null
    val turn = messages.drop((messages.indexOfLast { it.role == MessageRole.USER }).coerceAtLeast(0))
    if (turn.any { it.getTools().any { tool -> !tool.isExecuted } }) return null
    val text = reply.privateRoomAutomaticSpeechText() ?: return null
    return ChatGenerationDone(conversation.id, reply.id, text, streamedTurnId = streamedTurnId)
}

internal fun ChatGenerationDone.matches(conversation: Conversation): Boolean {
    if (conversation.id != conversationId) return false
    val current = completedSpeechReply(conversation, completed = true) ?: return false
    return current.conversationId == conversationId &&
        current.messageId == messageId &&
        current.text == text
}

/**
 * Coordinates normal-chat streaming auto-read and end-of-turn fallback playback:
 * - No replay when enabling speech or leaving a call; duplicate completion callbacks speak once.
 * - Claims a streaming turn on its first sentence and appends subsequent sentences seamlessly.
 * - Suppresses end-of-turn whole-reply fallback when that turn/message was already streamed
 *   (or explicitly silenced mid-stream by the user).
 */
internal class AutomaticSpeechDelivery {
    private var lastSeen: Pair<Uuid, Uuid>? = null
    private var activeStreamTurnId: Uuid? = null
    private var activeStreamConversationId: Uuid? = null
    private var activeStreamStopGeneration: Int = 0
    private var activeStreamMuted: Boolean = false
    private val claimedStreamTurnIds = LinkedHashSet<Uuid>()
    private val streamedMessages = LinkedHashSet<Pair<Uuid, Uuid>>()

    @Synchronized
    fun claimStreamSentence(
        event: ChatAutoReadStreamEvent.Sentence,
        conversationMatches: Boolean,
        enabled: Boolean,
        voiceActive: Boolean,
        screenOwnsSpeech: Boolean,
        stopGeneration: Int,
    ): StreamSentenceAction {
        val allowed = conversationMatches && enabled && !voiceActive && !screenOwnsSpeech
        val key = event.conversationId to event.messageId
        if (event.isFirst) {
            if (!allowed || key == lastSeen) {
                if (activeStreamTurnId == event.turnId) {
                    clearActiveStream()
                }
                return StreamSentenceAction.IGNORE
            }
            activeStreamTurnId = event.turnId
            activeStreamConversationId = event.conversationId
            activeStreamStopGeneration = stopGeneration
            activeStreamMuted = false
            rememberClaimedTurn(event.turnId)
            rememberStreamedMessage(key)
            return StreamSentenceAction.SPEAK_FLUSH
        }
        if (activeStreamTurnId != event.turnId || activeStreamConversationId != event.conversationId) {
            return StreamSentenceAction.IGNORE
        }
        if (activeStreamMuted) {
            rememberStreamedMessage(key)
            return StreamSentenceAction.IGNORE
        }
        if (stopGeneration != activeStreamStopGeneration) {
            // User explicitly tapped Stop mid-reply: silence the rest of this turn without re-starting TTS.
            activeStreamMuted = true
            rememberStreamedMessage(key)
            return StreamSentenceAction.IGNORE
        }
        if (!allowed) {
            activeStreamMuted = true
            rememberStreamedMessage(key)
            return StreamSentenceAction.STOP_AND_MUTE
        }
        rememberStreamedMessage(key)
        return StreamSentenceAction.SPEAK_APPEND
    }

    /** Returns true when TTS playback should be stopped because an owned live stream was aborted. */
    @Synchronized
    fun onStreamFinish(event: ChatAutoReadStreamEvent.Finish, stopGeneration: Int): Boolean {
        if (activeStreamTurnId != event.turnId) return false
        val shouldStop = event.aborted && !activeStreamMuted && stopGeneration == activeStreamStopGeneration
        clearActiveStream()
        return shouldStop
    }

    @Synchronized
    fun claim(
        event: ChatGenerationDone,
        enabled: Boolean,
        current: Boolean,
        voiceActive: Boolean,
        screenOwnsSpeech: Boolean,
    ): Boolean {
        val key = event.conversationId to event.messageId
        if (key == lastSeen) return false
        lastSeen = key
        if (event.streamedTurnId != null && event.streamedTurnId in claimedStreamTurnIds) {
            return false
        }
        if (key in streamedMessages) {
            return false
        }
        return enabled && current && !voiceActive && !screenOwnsSpeech
    }

    private fun clearActiveStream() {
        activeStreamTurnId = null
        activeStreamConversationId = null
        activeStreamMuted = false
    }

    private fun rememberClaimedTurn(turnId: Uuid) {
        claimedStreamTurnIds.add(turnId)
        while (claimedStreamTurnIds.size > 16) {
            val first = claimedStreamTurnIds.first()
            claimedStreamTurnIds.remove(first)
        }
    }

    private fun rememberStreamedMessage(key: Pair<Uuid, Uuid>) {
        streamedMessages.add(key)
        while (streamedMessages.size > 32) {
            val first = streamedMessages.first()
            streamedMessages.remove(first)
        }
    }
}
