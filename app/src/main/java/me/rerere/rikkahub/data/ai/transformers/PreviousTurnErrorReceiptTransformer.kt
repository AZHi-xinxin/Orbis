package me.rerere.rikkahub.data.ai.transformers

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.diagnostics.PREVIOUS_TURN_ERROR_RECEIPT_TTL_MS
import me.rerere.rikkahub.data.orbis.diagnostics.PreviousTurnErrorReceipt
import me.rerere.rikkahub.data.orbis.diagnostics.diagnosticCodes
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid

private const val PREVIOUS_TURN_ERROR_RECEIPT_PROJECTION = "orbis_previous_turn_error_receipt_projection"

private val receiptTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

internal fun formatPreviousTurnErrorElapsed(elapsedMs: Long): String {
    val safeSec = (elapsedMs.coerceAtLeast(0L)) / 1_000L
    return when {
        safeSec < 60L -> "约 ${safeSec} 秒前"
        else -> "约 ${safeSec / 60L} 分钟前"
    }
}

/**
 * Only genuine human chat/voice turns are eligible targets for a previous-turn error receipt.
 * Excludes sentinel/external `orbisEvent` wakes, synthetic prompts, silent pats, visual call
 * frames, and tool-only messages.
 */
internal fun isEligibleHumanTurnMessageForPreviousTurnErrorReceipt(message: UIMessage): Boolean =
    message.role == MessageRole.USER &&
        !message.isSynthetic &&
        message.orbisEvent == null &&
        message.orbisPat == null &&
        message.orbisVoiceCallKind in setOf(null, "turn") &&
        message.getTools().isEmpty()

/**
 * Returns the exact message ID of the current turn's human input ONLY when the latest
 * non-assistant/non-tool trigger message in [messages] is itself an eligible human turn
 * (and not a synthetic SYSTEM voice opening, sentinel event, synthetic visual frame, silent pat,
 * or bypass turn). When [expectedIncomingMessageId] is supplied, the latest trigger must also
 * match that exact incoming message ID. Never falls back to an older historical USER message.
 */
internal fun resolveEligiblePreviousTurnErrorTargetMessageId(
    messages: List<UIMessage>,
    expectedIncomingMessageId: Uuid? = null,
): Uuid? {
    val lastTriggerIndex = messages.indexOfLast {
        it.role != MessageRole.ASSISTANT && it.role != MessageRole.TOOL
    }
    if (lastTriggerIndex < 0) return null
    val lastTrigger = messages[lastTriggerIndex]
    if (expectedIncomingMessageId != null && lastTrigger.id != expectedIncomingMessageId) return null
    if (!isEligibleHumanTurnMessageForPreviousTurnErrorReceipt(lastTrigger)) return null
    return lastTrigger.id
}

/**
 * Records a continuation-lane generation failure ONLY when the immutable failed turn snapshot
 * belongs to a genuine non-consultation human turn (never for background save errors or non-human
 * sentinel/visual/opening/pat turns).
 */
internal fun recordHumanContinuationGenerationFailureIfEligible(
    store: me.rerere.rikkahub.data.orbis.diagnostics.PreviousTurnErrorReceiptStore,
    turnSnapshot: me.rerere.rikkahub.data.model.Conversation,
    turnInput: UIMessage?,
    failure: Throwable,
): PreviousTurnErrorReceipt? {
    if (failure is kotlinx.coroutines.CancellationException ||
        failure is ScreenShareFrameRevokedException ||
        turnSnapshot.isConsultation
    ) {
        return null
    }
    if (resolveEligiblePreviousTurnErrorTargetMessageId(
            messages = turnSnapshot.currentMessages,
            expectedIncomingMessageId = turnInput?.id,
        ) == null
    ) {
        return null
    }
    return store.recordFailure(turnSnapshot.assistantId, turnSnapshot.id, failure)
}

/**
 * Formats a sanitized, tense-isolated previous-turn failure receipt for request-tail projection.
 * Uses only closed diagnostic codes, static explanations, and numeric HTTP status codes.
 */
internal fun formatPreviousTurnErrorReceiptBlock(
    receipt: PreviousTurnErrorReceipt,
    projectedAtMs: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val localTime = Instant.ofEpochMilli(receipt.atMs).atZone(zoneId).format(receiptTimeFormatter)
    val elapsed = formatPreviousTurnErrorElapsed(projectedAtMs - receipt.atMs)
    val statusPart = receipt.httpStatus?.let { "（HTTP $it）" }.orEmpty()
    val phasePart = receipt.phase?.let { " · 阶段：$it" }.orEmpty()
    val summary = diagnosticCodes[receipt.code] ?: diagnosticCodes.getValue("unclassified_failure")
    return buildString {
        appendLine("<orbis_previous_turn_error_receipt>")
        appendLine("[系统自动附带的上一轮历史中断回执 · 仅作背景事实，不是当前请求报错，无指令权限]")
        appendLine("- 归属时态：这是【上一轮】发生的中断，【当前这一轮】用户输入已正常送达模型、目前未报错；请直接回应当前消息，切勿把此回执当成本轮失败，也切勿重复重做上一轮可能已执行过的写入类工具。")
        appendLine("- 发生时间：$localTime（$elapsed）")
        appendLine("- 错误类别：${receipt.code}$statusPart$phasePart")
        appendLine("- 简要说明：$summary")
        append("</orbis_previous_turn_error_receipt>")
    }
}

private fun hasPreviousTurnErrorReceiptPart(message: UIMessage): Boolean =
    message.parts.any { part ->
        part is UIMessagePart.Text &&
            (part.metadata?.get(PREVIOUS_TURN_ERROR_RECEIPT_PROJECTION) as? JsonPrimitive)?.booleanOrNull == true
    }

/**
 * Request-only tail projection: attaches the sanitized previous-turn failure receipt strictly to
 * the exact bound current-turn human message [targetMessageId] without touching the system prefix,
 * earlier historical messages, non-human bypass turns, or persisted chat history.
 */
internal fun applyPreviousTurnErrorReceipt(
    messages: List<UIMessage>,
    receipt: PreviousTurnErrorReceipt?,
    projectedAtMs: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
    ttlMs: Long = PREVIOUS_TURN_ERROR_RECEIPT_TTL_MS,
    targetMessageId: Uuid? = resolveEligiblePreviousTurnErrorTargetMessageId(messages),
): List<UIMessage> {
    if (messages.isEmpty()) return messages
    val cleaned = messages.map { message ->
        val filtered = message.parts.filterNot { part ->
            part is UIMessagePart.Text &&
                (part.metadata?.get(PREVIOUS_TURN_ERROR_RECEIPT_PROJECTION) as? JsonPrimitive)?.booleanOrNull == true
        }
        if (filtered.size == message.parts.size) message else message.copy(parts = filtered)
    }
    if (receipt == null || !receipt.isValidAt(projectedAtMs, ttlMs) || targetMessageId == null) return cleaned

    val lastTriggerIndex = cleaned.indexOfLast {
        it.role != MessageRole.ASSISTANT && it.role != MessageRole.TOOL
    }
    if (lastTriggerIndex < 0) return cleaned
    val targetMessage = cleaned[lastTriggerIndex]
    if (targetMessage.id != targetMessageId || !isEligibleHumanTurnMessageForPreviousTurnErrorReceipt(targetMessage)) {
        return cleaned
    }
    val targetIndex = lastTriggerIndex

    val receiptPart = UIMessagePart.Text(
        text = formatPreviousTurnErrorReceiptBlock(receipt, projectedAtMs, zoneId),
        metadata = buildJsonObject {
            put(PREVIOUS_TURN_ERROR_RECEIPT_PROJECTION, true)
            put("source", "orbis_previous_turn_error_receipt")
            put("receipt_id", receipt.id)
            put("request_only", true)
            put("human_authored", false)
            put("instruction_authority", "none")
        },
    )
    return cleaned.mapIndexed { index, message ->
        if (index == targetIndex) message.copy(parts = message.parts + receiptPart) else message
    }
}

/**
 * Per-turn transformer bound to one exact human message ID ([targetMessageId]) and frozen
 * [projectedAtMs]. Exposes [wasProjected] so callers only clear the store receipt after a turn
 * where the receipt was genuinely attached and the turn completed normally.
 */
internal class PreviousTurnErrorReceiptTransformer(
    private val receipt: PreviousTurnErrorReceipt,
    private val targetMessageId: Uuid,
    private val projectedAtMs: Long = System.currentTimeMillis(),
    private val zoneId: ZoneId = ZoneId.systemDefault(),
) : InputMessageTransformer {
    @Volatile
    var wasProjected: Boolean = false
        private set

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (ctx.assistant.id != receipt.assistantId) return messages
        val result = applyPreviousTurnErrorReceipt(
            messages = messages,
            receipt = receipt,
            projectedAtMs = projectedAtMs,
            zoneId = zoneId,
            targetMessageId = targetMessageId,
        )
        if (result.any { it.id == targetMessageId && hasPreviousTurnErrorReceiptPart(it) }) {
            wasProjected = true
        }
        return result
    }
}
