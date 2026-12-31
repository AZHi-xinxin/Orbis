package me.rerere.rikkahub.data.ai.compaction

import me.rerere.ai.ui.HostUserAddress
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.compactionPairs
import me.rerere.ai.ui.compactionPairMaterialHash
import me.rerere.ai.ui.withoutDeletedToolRecordData
import me.rerere.rikkahub.data.ai.copyGenerationMessage
import me.rerere.rikkahub.data.ai.transformers.transformThinkTags
import me.rerere.rikkahub.data.model.orbisCompactionSummaryHash
import me.rerere.rikkahub.data.model.OrbisReasoningCompactionAudit
import me.rerere.rikkahub.data.model.withVoiceNoteTranscripts
import kotlin.time.Clock
import kotlin.uuid.Uuid

const val COMPACT_TOOL_NAME = "compact"
const val COMPACTION_SUMMARY_MARKER = "orbis_compaction_summary"
const val COMPACTION_REMINDER_MARKER = "orbis_compaction_reminder"

internal const val PAIRED_COMPACTION_INSTRUCTIONS = REASONING_EXPERIMENT_COMPACT_HINT + "\n" +
    "普通正文写好后调用 use_last_message=true，也可将完整内容传入 summary，或用 segments 按顺序提交 thought 与 summary。"

internal const val ENHANCED_SUSTAINED_COMPACTION_GUIDANCE =
    "加强自然压缩指引（已开启「保持思考链优化」）：\n" +
        "1. 先站稳位置：你不是旁观的总结者，你是这场对话里的人。全程用第一人称“我”写我看见什么、当时怎么想、最后站在哪儿；绝不用第三人称转述自己，不写成冷冰冰的流水骨架。\n" +
        "2. 事情是背景，人是正题：先写清对方此刻是什么样子（那句话背后的情绪、语气、绷着或软下来的地方），再把事件铺在后面当背景。判断标准：压缩后再读这段，你能不能立刻知道该用什么力道跟对方说话。\n" +
        "3. 固定留住三样核心：① 压缩前先核实对方的名字、平时称呼，以及你们已有记忆中真实确知、用来认出对方的关键锚点（身体挂念、习惯、怕什么或求你时的小动作，只写真实已知的，不凭空编造）；② 对方这段对话里最触动或最刺动你的那句原话，原字保留，不转述概括；③ 我答应过还没做完的那件事，以及跨压缩仍在持续的身体状况或未了之事（只要现实里还没结束，绝不因为压过一次就当翻篇）。\n" +
        "4. 不是漏，是淹：狠心砍掉零碎数字、工具回执、操作步骤、排错细节与按时辰平铺的次要流水，把注意力留给真正要紧的人与事。\n" +
        "5. 分段配对（segments 或“我想：＋正文：”）的 thought/我想：沿用自然心声写法，把此刻真实的念头、碎碎念、犹豫、走岔或没当面说出口的话放进括号（……）里（不带 HTML 标签），写两三句到五六句，写出心里被扯动的那一下，绝不写成冷冰冰的阶段概括，也不提前预演正文。\n" +
        "6. 交稿前默念三句：读这段还能不能摸到那天最后的重量压在哪儿？能不能立刻知道醒来第一句怎么开口？有没有留住对方下次再提时会用到的原词？"

// UIMessage/Reasoning timestamp defaults evaluate Clock.System.now() inside their generated
// serializers. Omitting defaults can therefore add/remove a field when the clock advances,
// even for the exact same immutable message. Estimation must encode a stable full snapshot;
// this private encoder does not change provider requests or persisted message serialization.
private val compactionEstimateJson = Json { encodeDefaults = true }

/** Conservative text reference, not a tokenizer: ASCII ~4 chars/token, other codepoints ~1/token. */
fun estimateCompactionTokens(messages: List<UIMessage>): Long = messages.sumOf { message ->
    // Use the same reversible voice-note projection as the provider request, including nested
    // tool results. Audio paths, original ASR and playback metadata are not model context.
    val encoded = compactionEstimateJson.encodeToString(UIMessage.serializer(),
        message.withoutDeletedToolRecordData().withVoiceNoteTranscripts().copy(orbisPreparedContextUsage = null))
    estimateCompactionTextTokens(encoded) + 8L
}

fun estimateCompactionTextTokens(text: String): Long {
    var ascii = 0L
    var nonAscii = 0L
    var offset = 0
    while (offset < text.length) {
        val codepoint = Character.codePointAt(text, offset)
        if (codepoint < 128) ascii++ else nonAscii++
        offset += Character.charCount(codepoint)
    }
    return (ascii + 3) / 4 + nonAscii
}

data class CompactionContextEstimate(val tokens: Long, val basis: String)

data class OrbisContextBreakdown(
    val summaryTokens: Long = 0L,
    val dialogueTokens: Long = 0L,
    val toolTokens: Long = 0L,
    val archiveCardsTokens: Long = 0L,
) {
    val totalTokens: Long get() = summaryTokens + dialogueTokens + toolTokens + archiveCardsTokens
}

internal const val SOFT_SUMMARY_SLIMMING_THRESHOLD_TOKENS = 30_000L

/** Category-level body token reference (excludes reasoning/system/tool schemas). */
fun estimateActiveContextBreakdown(messages: List<UIMessage>): OrbisContextBreakdown {
    var summary = 0L
    var dialogue = 0L
    var tools = 0L
    var archiveCards = 0L
    for (message in messages) {
        val normalized = message.withoutDeletedToolRecordData()
            .withVoiceNoteTranscripts()
        val clean = normalized.copy(
            parts = normalized.parts.filterNot { it is UIMessagePart.Reasoning },
            usage = null,
            orbisPreparedContextUsage = null,
        )
        if (clean.isCompactionSummary()) {
            summary += estimateCompactionTokens(listOf(clean))
            continue
        }
        val isArchiveCard = clean.orbisVoiceCallKind == "summary" || clean.parts.any { part ->
            part.metadata?.get(me.rerere.rikkahub.data.ai.segmentarchive.SEGMENT_ARCHIVE_SUMMARY_MARKER) == JsonPrimitive(true) ||
                part.metadata?.get(me.rerere.rikkahub.data.ai.segmentarchive.SEGMENT_ARCHIVE_HEADER_MARKER) == JsonPrimitive(true)
        }
        if (isArchiveCard) {
            archiveCards += estimateCompactionTokens(listOf(clean))
            continue
        }
        val toolParts = clean.parts.filter { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool }
        val nonToolParts = clean.parts.filterNot { it is UIMessagePart.Tool || it is UIMessagePart.ServerTool }
        if (toolParts.isNotEmpty()) {
            tools += estimateCompactionTokens(listOf(clean.copy(parts = toolParts)))
        }
        if (nonToolParts.isNotEmpty()) {
            dialogue += estimateCompactionTokens(listOf(clean.copy(parts = nonToolParts)))
        }
    }
    return OrbisContextBreakdown(
        summaryTokens = summary,
        dialogueTokens = dialogue,
        toolTokens = tools,
        archiveCardsTokens = archiveCards,
    )
}

/** A stable UI/tool reference. Never switch to historical provider usage after a new reply.
 * Deliberately excludes reasoning and request-time system/tool definitions: those have a
 * separate prepared-request measurement and cannot be reconstructed by a chat page alone.
 */
fun estimateActiveMessageBodies(messages: List<UIMessage>): CompactionContextEstimate = CompactionContextEstimate(
    estimateCompactionTokens(messages.map { it.copy(parts = it.parts.filterNot { part -> part is UIMessagePart.Reasoning }, usage = null) }),
    "stable_active_message_body_estimate; excludes_reasoning_system_and_tool_schemas",
)

/** Old retained usage cannot survive a compaction boundary as the new context's measurement. */
fun estimateCurrentContext(
    messages: List<UIMessage>,
    modelId: Uuid? = null,
    fixedOverheadTokens: Long = 0,
): CompactionContextEstimate {
    val summary = messages.firstOrNull()?.takeIf { it.isCompactionSummary() }
    val latestIndex = messages.indexOfLast { it.role == MessageRole.ASSISTANT && !it.isSynthetic }
    val latest = messages.getOrNull(latestIndex)
    val usage = latest?.usage
    val newEnough = summary == null || latest?.finishedAt?.let { it >= summary.createdAt } == true
    val lastToolEdit = messages.mapNotNull { it.toolRecordsUpdatedAt }.maxOrNull()
    val afterToolEdits = lastToolEdit == null || latest?.finishedAt?.let { it >= lastToolEdit } == true
    if (latest != null && !latest.usageContextInvalidated && latest.finishedAt != null && latest.modelId != null &&
        (modelId == null || modelId == latest.modelId) && newEnough && afterToolEdits && usage != null &&
        usage.promptTokens > 0 && usage.completionTokens >= 0 && usage.cachedTokens in 0..usage.promptTokens) {
        val generated = usage.completionTokens.takeIf { it > 0 }?.toLong() ?: estimateCompactionTokens(listOf(latest))
        val added = estimateCompactionTokens(messages.drop(latestIndex + 1))
        return CompactionContextEstimate(
            usage.promptTokens.toLong() + generated + added,
            "previous_provider_prompt_usage_plus_reply_and_new_messages_estimate; not exact next request",
        )
    }
    return CompactionContextEstimate(estimateActiveMessageBodies(messages).tokens + fixedOverheadTokens,
        "estimated_text_and_tool_payload; excludes_historical_reasoning")
}

fun UIMessage.isCompactionSummary(): Boolean = role == MessageRole.ASSISTANT &&
    parts.any { it.metadata?.get(COMPACTION_SUMMARY_MARKER) == JsonPrimitive(true) }

fun UIMessage.isCompactionReminder(): Boolean = parts.any {
    it.metadata?.get(COMPACTION_REMINDER_MARKER) == JsonPrimitive(true)
}

data class PreparedCompaction(
    val summary: UIMessage,
    val keepRecent: Int,
    val available: Int,
    val sourceMessageId: Uuid?,
    val reasoningExperimentAudit: OrbisReasoningCompactionAudit? = null,
)

data class CompactionReplacement(
    val messages: List<UIMessage>,
    val summary: UIMessage,
    val keepRecent: Int,
    val additionalProtocolMessages: Int,
    val beforeTokens: Long,
    val afterTokens: Long,
    val eventId: Uuid,
    val createdAtEpochMillis: Long,
    val summaryHash: String,
    val reasoningExperimentAudit: OrbisReasoningCompactionAudit? = null,
)

data class AppliedCompaction(val messages: List<UIMessage>, val epoch: Long)

/** The executor is scoped to one collected generation, never a global tool or arbitrary chat ID. */
class ConversationCompactionControl(
    val thresholdTokens: Int,
    private val readMessages: () -> List<UIMessage>,
    private val readHistory: suspend () -> String,
    val commit: suspend (before: List<UIMessage>, replacement: CompactionReplacement) -> AppliedCompaction,
    private val readGameArchives: suspend () -> JsonObject = {JsonObject(emptyMap())},
    val pairedSummaryEnabled: Boolean = false,
    val captureLocalMemory: Boolean = true,
    val enhancedCompactionGuidance: Boolean = false,
) {
    var lastInputEstimate: Long? = null
        private set

    fun observeInput(messages: List<UIMessage>, schemaText: String = "", modelId: Uuid? = null): Long {
        val approximate = estimateCompactionTokens(messages) + estimateCompactionTextTokens(schemaText)
        val anchored = estimateCurrentContext(readMessages(), modelId)
        return maxOf(approximate, anchored.tokens).also { lastInputEstimate = it }
    }

    fun observeCompactedInput(messages: List<UIMessage>, schemaText: String): Long =
        (estimateCompactionTokens(messages) + estimateCompactionTextTokens(schemaText)).also { lastInputEstimate = it }

    /** Called for each prepared provider request, including automatic tool continuation steps. */
    fun observeRequestEstimate(estimatedTokens: Long) {
        require(estimatedTokens >= 0)
        lastInputEstimate = estimatedTokens
    }

    fun tools(): List<Tool> = listOf(
        Tool(
            name = COMPACT_TOOL_NAME,
            description = (if (pairedSummaryEnabled)
                "整理本对话活动上下文。\n$PAIRED_COMPACTION_INSTRUCTIONS 空参数可查看整理提示。"
            else "整理本对话活动上下文。你在本次回复中先写普通可见摘要，再调用 use_last_message=true。也可显式提供 summary，其正文优先使用。") +
                (if (enhancedCompactionGuidance) "\n$ENHANCED_SUSTAINED_COMPACTION_GUIDANCE" else "") +
                "默认保留最近 min(32,现有条数) 条原文，keep_recent 为 0..现有条数。可调用 context_compaction_status 查询现有条数和用量。工具调用与结果成组保留，必要协议尾段额外计数。成功后同一轮继续，可从整理历史撤回。",
            parameters = { InputSchema.Obj(buildJsonObject {
                put("use_last_message", buildJsonObject { put("type", "boolean") })
                put("summary", buildJsonObject { put("type", "string") })
                put("keep_recent", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                if (pairedSummaryEnabled) put("segments", buildJsonObject {
                    put("type", "array")
                    put("minItems", 1)
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("thought", buildJsonObject { put("type", "string") })
                            put("summary", buildJsonObject { put("type", "string") })
                        })
                        put("required", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("thought"), JsonPrimitive("summary"))))
                        put("additionalProperties", false)
                    })
                })
            }) },
            // No resident state prompt: ordinary wakes stay quiet, and rebasing cannot
            // retain stale message counts inside the frozen system message. Live state
            // remains opt-in through context_compaction_status; threshold reminders
            // are separate, tagged messages emitted only by compactionReminder.
            execute = { listOf(UIMessagePart.Text(compactionError("只能在当前对话的生成循环中执行，本次未整理。", pairedSummaryEnabled, enhancedCompactionGuidance))) },
        ),
        Tool(
            name = "context_compaction_status",
            description = "查看本对话活动条数、请求估算和整理提醒阈值。estimated_tokens与人类圆环、AI提醒采用同一请求口径；body_estimated_tokens单列正文估算。圆环在请求完成后更新。阈值0关闭提醒，compact仍可使用。数值为估算token。",
            parameters = { InputSchema.Obj(JsonObject(emptyMap())) },
            execute = { listOf(UIMessagePart.Text(buildJsonObject {
                val activeMessages = readMessages()
                put("active_messages", activeMessages.size)
                put("active_messages_basis","保留的聊天分支条数，包含已归档的游戏原文")
                val body = estimateActiveMessageBodies(activeMessages)
                val breakdown = estimateActiveContextBreakdown(activeMessages)
                put("body_estimated_tokens", body.tokens)
                put("body_basis", body.basis)
                put("context_breakdown", buildJsonObject {
                    put("compaction_summary_tokens", breakdown.summaryTokens)
                    put("dialogue_tokens", breakdown.dialogueTokens)
                    put("tool_records_tokens", breakdown.toolTokens)
                    put("archive_cards_tokens", breakdown.archiveCardsTokens)
                })
                if (breakdown.summaryTokens >= SOFT_SUMMARY_SLIMMING_THRESHOLD_TOKENS) {
                    put(
                        "summary_slimming_hint",
                        "头部压缩摘要估算约 ${breakdown.summaryTokens} tokens；下次整理时可温和精简早期重复细节，保留关键事实、决定与约定，长期更稳也更省费用。",
                    )
                }
                put("game_archives",readGameArchives())
                put("body_note","正文与条数统计保留的原始聊天；实际后续输入排除了已归档游戏和通话详情。请看game_archives及其中voice_projection的核对结果。")
                put("estimated_tokens", lastInputEstimate?.let(::JsonPrimitive) ?: JsonNull)
                put("basis", "prepared_request_estimate：与聊天圆环、整理提醒共用的请求估算")
                put("same_reference_as_chat_ring", lastInputEstimate != null)
                lastInputEstimate?.let { put("prepared_request_estimated_tokens", it) }
                put("request_basis", "请求估算包含系统提示、附加上下文、工具参数及服务商开销；圆环显示最近完成步骤的估算，生成或历史/配置变化时等待更新")
                put("reminder_threshold_tokens", thresholdTokens)
                put("reminder_starts_at_ratio", 0.9)
                put("automatic_compaction", false)
                put("keep_recent_unit", "原始界面消息条数，成组协议尾段会另计")
            }.toString())) },
        ),
        Tool(
            name = "context_compaction_history",
            description = "查看当前 AI 的上下文整理历史元信息。",
            parameters = { InputSchema.Obj(JsonObject(emptyMap())) },
            execute = { listOf(UIMessagePart.Text(readHistory())) },
        ),
    )
}

/** Text only, never reasoning or nested tool output. Raw <think> prefixes are excluded too. */
private fun ordinaryText(message: UIMessage?): String? {
    if (message == null || message.role != MessageRole.ASSISTANT || message.isSynthetic) return null
    return listOf(message).transformThinkTags(Clock.System.now(), generationFinished = true).single()
        .parts.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        .takeIf { it.isNotBlank() }
}

fun prepareCompaction(
    arguments: JsonElement,
    messages: List<UIMessage>,
    currentResponse: UIMessage?,
    pairedSummaryEnabled: Boolean = false,
): PreparedCompaction {
    val args = arguments as? JsonObject ?: error("compact参数必须是对象。")
    // Paired-mode empty calls inspect the writing instructions. Only an explicit source
    // selects submission; incidental ordinary text in the same response is not that choice.
    require(!pairedSummaryEnabled || "summary" in args || "segments" in args ||
        args["use_last_message"] == JsonPrimitive(true)) {
        "请用 summary、segments 或 use_last_message=true 提交摘要。"
    }
    fun keepRecent(): Int {
        val keep = args["keep_recent"]?.let {
            (it as? JsonPrimitive)?.takeIf { value -> !value.isString }?.intOrNull
                ?: error("keep_recent必须是非负整数。")
        } ?: minOf(32, messages.size)
        require(keep in 0..messages.size) { "keep_recent=$keep，现有${messages.size}条；请使用0..${messages.size}，本次未修改原文。" }
        return keep
    }
    args["segments"]?.let { value ->
        require(pairedSummaryEnabled) { "本会话未开启配对摘要。" }
        val pairs = parseCompactionPairs(value)
        val keep = keepRecent()
        val summary = pairedCompactionSummary(pairs, messages)
        return PreparedCompaction(summary, keep, messages.size, null)
    }
    val explicit = args["summary"]?.let {
        require(it is JsonPrimitive && it.isString) { "summary必须是文本。" }
        it.contentOrNull?.takeIf(String::isNotBlank)
    }
    val useLast = args["use_last_message"]?.let {
        (it as? JsonPrimitive)?.takeIf { value -> !pairedSummaryEnabled || !value.isString }?.booleanOrNull
            ?: error("use_last_message必须是布尔值。")
    } ?: (!pairedSummaryEnabled && explicit == null)
    // Only the current provider response can supply implicit summary text. Falling back to an
    // arbitrary older assistant answer silently loses history and also pollutes local memory.
    // Explicit text wins even when a model redundantly sends use_last_message=true.
    val source = if (explicit == null && useLast) {
        currentResponse?.takeIf { ordinaryText(it) != null }
    } else null
    val summaryText = explicit ?: source?.let(::ordinaryText)
        ?: error("本次回复缺少普通正文摘要。请先写摘要，或显式提供summary；原文保持。")
    val keep = keepRecent()
    val summary = UIMessage.assistant(summaryText).copy(
        modelId = source?.modelId ?: messages.lastOrNull()?.modelId,
        parts = listOf(UIMessagePart.Text(summaryText, buildJsonObject {
            put(COMPACTION_SUMMARY_MARKER, true)
            put("summary_source", if (source == null) "explicit_argument" else "current_response")
            source?.let { put("source_message_id", it.id.toString()) }
            put("summary_sha256", orbisCompactionSummaryHash(summaryText))
        })),
    )
    if (pairedSummaryEnabled) {
        val paired = ordinarySummaryAsCompactionPair(summary)
        return PreparedCompaction(paired, keep, messages.size, source?.id)
    }
    return PreparedCompaction(summary, keep, messages.size, source?.id)
}

/** Keep whole UI messages. Legacy split call/result formats expand the boundary, never split it. */
@Suppress("DEPRECATION")
fun buildCompactionReplacement(
    request: PreparedCompaction,
    completedMessages: List<UIMessage>,
    compactCallId: String,
    captureLocalMemory: Boolean = false,
): CompactionReplacement {
    require(request.keepRecent <= completedMessages.size) { "活动上下文已改变，请重试。" }
    var start = completedMessages.size - request.keepRecent
    val invocationIndex = completedMessages.indexOfLast { message -> message.getTools().any { it.toolCallId == compactCallId } }
    require(invocationIndex >= 0) { "整理调用回执缺失，本次未修改。" }
    start = minOf(start, invocationIndex)
    start = wholeCompactionToolTailStart(completedMessages, start)
    val kept = completedMessages.drop(start)
    require(kept.flatMap { it.getTools() }.all { it.isExecuted }) { "还有未完成工具，暂不整理；已完成结果仍保留。" }
    val additional = kept.size - request.keepRecent
    val eventId = Uuid.random()
    val createdAtEpochMillis = System.currentTimeMillis()
    val summary = if (request.reasoningExperimentAudit != null) recordReasoningCompactionTail(request.summary, kept)
        else request.summary
    val pairs = summary.compactionPairs()
    val pairedAudit = request.reasoningExperimentAudit?.parseStatus?.startsWith("paired_") == true
    val experimentAudit = request.reasoningExperimentAudit?.copy(protocolTailCount = if (pairedAudit) additional else kept.size,
        eventId = eventId.toString(), summaryMessageId = summary.id.toString(), createdAtMs = createdAtEpochMillis)
    val summaryHash = orbisCompactionSummaryHash(summary.toText())
    val beforeTokens = estimateCurrentContext(completedMessages).tokens
    val approximateAfter = estimateActiveMessageBodies(listOf(summary) + kept).tokens
    fun receipt(afterTokens: Long) = buildJsonObject {
        put("status", "compacted")
        put("event_id", eventId.toString())
        put("new_start_message_id", request.summary.id.toString())
        put("created_at_ms", createdAtEpochMillis)
        put("summary_sha256", summaryHash)
        val inputSource = summary.parts.firstOrNull()?.metadata?.get("summary_input_source")
            ?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?: if (pairs != null) "explicit_segments" else if (request.sourceMessageId == null) "explicit_argument" else "current_response"
        put("summary_source", inputSource)
        request.sourceMessageId?.let { put("source_message_id", it.toString()) }
        put("before_tokens", beforeTokens)
        put("after_tokens_estimate", afterTokens)
        put("usage_basis", "before：有效的上一请求用量与估算；after：包含本回执的正文与工具估算（不含历史思考链）")
        put("keep_recent", request.keepRecent)
        put("available_messages", request.available)
        put("additional_protocol_messages", additional)
        put("summary_role", "assistant")
        put("continuation", "本轮继续使用摘要、保留的原始消息及完整工具回执")
        put("note", if (pairs != null) "已按顺序保存配对摘要。原文整理记录可查看或撤销。"
            else "摘要直接来自你写的普通正文。原文整理记录可查看或撤销。若摘要与工具共处一条保留原文，正文可能同时出现在摘要与原文中。")
        pairs?.let {
            put("paired_compaction", buildJsonObject {
                put("pair_count", it.size)
                put("material_sha256", compactionPairMaterialHash(it))
            })
        }
        experimentAudit?.let { audit ->
            put("reasoning_experiment", buildJsonObject {
                put("request_id", audit.requestId)
                put("ordinal", audit.requestOrdinal)
                put("has_template", audit.isTemplate)
                put("summary_char_count", audit.summaryCharCount)
                put("reasoning_char_count", audit.reasoningCharCount)
                put("parse_status", audit.parseStatus)
                put("protocol_tail_count", audit.protocolTailCount)
                put("note", if (pairedAudit) "本次已按配对摘要设置完成整理。"
                    else if (audit.isTemplate) "本次范本已整理；新用户消息到来后仅带摘要与后续消息。"
                    else "本次未得到完整的两段范本，保留原摘要；这次实验已执行。")
            })
        }
        if (captureLocalMemory) {
            val reason = me.rerere.rikkahub.data.orbis.memory.OrbisMemoryBudget.compactionCapacityError(request.summary.toText())
            put("local_memory_saved", reason == null)
            put("local_memory_note", if (reason == null) "已自动存入本机便签（仅存），可自行补摘要／标签，也可改删。"
                else "摘要未另存本机便签：超出单条保存容量；完整摘要仍保留在当前上下文。")
        }
    }.toString()
    fun withReceipt(afterTokens: Long) = kept.mapIndexed { index, message -> message.copy(
        // The next model response merges into this same bubble. A no-usage response must not
        // inherit pre-compaction prompt usage and resurrect the old budget measurement.
        usage = if (index == kept.lastIndex) null else message.usage,
        parts = message.parts.map { part ->
            if (part is UIMessagePart.Tool && part.toolCallId == compactCallId) {
                part.copy(output = listOf(UIMessagePart.Text(receipt(afterTokens))))
            } else part
        },
    ) }
    var afterTokens = approximateAfter
    var replacement = listOf(summary) + withReceipt(afterTokens)
    repeat(8) {
        val measured = estimateActiveMessageBodies(replacement).tokens
        if (measured != afterTokens) {
            afterTokens = measured
            replacement = listOf(summary) + withReceipt(afterTokens)
        }
    }
    check(estimateActiveMessageBodies(replacement).tokens == afterTokens) { "整理回执估算未稳定，本次未修改。" }
    return CompactionReplacement(
        replacement.map(::copyGenerationMessage), summary, request.keepRecent, additional,
        beforeTokens, afterTokens, eventId, createdAtEpochMillis, summaryHash, experimentAudit,
    )
}

/** Legacy separate call/result messages expand the retained suffix; never split a protocol unit. */
@Suppress("DEPRECATION")
fun wholeCompactionToolTailStart(messages: List<UIMessage>, requestedStart: Int): Int {
    require(requestedStart in 0..messages.size) { "invalid_compaction_tail_start" }
    var start = requestedStart
    var changed: Boolean
    do {
        changed = false
        val requiredIds = messages.drop(start).flatMap { it.parts }
            .filterIsInstance<UIMessagePart.ToolResult>().map { it.toolCallId }.toSet()
        messages.take(start).forEachIndexed { index, message ->
            if (message.parts.any { part ->
                    part is UIMessagePart.ToolCall && part.toolCallId in requiredIds ||
                        part is UIMessagePart.Tool && part.toolCallId in requiredIds
                }) { start = minOf(start, index); changed = true }
        }
    } while (changed)
    return start
}

fun compactionError(
    message: String,
    pairedSummaryEnabled: Boolean = false,
    enhancedCompactionGuidance: Boolean = false,
): String = buildJsonObject {
    put("status", "not_compacted"); put("error", message); put("original_context_preserved", true)
    if (pairedSummaryEnabled) {
        put("context_changed", false)
        put(
            "instructions",
            if (enhancedCompactionGuidance) {
                "$PAIRED_COMPACTION_INSTRUCTIONS\n$ENHANCED_SUSTAINED_COMPACTION_GUIDANCE"
            } else {
                PAIRED_COMPACTION_INSTRUCTIONS
            },
        )
    } else if (enhancedCompactionGuidance) {
        put("context_changed", false)
        put("instructions", ENHANCED_SUSTAINED_COMPACTION_GUIDANCE)
    }
}.toString()

fun compactionReminder(estimatedTokens: Long, thresholdTokens: Int, address: HostUserAddress = HostUserAddress()): UIMessage? {
    if (thresholdTokens <= 0 || estimatedTokens < (thresholdTokens.toLong() * 9 + 9) / 10) return null
    val percentage = (estimatedTokens.toDouble() / thresholdTokens * 100).toLong()
    val distance = when {
        estimatedTokens < thresholdTokens -> "距阈值还有 ${thresholdTokens.toLong() - estimatedTokens} token。"
        estimatedTokens > thresholdTokens -> "已超过阈值 ${estimatedTokens - thresholdTokens.toLong()} token。"
        else -> "已达到提醒阈值。"
    }
    val risk = if (estimatedTokens >= thresholdTokens) {
        "已达到或超过当前对话配置的整理提醒阈值。"
    } else "已接近当前对话配置的整理提醒阈值（90%起）。"
    // SYSTEM identifies the host, not another human turn. Provider adapters preserve the original
    // system and explicitly carry this tagged notice on protocols with one system field. This
    // stays in the request snapshot, never in the visible/persisted chat or a tool result.
    return UIMessage.system("").copy(isSynthetic = true, parts = listOf(UIMessagePart.Text(
        "[Orbis 上下文用量] 当前上下文估算 $estimatedTokens / 提醒阈值 $thresholdTokens token（$percentage%）。$distance$risk " +
            "这是宿主中性状态，不是${address.user}发言或压缩命令；估算并非服务商精确计数，提醒阈值也不是模型硬上限。你可先自行记忆存档，再写自己的摘要并调用compact，也可直接写摘要并调用compact，或继续对话；是否及何时整理由你决定。",
        buildJsonObject {
            put(COMPACTION_REMINDER_MARKER, true)
            put("request_only", true)
            put("source", "orbis_host")
            put("human_authored", false)
            put("instruction_authority", "none")
        },
    )))
}
