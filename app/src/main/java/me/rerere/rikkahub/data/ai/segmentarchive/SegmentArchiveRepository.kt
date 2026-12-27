package me.rerere.rikkahub.data.ai.segmentarchive

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.utils.JsonInstant
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal class SegmentArchiveRejected(val code: String, val detail: String) : IllegalStateException(detail)

interface SegmentArchiveStorage {
    fun <T> locked(block: () -> T): T
    fun read(): String?
    fun write(content: String)
}

internal class FileSegmentArchiveStorage(
    private val file: File,
    private val lock: Any,
) : SegmentArchiveStorage {
    override fun <T> locked(block: () -> T): T = synchronized(lock) { block() }
    override fun read(): String? = if (!file.isFile) null else file.readText(Charsets.UTF_8)
    override fun write(content: String) {
        val parent = file.parentFile ?: error("segment_archive_invalid_path")
        parent.mkdirs()
        val temp = File(parent, "${file.name}.tmp.${UUID.randomUUID()}")
        try {
            temp.writeText(content, Charsets.UTF_8)
            try {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (temp.exists()) runCatching { temp.delete() }
        }
    }
}

class SegmentArchiveRepository(
    val assistantId: String,
    val conversationId: String,
    private val storage: SegmentArchiveStorage,
) {
    private val mutable = MutableStateFlow(
        SegmentArchiveState(assistantId = assistantId, conversationId = conversationId)
    )
    val states: StateFlow<SegmentArchiveState> = mutable.asStateFlow()

    fun snapshot(): SegmentArchiveState = storage.locked {
        readState().also { mutable.value = it }
    }

    fun listTurns(messages: List<UIMessage>): List<SegmentTurnSummary> = storage.locked {
        val state = readState().also { mutable.value = it }
        listArchivableTurns(messages, state)
    }

    fun preview(
        messages: List<UIMessage>,
        startPosition: Int,
        endPosition: Int,
    ): SegmentArchivePreview = storage.locked {
        val state = readState().also { mutable.value = it }
        previewSegmentArchiveRange(messages, state, startPosition, endPosition)
    }

    fun archive(
        messages: List<UIMessage>,
        startPosition: Int,
        endPosition: Int,
        expectedSourceDigest: String,
        title: String,
        summary: String,
        requestId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): SegmentArchiveRecord = storage.locked {
        val cleanTitle = title.trim()
        val cleanSummary = summary.trim()
        val cleanReqId = requestId.trim()
        val cleanDigest = expectedSourceDigest.trim().lowercase()
        if (cleanTitle.isEmpty() || cleanTitle.length > MAX_SEGMENT_TITLE_CHARS) {
            throw SegmentArchiveRejected("invalid_title", "title 必填且不超过 $MAX_SEGMENT_TITLE_CHARS 字。")
        }
        if (cleanSummary.length < MIN_SEGMENT_SUMMARY_CHARS || cleanSummary.length > MAX_SEGMENT_SUMMARY_CHARS) {
            throw SegmentArchiveRejected(
                "invalid_summary",
                "summary 须由助手阅读原文后亲手撰写，长度需在 $MIN_SEGMENT_SUMMARY_CHARS..$MAX_SEGMENT_SUMMARY_CHARS 字之间。",
            )
        }
        if (cleanReqId.isEmpty() || cleanReqId.length > 128) {
            throw SegmentArchiveRejected("invalid_request_id", "request_id 必填且不超过 128 字符。")
        }
        if (cleanDigest.length != 64 || !cleanDigest.all { it in '0'..'9' || it in 'a'..'f' }) {
            throw SegmentArchiveRejected("invalid_source_digest", "source_digest 格式无效，请先调用 preview 获取。")
        }

        val state = readState()
        if (state.deletedRequestDigests.isNotEmpty() && segmentSha256(cleanReqId) in state.deletedRequestDigests) {
            throw SegmentArchiveRejected(
                "archive_history_deleted",
                "该请求对应的归档已恢复并删除。重新归档时请用新的 request_id。",
            )
        }
        // Idempotent replay check: same request_id + digest + title + summary returns existing archive cleanly.
        val existingByReq = state.archives.firstOrNull { it.requestId == cleanReqId }
        if (existingByReq != null) {
            if (existingByReq.sourceDigest == cleanDigest &&
                existingByReq.title == cleanTitle &&
                existingByReq.summary == cleanSummary
            ) {
                mutable.value = state
                return@locked existingByReq
            }
            throw SegmentArchiveRejected(
                "request_id_conflict",
                "该 request_id 已对应另一份局部归档，请更换新的 request_id 或用 list 核对。",
            )
        }

        if (state.archives.count { !it.restored } >= MAX_SEGMENT_ARCHIVES_PER_CONVERSATION) {
            throw SegmentArchiveRejected(
                "archive_limit_reached",
                "本窗口生效中的局部归档已达上限（$MAX_SEGMENT_ARCHIVES_PER_CONVERSATION 条）。",
            )
        }

        val preview = previewSegmentArchiveRange(messages, state, startPosition, endPosition)
        if (!preview.eligible) {
            throw SegmentArchiveRejected(
                preview.reason ?: "segment_not_eligible",
                explainSegmentArchiveRejection(preview.reason),
            )
        }
        if (preview.sourceDigest != cleanDigest) {
            throw SegmentArchiveRejected(
                "source_digest_mismatch",
                "区间原文版本与 preview 时的 source_digest 不一致，请重新 preview 后再提交。",
            )
        }

        val slice = messages.subList(startPosition, endPosition + 1)
        val sourceJson = JsonInstant.encodeToString(slice)
        val archiveId = "seg_" + segmentSha256("$assistantId:$conversationId:$cleanReqId:$cleanDigest:$nowMs").take(12)
        val record = SegmentArchiveRecord(
            id = archiveId,
            requestId = cleanReqId,
            assistantId = assistantId,
            conversationId = conversationId,
            title = cleanTitle,
            summary = cleanSummary,
            archiveAuthor = "ASSISTANT",
            sourceMessageIds = preview.sourceMessageIds,
            sourceMessageDigests = preview.sourceMessageDigests,
            sourceDigest = cleanDigest,
            sourceMessagesJson = sourceJson,
            approximateCharacters = preview.approximateCharacters,
            toolCallCount = preview.toolCallCount,
            createdAtMs = nowMs,
            restored = false,
            restoredAtMs = null,
        )
        val next = state.copy(archives = state.archives + record)
        commit(next)
        record
    }

    fun restore(
        archiveId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): SegmentArchiveRecord = storage.locked {
        val cleanId = archiveId.trim()
        val state = readState()
        val target = state.archives.firstOrNull { it.id == cleanId }
            ?: throw SegmentArchiveRejected("archive_not_found", "未找到归档记录 $cleanId。")
        if (target.restored) {
            mutable.value = state
            return@locked target
        }
        val updated = target.copy(
            restored = true,
            restoredAtMs = nowMs,
            coldArchived = false,
            coldArchivedAtMs = null,
        )
        val next = state.copy(archives = state.archives.map { if (it.id == cleanId) updated else it })
        commit(next)
        updated
    }

    /** A human may remove only the exact restored snapshot shown in the confirmation dialog. */
    internal fun deleteRestored(expected: SegmentArchiveRecord) = storage.locked {
        val state = readState()
        val current = state.archives.singleOrNull { it.id == expected.id }
        if (current == null || current != expected || !current.restored || current.coldArchived ||
            current.assistantId != assistantId || current.conversationId != conversationId
        ) {
            mutable.value = state
            throw SegmentArchiveRejected("archive_history_changed", "归档状态已变化，请重新核对已恢复记录。")
        }
        commit(state.copy(
            archives = state.archives - current,
            deletedRequestDigests = state.deletedRequestDigests + segmentSha256(current.requestId),
        ))
    }

    /** Moves one active segment archive into or out of local-only cold archive (0 API tokens). */
    fun setColdArchived(
        archiveId: String,
        coldArchived: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): SegmentArchiveRecord = storage.locked {
        val cleanId = archiveId.trim()
        val state = readState()
        val target = state.archives.firstOrNull { it.id == cleanId }
            ?: throw SegmentArchiveRejected("archive_not_found", "未找到归档记录 $cleanId。")
        if (target.restored) {
            throw SegmentArchiveRejected("archive_already_restored", "该归档已恢复进上下文，如需再冷归档请先重新归档。")
        }
        if (target.coldArchived == coldArchived) {
            mutable.value = state
            return@locked target
        }
        val updated = target.copy(
            coldArchived = coldArchived,
            coldArchivedAtMs = if (coldArchived) nowMs else null,
        )
        val next = state.copy(archives = state.archives.map { if (it.id == cleanId) updated else it })
        commit(next)
        updated
    }

    /** Stepped batch cold-archive: keeps the newest [keepRecentCount] warm active summaries and cold-archives older ones at once. */
    fun coldArchiveKeepingRecent(
        keepRecentCount: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): List<SegmentArchiveRecord> = storage.locked {
        val keep = keepRecentCount.coerceAtLeast(0)
        val state = readState()
        val warmActive = state.archives.filter { !it.restored && !it.coldArchived }
        if (warmActive.size <= keep) {
            mutable.value = state
            return@locked emptyList()
        }
        val toColdIds = warmActive.dropLast(keep).map { it.id }.toSet()
        val changed = mutableListOf<SegmentArchiveRecord>()
        val nextArchives = state.archives.map { record ->
            if (record.id in toColdIds) {
                val updated = record.copy(coldArchived = true, coldArchivedAtMs = nowMs)
                changed += updated
                updated
            } else record
        }
        commit(state.copy(archives = nextArchives))
        changed
    }

    fun find(archiveId: String): SegmentArchiveRecord? = storage.locked {
        val state = readState().also { mutable.value = it }
        state.archives.firstOrNull { it.id == archiveId.trim() }
    }

    private fun commit(next: SegmentArchiveState) {
        storage.write(segmentArchiveJson.encodeToString(next))
        mutable.value = next
    }

    private fun readState(): SegmentArchiveState {
        val raw = storage.read() ?: return SegmentArchiveState(assistantId = assistantId, conversationId = conversationId)
        val decoded = runCatching {
            segmentArchiveJson.decodeFromString<SegmentArchiveState>(raw)
        }.getOrElse {
            return SegmentArchiveState(assistantId = assistantId, conversationId = conversationId)
        }
        return if (decoded.assistantId == assistantId && decoded.conversationId == conversationId) {
            decoded
        } else {
            SegmentArchiveState(assistantId = assistantId, conversationId = conversationId)
        }
    }
}

internal fun explainSegmentArchiveRejection(code: String?): String = when (code) {
    "position_out_of_range" -> "起止位置超出当前对话范围，请先调用 preview 查看有效回合位置。"
    "protected_recent_turns" -> "为保护当前正在进行的对话，最近两轮用户对话暂不可归档。"
    "start_must_be_user_turn" -> "start_position 必须落在一条用户消息（回合起点）上。"
    "end_must_complete_turn_before_next_user" -> "end_position 必须落在完整回合的最后一条助手回复上（紧接下一条用户消息之前），不能从半截对话劈开。"
    "end_must_be_finished_assistant_reply" -> "end_position 必须是已完成的助手回复。"
    "overlaps_existing_segment_archive" -> "所选区间与已生效的局部归档重叠，请调整范围或先恢复旧归档。"
    "contains_private_room_content" -> "区间包含隐私室记录，不可纳入局部归档。"
    "contains_compaction_summary" -> "区间包含整段上下文压缩摘要，请避开该条。"
    "contains_segment_archive_summary" -> "区间已包含局部归档摘要，不可嵌套归档。"
    "contains_voice_archive_summary" -> "区间包含通话归档摘要，请避开该条。"
    "contains_unexecuted_or_pending_tool" -> "区间包含未执行或待审批工具，请等待工具完成后再归档。"
    "contains_legacy_split_tool_parts" -> "区间包含旧版拆分工具协议记录，为保证协议安全暂不归档该段。"
    else -> "该区间暂不符合安全归档边界（$code），请先调用 preview 核对可归档回合。"
}
