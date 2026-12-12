package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable

const val ORBIS_REASONING_EXPERIMENT_HISTORY_LIMIT = 64
const val ORBIS_REASONING_EXPERIMENT_RUN_LIMIT = 32
const val ORBIS_REASONING_EXPERIMENT_OBSERVATION_LIMIT = 20

/** Local experiment metadata. No message, reasoning, summary or prompt text is stored here. */
@Serializable
data class OrbisReasoningExperimentRequest(
    val id: String,
    val ordinal: Int,
    val createdAtMs: Long,
    val conversationId: String,
    val assistantId: String,
    val actor: String = "human",
)

@Serializable
data class OrbisReasoningExperimentCancellation(
    val requestId: String,
    val requestOrdinal: Int,
    val cancelledAtMs: Long,
    val reason: String = "cancelled",
)

@Serializable
data class OrbisReasoningCompactionAudit(
    val requestId: String? = null,
    val requestOrdinal: Int = 0,
    val isTemplate: Boolean = false,
    val summaryCharCount: Int = 0,
    val reasoningCharCount: Int = 0,
    val parseStatus: String = "not_requested",
    val keepRecent: Int = 0,
    val protocolTailCount: Int = 0,
    val eventId: String = "",
    val summaryMessageId: String = "",
    val createdAtMs: Long = 0,
    val conversationId: String = "",
    val assistantId: String = "",
    val compactionEpoch: Long = 0,
)

@Serializable
data class OrbisReasoningExperimentObservation(
    val messageId: String,
    val reasoningCharCount: Int,
    val textCharCount: Int,
    val rehearsalMatchCount: Int,
    val toolCount: Int,
    val branch: String,
    val observedAtMs: Long,
)

typealias OrbisReasoningObservation = OrbisReasoningExperimentObservation

@Serializable
data class OrbisReasoningExperimentRun(
    val audit: OrbisReasoningCompactionAudit,
    val observations: List<OrbisReasoningObservation> = emptyList(),
)

@Serializable
data class OrbisReasoningExperimentState(
    val conversationId: String = "",
    val assistantId: String = "",
    val pending: OrbisReasoningExperimentRequest? = null,
    val requestCount: Int = 0,
    val requests: List<OrbisReasoningExperimentRequest> = emptyList(),
    val cancellations: List<OrbisReasoningExperimentCancellation> = emptyList(),
    val runs: List<OrbisReasoningExperimentRun> = emptyList(),
) {
    /** Exported or forked prompts cannot arm an experiment in a different conversation. */
    fun forScope(conversationId: String, assistantId: String): OrbisReasoningExperimentState {
        require(conversationId.isNotBlank() && assistantId.isNotBlank()) { "reasoning_experiment_missing_scope" }
        if (this.conversationId != conversationId || this.assistantId != assistantId) {
            return OrbisReasoningExperimentState(conversationId = conversationId, assistantId = assistantId)
        }
        return copy(
            pending = pending?.takeIf { it.conversationId == conversationId && it.assistantId == assistantId },
            requests = requests.filter { it.conversationId == conversationId && it.assistantId == assistantId }
                .takeLast(ORBIS_REASONING_EXPERIMENT_HISTORY_LIMIT),
            cancellations = cancellations.takeLast(ORBIS_REASONING_EXPERIMENT_HISTORY_LIMIT),
            runs = runs.filter { it.audit.conversationId == conversationId && it.audit.assistantId == assistantId }
                .takeLast(ORBIS_REASONING_EXPERIMENT_RUN_LIMIT).map {
                    it.copy(observations = it.observations.take(ORBIS_REASONING_EXPERIMENT_OBSERVATION_LIMIT))
                },
        )
    }
}

/** Replaying a stale ordinal is a no-op, including when the bounded request log has been trimmed. */
fun requestReasoningExperiment(
    state: OrbisReasoningExperimentState,
    request: OrbisReasoningExperimentRequest,
): OrbisReasoningExperimentState {
    require(request.id.isNotBlank() && request.ordinal > 0 && request.createdAtMs > 0 && request.actor == "human") {
        "reasoning_experiment_invalid_request"
    }
    val scoped = state.forScope(request.conversationId, request.assistantId)
    if (request.ordinal <= scoped.requestCount || scoped.requests.any { it.id == request.id }) return scoped
    require(request.ordinal == Math.addExact(scoped.requestCount, 1)) { "reasoning_experiment_request_sequence" }
    val cancellation = scoped.pending?.let {
        OrbisReasoningExperimentCancellation(it.id, it.ordinal, request.createdAtMs, "superseded")
    }
    return scoped.copy(
        pending = request,
        requestCount = request.ordinal,
        requests = (scoped.requests + request).takeLast(ORBIS_REASONING_EXPERIMENT_HISTORY_LIMIT),
        cancellations = (scoped.cancellations + listOfNotNull(cancellation))
            .takeLast(ORBIS_REASONING_EXPERIMENT_HISTORY_LIMIT),
    )
}

/** A late cancellation for an earlier request never cancels a replacement request. */
fun cancelReasoningExperiment(
    state: OrbisReasoningExperimentState,
    requestId: String,
    atMs: Long,
): OrbisReasoningExperimentState {
    val pending = state.pending?.takeIf { it.id == requestId } ?: return state
    require(atMs > 0) { "reasoning_experiment_invalid_cancel_time" }
    return state.copy(
        pending = null,
        cancellations = (state.cancellations + OrbisReasoningExperimentCancellation(pending.id, pending.ordinal, atMs))
            .takeLast(ORBIS_REASONING_EXPERIMENT_HISTORY_LIMIT),
    )
}

/** Called only with a committed, host-bound audit; ordinary compactions do not consume pending. */
fun commitReasoningExperiment(
    state: OrbisReasoningExperimentState,
    audit: OrbisReasoningCompactionAudit,
): OrbisReasoningExperimentState {
    require(audit.eventId.isNotBlank() && audit.summaryMessageId.isNotBlank() && audit.createdAtMs > 0) {
        "reasoning_experiment_unbound_audit"
    }
    require(audit.summaryCharCount >= 0 && audit.reasoningCharCount >= 0 && audit.keepRecent >= 0 &&
        audit.protocolTailCount >= 0 && audit.parseStatus.isNotBlank()) { "reasoning_experiment_invalid_audit" }
    require(if (audit.requestId == null) audit.requestOrdinal == 0 else audit.requestId.isNotBlank() && audit.requestOrdinal > 0) {
        "reasoning_experiment_invalid_request_audit"
    }
    val scoped = state.forScope(audit.conversationId, audit.assistantId)
    if (scoped.requestCount == 0) return scoped
    scoped.runs.find { it.audit.eventId == audit.eventId }?.let {
        require(it.audit == audit) { "reasoning_experiment_event_conflict" }
        return scoped
    }
    // Repository-bound epochs keep old commits idempotent after the bounded display history is trimmed.
    if (audit.compactionEpoch > 0 && scoped.runs.any { it.audit.compactionEpoch >= audit.compactionEpoch }) return scoped
    val consumed = scoped.pending?.let { it.id == audit.requestId && it.ordinal == audit.requestOrdinal } == true
    return scoped.copy(
        pending = scoped.pending.takeUnless { consumed },
        runs = (scoped.runs + OrbisReasoningExperimentRun(audit)).takeLast(ORBIS_REASONING_EXPERIMENT_RUN_LIMIT),
    )
}

/** Restore only the request consumed by this exact rollback. Later human choices keep priority. */
fun restoreReasoningExperimentRequestAfterRollback(
    state: OrbisReasoningExperimentState,
    eventId: String,
    summaryMessageId: String,
): OrbisReasoningExperimentState {
    if (state.pending != null) return state
    val audit = state.runs.singleOrNull { it.audit.eventId == eventId }?.audit ?: return state
    if (audit.summaryMessageId != summaryMessageId || audit.requestId == null ||
        audit.requestOrdinal != state.requestCount || audit.requestOrdinal <= 0 ||
        audit.conversationId != state.conversationId || audit.assistantId != state.assistantId) return state
    val request = state.requests.singleOrNull {
        it.id == audit.requestId && it.ordinal == audit.requestOrdinal && it.actor == "human" &&
            it.conversationId == state.conversationId && it.assistantId == state.assistantId
    } ?: return state
    if (state.cancellations.any { it.requestId == request.id }) return state
    // Paired mode can consume the same one-shot request too. Its mode does not change restoration.
    return state.copy(pending = request)
}

/** The first twenty message IDs remain stable; updates replace the same slot, never shift the window. */
fun observeReasoningExperiment(
    state: OrbisReasoningExperimentState,
    eventId: String,
    observation: OrbisReasoningObservation,
): OrbisReasoningExperimentState {
    require(observation.messageId.isNotBlank() && observation.reasoningCharCount >= 0 && observation.textCharCount >= 0 &&
        observation.rehearsalMatchCount >= 0 && observation.toolCount >= 0 && observation.observedAtMs > 0) {
        "reasoning_experiment_invalid_observation"
    }
    val run = state.runs.lastOrNull()?.takeIf { it.audit.eventId == eventId } ?: return state
    if (observation.messageId == run.audit.summaryMessageId || observation.observedAtMs < run.audit.createdAtMs) return state
    val existingIndex = run.observations.indexOfFirst { it.messageId == observation.messageId }
    val observations = if (existingIndex >= 0) {
        if (run.observations[existingIndex].observedAtMs > observation.observedAtMs) return state
        run.observations.toMutableList().apply { this[existingIndex] = observation }
    } else {
        if (run.observations.size >= ORBIS_REASONING_EXPERIMENT_OBSERVATION_LIMIT) return state
        run.observations + observation
    }
    return state.copy(runs = state.runs.dropLast(1) + run.copy(observations = observations))
}
