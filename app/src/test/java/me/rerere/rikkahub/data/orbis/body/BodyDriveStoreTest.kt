package me.rerere.rikkahub.data.orbis.body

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
}
