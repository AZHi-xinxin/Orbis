package me.rerere.rikkahub.data.model

import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.TurnTokenUsage
import java.text.NumberFormat
import java.util.Locale

data class MessageUsageDetail(val label: String, val value: String)

data class MessageUsagePresentation(
    val summary: String,
    val details: List<MessageUsageDetail>,
    val explanations: List<String>,
)

internal fun wakeSourceDisplayLabel(wakeSource: String?): String? = when (wakeSource) {
    "geofence" -> "位置围栏唤醒"
    "sentinel" -> "定时/规则哨兵唤醒"
    "body_drive" -> "身体驱动唤醒"
    "event" -> "后台事件唤醒"
    "voice" -> "语音/视频通话"
    "hidden_decision" -> "后台隐藏判定"
    else -> null
}

/** Presentation only: never changes stored usage, combines calls, estimates price or computes a hit rate. */
fun presentMessageUsage(
    usage: TokenUsage?,
    durationMillis: Long?,
    turnUsage: TurnTokenUsage? = null,
): MessageUsagePresentation? {
    val hasTurnRecord = turnUsage != null && turnUsage.requestCount > 0
    if (usage == null && !hasTurnRecord) return null
    val duration = durationMillis?.takeIf { it > 0 }?.let { millis ->
        if (millis < 100) "不到 0.1 秒" else String.format(Locale.ROOT, "%.1f 秒", millis / 1000.0)
    }
    fun units(value: Int): String = if (value < 0) "记录异常，暂不能确认"
        else "${NumberFormat.getIntegerInstance(Locale.CHINA).format(value)} token"
    val multiStep = turnUsage != null && turnUsage.requestCount > 1
    val missingCount = turnUsage?.missingUsageRequests ?: 0
    val wakeBadge = wakeSourceDisplayLabel(turnUsage?.wakeSource)
    if (usage == null && turnUsage != null) {
        val details = buildList {
            val statusText = if (missingCount > 0) {
                "本轮共 ${turnUsage.requestCount} 次请求，其中 $missingCount 次未返回用量"
            } else {
                "本轮共 ${turnUsage.requestCount} 次请求，末次未返回用量"
            }
            add(MessageUsageDetail("用量状态", statusText))
            if (turnUsage.promptTokens > 0 || turnUsage.completionTokens > 0 || turnUsage.cachedTokens > 0) {
                val cachedPart = when {
                    turnUsage.cachedTokens < 0 -> "记录异常"
                    turnUsage.cachedTokens == 0 && turnUsage.cachedReportedRequests > 0 -> "0 token"
                    turnUsage.cachedTokens == 0 -> "未报告"
                    else -> units(turnUsage.cachedTokens)
                }
                add(
                    MessageUsageDetail(
                        "已记录累计下限",
                        "输入 ${units(turnUsage.promptTokens)} · 缓存复用 $cachedPart · 生成 ${units(turnUsage.completionTokens)}",
                    ),
                )
            }
            add(MessageUsageDetail("记录用时", duration ?: "尚无有效的完成用时记录"))
            wakeBadge?.let { add(MessageUsageDetail("唤醒来源", it)) }
        }
        val summaryParts = buildList {
            add(if (multiStep) "用量未返回（${turnUsage.requestCount}次请求）" else "用量未返回")
            if (wakeBadge != null) add(wakeBadge)
            if (duration != null) add("用时$duration")
        }
        return MessageUsagePresentation(
            summary = summaryParts.joinToString(" · "),
            details = details,
            explanations = emptyList(),
        )
    }
    val stepUsage = requireNotNull(usage)
    val cached = when {
        stepUsage.cachedTokens < 0 -> "记录异常，暂不能确认"
        stepUsage.cachedTokens == 0 && stepUsage.cachedTokensReported -> "0 token（服务明确报告未命中）"
        stepUsage.cachedTokens == 0 -> "尚不能确认（记录值为 0，也可能未提供）"
        else -> units(stepUsage.cachedTokens)
    }
    val details = buildList {
        add(
            MessageUsageDetail(
                if (multiStep) "本次上下文规模（末次请求输入）" else "发送给模型（记录值）",
                units(stepUsage.promptTokens),
            ),
        )
        add(
            MessageUsageDetail(
                if (multiStep) "末次请求生成（记录值）" else "模型生成（记录值）",
                units(stepUsage.completionTokens),
            ),
        )
        add(
            MessageUsageDetail(
                if (multiStep) "末次请求缓存复用（记录值）" else "缓存复用（记录值）",
                cached,
            ),
        )
        add(MessageUsageDetail("记录用时", duration ?: "尚无有效的完成用时记录"))
        wakeBadge?.let { sourceLabel ->
            add(MessageUsageDetail("唤醒来源", sourceLabel))
        }
        if (multiStep && turnUsage != null) {
            val cachedPart = when {
                turnUsage.cachedTokens < 0 -> "记录异常"
                turnUsage.cachedTokens == 0 && turnUsage.cachedReportedRequests > 0 -> "0 token"
                turnUsage.cachedTokens == 0 -> "未报告"
                else -> units(turnUsage.cachedTokens)
            }
            val missingNote = if (missingCount > 0) {
                "（其中 $missingCount 次未返回用量，累计为下限）"
            } else {
                ""
            }
            add(
                MessageUsageDetail(
                    "本轮累计消耗（共 ${turnUsage.requestCount} 次请求）",
                    "输入 ${units(turnUsage.promptTokens)} · 缓存复用 $cachedPart · 生成 ${units(turnUsage.completionTokens)}$missingNote",
                ),
            )
        }
    }
    val summaryParts = buildList {
        add(
            when {
                multiStep && turnUsage != null && missingCount > 0 ->
                    "用量记录（${turnUsage.requestCount}次请求 · ${missingCount}次未返回）"
                multiStep && turnUsage != null ->
                    "用量记录（${turnUsage.requestCount}次请求）"
                else -> "用量记录"
            }
        )
        if (wakeBadge != null) add(wakeBadge)
        if (duration != null) add("用时$duration")
    }
    return MessageUsagePresentation(
        summary = summaryParts.joinToString(" · "),
        details = details,
        explanations = emptyList(),
    )
}
