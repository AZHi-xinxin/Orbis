package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.openai.DeepSeekReasoningFilterConfig
import me.rerere.ai.provider.providers.openai.HistoricalAssistantEvaluation
import me.rerere.ai.provider.providers.openai.HistoricalReasoningScrubReport
import me.rerere.ai.provider.providers.openai.evaluateOpenAIRequestGateForPreview
import me.rerere.ai.provider.providers.openai.projectCompactionAndEvaluateDeepSeekHistoryReasoning
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal data class DeepSeekFilterEligibilityStatus(
    val eligible: Boolean,
    val nativeCompactionEnabled: Boolean,
    val summary: String,
    val ineligibleReason: String? = null,
)

internal data class DeepSeekReasoningPreviewResult(
    val displayedEntries: List<HistoricalAssistantEvaluation>,
    val totalHistoricalAssistantCount: Int,
    val totalScrubbedCount: Int,
    val protectedCompactionCount: Int,
    val manualExcludedCount: Int,
    val currentTurnProtectedCount: Int,
    val simulatedNextUserTurn: Boolean,
    val conditionalSimulationOnly: Boolean,
    val fullReport: HistoricalReasoningScrubReport,
)

/**
 * Resolves whether the assistant's current bound model/provider configuration (including merged
 * assistant-level and model-level `customBodies`) would trigger the DeepSeek tool-history
 * reasoning filter and native compaction pairs, sharing the exact gate used by `ChatCompletionsAPI`.
 */
internal fun checkAssistantDeepSeekFilterEligibility(
    assistant: Assistant,
    settings: Settings,
    assumeToolsAttached: Boolean = true,
): DeepSeekFilterEligibilityStatus {
    val targetModelId = assistant.chatModelId ?: settings.chatModelId
    var matchedProvider: ProviderSetting? = null
    var matchedModel: Model? = null
    for (provider in settings.providers) {
        val model = provider.models.firstOrNull { it.id == targetModelId }
        if (model != null) {
            matchedProvider = provider
            matchedModel = model
            break
        }
    }
    if (matchedProvider == null || matchedModel == null) {
        val reason = "未找到当前绑定的模型配置"
        return DeepSeekFilterEligibilityStatus(
            eligible = false,
            nativeCompactionEnabled = false,
            ineligibleReason = reason,
            summary = "当前配置实际发包不会触发此筛选（$reason）；以下仅作条件性模拟。",
        )
    }
    val displayName = matchedModel.displayName.ifBlank { matchedModel.modelId }
    val openAiProvider = matchedProvider as? ProviderSetting.OpenAI
        ?: return DeepSeekFilterEligibilityStatus(
            eligible = false,
            nativeCompactionEnabled = false,
            ineligibleReason = "当前模型（$displayName）不属于 OpenAI 兼容接口",
            summary = "当前配置实际发包不会触发此筛选（当前模型 $displayName 不属于 OpenAI 兼容接口）；以下仅作条件性模拟。",
        )
    if (openAiProvider.useResponseApi) {
        val reason = "当前供应商使用 Responses 接口"
        return DeepSeekFilterEligibilityStatus(
            eligible = false,
            nativeCompactionEnabled = false,
            ineligibleReason = reason,
            summary = "当前配置实际发包不会触发此筛选（$reason）；以下仅作条件性模拟。",
        )
    }
    val host = "${openAiProvider.baseUrl}${openAiProvider.chatCompletionsPath}".toHttpUrlOrNull()?.host.orEmpty()
    // Exact same merge order as GenerationLoop.kt: assistant customBodies followed by model customBodies.
    val mergedCustomBodies = buildList {
        addAll(assistant.customBodies)
        addAll(matchedModel.customBodies)
    }
    val gate = evaluateOpenAIRequestGateForPreview(
        host = host,
        model = matchedModel,
        reasoningLevel = assistant.reasoningLevel,
        includeHistoryReasoning = openAiProvider.includeHistoryReasoning,
        mergedCustomBodies = mergedCustomBodies,
        assumeToolsAttached = assumeToolsAttached,
    )
    if (!gate.filterEligible) {
        val reason = gate.ineligibleReason ?: "不满足 DeepSeek 带工具请求条件"
        return DeepSeekFilterEligibilityStatus(
            eligible = false,
            nativeCompactionEnabled = gate.nativeCompactionEnabled,
            ineligibleReason = reason,
            summary = "当前配置实际发包不会触发此筛选（$reason）；以下仅作满足 DeepSeek 带工具条件时的条件性模拟。",
        )
    }
    return DeepSeekFilterEligibilityStatus(
        eligible = true,
        nativeCompactionEnabled = gate.nativeCompactionEnabled,
        ineligibleReason = null,
        summary = "当前模型（${gate.effectiveModel}）在带工具请求时将按此规则实际生效。",
    )
}

/**
 * Full-branch aligned preview pipeline:
 * Runs [GenerationContextSelection] (preserving `USER` turn boundaries, compaction summary at start,
 * and `contextMessageLimit`), then projects authored compaction pairs with the exact final
 * `nativeCompaction` gate from [checkAssistantDeepSeekFilterEligibility], then evaluates the ENTIRE
 * context with [evaluateAndProjectDeepSeekHistoryReasoning]. Only the final UI display list is
 * sliced to the last [displayLimit] historical assistant entries.
 */
internal fun previewDeepSeekHistoryReasoning(
    fullBranch: List<UIMessage>,
    contextMessageLimit: Int,
    config: DeepSeekReasoningFilterConfig,
    reasoningExperimentProjection: Boolean = false,
    nativeCompaction: Boolean = true,
    conditionalSimulationOnly: Boolean = false,
    simulateNextUserTurnIfEndedWithAssistant: Boolean = false,
    displayLimit: Int = 30,
): DeepSeekReasoningPreviewResult {
    val shouldAppendSyntheticUser = simulateNextUserTurnIfEndedWithAssistant &&
        fullBranch.isNotEmpty() &&
        fullBranch.last().role == MessageRole.ASSISTANT &&
        fullBranch.last().getTools().none { !it.isExecuted }
    val effectiveSource = if (shouldAppendSyntheticUser) {
        fullBranch + UIMessage.user("")
    } else {
        fullBranch
    }
    val selected = GenerationContextSelection(
        source = effectiveSource,
        limit = contextMessageLimit,
        reasoningExperimentProjection = reasoningExperimentProjection,
    ).requestMessages()
    val report = projectCompactionAndEvaluateDeepSeekHistoryReasoning(
        messages = selected,
        config = config,
        nativeCompaction = nativeCompaction,
    )
    return DeepSeekReasoningPreviewResult(
        displayedEntries = report.entries.takeLast(displayLimit),
        totalHistoricalAssistantCount = report.entries.size,
        totalScrubbedCount = report.entries.count { it.scrubbed },
        protectedCompactionCount = report.protectedCompactionCount,
        manualExcludedCount = report.manualExcludedCount,
        currentTurnProtectedCount = report.currentTurnProtectedCount,
        simulatedNextUserTurn = shouldAppendSyntheticUser,
        conditionalSimulationOnly = conditionalSimulationOnly,
        fullReport = report,
    )
}
