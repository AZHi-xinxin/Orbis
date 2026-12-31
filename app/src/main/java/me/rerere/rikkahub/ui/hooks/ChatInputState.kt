package me.rerere.rikkahub.ui.hooks

import android.net.Uri
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.humanThoughtPart
import me.rerere.ai.ui.isHumanThought
import me.rerere.rikkahub.data.model.OrbisLocationCardData
import me.rerere.rikkahub.data.model.createOrbisLocationCardPart
import me.rerere.rikkahub.data.model.isOrbisLocationCard
import me.rerere.rikkahub.data.model.isOrbisStickerCaption
import kotlin.uuid.Uuid

class ChatInputState {
    var orbisQuote by mutableStateOf<me.rerere.ai.ui.OrbisMessageQuote?>(null)
    val textContent = TextFieldState()
    val humanThoughtContent = TextFieldState()
    // Only controls the editor's presentation; folded drafts are still part of the message.
    var humanThoughtExpanded by mutableStateOf(false)
    var hasExistingHumanThought by mutableStateOf(false)
        private set
    var messageContent by mutableStateOf(listOf<UIMessagePart>())
    var editingMessage by mutableStateOf<Uuid?>(null)
    var editingTextSegmentCount by mutableStateOf(0)
        private set
    var activeEditingTextSegmentIndex by mutableStateOf(0)
        private set
    private data class EditableTextRun(val indices: List<Int>, val originalText: String)
    private var editingParts: List<UIMessagePart>? = null
    private var editingTextRuns: List<EditableTextRun> = emptyList()
    private val editingTextDrafts: MutableList<String> = mutableListOf()
    private var editingAttachmentUrls: Set<String> = emptySet()

    fun clearInput(preserveHumanThought: Boolean = false) {
        textContent.setTextAndPlaceCursorAtEnd("")
        if (!preserveHumanThought) humanThoughtContent.setTextAndPlaceCursorAtEnd("")
        humanThoughtExpanded = false
        hasExistingHumanThought = false
        messageContent = emptyList()
        editingMessage = null
        editingTextSegmentCount = 0
        activeEditingTextSegmentIndex = 0
        editingParts = null
        editingTextRuns = emptyList()
        editingTextDrafts.clear()
        editingAttachmentUrls = emptySet()
        orbisQuote = null
    }

    fun isEditing() = editingMessage != null

    fun setMessageText(text: String) {
        textContent.setTextAndPlaceCursorAtEnd(text)
    }

    fun appendText(content: String) {
        textContent.setTextAndPlaceCursorAtEnd(textContent.text.toString() + content)
    }

    private fun UIMessagePart.isEditableBodyText(): Boolean =
        this is UIMessagePart.Text && !isOrbisLocationCard() && !isOrbisStickerCaption()

    fun setContents(contents: List<UIMessagePart>) {
        humanThoughtExpanded = false
        hasExistingHumanThought = contents.any { it.isHumanThought() }
        humanThoughtContent.setTextAndPlaceCursorAtEnd(contents.filter { it.isHumanThought() }
            .filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text })
        val bodyContents = contents.filterNot { it.isHumanThought() }
        val runs = mutableListOf<EditableTextRun>()
        var currentIndices = mutableListOf<Int>()
        var currentTexts = mutableListOf<String>()
        fun flushRun() {
            if (currentIndices.isNotEmpty()) {
                val combined = if (currentTexts.size == 1) {
                    currentTexts[0]
                } else {
                    currentTexts.filter { it.isNotBlank() }.joinToString("\n\n")
                }
                runs.add(EditableTextRun(currentIndices.toList(), combined))
                currentIndices = mutableListOf()
                currentTexts = mutableListOf()
            }
        }
        bodyContents.forEachIndexed { index, part ->
            if (part.isEditableBodyText()) {
                currentIndices.add(index)
                currentTexts.add((part as UIMessagePart.Text).text)
            } else {
                flushRun()
            }
        }
        flushRun()

        editingTextRuns = runs
        editingTextDrafts.clear()
        runs.forEach { editingTextDrafts.add(it.originalText) }
        editingTextSegmentCount = runs.size
        activeEditingTextSegmentIndex = if (runs.isNotEmpty()) runs.lastIndex else 0
        val text = runs.lastOrNull()?.originalText.orEmpty()
        textContent.setTextAndPlaceCursorAtEnd(text)
        messageContent = bodyContents.filterNot { it.isEditableBodyText() }
        editingParts = bodyContents
        editingAttachmentUrls = contents.mapNotNull { it.attachmentUrlOrNull() }.toSet()
    }

    fun selectEditingTextSegment(index: Int) {
        if (!isEditing()) return
        if (index !in editingTextRuns.indices || index == activeEditingTextSegmentIndex) return
        if (activeEditingTextSegmentIndex in editingTextDrafts.indices) {
            editingTextDrafts[activeEditingTextSegmentIndex] = textContent.text.toString()
        }
        activeEditingTextSegmentIndex = index
        textContent.setTextAndPlaceCursorAtEnd(editingTextDrafts[index])
    }

    fun isEditingTextSegmentBlank(index: Int): Boolean {
        if (index == activeEditingTextSegmentIndex) return textContent.text.isBlank()
        return editingTextDrafts.getOrNull(index).isNullOrBlank()
    }

    fun getContents(humanThoughtEnabled: Boolean = false): List<UIMessagePart> {
        val includeThought = if (isEditing()) hasExistingHumanThought else humanThoughtEnabled || hasExistingHumanThought
        val body = getBodyContents()
        return if (includeThought) listOf(humanThoughtPart(humanThoughtContent.text.toString())) + body else body
    }

    private fun getBodyContents(): List<UIMessagePart> {
        val text = textContent.text.toString()
        if (isEditing()) {
            val originalParts = editingParts
            if (originalParts != null) {
                val drafts = editingTextDrafts.toMutableList()
                if (activeEditingTextSegmentIndex in drafts.indices) {
                    drafts[activeEditingTextSegmentIndex] = text
                }
                val runByFirstIndex = HashMap<Int, Int>(editingTextRuns.size)
                val skippedRunIndices = HashSet<Int>()
                editingTextRuns.forEachIndexed { runIdx, run ->
                    runByFirstIndex[run.indices.first()] = runIdx
                    for (i in 1 until run.indices.size) {
                        skippedRunIndices.add(run.indices[i])
                    }
                }
                val remainingAttachments = messageContent.toMutableList()
                val merged = mutableListOf<UIMessagePart>()

                originalParts.forEachIndexed { index, part ->
                    val runIdx = runByFirstIndex[index]
                    when {
                        runIdx != null -> {
                            val run = editingTextRuns[runIdx]
                            val draft = drafts.getOrElse(runIdx) { "" }
                            if (draft.isNotBlank()) {
                                if (draft == run.originalText && run.indices.size == 1 && part is UIMessagePart.Text) {
                                    merged.add(part)
                                } else {
                                    merged.add(UIMessagePart.Text(draft))
                                }
                            }
                        }

                        index in skippedRunIndices -> Unit

                        else -> {
                            val currentIndex = remainingAttachments.indexOf(part)
                            if (currentIndex >= 0) {
                                merged.add(remainingAttachments.removeAt(currentIndex))
                            }
                        }
                    }
                }
                if (editingTextRuns.isEmpty() && text.isNotBlank()) {
                    merged.add(0, UIMessagePart.Text(text))
                }
                // Newly added attachments are appended in insertion order.
                merged.addAll(remainingAttachments)
                return merged
            }
            return if (text.isBlank()) messageContent else listOf(UIMessagePart.Text(text)) + messageContent
        }
        return if (text.isBlank()) messageContent else listOf(UIMessagePart.Text(text)) + messageContent
    }

    fun isEmpty(): Boolean {
        val hasOtherEditedText = isEditing() && editingTextRuns.indices.any { idx ->
            idx != activeEditingTextSegmentIndex && !editingTextDrafts.getOrNull(idx).isNullOrBlank()
        }
        return textContent.text.isBlank() && !hasOtherEditedText && messageContent.none { !it.isOrbisStickerCaption() }
    }

    fun addStickerParts(parts: List<UIMessagePart>) {
        if (parts.isEmpty()) return
        messageContent = messageContent + parts
    }

    fun addImages(uris: List<Uri>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach { uri ->
            newMessage.add(UIMessagePart.Image(uri.toString()))
        }
        messageContent = newMessage
    }

    fun addVideos(uris: List<Uri>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach { uri ->
            newMessage.add(UIMessagePart.Video(uri.toString()))
        }
        messageContent = newMessage
    }

    fun addAudios(uris: List<Uri>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach { uri ->
            newMessage.add(UIMessagePart.Audio(uri.toString()))
        }
        messageContent = newMessage
    }

    fun addFiles(uris: List<UIMessagePart.Document>) {
        val newMessage = messageContent.toMutableList()
        uris.forEach {
            newMessage.add(it)
        }
        messageContent = newMessage
    }

    fun addLocationCard(card: OrbisLocationCardData) {
        val newMessage = messageContent.toMutableList()
        newMessage.add(createOrbisLocationCardPart(card))
        messageContent = newMessage
    }

    /**
     * 仅删除当前输入组件临时新增的本地文件。
     * 编辑历史消息时，原有附件不在这里删除，由会话层统一做差异清理。
     */
    fun shouldDeleteFileOnRemove(part: UIMessagePart): Boolean {
        val url = part.attachmentUrlOrNull() ?: return false
        if (!url.startsWith("file:")) return false
        return !isEditing() || url !in editingAttachmentUrls
    }

    private fun UIMessagePart.attachmentUrlOrNull(): String? {
        return when (this) {
            is UIMessagePart.Image -> this.url
            is UIMessagePart.Video -> this.url
            is UIMessagePart.Audio -> this.url
            is UIMessagePart.Document -> this.url
            else -> null
        }
    }
}
