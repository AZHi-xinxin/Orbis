package me.rerere.rikkahub.data.model

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.DeletedToolRecord
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid
import java.security.MessageDigest

/** An exact selected message/tool identity, not a UI-supplied replacement snapshot. */
data class OrbisToolRecordEdit(val messageId: Uuid, val toolCallId: String, val restore: Boolean)

data class OrbisBatchToolRecordEditResult(
    val conversation: Conversation,
    val affectedMessages: Int,
    val affectedTools: Int,
)

internal fun UIMessage.clearableToolCallIds(): List<String> {
    if (role != MessageRole.ASSISTANT || orbisRecalled) return emptyList()
    val tools = parts.filterIsInstance<UIMessagePart.Tool>()
    if (tools.isEmpty() || tools.any { !it.isExecuted }) return emptyList()
    if (deletedToolRecords.map { it.tool.toolCallId }.distinct().size != deletedToolRecords.size) return emptyList()
    val reconstructed = runCatching { reconstructToolRecordParts() }.getOrNull() ?: return emptyList()
    val contextHash = toolUndoContextHash(reconstructed)
    if (deletedToolRecords.any { it.undoContextHash.isNotEmpty() && it.undoContextHash != contextHash }) return emptyList()
    val allIds = reconstructed.filterIsInstance<UIMessagePart.Tool>().map { it.toolCallId }
    if (allIds.any { it.isBlank() } || allIds.distinct().size != allIds.size) return emptyList()
    val alreadyDeleted = deletedToolRecords.map { it.tool.toolCallId }.toSet()
    return tools.map { it.toolCallId }.filter { it.isNotBlank() && it !in alreadyDeleted }
}

internal fun UIMessage.restorableDeletedToolCallIds(): List<String> {
    if (role != MessageRole.ASSISTANT || orbisRecalled || deletedToolRecords.isEmpty()) return emptyList()
    if (parts.filterIsInstance<UIMessagePart.Tool>().any { !it.isExecuted }) return emptyList()
    if (deletedToolRecords.map { it.tool.toolCallId }.distinct().size != deletedToolRecords.size) return emptyList()
    val reconstructed = runCatching { reconstructToolRecordParts() }.getOrNull() ?: return emptyList()
    val contextHash = toolUndoContextHash(reconstructed)
    if (deletedToolRecords.any { it.undoContextHash.isNotEmpty() && it.undoContextHash != contextHash }) return emptyList()
    return deletedToolRecords.map { it.tool.toolCallId }.filter { it.isNotBlank() }
}

internal fun UIMessage.withAllToolRecordsDeleted(now: LocalDateTime): Pair<UIMessage, Int> {
    val ids = clearableToolCallIds()
    if (ids.isEmpty()) return this to 0
    var current = this
    ids.forEach { toolCallId ->
        current = current.withToolRecordEdit(OrbisToolRecordEdit(id, toolCallId, restore = false), now)
    }
    return current to ids.size
}

internal fun UIMessage.withAllDeletedToolRecordsRestored(now: LocalDateTime): Pair<UIMessage, Int> {
    val ids = restorableDeletedToolCallIds()
    if (ids.isEmpty()) return this to 0
    var current = this
    ids.forEach { toolCallId ->
        current = current.withToolRecordEdit(OrbisToolRecordEdit(id, toolCallId, restore = true), now)
    }
    return current to ids.size
}

internal fun Conversation.countWindowToolRecords(): Pair<Int, Int> {
    var clearable = 0
    var restorable = 0
    messageNodes.forEach { node ->
        val msg = node.currentMessage
        clearable += msg.clearableToolCallIds().size
        restorable += msg.restorableDeletedToolCallIds().size
    }
    return clearable to restorable
}

internal fun Conversation.applyClearAllToolRecords(now: LocalDateTime): OrbisBatchToolRecordEditResult {
    var affectedMessages = 0
    var affectedTools = 0
    val nextNodes = messageNodes.map { node ->
        val current = node.currentMessage
        val (edited, count) = current.withAllToolRecordsDeleted(now)
        if (count == 0) {
            node
        } else {
            affectedMessages++
            affectedTools += count
            node.copy(messages = node.messages.map { if (it.id == current.id) edited else it })
        }
    }
    val nextConversation = if (affectedMessages == 0) this else copy(messageNodes = nextNodes)
    return OrbisBatchToolRecordEditResult(nextConversation, affectedMessages, affectedTools)
}

internal fun Conversation.applyRestoreAllToolRecords(now: LocalDateTime): OrbisBatchToolRecordEditResult {
    var affectedMessages = 0
    var affectedTools = 0
    val nextNodes = messageNodes.map { node ->
        val current = node.currentMessage
        val (edited, count) = current.withAllDeletedToolRecordsRestored(now)
        if (count == 0) {
            node
        } else {
            affectedMessages++
            affectedTools += count
            node.copy(messages = node.messages.map { if (it.id == current.id) edited else it })
        }
    }
    val nextConversation = if (affectedMessages == 0) this else copy(messageNodes = nextNodes)
    return OrbisBatchToolRecordEditResult(nextConversation, affectedMessages, affectedTools)
}

internal fun UIMessage.withToolRecordEdit(edit: OrbisToolRecordEdit, now: LocalDateTime): UIMessage {
    check(id == edit.messageId && role == MessageRole.ASSISTANT && edit.toolCallId.isNotBlank()) {
        "工具记录所属回复已变更，请刷新后再操作。"
    }
    check(parts.filterIsInstance<UIMessagePart.Tool>().none { !it.isExecuted }) {
        "这条回复仍有未结束的工具，请等工具结束后再操作。"
    }
    check(deletedToolRecords.map { it.tool.toolCallId }.distinct().size == deletedToolRecords.size) {
        "工具撤销记录不完整，未修改对话。"
    }
    val reconstructed = reconstructToolRecordParts()
    val contextHash = toolUndoContextHash(reconstructed)
    check(deletedToolRecords.all { it.undoContextHash.isEmpty() || it.undoContextHash == contextHash }) {
        "这条回复的内容或顺序已更改，无法安全恢复原工具位置；未修改对话。"
    }
    val matches = reconstructed.withIndex().filter { (_, part) ->
        part is UIMessagePart.Tool && part.toolCallId == edit.toolCallId
    }
    check(matches.size == 1) { "未找到唯一的工具记录，未修改对话。" }
    val target = matches.single()
    val existing = deletedToolRecords.singleOrNull { it.tool.toolCallId == edit.toolCallId }
    if (edit.restore) check(existing != null) { "这条工具记录未被删除。" }
    else check(existing == null) { "这条工具记录已经删除。" }
    val nextDeleted = if (edit.restore) {
        deletedToolRecords.filterNot { it.tool.toolCallId == edit.toolCallId }
    } else {
        deletedToolRecords + DeletedToolRecord(target.value as UIMessagePart.Tool, target.index, now, contextHash)
    }
    val excluded = nextDeleted.map { it.tool.toolCallId }.toSet()
    return copy(
        parts = reconstructed.filterNot { it is UIMessagePart.Tool && it.toolCallId in excluded },
        deletedToolRecords = nextDeleted,
        toolRecordRevision = Math.addExact(toolRecordRevision, 1L),
        toolRecordsUpdatedAt = now,
    )
}

private fun UIMessage.reconstructToolRecordParts(): List<UIMessagePart> {
    val reconstructed = parts.toMutableList()
    deletedToolRecords.sortedBy { it.originalPartIndex }.forEach { record ->
        check(record.originalPartIndex in 0..reconstructed.size) { "回复内容已变更，无法安全恢复工具位置。" }
        check(reconstructed.none { it is UIMessagePart.Tool && it.toolCallId == record.tool.toolCallId }) {
            "工具记录已变更，未修改对话。"
        }
        reconstructed.add(record.originalPartIndex, record.tool)
    }
    return reconstructed
}

// Dynamic defaults (notably reasoning timestamps) must always be encoded: otherwise a field can
// disappear only when encoding happens to land in the same clock tick as its default expression.
private val toolUndoHashJson = Json { encodeDefaults = true }
private fun toolUndoContextHash(parts: List<UIMessagePart>): String = MessageDigest.getInstance("SHA-256")
    .digest(toolUndoHashJson.encodeToString(parts).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

/** A fork changes attachment URLs by design, so refresh only its local integrity anchors. */
internal fun UIMessage.reanchorDeletedToolRecords(): UIMessage = if (deletedToolRecords.isEmpty()) this else {
    val hash = toolUndoContextHash(reconstructToolRecordParts())
    copy(deletedToolRecords = deletedToolRecords.map { it.copy(undoContextHash = hash) })
}

/** Enforce branch ownership; hidden alternatives are never edited through the visible action. */
internal fun Conversation.applyToolRecordEdit(edit: OrbisToolRecordEdit, now: LocalDateTime): Conversation {
    val node = messageNodes.singleOrNull { it.currentMessage.id == edit.messageId }
        ?: error("这条回复已切换或不存在，请刷新后再操作。")
    val edited = node.currentMessage.withToolRecordEdit(edit, now)
    return copy(messageNodes = messageNodes.map { current ->
        if (current.id != node.id) current else current.copy(messages = current.messages.map {
            if (it.id == edit.messageId) edited else it
        })
    })
}

/**
 * A delayed full-state save may not undo a dedicated deletion/restoration. Retain its unrelated
 * message metadata (translation, usage, etc.), but reject conflicting prose edits for a refresh.
 * Same-revision saves also cannot smuggle a deleted call back into parts.
 */
internal fun preserveToolRecordEdits(rawIncoming: MessageNode, committed: MessageNode): MessageNode {
    val incoming = preserveMessageRecalls(rawIncoming, committed)
    if (incoming.id != committed.id) return incoming
    if (incoming === committed || incoming.messages === committed.messages ||
        committed.messages.none { it.toolRecordRevision != 0L }) return incoming
    val known = committed.messages.associateBy { it.id }
    val merged = incoming.messages.mapPreservingIdentity { candidate ->
        val previous = known[candidate.id] ?: return@mapPreservingIdentity candidate
        if (candidate === previous || previous.toolRecordRevision == 0L) return@mapPreservingIdentity candidate
        check(candidate.role == previous.role && candidate.toolRecordRevision <= previous.toolRecordRevision) {
            "工具记录已变更，请刷新后再操作。"
        }
        val chosenParts = if (candidate.toolRecordRevision < previous.toolRecordRevision) {
            check(candidate.parts.filterNot { it is UIMessagePart.Tool } == previous.parts.filterNot { it is UIMessagePart.Tool }) {
                "回复和工具记录同时发生更改，请刷新后再编辑。"
            }
            previous.parts
        } else {
            val deletedIds = previous.deletedToolRecords.map { it.tool.toolCallId }.toSet()
            if (deletedIds.isEmpty() || candidate.parts.none {
                    it is UIMessagePart.Tool && it.toolCallId in deletedIds
                }) candidate.parts
            else candidate.parts.filterNot { it is UIMessagePart.Tool && it.toolCallId in deletedIds }
        }
        if (chosenParts === candidate.parts && candidate.deletedToolRecords === previous.deletedToolRecords &&
            candidate.toolRecordRevision == previous.toolRecordRevision &&
            candidate.toolRecordsUpdatedAt == previous.toolRecordsUpdatedAt) candidate
        else candidate.copy(parts = chosenParts, deletedToolRecords = previous.deletedToolRecords,
            toolRecordRevision = previous.toolRecordRevision, toolRecordsUpdatedAt = previous.toolRecordsUpdatedAt)
    }
    return if (merged === incoming.messages) incoming else incoming.copy(messages = merged)
}

internal fun withCommittedToolRecordEdits(snapshot: Conversation, current: Conversation): Conversation {
    if (snapshot.id != current.id || snapshot.assistantId != current.assistantId) return snapshot
    if (snapshot === current || snapshot.messageNodes === current.messageNodes ||
        current.messageNodes.none { node -> node.messages.any { it.toolRecordRevision != 0L || it.orbisRecalled || it.orbisQuoteRecalled } }) return snapshot
    val known = current.messageNodes.associateBy { it.id }
    val merged = snapshot.messageNodes.mapPreservingIdentity { node ->
        known[node.id]?.let { preserveToolRecordEdits(node, it) } ?: node
    }
    return if (merged === snapshot.messageNodes) snapshot else snapshot.copy(messageNodes = merged)
}
