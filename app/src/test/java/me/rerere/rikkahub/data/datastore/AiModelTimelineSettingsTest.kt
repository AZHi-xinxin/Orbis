package me.rerere.rikkahub.data.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.time.Duration.Companion.seconds

class AiModelTimelineSettingsTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun newAndLegacySettingsLeaveTimelineAwarenessOff() {
        assertFalse(Settings().aiModelTimelineAwareness)
        assertFalse(SettingsStore.readSettings(emptyPreferences()).aiModelTimelineAwareness)
        val legacy = JsonInstant.decodeFromString(Settings.serializer(), """{"aiGlobalObservation":true}""")
        assertTrue(legacy.aiGlobalObservation)
        assertFalse(legacy.aiModelTimelineAwareness)
    }

    @Test fun backupRoundTripPreservesChildChoiceWhenParentIsOff() {
        val settings = Settings(aiGlobalObservation = false, aiModelTimelineAwareness = true)
        val reopened = JsonInstant.decodeFromString(Settings.serializer(),
            JsonInstant.encodeToString(Settings.serializer(), settings))
        assertFalse(reopened.aiGlobalObservation)
        assertTrue(reopened.aiModelTimelineAwareness)
    }

    @Test fun realDataStoreReopenRetainsChildAcrossParentOffAndOn() = runTest(timeout = 30.seconds) {
        val file = files.newFolder().resolve("timeline.preferences_pb")
        withStore(file) { store ->
            SettingsStore.updatePersistedSettings(store, {
                it.copy(aiGlobalObservation = true, aiModelTimelineAwareness = true, titlePrompt = "saved prompt")
            })
            val parentOff = SettingsStore.updatePersistedSettings(store, { it.copy(aiGlobalObservation = false) })
            assertFalse(parentOff.aiGlobalObservation)
            assertTrue(parentOff.aiModelTimelineAwareness)
            assertEquals(true, store.data.first()[SettingsStore.AI_MODEL_TIMELINE_AWARENESS])
        }
        withStore(file) { store ->
            val reopened = SettingsStore.readSettings(store.data.first())
            assertFalse(reopened.aiGlobalObservation)
            assertTrue(reopened.aiModelTimelineAwareness)
            assertEquals("saved prompt", reopened.titlePrompt)
            val parentOn = SettingsStore.updatePersistedSettings(store, { it.copy(aiGlobalObservation = true) })
            assertTrue(parentOn.aiModelTimelineAwareness)
            val childOff = SettingsStore.updatePersistedSettings(store, { it.copy(aiModelTimelineAwareness = false) })
            assertTrue(childOff.aiGlobalObservation)
            assertFalse(childOff.aiModelTimelineAwareness)
            assertEquals("saved prompt", childOff.titlePrompt)
        }
        withStore(file) { store ->
            val reopened = SettingsStore.readSettings(store.data.first())
            assertTrue(reopened.aiGlobalObservation)
            assertFalse(reopened.aiModelTimelineAwareness)
        }
    }

    private suspend fun withStore(file: File, block: suspend (DataStore<Preferences>) -> Unit) {
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO), produceFile = { file })
        try { block(store) } finally { job.cancelAndJoin() }
    }
}
