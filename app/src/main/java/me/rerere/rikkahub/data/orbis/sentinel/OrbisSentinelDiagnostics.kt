package me.rerere.rikkahub.data.orbis.sentinel

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** Closed call-site vocabulary. These identify the failing operation, not a proven root cause. */
@Serializable
enum class SentinelFailureStage(val location: String, val label: String) {
    TARGET("OrbisSentinels.kt#target", "读取或核对目标"),
    OBSERVE("OrbisSentinels.kt#observation", "观察设备或屏幕"),
    STAGE("OrbisSentinels.kt#stageEventText", "固定待投递文本"),
    BIND("OrbisSentinels.kt#deliver.bindOrbisEvents", "绑定事件来源"),
    ACCEPT("OrbisSentinels.kt#deliver.acceptOrbisEvent", "接收入箱"),
    COMPLETE("OrbisSentinels.kt#completeFire", "写回完成回执"),
    RECEIPT("OrbisSentinels.kt#receipt", "核对既有回执"),
    NOTIFY("OrbisSentinels.kt#notifySentinelAccepted", "通知已接收事件"),
    PROACTIVE("OrbisSentinels.kt#decideBeforeWake", "主动联系预检"),
    SCHEDULER("OrbisSentinels.kt#tick", "评估或预留事件"),
    SERVICE("OrbisSentinelService.kt#scheduler", "启动或运行哨兵服务"),
}

/** No exception text, stack, URL, local path, prompt or credential is persisted here. */
@Serializable
data class OrbisSentinelDiagnostic(val atMs: Long, val stage: SentinelFailureStage, val code: String) {
    fun validate() {
        require(atMs in 1L..253402300799999L && code in sentinelDiagnosticCodes) { "invalid_sentinel_diagnostic" }
    }
}

internal val sentinelDiagnosticCodes = setOf(
    "event_inbox_full", "event_inbox_too_large", "event_inbox_verify_failed", "event_inbox_recovery_required",
    "event_inbox_version_unsupported", "event_source_not_bound", "event_target_invalid", "event_target_changed",
    "event_assistant_missing", "event_id_conflict", "invalid_event_source", "invalid_event_text", "invalid_event_id",
    "sentinel_store_too_large", "sentinel_store_verify_failed", "sentinel_store_disappeared", "sentinel_store_version_unsupported",
    "sentinel_event_not_staged", "sentinel_event_text_conflict", "sentinel_event_blocked",
    "sentinel_event_pending", "sentinel_pending_event_mismatch", "sentinel_pending_receipt_mismatch", "sentinel_target_mismatch", "sentinel_rule_missing",
    "invalid_sentinel_event_text", "invalid_sentinel_completion_time", "screen_observation_not_staged",
    "screenshot_missing", "observation_unavailable", "sentinel_store_incomplete_write", "message_node_storage_limit", "message_node_capacity",
    "legacy_message_node_comparison_limit", "legacy_message_node_changed", "legacy_history_cache_limit",
    "local_io_failed", "local_data_invalid", "database_failed", "database_window_unavailable", "unexpected_exception",
)

internal class SentinelStepFailure(val stage: SentinelFailureStage, cause: Exception) :
    Exception("sentinel_step_failed", cause)

/** Pure instrumentation: cancellation and success keep their exact behavior; never retries. */
internal inline fun <T> sentinelStep(stage: SentinelFailureStage, action: () -> T): T = try {
    action()
} catch (cancel: CancellationException) {
    throw cancel
} catch (error: SentinelStepFailure) {
    throw error
} catch (error: Exception) {
    throw SentinelStepFailure(stage, error)
}

internal fun sentinelFailureDiagnostic(error: Throwable, fallback: SentinelFailureStage,
    atMs: Long = System.currentTimeMillis()): OrbisSentinelDiagnostic {
    val chain = generateSequence(error) { it.cause }.take(8).toList()
    val stage = chain.filterIsInstance<SentinelStepFailure>().firstOrNull()?.stage ?: fallback
    val code = chain.filterIsInstance<me.rerere.rikkahub.data.db.MessageNodeCapacityException>()
        .firstOrNull()?.code?.takeIf { it in sentinelDiagnosticCodes }
        ?: chain.firstNotNullOfOrNull { it.message?.takeIf { message -> message in sentinelDiagnosticCodes } }
        ?: when {
            chain.any { it.javaClass.name == "android.database.sqlite.SQLiteBlobTooBigException" } -> "database_window_unavailable"
            chain.any { it.javaClass.name.startsWith("android.database.sqlite.") } -> "database_failed"
            chain.any { it is SerializationException } -> "local_data_invalid"
            chain.any { it is IOException } -> "local_io_failed"
            else -> "unexpected_exception"
        }
    return OrbisSentinelDiagnostic(atMs, stage, code).also { it.validate() }
}
