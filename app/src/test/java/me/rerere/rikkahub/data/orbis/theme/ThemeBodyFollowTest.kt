package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.body.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID

class ThemeBodyFollowTest {
    private fun withStore(block: (ThemeRepository, File) -> Unit) {
        val dir = Files.createTempDirectory("body-theme-test").toFile()
        try { block(ThemeRepository(dir.resolve("files/orbis-themes/owner")), dir) }
        finally { dir.deleteRecursively() }
    }
    private fun publish(store: ThemeRepository, name: String, mood: Boolean = true): ThemeRef {
        val draft = store.write(themeJson.encodeToString(ThemePackage(name = name,
            expression = if (mood) ThemeExpression() else null)))
        val entry = store.publish(draft.id, draft.revision)
        return ThemeRef(entry.id, entry.revision)
    }
    private fun sample(value: Double = 75.0, revision: Long = 5, conversation: String = "chat-a") =
        ThemeBodySample(conversation, revision, setOf("signal"), mapOf("signal" to value))
    private fun configure(store: ThemeRepository, target: ThemeRef, threshold: Double = 70.0) =
        store.configureBodyFollow(true, listOf(ThemeBodyBinding("signal-design", "signal", threshold, target, holdMs = 0)),
            store.snapshot().bodyFollow.revision, sample())

    @Test fun legacyStoreHasNoBindingsAndNeverAutomaticallyChangesDisplay() {
        val legacy = themeJson.decodeFromString<ThemeState>("{}")
        assertFalse(legacy.bodyFollow.enabled)
        assertFalse(legacy.bodyFollowPaused)
        assertTrue(legacy.bodyFollow.bindings.isEmpty())
        assertNull(legacy.selectBodyExpression(sample()).ref)
        assertFalse(legacy.selectBodyExpression(sample()).bodyFollowing)
    }

    @Test fun exactThresholdMatchesAndBelowThresholdReturnsOriginalWithoutWritingGlobalState() = withStore { store, _ ->
        val original = publish(store, "original", false); store.confirm(original)
        val mood = publish(store, "authored mood"); store.allowMoodEffects(true); configure(store, mood)
        val before = store.snapshot()
        assertEquals(mood, before.selectBodyExpression(sample(70.0)).ref)
        val below = before.selectBodyExpression(sample(69.99))
        assertNull(below.ref); assertTrue(below.bodyFollowing)
        assertEquals(original, before.active); assertNull(before.expression)
        assertEquals(before, store.snapshot())
    }

    @Test fun priorityThenDeclarationOrderNeverComparesThresholdsAcrossDimensions() = withStore { store, _ ->
        val first = publish(store, "fraction design"); val second = publish(store, "large scale design")
        val sample = ThemeBodySample("chat-a", 1, setOf("fraction", "large"), mapOf("fraction" to 0.8, "large" to 90.0))
        val bindings = listOf(ThemeBodyBinding("first", "fraction", 0.8, first, holdMs = 0),
            ThemeBodyBinding("second", "large", 80.0, second, holdMs = 0))
        store.allowMoodEffects(true); store.configureBodyFollow(true, bindings, 0, sample)
        assertEquals(first, store.snapshot().selectBodyExpression(sample).ref)
        store.configureBodyFollow(true, bindings.map { if (it.id == "second") it.copy(priority = 1) else it }, 1, sample)
        assertEquals(second, store.snapshot().selectBodyExpression(sample).ref)
        store.configureBodyFollow(true, bindings.reversed(), 2, sample)
        assertEquals(second, store.snapshot().selectBodyExpression(sample).ref)
    }

    @Test fun bodyProjectionUsesThisConversationAndOwnersPersistentDimensionsWithoutMutation() {
        val definition = BodyDefinition(dimensions = listOf(
            BodyDimension("local", "local", baseline = 3.0, isPrivate = true),
            BodyDimension("shared", "shared", scope = "persistent", baseline = 4.0)))
        val body = BodyState(revision = 8, running = true, versions = listOf(BodyVersion(1, 1, definition)),
            snapshot = BodySnapshot(persistent = mapOf("shared" to 60.0), sessions = mapOf(
                "chat-a" to BodySession(values = mapOf("local" to 80.0)),
                "chat-b" to BodySession(values = mapOf("local" to 10.0)))))
        assertEquals(mapOf("local" to 80.0, "shared" to 60.0), bodyThemeSample("chat-a", body, true).values)
        assertEquals(mapOf("local" to 10.0, "shared" to 60.0), bodyThemeSample("chat-b", body, true).values)
        assertEquals(3.0, bodyThemeSample("new-chat", body, true).values["local"])
        assertFalse(bodyThemeSample("chat-a", body, false).available)
        assertFalse(bodyThemeSample("chat-a", body.copy(versions = emptyList()), true).available)
        assertFalse(bodyThemeSample("chat-a", body.copy(running = false), true).running)
        assertEquals(8L, body.revision)
        assertEquals(80.0, body.snapshot.sessions.getValue("chat-a").values["local"])
    }

    @Test fun disabledBodyPausedBodyMissingRulesAndMoodGrantSuppressAutoButPreserveManual() = withStore { store, _ ->
        val automatic = publish(store, "automatic"); val manual = publish(store, "manual")
        store.allowMoodEffects(true); configure(store, automatic); store.setExpression(manual, bodySample = sample())
        val state = store.snapshot()
        listOf(sample().copy(available = false), sample().copy(running = false), null).forEach {
            assertEquals(manual, state.selectBodyExpression(it).ref)
            assertFalse(state.selectBodyExpression(it).bodyFollowing)
        }
        assertNull(state.copy(expression = null).selectBodyExpression(sample().copy(running = false)).ref)
        store.allowMoodEffects(false)
        assertEquals("disabled", store.snapshot().selectBodyExpression(sample()).source)
        assertNull(store.snapshot().selectBodyExpression(sample()).ref)
        assertEquals(manual, store.snapshot().expression)
    }

    @Test fun bodyPausedCanBeConfiguredWithoutResumingBodyOrGrantingMoodPermission() = withStore { store, _ ->
        val target = publish(store, "paused setup")
        store.configureBodyFollow(true, listOf(ThemeBodyBinding("rule", "signal", 10.0, target, holdMs = 0)),
            0, sample().copy(running = false))
        assertTrue(store.snapshot().bodyFollow.enabled)
        assertFalse(store.snapshot().allowMoodEffects)
        store.allowMoodEffects(true)
        assertFalse(store.snapshot().selectBodyExpression(sample().copy(running = false)).bodyFollowing)
        assertEquals(target, store.snapshot().selectBodyExpression(sample()).ref)
    }

    @Test fun humanPausePersistsAndManualToolStillDisplaysWithoutResumingAuto() = withStore { store, root ->
        val automatic = publish(store, "automatic"); val manual = publish(store, "manual")
        store.allowMoodEffects(true); configure(store, automatic)
        store.humanReturnToBase()
        assertTrue(store.snapshot().bodyFollowPaused); assertTrue(store.snapshot().allowMoodEffects)
        assertNull(store.snapshot().selectBodyExpression(sample()).ref)
        executeThemeTool(store, buildJsonObject { put("action", "express"); put("id", manual.id); put("revision", manual.revision) },
            bodySample = sample())
        assertEquals(manual, store.snapshot().selectBodyExpression(sample(revision = 100)).ref)
        assertTrue(store.snapshot().bodyFollowPaused)
        configure(store, automatic, threshold = 60.0)
        assertTrue(store.snapshot().bodyFollowPaused)
        val reopened = ThemeRepository(root.resolve("files/orbis-themes/owner"))
        assertTrue(reopened.snapshot().bodyFollowPaused)
        assertEquals(manual, reopened.snapshot().selectBodyExpression(sample()).ref)
        reopened.resumeBodyFollow()
        assertFalse(reopened.snapshot().bodyFollowPaused)
        assertEquals(automatic, reopened.snapshot().selectBodyExpression(sample()).ref)
        assertTrue(reopened.snapshot().allowMoodEffects)
    }

    @Test fun humanReturnClearsExistingMessageDesignsButSubsequentManualScopesStillWorkWhilePaused() = withStore { store, _ ->
        val original = publish(store, "original", false); store.confirm(original)
        val target = publish(store, "target"); store.allowMoodEffects(true); configure(store, target)
        val message = UUID.randomUUID().toString()
        store.setExpression(target, message); store.setExpression(target, bodySample = sample())
        store.humanReturnToBase()
        assertNull(store.snapshot().expression); assertTrue(store.snapshot().messageExpressions.isEmpty())
        assertEquals(original, store.snapshot().active); assertTrue(store.snapshot().allowMoodEffects)
        for (scope in listOf("message", "state")) {
            val result = executeThemeTool(store, buildJsonObject {
                put("action", "express"); put("scope", scope); put("id", target.id); put("revision", target.revision)
            }, hostMessageId = message, bodySample = sample())
            assertTrue(result.getValue("body_follow_paused_by_human").jsonPrimitive.boolean)
            assertTrue(result.getValue("message").jsonPrimitive.content.contains("自动跟随仍由人类暂停"))
            assertTrue(store.snapshot().bodyFollowPaused)
        }
        assertEquals(target, store.snapshot().messageExpressions[message])
        assertEquals(target, store.snapshot().selectBodyExpression(sample(revision = 9)).ref)
        // A second return must also clear a message-only design created after the first pause.
        store.setExpression(null, bodySample = sample()); store.humanReturnToBase()
        assertTrue(store.snapshot().messageExpressions.isEmpty()); assertTrue(store.snapshot().bodyFollowPaused)
        assertNull(store.snapshot().selectBodyExpression(sample()).ref)
    }

    @Test fun manualAnchorHoldsOnlyCurrentConversationAndEventUntilNewEventOrConditionChange() = withStore { store, _ ->
        val automatic = publish(store, "automatic"); val manual = publish(store, "manual")
        store.allowMoodEffects(true); configure(store, automatic)
        store.setExpression(manual, bodySample = sample())
        val state = store.snapshot()
        assertEquals(manual, state.selectBodyExpression(sample()).ref)
        assertEquals(automatic, state.selectBodyExpression(sample(revision = 6)).ref)
        assertEquals(automatic, state.selectBodyExpression(sample(conversation = "chat-b")).ref)
        // Time decay can change the matching rule without a new durable body revision.
        assertNull(state.selectBodyExpression(sample(value = 69.0)).ref)
        store.setExpression(null, bodySample = sample())
        assertNull(store.snapshot().selectBodyExpression(sample()).ref)
        assertEquals(automatic, store.snapshot().selectBodyExpression(sample(revision = 6)).ref)
    }

    @Test fun persistedManualAnchorContainsTimingIdentityNeverBodyValues() = withStore { store, root ->
        val ref = publish(store, "display"); store.allowMoodEffects(true); configure(store, ref)
        store.setExpression(ref, bodySample = sample(value = 73.456789))
        val saved = root.resolve("files/orbis-themes/owner/themes.json").readText()
        assertFalse(saved.contains("73.456789"))
        val anchor = store.snapshot().bodyManualAnchor!!
        assertEquals("chat-a", anchor.conversationId); assertEquals(5L, anchor.bodyRevision)
        assertEquals("signal-design", anchor.bindingId)
    }

    @Test fun removedDimensionOrNonfiniteRuntimeValueNeverTriggersAnAutomaticDesign() = withStore { store, _ ->
        val target = publish(store, "target"); store.allowMoodEffects(true); configure(store, target)
        listOf(sample().copy(dimensions = setOf("replacement")),
            sample().copy(values = emptyMap()), sample(Double.NaN), sample(Double.POSITIVE_INFINITY)).forEach {
            assertNull(store.snapshot().selectBodyExpression(it).ref)
        }
        assertTrue(store.snapshot().bodyFollow.enabled)
    }

    @Test fun disabledFollowRetainsManualDesignAndAiConfigurationNeverResumesHumanPause() = withStore { store, _ ->
        val target = publish(store, "target"); store.allowMoodEffects(true); configure(store, target)
        store.humanReturnToBase(); store.setExpression(target, bodySample = sample())
        store.configureBodyFollow(false, store.snapshot().bodyFollow.bindings, 1, null)
        assertTrue(store.snapshot().bodyFollowPaused)
        assertEquals(target, store.snapshot().selectBodyExpression(sample()).ref)
        store.resumeBodyFollow()
        assertEquals(target, store.snapshot().selectBodyExpression(sample()).ref)
        assertFalse(store.snapshot().selectBodyExpression(sample()).bodyFollowing)
    }

    @Test fun configurationRejectsUnknownDimensionsForeignOrNonExpressionTargetsAndStaleRevisionsAtomically() = withStore { store, root ->
        val target = publish(store, "target"); val plain = publish(store, "plain", false)
        val other = ThemeRepository(root.resolve("files/orbis-themes/other"))
        val foreign = publish(other, "foreign")
        val binding = ThemeBodyBinding("rule", "signal", 30.0, target)
        val before = store.snapshot()
        listOf(binding.copy(dimensionId = "unknown"), binding.copy(target = plain), binding.copy(target = foreign)).forEach {
            assertThrows(RuntimeException::class.java) { store.configureBodyFollow(true, listOf(it), 0, sample()) }
            assertEquals(before, store.snapshot())
        }
        assertThrows(IllegalStateException::class.java) { store.configureBodyFollow(true, listOf(binding), 0, sample().copy(available = false)) }
        assertThrows(IllegalStateException::class.java) { store.configureBodyFollow(true, listOf(binding), 1, sample()) }
        assertEquals(before, store.snapshot())
        assertEquals(ThemeBodyFollow(), other.snapshot().bodyFollow)
    }

    @Test fun malformedBindingsAreRejectedAndAiCannotWriteHumanPauseOrInternalAnchor() = withStore { store, _ ->
        val target = publish(store, "target")
        val valid = ThemeBodyBinding("rule", "signal", 30.0, target)
        listOf(listOf(valid, valid), listOf(valid.copy(threshold = Double.NaN)),
            listOf(valid.copy(priority = 1001)), listOf(valid.copy(holdMs = -1)),
            listOf(valid.copy(holdMs = 600_001)), listOf(valid.copy(id = "../bad")),
            (0..32).map { valid.copy(id = "rule-$it") }).forEach {
            assertThrows(IllegalArgumentException::class.java) { store.configureBodyFollow(true, it, 0, sample()) }
        }
        val body = themeJson.encodeToJsonElement(ThemeBodyFollowInput(true, listOf(valid))).jsonObject
        listOf("paused", "bodyFollowPaused", "bodyManualAnchor", "allowMoodEffects").forEach { forbidden ->
            assertThrows(IllegalStateException::class.java) { executeThemeTool(store, buildJsonObject {
                put("action", "body_follow_write"); put("expected_revision", 0)
                put("body", JsonObject(body + (forbidden to JsonPrimitive(false))).toString())
            }, bodySample = sample()) }
        }
        assertEquals(ThemeBodyFollow(), store.snapshot().bodyFollow)
        assertFalse(store.snapshot().allowMoodEffects)
    }

    @Test fun actualToolReadWriteReturnsConfigurationAndPreservesHumanPause() = withStore { store, _ ->
        val target = publish(store, "target"); store.humanReturnToBase()
        val result = executeThemeTool(store, buildJsonObject {
            put("action", "body_follow_write"); put("expected_revision", 0)
            put("body", themeJson.encodeToString(ThemeBodyFollowInput(true,
                listOf(ThemeBodyBinding("rule", "signal", 30.0, target)))))
        }, bodySample = sample()).jsonObject
        assertEquals("body_follow_saved", result.getValue("status").jsonPrimitive.content)
        assertTrue(result.getValue("paused_by_human").jsonPrimitive.boolean)
        val read = executeThemeTool(store, buildJsonObject { put("action", "body_follow_read") }).jsonObject
        assertEquals(result.getValue("body_follow"), read.getValue("body_follow"))
        assertFalse(read.getValue("mood_effects_allowed").jsonPrimitive.boolean)
    }

    @Test fun publishedAutoTargetsSurviveVersionPruningAndDeleteRemovesBindingsSafely() = withStore { store, _ ->
        val target = publish(store, "old design"); configure(store, target)
        repeat(24) { index ->
            val old = store.snapshot().entries.single()
            val next = store.patch("""{"name":"design-$index"}""", old.id, old.revision)
            store.publish(next.id, next.revision)
        }
        assertNotNull(store.snapshot().resolve(target))
        assertEquals(20, store.snapshot().entries.single().versions.size)
        val old = store.snapshot().entries.single(); store.delete(old.id, old.revision)
        assertTrue(store.snapshot().bodyFollow.bindings.isEmpty())
        assertFalse(store.snapshot().bodyFollow.enabled)
        assertEquals(2, store.snapshot().bodyFollow.revision)
        store.snapshot().validateBodyFollow()
    }

    @Test fun failedAutomaticTargetIsRemovedWithoutDeletingOtherDesigns() = withStore { store, _ ->
        val broken = publish(store, "broken"); val healthy = publish(store, "healthy")
        store.configureBodyFollow(true, listOf(ThemeBodyBinding("broken", "signal", 20.0, broken),
            ThemeBodyBinding("healthy", "signal", 30.0, healthy)), 0, sample())
        store.renderFailed(broken)
        assertEquals(listOf("healthy"), store.snapshot().bodyFollow.bindings.map { it.id })
        assertTrue(store.snapshot().bodyFollow.enabled)
        assertNotNull(store.snapshot().resolve(broken))
        store.snapshot().validateBodyFollow()
    }

    @Test fun backupRetainsBindingsAndHumanPauseButStripsGrantsAndManualEventAnchor() = withStore { store, root ->
        val target = publish(store, "target"); store.allowMoodEffects(true); configure(store, target)
        store.humanReturnToBase(); store.setExpression(target, bodySample = sample())
        val payload = root.resolve("payload")
        ThemeBackup.stageSnapshot(root.resolve("files"), payload.resolve("files"))
        val staged = ThemeRepository(payload.resolve("files/orbis-themes/owner")).snapshot()
        assertEquals(store.snapshot().bodyFollow, staged.bodyFollow)
        assertTrue(staged.bodyFollowPaused); assertFalse(staged.allowMoodEffects)
        assertNull(staged.bodyManualAnchor); assertNotNull(store.snapshot().bodyManualAnchor)
        val emptyLive = root.resolve("new-files").also { it.mkdirs() }
        ThemeBackup.prepareBeforeJournal(payload, emptyLive)
        ThemeBackup.stripRestoredPermissions(payload)
        val restored = ThemeRepository(payload.resolve("files/orbis-themes/owner")).snapshot()
        assertEquals(staged.bodyFollow, restored.bodyFollow)
        assertTrue(restored.bodyFollowPaused); assertFalse(restored.allowMoodEffects)
        assertNull(restored.bodyManualAnchor)
    }

    @Test fun mergeRestorePreservesExistingOwnersBindingsAndHumanPause() = withStore { incoming, root ->
        val imported = publish(incoming, "imported"); configure(incoming, imported)
        val live = root.resolve("live-files")
        val current = ThemeRepository(live.resolve("orbis-themes/owner"))
        val local = publish(current, "local"); configure(current, local, threshold = 50.0)
        current.allowMoodEffects(true); current.humanReturnToBase()
        val payload = root.resolve("merge-payload")
        ThemeBackup.stageSnapshot(root.resolve("files"), payload.resolve("files"))
        ThemeBackup.prepareBeforeJournal(payload, live)
        ThemeBackup.stripRestoredPermissions(payload)
        val restored = ThemeRepository(payload.resolve("files/orbis-themes/owner")).snapshot()
        assertEquals(current.snapshot().bodyFollow, restored.bodyFollow)
        assertTrue(restored.bodyFollowPaused); assertFalse(restored.allowMoodEffects)
        assertNotNull(restored.resolve(local)); assertNotNull(restored.resolve(imported))
        assertEquals(2, restored.entries.size)
    }
}
