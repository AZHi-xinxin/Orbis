package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class AudioAnalysisSettingsTest {
    @get:Rule val files = TemporaryFolder()
    private val model = Model(modelId = "qwen3.8-omni-flash", displayName = "合成原声模型")
    private val provider = ProviderSetting.OpenAI(models = listOf(model))

    @Test fun oldSettingsAndAssistantsDefaultToDisabled() {
        assertNull(SettingsStore.readSettings(emptyPreferences()).orbisAudioAnalysisModelId)
        assertNull(JsonInstant.decodeFromString(Settings.serializer(), "{}").orbisAudioAnalysisModelId)
        assertFalse(JsonInstant.decodeFromString(Assistant.serializer(), "{}").orbisAudioAnalysisEnabled)
    }

    @Test fun callSwitchInheritsExistingOptInButCanBeDisabledWithoutChangingVoiceNotesOrOtherOwners() {
        val legacyDisabled = JsonInstant.decodeFromString(Assistant.serializer(), "{}")
        val legacyEnabled = JsonInstant.decodeFromString(Assistant.serializer(), "{\"orbisAudioAnalysisEnabled\":true}")
        assertTrue(legacyDisabled.orbisCallAudioAnalysisEnabled)
        assertNull(me.rerere.rikkahub.data.orbis.audioanalysis.OrbisAudioAnalysis.captureCallConfig(Settings(), legacyDisabled))
        val other = Assistant(name = "另一位")
        val settings = Settings(providers = listOf(provider), orbisAudioAnalysisModelId = model.id, assistants = listOf(legacyEnabled, other))
        assertTrue(settings.callAudioAnalysisEnabled(legacyEnabled.id.toString()))
        assertNotNull(me.rerere.rikkahub.data.orbis.audioanalysis.OrbisAudioAnalysis.captureCallConfig(settings, legacyEnabled))
        val changed = settings.withAssistantCallAudioAnalysis(legacyEnabled.id, false)
        val current = changed.assistants.first()
        assertEquals(settings.copy(assistants = listOf(legacyEnabled.copy(orbisCallAudioAnalysisEnabled = false), other)), changed)
        assertNull(me.rerere.rikkahub.data.orbis.audioanalysis.OrbisAudioAnalysis.captureCallConfig(changed, current))
        assertNotNull(me.rerere.rikkahub.data.orbis.audioanalysis.OrbisAudioAnalysis.captureConfig(changed, current))
        assertFalse(changed.callAudioAnalysisEnabled(legacyEnabled.id.toString()))
        assertTrue(changed.withAssistantCallAudioAnalysis(legacyEnabled.id, true).callAudioAnalysisEnabled(legacyEnabled.id.toString()))
        assertThrows(IllegalStateException::class.java) { settings.copy(init = true).withAssistantCallAudioAnalysis(legacyEnabled.id, false) }
        assertThrows(IllegalStateException::class.java) { settings.withAssistantCallAudioAnalysis(Uuid.random(), false) }
    }

    @Test fun narrowAssistantWritePreservesOtherOwnerAndModelsAndRejectsUnreadyOrDeleted() {
        val a = Assistant(name = "合成甲"); val b = Assistant(name = "合成乙")
        val before = Settings(providers = listOf(provider), assistants = listOf(a, b))
        val enabled = before.withAssistantAudioAnalysis(a.id, true)
        assertEquals(before.copy(assistants = listOf(a.copy(orbisAudioAnalysisEnabled = true), b)), enabled)
        assertNull(enabled.orbisAudioAnalysisModelId) // Saving a preference does not invent a model.
        assertThrows(IllegalStateException::class.java) { before.copy(init = true).withAssistantAudioAnalysis(a.id, true) }
        assertThrows(IllegalStateException::class.java) { before.withAssistantAudioAnalysis(Uuid.random(), true) }
    }

    @Test fun selectionAndClearingOnlyChangeTheDedicatedField() {
        val before = Settings(providers = listOf(provider), assistants = listOf(Assistant()))
        val chosen = before.withAudioAnalysisModel(model.id)
        assertEquals(before.copy(orbisAudioAnalysisModelId = model.id), chosen)
        assertEquals(before, chosen.withAudioAnalysisModel(null))
        assertThrows(IllegalArgumentException::class.java) { before.withAudioAnalysisModel(Uuid.random()) }
        assertThrows(IllegalStateException::class.java) { before.copy(init = true).withAudioAnalysisModel(model.id) }
    }

    @Test fun pickerOnlyListsActuallySupportedRoutes() {
        val text = Model(modelId = "generic-text-model")
        val google = Model(modelId = "gemini-test")
        val settings = Settings(providers = listOf(
            provider.copy(models = listOf(model, text)), ProviderSetting.Google(models = listOf(google)),
            provider.copy(id = Uuid.random(), enabled = false, models = listOf(model.copy(id = Uuid.random())))))
        assertEquals(listOf(model.id, google.id), settings.audioAnalysisProviders().flatMap { it.models }.map { it.id })
        assertEquals(listOf(model, text), (settings.providers.first() as ProviderSetting.OpenAI).models)
        assertThrows(IllegalArgumentException::class.java) { settings.withAudioAnalysisModel(text.id) }
    }

    @Test fun videoAndAudioAttachmentCapabilitiesStayDecoupled() {
        val enabled = Assistant(orbisAudioAnalysisEnabled = true)
        val settings = Settings(providers = listOf(provider), orbisAudioAnalysisModelId = model.id)
        // Video is now available for any enabled provider (keyframes/subtitles/native), while audio stays strictly gated.
        assertTrue(canPickVideoAttachment(provider))
        assertFalse(canPickVideoAttachment(provider.copy(enabled = false)))
        assertFalse(canPickVideoAttachment(null))
        assertTrue(canPickAudioAttachment(provider, settings, enabled))
        assertFalse(canPickAudioAttachment(provider, settings, enabled.copy(orbisAudioAnalysisEnabled = false)))
        assertFalse(canPickAudioAttachment(provider, settings.copy(orbisAudioAnalysisModelId = null), enabled))
        val google = ProviderSetting.Google()
        assertTrue(canPickVideoAttachment(google))
        assertTrue(canPickAudioAttachment(google, Settings(), Assistant()))
    }

    @Test fun realPreferencesReopenSelectionAndClearWithoutChangingOtherSettings() = runTest {
        val file = files.newFolder().resolve("audio.preferences_pb")
        val a = Assistant(name = "合成助手", orbisAudioAnalysisEnabled = true)
        suspend fun open(block: suspend (androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>) -> Unit) {
            val job = SupervisorJob()
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO), produceFile = { file })
            try { block(store) } finally { job.cancelAndJoin() }
        }
        // Search provider options include non-data classes; compare their serialized fields,
        // not JVM reference identity, across a real decoder/reopen boundary.
        fun tree(value: Settings) = JsonInstant.parseToJsonElement(
            JsonInstant.encodeToString(Settings.serializer(), value))
        lateinit var selectedSnapshot: Settings
        lateinit var clearedSnapshot: Settings
        open { store ->
            selectedSnapshot = SettingsStore.updatePersistedSettings(store, { it.copy(providers = listOf(provider), assistants = listOf(a),
                orbisAudioAnalysisModelId = model.id, titlePrompt = "synthetic title unchanged") })
            assertEquals(model.id.toString(), store.data.first()[SettingsStore.ORBIS_AUDIO_ANALYSIS_MODEL])
        }
        open { store ->
            val loaded = SettingsStore.readSettings(store.data.first())
            assertEquals(model.id, loaded.orbisAudioAnalysisModelId)
            // The normal decoder restores built-in assistants/providers; locate our fixture by ID.
            assertEquals(tree(selectedSnapshot), tree(loaded))
            assertEquals(a, loaded.assistants.single { it.id == a.id })
            clearedSnapshot = SettingsStore.updatePersistedSettings(store, { it.withAudioAnalysisModel(null) })
            assertEquals(tree(loaded.copy(orbisAudioAnalysisModelId = null,
                readRevision = loaded.readRevision + 1)), tree(clearedSnapshot))
            assertNull(store.data.first()[SettingsStore.ORBIS_AUDIO_ANALYSIS_MODEL])
        }
        open { store ->
            val loaded = SettingsStore.readSettings(store.data.first())
            assertNull(loaded.orbisAudioAnalysisModelId)
            assertEquals("synthetic title unchanged", loaded.titlePrompt)
            assertEquals(tree(clearedSnapshot), tree(loaded))
            assertEquals(a, loaded.assistants.single { it.id == a.id })
            assertEquals(provider, loaded.providers.single { it.id == provider.id })
        }
    }
}
