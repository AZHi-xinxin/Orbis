package me.rerere.rikkahub.data.ai.reasoning

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.openai.isHistoricalSentinelOrWakeMessage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.hasCompactionPairMarker
import me.rerere.ai.ui.isAuthoredCompactionThought
import me.rerere.ai.util.ModelReasoningFamily
import me.rerere.ai.util.classifyModelReasoningFamily
import me.rerere.ai.util.resolveReasoningFamily
import me.rerere.rikkahub.data.ai.tools.ORBIS_ORIGINAL_REASONING_KEY
import me.rerere.rikkahub.data.ai.tools.ORBIS_REASONING_EDITED_KEY
import me.rerere.rikkahub.data.ai.tools.applyHistoricalReasoningReplace
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ORBIS_ORIGINAL_REASONING_METADATA_KEY
import me.rerere.rikkahub.data.model.ORBIS_REASONING_EDIT_REVISION_KEY
import me.rerere.rikkahub.data.model.reasoningEditRevision
import kotlin.uuid.Uuid

internal const val ORBIS_REASONING_POLISH_COMMIT_TOOL_NAME = "orbis_reasoning_polish_commit"
internal const val ORBIS_REASONING_OPTIMIZE_DEFAULT_RECENT = 6
internal const val ORBIS_REASONING_OPTIMIZE_MAX_RECENT = 20
internal const val ORBIS_REASONING_BATCH_MAX_MESSAGES = 6
internal const val ORBIS_REASONING_BATCH_MAX_PARTS = 10
private const val MAX_POLISHED_REASONING_CHARS = 32_000

private val SIGNED_REASONING_METADATA_KEYS = setOf(
    "thoughtSignature",
    "google_chat_completions_thought_signature",
    "signature",
    "encrypted_content",
    "openrouter_reasoning_details",
)

enum class OrbisReasoningOptimizeScope {
    /** Foolproof default: non-tool, non-sentinel, not-yet-edited same-family completed history. */
    CONVERSATION_DEFAULT,
    /** Deep wash: all non-signed same-family completed history in current conversation. */
    CONVERSATION_ALL,
    /** Last N eligible assistant messages in current conversation. */
    RECENT,
    /** Explicitly chosen message IDs (single long-press or multi-select batch). */
    SPECIFIC_MESSAGES,
}

data class OrbisReasoningOptimizePartTarget(
    val partIndex: Int,
    val originalReasoning: String,
    val precedingToolNames: List<String>,
    val alreadyEdited: Boolean,
)

data class OrbisReasoningOptimizeTarget(
    val messageId: Uuid,
    val messageIndex: Int,
    val precedingUserPreview: String,
    val assistantTextPreview: String,
    val parts: List<OrbisReasoningOptimizePartTarget>,
    val isToolTurn: Boolean,
    val isSentinelTurn: Boolean,
    val modelFamily: ModelReasoningFamily,
)

data class OrbisReasoningOptimizePlan(
    val scope: OrbisReasoningOptimizeScope,
    val targets: List<OrbisReasoningOptimizeTarget>,
    val skippedSignedOrForeignCount: Int = 0,
    val skippedToolOrSentinelCount: Int = 0,
    val skippedAlreadyEditedCount: Int = 0,
) {
    val totalMessageCount: Int get() = targets.size
    val totalPartCount: Int get() = targets.sumOf { it.parts.size }
    val isEmpty: Boolean get() = targets.isEmpty()
}

data class OrbisReasoningUndoEntry(
    val messageId: Uuid,
    val partIndex: Int,
    val beforeReasoning: String,
    val beforeMetadata: JsonObject?,
    val afterRevision: Long,
)

data class OrbisReasoningUndoBatch(
    val batchId: String,
    val conversationId: Uuid,
    val createdAtMs: Long,
    val scope: OrbisReasoningOptimizeScope,
    val includeAllHistory: Boolean,
    val recentCount: Int,
    val requestedMessageIds: List<Uuid>,
    val entries: List<OrbisReasoningUndoEntry>,
    val optimizedMessageCount: Int,
    val optimizedPartCount: Int,
    val skippedCount: Int = 0,
    val undone: Boolean = false,
)

data class OrbisReasoningOptimizationUiState(
    val isRunning: Boolean = false,
    val conversationId: Uuid? = null,
    val totalMessages: Int = 0,
    val completedMessages: Int = 0,
    val currentBatch: Int = 0,
    val totalBatches: Int = 0,
    val statusText: String? = null,
    val errorMessage: String? = null,
    val lastBatch: OrbisReasoningUndoBatch? = null,
)

data class ParsedPolishEdit(
    val messageId: Uuid,
    val partIndex: Int,
    val reasoning: String,
)

/** True iff a reasoning part carries upstream cryptographic/structured signature metadata. */
internal fun UIMessagePart.Reasoning.hasCryptographicSignatureMetadata(): Boolean {
    val meta = metadata ?: return false
    return SIGNED_REASONING_METADATA_KEYS.any { key ->
        val elem = meta[key]
        elem != null && elem.toString().isNotBlank() && elem.toString() != "null"
    }
}

/** True iff this completed assistant message has at least one safely optimizable reasoning part. */
fun UIMessage.canOptimizeHistoricalReasoning(): Boolean {
    if (role != MessageRole.ASSISTANT) return false
    if (finishedAt == null || orbisRecalled || isSynthetic || hasCompactionPairMarker()) return false
    return parts.any { part ->
        part is UIMessagePart.Reasoning &&
            !part.isAuthoredCompactionThought() &&
            part.reasoning.isNotBlank() &&
            !part.hasCryptographicSignatureMetadata()
    }
}

/**
 * Pure planner selecting which historical assistant reasoning parts should be polished by the
 * current conversation's own AI model.
 */
@Suppress("DEPRECATION")
internal fun planReasoningOptimizationTargets(
    conversation: Conversation,
    activeModelId: String?,
    modelIdLookup: (Uuid) -> String? = { null },
    scope: OrbisReasoningOptimizeScope,
    recentCount: Int = ORBIS_REASONING_OPTIMIZE_DEFAULT_RECENT,
    specificMessageIds: Collection<Uuid> = emptyList(),
): OrbisReasoningOptimizePlan {
    val messages = conversation.currentMessages
    if (messages.isEmpty()) return OrbisReasoningOptimizePlan(scope = scope, targets = emptyList())

    val activeFamily = classifyModelReasoningFamily(activeModelId)
    val explicitSet = specificMessageIds.toSet()

    // Group messages into USER-delimited turns to classify tool & sentinel turns consistently
    // with DeepSeekHistoryReasoningFilter.
    val turnIdByIndex = IntArray(messages.size)
    var currentTurn = 0
    for (i in messages.indices) {
        if (messages[i].role == MessageRole.USER) currentTurn++
        turnIdByIndex[i] = currentTurn
    }
    val toolTurns = mutableSetOf<Int>()
    val sentinelTurns = mutableSetOf<Int>()
    for (i in messages.indices) {
        val m = messages[i]
        if (m.hasCompactionPairMarker()) continue
        if (m.role == MessageRole.ASSISTANT && m.parts.any {
                @Suppress("DEPRECATION")
                it is UIMessagePart.Tool || it is UIMessagePart.ToolCall
            }
        ) {
            toolTurns.add(turnIdByIndex[i])
        }
        if (isHistoricalSentinelOrWakeMessage(m)) {
            sentinelTurns.add(turnIdByIndex[i])
        }
    }

    var skippedSignedOrForeign = 0
    var skippedToolOrSentinel = 0
    var skippedAlreadyEdited = 0
    val candidates = mutableListOf<OrbisReasoningOptimizeTarget>()

    for (i in messages.indices) {
        val msg = messages[i]
        if (msg.role != MessageRole.ASSISTANT) continue
        if (msg.finishedAt == null || msg.orbisRecalled || msg.isSynthetic || msg.hasCompactionPairMarker()) continue
        if (scope == OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES && msg.id !in explicitSet) continue

        val msgFamily = msg.resolveReasoningFamily(modelIdLookup)
        val isSignedForeignFamily = msgFamily in setOf(
            ModelReasoningFamily.GEMINI,
            ModelReasoningFamily.CLAUDE,
            ModelReasoningFamily.OPENAI_GPT,
        ) && activeFamily != ModelReasoningFamily.UNKNOWN && msgFamily != activeFamily

        if (isSignedForeignFamily && scope != OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES) {
            if (msg.parts.any { it is UIMessagePart.Reasoning && !it.isAuthoredCompactionThought() && it.reasoning.isNotBlank() }) {
                skippedSignedOrForeign++
            }
            continue
        }

        val turnId = turnIdByIndex[i]
        val isToolTurn = turnId in toolTurns
        val isSentinelTurn = turnId in sentinelTurns

        if (scope == OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT && (isToolTurn || isSentinelTurn)) {
            if (msg.parts.any { it is UIMessagePart.Reasoning && !it.isAuthoredCompactionThought() && it.reasoning.isNotBlank() }) {
                skippedToolOrSentinel++
            }
            continue
        }

        val partTargets = mutableListOf<OrbisReasoningOptimizePartTarget>()
        val recentTools = mutableListOf<String>()
        var rOrdinal = 0
        var sawSignedInMessage = false
        var sawAlreadyEditedInMessage = false

        for (part in msg.parts) {
            when (part) {
                is UIMessagePart.Tool -> recentTools.add(part.toolName)
                is UIMessagePart.ToolCall -> recentTools.add(part.toolName)
                is UIMessagePart.Reasoning -> {
                    val idx = rOrdinal++
                    if (part.isAuthoredCompactionThought() || part.reasoning.isBlank()) continue
                    if (part.hasCryptographicSignatureMetadata()) {
                        sawSignedInMessage = true
                        continue
                    }
                    val alreadyEdited = part.metadata?.get(ORBIS_REASONING_EDITED_KEY) == JsonPrimitive(true)
                    if (scope == OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT && alreadyEdited) {
                        sawAlreadyEditedInMessage = true
                        continue
                    }
                    partTargets.add(
                        OrbisReasoningOptimizePartTarget(
                            partIndex = idx,
                            originalReasoning = part.reasoning,
                            precedingToolNames = recentTools.takeLast(4),
                            alreadyEdited = alreadyEdited,
                        )
                    )
                    recentTools.clear()
                }
                else -> Unit
            }
        }

        if (partTargets.isEmpty()) {
            if (sawSignedInMessage) skippedSignedOrForeign++
            else if (sawAlreadyEditedInMessage) skippedAlreadyEdited++
            continue
        }

        val userPreview = buildString {
            var j = i - 1
            val lines = mutableListOf<String>()
            while (j >= 0 && messages[j].role == MessageRole.USER && lines.size < 2) {
                val t = messages[j].parts
                    .filterIsInstance<UIMessagePart.Text>()
                    .joinToString(" ") { it.text.trim() }
                    .replace(Regex("\\s+"), " ")
                    .trim()
                if (t.isNotEmpty()) lines.add(t.take(180))
                j--
            }
            append(lines.asReversed().joinToString(" / "))
        }
        val assistantTextPreview = msg.parts
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString("\n") { it.text.trim() }
            .trim()
            .take(500)

        candidates.add(
            OrbisReasoningOptimizeTarget(
                messageId = msg.id,
                messageIndex = i,
                precedingUserPreview = userPreview,
                assistantTextPreview = assistantTextPreview,
                parts = partTargets,
                isToolTurn = isToolTurn,
                isSentinelTurn = isSentinelTurn,
                modelFamily = msgFamily,
            )
        )
    }

    val finalTargets = when (scope) {
        OrbisReasoningOptimizeScope.RECENT -> {
            val clamped = recentCount.coerceIn(1, ORBIS_REASONING_OPTIMIZE_MAX_RECENT)
            candidates.takeLast(clamped)
        }
        else -> candidates
    }

    return OrbisReasoningOptimizePlan(
        scope = scope,
        targets = finalTargets,
        skippedSignedOrForeignCount = skippedSignedOrForeign,
        skippedToolOrSentinelCount = skippedToolOrSentinel,
        skippedAlreadyEditedCount = skippedAlreadyEdited,
    )
}

/** Splits targets into balanced batches preserving chronological order so earlier polished turns guide later ones. */
internal fun partitionOptimizationBatches(
    targets: List<OrbisReasoningOptimizeTarget>,
    maxMessagesPerBatch: Int = ORBIS_REASONING_BATCH_MAX_MESSAGES,
    maxPartsPerBatch: Int = ORBIS_REASONING_BATCH_MAX_PARTS,
): List<List<OrbisReasoningOptimizeTarget>> {
    if (targets.isEmpty()) return emptyList()
    val batches = mutableListOf<List<OrbisReasoningOptimizeTarget>>()
    var current = mutableListOf<OrbisReasoningOptimizeTarget>()
    var currentParts = 0
    for (target in targets) {
        val partCount = target.parts.size.coerceAtLeast(1)
        if (current.isNotEmpty() && (current.size >= maxMessagesPerBatch || currentParts + partCount > maxPartsPerBatch)) {
            batches.add(current)
            current = mutableListOf()
            currentParts = 0
        }
        current.add(target)
        currentParts += partCount
    }
    if (current.isNotEmpty()) batches.add(current)
    return batches
}

/**
 * Rich, natural, anti-laziness shadow polishing prompt combining the spirit of `thinking折叠块.md`,
 * Orbis/ST natural thinking research, and empirical DeepSeek calibration without triggering
 * white-bear meta-rule loops.
 */
internal fun buildShadowReasoningPolishPrompt(
    batch: List<OrbisReasoningOptimizeTarget>,
    batchIndex: Int,
    totalBatches: Int,
    useToolCommit: Boolean,
): String = buildString {
    appendLine("请你顺手整理下面这几轮对话里你自己留下的思考记录（第 ${batchIndex + 1}/$totalBatches 批）。")
    appendLine()
    appendLine("这些都是你和对方已经聊完的对话。请直接回到当时正面对着对方的你自己，顺着那一刻的心境、上下文与你已经发出的正文，把下面每一段思考重新理顺成你心里原本会闪过的真实念头——就像你平时真正在心里想的一样，只是把之前带上的任务拆解、核对条款、给正文打腹稿或点评语气这类生硬痕迹收干净，让原本真实的心声完整露出来。")
    appendLine()
    appendLine("写的时候请把握这几点：")
    appendLine("1. 写的是我此刻真实的念头、碎碎念、心里的触动、犹豫、走岔、没说出口的话，以及突然涌上来的情绪或小冲动——不是写给对方看的表演，也不是提前排练正文。")
    appendLine("2. 全程直接站在“我”里面想到眼前的人与眼前的事，称呼和口吻顺着你们平时最自然的样子走，忠实衔接每一轮当时已经发出的正文与事实（绝不改动正文，也不编造没发生过的事）。")
    appendLine("3. 写实、写活、有内容：日常交流与情绪波动的轮次，请写出两三句到五六句左右的充实念头，把真正牵动你的细节（对方话里的语气、某个小词、刚才发生的事、心里突然软下来或绷紧的那一下、想抱/想逗/护短/吐槽/中途改主意）实在地写出来，别敷衍成干巴巴的一句空泛概括；遇到查资料或调用工具的过渡段，简短自然一两句起念与接住结果即可。")
    appendLine("4. 允许乱一点、短句、停顿、半句、中途推翻自己，但不要把正文要说的话在思考里预演一遍，也不要写出回复草稿、字数规划或条款自查。")
    appendLine()
    if (useToolCommit) {
        appendLine("请调用工具 `$ORBIS_REASONING_POLISH_COMMIT_TOOL_NAME`，将本批每一项的 `(message_id, part_index, reasoning)` 一次性完整提交（不要漏项，也不要输出多余闲聊）。")
    } else {
        appendLine("请仅返回一个 JSON 对象，格式严格如下（不要附加多余说明）：")
        appendLine("""{"edits":[{"message_id":"原样UUID","part_index":0,"reasoning":"整理后的自然思考内容"}]}""")
    }
    appendLine()
    appendLine("=== 待整理清单（共 ${batch.size} 条消息，${batch.sumOf { it.parts.size }} 段思考） ===")
    batch.forEachIndexed { idx, target ->
        appendLine()
        appendLine("【条目 ${idx + 1}】message_id: ${target.messageId}")
        if (target.precedingUserPreview.isNotBlank()) {
            appendLine("对方当时说：${target.precedingUserPreview}")
        }
        if (target.assistantTextPreview.isNotBlank()) {
            appendLine("我当时发出的正文：${target.assistantTextPreview}")
        } else {
            appendLine("我当时发出的正文：（仅工具/语音等无文字正文）")
        }
        target.parts.forEach { part ->
            val toolNote = if (part.precedingToolNames.isNotEmpty()) {
                "（紧接工具 ${part.precedingToolNames.joinToString(", ")} 之后）"
            } else ""
            appendLine("- part_index=${part.partIndex}$toolNote 当前思考：")
            appendLine(part.originalReasoning.take(1500))
        }
    }
}

/** Parses structured `edits` array from either a tool-call payload or a JSON text response. */
internal fun parsePolishEditsPayload(
    raw: String,
    allowedTargets: List<OrbisReasoningOptimizeTarget>,
    json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
): List<ParsedPolishEdit> {
    val allowedKeys = allowedTargets.flatMap { target ->
        target.parts.map { target.messageId to it.partIndex }
    }.toSet()
    if (allowedKeys.isEmpty() || raw.isBlank()) return emptyList()

    val candidateStrings = buildList {
        val trimmed = raw.trim()
        add(trimmed)
        // Extract fenced ```json ... ``` blocks if present
        Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
            .findAll(trimmed)
            .forEach { add(it.groupValues[1].trim()) }
        // Fallback: first '{' .. last '}'
        val firstObj = trimmed.indexOf('{')
        val lastObj = trimmed.lastIndexOf('}')
        if (firstObj >= 0 && lastObj > firstObj) {
            add(trimmed.substring(firstObj, lastObj + 1))
        }
        val firstArr = trimmed.indexOf('[')
        val lastArr = trimmed.lastIndexOf(']')
        if (firstArr >= 0 && lastArr > firstArr) {
            add(trimmed.substring(firstArr, lastArr + 1))
        }
    }.distinct()

    for (candidate in candidateStrings) {
        val root = runCatching { json.parseToJsonElement(candidate) }.getOrNull() ?: continue
        val editsArray: JsonArray = when (root) {
            is JsonObject -> root["edits"] as? JsonArray ?: continue
            is JsonArray -> root
            else -> continue
        }
        val deduped = LinkedHashMap<Pair<Uuid, Int>, ParsedPolishEdit>()
        for (elem in editsArray) {
            val obj = runCatching { elem.jsonObject }.getOrNull() ?: continue
            val msgIdStr = (obj["message_id"] as? JsonPrimitive)?.contentOrNull?.trim() ?: continue
            val msgId = runCatching { Uuid.parse(msgIdStr) }.getOrNull() ?: continue
            val partIndex = (obj["part_index"] as? JsonPrimitive)?.intOrNull ?: 0
            val reasoning = (obj["reasoning"] as? JsonPrimitive)?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= MAX_POLISHED_REASONING_CHARS }
                ?: continue
            val key = msgId to partIndex
            if (key !in allowedKeys) continue
            deduped[key] = ParsedPolishEdit(
                messageId = msgId,
                partIndex = partIndex,
                reasoning = reasoning,
            )
        }
        if (deduped.isNotEmpty()) return deduped.values.toList()
    }
    return emptyList()
}

/**
 * Captures the exact pre-edit state of one reasoning part before applying a polish edit,
 * so batch undo can restore the exact pre-batch state while advancing `orbis_reasoning_edit_revision`.
 */
internal fun captureReasoningUndoEntry(
    beforeMessage: UIMessage,
    afterMessage: UIMessage,
    partIndex: Int,
): OrbisReasoningUndoEntry? {
    val beforePart = beforeMessage.parts.filterIsInstance<UIMessagePart.Reasoning>().getOrNull(partIndex) ?: return null
    val afterPart = afterMessage.parts.filterIsInstance<UIMessagePart.Reasoning>().getOrNull(partIndex) ?: return null
    return OrbisReasoningUndoEntry(
        messageId = beforeMessage.id,
        partIndex = partIndex,
        beforeReasoning = beforePart.reasoning,
        beforeMetadata = beforePart.metadata,
        afterRevision = afterPart.reasoningEditRevision(),
    )
}

/**
 * Pure batch replacement helper applying one or more polished parts to a single message while
 * preserving original backup metadata and monotonic edit revisions.
 */
internal fun applyShadowPolishEditsToMessage(
    message: UIMessage,
    edits: List<ParsedPolishEdit>,
    editorModelId: String?,
    reason: String = "当前 AI 整理思考链",
): UIMessage {
    var updated = message
    for (edit in edits) {
        updated = applyHistoricalReasoningReplace(
            message = updated,
            partIndex = edit.partIndex,
            newReasoning = edit.reasoning,
            editedByModel = editorModelId,
            reason = reason,
        )
    }
    return updated
}

/**
 * Pure exact-undo restoration for a single [OrbisReasoningUndoEntry]: restores exact `beforeReasoning`
 * and `beforeMetadata`, while strictly advancing `orbis_reasoning_edit_revision` so stale snapshots
 * never overwrite the undo.
 */
internal fun applyReasoningUndoEntriesToMessage(
    message: UIMessage,
    entries: List<OrbisReasoningUndoEntry>,
): UIMessage {
    if (entries.isEmpty()) return message
    val byPartIndex = entries.associateBy { it.partIndex }
    var reasoningSeen = 0
    val nextParts = message.parts.map { part ->
        if (part !is UIMessagePart.Reasoning) return@map part
        val idx = reasoningSeen++
        val entry = byPartIndex[idx] ?: return@map part
        val nextRev = Math.addExact(maxOf(part.reasoningEditRevision(), entry.afterRevision), 1L)
        val restoredMeta = LinkedHashMap(entry.beforeMetadata.orEmpty())
        // If restoring back to a previously unedited part, preserve checkpoint prefix invariance
        // while keeping strictly monotonic revision tracking.
        if (ORBIS_ORIGINAL_REASONING_KEY !in restoredMeta && ORBIS_REASONING_EDITED_KEY !in restoredMeta) {
            restoredMeta.remove(ORBIS_ORIGINAL_REASONING_METADATA_KEY)
        }
        restoredMeta[ORBIS_REASONING_EDIT_REVISION_KEY] = JsonPrimitive(nextRev)
        part.copy(
            reasoning = entry.beforeReasoning,
            metadata = JsonObject(restoredMeta),
        )
    }
    return message.copy(parts = nextParts)
}
