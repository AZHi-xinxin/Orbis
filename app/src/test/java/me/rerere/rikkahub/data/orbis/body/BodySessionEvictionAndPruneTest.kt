package me.rerere.rikkahub.data.orbis.body

import kotlinx.serialization.encodeToString
import me.rerere.rikkahub.data.orbis.activities.ActivityStorage
import org.junit.Assert.*
import org.junit.Test

class BodySessionEvictionAndPruneTest {
    private var nowMs = 10_000_000L
    private fun clock() = BodyClock("eviction-test", 0, nowMs)

    private val autoDefinition = BodyDefinition(
        dimensions = listOf(
            BodyDimension("warmth", "暖意", scope = "session"),
            BodyDimension("bond", "亲密", scope = "persistent"),
        ),
        rules = listOf(
            BodyRule("sweet", mapOf("warmth" to 6.0, "bond" to 2.0), keywords = listOf("抱抱")),
        ),
        triggerMode = "auto",
    )

    private class Memory(var text: String? = null) : ActivityStorage {
        var writes = 0
        override fun read() = text
        override fun write(text: String) {
            this.text = text
            writes++
        }
    }

    private fun seedFullAutoState(): Pair<Memory, BodyRepository> {
        val baseMem = Memory()
        val setup = BodyRepository(baseMem, ::clock)
        setup.define(autoDefinition, 0, "def")
        setup.activate(1, "act")
        setup.setRunning(true)
        val base = setup.snapshot()

        // Seed 128 sessions + 128 timeline.humanAt + 128 injectionBaselines, where chat0 is oldest and chat127 is newest.
        val sessions = (0 until 128).associate { i -> "chat$i" to BodySession(visible = true) }
        val humanAt = (0 until 128).associate { i -> "chat$i" to (nowMs - (128 - i) * 60_000L) }
        val baselines = (0 until 128).associate { i ->
            "chat$i" to BodyInjectionBaseline(seq = base.revision, bodyVersion = 1, values = mapOf("warmth" to 50.0, "bond" to 50.0))
        }
        val seeded = base.copy(
            snapshot = base.snapshot.copy(sessions = sessions),
            timeline = BodyTimeline(at = nowMs, humanAt = humanAt, sharedHumanAt = nowMs),
            injectionBaselines = baselines,
        )
        BodyRules.validate(seeded)
        val mem = Memory(BodyRules.json.encodeToString(seeded))
        return mem to BodyRepository(mem, ::clock)
    }

    @Test
    fun autoHumanSharePrivateAndSelfReportWorkPast128WindowsWithoutDeadlock() {
        val (mem, repo) = seedFullAutoState()
        val revBefore = repo.snapshot().revision

        // 1) 129th window calls sharePrivate (exact failure scenario reported by community user)
        repo.sharePrivate("win129", shared = true, expected = revBefore, key = "share-129")
        val afterShare = repo.snapshot()
        assertEquals(128, afterShare.snapshot.sessions.size)
        assertTrue(afterShare.snapshot.sessions.getValue("win129").privateShared)
        assertFalse("oldest window chat0 should be evicted first", "chat0" in afterShare.snapshot.sessions)
        assertTrue("recent window chat127 must remain", "chat127" in afterShare.snapshot.sessions)

        // 2) 129th window receives human auto keyword ("抱抱") and updates both persistent + session dims & revision
        nowMs += 5_000L
        repo.human("win129", "msg129", "抱抱你", keywordsEnabled = true)
        val afterHuman = repo.snapshot()
        assertEquals(128, afterHuman.snapshot.sessions.size)
        assertTrue((afterHuman.timeline?.humanAt?.size ?: 0) <= 128)
        assertTrue(afterHuman.injectionBaselines.size <= 128)
        assertTrue(afterHuman.snapshot.persistent.getValue("bond") > 50.0)
        assertTrue(afterHuman.snapshot.sessions.getValue("win129").values.getValue("warmth") > 50.0)

        // 3) 130th window calls selfReport, evicting chat1 next
        nowMs += 5_000L
        repo.selfReport("win130", "感觉很安心", key = "self-130")
        val afterSelf = BodyRepository(mem, ::clock).snapshot()
        assertEquals(128, afterSelf.snapshot.sessions.size)
        assertEquals("感觉很安心", afterSelf.snapshot.sessions.getValue("win130").selfReport)
        assertFalse("chat1" in afterSelf.snapshot.sessions)
        assertTrue("win129" in afterSelf.snapshot.sessions)
    }

    @Test
    fun pruneConversationRemovesSlotAcrossAllBoundedMapsAndIsNoOpWhenAbsent() {
        val (mem, repo) = seedFullAutoState()
        val writesBefore = mem.writes

        // Pruning a non-existent conversation performs zero writes.
        assertFalse(repo.pruneConversation("nonexistent"))
        assertEquals(writesBefore, mem.writes)

        // Pruning an existing conversation frees one slot across sessions, humanAt, and injectionBaselines.
        assertTrue(repo.pruneConversation("chat42"))
        assertEquals(writesBefore + 1, mem.writes)
        val reopened = BodyRepository(mem, ::clock).snapshot()
        assertEquals(127, reopened.snapshot.sessions.size)
        assertFalse("chat42" in reopened.snapshot.sessions)
        assertFalse(reopened.timeline?.humanAt?.containsKey("chat42") == true)
        assertFalse("chat42" in reopened.injectionBaselines)
        assertTrue("chat0" in reopened.snapshot.sessions)
        assertTrue("chat127" in reopened.snapshot.sessions)
    }
}
