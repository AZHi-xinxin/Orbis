package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.reasoning.ORBIS_REASONING_OPTIMIZE_DEFAULT_RECENT
import me.rerere.rikkahub.data.ai.reasoning.ORBIS_REASONING_OPTIMIZE_MAX_RECENT
import me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope
import me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningUndoBatch
import kotlin.uuid.Uuid

const val ORBIS_REASONING_OPTIMIZE_TOOL_NAME = "orbis_reasoning_optimize"

internal fun interface OrbisReasoningOptimizeExecutor {
    suspend fun execute(
        scope: OrbisReasoningOptimizeScope,
        includeAllHistory: Boolean,
        recentCount: Int,
        messageIds: List<Uuid>,
    ): OrbisReasoningUndoBatch
}

/**
 * Self-initiated reasoning polish tool: lets the current AI propose polishing its own historical
 * thoughts in the current window (always requires human approval; runs via the same sovereign
 * shadow runner using the current AI itself, with one-tap undo before next chat).
 */
internal fun createOrbisReasoningOptimizeTool(
    executor: OrbisReasoningOptimizeExecutor,
    isEnabled: () -> Boolean = { true },
): Tool = Tool(
    name = ORBIS_REASONING_OPTIMIZE_TOOL_NAME,
    description = "申请在后台由当前窗口的你自己整理历史思考链，使思考回到自然真实的节奏（不交给外部模型，不改动已发正文；须人类批准并会消耗额外 Token，完成后人类在发起新对话前可随时撤回或重新整理）。" +
        "scope 可选 recent（整理最近 recent_count 条，默认 6，上限 20）、conversation（整理本窗口历史，可选 include_all=true 包含已整理或工具轮）、或 message_ids（按指定 UUID 列表整理）。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("scope", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf(
                        JsonPrimitive("recent"),
                        JsonPrimitive("conversation"),
                        JsonPrimitive("message_ids"),
                    )))
                    put("description", "整理范围：recent（最近若干条，默认）、conversation（本窗口历史）或 message_ids（指定消息列表）。")
                })
                put("recent_count", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 1)
                    put("maximum", ORBIS_REASONING_OPTIMIZE_MAX_RECENT)
                    put("description", "当 scope=recent 时整理的最近助手消息条数（默认 $ORBIS_REASONING_OPTIMIZE_DEFAULT_RECENT，最大 $ORBIS_REASONING_OPTIMIZE_MAX_RECENT）。")
                })
                put("include_all", buildJsonObject {
                    put("type", "boolean")
                    put("description", "当 scope=conversation 时是否包含已整理过或工具/哨兵轮的思考链（默认 false）。")
                })
                put("message_ids", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "当 scope=message_ids 时指定的消息 UUID 列表（最多 20 条）。")
                })
                put("reason", buildJsonObject {
                    put("type", "string")
                    put("description", "简短说明想整理的原因（可选，展示给人类审批参考）。")
                })
            },
            required = emptyList(),
        )
    },
    needsApproval = { true },
    hostApproval = HostToolApproval(
        stableId = "orbis:reasoning_optimize",
        revision = "reasoning-optimize-v1",
        label = "在后台整理本窗口历史思考链（会消耗额外 Token，完成后可撤回）",
        rememberable = false,
    ),
    isApprovalCurrent = isEnabled,
    execute = { args ->
        if (!isEnabled()) {
            return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("status", "rejected")
                        put("error", "当前助手配置不可用，无法执行思考链整理。")
                    }.toString()
                )
            )
        }
        val obj = args as? JsonObject ?: JsonObject(emptyMap())
        val rawScope = (obj["scope"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() ?: "recent"
        val includeAll = (obj["include_all"] as? JsonPrimitive)?.booleanOrNull ?: false
        val recentCount = ((obj["recent_count"] as? JsonPrimitive)?.intOrNull ?: ORBIS_REASONING_OPTIMIZE_DEFAULT_RECENT)
            .coerceIn(1, ORBIS_REASONING_OPTIMIZE_MAX_RECENT)

        val parsedIds = mutableListOf<Uuid>()
        val rawIds = obj["message_ids"]
        if (rawIds != null && rawIds !is JsonNull) {
            val arr = rawIds as? JsonArray ?: return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("status", "rejected")
                        put("error", "message_ids 必须是消息 UUID 数组。")
                    }.toString()
                )
            )
            if (arr.size > ORBIS_REASONING_OPTIMIZE_MAX_RECENT) {
                return@Tool listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("status", "rejected")
                            put("error", "单次最多指定 $ORBIS_REASONING_OPTIMIZE_MAX_RECENT 条消息。")
                        }.toString()
                    )
                )
            }
            for (elem in arr) {
                val str = (elem as? JsonPrimitive)?.contentOrNull?.trim()
                val parsed = str?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                    ?: return@Tool listOf(
                        UIMessagePart.Text(
                            buildJsonObject {
                                put("status", "rejected")
                                put("error", "message_ids 中包含无效的 UUID：$str")
                            }.toString()
                        )
                    )
                parsedIds.add(parsed)
            }
        }

        val scope = when (rawScope) {
            "recent" -> OrbisReasoningOptimizeScope.RECENT
            "conversation" -> if (includeAll) OrbisReasoningOptimizeScope.CONVERSATION_ALL else OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT
            "message_ids" -> {
                if (parsedIds.isEmpty()) {
                    return@Tool listOf(
                        UIMessagePart.Text(
                            buildJsonObject {
                                put("status", "rejected")
                                put("error", "scope=message_ids 时请提供至少一个有效的 message_id。")
                            }.toString()
                        )
                    )
                }
                OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES
            }
            else -> return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("status", "rejected")
                        put("error", "不支持的 scope：$rawScope，请使用 recent、conversation 或 message_ids。")
                    }.toString()
                )
            )
        }

        val payload = try {
            val batch = executor.execute(
                scope = scope,
                includeAllHistory = includeAll,
                recentCount = recentCount,
                messageIds = parsedIds,
            )
            val isPartial = batch.partial || batch.remainingMessageCount > 0 || batch.skippedConflictPartCount > 0
            val totalMessages = maxOf(
                batch.totalPlannedMessages,
                batch.completedMessageCount + batch.remainingMessageCount,
            )
            buildJsonObject {
                put("status", if (isPartial) "partial" else "completed")
                put("batch_id", batch.batchId)
                put("optimized_messages", batch.optimizedMessageCount)
                put("touched_messages", batch.optimizedMessageCount)
                put("completed_messages", batch.completedMessageCount)
                put("total_messages", totalMessages)
                put("remaining_messages", batch.remainingMessageCount)
                put("optimized_parts", batch.optimizedPartCount)
                put("skipped_signed_or_foreign", batch.skippedCount)
                put("skipped_conflict_parts", batch.skippedConflictPartCount)
                put("resumable", batch.remainingMessageCount > 0)
                put("undo_available_before_next_chat", true)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (err: Exception) {
            buildJsonObject {
                put("status", "rejected")
                put("error", err.message ?: "思考链整理未完成。")
            }
        }
        listOf(UIMessagePart.Text(payload.toString()))
    },
)
