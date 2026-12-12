package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.repository.decodeConversationEntity
import me.rerere.rikkahub.data.repository.encodeConversationEntity
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisReasoningExperimentTest {
    private fun request(ordinal: Int = 1, id: String = "request-$ordinal", conversation: String = "conversation") =
        OrbisReasoningExperimentRequest(id, ordinal, 100L + ordinal, conversation, "assistant")
    private fun armed() = requestReasoningExperiment(OrbisReasoningExperimentState(), request())
    private fun audit(requestId: String? = "request-1", ordinal: Int = 1, event: String = "event-1") =
        OrbisReasoningCompactionAudit(requestId = requestId, requestOrdinal = ordinal, isTemplate = true,
            summaryCharCount = 15, reasoningCharCount = 20, parseStatus = "applied", keepRecent = 0,
            protocolTailCount = 1, eventId = event, summaryMessageId = "summary-$event", createdAtMs = 200,
            conversationId = "conversation", assistantId = "assistant")
    private fun observation(index: Int) = OrbisReasoningExperimentObservation("message-$index", 120, 80, 1, 2,
        "node-$index/0", 300L + index)

    @Test fun oldJsonHasNoExperimentAndMetadataNeverChangesAuthoredPrompt() {
        val old = Json.decodeFromString<OrbisConversationPrompt>("""{"text":"authored","enabled":true}""")
        assertEquals(OrbisReasoningExperimentState(), old.reasoningExperiment)
        val armed = old.copy(reasoningExperiment = armed())
        assertEquals(old.effectiveText(), armed.effectiveText())
        assertEquals(appendOrbisConversationPrompt("system", old), appendOrbisConversationPrompt("system", armed))
        assertFalse(OrbisConversationPrompt(reasoningExperiment = armed()).isActive())
    }

    @Test fun metadataRoundTripsExistingConversationColumnWithoutAlteringMessages() {
        val id = Uuid.random(); val owner = Uuid.random()
        val state = requestReasoningExperiment(OrbisReasoningExperimentState(),
            request().copy(conversationId = id.toString(), assistantId = owner.toString()))
        val source = Conversation(id = id, assistantId = owner,
            messageNodes = listOf(UIMessage.user("unchanged human text").toMessageNode()),
            orbisPrompt = OrbisConversationPrompt(text = "unchanged prompt", reasoningExperiment = state))
        val restored = decodeConversationEntity(encodeConversationEntity(source), source.messageNodes)
        assertEquals(source.orbisPrompt, restored.orbisPrompt)
        assertEquals(source.messageNodes, restored.messageNodes)
        assertEquals(state, Json.decodeFromString<OrbisReasoningExperimentState>(Json.encodeToString(state)))
    }

    @Test fun requestReplayAndCancellationAreIdempotentAndReplacementHasNextOrdinal() {
        val first = armed()
        assertEquals(first, requestReasoningExperiment(first, request()))
        val second = requestReasoningExperiment(first, request(2))
        assertEquals(2, second.requestCount)
        assertEquals("request-2", second.pending?.id)
        assertEquals("superseded", second.cancellations.single().reason)
        assertEquals(second, cancelReasoningExperiment(second, "request-1", 500))
        val cancelled = cancelReasoningExperiment(second, "request-2", 501)
        assertNull(cancelled.pending)
        assertEquals(cancelled, cancelReasoningExperiment(cancelled, "request-2", 502))
        assertEquals(cancelled, requestReasoningExperiment(cancelled, request(2)))
    }

    @Test fun copiedPromptCannotActivatePendingOrPastRunsInForkOrAnotherAssistant() {
        val source = commitReasoningExperiment(armed(), audit())
        val later = requestReasoningExperiment(source, request(2))
        for ((conversation, assistant) in listOf("fork" to "assistant", "conversation" to "another")) {
            val scoped = later.forScope(conversation, assistant)
            assertNull(scoped.pending)
            assertEquals(0, scoped.requestCount)
            assertTrue(scoped.requests.isEmpty() && scoped.cancellations.isEmpty() && scoped.runs.isEmpty())
        }
        assertEquals(later, later.forScope("conversation", "assistant"))
    }

    @Test fun successfulMissingTemplateFallbackConsumesOnlyMatchingRequest() {
        val fallback = audit().copy(isTemplate = false, reasoningCharCount = 0, parseStatus = "missing_markers")
        val result = commitReasoningExperiment(armed(), fallback)
        assertNull(result.pending)
        assertFalse(result.runs.single().audit.isTemplate)
        assertEquals("missing_markers", result.runs.single().audit.parseStatus)
        assertEquals(result, commitReasoningExperiment(result, fallback))
    }

    @Test fun oldCommitCannotConsumeNewPendingAndOrdinaryCommitConsumesNone() {
        val latest = requestReasoningExperiment(armed(), request(2))
        val completedOld = commitReasoningExperiment(latest, audit())
        assertEquals("request-2", completedOld.pending?.id)
        val ordinary = audit(null, 0, "event-2").copy(isTemplate = false, reasoningCharCount = 0, parseStatus = "not_requested")
        val result = commitReasoningExperiment(completedOld, ordinary)
        assertEquals(latest.pending, result.pending)
        assertEquals(listOf("event-1", "event-2"), result.runs.map { it.audit.eventId })
        assertTrue(commitReasoningExperiment(OrbisReasoningExperimentState(), ordinary).runs.isEmpty())
    }

    @Test fun conflictingEventCannotRewriteAuditAndInvalidRequestsCannotAdvanceCounter() {
        val completed = commitReasoningExperiment(armed(), audit())
        assertTrue(runCatching { commitReasoningExperiment(completed, audit().copy(reasoningCharCount = 999)) }.isFailure)
        assertTrue(runCatching { requestReasoningExperiment(armed(), request(3)) }.isFailure)
        assertTrue(runCatching { requestReasoningExperiment(armed(), request(2).copy(actor = "model")) }.isFailure)
        assertEquals(1, completed.requestCount)
    }

    @Test fun firstTwentyObservationIdsRemainAndSameIdCanUpdateAtCapacity() {
        var state = commitReasoningExperiment(armed(), audit())
        repeat(25) { state = observeReasoningExperiment(state, "event-1", observation(it)) }
        val originalIds = (0 until 20).map { "message-$it" }
        assertEquals(originalIds, state.runs.single().observations.map { it.messageId })
        val updated = observation(2).copy(reasoningCharCount = 999, branch = "node-2/1", observedAtMs = 900)
        state = observeReasoningExperiment(state, "event-1", updated)
        assertEquals(originalIds, state.runs.single().observations.map { it.messageId })
        assertEquals(updated, state.runs.single().observations[2])
        assertEquals(state, observeReasoningExperiment(state, "event-1", updated))
        assertEquals(state, observeReasoningExperiment(state, "event-1", observation(2)))
    }

    @Test fun olderRunSummaryAndPreCommitMessagesAreNotObserved() {
        val first = commitReasoningExperiment(armed(), audit())
        assertEquals(first, observeReasoningExperiment(first, "event-1", observation(1).copy(observedAtMs = 150)))
        assertEquals(first, observeReasoningExperiment(first, "event-1", observation(1).copy(messageId = "summary-event-1")))
        val second = commitReasoningExperiment(first, audit(null, 0, "event-2").copy(isTemplate = false, parseStatus = "not_requested"))
        assertEquals(second, observeReasoningExperiment(second, "event-1", observation(2)))
    }

    @Test fun boundedLogsKeepLifetimeOrdinalAndOldExplicitReplayStaysNoOp() {
        var state = armed()
        for (i in 2..90) state = requestReasoningExperiment(state, request(i))
        assertEquals(90, state.requestCount)
        assertEquals(64, state.requests.size)
        assertEquals(64, state.cancellations.size)
        assertEquals(state, requestReasoningExperiment(state, request()))
        for (i in 1..40) state = commitReasoningExperiment(state,
            audit(null, 0, "event-$i").copy(isTemplate = false, parseStatus = "not_requested", compactionEpoch = i.toLong()))
        assertEquals(32, state.runs.size)
        assertEquals("event-9", state.runs.first().audit.eventId)
        val prunedReplay = audit(null, 0, "event-1").copy(isTemplate = false, parseStatus = "not_requested", compactionEpoch = 1)
        assertEquals(state, commitReasoningExperiment(state, prunedReplay))
    }
}
