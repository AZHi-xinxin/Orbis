package me.rerere.ai.core

import kotlinx.serialization.Serializable

@Serializable
data class TokenUsage(
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val totalTokens: Int = 0,
    // A streaming delta may omit cache usage; an explicitly reported zero is not omission.
    // Recovery journals checksum serialized messages; legacy default bytes must not change.
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val cachedTokensReported: Boolean = cachedTokens > 0,
)

fun TokenUsage?.merge(other: TokenUsage): TokenUsage {
    val promptTokens = if (other.promptTokens > 0) {
        other.promptTokens
    } else {
        this?.promptTokens ?: 0
    }
    val completionTokens = if (other.completionTokens > 0) {
        other.completionTokens
    } else {
        this?.completionTokens ?: 0
    }
    val totalTokens = promptTokens + completionTokens
    // A new input snapshot must never inherit a cache hit from the preceding request.
    // Output-only deltas (notably Claude message_delta) still retain their input snapshot.
    val replacesCache = other.cachedTokensReported || other.cachedTokens > 0 || other.promptTokens > 0
    val cachedTokens = if (replacesCache) {
        other.cachedTokens
    } else {
        this?.cachedTokens ?: 0
    }
    return TokenUsage(
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        totalTokens = totalTokens,
        cachedTokens = cachedTokens,
        cachedTokensReported = if (replacesCache) other.cachedTokensReported else this?.cachedTokensReported ?: false,
    )
}

/**
 * Cumulative per-turn usage across multi-step tool continuations of one assistant reply.
 * Stored separately from [TokenUsage] so [me.rerere.ai.ui.UIMessage.usage] stays an exact
 * last-request context-window snapshot for budget/compaction anchors.
 */
@Serializable
data class TurnTokenUsage(
    val requestCount: Int = 0,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val cachedTokens: Int = 0,
    val cachedReportedRequests: Int = 0,
    val missingUsageRequests: Int = 0,
    val wakeSource: String? = null,
)

fun TurnTokenUsage?.recordStepUsage(
    stepUsage: TokenUsage?,
    wakeSource: String? = null,
): TurnTokenUsage {
    val prev = this
    val resolvedWake = prev?.wakeSource ?: wakeSource
    if (stepUsage == null || (stepUsage.promptTokens <= 0 && stepUsage.completionTokens <= 0 && !stepUsage.cachedTokensReported)) {
        return TurnTokenUsage(
            requestCount = (prev?.requestCount ?: 0) + 1,
            promptTokens = prev?.promptTokens ?: 0,
            completionTokens = prev?.completionTokens ?: 0,
            cachedTokens = prev?.cachedTokens ?: 0,
            cachedReportedRequests = prev?.cachedReportedRequests ?: 0,
            missingUsageRequests = (prev?.missingUsageRequests ?: 0) + 1,
            wakeSource = resolvedWake,
        )
    }
    return TurnTokenUsage(
        requestCount = (prev?.requestCount ?: 0) + 1,
        promptTokens = (prev?.promptTokens ?: 0) + stepUsage.promptTokens.coerceAtLeast(0),
        completionTokens = (prev?.completionTokens ?: 0) + stepUsage.completionTokens.coerceAtLeast(0),
        cachedTokens = (prev?.cachedTokens ?: 0) + stepUsage.cachedTokens.coerceAtLeast(0),
        cachedReportedRequests = (prev?.cachedReportedRequests ?: 0) + if (stepUsage.cachedTokensReported) 1 else 0,
        missingUsageRequests = prev?.missingUsageRequests ?: 0,
        wakeSource = resolvedWake,
    )
}
