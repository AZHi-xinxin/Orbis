package me.rerere.rikkahub.service

import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.FreshHumanInputRecoveryStore
import me.rerere.rikkahub.data.orbis.FreshHumanRecoveryStatus
import me.rerere.rikkahub.data.orbis.GatewayRecoveryScopeStatus
import me.rerere.rikkahub.data.orbis.GatewayRecoveryScopeStore
import me.rerere.rikkahub.data.orbis.GatewayRecoveryScopeSummary
import me.rerere.rikkahub.data.orbis.OrbisQueuePauseStore
import me.rerere.rikkahub.data.orbis.QueuePauseStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class RefusableSentinelDecisionAdmissionTest {
    private val conversationId = "11111111-1111-4111-8111-111111111111"
    private val assistantId = "22222222-2222-4222-8222-222222222222"
    private val otherAssistantId = "33333333-3333-4333-8333-333333333333"
    private val scopeA = "a".repeat(64)
    private val scopeB = "b".repeat(64)

    private class FakeDisk(var bytes: String? = null, var failReads: Boolean = false, var failWrites: Boolean = false) {
        var writes = 0
        val store = OrbisQueuePauseStore(
            read = {
                if (failReads) error("synthetic_disk_read_failed")
                bytes
            },
            write = { text ->
                writes++
                if (failWrites) error("synthetic_disk_write_failed")
                bytes = text
            },
        )
    }

    private class StoreHarness {
        val queueDisk = FakeDisk()
        val gatewayDisk = FakeDisk()
        val scopeDisk = FakeDisk()
        val autoDisk = FakeDisk()
        val guardDisk = FakeDisk()
        val freshDisk = FakeDisk()

        val scopeStore = GatewayRecoveryScopeStore(scopeDisk.store)
        val freshStore = FreshHumanInputRecoveryStore(freshDisk.store)

        fun snapshotBytes(): List<String?> = listOf(
            queueDisk.bytes, gatewayDisk.bytes, scopeDisk.bytes,
            autoDisk.bytes, guardDisk.bytes, freshDisk.bytes,
        )

        fun totalWrites(): Int = queueDisk.writes + gatewayDisk.writes + scopeDisk.writes +
            autoDisk.writes + guardDisk.writes + freshDisk.writes

        fun evalRestrictions(
            conversationId: String,
            assistantId: String,
            storageReady: Boolean = true,
            coldPendingTools: Boolean = false,
            coldBusy: Boolean = false,
            readSessionState: (() -> DecisionSessionSnapshot)? = null,
            readHasCheckpoint: () -> Boolean = { false },
            readHasEndedGateway: () -> Boolean = { false },
            readResetting: () -> Boolean = { false },
            readOwnerValid: () -> Boolean = { true },
        ): List<String> = evaluateIndependentDecisionRestrictions(
            conversationId = conversationId,
            assistantId = assistantId,
            storageReady = storageReady,
            queuePauseStore = queueDisk.store,
            gatewayRecoveryHoldStore = gatewayDisk.store,
            gatewayRecoveryScopeStore = scopeStore,
            automaticWakeHoldStore = autoDisk.store,
            futureAutomaticWakeRecoveryGuard = guardDisk.store,
            freshHumanRecoveryStore = freshStore,
            coldPendingOrUnexecutedTools = coldPendingTools,
            coldBusy = coldBusy,
            readSessionState = readSessionState,
            readHasUnsettledCheckpoint = readHasCheckpoint,
            readHasUnsettledEndedGateway = readHasEndedGateway,
            readResettingOrStoppingGateway = readResetting,
            readOwnerStillValid = readOwnerValid,
        )
    }

    @Test
    fun memoryOnlyGatewayBlocksJudgmentAndOffersOnlyTheAffectedWindowAnExplicitCheck() {
        val stores = StoreHarness()
        val other = "44444444-4444-4444-8444-444444444444"
        val unsettled = mutableSetOf(conversationId)
        fun protection(id: String) = FutureWakeGatewayProtection(
            hold = stores.gatewayDisk.store.status(id),
            scope = stores.scopeStore.summary(id),
            sessionBlocked = false,
            hasUnsettledEndedGateway = id in unsettled,
        )
        fun restrictions(id: String) = stores.evalRestrictions(
            id, assistantId, readHasEndedGateway = { id in unsettled },
        )

        assertEquals(listOf("decision_gateway_unsettled"), restrictions(conversationId))
        val pending = protection(conversationId)
        assertTrue(pending.needsReview)
        assertTrue(pending.needsIdleCheck)
        assertTrue(pending.reasonLabel.orEmpty().contains("尚未确认结束"))
        assertFalse(protection(other).needsReview)
        assertFalse(protection(other).needsIdleCheck)
        assertTrue(restrictions(other).isEmpty())

        val scope = stores.scopeStore.status(conversationId, scopeA)
        assertEquals(GatewayRecoveryScopeStatus.LEGACY, scope)
        fun canProbe(human: Boolean, ready: Boolean) = mayRefreshAutomaticWakeTransport(
            scope, human, ready, FreshHumanRecoveryStatus.NONE, automaticReason = null,
        )
        assertFalse(canProbe(human = false, ready = true))
        assertFalse(canProbe(human = true, ready = false))
        assertTrue(canProbe(human = true, ready = true))
        assertTrue(protection(conversationId).needsReview)
        assertEquals(0, stores.totalWrites())

        unsettled.remove(conversationId)
        assertFalse(protection(conversationId).needsReview)
        assertFalse(protection(conversationId).needsIdleCheck)
        assertNull(protection(conversationId).reasonLabel)
        assertTrue(restrictions(conversationId).isEmpty())
    }

    @Test
    fun candidateCheckEightAdversarialProbesAllEnforceStrictFailClosedInvariants() {
        // 1. Completely clear stores + settled live site -> allowed (cold and hot paths).
        val clean = StoreHarness()
        val writesBefore = clean.totalWrites()
        assertTrue(clean.evalRestrictions(conversationId, assistantId).isEmpty())
        assertTrue(clean.evalRestrictions(conversationId, assistantId, readSessionState = { DecisionSessionSnapshot() }).isEmpty())
        assertEquals(writesBefore, clean.totalWrites())

        // 2. Live unsettled gateway recovery -> blocked.
        assertEquals(
            "decision_gateway_unsettled",
            clean.evalRestrictions(conversationId, assistantId, readHasEndedGateway = { true }).first(),
        )

        // 3. Unreadable gateway scope store -> blocked.
        val unreadableScope = StoreHarness()
        unreadableScope.scopeDisk.failReads = true
        assertEquals(GatewayRecoveryScopeSummary.UNAVAILABLE, unreadableScope.scopeStore.summary(conversationId))
        assertEquals(
            "decision_storage_uncertain_or_unavailable",
            unreadableScope.evalRestrictions(conversationId, assistantId).first(),
        )

        // 4. Two unresolved gateway destinations (multi-target conflict) -> blocked with explicit conflict signal.
        val multiScope = StoreHarness()
        multiScope.scopeStore.record(conversationId, scopeA)
        multiScope.scopeStore.record(conversationId, scopeB)
        assertEquals(GatewayRecoveryScopeStatus.MISMATCH, multiScope.scopeStore.status(conversationId, scopeA))
        assertEquals(GatewayRecoveryScopeSummary.CONFLICT, multiScope.scopeStore.summary(conversationId))
        assertEquals(
            "decision_gateway_scope_conflict",
            multiScope.evalRestrictions(conversationId, assistantId).first(),
        )

        // 5. Unconfirmed queue write (status() is PAUSED while pauseReason() throws uncertain) -> blocked as storage uncertain.
        val unconfirmedQueue = StoreHarness()
        unconfirmedQueue.queueDisk.failWrites = true
        assertTrue(runCatching { unconfirmedQueue.queueDisk.store.pause(conversationId, "generation_or_human_pause") }.isFailure)
        assertEquals(QueuePauseStatus.PAUSED, unconfirmedQueue.queueDisk.store.status(conversationId))
        assertEquals(StrictPauseEvidence.UncertainOrUnavailable, unconfirmedQueue.queueDisk.store.readStrictEvidence(conversationId))
        assertEquals(
            "decision_storage_uncertain_or_unavailable",
            unconfirmedQueue.evalRestrictions(conversationId, assistantId).first(),
        )

        // 6. Unconfirmed gateway hold write (status() is PAUSED while pauseReason() throws uncertain) -> blocked as storage uncertain.
        val unconfirmedGateway = StoreHarness()
        unconfirmedGateway.gatewayDisk.failWrites = true
        assertTrue(runCatching { unconfirmedGateway.gatewayDisk.store.pause(conversationId, "gateway_terminal_unconfirmed") }.isFailure)
        assertEquals(QueuePauseStatus.PAUSED, unconfirmedGateway.gatewayDisk.store.status(conversationId))
        assertEquals(StrictPauseEvidence.UncertainOrUnavailable, unconfirmedGateway.gatewayDisk.store.readStrictEvidence(conversationId))
        assertEquals(
            "decision_storage_uncertain_or_unavailable",
            unconfirmedGateway.evalRestrictions(conversationId, assistantId).first(),
        )

        // 7. Unconfirmed event receipt hold alone -> blocked.
        val receiptOnly = StoreHarness()
        receiptOnly.autoDisk.store.pause(conversationId, "event_receipt_not_saved")
        assertEquals(
            "decision_receipt_unconfirmed",
            receiptOnly.evalRestrictions(conversationId, assistantId).first(),
        )

        // 8. recovery_conflict followed by event_receipt_not_saved: first-write-wins retains recovery_conflict,
        // so admission MUST NOT allowlist historical reasons and MUST stay blocked.
        val maskedReceipt = StoreHarness()
        maskedReceipt.autoDisk.store.pause(conversationId, "recovery_conflict")
        maskedReceipt.autoDisk.store.pause(conversationId, "event_receipt_not_saved")
        assertEquals("recovery_conflict", maskedReceipt.autoDisk.store.pauseReason(conversationId))
        assertEquals(
            "decision_automatic_hold_unconfirmed",
            maskedReceipt.evalRestrictions(conversationId, assistantId).first(),
        )
    }

    @Test
    fun mixedPauseMultiTargetConflictAndDetachedCombinationStaysProtectedWithExplicitSignalsAndZeroWrites() {
        val h = StoreHarness()
        h.queueDisk.store.pause(conversationId, "generation_or_human_pause")
        h.gatewayDisk.store.pause(conversationId, "gateway_terminal_unconfirmed")
        h.scopeStore.record(conversationId, scopeA)
        h.scopeStore.record(conversationId, scopeB)
        h.autoDisk.store.pause(conversationId, "recovery_conflict")
        h.freshStore.detachPreviousTurn(conversationId, assistantId)

        val bytesBefore = h.snapshotBytes()
        val writesBefore = h.totalWrites()

        val coldRestrictions = h.evalRestrictions(conversationId, assistantId)
        val hotRestrictions = h.evalRestrictions(
            conversationId,
            assistantId,
            readSessionState = { DecisionSessionSnapshot(memoryQueuePaused = true, gatewayRecoveryBlocked = true) },
        )

        assertEquals("decision_gateway_scope_conflict", coldRestrictions.first())
        assertTrue("decision_gateway_scope_conflict" in coldRestrictions)
        assertTrue("decision_gateway_unconfirmed" in coldRestrictions)
        assertTrue("decision_automatic_hold_unconfirmed" in coldRestrictions)
        assertTrue("decision_mixed_queue_pause_protected" in coldRestrictions)
        assertTrue("decision_fresh_detached_not_idle_proof" in coldRestrictions)

        assertTrue("decision_gateway_scope_conflict" in hotRestrictions)
        assertTrue("decision_mixed_queue_pause_protected" in hotRestrictions)
        assertTrue("decision_memory_queue_paused" in hotRestrictions)
        assertTrue("decision_fresh_detached_not_idle_proof" in hotRestrictions)

        // Strict read-only invariant: zero writes and bit-for-bit preserved durable evidence.
        assertEquals(writesBefore, h.totalWrites())
        assertEquals(bytesBefore, h.snapshotBytes())
    }

    @Test
    fun detachedAloneManualPauseInMemoryPauseUnknownToolAndGuardAllStayBlocked() {
        // DETACHED alone is never an idle credential.
        val detachedOnly = StoreHarness()
        detachedOnly.freshStore.detachPreviousTurn(conversationId, assistantId)
        assertEquals(
            "decision_fresh_detached_not_idle_proof",
            detachedOnly.evalRestrictions(conversationId, assistantId).first(),
        )

        // ACTIVE fresh-human restriction and OWNER_CHANGED.
        val activeFresh = StoreHarness()
        activeFresh.freshStore.authorize(conversationId, assistantId)
        assertEquals("decision_fresh_human_only", activeFresh.evalRestrictions(conversationId, assistantId).first())
        assertEquals("decision_owner_changed", activeFresh.evalRestrictions(conversationId, otherAssistantId).first())

        // Mixed queue pause vs explicit/other queue pause vs memory-only pause.
        val mixedPause = StoreHarness()
        mixedPause.queueDisk.store.pause(conversationId, "generation_or_human_pause")
        assertEquals("decision_mixed_queue_pause_protected", mixedPause.evalRestrictions(conversationId, assistantId).first())

        val manualPause = StoreHarness()
        manualPause.queueDisk.store.pause(conversationId, "manual_human_pause")
        assertEquals("decision_queue_pause_protected", manualPause.evalRestrictions(conversationId, assistantId).first())

        val memoryOnlyPause = StoreHarness()
        assertEquals(
            "decision_memory_queue_paused",
            memoryOnlyPause.evalRestrictions(
                conversationId,
                assistantId,
                readSessionState = { DecisionSessionSnapshot(memoryQueuePaused = true) },
            ).first(),
        )

        // Single unresolved gateway scope stays blocked.
        val singleScope = StoreHarness()
        singleScope.scopeStore.record(conversationId, scopeA)
        assertEquals(GatewayRecoveryScopeSummary.SINGLE, singleScope.scopeStore.summary(conversationId))
        assertEquals("decision_gateway_unconfirmed", singleScope.evalRestrictions(conversationId, assistantId).first())

        // Unknown tool hold & future wake recovery guard stay blocked.
        val unknownTool = StoreHarness()
        unknownTool.autoDisk.store.pause(conversationId, "unknown_tool_result")
        assertEquals("decision_unknown_tool_hold", unknownTool.evalRestrictions(conversationId, assistantId).first())

        val guard = StoreHarness()
        guard.guardDisk.store.pause(conversationId, "future_wake_" + assistantId.replace("-", ""))
        assertEquals("decision_recovery_commit_unconfirmed", guard.evalRestrictions(conversationId, assistantId).first())
    }

    @Test
    fun hotPathWithIdleLaneStillChecksOriginalSessionRecoveryAndWritersAndFinalLockedReads() {
        val h = StoreHarness()

        // Cold start before startup ensureQueuePauseRecovery completes -> fails closed without writing.
        val writesBefore = h.totalWrites()
        assertEquals(
            "decision_storage_uncertain_or_unavailable",
            h.evalRestrictions(conversationId, assistantId, storageReady = false).first(),
        )
        assertEquals(writesBefore, h.totalWrites())

        // Even when continuation lane is idle (continuationBusy = false), original session dirty state MUST block.
        assertEquals(
            "decision_local_recovery_blocked",
            h.evalRestrictions(
                conversationId,
                assistantId,
                readSessionState = { DecisionSessionSnapshot(continuationBusy = false, localRecoveryBlocked = true) },
            ).first(),
        )
        assertEquals(
            "decision_reply_in_progress",
            h.evalRestrictions(
                conversationId,
                assistantId,
                readSessionState = { DecisionSessionSnapshot(continuationBusy = false, busy = true) },
            ).first(),
        )
        assertEquals(
            "decision_gateway_unconfirmed",
            h.evalRestrictions(
                conversationId,
                assistantId,
                readSessionState = { DecisionSessionSnapshot(continuationBusy = false, gatewayRecoveryBlocked = true) },
            ).first(),
        )
        assertEquals(
            "decision_continuation_busy",
            h.evalRestrictions(
                conversationId,
                assistantId,
                readSessionState = { DecisionSessionSnapshot(continuationBusy = true) },
            ).first(),
        )
        assertEquals(
            "decision_tool_pending",
            h.evalRestrictions(conversationId, assistantId, coldPendingTools = true).first(),
        )
        assertEquals(
            "decision_tool_pending",
            h.evalRestrictions(
                conversationId,
                assistantId,
                readSessionState = { DecisionSessionSnapshot(pendingOrUnexecutedTools = true) },
            ).first(),
        )

        // Final re-read of checkpoint, ended gateways, reset, and owner after durable store & session reads.
        var checkpointAppeared = false
        val afterStoreCheck = h.evalRestrictions(
            conversationId,
            assistantId,
            readSessionState = {
                checkpointAppeared = true
                DecisionSessionSnapshot()
            },
            readHasCheckpoint = { checkpointAppeared },
        )
        assertEquals("decision_checkpoint_unsettled", afterStoreCheck.first())
        assertEquals(
            "decision_recovery_in_progress",
            h.evalRestrictions(conversationId, assistantId, readResetting = { true }).first(),
        )
        assertEquals(
            "decision_target_invalid",
            h.evalRestrictions(conversationId, assistantId, readOwnerValid = { false }).first(),
        )

        // Every one of the 6 storage adapters fails closed on an unconfirmed failed write (uncertain state).
        val unconfirmedScope = StoreHarness()
        unconfirmedScope.scopeDisk.failWrites = true
        assertTrue(runCatching { unconfirmedScope.scopeStore.record(conversationId, scopeA) }.isFailure)
        assertEquals(GatewayRecoveryScopeSummary.UNAVAILABLE, unconfirmedScope.scopeStore.summary(conversationId))
        assertEquals("decision_storage_uncertain_or_unavailable", unconfirmedScope.evalRestrictions(conversationId, assistantId).first())

        val unconfirmedScopeConflict = StoreHarness()
        unconfirmedScopeConflict.scopeStore.record(conversationId, scopeA)
        unconfirmedScopeConflict.scopeDisk.failWrites = true
        assertTrue(runCatching { unconfirmedScopeConflict.scopeStore.record(conversationId, scopeB) }.isFailure)
        assertEquals(GatewayRecoveryScopeSummary.UNAVAILABLE, unconfirmedScopeConflict.scopeStore.summary(conversationId))
        assertEquals("decision_storage_uncertain_or_unavailable", unconfirmedScopeConflict.evalRestrictions(conversationId, assistantId).first())

        val unconfirmedAuto = StoreHarness()
        unconfirmedAuto.autoDisk.failWrites = true
        assertTrue(runCatching { unconfirmedAuto.autoDisk.store.pause(conversationId, "recovery_conflict") }.isFailure)
        assertEquals(QueuePauseStatus.PAUSED, unconfirmedAuto.autoDisk.store.status(conversationId))
        assertEquals("decision_storage_uncertain_or_unavailable", unconfirmedAuto.evalRestrictions(conversationId, assistantId).first())

        val unconfirmedGuard = StoreHarness()
        unconfirmedGuard.guardDisk.failWrites = true
        assertTrue(runCatching { unconfirmedGuard.guardDisk.store.pause(conversationId, "future_wake_" + assistantId.replace("-", "")) }.isFailure)
        assertEquals(QueuePauseStatus.PAUSED, unconfirmedGuard.guardDisk.store.status(conversationId))
        assertEquals("decision_storage_uncertain_or_unavailable", unconfirmedGuard.evalRestrictions(conversationId, assistantId).first())

        val unconfirmedFresh = StoreHarness()
        unconfirmedFresh.freshDisk.failWrites = true
        assertTrue(runCatching { unconfirmedFresh.freshStore.detachPreviousTurn(conversationId, assistantId) }.isFailure)
        assertEquals(FreshHumanRecoveryStatus.UNAVAILABLE, unconfirmedFresh.freshStore.status(conversationId, assistantId))
        assertEquals("decision_storage_uncertain_or_unavailable", unconfirmedFresh.evalRestrictions(conversationId, assistantId).first())
    }

    @Test
    fun clearedConversationAllowsHeldReadOnlyDraftsWithoutReplayingWhileBlockingActiveOrPausedQueue() {
        val h = StoreHarness()
        val queue = MessageQueue(initiallyPaused = false)
        val draftId = Uuid.random()
        queue.enqueue(listOf(UIMessagePart.Text("synthetic pending draft")), id = draftId)

        // Un-held human input waiting in queue -> blocks.
        assertEquals(
            "decision_human_input_first",
            h.evalRestrictions(
                conversationId,
                assistantId,
                readSessionState = {
                    DecisionSessionSnapshot(
                        memoryQueuePaused = queue.state.value.paused,
                        activeQueuedHumanInput = queue.state.value.blocksExplicitImmediateInput(),
                    )
                },
            ).first(),
        )

        // Once explicitly held for recovery (and queue unpaused with all durable holds clear),
        // the read-only held draft is preserved (never replayed) without blocking clean new judgments.
        queue.holdAllInputsForFreshRecovery()
        assertFalse(queue.state.value.blocksExplicitImmediateInput())
        assertTrue(
            h.evalRestrictions(
                conversationId,
                assistantId,
                readSessionState = {
                    DecisionSessionSnapshot(
                        memoryQueuePaused = queue.state.value.paused,
                        activeQueuedHumanInput = queue.state.value.blocksExplicitImmediateInput(),
                    )
                },
            ).isEmpty(),
        )
        assertEquals(1, queue.state.value.messages.size)
        assertNotNull(queue.state.value.messages.single().recoveryHeldReason)

        // Actively editing a held draft -> blocks immediately.
        assertNotNull(queue.beginEdit(draftId))
        assertEquals(
            "decision_human_input_first",
            h.evalRestrictions(
                conversationId,
                assistantId,
                readSessionState = {
                    DecisionSessionSnapshot(
                        memoryQueuePaused = queue.state.value.paused,
                        activeQueuedHumanInput = queue.state.value.blocksExplicitImmediateInput(),
                    )
                },
            ).first(),
        )
        queue.finishEdit(draftId, parts = null)

        // Pausing the queue in memory -> blocks even when durable disk store is clear.
        queue.pause()
        assertTrue(queue.state.value.paused)
        assertEquals(
            "decision_memory_queue_paused",
            h.evalRestrictions(
                conversationId,
                assistantId,
                readSessionState = {
                    DecisionSessionSnapshot(
                        memoryQueuePaused = queue.state.value.paused,
                        activeQueuedHumanInput = queue.state.value.blocksExplicitImmediateInput(),
                    )
                },
            ).first(),
        )
    }

    @Test
    fun coldBusyBlocksRefusableDecisionDuringReasoningOptimization() {
        val h = StoreHarness()
        assertTrue(h.evalRestrictions(conversationId, assistantId, coldBusy = false).isEmpty())
        assertEquals(
            "decision_reply_in_progress",
            h.evalRestrictions(conversationId, assistantId, coldBusy = true).first(),
        )
    }
}
