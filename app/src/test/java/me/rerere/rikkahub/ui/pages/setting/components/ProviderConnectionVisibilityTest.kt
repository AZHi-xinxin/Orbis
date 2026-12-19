package me.rerere.rikkahub.ui.pages.setting.components

import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.DEFAULT_PROVIDERS
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ProviderConnectionVisibilityTest {
    @Test fun untouchedPresetsAreHiddenWithoutChangingSavedData() {
        val stored = DEFAULT_PROVIDERS.toList()
        val before = stored.map { Json.encodeToJsonElement(ProviderSetting.serializer(), it) }
        assertTrue(orbisVisibleModelConnections(stored).isEmpty())
        assertEquals(DEFAULT_PROVIDERS.size, stored.size)
        assertEquals(before, stored.map { Json.encodeToJsonElement(ProviderSetting.serializer(), it) })
    }

    @Test fun customAndUnknownConnectionsRemainVisibleEvenWhenBlankOrDisabled() {
        val custom = ProviderSetting.OpenAI(name = "My connection", enabled = false, baseUrl = "")
        val unknownPreset = custom.copy(id = Uuid.random(), builtIn = true)
        assertEquals(listOf(custom, unknownPreset), orbisVisibleModelConnections(DEFAULT_PROVIDERS + custom + unknownPreset))
    }

    @Test fun everyConfiguredOpenAiPresetRemainsReachable() {
        val preset = DEFAULT_PROVIDERS.filterIsInstance<ProviderSetting.OpenAI>().first()
        val edited = listOf(
            preset.copy(name = "Renamed"), preset.copy(enabled = !preset.enabled),
            preset.copy(apiKey = "synthetic-not-a-key"), preset.copy(baseUrl = "http://127.0.0.1:9999/v1"),
            preset.copy(chatCompletionsPath = "/different"), preset.copy(responsesPath = "/different"),
            preset.copy(useResponseApi = true), preset.copy(includeHistoryReasoning = false),
            preset.copy(balanceOption = preset.balanceOption.copy(apiPath = "/different")),
            preset.copy(models = listOf(Model(modelId = "synthetic-model"))),
        )
        edited.forEach { assertEquals(listOf(it), orbisVisibleModelConnections(listOf(it))) }
    }

    @Test fun googleServiceAccountAndProtocolChangesRemainReachable() {
        val preset = DEFAULT_PROVIDERS.filterIsInstance<ProviderSetting.Google>().first()
        val edited = listOf(
            preset.copy(vertexAI = true), preset.copy(useServiceAccount = true),
            preset.copy(privateKey = "synthetic-private-field"), preset.copy(serviceAccountEmail = "test@example.invalid"),
            preset.copy(projectId = "synthetic-project"), preset.copy(location = "different-region"),
        )
        edited.forEach { assertEquals(listOf(it), orbisVisibleModelConnections(listOf(it))) }
        val converted = ProviderSetting.Claude(id = preset.id)
        assertEquals(listOf(converted), orbisVisibleModelConnections(listOf(converted)))
    }

    @Test fun visibleConnectionsRetainOriginalOrderAndObjects() {
        val first = ProviderSetting.Claude(name = "First")
        val last = ProviderSetting.OpenAI(name = "Last")
        val result = orbisVisibleModelConnections(listOf(first) + DEFAULT_PROVIDERS + last)
        assertEquals(listOf(first, last), result)
        assertSame(first, result.first())
        assertSame(last, result.last())
    }

    @Test fun draftRequiresNameAndAddressButNotASecretForLocalServices() {
        assertFalse(ProviderSetting.OpenAI(name = "Custom", baseUrl = "").isValidModelConnectionDraft())
        assertFalse(ProviderSetting.Claude(name = " ").isValidModelConnectionDraft())
        assertFalse(ProviderSetting.OpenAI(baseUrl = "not-a-url").isValidModelConnectionDraft())
        assertTrue(ProviderSetting.OpenAI(apiKey = "", baseUrl = "http://127.0.0.1:9999/v1").isValidModelConnectionDraft())
        assertFalse(ProviderSetting.Google(vertexAI = true, projectId = "").isValidModelConnectionDraft())
        assertTrue(ProviderSetting.Google(vertexAI = true, projectId = "test").isValidModelConnectionDraft())
    }

    @Test fun editReplacesOnlyTargetInLatestSettingsAndPreservesOtherSelections() {
        val original = ProviderSetting.OpenAI(name = "Before")
        val unrelated = ProviderSetting.Claude(name = "Other connection", apiKey = "synthetic-other-key")
        val latest = Settings(providers = listOf(unrelated, original), titlePrompt = "New unrelated setting",
            favoriteModels = listOf(Uuid.random()), chatModelId = Uuid.random(), fastModelId = Uuid.random())
        val edited = original.copy(name = "After", apiKey = "synthetic-edited-key")
        val updated = latest.replaceModelConnection(edited)
        assertEquals(listOf(unrelated, edited), updated.providers)
        assertSame(unrelated, updated.providers.first())
        assertEquals(latest, updated.copy(providers = latest.providers))
        assertEquals("Before", original.name)
    }

    @Test fun editCannotRecreateDeletedConnectionOrOverwriteUnloadedSettings() {
        val edited = ProviderSetting.OpenAI(name = "Deleted meanwhile")
        assertThrows(IllegalStateException::class.java) {
            Settings(providers = emptyList()).replaceModelConnection(edited)
        }
        assertThrows(IllegalStateException::class.java) {
            Settings(init = true, providers = listOf(edited)).replaceModelConnection(edited)
        }
    }

    @Test fun reorderPreservesHiddenPresetsInOriginalSlotsAndHandlesConcurrentEdits() {
        val a = ProviderSetting.OpenAI(name = "Alpha", baseUrl = "https://a.example.invalid/v1")
        val b = ProviderSetting.Claude(name = "Beta", baseUrl = "https://b.example.invalid/v1")
        val c = ProviderSetting.OpenAI(name = "Gamma", baseUrl = "https://c.example.invalid/v1")
        val preset0 = DEFAULT_PROVIDERS[0]
        val preset1 = DEFAULT_PROVIDERS[1]
        val deletedId = Uuid.random()
        val settings = Settings(providers = listOf(a, preset0, b, preset1, c))

        // Deleted id is ignored, omitted concurrent addition (c) is kept at the tail, hidden presets stay pinned in place.
        val updated = settings.reorderVisibleModelConnections(listOf(deletedId, b.id, b.id, a.id))
        assertEquals(listOf(b, preset0, a, preset1, c), updated.providers)
        assertSame(preset0, updated.providers[1])
        assertSame(preset1, updated.providers[3])
        assertEquals(listOf(b, a, c), orbisVisibleModelConnections(updated.providers))
    }

    @Test fun moveToTopBottomAndRelativeShiftWorkCleanly() {
        val a = ProviderSetting.OpenAI(name = "A")
        val b = ProviderSetting.OpenAI(name = "B")
        val c = ProviderSetting.OpenAI(name = "C")
        val preset = DEFAULT_PROVIDERS.first()
        val settings = Settings(providers = listOf(a, preset, b, c))

        val pinned = settings.moveVisibleModelConnectionToTop(c.id)
        assertEquals(listOf(c, preset, a, b), pinned.providers)
        assertSame(pinned, pinned.moveVisibleModelConnectionToTop(c.id))

        val sentBottom = pinned.moveVisibleModelConnectionToBottom(c.id)
        assertEquals(listOf(a, preset, b, c), sentBottom.providers)
        assertSame(sentBottom, sentBottom.moveVisibleModelConnectionToBottom(c.id))

        val shiftedUp = sentBottom.moveVisibleModelConnectionBy(b.id, -1)
        assertEquals(listOf(b, preset, a, c), shiftedUp.providers)

        val shiftedDown = shiftedUp.moveVisibleModelConnectionBy(b.id, 1)
        assertEquals(listOf(a, preset, b, c), shiftedDown.providers)
    }

    @Test fun sortOrdersWorkAndKeepHiddenPresetsUntouched() {
        val disabledRich = ProviderSetting.OpenAI(
            name = "Zeta",
            enabled = false,
            models = listOf(Model(modelId = "m1"), Model(modelId = "m2"), Model(modelId = "m3")),
        )
        val enabledSmall = ProviderSetting.Claude(
            name = "alpha",
            enabled = true,
            models = listOf(Model(modelId = "m1")),
        )
        val enabledMid = ProviderSetting.OpenAI(
            name = "橘子",
            enabled = true,
            models = listOf(Model(modelId = "m1"), Model(modelId = "m2")),
        )
        val preset = DEFAULT_PROVIDERS.first()
        val settings = Settings(providers = listOf(disabledRich, preset, enabledSmall, enabledMid))

        val enabledFirst = settings.sortVisibleModelConnections(ModelConnectionSortOrder.ENABLED_FIRST)
        assertEquals(listOf(enabledSmall, enabledMid, disabledRich), orbisVisibleModelConnections(enabledFirst.providers))
        assertSame(preset, enabledFirst.providers[1])

        val byModels = settings.sortVisibleModelConnections(ModelConnectionSortOrder.MODEL_COUNT_DESC)
        assertEquals(listOf(disabledRich, enabledMid, enabledSmall), orbisVisibleModelConnections(byModels.providers))

        val byNameAsc = settings.sortVisibleModelConnections(ModelConnectionSortOrder.NAME_ASC)
        assertEquals(listOf(enabledSmall, disabledRich, enabledMid), orbisVisibleModelConnections(byNameAsc.providers))

        val byNameDesc = settings.sortVisibleModelConnections(ModelConnectionSortOrder.NAME_DESC)
        assertEquals(listOf(enabledMid, disabledRich, enabledSmall), orbisVisibleModelConnections(byNameDesc.providers))

        val reversed = settings.sortVisibleModelConnections(ModelConnectionSortOrder.REVERSE)
        assertEquals(listOf(enabledMid, enabledSmall, disabledRich), orbisVisibleModelConnections(reversed.providers))
    }

    @Test fun reorderAndSortRejectUnloadedSettings() {
        val a = ProviderSetting.OpenAI(name = "A")
        val b = ProviderSetting.OpenAI(name = "B")
        val unloaded = Settings(init = true, providers = listOf(a, b))
        assertThrows(IllegalStateException::class.java) { unloaded.reorderVisibleModelConnections(listOf(b.id, a.id)) }
        assertThrows(IllegalStateException::class.java) { unloaded.moveVisibleModelConnectionToTop(b.id) }
        assertThrows(IllegalStateException::class.java) { unloaded.sortVisibleModelConnections(ModelConnectionSortOrder.NAME_ASC) }
    }

    @Test fun filterMatchesNameProtocolAddressAndModelWithoutMatchingSecrets() {
        val openHub = ProviderSetting.OpenAI(
            name = "alpha-gateway",
            apiKey = "synthetic-secret-never-match-999",
            baseUrl = "https://open.example.invalid/v1",
            models = listOf(Model(modelId = "gpt-5.4", displayName = "GPT 5.4")),
        )
        val claudeHub = ProviderSetting.Claude(
            name = "星辰Claude",
            apiKey = "synthetic-secret-claude-888",
            baseUrl = "https://star.example.invalid/v1",
            models = listOf(Model(modelId = "claude-sonnet-4-6", displayName = "Sonnet 4.6")),
        )
        val list = listOf(openHub, claudeHub)

        assertEquals(list, filterVisibleModelConnections(list, "  "))
        assertEquals(listOf(openHub), filterVisibleModelConnections(list, "ALPHA"))
        assertEquals(listOf(claudeHub), filterVisibleModelConnections(list, "星辰"))
        assertEquals(listOf(claudeHub), filterVisibleModelConnections(list, "claude"))
        assertEquals(listOf(claudeHub), filterVisibleModelConnections(list, "star.example"))
        assertEquals(listOf(claudeHub), filterVisibleModelConnections(list, "sonnet"))
        assertEquals(listOf(openHub), filterVisibleModelConnections(list, "5.4"))
        assertTrue(filterVisibleModelConnections(list, "synthetic-secret").isEmpty())
    }
}
