package me.rerere.rikkahub.data.orbis.body

import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.orbis.activities.ActivityStorage
import org.junit.Assert.*
import org.junit.Test

/** Seed valid near-capacity documents; exercise the real commit and reopen paths. */
class BodyCapacityBoundaryTest {
    private val clock = BodyClock("capacity-test", 0, 1_000_000)
    private val definition = BodyDefinition(
        listOf(BodyDimension("energy", "活力"), BodyDimension("bond", "熟悉度", "persistent")),
        listOf(BodyRule("rest", mapOf("energy" to 2.0, "bond" to 1.0)))
    )

    private class Memory(var text: String? = null) : ActivityStorage {
        var writes = 0
        override fun read() = text
        override fun write(text: String) { this.text = text; writes++ }
    }

    private fun active(): BodyState {
        val repo = BodyRepository(Memory()) { clock }
        repo.define(definition, 0, "draft")
        repo.activate(1, "activate")
        repo.setRunning(true)
        return repo.snapshot()
    }

    private fun store(state: BodyState): Memory {
        BodyRules.validate(state)
        val text = BodyRules.json.encodeToString(state)
        assertTrue("fixture must fit the production file cap", text.toByteArray().size <= BodyRules.MAX_BYTES)
        return Memory(text)
    }

    private fun unchanged(memory: Memory, repo: BodyRepository, before: BodyState, text: String?) {
        assertEquals(text, memory.text)
        assertEquals(0, memory.writes)
        assertEquals(before, repo.snapshot())
        assertEquals(before, BodyRepository(memory) { clock }.snapshot())
    }

    private fun fullLedger(state: BodyState): BodyState {
        // Place the newest receipt first: JSON object order is not a revision order.
        val receipts = state.receipts.toMutableMap()
        for (seq in 16000 downTo 1) {
            if (receipts.size == 16000) break
            receipts[seq.toString(16).padStart(64, '0')] = "${"a".repeat(64)}:$seq"
        }
        assertEquals(16000, receipts.size)
        return state.copy(receipts = receipts)
    }

    @Test fun fullReceiptLedgerResumesAutoAndAcceptsNewMessagesAcrossReopen() {
        val auto = definition.copy(triggerMode = "auto", rules = definition.rules.map { it.copy(keywords = listOf("休息")) })
        val paused = BodyState(revision = 19902, clock = clock,
            versions = (1..26).map { BodyVersion(it, clock.wallMs, auto) },
            auto = BodyAutoState(pausedByCooling = true, cooldownUntil = clock.wallMs - 1))
        val memory = store(fullLedger(paused))
        val repo = BodyRepository(memory) { clock }
        assertEquals(0, memory.writes)
        repo.setRunningFromTool("chat", true, 19902, "resume")
        val resumed = repo.snapshot()
        assertTrue(resumed.running)
        assertFalse(resumed.auto.pausedByCooling)
        assertEquals(paused.versions, resumed.versions)
        assertEquals(12_001, resumed.receipts.size)
        assertFalse(resumed.receipts.containsKey("1".padStart(64, '0')))
        assertEquals(19903L, repo.receiptSeq("resume"))
        val reopened = BodyRepository(memory) { clock }
        reopened.setRunningFromTool("chat", true, 19902, "resume")
        assertEquals(1, memory.writes)
        reopened.human("chat", "message1", "休息", false)
        val after = reopened.snapshot()
        assertEquals(51.0, after.snapshot.persistent.getValue("bond"), 0.0)
        assertEquals(1, after.logs.count { it.event == "rest" })
        val retry = BodyRepository(memory) { clock }
        retry.human("fork", "message1", "休息", false)
        assertEquals(after, retry.snapshot())
        assertEquals(2, memory.writes)
    }

    @Test fun fullReceiptLedgerPreservesRecentRetriesAndRejectsConflictsBeforeAndAfterRollover() {
        val original = BodyRepository(store(active().copy(revision = 19901))) { clock }
        original.event("chat", "rest", 0, true, "already-committed")
        val before = fullLedger(original.snapshot())
        val memory = store(before); val text = memory.text
        val repo = BodyRepository(memory) { clock }
        repo.event("chat", "rest", 0, true, "already-committed")
        unchanged(memory, repo, before, text)
        repo.event("chat", "rest", 0, true, "new-event")
        val reopened = BodyRepository(memory) { clock }
        reopened.event("chat", "rest", 0, true, "already-committed")
        reopened.event("chat", "rest", 0, true, "new-event")
        val error = assertThrows(IllegalArgumentException::class.java) {
            reopened.event("chat", "rest", 1, true, "already-committed")
        }
        assertEquals("body_replay_conflict", error.message)
        assertEquals(1, memory.writes)
        assertEquals(19902L, reopened.receiptSeq("already-committed"))
        assertEquals(19903L, reopened.receiptSeq("new-event"))
        assertEquals(before.logs, reopened.snapshot().logs.dropLast(1))
        assertEquals(52.0, reopened.snapshot().snapshot.persistent.getValue("bond"), 0.0)
    }

    @Test fun fullReceiptLedgerCompactsOnlyWithASuccessfulWrite() {
        val before = fullLedger(active().copy(revision = 19902))
        val memory = store(before)
        val storage = object : ActivityStorage {
            override fun read() = memory.read()
            override fun write(text: String) = throw java.io.IOException("storage unavailable")
        }
        val repo = BodyRepository(storage) { clock }
        assertThrows(java.io.IOException::class.java) {
            repo.setRunningFromTool("chat", false, before.revision, "pause")
        }
        assertEquals(before, repo.snapshot())
        val reopened = BodyRepository(memory) { clock }
        assertEquals(before, reopened.snapshot())
        reopened.setRunningFromTool("chat", false, before.revision, "pause")
        assertFalse(reopened.snapshot().running)
        val paused = fullLedger(reopened.snapshot())
        val draftMemory = store(paused)
        BodyRepository(draftMemory) { clock }.define(definition, paused.revision, "new-draft")
        val saved = BodyRepository(draftMemory) { clock }.snapshot()
        assertEquals(definition, saved.draft)
        assertEquals(paused.versions, saved.versions)
        assertEquals(paused.revision + 1, saved.revision)
    }

    @Test fun fullSessionMapEvictsOldestWindowWithoutCorruptingSharedStateAndRawApplyStillGuardsCap() {
        val initial = active()
        val before = initial.copy(
            snapshot = initial.snapshot.copy(
                sessions = (0 until 128).associate { "chat$it" to BodySession() },
            ),
            timeline = BodyTimeline(
                at = clock.wallMs,
                humanAt = (0 until 128).associate { "chat$it" to (clock.wallMs - (128 - it) * 1000L) },
                sharedHumanAt = clock.wallMs,
            ),
        )
        // Low-level BodyRules.apply still guards the 128 invariant directly when called without eviction.
        val rawError = assertThrows(IllegalArgumentException::class.java) {
            BodyRules.apply(before.snapshot, "new-window", definition, emptyMap())
        }
        assertEquals("body_session_limit", rawError.message)

        // Repository writes automatically evict the least-recently-active session (chat0) so new windows never deadlock.
        val memory = store(before)
        val repo = BodyRepository(memory) { clock }
        repo.event("new-window", "rest", 0, true, "admitted-129th")
        val reopened = BodyRepository(memory) { clock }.snapshot()
        assertEquals(128, reopened.snapshot.sessions.size)
        assertTrue((reopened.timeline?.humanAt?.size ?: 0) <= 128)
        assertFalse(reopened.snapshot.sessions.containsKey("chat0"))
        assertTrue(reopened.snapshot.sessions.containsKey("new-window"))
        assertTrue(reopened.snapshot.sessions.containsKey("chat127"))
        assertEquals(51.0, reopened.snapshot.persistent.getValue("bond"), 0.0)
        assertEquals(52.0, reopened.snapshot.sessions.getValue("new-window").values.getValue("energy"), 0.0)
    }

    @Test fun fullVersionHistoryPreservesDraftAndActiveDefinitionOnRefusal() {
        val before = BodyState(revision = 128, clock = clock, draft = definition,
            versions = (1..64).map { BodyVersion(it, clock.wallMs, definition) })
        val memory = store(before); val text = memory.text
        val repo = BodyRepository(memory) { clock }
        val error = assertThrows(IllegalArgumentException::class.java) { repo.activate(128, "version65") }
        assertEquals("body_version_limit", error.message)
        unchanged(memory, repo, before, text)
    }

    @Test fun logRolloverKeepsMaterializedStateAndRetryReceiptAcrossReopen() {
        val before = active().copy(revision = 2000, logs = (1L..2000L).map {
            BodyLog(it, clock.wallMs, 1, "chat", "rest")
        })
        val memory = store(before)
        val repo = BodyRepository(memory) { clock }
        repo.event("chat", "rest", 0, true, "after-log-cap")
        val reopened = BodyRepository(memory) { clock }
        val after = reopened.snapshot(); val text = memory.text; val writes = memory.writes
        assertEquals(2001L, after.revision)
        assertEquals(1L, after.checkpointSeq)
        assertEquals((2L..2001L).toList(), after.logs.map { it.seq })
        assertEquals(51.0, after.snapshot.persistent.getValue("bond"), 0.0)
        assertEquals(2001L, reopened.receiptSeq("after-log-cap"))
        reopened.event("chat", "rest", 0, true, "after-log-cap")
        assertEquals(text, memory.text); assertEquals(writes, memory.writes)
        assertEquals(after, reopened.snapshot())
    }

    @Test fun utf8FileCapRejectsWholeDraftWithoutPublishingOrOverwriting() {
        val large = BodyDefinition(
            dimensions = (0 until 16).map { BodyDimension("dimension$it", "状态$it") },
            rules = (0 until 64).map { rule -> BodyRule("event$rule",
                (0 until 16).associate { "dimension$it" to 1.0 },
                (0 until 8).map { "字".repeat(63) + it.toString() }) })
        BodyRules.validate(large)
        val before = (1..64).map { count ->
            BodyState(revision = count.toLong(), clock = clock,
                versions = (1..count).map { BodyVersion(it, clock.wallMs, large) })
        }.first { state ->
            BodyRules.json.encodeToString(state).toByteArray().size <= BodyRules.MAX_BYTES &&
                BodyRules.json.encodeToString(state.copy(draft = large)).toByteArray().size > BodyRules.MAX_BYTES
        }
        val memory = store(before); val text = memory.text
        val repo = BodyRepository(memory) { clock }
        val error = assertThrows(IllegalArgumentException::class.java) {
            repo.define(large, before.revision, "too-large-draft")
        }
        assertEquals("body_storage_limit", error.message)
        unchanged(memory, repo, before, text)
    }
}
