package me.rerere.rikkahub.data.model

import org.junit.Assert.*
import org.junit.Test

class OrbisReasoningExperimentRollbackTest {
    private fun request(ordinal: Int = 1) = OrbisReasoningExperimentRequest(
        "synthetic-request-$ordinal", ordinal, 100L + ordinal, "synthetic-chat", "synthetic-assistant")

    private fun armed() = requestReasoningExperiment(OrbisReasoningExperimentState(), request())

    private fun audit(status: String = "applied") = OrbisReasoningCompactionAudit(
        requestId = request().id, requestOrdinal = 1, isTemplate = status == "applied",
        summaryCharCount = 30, reasoningCharCount = 10, parseStatus = status,
        eventId = "synthetic-event-1", summaryMessageId = "synthetic-summary-1", createdAtMs = 200,
        conversationId = request().conversationId, assistantId = request().assistantId, compactionEpoch = 1)

    private fun restore(state: OrbisReasoningExperimentState) = restoreReasoningExperimentRequestAfterRollback(
        state, "synthetic-event-1", "synthetic-summary-1")

    @Test fun consumedRequestReturnsWithoutChangingOrdinalOrHistoricalAudit() {
        val completed = commitReasoningExperiment(armed(), audit())
        val restored = restore(completed)
        assertEquals(request(), restored.pending)
        assertEquals(completed, restored.copy(pending = null))
        assertEquals(restored, restore(restored))
        assertEquals(restored, commitReasoningExperiment(restored, audit()))
        val next = audit().copy(eventId = "synthetic-event-2", summaryMessageId = "synthetic-summary-2",
            createdAtMs = 300, compactionEpoch = 3)
        val repeated = commitReasoningExperiment(restored, next)
        assertNull(repeated.pending)
        assertEquals(1, repeated.requestCount)
        assertEquals(listOf(audit(), next), repeated.runs.map { it.audit })
    }

    @Test fun missingTemplateAndPairedConsumptionBothRestoreTheActualRequest() {
        listOf("missing_markers", "ambiguous_markers", "empty_section", "paired_segments", "paired_summary_only")
            .forEach { status ->
                val completed = commitReasoningExperiment(armed(), audit(status))
                assertNull(completed.pending)
                assertEquals(request(), restore(completed).pending)
            }
    }

    @Test fun ordinaryAndUnrequestedPairedRunsNeverCreateAPendingRequest() {
        val completed = commitReasoningExperiment(armed(), audit())
        listOf("not_requested", "paired_segments").forEach { status ->
            val unrelated = audit(status).copy(requestId = null, requestOrdinal = 0,
                eventId = "ordinary-event", summaryMessageId = "ordinary-summary", compactionEpoch = 2)
            val state = commitReasoningExperiment(completed, unrelated)
            assertEquals(state, restoreReasoningExperimentRequestAfterRollback(state, unrelated.eventId, unrelated.summaryMessageId))
            assertNull(state.pending)
        }
        val untouched = OrbisReasoningExperimentState()
        assertEquals(untouched, restore(untouched))
    }

    @Test fun newerPendingOrItsLaterCancellationAlwaysWins() {
        val completed = commitReasoningExperiment(armed(), audit())
        val newer = requestReasoningExperiment(completed, request(2))
        assertEquals(newer, restore(newer))
        val cancelled = cancelReasoningExperiment(newer, request(2).id, 400)
        assertNull(cancelled.pending)
        assertEquals(cancelled, restore(cancelled))
    }

    @Test fun explicitCancellationOfTheCapturedRequestIsNotUndone() {
        val cancelled = cancelReasoningExperiment(armed(), request().id, 150)
        val completed = commitReasoningExperiment(cancelled, audit())
        assertEquals(completed, restore(completed))
        val restoredThenCancelled = cancelReasoningExperiment(restore(commitReasoningExperiment(armed(), audit())),
            request().id, 400)
        assertEquals(restoredThenCancelled, restore(restoredThenCancelled))
    }

    @Test fun missingOrConflictingEventSummaryScopeAndRequestStayUntouched() {
        val completed = commitReasoningExperiment(armed(), audit())
        assertEquals(completed, restoreReasoningExperimentRequestAfterRollback(completed, "other-event", audit().summaryMessageId))
        assertEquals(completed, restoreReasoningExperimentRequestAfterRollback(completed, audit().eventId, "other-summary"))
        listOf(
            completed.copy(requests = emptyList()),
            completed.copy(conversationId = "other-chat"),
            completed.copy(assistantId = "other-assistant"),
            completed.copy(requests = listOf(request().copy(ordinal = 2))),
        ).forEach { assertEquals(it, restore(it)) }
    }
}
