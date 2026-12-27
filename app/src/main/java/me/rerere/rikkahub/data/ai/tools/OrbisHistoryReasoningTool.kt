package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.providers.openai.REASONING_SCRUB_EXCLUDED_KEY
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isHumanThought
import me.rerere.ai.util.ModelReasoningFamily
import me.rerere.ai.util.resolveReasoningFamily
import me.rerere.ai.util.resolveReasoningOriginModelId
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ORBIS_ORIGINAL_REASONING_KEY as MODEL_ORIGINAL_REASONING_KEY
import me.rerere.rikkahub.data.model.ORBIS_ORIGINAL_REASONING_METADATA_KEY
import me.rerere.rikkahub.data.model.ORBIS_REASONING_EDITED_BY_KEY as MODEL_REASONING_EDITED_BY_KEY
import me.rerere.rikkahub.data.model.ORBIS_REASONING_EDITED_KEY as MODEL_REASONING_EDITED_KEY
import me.rerere.rikkahub.data.model.ORBIS_REASONING_EDIT_REASON_KEY as MODEL_REASONING_EDIT_REASON_KEY
import me.rerere.rikkahub.data.model.ORBIS_REASONING_EDIT_REVISION_KEY
import me.rerere.rikkahub.data.model.reasoningEditRevision
import me.rerere.rikkahub.utils.takeAtCodePointBoundary
import kotlin.uuid.Uuid

const val ORBIS_HISTORY_REASONING_TOOL_NAME = "orbis_history_reasoning"
internal const val ORBIS_ORIGINAL_REASONING_KEY = MODEL_ORIGINAL_REASONING_KEY
internal const val ORBIS_REASONING_EDITED_KEY = MODEL_REASONING_EDITED_KEY
internal const val ORBIS_REASONING_EDITED_BY_KEY = MODEL_REASONING_EDITED_BY_KEY
internal const val ORBIS_REASONING_EDIT_REASON_KEY = MODEL_REASONING_EDIT_REASON_KEY

/**
 * Cryptographic or opaque upstream reasoning metadata keys that become invalid once the
 * reasoning text is edited. All of them are backed up inside `orbis_original_reasoning_metadata`
 * before stripping so undo/restore recovers the exact original provider metadata losslessly.
 */
internal val CRYPTOGRAPHIC_REASONING_METADATA_KEYS = setOf(
    "thoughtSignature",
    "google_chat_completions_thought_signature",
    "signature",
    "encrypted_content",
    "reasoning_id",
    "openrouter_reasoning_details",
)

private const val MAX_REASONING_EDIT_CHARS = 32_000
private const val MAX_EDIT_REASON_CHARS = 200
private const val MAX_MULTI_CONVERSATIONS = 20
private const val MAX_ALL_SCOPE_CONVERSATIONS = 50
private const val MAX_BATCH_READ_TARGETS = 10

internal class HistoricalReasoningToolRejected(val code: String, val detail: String) : IllegalStateException(detail)

internal data class HistoricalReasoningEditReceipt(
    val conversationId: Uuid,
    val messageId: Uuid,
    val partIndex: Int,
    val beforeChars: Int,
    val afterChars: Int,
    val edited: Boolean,
    val hasOriginalBackup: Boolean,
    val modelId: String?,
    val modelFamily: ModelReasoningFamily,
)

/** Host seam for testability and atomic Room + active ChatService session sync. */
internal interface OrbisHistoryReasoningHost {
    suspend fun listAssistantConversations(limit: Int): List<Conversation>
    suspend fun readConversation(conversationId: Uuid): Conversation?
    suspend fun applyMessageReasoningTransform(
        conversationId: Uuid,
        messageId: Uuid,
        transform: (UIMessage) -> UIMessage,
    ): UIMessage
}

/** Pure, reversible replacement of a completed historical assistant reasoning part. */
internal fun applyHistoricalReasoningReplace(
    message: UIMessage,
    partIndex: Int,
    newReasoning: String,
    editedByModel: String? = null,
    reason: String? = null,
    optimizeRunId: String? = null,
): UIMessage {
    if (message.role != MessageRole.ASSISTANT) {
        throw HistoricalReasoningToolRejected("not_assistant_message", "只能修改助手回复里的历史思考链。")
    }
    if (message.finishedAt == null) {
        throw HistoricalReasoningToolRejected("active_or_unfinished_message", "不能修改正在生成或尚未完成的回复。")
    }
    if (message.orbisRecalled || message.isSynthetic) {
        throw HistoricalReasoningToolRejected("unsupported_message", "已撤回或系统合成消息不可修改思考链。")
    }
    val cleaned = newReasoning.trim()
    if (cleaned.isEmpty() || cleaned.length > MAX_REASONING_EDIT_CHARS) {
        throw HistoricalReasoningToolRejected(
            "invalid_reasoning_length",
            "new_reasoning 不能为空且不能超过 $MAX_REASONING_EDIT_CHARS 字。",
        )
    }
    val cleanReason = reason?.trim()?.takeIf { it.isNotEmpty() }?.takeAtCodePointBoundary(MAX_EDIT_REASON_CHARS)
    val cleanEditor = editedByModel?.trim()?.takeIf { it.isNotEmpty() }?.take(120)

    var reasoningSeen = 0
    var replaced = false
    val updatedParts = message.parts.map { part ->
        if (part !is UIMessagePart.Reasoning) return@map part
        val currentIdx = reasoningSeen++
        if (currentIdx != partIndex) return@map part
        replaced = true
        val nextRevision = Math.addExact(part.reasoningEditRevision(), 1L)
        val existingMeta = part.metadata.orEmpty().toMutableMap()
        // Preserve the true original reasoning & pre-edit metadata on the first edit so multi-step
        // edits remain 100% restorable and checkpoint prefix proofs remain invariant.
        if (ORBIS_ORIGINAL_REASONING_KEY !in existingMeta) {
            existingMeta[ORBIS_ORIGINAL_REASONING_KEY] = JsonPrimitive(part.reasoning)
            if (ORBIS_ORIGINAL_REASONING_METADATA_KEY !in existingMeta) {
                val originalMeta = part.metadata.orEmpty().filterKeys { it != ORBIS_REASONING_EDIT_REVISION_KEY }
                if (originalMeta.isNotEmpty()) {
                    existingMeta[ORBIS_ORIGINAL_REASONING_METADATA_KEY] = JsonObject(originalMeta)
                }
            }
        }
        // Strip cryptographic/opaque provider metadata (now invalid for revised text) and clear manual scrub flag.
        existingMeta.keys.removeAll(CRYPTOGRAPHIC_REASONING_METADATA_KEYS)
        existingMeta.remove(REASONING_SCRUB_EXCLUDED_KEY)
        existingMeta[ORBIS_REASONING_EDITED_KEY] = JsonPrimitive(true)
        existingMeta[ORBIS_REASONING_EDIT_REVISION_KEY] = JsonPrimitive(nextRevision)
        if (cleanEditor != null) existingMeta[ORBIS_REASONING_EDITED_BY_KEY] = JsonPrimitive(cleanEditor)
        if (cleanReason != null) existingMeta[ORBIS_REASONING_EDIT_REASON_KEY] = JsonPrimitive(cleanReason)
        else existingMeta.remove(ORBIS_REASONING_EDIT_REASON_KEY)
        val cleanRunId = optimizeRunId?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanRunId != null) existingMeta[me.rerere.rikkahub.data.model.ORBIS_REASONING_OPTIMIZE_RUN_ID_KEY] = JsonPrimitive(cleanRunId)
        else existingMeta.remove(me.rerere.rikkahub.data.model.ORBIS_REASONING_OPTIMIZE_RUN_ID_KEY)
        part.copy(
            reasoning = cleaned,
            metadata = JsonObject(existingMeta),
        )
    }
    if (!replaced) {
        throw HistoricalReasoningToolRejected(
            "reasoning_part_not_found",
            "该条回复不存在编号为 $partIndex 的思考链片段（共有 $reasoningSeen 段）。",
        )
    }
    return message.copy(parts = updatedParts)
}

/** Pure restoration of a previously edited historical reasoning part back to its original text. */
internal fun applyHistoricalReasoningRestore(
    message: UIMessage,
    partIndex: Int,
): UIMessage {
    if (message.role != MessageRole.ASSISTANT) {
        throw HistoricalReasoningToolRejected("not_assistant_message", "只能恢复助手回复里的历史思考链。")
    }
    var reasoningSeen = 0
    var restored = false
    val updatedParts = message.parts.map { part ->
        if (part !is UIMessagePart.Reasoning) return@map part
        val currentIdx = reasoningSeen++
        if (currentIdx != partIndex) return@map part
        val original = (part.metadata?.get(ORBIS_ORIGINAL_REASONING_KEY) as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?: throw HistoricalReasoningToolRejected("no_original_backup", "该段思考链没有历史修改备份，无需恢复。")
        restored = true
        val nextRevision = Math.addExact(part.reasoningEditRevision(), 1L)
        val savedOriginalMeta = part.metadata?.get(ORBIS_ORIGINAL_REASONING_METADATA_KEY) as? JsonObject
        val nextMeta = if (savedOriginalMeta != null) {
            savedOriginalMeta.toMutableMap()
        } else {
            part.metadata.orEmpty().toMutableMap().apply {
                remove(ORBIS_ORIGINAL_REASONING_KEY)
                remove(ORBIS_ORIGINAL_REASONING_METADATA_KEY)
                remove(ORBIS_REASONING_EDITED_KEY)
                remove(ORBIS_REASONING_EDITED_BY_KEY)
                remove(ORBIS_REASONING_EDIT_REASON_KEY)
                remove(ORBIS_REASONING_EDIT_REVISION_KEY)
                remove(me.rerere.rikkahub.data.model.ORBIS_REASONING_OPTIMIZE_RUN_ID_KEY)
            }
        }
        // Keep a strictly higher revision on restore so stale pre-restore snapshots never undo it.
        nextMeta[ORBIS_REASONING_EDIT_REVISION_KEY] = JsonPrimitive(nextRevision)
        part.copy(
            reasoning = original,
            metadata = JsonObject(nextMeta),
        )
    }
    if (!restored) {
        throw HistoricalReasoningToolRejected(
            "reasoning_part_not_found",
            "该条回复不存在编号为 $partIndex 的思考链片段（共有 $reasoningSeen 段）。",
        )
    }
    return message.copy(parts = updatedParts)
}

internal fun createOrbisHistoryReasoningTool(
    assistantId: Uuid,
    currentConversationId: Uuid,
    currentModelId: String,
    modelIdLookup: (Uuid) -> String?,
    host: OrbisHistoryReasoningHost,
    isEnabled: () -> Boolean = { true },
): Tool = Tool(
    name = ORBIS_HISTORY_REASONING_TOOL_NAME,
    description = "按需查看、筛选、改写或恢复本助手历史回复中的思考链（默认跨模型互不可见，仅调用本工具时按需读取，省流且不污染常规上下文）。" +
        "支持单对话、多选对话或全部对话：" +
        "1) action=list_conversations 列出本助手各对话窗口及含思考链的条数与模型族分布；" +
        "2) action=list 按 scope=current|all、单个 conversation_id 或多选 conversation_ids 检索历史思考链（可按 model_family 如 deepseek、keyword、only_edited 过滤）；" +
        "3) action=read 读取单条（支持 offset/limit 分页）或批量 targets（最多 10 条）的完整思考链与前后文；" +
        "4) action=replace 替换指定历史消息的思考链（须人类审批，自动保留原思考链备份且清除排除标记，切回原模型立即生效）；" +
        "5) action=restore 一键恢复被改写思考链的原始备份（须人类审批）。严禁越助手或改写正在生成的当前回复。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("list_conversations", "list", "read", "replace", "restore").map(::JsonPrimitive)))
                    put("description", "操作类型：list_conversations / list / read / replace / restore。")
                })
                put("scope", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("current", "all").map(::JsonPrimitive)))
                    put("description", "list 检索范围：current（默认，仅当前对话）或 all（本助手全部非问诊对话，最多最近 50 个）。若传 conversation_id 或 conversation_ids 则以指定窗口为准。")
                })
                put("conversation_id", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 64)
                    put("description", "单个目标对话 UUID（可选，默认当前对话）。")
                })
                put("conversation_ids", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("maxItems", MAX_MULTI_CONVERSATIONS)
                    put("description", "多选目标对话 UUID 列表（用于 list 一次查多个指定对话，最多 20 个）。")
                })
                put("model_family", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray((listOf("all") + ModelReasoningFamily.entries.map { it.wireKey }).map(::JsonPrimitive)))
                    put("description", "按生成该回复的模型族筛选（如 deepseek / gemini / claude / gpt / all），默认 all。")
                })
                put("keyword", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 120)
                    put("description", "关键词筛选（list_conversations 匹配窗口标题；list 匹配思考链或正文内容）。")
                })
                put("only_edited", buildJsonObject {
                    put("type", "boolean")
                    put("description", "list 时设为 true 仅看曾被本工具改写过的思考链。")
                })
                put("message_id", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 64)
                    put("description", "目标历史助手消息 UUID（read / replace / restore 使用）。")
                })
                put("targets", buildJsonObject {
                    put("type", "array")
                    put("maxItems", MAX_BATCH_READ_TARGETS)
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("conversation_id", buildJsonObject { put("type", "string") })
                            put("message_id", buildJsonObject { put("type", "string") })
                        })
                        put("required", JsonArray(listOf(JsonPrimitive("message_id"))))
                    })
                    put("description", "read 批量读取目标列表（最多 10 条，conversation_id 缺省时默认当前对话）。")
                })
                put("part_index", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 0)
                    put("description", "该消息内第几段思考链（从 0 起，默认 0）。")
                })
                put("new_reasoning", buildJsonObject {
                    put("type", "string")
                    put("maxLength", MAX_REASONING_EDIT_CHARS)
                    put("description", "replace 写入的新思考链内容（自动备份原内容，可随时 restore）。")
                })
                put("reason", buildJsonObject {
                    put("type", "string")
                    put("maxLength", MAX_EDIT_REASON_CHARS)
                    put("description", "本次改写思考链的简短原因备注（可选）。")
                })
                put("offset", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 0)
                    put("description", "分页游标（list / list_conversations 为条数偏移；单条 read 为字符偏移），默认 0。")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 1)
                    put("maximum", 24000)
                    put("description", "每页上限（list / list_conversations 默认 20、最大 50；单条 read 默认 8000 字、最大 24000 字）。")
                })
            },
            required = listOf("action"),
        )
    },
    needsApproval = { (it as? JsonObject)?.hrString("action") in setOf("replace", "restore") },
    hostApproval = HostToolApproval(
        stableId = "orbis:history_reasoning",
        revision = "history-reasoning-v1",
        label = "改写或恢复本助手的历史思考链（保留原备份）",
    ),
    isApprovalCurrent = isEnabled,
    execute = { rawArgs ->
        withContext(Dispatchers.IO) {
            check(isEnabled()) { "history_reasoning_disabled" }
            val args = rawArgs as? JsonObject ?: error("history_reasoning_invalid_arguments")
            val action = args.hrString("action") ?: error("history_reasoning_missing_action")

            val result = try {
                when (action) {
                    "list_conversations" -> {
                        val keyword = args.hrString("keyword")?.lowercase()
                        val offset = (args.hrInt("offset") ?: 0).coerceAtLeast(0)
                        val limit = (args.hrInt("limit") ?: 20).coerceIn(1, 50)
                        val all = host.listAssistantConversations(MAX_ALL_SCOPE_CONVERSATIONS)
                            .filter { it.assistantId == assistantId && !it.isConsultation }
                            .filter { conv -> keyword == null || conv.title.lowercase().contains(keyword) }
                        val page = all.drop(offset).take(limit)
                        buildJsonObject {
                            put("status", "ok")
                            put("read_only", true)
                            put("total_conversations", all.size)
                            put("returned", page.size)
                            put("offset", offset)
                            put("has_more", offset + page.size < all.size)
                            put("conversations", buildJsonArray {
                                page.forEach { conv ->
                                    val msgs = conv.currentMessages
                                    val reasoningMsgs = msgs.filter { it.isInspectableHistoricalReasoningMessage() }
                                    val familyCounts = linkedMapOf<String, Int>()
                                    reasoningMsgs.forEach { msg ->
                                        val key = msg.resolveReasoningFamily(modelIdLookup).wireKey
                                        familyCounts[key] = (familyCounts[key] ?: 0) + 1
                                    }
                                    add(buildJsonObject {
                                        put("conversation_id", conv.id.toString())
                                        put("title", conv.title.ifBlank { "未命名对话" })
                                        put("is_current", conv.id == currentConversationId)
                                        put("updated_at_ms", conv.updateAt.toEpochMilli())
                                        put("message_count", msgs.size)
                                        put("reasoning_message_count", reasoningMsgs.size)
                                        put("model_families", buildJsonObject {
                                            familyCounts.forEach { (k, v) -> put(k, v) }
                                        })
                                    })
                                }
                            })
                        }
                    }

                    "list" -> {
                        val scope = args.hrString("scope")?.lowercase() ?: "current"
                        val singleConvRaw = args.hrString("conversation_id")
                        val multiConvRaw = args.hrStringList("conversation_ids")
                        val familyFilter = args.hrString("model_family")?.lowercase()?.takeIf { it != "all" }
                        val keyword = args.hrString("keyword")?.lowercase()
                        val onlyEdited = args.hrBoolean("only_edited") == true
                        val offset = (args.hrInt("offset") ?: 0).coerceAtLeast(0)
                        val limit = (args.hrInt("limit") ?: 20).coerceIn(1, 50)

                        val targetConversations = resolveTargetConversations(
                            host = host,
                            assistantId = assistantId,
                            currentConversationId = currentConversationId,
                            scope = scope,
                            singleConvRaw = singleConvRaw,
                            multiConvRaw = multiConvRaw,
                        )

                        val entries = mutableListOf<JsonObject>()
                        for (conv in targetConversations) {
                            val msgs = conv.currentMessages
                            msgs.forEachIndexed { idx, msg ->
                                if (!msg.isInspectableHistoricalReasoningMessage()) return@forEachIndexed
                                val family = msg.resolveReasoningFamily(modelIdLookup)
                                if (familyFilter != null && family.wireKey != familyFilter) return@forEachIndexed
                                val reasoningParts = msg.parts.filterIsInstance<UIMessagePart.Reasoning>()
                                val edited = reasoningParts.any { it.isReasoningEdited() }
                                if (onlyEdited && !edited) return@forEachIndexed
                                val combinedReasoning = reasoningParts.joinToString("\n\n") { it.reasoning }
                                val replyText = msg.visibleReplyText()
                                if (keyword != null &&
                                    !combinedReasoning.lowercase().contains(keyword) &&
                                    !replyText.lowercase().contains(keyword)
                                ) {
                                    return@forEachIndexed
                                }
                                entries += buildJsonObject {
                                    put("conversation_id", conv.id.toString())
                                    put("conversation_title", conv.title.ifBlank { "未命名对话" })
                                    put("is_current", conv.id == currentConversationId)
                                    put("message_id", msg.id.toString())
                                    put("message_index", idx)
                                    put("created_at", msg.createdAt.toString())
                                    put("model_id", msg.resolveReasoningOriginModelId(modelIdLookup) ?: "unknown")
                                    put("model_family", family.wireKey)
                                    put("reasoning_part_count", reasoningParts.size)
                                    put("reasoning_chars", combinedReasoning.length)
                                    put("reasoning_preview", combinedReasoning.trim().take(240))
                                    put("reply_preview", replyText.trim().take(160))
                                    put("edited", edited)
                                    put("manually_excluded", reasoningParts.any {
                                        it.metadata?.get(REASONING_SCRUB_EXCLUDED_KEY) == JsonPrimitive(true)
                                    })
                                }
                            }
                        }

                        val page = entries.drop(offset).take(limit)
                        buildJsonObject {
                            put("status", "ok")
                            put("read_only", true)
                            put("searched_conversations", targetConversations.size)
                            put("total_matches", entries.size)
                            put("returned", page.size)
                            put("offset", offset)
                            put("has_more", offset + page.size < entries.size)
                            put("entries", JsonArray(page))
                        }
                    }

                    "read" -> {
                        val targetsArr = args["targets"] as? JsonArray
                        if (targetsArr != null && targetsArr.isNotEmpty()) {
                            if (targetsArr.size > MAX_BATCH_READ_TARGETS) {
                                throw HistoricalReasoningToolRejected(
                                    "too_many_targets",
                                    "单次批量读取最多支持 $MAX_BATCH_READ_TARGETS 条消息。",
                                )
                            }
                            val convCache = mutableMapOf<Uuid, Conversation>()
                            val results = buildJsonArray {
                                targetsArr.forEach { elem ->
                                    val obj = elem as? JsonObject
                                        ?: throw HistoricalReasoningToolRejected("invalid_target", "targets 元素必须是对象。")
                                    val targetConvId = obj.hrString("conversation_id")?.let(::parseUuidStrict)
                                        ?: currentConversationId
                                    val targetMsgId = obj.hrString("message_id")?.let(::parseUuidStrict)
                                        ?: throw HistoricalReasoningToolRejected("missing_message_id", "每个 target 必须包含 message_id。")
                                    val conv = convCache.getOrPut(targetConvId) {
                                        loadOwnedConversation(host, assistantId, targetConvId)
                                    }
                                    add(renderReadEntry(conv, targetMsgId, modelIdLookup, offset = 0, limit = 8000))
                                }
                            }
                            buildJsonObject {
                                put("status", "ok")
                                put("read_only", true)
                                put("count", results.size)
                                put("items", results)
                            }
                        } else {
                            val targetConvId = args.hrString("conversation_id")?.let(::parseUuidStrict)
                                ?: currentConversationId
                            val targetMsgId = args.hrString("message_id")?.let(::parseUuidStrict)
                                ?: throw HistoricalReasoningToolRejected("missing_message_id", "请提供 message_id 或 targets。")
                            val offset = (args.hrInt("offset") ?: 0).coerceAtLeast(0)
                            val limit = (args.hrInt("limit") ?: 8000).coerceIn(1, 24_000)
                            val conv = loadOwnedConversation(host, assistantId, targetConvId)
                            buildJsonObject {
                                put("status", "ok")
                                put("read_only", true)
                                put("item", renderReadEntry(conv, targetMsgId, modelIdLookup, offset = offset, limit = limit))
                            }
                        }
                    }

                    "replace" -> {
                        val targetConvId = args.hrString("conversation_id")?.let(::parseUuidStrict)
                            ?: currentConversationId
                        val targetMsgId = args.hrString("message_id")?.let(::parseUuidStrict)
                            ?: throw HistoricalReasoningToolRejected("missing_message_id", "replace 必须提供 message_id。")
                        val partIndex = (args.hrInt("part_index") ?: 0).coerceAtLeast(0)
                        val newReasoning = args.hrString("new_reasoning")
                            ?: throw HistoricalReasoningToolRejected("missing_new_reasoning", "replace 必须提供 new_reasoning。")
                        val reason = args.hrString("reason")

                        var beforeChars = 0
                        val updated = host.applyMessageReasoningTransform(targetConvId, targetMsgId) { before ->
                            val targetPart = before.parts.filterIsInstance<UIMessagePart.Reasoning>().getOrNull(partIndex)
                            beforeChars = targetPart?.reasoning?.length ?: 0
                            applyHistoricalReasoningReplace(
                                message = before,
                                partIndex = partIndex,
                                newReasoning = newReasoning,
                                editedByModel = currentModelId,
                                reason = reason,
                            )
                        }
                        val afterPart = updated.parts.filterIsInstance<UIMessagePart.Reasoning>()[partIndex]
                        buildJsonObject {
                            put("status", "replaced")
                            put("conversation_id", targetConvId.toString())
                            put("message_id", targetMsgId.toString())
                            put("part_index", partIndex)
                            put("model_id", updated.resolveReasoningOriginModelId(modelIdLookup) ?: "unknown")
                            put("model_family", updated.resolveReasoningFamily(modelIdLookup).wireKey)
                            put("before_chars", beforeChars)
                            put("after_chars", afterPart.reasoning.length)
                            put("backup_preserved", afterPart.hasOriginalReasoningBackup())
                            put("note", "已替换该条历史思考链并自动保留原始备份；切回原模型后会按新思考链生效，随时可用 action=restore 还原。")
                        }
                    }

                    "restore" -> {
                        val targetConvId = args.hrString("conversation_id")?.let(::parseUuidStrict)
                            ?: currentConversationId
                        val targetMsgId = args.hrString("message_id")?.let(::parseUuidStrict)
                            ?: throw HistoricalReasoningToolRejected("missing_message_id", "restore 必须提供 message_id。")
                        val partIndex = (args.hrInt("part_index") ?: 0).coerceAtLeast(0)

                        var beforeChars = 0
                        val restored = host.applyMessageReasoningTransform(targetConvId, targetMsgId) { before ->
                            val targetPart = before.parts.filterIsInstance<UIMessagePart.Reasoning>().getOrNull(partIndex)
                            beforeChars = targetPart?.reasoning?.length ?: 0
                            applyHistoricalReasoningRestore(before, partIndex)
                        }
                        val afterPart = restored.parts.filterIsInstance<UIMessagePart.Reasoning>()[partIndex]
                        buildJsonObject {
                            put("status", "restored")
                            put("conversation_id", targetConvId.toString())
                            put("message_id", targetMsgId.toString())
                            put("part_index", partIndex)
                            put("before_chars", beforeChars)
                            put("restored_chars", afterPart.reasoning.length)
                            put("note", "已从原始备份恢复该条历史思考链。")
                        }
                    }

                    else -> throw HistoricalReasoningToolRejected("unsupported_action", "不支持的操作：$action")
                }
            } catch (rejected: HistoricalReasoningToolRejected) {
                buildJsonObject {
                    put("status", "rejected")
                    put("error", rejected.code)
                    put("message", rejected.detail)
                }
            } catch (stateErr: IllegalStateException) {
                val mapped = mapHistoricalReasoningStorageRejection(stateErr.message)
                    ?: throw stateErr
                buildJsonObject {
                    put("status", "rejected")
                    put("error", mapped.first)
                    put("message", mapped.second)
                }
            }
            listOf(UIMessagePart.Text(result.toString()))
        }
    },
)

private suspend fun resolveTargetConversations(
    host: OrbisHistoryReasoningHost,
    assistantId: Uuid,
    currentConversationId: Uuid,
    scope: String,
    singleConvRaw: String?,
    multiConvRaw: List<String>?,
): List<Conversation> {
    if (!multiConvRaw.isNullOrEmpty()) {
        if (multiConvRaw.size > MAX_MULTI_CONVERSATIONS) {
            throw HistoricalReasoningToolRejected(
                "too_many_conversations",
                "多选对话单次最多指定 $MAX_MULTI_CONVERSATIONS 个窗口。",
            )
        }
        return multiConvRaw.distinct().map { raw ->
            loadOwnedConversation(host, assistantId, parseUuidStrict(raw))
        }
    }
    if (!singleConvRaw.isNullOrBlank()) {
        return listOf(loadOwnedConversation(host, assistantId, parseUuidStrict(singleConvRaw)))
    }
    if (scope == "all") {
        return host.listAssistantConversations(MAX_ALL_SCOPE_CONVERSATIONS)
            .filter { it.assistantId == assistantId && !it.isConsultation }
    }
    return listOf(loadOwnedConversation(host, assistantId, currentConversationId))
}

private suspend fun loadOwnedConversation(
    host: OrbisHistoryReasoningHost,
    assistantId: Uuid,
    conversationId: Uuid,
): Conversation {
    val conv = host.readConversation(conversationId)
        ?: throw HistoricalReasoningToolRejected("conversation_not_found", "未找到对话 $conversationId。")
    if (conv.assistantId != assistantId || conv.isConsultation) {
        throw HistoricalReasoningToolRejected("conversation_access_denied", "只能访问当前助手名下的普通对话窗口。")
    }
    return conv
}

private fun renderReadEntry(
    conv: Conversation,
    messageId: Uuid,
    modelIdLookup: (Uuid) -> String?,
    offset: Int,
    limit: Int,
): JsonObject {
    val msgs = conv.currentMessages
    val idx = msgs.indexOfFirst { it.id == messageId }
    if (idx < 0) {
        throw HistoricalReasoningToolRejected("message_not_found", "在对话 ${conv.id} 当前分支中未找到消息 $messageId。")
    }
    val msg = msgs[idx]
    if (!msg.isInspectableHistoricalReasoningMessage()) {
        throw HistoricalReasoningToolRejected("message_not_inspectable", "该消息不是已完成且含思考链的历史助手回复。")
    }
    val prevUserText = msgs.subList(0, idx)
        .lastOrNull { it.role == MessageRole.USER && !it.isSynthetic }
        ?.visibleReplyText()
        ?.take(600)
        .orEmpty()
    val reasoningParts = msg.parts.filterIsInstance<UIMessagePart.Reasoning>()
    val family = msg.resolveReasoningFamily(modelIdLookup)
    return buildJsonObject {
        put("conversation_id", conv.id.toString())
        put("conversation_title", conv.title.ifBlank { "未命名对话" })
        put("message_id", msg.id.toString())
        put("message_index", idx)
        put("created_at", msg.createdAt.toString())
        put("model_id", msg.resolveReasoningOriginModelId(modelIdLookup) ?: "unknown")
        put("model_family", family.wireKey)
        put("user_prompt_preview", prevUserText)
        put("reply_text", msg.visibleReplyText().take(2000))
        put("reasoning_parts", buildJsonArray {
            reasoningParts.forEachIndexed { partIdx, part ->
                val full = part.reasoning
                val safeStart = offset.coerceAtMost(full.length)
                val slice = full.substring(safeStart, (safeStart + limit).coerceAtMost(full.length))
                add(buildJsonObject {
                    put("part_index", partIdx)
                    put("chars", full.length)
                    put("offset", safeStart)
                    put("returned_chars", slice.length)
                    put("has_more", safeStart + slice.length < full.length)
                    put("text", slice)
                    put("edited", part.isReasoningEdited())
                    put("has_original_backup", part.hasOriginalReasoningBackup())
                    put("manually_excluded", part.metadata?.get(REASONING_SCRUB_EXCLUDED_KEY) == JsonPrimitive(true))
                    (part.metadata?.get(ORBIS_REASONING_EDITED_BY_KEY) as? JsonPrimitive)?.contentOrNull?.let {
                        put("edited_by", it)
                    }
                    (part.metadata?.get(ORBIS_REASONING_EDIT_REASON_KEY) as? JsonPrimitive)?.contentOrNull?.let {
                        put("edit_reason", it)
                    }
                })
            }
        })
    }
}

private fun UIMessage.isInspectableHistoricalReasoningMessage(): Boolean =
    role == MessageRole.ASSISTANT &&
        finishedAt != null &&
        !isSynthetic &&
        !orbisRecalled &&
        parts.any { it is UIMessagePart.Reasoning && it.reasoning.isNotBlank() }

private fun UIMessage.visibleReplyText(): String = parts
    .filterIsInstance<UIMessagePart.Text>()
    .filterNot { it.isHumanThought() }
    .joinToString("\n") { it.text }

private fun UIMessagePart.Reasoning.isReasoningEdited(): Boolean =
    metadata?.get(ORBIS_REASONING_EDITED_KEY) == JsonPrimitive(true)

private fun UIMessagePart.Reasoning.hasOriginalReasoningBackup(): Boolean =
    (metadata?.get(ORBIS_ORIGINAL_REASONING_KEY) as? JsonPrimitive)?.isString == true

private fun mapHistoricalReasoningStorageRejection(code: String?): Pair<String, String>? = when (code) {
    "reasoning_edit_message_missing", "reasoning_edit_node_missing" ->
        "message_not_found" to "在目标对话当前分支中未找到该 message_id，请先调用 action=list 获取当前有效的 message_id。"
    "reasoning_edit_branch_changed" ->
        "branch_changed" to "目标消息所在分支已切换，请重新调用 action=list 确认当前分支后再操作。"
    "reasoning_edit_owner_changed" ->
        "conversation_access_denied" to "目标对话不存在或不属于当前助手普通窗口，未修改思考链。"
    "reasoning_edit_commit_failed" ->
        "commit_failed" to "保存历史思考链时记录已变化，请稍后重试。"
    else -> null
}

private fun parseUuidStrict(raw: String): Uuid = runCatching { Uuid.parse(raw.trim()) }.getOrElse {
    throw HistoricalReasoningToolRejected("invalid_uuid", "无效的 UUID：$raw")
}

private fun JsonObject.hrString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

private fun JsonObject.hrInt(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.hrBoolean(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

private fun JsonObject.hrStringList(key: String): List<String>? =
    (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()?.takeIf { s -> s.isNotEmpty() } }
