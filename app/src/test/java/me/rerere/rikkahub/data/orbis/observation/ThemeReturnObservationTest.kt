package me.rerere.rikkahub.data.orbis.observation

import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationInputSnapshot
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ThemeReturnObservationTest {
    @get:Rule val temporary = TemporaryFolder()
    private val owner = UUID.randomUUID().toString()
    private val window = UUID.randomUUID().toString()
    private fun queue() = ThemeReturnObservationQueue(File(temporary.root, "queue"))

    @Test fun trustedPlatformDirectoryAliasWorksButQueueAndLeafLinksRemainRejected() {
        val platformBase = temporary.newFolder("real-platform-base").canonicalFile
        val alias = File(temporary.root, "platform-alias")
        val queueLinkBase = temporary.newFolder("queue-link-base").canonicalFile
        val leafLinkBase = temporary.newFolder("leaf-link-base").canonicalFile
        val outside = temporary.newFolder("outside").canonicalFile
        val queueLink = File(queueLinkBase, "orbis-observation-ui")
        val leafRoot = themeReturnObservationDirectory(leafLinkBase).apply { mkdirs() }
        val leafLink = File(leafRoot, "theme-return.json")
        val outsideFile = File(outside, "unchanged.json").apply { writeText("untouched") }
        try {
            Files.createSymbolicLink(alias.toPath(), platformBase.toPath())
            val normalized = themeReturnObservationDirectory(alias)
            assertEquals(File(platformBase, "orbis-observation-ui"), normalized)
            val queue = ThemeReturnObservationQueue(normalized)
            queue.initializeConsent(true)
            assertTrue(queue.record(owner, window))
            assertEquals(THEME_RETURN_OBSERVATION,
                ThemeReturnObservationQueue(themeReturnObservationDirectory(alias)).claim(owner, window, true)!!.notice)

            Files.createSymbolicLink(queueLink.toPath(), outside.toPath())
            assertEquals("observation_queue_path_changed", assertThrows(IllegalStateException::class.java) {
                ThemeReturnObservationQueue(themeReturnObservationDirectory(queueLinkBase)).initializeConsent(true)
            }.message)
            assertFalse(File(outside, "theme-return.json").exists())

            Files.createSymbolicLink(leafLink.toPath(), outsideFile.toPath())
            assertEquals("observation_queue_path_changed", assertThrows(IllegalStateException::class.java) {
                ThemeReturnObservationQueue(leafRoot).initializeConsent(true)
            }.message)
            assertEquals("untouched", outsideFile.readText())
        } finally {
            Files.deleteIfExists(alias.toPath())
            Files.deleteIfExists(queueLink.toPath())
            Files.deleteIfExists(leafLink.toPath())
        }
    }

    @Test fun pendingEventSurvivesReopenAndOnlyItsOwnerHumanWindowCanConsumeOnce() {
        val queue = queue()
        assertFalse(queue.record(owner, window))
        queue.initializeConsent(true)
        assertTrue(queue.record(owner, window))
        val reopened = queue()
        assertNull(reopened.claim(UUID.randomUUID().toString(), window, true)!!.notice)
        assertNull(reopened.claim(owner, UUID.randomUUID().toString(), true)!!.notice)
        assertNull(reopened.claim(owner, window, false)!!.notice)
        val claimed = reopened.claim(owner, window, true)!!
        assertEquals(THEME_RETURN_OBSERVATION, claimed.notice)
        assertNotNull(claimed.eventId)
        assertNull(queue().claim(owner, window, true)!!.notice)
    }

    @Test fun offClearsPendingAndDelayedOldSettingsOrLateClickCannotReopenIt() {
        val queue = queue()
        queue.initializeConsent(true, 8)
        val oldEpoch = queue.enabledEpoch()!!
        assertTrue(queue.record(owner, window))
        queue.synchronizeConsent(false, 9)
        queue.synchronizeConsent(true, 8) // Delayed DataStore emission from before the human toggle.
        assertNull(queue().enabledEpoch())
        assertFalse(queue.record(owner, window))
        queue.initializeConsent(true, 8) // Runtime initialization is not a new consent grant.
        assertNull(queue.enabledEpoch())
        queue.synchronizeConsent(true, 10)
        assertNull(queue.enabledEpoch(8))
        assertNull(queue.claim(owner, window, true, settingsRevision = 8))
        assertFalse(queue.record(owner, window, expectedEpoch = oldEpoch))
        assertFalse(queue.isCurrent(oldEpoch))
        assertNull(queue().claim(owner, window, true)!!.notice)
        assertTrue(queue.record(owner, window, expectedEpoch = queue.enabledEpoch()))
        assertEquals(THEME_RETURN_OBSERVATION, queue.claim(owner, window, true)!!.notice)
    }

    @Test fun newestClickIsBoundedAndInvalidOwnerPathsAreRejected() {
        val queue = queue()
        queue.initializeConsent(true)
        repeat(3) { assertTrue(queue.record(owner, window)) }
        assertNotNull(queue.claim(owner, window, true)!!.eventId)
        assertNull(queue.claim(owner, window, true)!!.eventId)
        assertThrows(IllegalArgumentException::class.java) { queue.record("../other", window) }
        assertThrows(IllegalArgumentException::class.java) { queue.claim(owner, "", true) }
    }

    @Test fun newerSameConsentSnapshotBlocksAnOlderOppositeSnapshot() {
        val queue = queue()
        queue.initializeConsent(true, 1)
        queue.record(owner, window)
        queue.synchronizeConsent(true, 10)
        queue.synchronizeConsent(false, 9)
        assertEquals(THEME_RETURN_OBSERVATION, queue.claim(owner, window, true)!!.notice)
        queue.synchronizeConsent(false, 11)
        queue.synchronizeConsent(false, 20)
        queue.synchronizeConsent(true, 19)
        assertNull(queue.enabledEpoch())
        assertFalse(queue.record(owner, window))
    }

    @Test fun eventSyntheticAndVoiceWakeCannotBorrowAnOlderHumanToConsumeNotice() {
        val old = UIMessage.user("old human")
        assertTrue(isThemeReturnHumanTurn(listOf(old, UIMessage.assistant("reply"))))
        val event = UIMessage.user("proactive wake").copy(orbisEvent = OrbisEventMetadata("record", "sentinel", "event", 1))
        val hidden = UIMessage.user("host material").copy(parts = listOf(UIMessagePart.Text("host material",
            JsonObject(mapOf("human_authored" to JsonPrimitive(false))))))
        for (current in listOf(event, old.copy(isSynthetic = true), old.copy(orbisVoiceCallKind = "wake"), hidden)) {
            assertFalse(isThemeReturnHumanTurn(listOf(old, UIMessage.assistant("reply"), current)))
        }
        assertTrue(isThemeReturnHumanTurn(listOf(old.copy(orbisVoiceCallKind = "turn"))))
        assertFalse(isThemeReturnHumanTurn(emptyList()))
    }

    @Test fun frozenReportSurvivesToolAndRetryButRevocationOnlyRemovesObservation() = runTest {
        val queue = queue()
        queue.initializeConsent(true, 1)
        queue.record(owner, window)
        val claim = queue.claim(owner, window, true)!!
        val report = "{\"用户界面操作\":\"${claim.notice}\"}"
        val turn = AiObservationTurn(report) { queue.isCurrent(claim.epoch) }
        val human = UIMessage.user("unchanged human")
        val snapshot = GenerationInputSnapshot(observation = report, bodyStatus = "private synthetic body")
        val initial = snapshot.input { listOf(UIMessage.system("stable"), human) }
        val first = turn.project(initial)
        assertEquals(first, turn.project(initial))
        val call = UIMessagePart.Tool("call", "synthetic_tool", "{}")
        val answer = UIMessage.assistant("").copy(parts = listOf(call))
        val result = call.copy(output = listOf(UIMessagePart.Text("result")))
        snapshot.appendCompletedResponse(answer, listOf(result))
        val continued = turn.project(snapshot.input { error("must stay frozen") })
        assertEquals(first, continued.take(first.size))
        assertNull(queue.claim(owner, window, true)!!.notice)
        queue.synchronizeConsent(false, 2)
        queue.synchronizeConsent(true, 3) // Even when no request happened while the switch was off.
        val revoked = turn.project(continued)
        assertEquals(removeObservationProjection(continued), revoked)
        assertTrue(revoked.toString().contains("private synthetic body"))
        assertEquals(listOf(UIMessagePart.Text("unchanged human")), human.parts)
        assertEquals(revoked, turn.project(continued))
    }
}
