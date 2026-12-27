package me.rerere.rikkahub.data.orbis.sentinel

import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.BindException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.FileSystemException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import me.rerere.ai.provider.chatgpt.ChatGptFailureKind
import me.rerere.ai.provider.chatgpt.ChatGptPlanFailure
import me.rerere.ai.util.HttpException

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
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class OrbisSentinelDiagnostic(
    val atMs: Long,
    val stage: SentinelFailureStage,
    val code: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val detailCode: String? = null,
) {
    fun validate() {
        require(
            atMs in 1L..253402300799999L &&
                code in sentinelDiagnosticCodes &&
                (detailCode == null || detailCode in sentinelDiagnosticDetailCodes)
        ) { "invalid_sentinel_diagnostic" }
    }
}

/**
 * Closed Dev419-compatible failure diagnostic codes (exact 41 baseline entries).
 * Must stay strictly limited to failure diagnostics so rolling back to Dev419 never rejects
 * `orbis-sentinel-rules-v1.json`. Normal / non-failure proactive outcomes use
 * [OrbisSentinelDecisionOutcome] in separate optional fields.
 */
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

/**
 * Optional closed sub-classification codes persisted in [OrbisSentinelDiagnostic.detailCode].
 * Omitted when null so Dev419 (`ignoreUnknownKeys = true`) stays 100% rollback-compatible while
 * distinguishing network/HTTP IO failures from local file IO.
 */
internal val sentinelDiagnosticDetailCodes = setOf(
    "network_timeout",
    "network_dns_failed",
    "network_tls_failed",
    "network_connection_failed",
    "network_stream_eof",
    "network_protocol_failed",
    "network_io_failed",
    "http_error",
)

internal fun sentinelDiagnosticDetailLabel(detailCode: String?): String? = when (detailCode) {
    "network_timeout" -> "网络或模型请求超时"
    "network_dns_failed" -> "网络域名解析失败"
    "network_tls_failed" -> "网络 TLS/证书握手失败"
    "network_connection_failed" -> "网络连接失败或中断"
    "network_stream_eof" -> "网络响应流提前中断"
    "network_protocol_failed" -> "网络协议异常"
    "network_io_failed" -> "网络请求读写异常"
    "http_error" -> "远端接口 HTTP 错误"
    else -> null
}

@Serializable
enum class SentinelDecisionOutcomeKind(val label: String) {
    @SerialName("autonomous_pat") AUTONOMOUS_PAT("AI 自主选择轻拍"),
    @SerialName("autonomous_quiet") AUTONOMOUS_QUIET("AI 自主选择保持安静"),
    @SerialName("protection_blocked") PROTECTION_BLOCKED("保护性暂缓（未打断会话）"),
    @SerialName("target_changed") TARGET_CHANGED("目标或上下文变化（未投递）"),
    @SerialName("empty_pat_receipt") EMPTY_PAT_RECEIPT("轻拍未产生有效动作（未写入）"),
}

/**
 * Optional, bounded, content-free outcome metadata for proactive/refusable sentinel decisions.
 * Stored independently from [OrbisSentinelDiagnostic] so Dev419 (`ignoreUnknownKeys = true`) reads
 * newer rules files cleanly and UI displays normal autonomous results separately from failures.
 */
@Serializable
data class OrbisSentinelDecisionOutcome(
    val atMs: Long,
    val kind: SentinelDecisionOutcomeKind,
    val code: String,
) {
    fun validate() {
        require(atMs in 1L..253402300799999L && code in sentinelDecisionOutcomeCodes) {
            "invalid_sentinel_decision_outcome"
        }
    }
}

internal val sentinelDecisionOutcomeCodes = setOf(
    "decision_recovery_in_progress", "decision_storage_uncertain_or_unavailable", "decision_owner_changed",
    "decision_recovery_commit_unconfirmed", "decision_checkpoint_unsettled", "decision_local_recovery_blocked",
    "decision_gateway_scope_conflict", "decision_gateway_unsettled", "decision_gateway_unconfirmed",
    "decision_unknown_tool_hold", "decision_receipt_unconfirmed", "decision_automatic_hold_unconfirmed",
    "decision_mixed_queue_pause_protected", "decision_queue_pause_protected", "decision_memory_queue_paused",
    "decision_fresh_human_only", "decision_fresh_detached_not_idle_proof", "decision_continuation_busy",
    "decision_save_in_progress", "decision_reply_in_progress", "decision_tool_pending",
    "decision_human_input_first", "decision_legacy_wake_pending", "decision_target_invalid",
    "decision_admission_check_failed",
    "proactive_target_conversation_missing", "proactive_session_not_synced",
    "proactive_target_fingerprint_unavailable",
    "proactive_context_changed_during_judgment", "proactive_rule_changed_during_judgment",
    "proactive_timeout_or_cancelled",
    "pre_judgment_conversation_missing", "pre_judgment_fingerprint_unavailable",
    "pre_judgment_chat_busy_or_blocked", "pre_judgment_presence_active", "pre_judgment_rule_inactive",
    "post_judgment_context_changed", "post_judgment_rule_changed",
    "pat_target_deleted", "pat_target_owner_changed", "pat_target_concurrent_edit",
    "pat_empty_receipt_no_write", "proactive_autonomous_quiet", "proactive_autonomous_pat",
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

private val sentinelNetworkStackPrefixes = listOf(
    "okhttp3.",
    "okio.",
    "java.net.",
    "javax.net.",
    "com.android.org.conscrypt.",
    "me.rerere.ai.provider.",
)

private val sentinelLocalFileStackPrefixes = listOf(
    "java.io.File",
    "java.nio.file.",
    "android.util.AtomicFile",
    "me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelRuleStore",
    "me.rerere.rikkahub.data.orbis.sentinel.ProactiveDecisionStore",
    "me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelIngressStore",
    "me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelLocationStore",
    "me.rerere.rikkahub.data.orbis.pat.",
)

private fun isNetworkOriginatedThrowable(error: Throwable): Boolean {
    val className = error.javaClass.name
    if (sentinelNetworkStackPrefixes.any { className.startsWith(it) }) return true
    if (sentinelLocalFileStackPrefixes.any { className.startsWith(it) }) return false
    for (frame in error.stackTrace.take(6)) {
        val frameClass = frame.className
        if (sentinelLocalFileStackPrefixes.any { frameClass.startsWith(it) }) return false
        if (sentinelNetworkStackPrefixes.any { frameClass.startsWith(it) }) return true
    }
    return false
}

/**
 * Classifies trusted network/HTTP/plan failure types (including OkHttp / Java socket IOException
 * subclasses and wrapped ChatGPT Plan failures) so they are never mislabeled as `local_io_failed`
 * and cannot be spoofed by arbitrary exception message text.
 */
internal fun classifySentinelNetworkDetailCode(chain: List<Throwable>): String? {
    chain.filterIsInstance<ChatGptPlanFailure>().firstOrNull()?.let { plan ->
        return when {
            plan.kind == ChatGptFailureKind.NETWORK -> "network_io_failed"
            plan.kind == ChatGptFailureKind.PROTOCOL -> "network_protocol_failed"
            plan.httpStatus != null -> "http_error"
            else -> null
        }
    }
    return when {
        chain.any { it is HttpException } -> "http_error"
        chain.any { it is SocketTimeoutException } -> "network_timeout"
        chain.any { it is UnknownHostException } -> "network_dns_failed"
        chain.any { it is SSLException } -> "network_tls_failed"
        chain.any {
            it is ConnectException ||
                it is NoRouteToHostException ||
                it is BindException ||
                it is PortUnreachableException ||
                it is SocketException
        } -> "network_connection_failed"
        chain.any { it is ProtocolException || it.javaClass.name.startsWith("okhttp3.internal.http2.") } ->
            "network_protocol_failed"
        chain.any { it is InterruptedIOException && isNetworkOriginatedThrowable(it) } -> "network_timeout"
        chain.any { it is EOFException && isNetworkOriginatedThrowable(it) } -> "network_stream_eof"
        chain.any {
            it is IOException &&
                it !is FileNotFoundException &&
                it !is FileSystemException &&
                it !is InterruptedIOException &&
                isNetworkOriginatedThrowable(it)
        } -> "network_io_failed"
        else -> null
    }
}

/**
 * Formats a single sanitized logcat line for sentinel failures.
 * Never includes exception messages, URLs, file paths, prompts, tokens, or stack traces.
 */
internal fun formatSentinelFailureLogLine(
    ruleId: String,
    diagnostic: OrbisSentinelDiagnostic,
    error: Throwable,
): String {
    val safeRuleId = ruleId.trim().take(64)
        .filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }
        .ifEmpty { "unknown" }
    val exceptionChain = generateSequence(error) { it.cause }
        .take(6)
        .map { it.javaClass.simpleName.ifBlank { it.javaClass.name.substringAfterLast('.') } }
        .filter { it.isNotBlank() }
        .joinToString("->")
        .ifEmpty { "Throwable" }
    val detailSuffix = diagnostic.detailCode?.let { " detail=$it" } ?: ""
    return "sentinel_failure rule=$safeRuleId stage=${diagnostic.stage.name.lowercase()} " +
        "location=${diagnostic.stage.location} code=${diagnostic.code}$detailSuffix ex=$exceptionChain"
}

internal fun logSentinelFailureDiagnostic(
    ruleId: String,
    diagnostic: OrbisSentinelDiagnostic,
    error: Throwable,
) {
    runCatching {
        android.util.Log.w("OrbisSentinels", formatSentinelFailureLogLine(ruleId, diagnostic, error))
    }
}

internal fun sentinelFailureDiagnostic(error: Throwable, fallback: SentinelFailureStage,
    atMs: Long = System.currentTimeMillis()): OrbisSentinelDiagnostic {
    val chain = generateSequence(error) { it.cause }.take(8).toList()
    val stage = chain.filterIsInstance<SentinelStepFailure>().firstOrNull()?.stage ?: fallback
    // 1. Trusted typed local capacity / database / serialization exceptions first.
    val capacityCode = chain.filterIsInstance<me.rerere.rikkahub.data.db.MessageNodeCapacityException>()
        .firstOrNull()?.code?.takeIf { it in sentinelDiagnosticCodes }
    if (capacityCode != null) {
        return OrbisSentinelDiagnostic(atMs, stage, capacityCode).also { it.validate() }
    }
    if (chain.any { it.javaClass.name == "android.database.sqlite.SQLiteBlobTooBigException" }) {
        return OrbisSentinelDiagnostic(atMs, stage, "database_window_unavailable").also { it.validate() }
    }
    if (chain.any { it.javaClass.name.startsWith("android.database.sqlite.") }) {
        return OrbisSentinelDiagnostic(atMs, stage, "database_failed").also { it.validate() }
    }
    if (chain.any { it is SerializationException }) {
        return OrbisSentinelDiagnostic(atMs, stage, "local_data_invalid").also { it.validate() }
    }
    // 2. Trusted typed network / HTTP / ChatGPT Plan exceptions BEFORE raw message whitelist
    // so an upstream message matching an internal code can never spoof local DB/IO diagnostics.
    val networkDetail = classifySentinelNetworkDetailCode(chain)
    if (networkDetail != null) {
        return OrbisSentinelDiagnostic(atMs, stage, "unexpected_exception", detailCode = networkDetail).also { it.validate() }
    }
    // Non-HTTP local ChatGPT plan state (e.g. SIGN_IN with httpStatus == null): keep detailCode null
    // so it is not mislabeled as a remote HTTP error, and never fall through to raw message spoofing.
    if (chain.any { it is ChatGptPlanFailure }) {
        return OrbisSentinelDiagnostic(atMs, stage, "unexpected_exception").also { it.validate() }
    }
    // 3. Whitelisted internal code carried by non-network local exceptions (e.g. IllegalStateException("event_inbox_full")).
    val explicitCode = chain.firstNotNullOfOrNull { it.message?.takeIf { message -> message in sentinelDiagnosticCodes } }
    if (explicitCode != null) {
        return OrbisSentinelDiagnostic(atMs, stage, explicitCode).also { it.validate() }
    }
    val code = if (chain.any { it is IOException }) "local_io_failed" else "unexpected_exception"
    return OrbisSentinelDiagnostic(atMs, stage, code).also { it.validate() }
}
