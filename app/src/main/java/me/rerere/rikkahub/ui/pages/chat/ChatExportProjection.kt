package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isHumanThought
import me.rerere.ai.ui.projectHumanThought
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomSafePresentation
import me.rerere.rikkahub.ui.components.message.humanVisibleAudioParts
import me.rerere.rikkahub.ui.components.message.phoneVoiceCallPresentation

/** Disposable human sharing view. Never modify the stored conversation or include tool internals. */
internal fun UIMessage.forChatExport(includeReasoning: Boolean=false): UIMessage {
    val safe=privateRoomSafePresentation().phoneVoiceCallPresentation().projectHumanThought()
    return safe.copy(parts=safe.parts.humanVisibleAudioParts().filter { part -> when(part) {
        is UIMessagePart.Text -> includeReasoning || !part.isHumanThought()
        is UIMessagePart.Reasoning -> includeReasoning
        is UIMessagePart.Image, is UIMessagePart.Audio, is UIMessagePart.Video, is UIMessagePart.Document -> true
        else -> false
    } })
}
internal fun exportSpeakerName(role: MessageRole, human: String, assistant: String?): String =
    if(role==MessageRole.USER) human.ifBlank { "我" } else assistant?.takeIf { it.isNotBlank() } ?: "AI"
