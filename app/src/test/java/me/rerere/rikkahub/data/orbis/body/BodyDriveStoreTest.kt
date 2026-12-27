package me.rerere.rikkahub.data.orbis.body

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class BodyDriveStoreTest {
    private val owner = UUID.randomUUID().toString()
    private val window = UUID.randomUUID().toString()
    private val definition = BodyDefinition(dimensions = listOf(BodyDimension("test", "Synthetic", min = 0.0, max = 100.0)))
    private fun rule() = BodyDriveRule(UUID.randomUUID().toString(), owner, window, "test", 60.0, "Synthetic private reminder")
    @Test fun quietIsTerminalUntilResetAndRestartNeverReplays() {
        var disk: String? = null
        val store = BodyDriveStore({disk},{disk=it})
        val r = store.put(rule(), 0, definition)
        assertNull(store.reserve(r.id, 59.0, 1000))
        val claim = store.reserve(r.id, 60.0, 1001)!!
        assertTrue(store.finish(claim, "quiet"))
        assertFalse(store.finish(claim, "continue"))
        val reopened = BodyDriveStore({disk},{disk=it}).also { it.recover() }
        assertNull(reopened.reserve(r.id, 100.0, 99999999))
        assertEquals("quiet", reopened.get(r.id)!!.outcome)
        reopened.reserve(r.id, 59.0, 99999999)
        assertNotNull(reopened.reserve(r.id, 61.0, 100000000))
    }
    @Test fun unknownDecisionIsNotRetriedAndBelowUsesInclusiveThreshold() {
        var disk: String? = null
        val store = BodyDriveStore({disk},{disk=it})
        val r = store.put(rule().copy(direction="below"), 0, definition)
        assertNull(store.reserve(r.id, 61.0, 1000))
        assertNotNull(store.reserve(r.id, 60.0, 1001))
        val reopened = BodyDriveStore({disk},{disk=it}).also { it.recover() }
        assertEquals("unknown", reopened.get(r.id)!!.outcome)
        assertNull(reopened.reserve(r.id, 0.0, 10000000))
    }
    @Test fun explicitCooldownHonorsIntervalAndClockRollback() {
        var disk: String? = null
        val s = BodyDriveStore({disk},{disk=it})
        val r = s.put(rule().copy(rearm="after_cooldown",cooldownMinutes=5), 0, definition)
        s.reserve(r.id, 70.0, 400000)!!.let { s.finish(it,"quiet") }
        assertNull(s.reserve(r.id, 70.0, 200000))
        assertNull(s.reserve(r.id, 70.0, 699999))
        assertNotNull(s.reserve(r.id, 70.0, 700000))
    }
    @Test fun editedDeletedAndWrongOwnerRulesInvalidateOldClaims() {
        var disk: String? = null
        val s = BodyDriveStore({disk},{disk=it})
        val r = s.put(rule(),0,definition)
        val old = s.reserve(r.id,70.0,1000)!!
        assertThrows(IllegalArgumentException::class.java) { s.put(r.copy(assistantId=UUID.randomUUID().toString()),1,definition) }
        val edited = s.put(r.copy(threshold=80.0),1,definition)
        assertFalse(s.finish(old,"continue"))
        assertNull(s.reserve(r.id,70.0,2000))
        assertThrows(IllegalArgumentException::class.java) { s.delete(r.id,owner,UUID.randomUUID().toString(),2) }
        s.delete(edited.id,owner,window,2)
        assertTrue(s.snapshot().rules.isEmpty())
    }
    @Test fun committedButUnconfirmedClaimCannotBeRepeated() {
        var disk: String? = null
        var fail = false
        val s = BodyDriveStore({disk},{disk=it;if(fail) error("disk uncertainty")})
        val r=s.put(rule(),0,definition)
        fail=true
        assertThrows(IllegalStateException::class.java) { s.reserve(r.id,70.0,1000) }
        fail=false
        assertNull(s.reserve(r.id,70.0,2000))
        assertEquals("checking",s.get(r.id)!!.outcome)
    }
    @Test fun simultaneousRulesShareOneDurableOccurrenceAndFinishTogether() {
        var disk: String? = null
        var writes = 0
        val s = BodyDriveStore({ disk }, { disk = it; writes++ })
        val first = s.put(rule(), 0, definition)
        val second = s.put(rule(), 1, definition)
        val before = writes
        val claims = s.reserveBatch(listOf(first, second), mapOf("test" to 70.0), 1000)
        assertEquals(2, claims.size)
        assertEquals(1, claims.map { it.eventId }.distinct().size)
        assertEquals(before + 1, writes)
        val persisted = BodyDriveStore({ disk }, { disk = it }).snapshot().rules
        assertTrue(persisted.all { it.outcome == "checking" && !it.armed })
        assertTrue(s.finishBatch(claims, "quiet"))
        assertTrue(s.snapshot().rules.all { it.outcome == "quiet" })
        assertTrue(s.reserveBatch(s.snapshot().rules, mapOf("test" to 90.0), 100000).isEmpty())
    }
    @Test fun editingOneBatchMemberCancelsRemainingDecisionWithoutUndoingEdit() {
        var disk: String? = null
        val s = BodyDriveStore({ disk }, { disk = it })
        val first = s.put(rule(), 0, definition)
        val second = s.put(rule(), 1, definition)
        val claims = s.reserveBatch(listOf(first, second), mapOf("test" to 70.0), 1000)
        val edited = s.put(first.copy(threshold = 80.0), 2, definition)
        assertFalse(s.finishBatch(claims, "continue"))
        assertFalse(s.finishBatch(claims, "changed"))
        assertEquals(edited, s.get(first.id))
        assertEquals("changed", s.get(second.id)!!.outcome)
        val next = s.put(rule(), 3, definition)
        val batch = s.reserveBatch(s.snapshot().rules, mapOf("test" to 70.0), 2000)
        assertEquals(listOf(next.id), batch.map { it.id })
    }
    @Test fun uncertainBatchWriteNeverReplaysAndDifferentWindowsCannotMerge() {
        var disk: String? = null
        var fail = false
        val s = BodyDriveStore({ disk }, { disk = it; if (fail) error("lost persistence acknowledgement") })
        val first = s.put(rule(), 0, definition)
        val second = s.put(rule(), 1, definition)
        val other = s.put(rule().copy(conversationId = UUID.randomUUID().toString()), 2, definition)
        assertThrows(IllegalArgumentException::class.java) {
            s.reserveBatch(listOf(first, other), mapOf("test" to 70.0), 1000)
        }
        fail = true
        assertThrows(IllegalStateException::class.java) {
            s.reserveBatch(listOf(first, second), mapOf("test" to 70.0), 1000)
        }
        fail = false
        assertTrue(s.reserveBatch(listOf(first, second), mapOf("test" to 70.0), 2000).isEmpty())
        s.recover()
        assertEquals("unknown", s.get(first.id)!!.outcome)
        assertEquals("unknown", s.get(second.id)!!.outcome)
        assertTrue(s.get(other.id)!!.armed)
    }

    @Test fun mutuallyExclusiveRangesStopLowerTiersFiringDuringGradualRise() {
        var disk: String? = null
        val s = BodyDriveStore({ disk }, { disk = it })
        val low = s.put(rule().copy(threshold = 50.0, upperThreshold = 66.0, rearm = "after_cooldown", cooldownMinutes = 5, prompt = "低档"), 0, definition)
        val mid = s.put(rule().copy(threshold = 66.0, upperThreshold = 81.0, rearm = "after_cooldown", cooldownMinutes = 5, prompt = "中档"), 1, definition)
        val high = s.put(rule().copy(threshold = 81.0, upperThreshold = 100.0, upperInclusive = true, rearm = "after_cooldown", cooldownMinutes = 5, prompt = "高档"), 2, definition)
        val all = listOf(low, mid, high)

        // Gradual rise: 56 -> only low fires
        val at56 = s.reserveBatch(all, mapOf("test" to 56.0), 1_000_000L)
        assertEquals(listOf(low.id), at56.map { it.id })
        assertTrue(s.finishBatch(at56, "quiet"))

        // Boundary 66.0 belongs strictly to mid [66, 81), NOT low [50, 66)
        assertFalse(s.get(low.id)!!.matches(66.0))
        assertTrue(s.get(mid.id)!!.matches(66.0))

        // After cooldown (10 min later), value rises to 78 -> ONLY mid fires; low stays silent
        val at78 = s.reserveBatch(s.snapshot().rules, mapOf("test" to 78.0), 1_600_000L)
        assertEquals(listOf(mid.id), at78.map { it.id })
        assertTrue(s.finishBatch(at78, "quiet"))

        // After another cooldown (10 min later), value rises to 95 -> ONLY high fires; neither low nor mid fires
        val at95 = s.reserveBatch(s.snapshot().rules, mapOf("test" to 95.0), 2_200_000L)
        assertEquals(listOf(high.id), at95.map { it.id })
        assertTrue(s.finishBatch(at95, "quiet"))

        // Closed upper bound [81, 100] matches 100.0 after cooldown
        val at100 = s.reserveBatch(s.snapshot().rules, mapOf("test" to 100.0), 2_800_000L)
        assertEquals(listOf(high.id), at100.map { it.id })
        assertTrue(s.finishBatch(at100, "quiet"))

        // Value cools back into low range [50, 66) -> low fires again cleanly
        val backTo60 = s.reserveBatch(s.snapshot().rules, mapOf("test" to 60.0), 3_400_000L)
        assertEquals(listOf(low.id), backTo60.map { it.id })
    }

    @Test fun rangeRuleRearmsWhenLeavingUpperBoundUnderAfterReset() {
        var disk: String? = null
        val s = BodyDriveStore({ disk }, { disk = it })
        val low = s.put(rule().copy(threshold = 50.0, upperThreshold = 66.0, rearm = "after_reset"), 0, definition)
        val first = s.reserve(low.id, 56.0, 1000L)!!
        assertTrue(s.finish(first, "quiet"))
        // Still inside [50, 66) -> stays disarmed
        assertNull(s.reserve(low.id, 62.0, 2000L))
        // Leaves upper bound at 70.0 -> rearms
        assertNull(s.reserve(low.id, 70.0, 3000L))
        assertTrue(s.get(low.id)!!.armed)
        // Returns into [50, 66) -> fires again
        assertNotNull(s.reserve(low.id, 60.0, 4000L))
    }

    @Test fun invalidUpperThresholdConfigurationsAreRejectedAndLegacyJsonDeserializes() {
        var disk: String? = null
        val s = BodyDriveStore({ disk }, { disk = it })
        for (invalid in listOf(
            rule().copy(threshold = 60.0, upperThreshold = 60.0),
            rule().copy(threshold = 60.0, upperThreshold = 50.0),
            rule().copy(threshold = 60.0, upperThreshold = 101.0),
            rule().copy(threshold = 60.0, upperThreshold = Double.NaN),
            rule().copy(threshold = 60.0, upperThreshold = Double.POSITIVE_INFINITY),
            rule().copy(direction = "below", threshold = 60.0, upperThreshold = 80.0),
            rule().copy(threshold = 60.0, upperThreshold = null, upperInclusive = true),
        )) {
            assertThrows(IllegalArgumentException::class.java) { s.put(invalid, 0, definition) }
        }
        assertTrue(s.snapshot().rules.isEmpty())

        // Legacy persisted JSON lacking upperThreshold and upperInclusive remains 100% readable
        val id = UUID.randomUUID().toString()
        val legacyJson = """{"schema":1,"revision":1,"rules":[{"id":"$id","assistantId":"$owner","conversationId":"$window","dimension":"test","threshold":60.0,"prompt":"legacy","direction":"above","cooldownMinutes":0,"rearm":"after_reset","enabled":true,"revision":1,"armed":true,"lastFiredAt":null,"eventId":null,"outcome":null}]}"""
        val reopened = BodyDriveStore({ legacyJson }, { disk = it })
        val loaded = reopened.get(id)!!
        assertNull(loaded.upperThreshold)
        assertFalse(loaded.upperInclusive)
        assertTrue(loaded.matches(60.0))
        assertTrue(loaded.matches(100.0))
        assertFalse(loaded.matches(59.9))
    }

    @Test fun driveSetJsonSpecParsesOptionalUpperThresholdAndRejectsBadTypes() {
        val defaultId = UUID.randomUUID().toString()
        val withRange = parseBodyDriveRule(
            Json.parseToJsonElement("""{"dimension":"test","threshold":50,"upperThreshold":66,"upperInclusive":true,"prompt":"低档"}""").jsonObject,
            owner, window, defaultId,
        )
        assertEquals(50.0, withRange.threshold, 0.0)
        assertEquals(66.0, withRange.upperThreshold!!, 0.0)
        assertTrue(withRange.upperInclusive)

        val cleared = parseBodyDriveRule(
            Json.parseToJsonElement("""{"dimension":"test","threshold":81,"upperThreshold":null,"prompt":"高档"}""").jsonObject,
            owner, window, defaultId,
        )
        assertNull(cleared.upperThreshold)
        assertFalse(cleared.upperInclusive)

        for (bad in listOf(
            """{"dimension":"test","threshold":50,"upperThreshold":"66","prompt":"x"}""",
            """{"dimension":"test","threshold":50,"upperThreshold":[66],"prompt":"x"}""",
            """{"dimension":"test","threshold":50,"upperThreshold":66,"upperInclusive":"true","prompt":"x"}""",
            """{"dimension":"test","threshold":50,"unknownField":1,"prompt":"x"}""",
        )) {
            assertThrows(RuntimeException::class.java) {
                parseBodyDriveRule(Json.parseToJsonElement(bad).jsonObject, owner, window, defaultId)
            }
        }
    }

    @Test fun deferBatchForReasoningRestoresAfterResetRuleAndTransitionPolicyMatchesSpec() {
        var disk: String? = null
        val store = BodyDriveStore({ disk }, { disk = it })
        val rule = store.put(rule().copy(rearm = "after_reset"), 0, definition)
        val preSnapshots = mapOf(rule.id to rule)
        val claims = store.reserveBatch(listOf(rule), mapOf("test" to 75.0), 10_000L)
        assertEquals(1, claims.size)
        assertFalse(store.get(rule.id)!!.armed)
        assertEquals("checking", store.get(rule.id)!!.outcome)

        // Deferring solely due to reasoning optimization BEFORE any commit restores armed=true and clears eventId/outcome!
        assertTrue(store.deferBatchForReasoning(claims, preSnapshots))
        val restored = store.get(rule.id)!!
        assertTrue(restored.armed)
        assertNull(restored.lastFiredAt)
        assertNull(restored.eventId)
        assertNull(restored.outcome)

        // Reopen from disk -> same high value 75.0 MUST fire cleanly after optimization ends!
        val reopened = BodyDriveStore({ disk }, { disk = it })
        val secondClaims = reopened.reserveBatch(reopened.snapshot().rules, mapOf("test" to 75.0), 20_000L)
        assertEquals(1, secondClaims.size)
        // Once finalized (e.g. "continue" or "quiet"), deferBatchForReasoning MUST refuse (never allow replay!).
        assertTrue(reopened.finishBatch(secondClaims, "continue"))
        assertFalse(reopened.deferBatchForReasoning(secondClaims, preSnapshots))

        // Transition policy verification:
        assertEquals(
            BodyDriveReasoningAction.DEFER_BEFORE_COMMIT,
            evaluateBodyDriveReasoningTransition(
                ruleValid = true, nonReasoningPermitted = true,
                snapshotChanged = true, onlyReasoningEdited = true,
                reasoningOptimizationRunning = true, reasoningOptimizationOccurred = true,
                choice = me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.PAT,
            ),
        )
        assertEquals(
            BodyDriveReasoningAction.PROCEED,
            evaluateBodyDriveReasoningTransition(
                ruleValid = true, nonReasoningPermitted = true,
                snapshotChanged = true, onlyReasoningEdited = true,
                reasoningOptimizationRunning = true, reasoningOptimizationOccurred = true,
                choice = me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.CONTINUE,
            ),
        )
        assertEquals(
            BodyDriveReasoningAction.PROCEED,
            evaluateBodyDriveReasoningTransition(
                ruleValid = true, nonReasoningPermitted = true,
                snapshotChanged = true, onlyReasoningEdited = true,
                reasoningOptimizationRunning = false, reasoningOptimizationOccurred = true,
                choice = me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.PAT,
            ),
        )
        assertEquals(
            BodyDriveReasoningAction.ABORT_CHANGED,
            evaluateBodyDriveReasoningTransition(
                ruleValid = true, nonReasoningPermitted = true,
                snapshotChanged = true, onlyReasoningEdited = false,
                reasoningOptimizationRunning = false, reasoningOptimizationOccurred = true,
                choice = me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.CONTINUE,
            ),
        )
        assertEquals(
            BodyDriveReasoningAction.ABORT_CHANGED,
            evaluateBodyDriveReasoningTransition(
                ruleValid = true, nonReasoningPermitted = true,
                snapshotChanged = true, onlyReasoningEdited = true,
                reasoningOptimizationRunning = false, reasoningOptimizationOccurred = false,
                choice = me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.PAT,
            ),
        )
        assertEquals(
            BodyDriveReasoningAction.ABORT_CHANGED,
            evaluateBodyDriveReasoningTransition(
                ruleValid = false, nonReasoningPermitted = true,
                snapshotChanged = false, onlyReasoningEdited = true,
                reasoningOptimizationRunning = false, reasoningOptimizationOccurred = true,
                choice = me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.CONTINUE,
            ),
        )
    }
}
