package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.contextpruning.CONTEXT_PRUNING_TOOL_NAME

internal const val ORBIS_CLEARED_TOOL_SUMMARY_MARKER = "orbis_cleared_tool_summary_v1"
internal const val ORBIS_MIMICKED_TOOL_SUMMARY_NOTICE_MARKER = "orbis_fake_tool_call_notice_v1"
private const val ORBIS_CLEARED_TOOL_SUMMARY_DELETED_PROJECTED = "deleted_projected"
private const val ORBIS_CLEARED_TOOL_SUMMARY_ITEMS = "items"
private const val DEFERRED_TOOL_CALL_NAME = "orbis_tool_call"
private const val DEFERRED_TOOL_DISCOVER_NAME = "orbis_tool_discover"
private const val MAX_CLEARED_TOOL_NAME_CHARS = 80
private const val MAX_CLEARED_TOOL_JSON_PARSE_CHARS = 32_768
private const val MAX_CLEARED_TOOL_SUMMARY_ITEMS = 24

private val MIMICKED_CLEARED_TOOL_SUMMARY_STANDALONE_REGEX = Regex(
    """^(?:\[宿主工具简记(?:（[^\]\r\n]*）)?[：:][^\]\r\n]+\]|<orbis_pruned_tool_history>[^<\r\n]+</orbis_pruned_tool_history>)$"""
)
private val MIMICKED_CLEARED_TOOL_SUMMARY_LEADING_REGEX = Regex(
    """^(?:\[宿主工具简记(?:（[^\]\r\n]*）)?[：:][^\]\r\n]*\((?:成功|失败|已完成|已拒绝|未执行|已中断|未完成)\)(?:×\d+)?[^\]\r\n]*\]|<orbis_pruned_tool_history>[^<\r\n]*\((?:成功|失败|已完成|已拒绝|未执行|已中断|未完成)\)(?:×\d+)?[^<\r\n]*</orbis_pruned_tool_history>)"""
)

private val clearedToolSummaryJson = Json { ignoreUnknownKeys = true; isLenient = true }

data class OrbisClearedToolBrief(
    val toolName: String,
    val outcome: String,
)

/**
 * Human-readable and AI-readable concise tool identifier for cleared/deleted tool cards.
 * Unwraps deferred tool proxy calls (`orbis_tool_call`) to expose the real target tool name
 * without leaking arbitrary argument payloads.
 */
fun resolveClearedToolDisplayName(tool: UIMessagePart.Tool): String {
    val base = sanitizeBriefToken(tool.toolName).ifEmpty { "unknown_tool" }
    return when (base) {
        DEFERRED_TOOL_CALL_NAME -> {
            val target = extractInputStringField(tool.input, "name")
            if (target != null) "$DEFERRED_TOOL_CALL_NAME→$target" else DEFERRED_TOOL_CALL_NAME
        }
        DEFERRED_TOOL_DISCOVER_NAME -> {
            val target = extractInputStringField(tool.input, "name")
            if (target != null) "$DEFERRED_TOOL_DISCOVER_NAME($target)" else DEFERRED_TOOL_DISCOVER_NAME
        }
        else -> base
    }
}

/**
 * Concise execution status derived strictly from structured status markers, never copying
 * arbitrary response body text or attachment paths.
 */
fun resolveClearedToolOutcome(tool: UIMessagePart.Tool): String {
    if (!tool.isExecuted) return "未完成"
    if (tool.approvalState is ToolApprovalState.Denied) return "已拒绝"
    val firstText = tool.output.filterIsInstance<UIMessagePart.Text>()
        .firstOrNull { it.text.isNotBlank() }?.text?.trim()
    if (firstText.isNullOrEmpty()) {
        return if (tool.output.any { it !is UIMessagePart.Text }) "成功" else "已完成"
    }
    if (firstText.startsWith("{") && firstText.length <= MAX_CLEARED_TOOL_JSON_PARSE_CHARS) {
        val obj = runCatching { clearedToolSummaryJson.parseToJsonElement(firstText) as? JsonObject }.getOrNull()
        if (obj != null) {
            return classifyJsonToolOutcome(obj)
        }
    }
    val lower = firstText.lowercase()
    return when {
        firstText.startsWith("人类拒绝执行工具") -> "已拒绝"
        lower.startsWith("error:") || lower.startsWith("failed:") || firstText.startsWith("工具执行失败") -> "失败"
        else -> "成功"
    }
}

private fun classifyJsonToolOutcome(obj: JsonObject): String {
    val code = obj.stringValue("code")?.lowercase()
    when (code) {
        "tool_approval_cancelled_before_execution" -> return "已拒绝"
        "tool_not_provided", "tool_approval_context_changed", "toy_connection_unavailable" -> return "未执行"
        "tool_execution_interrupted", "generation_cancelled_by_user" -> return "已中断"
    }
    val status = obj.stringValue("status")?.lowercase()
    when (status) {
        "rejected", "denied" -> return "已拒绝"
        "error", "failed", "failure" -> return "失败"
        "interrupted", "cancelled", "canceled" -> return "已中断"
    }
    if (obj.boolValue("ok") == false || obj.boolValue("success") == false) return "失败"
    if (obj.boolValue("denied") == true) return "已拒绝"
    val errorEl = obj["error"]
    if (errorEl != null && errorEl !is JsonNull) {
        val errorText = (errorEl as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        if (errorEl !is JsonPrimitive || errorText.isNotEmpty()) {
            if (errorText.startsWith("人类拒绝执行工具")) return "已拒绝"
            val performed = obj["execution_performed"]
            if (performed is JsonPrimitive && performed.booleanOrNull == false) return "未执行"
            if (performed is JsonNull) return "已中断"
            return "失败"
        }
    }
    return "成功"
}

fun summarizeClearedTool(tool: UIMessagePart.Tool): OrbisClearedToolBrief? {
    if (tool.toolName == CONTEXT_PRUNING_TOOL_NAME) return null
    return OrbisClearedToolBrief(
        toolName = resolveClearedToolDisplayName(tool),
        outcome = resolveClearedToolOutcome(tool),
    )
}

fun formatClearedToolBriefReceipt(briefs: List<OrbisClearedToolBrief>): String? {
    if (briefs.isEmpty()) return null
    val collapsed = mutableListOf<Pair<OrbisClearedToolBrief, Int>>()
    briefs.forEach { brief ->
        val last = collapsed.lastOrNull()
        if (last != null && last.first == brief) {
            collapsed[collapsed.lastIndex] = last.first to (last.second + 1)
        } else {
            collapsed += brief to 1
        }
    }
    val rendered = collapsed.take(MAX_CLEARED_TOOL_SUMMARY_ITEMS).map { (brief, count) ->
        if (count > 1) "${brief.toolName}(${brief.outcome})×$count" else "${brief.toolName}(${brief.outcome})"
    }
    val suffix = if (collapsed.size > MAX_CLEARED_TOOL_SUMMARY_ITEMS) "等共${briefs.size}次调用" else ""
    return "<orbis_pruned_tool_history>${rendered.joinToString("、")}$suffix</orbis_pruned_tool_history>"
}

fun createClearedToolSummaryPart(
    briefs: List<OrbisClearedToolBrief>,
    deletedProjected: Boolean = false,
): UIMessagePart.Text? {
    val text = formatClearedToolBriefReceipt(briefs) ?: return null
    return UIMessagePart.Text(
        text = text,
        metadata = buildJsonObject {
            put(ORBIS_CLEARED_TOOL_SUMMARY_MARKER, true)
            if (deletedProjected) put(ORBIS_CLEARED_TOOL_SUMMARY_DELETED_PROJECTED, true)
            put(ORBIS_CLEARED_TOOL_SUMMARY_ITEMS, buildJsonArray {
                briefs.forEach { brief ->
                    add(buildJsonObject {
                        put("n", brief.toolName)
                        put("o", brief.outcome)
                    })
                }
            })
        },
    )
}

fun UIMessagePart.isClearedToolSummaryPart(): Boolean =
    this is UIMessagePart.Text && metadata?.get(ORBIS_CLEARED_TOOL_SUMMARY_MARKER) == JsonPrimitive(true)

fun UIMessagePart.isMimickedToolSummaryNoticePart(): Boolean =
    this is UIMessagePart.Text && metadata?.get(ORBIS_MIMICKED_TOOL_SUMMARY_NOTICE_MARKER) == JsonPrimitive(true)

/**
 * Detects when a model writes a fake host tool-summary receipt in its own prose instead of
 * emitting a real tool call. Ignores genuine host-injected summary parts, fenced code blocks,
 * and inline quotations discussing the format.
 */
fun detectMimickedClearedToolSummary(message: UIMessage): Boolean = message.parts.any { part ->
    if (part !is UIMessagePart.Text ||
        part.isClearedToolSummaryPart() ||
        part.isMimickedToolSummaryNoticePart()
    ) {
        return@any false
    }
    var inCodeFence = false
    part.text.lineSequence().any { rawLine ->
        val line = rawLine.trim()
        if (line.startsWith("```") || line.startsWith("~~~")) {
            inCodeFence = !inCodeFence
            false
        } else {
            !inCodeFence && (
                MIMICKED_CLEARED_TOOL_SUMMARY_STANDALONE_REGEX.matches(line) ||
                    MIMICKED_CLEARED_TOOL_SUMMARY_LEADING_REGEX.containsMatchIn(line)
                )
        }
    }
}

/**
 * Appends an idempotent visible host audit notice when a model mimics a pruned tool history
 * receipt without issuing a real tool call.
 */
fun appendMimickedToolSummaryWarning(
    message: UIMessage,
    hadRealToolsEarlierInTurn: Boolean = false,
): UIMessage {
    if (message.parts.any { it.isMimickedToolSummaryNoticePart() }) return message
    val noticeText = if (hadRealToolsEarlierInTurn) {
        "\n\n> ⚠️ 宿主核验提醒：本步未发起新的真实工具调用，上方工具简记为模型正文仿写，相关操作未通过该简记执行（请以真实工具卡片为准）。"
    } else {
        "\n\n> ⚠️ 宿主核验提醒：本轮未发起任何真实工具调用，上方工具简记为模型正文仿写，所提到的操作并未实际执行；请点重新生成或让 AI 发起真实工具调用。"
    }
    val noticePart = UIMessagePart.Text(
        text = noticeText,
        metadata = buildJsonObject {
            put(ORBIS_MIMICKED_TOOL_SUMMARY_NOTICE_MARKER, true)
        },
    )
    return message.copy(parts = message.parts + noticePart)
}

internal fun UIMessage.existingClearedToolSummaryBriefs(): List<OrbisClearedToolBrief> {
    val part = parts.firstOrNull { it.isClearedToolSummaryPart() } as? UIMessagePart.Text ?: return emptyList()
    val arr = part.metadata?.get(ORBIS_CLEARED_TOOL_SUMMARY_ITEMS) as? JsonArray ?: return emptyList()
    return arr.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val n = obj.stringValue("n") ?: return@mapNotNull null
        val o = obj.stringValue("o") ?: return@mapNotNull null
        OrbisClearedToolBrief(n, o)
    }
}

private fun UIMessage.hasProjectedDeletedToolSummary(): Boolean = parts.any {
    it.isClearedToolSummaryPart() &&
        it.metadata?.get(ORBIS_CLEARED_TOOL_SUMMARY_DELETED_PROJECTED) == JsonPrimitive(true)
}

internal fun insertClearedToolSummaryPart(
    message: UIMessage,
    summaryPart: UIMessagePart.Text,
): UIMessage {
    val cleanedParts = message.parts.filterNot { it.isClearedToolSummaryPart() }
    return message.copy(parts = cleanedParts + summaryPart)
}

internal fun UIMessage.withPrunedToolBriefs(briefs: List<OrbisClearedToolBrief>): UIMessage {
    if (role != MessageRole.ASSISTANT || orbisRecalled || briefs.isEmpty()) return this
    val combined = existingClearedToolSummaryBriefs() + briefs
    val summaryPart = createClearedToolSummaryPart(
        briefs = combined,
        deletedProjected = hasProjectedDeletedToolSummary(),
    ) ?: return this
    return insertClearedToolSummaryPart(this, summaryPart)
}

/**
 * Strictly idempotent request-only projection for manually deleted/batch-cleared tools.
 * Merges cleanly with any tool brief receipt already emitted by context pruning.
 * Never persisted into stored message parts or rendered in human chat bubbles.
 */
fun UIMessage.withDeletedToolBriefReceipt(): UIMessage {
    if (role != MessageRole.ASSISTANT || orbisRecalled) return this
    if (deletedToolRecords.isEmpty() || hasProjectedDeletedToolSummary()) return this
    val deletedBriefs = deletedToolRecords
        .sortedBy { it.originalPartIndex }
        .mapNotNull { summarizeClearedTool(it.tool) }
    if (deletedBriefs.isEmpty()) return this
    val combined = existingClearedToolSummaryBriefs() + deletedBriefs
    val summaryPart = createClearedToolSummaryPart(briefs = combined, deletedProjected = true) ?: return this
    return insertClearedToolSummaryPart(this, summaryPart)
}

/**
 * Projects brief receipts for all manually deleted tools across a request message list.
 * Strictly idempotent. If a tool-only assistant message has no other parts and is immediately
 * followed by another non-recalled assistant message, folds its briefs forward into that message
 * to avoid adding extra consecutive assistant turns.
 */
fun List<UIMessage>.projectDeletedToolBriefReceipts(): List<UIMessage> {
    if (none { it.role == MessageRole.ASSISTANT && !it.orbisRecalled && it.deletedToolRecords.isNotEmpty() && !it.hasProjectedDeletedToolSummary() }) {
        return this
    }
    val result = ArrayList<UIMessage>(size)
    val carriedBriefs = mutableListOf<OrbisClearedToolBrief>()
    var changed = false

    for (index in indices) {
        val message = this[index]
        if (message.role != MessageRole.ASSISTANT || message.orbisRecalled) {
            carriedBriefs.clear()
            result += message
            continue
        }

        val ownDeletedBriefs = if (message.hasProjectedDeletedToolSummary()) {
            emptyList()
        } else {
            message.deletedToolRecords
                .sortedBy { it.originalPartIndex }
                .mapNotNull { summarizeClearedTool(it.tool) }
        }
        val existingBriefs = message.existingClearedToolSummaryBriefs()
        val hasVisibleParts = message.parts.any { !it.isClearedToolSummaryPart() }
        val next = getOrNull(index + 1)
        val combinedBriefs = carriedBriefs + existingBriefs + ownDeletedBriefs

        val canFoldIntoNextAssistant = !hasVisibleParts &&
            combinedBriefs.isNotEmpty() &&
            next != null && next.role == MessageRole.ASSISTANT && !next.orbisRecalled

        if (canFoldIntoNextAssistant) {
            carriedBriefs.clear()
            carriedBriefs.addAll(combinedBriefs)
            changed = true
            continue
        }

        if (carriedBriefs.isEmpty() && ownDeletedBriefs.isEmpty()) {
            result += message
        } else {
            carriedBriefs.clear()
            val summaryPart = createClearedToolSummaryPart(
                briefs = combinedBriefs,
                deletedProjected = message.hasProjectedDeletedToolSummary() || ownDeletedBriefs.isNotEmpty(),
            )
            if (summaryPart != null) {
                result += insertClearedToolSummaryPart(message, summaryPart)
                changed = true
            } else {
                result += message
            }
        }
    }
    return if (changed) result else this
}

private fun extractInputStringField(input: String, key: String): String? {
    val trimmed = input.trim()
    if (!trimmed.startsWith("{") || trimmed.length > MAX_CLEARED_TOOL_JSON_PARSE_CHARS) return null
    val obj = runCatching { clearedToolSummaryJson.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: return null
    val raw = obj.stringValue(key) ?: return null
    return sanitizeBriefToken(raw).takeIf { it.isNotEmpty() }
}

private fun sanitizeBriefToken(raw: String): String = raw
    .replace('\n', ' ')
    .replace('\r', ' ')
    .replace('\t', ' ')
    .trim()
    .take(MAX_CLEARED_TOOL_NAME_CHARS)

private fun JsonObject.stringValue(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.boolValue(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
