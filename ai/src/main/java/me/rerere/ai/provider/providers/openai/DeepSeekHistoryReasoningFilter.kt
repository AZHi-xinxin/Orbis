package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.hasCompactionPairMarker
import me.rerere.ai.ui.isAuthoredCompactionThought
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.projectCompactionPairsForProvider
import kotlin.uuid.Uuid

/**
 * Assistant-scoped controllable history reasoning filter for DeepSeek tool requests.
 *
 * Only projects an in-memory copy for the outgoing Chat Completions payload; never mutates
 * locally persisted messages in Room or affects non-DeepSeek / non-tool requests.
 */
@Serializable
enum class DeepSeekReasoningFilterMode {
    /** Disable automatic filtering (per-message manual exclusions still apply and are shown in UI). */
    OFF,
    /** Selectively blank historical reasoning matching enabled checkboxes and/or custom keywords. */
    SELECTIVE,
    /** Blank reasoning on all completed historical turns (still protecting current turn & compaction pairs). */
    CLEAR_ALL,
}

@Serializable
data class DeepSeekReasoningFilterConfig(
    val mode: DeepSeekReasoningFilterMode = DeepSeekReasoningFilterMode.OFF,
    val clearCompletedToolTurns: Boolean = true,
    val clearSentinelAndWakeTurns: Boolean = false,
    val clearThirdPersonUser: Boolean = false,
    val clearDraftingCommands: Boolean = false,
    val clearMetaRoleChecks: Boolean = false,
    val clearFragmentedLines: Boolean = false,
    val customKeywordsRaw: String = "",
    val customKeywordMinHits: Int = 1,
) {
    val effectiveCustomKeywordMinHits: Int
        get() = customKeywordMinHits.coerceIn(1, 2)

    /**
     * One-switch "保持思考链优化" state:
     * keeps tool turns & sentinel/wake turns out of outgoing historical reasoning,
     * and pairs with enhanced natural compaction guidance on the app side.
     * Users may freely customize the 4 extra anti-drift checkboxes without turning off the main switch.
     */
    val isSustainedOptimizationEnabled: Boolean
        get() = mode == DeepSeekReasoningFilterMode.SELECTIVE &&
            clearCompletedToolTurns &&
            clearSentinelAndWakeTurns

    /** True when all 6 recommended DeepSeek anti-drift checkboxes are active together. */
    val isRecommendedPresetApplied: Boolean
        get() = isSustainedOptimizationEnabled &&
            clearThirdPersonUser &&
            clearDraftingCommands &&
            clearMetaRoleChecks &&
            clearFragmentedLines

    fun withSustainedOptimization(enabled: Boolean): DeepSeekReasoningFilterConfig =
        if (enabled) {
            copy(
                mode = DeepSeekReasoningFilterMode.SELECTIVE,
                clearCompletedToolTurns = true,
                clearSentinelAndWakeTurns = true,
                clearThirdPersonUser = true,
                clearDraftingCommands = true,
                clearMetaRoleChecks = true,
                clearFragmentedLines = true,
            )
        } else {
            copy(
                mode = DeepSeekReasoningFilterMode.OFF,
                clearSentinelAndWakeTurns = false,
            )
        }

    fun withRecommendedPreset(): DeepSeekReasoningFilterConfig = withSustainedOptimization(true)
}

/** Persisted per-reasoning-part metadata flag for manual exclusion without altering stored reasoning text. */
const val REASONING_SCRUB_EXCLUDED_KEY = "orbis_reasoning_scrub_excluded"

/**
 * Transient in-memory marker attached ONLY to outgoing wire copies scrubbed by this filter.
 * Ensures a reasoning-only assistant segment (such as a trailing reasoning part after a tool call,
 * or a standalone reasoning-only historical message) still emits
 * `{"role":"assistant","reasoning_content":"","content":""}` instead of being silently dropped.
 * Never persisted to Room and never serialized into wire JSON fields.
 */
internal const val SCRUBBED_EMPTY_REASONING_PLACEHOLDER_KEY = "__orbis_scrubbed_empty_reasoning"

const val MAX_CUSTOM_KEYWORD_RULES = 50
const val MAX_CUSTOM_KEYWORD_LENGTH = 64

data class CustomKeywordRule(
    val raw: String,
    val normalized: String,
    val exactLine: Boolean,
)

data class ParsedCustomKeywords(
    val rules: List<CustomKeywordRule>,
    val ignoredTooShort: List<String>,
    val truncatedCount: Int,
)

data class HistoricalAssistantEvaluation(
    val messageIndex: Int,
    val messageId: Uuid,
    val turnIndex: Int,
    val scrubbed: Boolean,
    val reasons: List<String>,
    val manualExcluded: Boolean,
    val hasToolInTurn: Boolean,
    val reasoningPreview: String,
    val isSentinelOrWakeTurn: Boolean = false,
)

data class HistoricalReasoningScrubReport(
    val projectedMessages: List<UIMessage>,
    val entries: List<HistoricalAssistantEvaluation>,
    val protectedCompactionCount: Int,
    val manualExcludedCount: Int,
    val currentTurnProtectedCount: Int,
)

/**
 * Counts of persisted per-message manual exclusions across all candidate branches vs currently
 * selected branches. `totalMarks` strictly matches what "清除全部手动排除" will clear.
 */
data class ManualReasoningExclusionCounts(
    val totalMarks: Int = 0,
    val activeBranchMarks: Int = 0,
) {
    val inactiveBranchMarks: Int
        get() = (totalMarks - activeBranchMarks).coerceAtLeast(0)

    operator fun plus(other: ManualReasoningExclusionCounts): ManualReasoningExclusionCounts =
        ManualReasoningExclusionCounts(
            totalMarks = totalMarks + other.totalMarks,
            activeBranchMarks = activeBranchMarks + other.activeBranchMarks,
        )
}

fun countManualReasoningExclusionsInNode(
    messages: List<UIMessage>,
    selectIndex: Int,
): ManualReasoningExclusionCounts {
    val total = messages.count { it.hasManualReasoningScrubExclusion() }
    val active = if (messages.getOrNull(selectIndex)?.hasManualReasoningScrubExclusion() == true) 1 else 0
    return ManualReasoningExclusionCounts(totalMarks = total, activeBranchMarks = active)
}

/**
 * Authoritative final-request gate shared by `ChatCompletionsAPI` and UI preview.
 */
data class DeepSeekRequestGateDecision(
    val effectiveModel: String,
    val hasTools: Boolean,
    val toolChoice: String?,
    val callerOwnedMessages: Boolean,
    val filterEligible: Boolean,
    val nativeCompactionEnabled: Boolean,
    val ineligibleReason: String?,
)

fun evaluateDeepSeekRequestGate(
    host: String,
    mergedRequest: JsonObject,
    includeHistoryReasoning: Boolean,
    callerOwnedMessages: Boolean,
): DeepSeekRequestGateDecision {
    val finalModel = (mergedRequest["model"] as? JsonPrimitive)?.content.orEmpty()
    val hasTools = !(mergedRequest["tools"] as? JsonArray).isNullOrEmpty()
    val toolChoice = (mergedRequest["tool_choice"] as? JsonPrimitive)?.contentOrNull
    val thinking = mergedRequest["thinking"]
    val reasoningEffort = mergedRequest["reasoning_effort"]
    val enableThinking = mergedRequest["enable_thinking"]
    val isOpenRouter = host.equals("openrouter.ai", ignoreCase = true)
    val isDeepSeekFamily = host.equals("api.deepseek.com", ignoreCase = true) ||
        me.rerere.ai.util.classifyModelReasoningFamily(finalModel) == me.rerere.ai.util.ModelReasoningFamily.DEEPSEEK
    val isDeepSeekFilterTarget = isDeepSeekFamily
    val isDeepSeekCompactionTarget = isDeepSeekFamily

    val filterEligible = !callerOwnedMessages && isDeepSeekToolHistoryFilterEligible(
        host = host,
        modelId = finalModel,
        includeHistoryReasoning = includeHistoryReasoning,
        hasTools = hasTools,
        toolChoice = toolChoice,
    )
    val nativeCompactionEnabled = !callerOwnedMessages &&
        includeHistoryReasoning &&
        !isOpenRouter &&
        isDeepSeekCompactionTarget &&
        hasTools &&
        toolChoice != "none" &&
        (thinking == null || (thinking as? JsonObject)?.get("type") == JsonPrimitive("enabled")) &&
        reasoningEffort !in listOf(JsonPrimitive("none"), JsonPrimitive("off")) &&
        enableThinking != JsonPrimitive(false)

    val ineligibleReason = when {
        callerOwnedMessages -> "自定义请求体接管了 messages，不会自动改写消息列表"
        !includeHistoryReasoning -> "该供应商未开启「回传历史思考」"
        isOpenRouter -> "OpenRouter 通道不适用此筛选"
        !isDeepSeekFilterTarget -> "最终模型（${finalModel.ifBlank { "未知" }}）不是 DeepSeek"
        !hasTools -> "最终请求未携带可用工具（tools 为空或模型未开启工具能力）"
        toolChoice == "none" -> "自定义请求体将 tool_choice 设为 none"
        else -> null
    }
    return DeepSeekRequestGateDecision(
        effectiveModel = finalModel,
        hasTools = hasTools,
        toolChoice = toolChoice,
        callerOwnedMessages = callerOwnedMessages,
        filterEligible = filterEligible,
        nativeCompactionEnabled = nativeCompactionEnabled,
        ineligibleReason = ineligibleReason,
    )
}

/**
 * Builds the merged effective OpenAI Chat Completions control fields (matching `ChatCompletionsAPI`)
 * for preview gating without executing any network call or tool schema validation.
 */
fun evaluateOpenAIRequestGateForPreview(
    host: String,
    model: Model,
    reasoningLevel: ReasoningLevel,
    includeHistoryReasoning: Boolean,
    mergedCustomBodies: List<CustomBody>,
    assumeToolsAttached: Boolean = true,
): DeepSeekRequestGateDecision {
    val base = buildJsonObject {
        put("model", model.modelId)
        if (model.abilities.contains(ModelAbility.REASONING)) {
            when (host) {
                "openrouter.ai" -> put("reasoning", buildJsonObject {
                    when (reasoningLevel) {
                        ReasoningLevel.OFF -> put("effort", "none")
                        ReasoningLevel.AUTO -> put("enabled", true)
                        else -> put("effort", reasoningLevel.effort)
                    }
                })
                "dashscope.aliyuncs.com", "aiping.cn" -> put("enable_thinking", reasoningLevel.isEnabled)
                "ark.cn-beijing.volces.com", "open.bigmodel.cn", "api.xiaomimimo.com",
                "token-plan-cn.xiaomimimo.com", "api.moonshot.cn" -> put("thinking", buildJsonObject {
                    put("type", if (!reasoningLevel.isEnabled) "disabled" else "enabled")
                })
                "api.deepseek.com" -> {
                    put("thinking", buildJsonObject {
                        put("type", if (!reasoningLevel.isEnabled) "disabled" else "enabled")
                    })
                    if (reasoningLevel.isEnabled && reasoningLevel != ReasoningLevel.AUTO) {
                        val effort = when (reasoningLevel) {
                            ReasoningLevel.MEDIUM, ReasoningLevel.HIGH -> "high"
                            ReasoningLevel.MAX -> "max"
                            else -> reasoningLevel.effort
                        }
                        put("reasoning_effort", effort)
                    }
                }
                "api.mistral.ai", "chat.intern-ai.org.cn", "api.siliconflow.cn" -> Unit
                else -> {
                    if (reasoningLevel != ReasoningLevel.AUTO) {
                        val family = me.rerere.ai.util.classifyModelReasoningFamily(model.modelId)
                        val effort = if (
                            reasoningLevel == ReasoningLevel.MAX && (
                                host.equals("api.openai.com", ignoreCase = true) ||
                                    family == me.rerere.ai.util.ModelReasoningFamily.OPENAI_GPT ||
                                    family == me.rerere.ai.util.ModelReasoningFamily.GEMINI
                                )
                        ) {
                            "xhigh"
                        } else {
                            reasoningLevel.effort
                        }
                        put("reasoning_effort", effort)
                    }
                }
            }
        }
        if (assumeToolsAttached && model.abilities.contains(ModelAbility.TOOL)) {
            put("tools", buildJsonArray {
                add(buildJsonObject { put("type", "function") })
            })
        }
    }.mergeCustomBody(mergedCustomBodies)
    return evaluateDeepSeekRequestGate(
        host = host,
        mergedRequest = base,
        includeHistoryReasoning = includeHistoryReasoning,
        callerOwnedMessages = mergedCustomBodies.any { it.key == "messages" },
    )
}

private val THIRD_PERSON_USER_REGEX = Regex(
    "(?:用户(?:说|问|发|只发|要|想|在|表达|提到|质疑|确认|询问|给|要求|希望|正在|指出)|\\bthe user\\b)",
    RegexOption.IGNORE_CASE,
)

private val DRAFTING_CANDIDATE_REGEX = Regex("(?:候选|方案)\\s*[123一二三]")

private val DRAFTING_COMMAND_EXACT_LINES = setOf(
    "发",
    "发送",
    "输出",
    "开始",
    "好发",
    "做发",
    "可以发",
    "可以开始",
    "好两句",
    "好三句",
    "好一句",
    "简短发",
)

// Deliberately excludes "按我的风格" to avoid false positives in natural contexts.
private val META_ROLE_CHECK_PHRASES = listOf(
    "作为ai",
    "作为人工智能",
    "按我的人设",
    "符合人设",
    "不写括号动作",
    "不加括号动作",
    "避免过度暧昧",
    "设定适当边界",
)

private val FULLWIDTH_CHAR_MAP = mapOf(
    '：' to ':',
    '，' to ',',
    '。' to '.',
    '！' to '!',
    '？' to '?',
    '；' to ';',
    '（' to '(',
    '）' to ')',
    '【' to '[',
    '】' to ']',
    '“' to '"',
    '”' to '"',
    '‘' to '\'',
    '’' to '\'',
    '＝' to '=',
    '　' to ' ',
)

private val WHITESPACE_AND_PUNCT_REGEX = Regex("[\\s\\p{P}\\p{S}]+")
private val MULTI_SPACE_REGEX = Regex("[ \\t]+")

internal fun normalizeKeywordText(text: String): String {
    if (text.isEmpty()) return ""
    val sb = StringBuilder(text.length)
    for (ch in text) {
        val mapped = FULLWIDTH_CHAR_MAP[ch] ?: when (ch) {
            in '\uFF01'..'\uFF5E' -> (ch.code - 0xFEE0).toChar()
            else -> ch
        }
        sb.append(mapped.lowercaseChar())
    }
    return MULTI_SPACE_REGEX.replace(sb.toString(), " ").trim()
}

internal fun normalizeExactLine(line: String): String =
    WHITESPACE_AND_PUNCT_REGEX.replace(normalizeKeywordText(line), "")

fun parseCustomKeywords(raw: String): ParsedCustomKeywords {
    if (raw.isBlank()) return ParsedCustomKeywords(emptyList(), emptyList(), 0)
    val rules = mutableListOf<CustomKeywordRule>()
    val seenKeys = mutableSetOf<Pair<Boolean, String>>()
    val ignoredTooShort = mutableListOf<String>()
    val seenIgnored = mutableSetOf<String>()
    var truncatedCount = 0

    for (rawLine in raw.lineSequence()) {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) continue
        val isExact = trimmed.startsWith("=") || trimmed.startsWith("＝")
        if (isExact) {
            val body = trimmed.drop(1).trim().take(MAX_CUSTOM_KEYWORD_LENGTH)
            val normalized = normalizeExactLine(body)
            if (normalized.isEmpty()) continue
            val key = true to normalized
            if (!seenKeys.add(key)) continue
            if (rules.size >= MAX_CUSTOM_KEYWORD_RULES) {
                truncatedCount++
            } else {
                rules.add(CustomKeywordRule(raw = "=$body", normalized = normalized, exactLine = true))
            }
        } else {
            val clamped = trimmed.take(MAX_CUSTOM_KEYWORD_LENGTH)
            val normalized = normalizeKeywordText(clamped)
            val effectiveChars = normalized.replace(" ", "")
            if (effectiveChars.length < 2) {
                if (effectiveChars.isNotEmpty() && seenIgnored.add(clamped)) {
                    ignoredTooShort.add(clamped)
                }
                continue
            }
            val key = false to normalized
            if (!seenKeys.add(key)) continue
            if (rules.size >= MAX_CUSTOM_KEYWORD_RULES) {
                truncatedCount++
            } else {
                rules.add(CustomKeywordRule(raw = clamped, normalized = normalized, exactLine = false))
            }
        }
    }

    return ParsedCustomKeywords(
        rules = rules,
        ignoredTooShort = ignoredTooShort,
        truncatedCount = truncatedCount,
    )
}

fun UIMessagePart.Reasoning.isManuallyExcludedFromHistoryReasoning(): Boolean =
    metadata?.get(REASONING_SCRUB_EXCLUDED_KEY) == JsonPrimitive(true)

internal fun UIMessagePart.Reasoning.isScrubbedEmptyReasoningPlaceholder(): Boolean =
    metadata?.get(SCRUBBED_EMPTY_REASONING_PLACEHOLDER_KEY) == JsonPrimitive(true)

fun UIMessage.hasManualReasoningScrubExclusion(): Boolean =
    role == MessageRole.ASSISTANT && !hasCompactionPairMarker() && parts.any {
        it is UIMessagePart.Reasoning && !it.isAuthoredCompactionThought() && it.isManuallyExcludedFromHistoryReasoning()
    }

fun UIMessage.canToggleManualReasoningScrub(): Boolean =
    role == MessageRole.ASSISTANT && !hasCompactionPairMarker() && parts.any {
        it is UIMessagePart.Reasoning &&
            !it.isAuthoredCompactionThought() &&
            (it.reasoning.isNotBlank() || it.isManuallyExcludedFromHistoryReasoning())
    }

/**
 * Returns an updated copy of this message with [REASONING_SCRUB_EXCLUDED_KEY] toggled on all
 * non-compaction [UIMessagePart.Reasoning] parts. Stored reasoning text is never modified.
 */
fun UIMessage.withManualReasoningScrubExcluded(excluded: Boolean): UIMessage {
    if (role != MessageRole.ASSISTANT || hasCompactionPairMarker()) return this
    var changed = false
    val nextParts = parts.map { part ->
        if (part is UIMessagePart.Reasoning && !part.isAuthoredCompactionThought()) {
            val currentExcluded = part.isManuallyExcludedFromHistoryReasoning()
            if (currentExcluded == excluded) {
                part
            } else {
                changed = true
                val nextMap = LinkedHashMap(part.metadata.orEmpty())
                if (excluded) {
                    nextMap[REASONING_SCRUB_EXCLUDED_KEY] = JsonPrimitive(true)
                } else {
                    nextMap.remove(REASONING_SCRUB_EXCLUDED_KEY)
                }
                part.copy(metadata = nextMap.takeIf { it.isNotEmpty() }?.let(::JsonObject))
            }
        } else {
            part
        }
    }
    return if (changed) copy(parts = nextParts) else this
}

private fun withScrubbedEmptyReasoningPlaceholder(existing: JsonObject?): JsonObject {
    val next = LinkedHashMap(existing.orEmpty())
    next[SCRUBBED_EMPTY_REASONING_PLACEHOLDER_KEY] = JsonPrimitive(true)
    return JsonObject(next)
}

/**
 * Unified eligibility gate shared by both actual request construction and UI preview status hints.
 */
fun isDeepSeekToolHistoryFilterEligible(
    host: String,
    modelId: String,
    includeHistoryReasoning: Boolean,
    hasTools: Boolean,
    toolChoice: String? = null,
): Boolean {
    if (!includeHistoryReasoning) return false
    if (host.equals("openrouter.ai", ignoreCase = true)) return false
    val isDeepSeekTarget = host.equals("api.deepseek.com", ignoreCase = true) ||
        me.rerere.ai.util.classifyModelReasoningFamily(modelId) == me.rerere.ai.util.ModelReasoningFamily.DEEPSEEK
    if (!isDeepSeekTarget) return false
    if (!hasTools) return false
    if (toolChoice == "none") return false
    return true
}

/**
 * Public bridge allowing UI preview in `:app` to apply the exact same compaction pair projection
 * followed by history reasoning evaluation as `ChatCompletionsAPI`.
 */
fun projectCompactionAndEvaluateDeepSeekHistoryReasoning(
    messages: List<UIMessage>,
    config: DeepSeekReasoningFilterConfig,
    nativeCompaction: Boolean = true,
): HistoricalReasoningScrubReport {
    val afterCompaction = if (messages.any { it.hasCompactionPairMarker() }) {
        messages.projectCompactionPairsForProvider(nativeCompaction)
    } else {
        messages
    }
    return evaluateAndProjectDeepSeekHistoryReasoning(afterCompaction, config)
}

/**
 * Single source of truth for both wire projection (`ChatCompletionsAPI`) and UI preview.
 * Must receive the full context sequence (including `USER` turn boundaries and compaction pairs).
 */
fun evaluateAndProjectDeepSeekHistoryReasoning(
    messages: List<UIMessage>,
    config: DeepSeekReasoningFilterConfig,
): HistoricalReasoningScrubReport {
    if (messages.isEmpty()) {
        return HistoricalReasoningScrubReport(
            projectedMessages = messages,
            entries = emptyList(),
            protectedCompactionCount = 0,
            manualExcludedCount = 0,
            currentTurnProtectedCount = 0,
        )
    }

    val lastUserIndex = messages.indexOfLast { it.role == MessageRole.USER }
    if (lastUserIndex <= 0) {
        val compactionCount = messages.count { it.isProtectedCompactionMessage() }
        val currentProtected = if (lastUserIndex == 0) {
            messages.drop(1).count { it.hasNonCompactionReasoning() }
        } else {
            messages.count { it.hasNonCompactionReasoning() }
        }
        return HistoricalReasoningScrubReport(
            projectedMessages = messages,
            entries = emptyList(),
            protectedCompactionCount = compactionCount,
            manualExcludedCount = 0,
            currentTurnProtectedCount = currentProtected,
        )
    }

    // Group historical messages [0, lastUserIndex) into USER-delimited turns.
    val turnIdByIndex = IntArray(lastUserIndex)
    var currentTurn = 0
    for (i in 0 until lastUserIndex) {
        if (messages[i].role == MessageRole.USER) {
            currentTurn++
        }
        turnIdByIndex[i] = currentTurn
    }

    val toolTurns = mutableSetOf<Int>()
    val sentinelOrWakeTurns = mutableSetOf<Int>()
    for (i in 0 until lastUserIndex) {
        val msg = messages[i]
        if (msg.role == MessageRole.ASSISTANT && !msg.hasCompactionPairMarker() && msg.hasToolPart()) {
            toolTurns.add(turnIdByIndex[i])
        }
        if (!msg.hasCompactionPairMarker() && isHistoricalSentinelOrWakeMessage(msg)) {
            sentinelOrWakeTurns.add(turnIdByIndex[i])
        }
    }

    val parsedCustom = if (config.mode == DeepSeekReasoningFilterMode.SELECTIVE) {
        parseCustomKeywords(config.customKeywordsRaw)
    } else {
        ParsedCustomKeywords(emptyList(), emptyList(), 0)
    }

    var protectedCompactionCount = 0
    var manualExcludedCount = 0
    var currentTurnProtectedCount = 0
    val entries = mutableListOf<HistoricalAssistantEvaluation>()
    val projected = ArrayList<UIMessage>(messages.size)

    for (i in messages.indices) {
        val msg = messages[i]

        // Redline #2: Current turn (>= lastUserIndex) is NEVER scrubbed.
        if (i >= lastUserIndex) {
            if (msg.isProtectedCompactionMessage()) {
                protectedCompactionCount++
            } else if (msg.hasNonCompactionReasoning()) {
                currentTurnProtectedCount++
            }
            projected.add(msg)
            continue
        }

        // Redline #3: Authored compaction pairs are NEVER scrubbed.
        if (msg.isProtectedCompactionMessage()) {
            protectedCompactionCount++
            projected.add(msg)
            continue
        }

        if (msg.role != MessageRole.ASSISTANT) {
            projected.add(msg)
            continue
        }

        val nonCompactionReasoning = msg.parts.filterIsInstance<UIMessagePart.Reasoning>()
            .filterNot { it.isAuthoredCompactionThought() }
        val hasNonBlankReasoning = nonCompactionReasoning.any { it.reasoning.isNotBlank() }
        val manualExcluded = nonCompactionReasoning.any { it.isManuallyExcludedFromHistoryReasoning() }

        if (!hasNonBlankReasoning && !manualExcluded) {
            projected.add(msg)
            continue
        }

        val turnId = turnIdByIndex[i]
        val hasToolInTurn = turnId in toolTurns
        val isSentinelTurn = turnId in sentinelOrWakeTurns
        val reasons = mutableListOf<String>()

        if (manualExcluded) {
            manualExcludedCount++
            reasons.add("手动标记排除")
        }

        when (config.mode) {
            DeepSeekReasoningFilterMode.OFF -> Unit
            DeepSeekReasoningFilterMode.CLEAR_ALL -> {
                reasons.add("全部旧轮置空")
            }
            DeepSeekReasoningFilterMode.SELECTIVE -> {
                if (config.clearCompletedToolTurns && hasToolInTurn) {
                    reasons.add("已完成工具轮")
                }
                if (config.clearSentinelAndWakeTurns && isSentinelTurn) {
                    reasons.add("哨兵/唤醒轮")
                }
                if (hasNonBlankReasoning) {
                    val reasoningTexts = nonCompactionReasoning
                        .map { it.reasoning }
                        .filter { it.isNotBlank() }
                    val combinedText = reasoningTexts.joinToString("\n")
                    if (config.clearThirdPersonUser && matchesThirdPersonUser(combinedText)) {
                        reasons.add("第三人称「用户」")
                    }
                    if (config.clearDraftingCommands && matchesDraftingCommands(reasoningTexts)) {
                        reasons.add("拟稿/发送口令")
                    }
                    if (config.clearMetaRoleChecks && matchesMetaRoleChecks(combinedText)) {
                        reasons.add("出戏/条款自检")
                    }
                    if (config.clearFragmentedLines && reasoningTexts.any(::isFragmentedLines)) {
                        reasons.add("碎断句排版")
                    }
                    if (parsedCustom.rules.isNotEmpty()) {
                        val matchedRules = matchCustomKeywordRules(reasoningTexts, parsedCustom.rules)
                        if (matchedRules.size >= config.effectiveCustomKeywordMinHits) {
                            val summary = matchedRules.take(3).joinToString("、") { it.raw } +
                                if (matchedRules.size > 3) "等" else ""
                            reasons.add("自定义词($summary)")
                        }
                    }
                }
            }
        }

        val scrubbed = reasons.isNotEmpty()
        val preview = nonCompactionReasoning
            .asSequence()
            .map { it.reasoning.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.replace(Regex("\\s+"), " ")
            ?.take(36)
            .orEmpty()

        entries.add(
            HistoricalAssistantEvaluation(
                messageIndex = i,
                messageId = msg.id,
                turnIndex = turnId,
                scrubbed = scrubbed,
                reasons = reasons,
                manualExcluded = manualExcluded,
                hasToolInTurn = hasToolInTurn,
                reasoningPreview = preview,
                isSentinelOrWakeTurn = isSentinelTurn,
            )
        )

        if (scrubbed) {
            val nextParts = msg.parts.map { part ->
                if (part is UIMessagePart.Reasoning && !part.isAuthoredCompactionThought()) {
                    part.copy(
                        reasoning = "",
                        metadata = withScrubbedEmptyReasoningPlaceholder(part.metadata),
                    )
                } else {
                    part
                }
            }
            projected.add(msg.copy(parts = nextParts))
        } else {
            projected.add(msg)
        }
    }

    return HistoricalReasoningScrubReport(
        projectedMessages = projected,
        entries = entries,
        protectedCompactionCount = protectedCompactionCount,
        manualExcludedCount = manualExcludedCount,
        currentTurnProtectedCount = currentTurnProtectedCount,
    )
}

private fun UIMessage.isProtectedCompactionMessage(): Boolean =
    hasCompactionPairMarker() || parts.any { it.isAuthoredCompactionThought() }

private fun UIMessage.hasNonCompactionReasoning(): Boolean =
    role == MessageRole.ASSISTANT && !isProtectedCompactionMessage() && parts.any {
        it is UIMessagePart.Reasoning && !it.isAuthoredCompactionThought() && it.reasoning.isNotBlank()
    }

private val NON_HUMAN_WAKE_SOURCES = setOf(
    "sentinel",
    "geofence",
    "body_drive",
    "event",
    "hidden_decision",
)

private val LEGACY_SENTINEL_WAKE_HEADER_REGEX = Regex("^【[^】\\n]{1,32}唤醒】")

/**
 * Shared provenance classifier for sentinel / scheduled / geofence / voice-call-summary / body-drive
 * turns. Matches host metadata first, with a narrow fallback for legacy merged/imported sentinel headers.
 */
fun isHistoricalSentinelOrWakeMessage(message: UIMessage): Boolean {
    if (message.role == MessageRole.USER) {
        if (message.orbisEvent != null || message.orbisVoiceCallId != null || message.orbisVoiceCallKind != null) {
            return true
        }
        val firstNonBlankText = message.parts
            .asSequence()
            .filterIsInstance<UIMessagePart.Text>()
            .map { it.text.trimStart() }
            .firstOrNull { it.isNotEmpty() }
            ?: return false
        if (firstNonBlankText.startsWith("ORBIS_VOICE_CALL_V1 ")) return true
        val firstLine = firstNonBlankText.lineSequence().firstOrNull().orEmpty()
        if (LEGACY_SENTINEL_WAKE_HEADER_REGEX.containsMatchIn(firstLine)) return true
        return false
    }
    if (message.role == MessageRole.ASSISTANT) {
        if (message.orbisBodyDriveReply || message.orbisVoiceCallKind != null) return true
        val wake = message.turnUsage?.wakeSource?.trim()
        if (wake != null && wake in NON_HUMAN_WAKE_SOURCES) return true
    }
    return false
}

private fun UIMessage.hasToolPart(): Boolean = parts.any {
    @Suppress("DEPRECATION")
    it is UIMessagePart.Tool || it is UIMessagePart.ToolCall
}

private fun matchesThirdPersonUser(text: String): Boolean =
    THIRD_PERSON_USER_REGEX.containsMatchIn(text)

private fun matchesDraftingCommands(reasoningTexts: List<String>): Boolean {
    for (text in reasoningTexts) {
        val normalized = normalizeKeywordText(text)
        if (normalized.contains("我给:") || normalized.contains("草稿:")) return true
        if (DRAFTING_CANDIDATE_REGEX.containsMatchIn(text)) return true
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            if (normalizeExactLine(trimmed) in DRAFTING_COMMAND_EXACT_LINES) return true
        }
    }
    return false
}

private fun matchesMetaRoleChecks(text: String): Boolean {
    val compact = text.replace(Regex("\\s+"), "").lowercase()
    return META_ROLE_CHECK_PHRASES.any { compact.contains(it) }
}

private fun isFragmentedLines(text: String): Boolean {
    val nonBlankLines = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toList()
    if (nonBlankLines.size < 6) return false
    val shortCount = nonBlankLines.count { it.length <= 8 }
    return shortCount * 2 >= nonBlankLines.size
}

private fun matchCustomKeywordRules(
    reasoningTexts: List<String>,
    rules: List<CustomKeywordRule>,
): List<CustomKeywordRule> {
    val normalizedFullTexts = reasoningTexts.map(::normalizeKeywordText)
    val exactLines = lazy(LazyThreadSafetyMode.NONE) {
        reasoningTexts.flatMap { text ->
            text.lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .map(::normalizeExactLine)
                .filter { it.isNotEmpty() }
        }.toSet()
    }
    return rules.filter { rule ->
        if (rule.exactLine) {
            rule.normalized in exactLines.value
        } else {
            normalizedFullTexts.any { it.contains(rule.normalized) }
        }
    }
}
