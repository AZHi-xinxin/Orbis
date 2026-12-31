package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.OrbisPreparedContextUsage
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.OrbisConversationPrompt
import java.security.MessageDigest
import kotlin.uuid.Uuid

private val receiptJson = Json { encodeDefaults = true }

/** Display evidence only. Local threshold/retention settings do not alter model input. */
internal fun preparedContextConfiguration(
    assistant: Assistant,
    model: Model?,
    systemPrompt: String?,
    orbisPrompt: OrbisConversationPrompt,
    modeIds: Set<Uuid>,
    lorebookIds: Set<Uuid>,
    workspaceCwd: String?,
): String = digestStrings(listOf(
    assistant.copy(compactionThresholdTokens = 0, retainCompactionOriginals = false,
        preserveCompactionBranch = false).toString(), model.toString(),
    systemPrompt.orEmpty(), orbisPrompt.toString(),
    modeIds.map { it.toString() }.sorted().joinToString(","),
    lorebookIds.map { it.toString() }.sorted().joinToString(","), workspaceCwd.orEmpty(),
))

/** Stream each part to the digest, not a second giant copy of the whole conversation.
 * Deliberately ignore display-only flags, translations, provider usage and this receipt itself.
 * Run only at completed step boundaries and off the main thread in UI, never on streamed tokens.
 */
internal fun preparedContextHistoryDigest(messages: List<UIMessage>): String = digestStrings(sequence {
    messages.forEach { message ->
        yield(message.id.toString())
        yield(message.role.name)
        yield(message.modelId.toString())
        yield(message.usageContextInvalidated.toString())
        yield(message.toolRecordRevision.toString())
        message.parts.forEach { yield(receiptJson.encodeToString(UIMessagePart.serializer(), it)) }
        yield("/message")
    }
}.asIterable())

private fun digestStrings(values: Iterable<String>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    values.forEach { value ->
        val bytes = value.toByteArray(Charsets.UTF_8)
        digest.update(bytes.size.toString().toByteArray(Charsets.US_ASCII))
        digest.update(0.toByte())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun attachPreparedContextUsage(
    messages: List<UIMessage>, tokens: Long, preparedAtMillis: Long,
    epoch: Long, assistantId: Uuid, modelId: Uuid, configuration: String,
): List<UIMessage> {
    require(tokens >= 0)
    val last = messages.lastOrNull() ?: return messages
    if (last.role != MessageRole.ASSISTANT) return messages
    val receipt = OrbisPreparedContextUsage(tokens, preparedAtMillis, epoch,
        assistantId.toString(), modelId.toString(), configuration, preparedContextHistoryDigest(messages))
    return messages.dropLast(1) + last.copy(orbisPreparedContextUsage = receipt)
}

/** Never search older replies or another branch when the latest receipt is absent/stale. */
internal fun validPreparedContextUsage(
    messages: List<UIMessage>, epoch: Long, assistantId: Uuid, modelId: Uuid?, configuration: String,
): OrbisPreparedContextUsage? {
    val last = messages.lastOrNull() ?: return null
    if (last.role != MessageRole.ASSISTANT || last.finishedAt == null) return null
    val receipt = last.orbisPreparedContextUsage ?: return null
    if (receipt.tokens < 0 || receipt.preparedAtMillis <= 0 || receipt.contextEpoch != epoch ||
        receipt.assistantId != assistantId.toString() || receipt.modelId != modelId?.toString() ||
        receipt.configurationDigest != configuration) return null
    return receipt.takeIf { it.historyDigest == preparedContextHistoryDigest(messages) }
}

/**
 * UI display resolution for the chat header ring.
 * Exact receipts stay exact; when only trailing uncompleted items follow the latest valid receipt
 * (e.g. a newly sent human turn, an HTTP 429/error leaving no completed reply, or a silent pat),
 * carry forward that exact verified receipt plus an estimate of the trailing delta marked as approximate.
 * Any edit to earlier history, compaction epoch bump, or model/config change still returns null.
 */
internal data class ResolvedDisplayContextUsage(
    val tokens: Long,
    val preparedAtMillis: Long,
    val approximate: Boolean,
    val trailingTokensAdded: Long = 0L,
)

internal fun resolveDisplayPreparedContextUsage(
    messages: List<UIMessage>,
    epoch: Long,
    assistantId: Uuid,
    modelId: Uuid?,
    configuration: String,
    pruningState: me.rerere.rikkahub.data.ai.contextpruning.ContextPruningState? = null,
): ResolvedDisplayContextUsage? {
    val base = resolveBaseDisplayPreparedContextUsage(messages, epoch, assistantId, modelId, configuration)
        ?: return null
    val activeAfterReceipt = pruningState?.batches
        ?.filter { !it.restored && it.createdAtMs > base.preparedAtMillis }
        .orEmpty()
    if (activeAfterReceipt.isEmpty() || pruningState == null) return base

    val beforeState = pruningState.copy(
        batches = pruningState.batches.filter { !it.restored && it.createdAtMs <= base.preparedAtMillis },
    )
    val beforeProjected = me.rerere.rikkahub.data.ai.contextpruning.projectContextPruningForRequest(messages, beforeState)
    val afterProjected = me.rerere.rikkahub.data.ai.contextpruning.projectContextPruningForRequest(messages, pruningState)
    val beforeBodyTokens = me.rerere.rikkahub.data.ai.compaction.estimateActiveMessageBodies(beforeProjected).tokens
    val afterBodyTokens = me.rerere.rikkahub.data.ai.compaction.estimateActiveMessageBodies(afterProjected).tokens
    val savedTokens = (beforeBodyTokens - afterBodyTokens).coerceAtLeast(0L)
    if (savedTokens <= 0L) return base
    return base.copy(
        tokens = (base.tokens - savedTokens).coerceAtLeast(afterBodyTokens),
        approximate = true,
    )
}

private fun resolveBaseDisplayPreparedContextUsage(
    messages: List<UIMessage>,
    epoch: Long,
    assistantId: Uuid,
    modelId: Uuid?,
    configuration: String,
): ResolvedDisplayContextUsage? {
    validPreparedContextUsage(messages, epoch, assistantId, modelId, configuration)?.let { exact ->
        return ResolvedDisplayContextUsage(
            tokens = exact.tokens,
            preparedAtMillis = exact.preparedAtMillis,
            approximate = false,
            trailingTokensAdded = 0L,
        )
    }
    if (messages.isEmpty()) return null
    var anchorIdx = messages.lastIndex
    while (anchorIdx >= 0) {
        val msg = messages[anchorIdx]
        val isPendingTrailing = msg.orbisPat != null ||
            msg.role == MessageRole.USER ||
            (msg.role == MessageRole.ASSISTANT && msg.finishedAt == null)
        if (!isPendingTrailing) break
        anchorIdx--
    }
    if (anchorIdx < 0 || anchorIdx == messages.lastIndex) return null
    val prefix = messages.subList(0, anchorIdx + 1)
    val anchorReceipt = validPreparedContextUsage(prefix, epoch, assistantId, modelId, configuration)
        ?: return null
    val trailing = messages.subList(anchorIdx + 1, messages.size)
    val added = me.rerere.rikkahub.data.ai.compaction.estimateActiveMessageBodies(trailing).tokens
        .coerceAtLeast(0L)
    return ResolvedDisplayContextUsage(
        tokens = anchorReceipt.tokens + added,
        preparedAtMillis = anchorReceipt.preparedAtMillis,
        approximate = true,
        trailingTokensAdded = added,
    )
}
