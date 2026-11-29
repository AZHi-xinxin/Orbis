package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class ThemeBodyHoldTest {
    private val automatic = ThemeRef("automatic", 1)
    private val second = ThemeRef("second", 1)
    private val manual = ThemeRef("manual", 1)
    private fun binding(id: String = "signal", target: ThemeRef = automatic, holdMs: Long = 20_000,
                        priority: Int = 0) = ThemeBodyBinding(id, id, 70.0, target, priority, holdMs)
    private fun state(bindings: List<ThemeBodyBinding> = listOf(binding())) = ThemeState(
        entries = listOf(automatic, second, manual).map { ref -> ThemeEntry(ref.id, 1,
            versions = listOf(ThemeVersion(1, ThemePackage(name = ref.id, expression = ThemeExpression())))) },
        allowMoodEffects = true, bodyFollow = ThemeBodyFollow(1, true, bindings))
    private fun sample(value: Double = 70.0, revision: Long = 1) = ThemeBodySample(
        "chat-a", revision, setOf("signal", "other"), mapOf("signal" to value, "other" to value),
        definitionVersion = 1)

    @Test fun legacyMissingDurationUsesTwentySecondsWithoutRewritingStoredBytes() {
        val directory = Files.createTempDirectory("body-hold-legacy").toFile()
        try {
            val root = directory.resolve("orbis-themes/owner").also { it.mkdirs() }
            val original = themeJson.encodeToJsonElement(state()).jsonObject
            val follow = original.getValue("bodyFollow").jsonObject
            val legacy = JsonObject(original + ("bodyFollow" to JsonObject(follow + ("bindings" to
                JsonArray(follow.getValue("bindings").jsonArray.map { JsonObject(it.jsonObject - "holdMs") })))))
            val file = root.resolve("themes.json").also { it.writeText(legacy.toString()) }
            val bytes = file.readBytes()
            val restored = ThemeRepository(root).snapshot()
            assertEquals(20_000L, restored.bodyFollow.bindings.single().holdMs)
            assertArrayEquals(bytes, file.readBytes())
            assertNull(restored.selectBodyExpression(sample()).ref)
        } finally { directory.deleteRecursively() }
    }

    @Test fun exactThresholdNeedsFullDurationAndExpiresWithoutAnotherBodyEvent() {
        val tracker = ThemeBodyHoldTracker(); val state = state(); val sample = sample()
        val first = tracker.update("owner", state, sample, 1_000)
        assertNull(first.selection.ref); assertEquals(21_000L, first.nextDeadlineMillis)
        assertNull(tracker.update("owner", state, sample, 20_999).selection.ref)
        val due = tracker.update("owner", state, sample, 21_000)
        assertEquals(automatic, due.selection.ref); assertNull(due.nextDeadlineMillis)
        assertEquals(automatic, tracker.update("owner", state, sample.copy(revision = 2), 22_000).selection.ref)
        assertNull(state.expression)
    }

    @Test fun oneBelowThresholdObservationDiscardsTheEntireEarlierInterval() {
        val tracker = ThemeBodyHoldTracker(); val state = state()
        tracker.update("owner", state, sample(), 0)
        assertNull(tracker.update("owner", state, sample(69.999), 19_999).selection.ref)
        assertNull(tracker.update("owner", state, sample(), 20_000).selection.ref)
        assertNull(tracker.update("owner", state, sample(), 39_999).selection.ref)
        assertEquals(automatic, tracker.update("owner", state, sample(), 40_000).selection.ref)
        assertNull(tracker.update("owner", state, sample(69.0), 40_001).selection.ref)
    }

    @Test fun explicitlyZeroIsImmediateAndDurationLimitsAreValidated() {
        val instant = state(listOf(binding(holdMs = 0)))
        assertEquals(automatic, instant.selectBodyExpression(sample()).ref)
        assertEquals(automatic, ThemeBodyHoldTracker().update("owner", instant, sample(), 0).selection.ref)
        listOf(0L, 600_000L).forEach { state(listOf(binding(holdMs = it))).bodyFollow.validate() }
        listOf(-1L, 600_001L, Long.MAX_VALUE).forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { state(listOf(binding(holdMs = value))).bodyFollow.validate() }
        }
    }

    @Test fun EachBindingTimesIndependentlyAndOnlyMatureBindingsCompeteForPriority() {
        val tracker = ThemeBodyHoldTracker()
        val state = state(listOf(binding(holdMs = 20_000, priority = 10),
            binding("other", second, holdMs = 5_000)))
        tracker.update("owner", state, sample(), 0)
        assertEquals(second, tracker.update("owner", state, sample(), 5_000).selection.ref)
        assertEquals(second, tracker.update("owner", state, sample(), 19_999).selection.ref)
        assertEquals(automatic, tracker.update("owner", state, sample(), 20_000).selection.ref)
        // A high-priority dip does not erase the continuously matching lower-priority timer.
        val highDipped = sample().copy(values = mapOf("signal" to 69.0, "other" to 70.0))
        assertEquals(second, tracker.update("owner", state, highDipped, 20_001).selection.ref)
        assertEquals(second, tracker.update("owner", state, sample(), 20_002).selection.ref)
        assertEquals(automatic, tracker.update("owner", state, sample(), 40_002).selection.ref)
        val tied = state.bodyFollow.copy(bindings = state.bodyFollow.bindings.map { it.copy(priority = 0, holdMs = 0) })
        assertEquals(automatic, tracker.update("owner", state.copy(bodyFollow = tied), sample(), 50_000).selection.ref)
    }

    @Test fun OwnerConversationBodyDefinitionAndBindingChangesStartFreshIntervals() {
        val original = state()
        val variants = listOf(
            Triple("another-owner", original, sample()),
            Triple("owner", original, sample().copy(conversationId = "chat-b")),
            Triple("owner", original, sample().copy(definitionVersion = 2)),
            Triple("owner", original.copy(bodyFollow = original.bodyFollow.copy(revision = 2)), sample()),
            Triple("owner", state(listOf(binding(holdMs = 30_000))), sample()),
        )
        variants.forEach { (owner, state, body) ->
            val tracker = ThemeBodyHoldTracker()
            tracker.update("owner", original, sample(), 0)
            assertNull(tracker.update(owner, state, body, 20_000).selection.ref)
            assertEquals(20_000L + state.bodyFollow.bindings.single().holdMs,
                tracker.update(owner, state, body, 20_001).nextDeadlineMillis)
        }
    }

    @Test fun HumanPauseDisabledFollowRevokedGrantStoppedBodyAndMissingSampleResetTimers() {
        val original = state()
        val interruptions: List<Pair<ThemeState, ThemeBodySample?>> = listOf(
            original.copy(bodyFollowPaused = true) to sample(),
            original.copy(bodyFollow = original.bodyFollow.copy(enabled = false)) to sample(),
            original.copy(allowMoodEffects = false) to sample(),
            original to sample().copy(running = false),
            original to sample().copy(available = false),
            original to null,
        )
        interruptions.forEach { (state, body) ->
            val tracker = ThemeBodyHoldTracker()
            tracker.update("owner", original, sample(), 0)
            assertNull(tracker.update("owner", state, body, 19_999).selection.ref)
            assertNull(tracker.update("owner", original, sample(), 20_000).selection.ref)
            assertEquals(automatic, tracker.update("owner", original, sample(), 40_000).selection.ref)
        }
    }

    @Test fun InvalidMissingOrRemovedDimensionsResetOnlyTheirBindingTimer() {
        listOf(sample(Double.NaN), sample(Double.POSITIVE_INFINITY),
            sample().copy(values = emptyMap()), sample().copy(dimensions = emptySet())).forEach { missing ->
            val tracker = ThemeBodyHoldTracker(); val state = state()
            tracker.update("owner", state, sample(), 0)
            assertNull(tracker.update("owner", state, missing, 19_999).selection.ref)
            assertNull(tracker.update("owner", state, sample(), 20_000).selection.ref)
            assertEquals(automatic, tracker.update("owner", state, sample(), 40_000).selection.ref)
        }
    }

    @Test fun ExplicitLifecycleResetAndClockRollbackNeverBorrowUnobservedTime() {
        val tracker = ThemeBodyHoldTracker(); val state = state()
        tracker.update("owner", state, sample(), 1_000)
        tracker.reset()
        assertNull(tracker.update("owner", state, sample(), 60_000).selection.ref)
        assertNull(tracker.update("owner", state, sample(), 1_000).selection.ref)
        assertEquals(21_000L, tracker.update("owner", state, sample(), 1_001).nextDeadlineMillis)
    }

    @Test fun SkippedOrRewoundBodyRevisionsCannotClaimAnUnobservedIntervalWasContinuous() {
        listOf(3L, 0L).forEach { changedRevision ->
            val tracker = ThemeBodyHoldTracker(); val state = state()
            tracker.update("owner", state, sample(revision = 1), 0)
            // Revisions 2/3 may be a low/high pair delivered as just the latest high sample.
            assertNull(tracker.update("owner", state, sample(revision = changedRevision), 20_000).selection.ref)
            assertNull(tracker.update("owner", state, sample(revision = changedRevision), 39_999).selection.ref)
            assertEquals(automatic, tracker.update("owner", state, sample(revision = changedRevision), 40_000).selection.ref)
        }
    }

    @Test fun ManualExpressionIsImmediateWhilePendingAndRemainsAnchoredUntilAnotherBodyEvent() {
        val tracker = ThemeBodyHoldTracker()
        val state = state().copy(expression = manual,
            bodyManualAnchor = ThemeBodyManualAnchor("chat-a", 1, "signal", 1))
        assertEquals(manual, tracker.update("owner", state, sample(), 0).selection.ref)
        assertEquals(manual, tracker.update("owner", state, sample(), 20_000).selection.ref)
        assertEquals(automatic, tracker.update("owner", state, sample(revision = 2), 20_001).selection.ref)
        tracker.reset()
        assertEquals(manual, tracker.update("owner", state, sample(revision = 2), 30_000).selection.ref)
        assertEquals(automatic, tracker.update("owner", state, sample(revision = 2), 50_000).selection.ref)
        // With no raw matching rule, the previous automatic/base behavior remains unchanged.
        assertNull(tracker.update("owner", state, sample(69.0, revision = 2), 50_001).selection.ref)
        val paused = state.copy(bodyFollowPaused = true)
        assertEquals(manual, tracker.update("owner", paused, sample(revision = 3), 80_000).selection.ref)
        assertTrue(paused.bodyFollowPaused)
    }

    @Test fun RuntimeTimingIsNotSerializedAndFreshTrackerNeverInheritsElapsedTime() {
        val state = state(); val encoded = themeJson.encodeToString(state)
        val tracker = ThemeBodyHoldTracker()
        tracker.update("owner", state, sample(), 0)
        assertEquals(automatic, tracker.update("owner", state, sample(), 20_000).selection.ref)
        assertEquals(encoded, themeJson.encodeToString(state))
        assertNull(ThemeBodyHoldTracker().update("owner", state, sample(), 100_000).selection.ref)
    }

    @Test fun ToolRoundTripKeepsCustomDurationAndDefaultGuideExplainsMilliseconds() {
        val directory = Files.createTempDirectory("body-hold-tools").toFile()
        try {
            val root = directory.resolve("orbis-themes/owner").also { it.mkdirs() }
            root.resolve("themes.json").writeText(themeJson.encodeToString(state()))
            val store = ThemeRepository(root)
            val result = executeThemeTool(store, buildJsonObject {
                put("action", "body_follow_write"); put("expected_revision", 1)
                put("body", themeJson.encodeToString(ThemeBodyFollowInput(true, listOf(binding(holdMs = 60_000)))))
            }, bodySample = sample())
            assertEquals(60_000L, result.jsonObject.getValue("body_follow").jsonObject
                .getValue("bindings").jsonArray.single().jsonObject.getValue("holdMs").jsonPrimitive.long)
            assertEquals(60_000L, ThemeRepository(root).snapshot().bodyFollow.bindings.single().holdMs)
            val guide = executeThemeTool(store, buildJsonObject { put("action", "guide") })
                .jsonObject.getValue("body_follow").jsonPrimitive.content
            assertTrue(guide.contains("holdMs")); assertTrue(guide.contains("20000")); assertTrue(guide.contains("重新计时"))
            listOf("\"holdMs\":1.5", "\"holdStartedAt\":0").forEach { invalid ->
                assertThrows(IllegalStateException::class.java) {
                    executeThemeTool(store, buildJsonObject {
                        put("action", "body_follow_write"); put("expected_revision", 2)
                        put("body", """{"enabled":true,"bindings":[{"id":"signal","dimensionId":"signal","threshold":70,"target":{"id":"automatic","revision":1},$invalid}]}""")
                    }, bodySample = sample())
                }
            }
        } finally { directory.deleteRecursively() }
    }
}
