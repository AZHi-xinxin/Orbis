package me.rerere.rikkahub.data.ai

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CancellationException

internal enum class ToolTimingOutcome {
    COMPLETED, FAILED, CANCELLED, NOT_EXECUTED,
}

/** Process-local mark, deliberately not serializable or reusable by another processing run. */
internal class ToolTimingStart internal constructor(
    internal val owner: Any,
    internal val startedNanos: Long?,
)

/** Confirmed completion tokens divided by the entire successful provider attempt, including wait. */
internal data class ToolResponseRate internal constructor(
    val completionTokens: Long,
    val elapsedNanos: Long,
) {
    val tokensPerSecond: Double get() = completionTokens.toDouble() / (elapsedNanos.toDouble() / NANOS_PER_SECOND)
}

/** Facts only. No tool name, request/response content, reassurance or instruction to the model. */
internal data class ToolTimingFacts(
    val outcome: ToolTimingOutcome,
    val toolElapsedNanos: Long?,
    val generationElapsedNanos: Long?,
    /** Phone wall clock sampled when finishTool creates this receipt, not an inferred tool-start time. */
    val phoneTime: String?,
    val previousResponseRate: ToolResponseRate?,
) {
    fun format(): String = buildString {
        append(when (outcome) {
            ToolTimingOutcome.COMPLETED -> "调用已返回"
            ToolTimingOutcome.FAILED -> "调用异常"
            ToolTimingOutcome.CANCELLED -> "工具已取消"
            ToolTimingOutcome.NOT_EXECUTED -> "工具未执行"
        })
        if (outcome != ToolTimingOutcome.NOT_EXECUTED) {
            append("；工具用时")
            append(toolElapsedNanos?.let(::seconds) ?: "不可确认")
        }
        append("；本次处理已过")
        append(generationElapsedNanos?.let(::seconds) ?: "不可确认")
        append("；回执时间：")
        append(phoneTime ?: "不可确认")
        previousResponseRate?.let { rate ->
            append("；上一响应平均")
            append(String.format(Locale.ROOT, "%.2f", rate.tokensPerSecond))
            append(" token/s（含等待）")
        }
    }
}

/**
 * One live processing run. The host must inject a monotonic clock (Android production uses
 * elapsedRealtimeNanos, including sleep). Approval resume constructs a new run; this class
 * never pretends to reconstruct elapsed time across a process stop or an earlier approval.
 */
internal class ToolTiming(
    private val monotonicNanos: () -> Long,
    private val wallClock: () -> Instant = { Instant.now() },
    private val zoneId: () -> ZoneId = { ZoneId.systemDefault() },
) {
    private val owner = Any()
    private val startedNanos = readMonotonic()
    @Volatile private var previousResponseRate: ToolResponseRate? = null

    fun beginTool(): ToolTimingStart = ToolTimingStart(owner, readMonotonic())

    /**
     * Only invoke for a successful provider attempt with independently confirmed completion
     * tokens. A latest successful response with missing/invalid usage clears the older rate.
     * Failed or cancelled attempts must not call this method or be reported as successful.
     */
    fun recordSuccessfulResponse(completionTokens: Long?, elapsedNanos: Long) {
        previousResponseRate = if (completionTokens != null && completionTokens > 0 &&
            elapsedNanos in MIN_RATE_ELAPSED_NANOS..MAX_RATE_ELAPSED_NANOS) {
            ToolResponseRate(completionTokens, elapsedNanos)
        } else null
    }

    /** A foreign mark cannot claim a duration in this run; NOT_EXECUTED never claims execution. */
    fun finishTool(start: ToolTimingStart?, outcome: ToolTimingOutcome): ToolTimingFacts {
        val now = readMonotonic()
        return ToolTimingFacts(
            outcome = outcome,
            toolElapsedNanos = if (outcome == ToolTimingOutcome.NOT_EXECUTED || start == null || start.owner !== owner) null
                else elapsed(start.startedNanos, now),
            generationElapsedNanos = elapsed(startedNanos, now),
            phoneTime = readPhoneTime(),
            previousResponseRate = previousResponseRate,
        )
    }

    private fun readMonotonic(): Long? = safeRead(monotonicNanos)

    private fun readPhoneTime(): String? = safeRead {
        PHONE_TIME.format(wallClock().atZone(zoneId()))
    }

    private companion object {
        // Reject impossible/sub-resolution usage samples; duration facts themselves have no 24h cap.
        const val MIN_RATE_ELAPSED_NANOS = 1_000_000L
        const val MAX_RATE_ELAPSED_NANOS = 86_400_000_000_000L
        val PHONE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern(
            "uuuu-MM-dd HH:mm:ss xxx '['VV']'", Locale.ROOT)
    }
}

private const val NANOS_PER_SECOND = 1_000_000_000.0

private fun seconds(nanos: Long): String = String.format(Locale.ROOT, "%.3f 秒", nanos / NANOS_PER_SECOND)

private fun elapsed(start: Long?, end: Long?): Long? {
    if (start == null || end == null || end < start) return null
    return try { Math.subtractExact(end, start) } catch (_: ArithmeticException) { null }
}

/** Metadata failure cannot turn a completed business operation into a fabricated retry. */
private inline fun <T> safeRead(block: () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}
