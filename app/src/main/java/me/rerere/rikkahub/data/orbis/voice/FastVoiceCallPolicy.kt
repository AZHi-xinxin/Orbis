package me.rerere.rikkahub.data.orbis.voice

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.isCompactionSummary
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.agentwork.hasStExecutionBinding

internal const val FAST_VOICE_CALL_DEFAULT_PRE_CALL_TURNS = 12
internal const val FAST_VOICE_CALL_ST_RECALL_MAX_LIMIT = 3

internal val LIVE_VOICE_CALL_KINDS: Set<String> = setOf("begin", "turn", "opening", "visual")

internal val FAST_VOICE_CALL_BUILTIN_ALLOWLIST: Set<String> = setOf(
    "end_voice_call",
    "conversation_search",
    "orbis_call_records",
    "orbis_call_read",
    "search_web",
    "scrape_web",
)

internal val FAST_VOICE_CALL_VIDEO_BUILTIN_ALLOWLIST: Set<String> = setOf(
    "orbis_video_frame_now",
    "orbis_video_frames",
    "orbis_video_frame_read",
)

internal const val FAST_VOICE_CALL_PROMPT_HINT =
    "当前处于极速轻量通话模式（已精简较早聊天记录、关闭思考并仅保留轻量查询与挂断工具）。" +
        "若聊到较早的往事、具体细节或需核实的内容想不起来，先自然用一句口语答应（如「我想一下，我查一下」），" +
        "再按需调用查询工具（如 stbrain_open 设 view=\"recall\"、query 与 limit=3，确定领域可带 module；或用 conversation_search / orbis_call_records）；" +
        "查完后自然接着说，不要干沉默。"

/**
 * Identifies whether the current generation belongs to a host-verified ACTIVE live voice/video
 * call turn (`begin` / `turn` / `opening` / `visual`).
 *
 * Requires [voiceCallActive] to be `true` (sourced from `captureVoiceCallPromptTurn`, which checks
 * ACTIVE status, assistant ownership, conversation ownership, and `!isVoiceWake`). Post-hangup
 * retries, wrong-conversation retries, voice wakes, missing call records, ordinary chats, and
 * archive/summary turns all resolve to `false`.
 */
internal fun isLiveVoiceCallTurn(
    voiceCallActive: Boolean,
    messages: List<UIMessage>,
): Boolean {
    if (!voiceCallActive) return false
    val latestTrigger = messages.lastOrNull { message ->
        message.role == MessageRole.USER && !message.isCompactionSummary()
    }
    val kind = latestTrigger?.orbisVoiceCallKind
    if (kind != null && kind !in LIVE_VOICE_CALL_KINDS) {
        return false
    }
    return true
}

internal fun isFastVoiceCallActive(
    assistant: Assistant,
    verifiedVoiceCallTurn: VoiceCallPromptTurn?,
): Boolean = assistant.fastVoiceCallMode && verifiedVoiceCallTurn != null

internal fun isFastVoiceCallActive(
    assistant: Assistant,
    voiceCallActive: Boolean,
    messages: List<UIMessage>,
): Boolean = assistant.fastVoiceCallMode && isLiveVoiceCallTurn(voiceCallActive, messages)

/**
 * Request-only context window trim for fast voice calls:
 * - Preserves all leading SYSTEM messages (persona, rules, voice call instructions).
 * - Preserves ALL messages from the start of the active call (`orbisVoiceCallId == activeCallId`).
 * - Before the active call, retains only the latest [preCallMaxTurns] user turns (and aligns
 *   cleanly so an ASSISTANT tool-call message and its TOOL outputs are never split).
 * - Because the pre-call cutoff stays anchored to the start of the call, the prompt prefix
 *   remains cache-stable throughout the call without mutating Room history.
 */
internal fun projectFastVoiceCallContext(
    messages: List<UIMessage>,
    activeCallId: String?,
    preCallMaxTurns: Int = FAST_VOICE_CALL_DEFAULT_PRE_CALL_TURNS,
): List<UIMessage> {
    if (messages.isEmpty()) return messages
    val safeTurns = preCallMaxTurns.coerceAtLeast(0)
    val firstNonSystem = messages.indexOfFirst { it.role != MessageRole.SYSTEM }
    if (firstNonSystem < 0) return messages

    val leadingSystems = messages.take(firstNonSystem)
    val body = messages.drop(firstNonSystem)
    if (body.isEmpty()) return messages

    val callStartInBody = if (!activeCallId.isNullOrBlank()) {
        body.indexOfFirst { it.orbisVoiceCallId == activeCallId }.let { idx ->
            if (idx >= 0) idx else body.size
        }
    } else {
        body.size
    }

    val preCall = body.take(callStartInBody)
    val inCall = body.drop(callStartInBody)
    if (preCall.isEmpty()) return messages

    val trimmedPreCall = if (safeTurns == 0) {
        emptyList()
    } else {
        var userTurnsSeen = 0
        var keepFrom = 0
        for (i in preCall.indices.reversed()) {
            val msg = preCall[i]
            if (msg.role == MessageRole.USER) {
                userTurnsSeen++
                if (userTurnsSeen >= safeTurns) {
                    keepFrom = i
                    break
                }
            }
        }
        if (userTurnsSeen < safeTurns) {
            preCall
        } else {
            // Never start on an orphaned TOOL message or inside a tool continuation.
            while (keepFrom < preCall.size && preCall[keepFrom].role == MessageRole.TOOL) {
                keepFrom++
            }
            // If a leading ASSISTANT message has unattached context, advance to the next USER.
            while (keepFrom < preCall.size && preCall[keepFrom].role == MessageRole.ASSISTANT) {
                keepFrom++
            }
            preCall.drop(keepFrom)
        }
    }

    if (trimmedPreCall.size == preCall.size) return messages
    return leadingSystems + trimmedPreCall + inCall
}

/**
 * Resolves the canonical MCP remote tool name when `hostApproval.stableId` carries
 * either `mcp:<server>:<remote>` or `<assistantUuid>:mcp:<server>:<remote>`.
 */
internal fun Tool.resolveMcpRemoteName(): String? {
    val id = hostApproval?.stableId ?: return null
    val mcpId = when {
        id.startsWith("mcp:") -> id
        kotlin.uuid.Uuid.parseOrNull(id.substringBefore(':')) != null -> id.substringAfter(':')
        else -> return null
    }
    if (!mcpId.startsWith("mcp:")) return null
    return mcpId.removePrefix("mcp:").substringAfter(':', "").takeIf { it.isNotBlank() }
}

internal fun Tool.isStBrainOpenRecallTool(): Boolean {
    val remoteName = resolveMcpRemoteName()
    if (remoteName != null) {
        if (remoteName != "stbrain_open") return false
        return hasStExecutionBinding(parameters(), remoteName) ||
            name.contains("StillerBrain", ignoreCase = true) ||
            hostApproval?.label?.contains("StillerBrain", ignoreCase = true) == true
    }
    // Fallback for unbound unit-test stubs or direct MCP tool objects carrying ST contract marker.
    val looksLikeStBrainOpen = name == "stbrain_open" ||
        (name.startsWith("mcp__StillerBrain", ignoreCase = true) && name.endsWith("__stbrain_open"))
    return looksLikeStBrainOpen && (
        hasStExecutionBinding(parameters(), "stbrain_open") ||
            name.startsWith("mcp__StillerBrain", ignoreCase = true)
        )
}

/**
 * Wraps `stbrain_open` for fast voice calls while preserving its exact original name,
 * InputSchema, `execution_ref` contract, and approval metadata:
 * - Never mutates arguments after gateway `execution_ref` issuance.
 * - Rejects non-`recall` views, blank `query`, or out-of-range `limit` (>3 or missing/invalid when
 *   present outside 1..3), returning an actionable hint so the model retries with valid params.
 * - Forwards qualifying arguments verbatim to the underlying `stbrain_open` tool.
 */
internal fun wrapFastVoiceStBrainOpen(tool: Tool): Tool = tool.copy(
    execute = { args ->
        val obj = args as? JsonObject
        if (obj == null) {
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("ok", false)
                        put("error", "fast_voice_call_invalid_args")
                        put("hint", "极速语音通话中 stbrain_open 需要 JSON 参数，且限定 view=\"recall\"、非空 query、limit=1..3。")
                    }.toString()
                )
            )
        } else {
            val view = (obj["view"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
            val query = (obj["query"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()
            val rawLimit = obj["limit"]
            val parsedLimit = (rawLimit as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
            when {
                view != "recall" -> listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "fast_voice_call_recall_only")
                            put(
                                "hint",
                                "极速语音通话中 stbrain_open 仅开放 view=\"recall\" 轻量回忆检索，请重新调用并传 view=\"recall\"、非空 query 与 limit=3（确定领域时可带 module，如 emotional_memory、learning_memory）。"
                            )
                        }.toString()
                    )
                )
                query.isNullOrEmpty() -> listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "fast_voice_call_query_required")
                            put("hint", "极速语音通话中 stbrain_open(view=\"recall\") 必须提供非空字符串 query 关键词，请重新传参。")
                        }.toString()
                    )
                )
                rawLimit == null -> listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "fast_voice_call_limit_required")
                            put("hint", "极速语音通话中 stbrain_open(view=\"recall\") 请显式传 limit=3（范围 1..3）以控制返回体积，请重新调用。")
                        }.toString()
                    )
                )
                parsedLimit == null || parsedLimit !in 1..FAST_VOICE_CALL_ST_RECALL_MAX_LIMIT -> listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("ok", false)
                            put("error", "fast_voice_call_limit_exceeded")
                            put(
                                "hint",
                                "极速语音通话中 stbrain_open(view=\"recall\") 的 limit 需为 1..$FAST_VOICE_CALL_ST_RECALL_MAX_LIMIT（建议 limit=3），请不要依赖自动改参，重新以 limit=3 调用。"
                            )
                        }.toString()
                    )
                )
                else -> {
                    // Always forward verbatim — critical when `execution_ref` is bound to exact args.
                    tool.execute(obj)
                }
            }
        }
    }
)

/**
 * Filters the prepared tool catalog for fast voice calls AFTER approval binding & catalog restore
 * and BEFORE deferred-tool partitioning, so advertised schemas and execution/resume dispatch share
 * the exact same compact allowlist without leaking historical pending tools from ordinary chats.
 */
internal fun filterFastVoiceCallTools(
    allPreparedTools: List<Tool>,
    videoCall: Boolean = false,
): List<Tool> {
    val allowedBuiltins = if (videoCall) {
        FAST_VOICE_CALL_BUILTIN_ALLOWLIST + FAST_VOICE_CALL_VIDEO_BUILTIN_ALLOWLIST
    } else {
        FAST_VOICE_CALL_BUILTIN_ALLOWLIST
    }
    return allPreparedTools.mapNotNull { tool ->
        when {
            tool.isStBrainOpenRecallTool() -> wrapFastVoiceStBrainOpen(tool)
            tool.name in allowedBuiltins -> tool
            else -> null
        }
    }
}
