package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.OrbisUserMessageTime
import me.rerere.ai.ui.OrbisMessageQuote
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.ai.KnownEmptyCompletionFailure
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallProtocol
import kotlin.uuid.Uuid

data class QueuedMessage(
    val id: Uuid = Uuid.random(),
    val parts: List<UIMessagePart>,
    val answer: Boolean = true,
    val isEditing: Boolean = false,
    // Optional in-memory observer; null result means the queued message was withdrawn.
    val reply: CompletableDeferred<String?>? = null,
    val orbisEventId: String? = null,
    val voiceCallId: String? = null,
    val voiceCallKind: String? = null,
    val orbisUserMessageTime: OrbisUserMessageTime? = null,
    val orbisQuote: OrbisMessageQuote? = null,
    // Still visible/removable in the queue; never an automatic replay permission.
    val recoveryHeldReason: String? = null,
    // A previously queued message is not a new human acknowledgement of a later safety hold.
    val acknowledgeSafetyHold: Boolean = true,
    val freshHumanInputPermit: FreshHumanInputPermit? = null,
    // Only a freshly claimed, human-requested boundary continuation. Never restored or queued for replay.
    val boundaryRecoveryRevision: Long? = null,
    val boundaryRecoveryAssistantId: Uuid? = null,
    // Frozen only for a newly accepted human audio input; never serialized with credentials.
    val audioAnalysisConfig: me.rerere.rikkahub.data.orbis.audioanalysis.AudioAnalysisConfig? = null,
    val originalVoiceAudio: me.rerere.rikkahub.data.orbis.voice.VoiceUtteranceAudio? = null,
    // Automated game co-play turn: never retained into paused MessageQueue on preflight error or early cancellation.
    val automatedCoPlayTurn: Boolean = false,
)

data class MessageQueueState(
    val messages: List<QueuedMessage> = emptyList(),
    val paused: Boolean = false,
)

/** Held call records stay visible, but are not a pending send. A real pause still blocks a new tap. */
internal fun MessageQueueState.blocksImmediateInput(): Boolean =
    paused || messages.any { it.recoveryHeldReason == null }

/** Read-only preview for a NEW explicit tap, not permission to dispatch or resume old work. */
internal fun MessageQueueState.blocksExplicitImmediateInput(): Boolean =
    messages.any { it.recoveryHeldReason == null || it.isEditing }

private fun QueuedMessage.isHumanEditableInput(): Boolean =
    orbisEventId == null && ((voiceCallId == null && voiceCallKind == null) ||
        (voiceCallId != null && voiceCallKind == "turn"))

internal fun unreferencedQueuedAttachmentUrls(
    previous: QueuedMessage,
    conversations: List<Conversation>,
    pendingMessages: List<QueuedMessage>,
): Set<String> {
    val retainedParts = conversations.flatMap { conversation ->
        conversation.messageNodes.flatMap { node -> node.messages.flatMap { it.parts } }
    } + pendingMessages.flatMap { it.parts }
    return previous.parts.localFileUrls() - retainedParts.localFileUrls()
}

/** Pending input is kept outside conversation history until dispatched. */
class MessageQueuePausedException : IllegalStateException()

class MessageQueue(
    initiallyPaused: Boolean = false,
    private val onPauseChanged: (Boolean) -> Boolean = { true },
) {
    private val mutableState = MutableStateFlow(MessageQueueState(paused = initiallyPaused))
    val state = mutableState.asStateFlow()

    @Synchronized
    fun enqueue(parts: List<UIMessagePart>, answer: Boolean = true, reply: CompletableDeferred<String?>? = null,
        id: Uuid = Uuid.random(), orbisEventId: String? = null,
        voiceCallId: String? = null, voiceCallKind: String? = null,
        orbisUserMessageTime: OrbisUserMessageTime? = null, orbisQuote: OrbisMessageQuote? = null,
        freshHumanInputPermit: FreshHumanInputPermit? = null,
        audioAnalysisConfig: me.rerere.rikkahub.data.orbis.audioanalysis.AudioAnalysisConfig? = null,
        originalVoiceAudio: me.rerere.rikkahub.data.orbis.voice.VoiceUtteranceAudio? = null,
        automatedCoPlayTurn: Boolean = false) {
        if (state.value.messages.any { it.id == id }) {
            reply?.completeExceptionally(IllegalStateException("duplicate_queue_id"))
            return
        }
        if (parts.isEmptyInputMessage()) {
            reply?.complete(null)
            return
        }
        mutableState.value = state.value.copy(
            messages = state.value.messages + QueuedMessage(
                id = id,
                parts = parts.toList(),
                answer = answer,
                reply = reply,
                orbisEventId = orbisEventId,
                voiceCallId = voiceCallId,
                voiceCallKind = voiceCallKind,
                orbisUserMessageTime = orbisUserMessageTime,
                orbisQuote = orbisQuote,
                freshHumanInputPermit = freshHumanInputPermit,
                acknowledgeSafetyHold = freshHumanInputPermit == null && !automatedCoPlayTurn,
                audioAnalysisConfig = audioAnalysisConfig,
                originalVoiceAudio = originalVoiceAudio,
                automatedCoPlayTurn = automatedCoPlayTurn,
            ),
        )
    }

    @Synchronized
    fun takeNext(allow: (QueuedMessage) -> Boolean = { true }): QueuedMessage? {
        val current = state.value
        if (current.paused) return null
        val next = current.messages.firstOrNull { it.recoveryHeldReason == null && allow(it) }
            ?.takeUnless { it.isEditing } ?: return null
        mutableState.value = current.copy(messages = current.messages.filterNot { it.id == next.id })
        return next
    }

    /** Recovery cannot replay stale call protocol or silently discard accepted human dictation. */
    @Synchronized
    internal fun holdCallInputsForRecovery(): Int {
        mutableState.value = state.value.copy(messages = state.value.messages.map { message ->
            if (message.voiceCallId != null || message.voiceCallKind != null)
                message.copy(recoveryHeldReason = "previous_call_input", acknowledgeSafetyHold = false)
            else message.copy(acknowledgeSafetyHold = false)
        })
        return state.value.messages.count { it.recoveryHeldReason != null }
    }

    /** Downgrade never replays old human text either. Original parts/order/id remain visible. */
    @Synchronized
    internal fun holdAllInputsForFreshRecovery(): Int = holdInputsForRecovery(state.value.messages.map { it.id }.toSet())

    /** Shared by ordinary fresh human input and an explicit sticker tap. Never releases old items. */
    @Synchronized
    internal fun prepareExplicitFreshInput() {
        holdAllInputsForFreshRecovery()
        resume()
        check(!state.value.paused) { "队列状态未能可靠保存，原输入仍保留。" }
    }

    /** The session owner must also validate generation/tool/recovery state before calling. */
    @Synchronized
    internal fun prepareExplicitImmediateInput(freshRecovery: Boolean): Boolean {
        if (state.value.blocksExplicitImmediateInput()) return false
        if (state.value.paused || freshRecovery) prepareExplicitFreshInput()
        return true
    }

    @Synchronized
    internal fun holdInputsForRecovery(ids: Set<Uuid>): Int {
        mutableState.value = state.value.copy(messages = state.value.messages.map { message ->
            if (message.id !in ids) return@map message
            message.freshHumanInputPermit?.completed = true
            message.copy(recoveryHeldReason = "previous_input_before_fresh_recovery",
                acknowledgeSafetyHold = false, freshHumanInputPermit = null)
        })
        return state.value.messages.count { it.id in ids }
    }

    /** Caller proves no history write/provider/tool dispatch was attempted. Preserve original order/id. */
    @Synchronized
    internal fun retainUndispatched(message: QueuedMessage) {
        if (state.value.messages.none { it.id == message.id }) {
            mutableState.value = state.value.copy(messages = listOf(message) + state.value.messages)
        }
        pause() // explicit review, never an immediate replay loop
    }

    /**
     * Retains manual human drafts on preflight error / early cancellation, while dropping
     * ephemeral automated game co-play turns without pausing or polluting the queue so resuming
     * the queue can never replay a stale board state.
     */
    @Synchronized
    internal fun retainUndispatchedIfHumanInput(message: QueuedMessage): Boolean {
        if (message.automatedCoPlayTurn) {
            message.reply?.complete(null)
            return false
        }
        retainUndispatched(message)
        return true
    }

    @Synchronized
    fun remove(id: Uuid): QueuedMessage? {
        val removed = state.value.messages.find { it.id == id } ?: return null
        mutableState.value =
            state.value.copy(messages = state.value.messages.filterNot { it.id == id })
        removed.reply?.complete(null)
        return removed
    }

    @Synchronized
    fun beginEdit(id: Uuid): QueuedMessage? {
        val message = state.value.messages.find { it.id == id && !it.isEditing && it.orbisEventId == null } ?: return null
        if (message.recoveryHeldReason != null && !message.isHumanEditableInput()) return null
        val editable = if (message.recoveryHeldReason != null && message.voiceCallKind == "turn")
            message.humanTurnDraft() ?: return null else message
        mutableState.value = state.value.copy(
            messages = state.value.messages.map { if (it.id == id) it.copy(isEditing = true) else it },
        )
        return editable
    }

    @Synchronized
    fun finishEdit(id: Uuid, parts: List<UIMessagePart>? = null,
        freshHumanInputPermit: FreshHumanInputPermit? = null,
        audioAnalysisConfig: me.rerere.rikkahub.data.orbis.audioanalysis.AudioAnalysisConfig? = null): QueuedMessage? {
        if (parts != null && parts.isEmptyInputMessage()) return null
        val previous = state.value.messages.find { it.id == id && it.orbisEventId == null } ?: return null
        if (previous.recoveryHeldReason != null && parts != null &&
            (!previous.isEditing || !previous.isHumanEditableInput() ||
                previous.voiceCallKind == "turn" && previous.humanTurnDraft() == null)) return null
        mutableState.value = state.value.copy(
            messages = state.value.messages.map {
                if (it.id == id) (if (it.recoveryHeldReason != null && parts != null)
                    it.copy(voiceCallId = null, voiceCallKind = null, reply = null, recoveryHeldReason = null)
                    else it).copy(
                    parts = parts?.toList() ?: it.parts,
                    freshHumanInputPermit = if (parts != null) freshHumanInputPermit else it.freshHumanInputPermit,
                    acknowledgeSafetyHold = if (parts != null) freshHumanInputPermit == null else it.acknowledgeSafetyHold,
                    audioAnalysisConfig = if (parts != null) audioAnalysisConfig else it.audioAnalysisConfig,
                    originalVoiceAudio = if (parts != null) null else it.originalVoiceAudio,
                    isEditing = false
                ) else it
            },
        )
        // 取消编辑只释放占位，不能清理原附件。
        return previous.takeIf { parts != null }
    }

    @Synchronized
    fun pause() {
        mutableState.value = state.value.copy(paused = true)
        state.value.messages.forEach { it.reply?.completeExceptionally(MessageQueuePausedException()) }
        // Even when storage is unavailable, this live queue must stop immediately.
        onPauseChanged(true)
    }

    /** Never resume an existing human/unknown pause and never re-enqueue the failed input. */
    internal fun afterGenerationFailure(error: Throwable, partialSnapshotSaved: Boolean) {
        if (!partialSnapshotSaved || (error !is KnownEmptyCompletionFailure && !error.isSavedVoiceInterruption())) pause()
    }

    fun failReplyWaiters(message: String) {
        state.value.messages.forEach {
            it.reply?.completeExceptionally(IllegalStateException(message))
        }
    }

    @Synchronized
    fun resume() {
        // Clearing a durable pause must succeed BEFORE any in-memory item can leave the queue.
        if (!onPauseChanged(false)) return
        mutableState.value = state.value.copy(paused = false)
    }
}

/** Remove only the exact host-created first line for this typed turn, not marker-like human prose. */
private fun QueuedMessage.humanTurnDraft(): QueuedMessage? {
    val callId = voiceCallId ?: return null
    val text = parts.singleOrNull() as? UIMessagePart.Text ?: return null
    val human = OrbisVoiceCallProtocol.humanTurnText(callId, text.text) ?: return null
    return copy(parts = listOf(text.copy(text = human)))
}
