package me.rerere.rikkahub.service

import kotlin.uuid.Uuid
import kotlinx.coroutines.test.runTest
import me.rerere.ai.util.OrbisGatewayThreadState
import me.rerere.rikkahub.data.orbis.*
import org.junit.Assert.*
import org.junit.Test

class GatewayConflictReviewTest {
    private val id = "11111111-1111-4111-8111-111111111111"
    private val other = "33333333-3333-4333-8333-333333333333"
    private val owner = Uuid.parse("22222222-2222-4222-8222-222222222222")
    private val first = "a".repeat(64)
    private val second = "b".repeat(64)
    private val third = "c".repeat(64)
    private var disk: String? = null
    private var refuse = false
    private fun open() = GatewayRecoveryScopeStore(OrbisQueuePauseStore({ disk }, { if (!refuse) disk = it }))
    private val store = open()
    private fun setup(): GatewayConflictReview {
        listOf(first, second, first, third).forEach { store.record(id, it, owner.toString()) }
        val snapshot = checkNotNull(store.conflict(id))
        val labels = mapOf(first to "甲", second to "乙")
        return GatewayConflictReview(Uuid.parse(id), owner, snapshot, first, labels.keys,
            gatewayReviewRows(snapshot, owner, labels, first))
    }

    @Test fun exactDistinctRowsSurviveRestartAndRequireIndividualChecks() {
        val review = setup()
        val before = disk
        assertEquals(review.snapshot, open().conflict(id))
        assertEquals(listOf(first, second, third), review.snapshot.fingerprints)
        assertTrue(review.rows.first().contains("当前"))
        assertTrue(review.rows.last().contains("自行核实"))
        assertFalse(review.rows.toString().contains(first))
        assertFalse(review.fullyChecked(setOf(0, 1)))
        assertFalse(review.fullyChecked(setOf(0, 1, 3)))
        assertTrue(review.fullyChecked(setOf(2, 0, 1)))
        assertTrue(runCatching { store.clearAfterConfirmedIdle(id, first) }.isFailure)
        assertEquals(before, disk)
    }

    @Test fun legacyRemainderIsExplicitAndNeedsOriginalRoute() {
        val marker = java.util.UUID.nameUUIDFromBytes("orbis-gateway-scope-conflict:$id".toByteArray())
        disk = """{"version":1,"legacyMigrationDone":false,"pauses":{"$id":"scope_$first","$marker":"multiple_unconfirmed_scopes"}}"""
        val before = disk
        val original = checkNotNull(store.conflict(id))
        assertTrue(original.legacyRemainder)
        assertTrue(gatewayReviewRows(original, owner, emptyMap(), second).isEmpty())
        val rows = gatewayReviewRows(original, owner, mapOf(first to "甲"), second)
        assertTrue(rows.size == 2 && rows.last().contains("旧版"))
        assertEquals(before, disk)
        store.record(id, third, owner.toString())
        assertTrue(checkNotNull(open().conflict(id)).legacyRemainder)
        assertTrue(runCatching { store.clearReviewedConflict(original) }.isFailure)
    }

    @Test fun onlyExactGenerationMayClearOnlyThatWindow() {
        val review = setup()
        store.record(other, first, owner.toString())
        store.record(other, second, owner.toString())
        store.record(id, first, owner.toString())
        assertTrue(runCatching { store.clearReviewedConflict(review.snapshot) }.isFailure)
        val latest = checkNotNull(store.conflict(id))
        assertNotEquals(review.snapshot.revision, latest.revision)
        store.clearReviewedConflict(latest)
        assertEquals(GatewayRecoveryScopeSummary.NONE, open().summary(id))
        assertEquals(GatewayRecoveryScopeSummary.CONFLICT, open().summary(other))
        assertTrue(runCatching { store.clearReviewedConflict(latest) }.isFailure)
    }

    @Test fun assistantChangesNeverGrantReview() {
        val review = setup()
        val otherOwner = Uuid.parse(other)
        assertTrue(gatewayReviewRows(review.snapshot, otherOwner, mapOf(first to "甲"), first).isEmpty())
        store.record(id, second, other)
        val mixed = checkNotNull(store.conflict(id))
        assertTrue(gatewayReviewRows(mixed, owner, mapOf(first to "甲"), first).isEmpty())
        assertTrue(runCatching { store.clearReviewedConflict(mixed) }.isFailure)
    }

    @Test fun incompleteEvidenceAndFailedWritesRetainProtection() {
        val review = setup()
        refuse = true
        assertTrue(runCatching { store.clearReviewedConflict(review.snapshot) }.isFailure)
        assertEquals(GatewayRecoveryScopeSummary.UNAVAILABLE, store.summary(id))
        assertEquals(review.snapshot, open().conflict(id))
        disk = disk!!.replace("scope_$second","missing")
        assertTrue(runCatching { open().conflict(id) }.isFailure)
        assertEquals(GatewayRecoveryScopeSummary.CONFLICT, open().summary(id))
    }

    @Test fun everyRecognizedLaneAndCurrentLaneMustBeIdle() = runTest {
        val review = setup()
        val calls = mutableListOf<String>()
        assertTrue(reviewedGatewaysIdle(review, { true }) { calls += it; OrbisGatewayThreadState.IDLE })
        assertEquals(listOf(second, first), calls)
        for (state in OrbisGatewayThreadState.entries.filterNot { it == OrbisGatewayThreadState.IDLE }) {
            assertFalse(reviewedGatewaysIdle(review, { true }) { state })
        }
        assertFalse(reviewedGatewaysIdle(review, { true }) { kotlinx.coroutines.delay(6_000); OrbisGatewayThreadState.IDLE })
        var current = true
        assertFalse(reviewedGatewaysIdle(review, { current }) { current = false; OrbisGatewayThreadState.IDLE })
        assertEquals(review.snapshot, store.conflict(id))
    }

    @Test fun uncertainCommitInOneWindowDoesNotSuppressOtherOrigins() {
        refuse = true
        assertTrue(runCatching { store.record(id, first) }.isFailure)
        refuse = false
        store.record(other, second)
        assertEquals(GatewayRecoveryScopeStatus.MATCH, store.status(other, second))
        assertEquals(GatewayRecoveryScopeSummary.UNAVAILABLE, store.summary(id))
        assertTrue(runCatching { store.record(id, first) }.isFailure)
    }

    @Test fun legacyFirstAndNewOwnerMustBothMatch() {
        store.record(id, first)
        store.record(id, second, other)
        val snapshot = checkNotNull(open().conflict(id))
        assertTrue(gatewayReviewRows(snapshot, owner, mapOf(first to "甲"), first).isEmpty())
        assertTrue(gatewayReviewRows(snapshot, Uuid.parse(other), mapOf(second to "乙"), second).isEmpty())
        assertEquals(2, gatewayReviewRows(snapshot, Uuid.parse(other), mapOf(first to "甲"), first).size)
    }

    @Test fun transportRecoveryDoesNotMisreportIndependentHolds() {
        assertTrue(reviewedConflictResult(true, false).message.contains("队列仍暂停"))
        val both = reviewedConflictResult(true, true)
        assertTrue(both.message.contains("工具结果") && both.message.contains("队列仍暂停"))
        assertEquals(QueueRecoveryPhase.PENDING, both.phase)
        assertEquals(QueueRecoveryPhase.SUCCESS, reviewedConflictResult(false, false).phase)
    }

    @Test fun probeOutcomeIdentifiesMigratedOrUnsupportedHistoricalGatewayAndGuidesDisablingOldProvider() = runTest {
        val review = setup()
        val labels = mapOf(first to "新家 ST · main", second to "旧家 ST · old")

        val unreachableOld = reviewedGatewaysProbeOutcome(review, labels, { true }) { fp ->
            if (fp == second) OrbisGatewayThreadState.UNCONFIRMED else OrbisGatewayThreadState.IDLE
        }
        assertTrue(unreachableOld is ReviewedGatewayProbeOutcome.RouteNotIdle)
        val oldNotice = reviewedGatewayFailureNotice(unreachableOld)
        assertTrue(oldNotice.contains("旧家 ST · old"))
        assertTrue(oldNotice.contains("网络、地址、密钥"))
        assertTrue(oldNotice.contains("同一助手新建聊天"))
        assertFalse(oldNotice.contains("删除该旧服务商"))
        assertFalse(oldNotice.contains("关闭或删除"))
        assertFalse(oldNotice.contains(second))

        val unsupportedOld = reviewedGatewaysProbeOutcome(review, labels, { true }) { fp ->
            if (fp == second) OrbisGatewayThreadState.UNSUPPORTED else OrbisGatewayThreadState.IDLE
        }
        val unsupportedNotice = reviewedGatewayFailureNotice(unsupportedOld)
        assertTrue(unsupportedNotice.contains("旧家 ST · old"))
        assertTrue(unsupportedNotice.contains("保留当前模型"))
        assertFalse(unsupportedNotice.contains("删除该旧服务商"))

        val busyCurrent = reviewedGatewaysProbeOutcome(review, labels, { true }) { fp ->
            if (fp == first) OrbisGatewayThreadState.BUSY else OrbisGatewayThreadState.IDLE
        }
        assertTrue(reviewedGatewayFailureNotice(busyCurrent).contains("正在生成或收尾"))

        val unsupportedCurrent = reviewedGatewaysProbeOutcome(review, labels, { true }) { fp ->
            if (fp == first) OrbisGatewayThreadState.UNSUPPORTED else OrbisGatewayThreadState.IDLE
        }
        assertTrue(reviewedGatewayFailureNotice(unsupportedCurrent).contains("同一助手新建聊天"))
    }

    @Test fun unsupportedDirectRoutesCanBeExplicitlyAcknowledgedWhileRealStBusyOrUnconfirmedStillBlocks() = runTest {
        val review = setup()
        val labels = mapOf(first to "DeepSeek · deepseek-flash", second to "ST 网关 · 主模型")

        // 1. Without ack: ST IDLE + direct UNSUPPORTED returns UnsupportedRoutes (not RouteNotIdle).
        val firstPass = reviewedGatewaysProbeOutcome(review, labels, { true }) { fp ->
            if (fp == first) OrbisGatewayThreadState.UNSUPPORTED else OrbisGatewayThreadState.IDLE
        }
        assertTrue(firstPass is ReviewedGatewayProbeOutcome.UnsupportedRoutes)
        val routes = (firstPass as ReviewedGatewayProbeOutcome.UnsupportedRoutes).routes
        assertEquals(listOf(first), routes.map { it.fingerprint })
        assertTrue(routes.single().displayLabel().contains("DeepSeek · deepseek-flash"))
        assertFalse(routes.single().toString().contains(first))

        // 2. With exact fingerprint ack: ST IDLE + direct UNSUPPORTED succeeds as AllIdle.
        val ackPass = reviewedGatewaysProbeOutcome(
            review = review,
            labels = labels,
            stillOwner = { true },
            acknowledgedUnsupportedFingerprints = setOf(first),
        ) { fp ->
            if (fp == first) OrbisGatewayThreadState.UNSUPPORTED else OrbisGatewayThreadState.IDLE
        }
        assertEquals(ReviewedGatewayProbeOutcome.AllIdle, ackPass)

        // 3. Even WITH ack on direct route, if real ST gateway is BUSY or UNCONFIRMED, it MUST still block!
        for (hardBlocker in listOf(
            OrbisGatewayThreadState.BUSY,
            OrbisGatewayThreadState.OWNED_BUSY,
            OrbisGatewayThreadState.UNCONFIRMED,
        )) {
            val blocked = reviewedGatewaysProbeOutcome(
                review = review,
                labels = labels,
                stillOwner = { true },
                acknowledgedUnsupportedFingerprints = setOf(first),
            ) { fp ->
                if (fp == second) hardBlocker else OrbisGatewayThreadState.UNSUPPORTED
            }
            assertTrue("Expected RouteNotIdle for $hardBlocker", blocked is ReviewedGatewayProbeOutcome.RouteNotIdle)
            assertEquals(hardBlocker, (blocked as ReviewedGatewayProbeOutcome.RouteNotIdle).state)
        }

        // 4. Even if the acknowledged route itself returns BUSY/UNCONFIRMED on re-probe, ack MUST NOT bypass it!
        val changedToBusy = reviewedGatewaysProbeOutcome(
            review = review,
            labels = labels,
            stillOwner = { true },
            acknowledgedUnsupportedFingerprints = setOf(first),
        ) { fp ->
            if (fp == first) OrbisGatewayThreadState.BUSY else OrbisGatewayThreadState.IDLE
        }
        assertTrue(changedToBusy is ReviewedGatewayProbeOutcome.RouteNotIdle)
        assertEquals(OrbisGatewayThreadState.BUSY, (changedToBusy as ReviewedGatewayProbeOutcome.RouteNotIdle).state)

        // 5. If historical route is UNSUPPORTED and current route is BUSY, BUSY takes precedence over UnsupportedRoutes!
        val unsupportedThenBusy = reviewedGatewaysProbeOutcome(
            review = review,
            labels = labels,
            stillOwner = { true },
        ) { fp ->
            if (fp == second) OrbisGatewayThreadState.UNSUPPORTED else OrbisGatewayThreadState.BUSY
        }
        assertTrue(unsupportedThenBusy is ReviewedGatewayProbeOutcome.RouteNotIdle)
        assertEquals(OrbisGatewayThreadState.BUSY, (unsupportedThenBusy as ReviewedGatewayProbeOutcome.RouteNotIdle).state)

        // 6. Both routes UNSUPPORTED: requires ack for BOTH fingerprints; partial ack still returns remaining route.
        val bothUnsupported = reviewedGatewaysProbeOutcome(review, labels, { true }) {
            OrbisGatewayThreadState.UNSUPPORTED
        }
        assertTrue(bothUnsupported is ReviewedGatewayProbeOutcome.UnsupportedRoutes)
        assertEquals(setOf(first, second), (bothUnsupported as ReviewedGatewayProbeOutcome.UnsupportedRoutes).routes.map { it.fingerprint }.toSet())
        val partialAck = reviewedGatewaysProbeOutcome(
            review = review,
            labels = labels,
            stillOwner = { true },
            acknowledgedUnsupportedFingerprints = setOf(second),
        ) { OrbisGatewayThreadState.UNSUPPORTED }
        assertTrue(partialAck is ReviewedGatewayProbeOutcome.UnsupportedRoutes)
        assertEquals(listOf(first), (partialAck as ReviewedGatewayProbeOutcome.UnsupportedRoutes).routes.map { it.fingerprint })
        val fullAck = reviewedGatewaysProbeOutcome(
            review = review,
            labels = labels,
            stillOwner = { true },
            acknowledgedUnsupportedFingerprints = setOf(first, second),
        ) { OrbisGatewayThreadState.UNSUPPORTED }
        assertEquals(ReviewedGatewayProbeOutcome.AllIdle, fullAck)
    }

    @Test fun singleScopeSnapshotReadsSingleOnlyAndClearsCleanly() {
        val localStore = open()
        localStore.record(id, first, owner.toString())
        val single = checkNotNull(localStore.singleSnapshot(id))
        assertTrue(single.isSingleScope)
        assertEquals(listOf(first), single.fingerprints)
        assertNull(localStore.conflict(id))
        // Recording a second distinct route promotes to CONFLICT and invalidates singleSnapshot.
        localStore.record(id, second, owner.toString())
        assertNull(localStore.singleSnapshot(id))
        assertNotNull(localStore.conflict(id))
    }
}
