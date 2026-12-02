package me.rerere.rikkahub.data.datastore

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.orbis.audioanalysis.effectiveAudioSpeakerName
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class AudioSpeakerNameSettingsTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun oldAssistantDefaultsToGenericSpeakerAndPreservesExistingAudioSwitch() {
        val old = JsonInstant.decodeFromString(Assistant.serializer(), """{"orbisAudioAnalysisEnabled":true}""")
        assertTrue(old.orbisAudioAnalysisEnabled)
        assertFalse(old.orbisAudioSpeakerNameEnabled)
        assertEquals("", old.orbisAudioSpeakerName)
        assertEquals("说话者", effectiveAudioSpeakerName(old))
    }

    @Test fun eachNarrowEditPreservesTheOtherFieldAndOtherAssistantConfiguration() {
        val a = Assistant(name = "合成甲", systemPrompt = "unchanged", orbisAudioAnalysisEnabled = true)
        val b = Assistant(name = "合成乙", orbisAudioSpeakerNameEnabled = true, orbisAudioSpeakerName = "另一个标签")
        val initial = Settings(assistants = listOf(a, b), chatModelId = Uuid.random(), titlePrompt = "unchanged")
        val named = initial.withAssistantAudioSpeakerName(a.id, "  昕昕  ")
        assertEquals(initial.copy(assistants = listOf(a.copy(orbisAudioSpeakerName = "昕昕"), b)), named)
        assertEquals("说话者", effectiveAudioSpeakerName(named.assistants.first()))
        val enabled = named.withAssistantAudioSpeakerNameEnabled(a.id, true)
        assertEquals(named.copy(assistants = listOf(named.assistants.first().copy(orbisAudioSpeakerNameEnabled = true), b)), enabled)
        assertEquals("昕昕", effectiveAudioSpeakerName(enabled.assistants.first()))
        assertEquals(named, enabled.withAssistantAudioSpeakerNameEnabled(a.id, false))
        val empty = enabled.withAssistantAudioSpeakerName(a.id, " \t ")
        assertTrue(empty.assistants.first().orbisAudioSpeakerNameEnabled)
        assertTrue(empty.assistants.first().orbisAudioAnalysisEnabled)
        assertEquals("说话者", effectiveAudioSpeakerName(empty.assistants.first()))
        assertEquals(b, empty.assistants[1])
    }

    @Test fun unavailableOwnerAndUnreadySettingsCannotWriteAndLengthDoesNotSilentlyTruncate() {
        val a = Assistant(); val initial = Settings(assistants = listOf(a))
        assertEquals("字".repeat(40), initial.withAssistantAudioSpeakerName(a.id, "字".repeat(40)).assistants.single().orbisAudioSpeakerName)
        assertEquals("😀".repeat(20), initial.withAssistantAudioSpeakerName(a.id, "😀".repeat(20)).assistants.single().orbisAudioSpeakerName)
        assertThrows(IllegalArgumentException::class.java) { initial.withAssistantAudioSpeakerName(a.id, "字".repeat(41)) }
        assertThrows(IllegalArgumentException::class.java) { initial.withAssistantAudioSpeakerName(a.id, "😀".repeat(21)) }
        for (state in listOf(initial.copy(init = true), initial.copy(assistants = emptyList()))) {
            assertThrows(IllegalStateException::class.java) { state.withAssistantAudioSpeakerName(a.id, "名字") }
            assertThrows(IllegalStateException::class.java) { state.withAssistantAudioSpeakerNameEnabled(a.id, true) }
        }
        assertEquals("", a.orbisAudioSpeakerName)
    }

    @Test fun delayedTextSaveUsesLatestOwnerStateAndOldWholeSnapshotIsRejected() {
        val a = Assistant(name = "合成甲"); val b = Assistant(name = "合成乙")
        val rendered = Settings(assistants = listOf(a, b), readRevision = 10)
        val latest = rendered.copy(readRevision = 11, titlePrompt = "new title",
            assistants = listOf(a.copy(systemPrompt = "new prompt", orbisAudioSpeakerNameEnabled = true), b.copy(name = "乙的新名字")))
        val saved = latest.withAssistantAudioSpeakerName(a.id, "标签")
        assertEquals(latest.copy(assistants = listOf(latest.assistants.first().copy(orbisAudioSpeakerName = "标签"), latest.assistants[1])), saved)
        assertThrows(StaleSettingsSnapshotException::class.java) { SettingsStore.replaceFreshSnapshot(saved, rendered) }
        assertFalse(saved.assistants.first().orbisAudioAnalysisEnabled)
    }

    @Test fun realDataStoreReopenRetainsLabelAndNarrowChangesWithWholeSemanticTreeComparison() = runTest {
        val file = files.newFolder().resolve("speaker.preferences_pb")
        val model = Model(modelId = "qwen3.8-omni-flash")
        val provider = ProviderSetting.OpenAI(models = listOf(model))
        val a = Assistant(name = "合成甲", orbisAudioAnalysisEnabled = true)
        val b = Assistant(name = "合成乙")
        suspend fun open(block: suspend (androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>) -> Unit) {
            val job = SupervisorJob()
            val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO), produceFile = { file })
            try { block(store) } finally { job.cancelAndJoin() }
        }
        fun tree(s: Settings) = JsonInstant.parseToJsonElement(JsonInstant.encodeToString(Settings.serializer(), s))
        lateinit var frozen: Settings
        open { store ->
            SettingsStore.updatePersistedSettings(store, { it.copy(providers = listOf(provider), assistants = listOf(a, b),
                chatModelId = model.id, orbisAudioAnalysisModelId = model.id, titlePrompt = "unchanged") })
            val enabled = SettingsStore.updatePersistedSettings(store, { it.withAssistantAudioSpeakerNameEnabled(a.id, true) })
            frozen = SettingsStore.updatePersistedSettings(store, { it.withAssistantAudioSpeakerName(a.id, "  昕昕  ") })
            assertEquals(tree(enabled.copy(readRevision = enabled.readRevision + 1,
                assistants = enabled.assistants.map { if (it.id == a.id) it.copy(orbisAudioSpeakerName = "昕昕") else it })), tree(frozen))
        }
        open { store ->
            val loaded = SettingsStore.readSettings(store.data.first())
            assertEquals(tree(frozen), tree(loaded))
            assertEquals("昕昕", effectiveAudioSpeakerName(loaded.assistants.single { it.id == a.id }))
            frozen = SettingsStore.updatePersistedSettings(store, { it.withAssistantAudioSpeakerNameEnabled(a.id, false) })
            assertEquals(tree(loaded.copy(readRevision = loaded.readRevision + 1,
                assistants = loaded.assistants.map { if (it.id == a.id) it.copy(orbisAudioSpeakerNameEnabled = false) else it })), tree(frozen))
        }
        open { store ->
            val loaded = SettingsStore.readSettings(store.data.first())
            assertEquals(tree(frozen), tree(loaded))
            val target = loaded.assistants.single { it.id == a.id }
            assertEquals("昕昕", target.orbisAudioSpeakerName)
            assertEquals("说话者", effectiveAudioSpeakerName(target))
            assertTrue(target.orbisAudioAnalysisEnabled)
            assertEquals(b, loaded.assistants.single { it.id == b.id })
            assertEquals(provider, loaded.providers.single { it.id == provider.id })
            assertEquals(model.id, loaded.chatModelId)
            assertEquals(model.id, loaded.orbisAudioAnalysisModelId)
        }
    }
}
