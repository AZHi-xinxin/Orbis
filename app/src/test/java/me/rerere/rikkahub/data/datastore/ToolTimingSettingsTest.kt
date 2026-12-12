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

class ToolTimingSettingsTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun newAndLegacySettingsKeepExistingTimingEnabled() {
        assertTrue(Settings().toolTimingHintsEnabled)
        assertTrue(SettingsStore.readSettings(emptyPreferences()).toolTimingHintsEnabled)
        val legacy = JsonInstant.decodeFromString(Settings.serializer(), """{"aiGlobalObservation":false}""")
        assertTrue(legacy.toolTimingHintsEnabled)
        assertFalse(legacy.aiGlobalObservation)
    }

    @Test fun backupRoundTripPreservesEachChoiceIndependentlyOfObservation() {
        for (enabled in listOf(false, true)) {
            val settings = Settings(aiGlobalObservation = false, toolTimingHintsEnabled = enabled)
            val restored = JsonInstant.decodeFromString(Settings.serializer(),
                JsonInstant.encodeToString(Settings.serializer(), settings))
            assertEquals(enabled, restored.toolTimingHintsEnabled)
            assertFalse(restored.aiGlobalObservation)
        }
    }

    @Test fun realDataStoreReopenPreservesOffThenOnAndOtherSettings() = runTest(timeout = 30.seconds) {
        val file = files.newFolder().resolve("tool-timing.preferences_pb")
        withStore(file) { store ->
            SettingsStore.updatePersistedSettings(store, {
                it.copy(toolTimingHintsEnabled = false, aiGlobalObservation = true, titlePrompt = "saved prompt")
            })
            assertEquals(false, store.data.first()[SettingsStore.TOOL_TIMING_HINTS_ENABLED])
        }
        withStore(file) { store ->
            val reopened = SettingsStore.readSettings(store.data.first())
            assertFalse(reopened.toolTimingHintsEnabled)
            assertTrue(reopened.aiGlobalObservation)
            assertEquals("saved prompt", reopened.titlePrompt)
            val changed = SettingsStore.updatePersistedSettings(store, { it.copy(aiGlobalObservation = false) })
            assertFalse(changed.toolTimingHintsEnabled)
            SettingsStore.updatePersistedSettings(store, { it.copy(toolTimingHintsEnabled = true) })
        }
        withStore(file) { store ->
            val reopened = SettingsStore.readSettings(store.data.first())
            assertTrue(reopened.toolTimingHintsEnabled)
            assertFalse(reopened.aiGlobalObservation)
            assertEquals("saved prompt", reopened.titlePrompt)
        }
    }

    private suspend fun withStore(file: File, block: suspend (DataStore<Preferences>) -> Unit) {
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO), produceFile = { file })
        try { block(store) } finally { job.cancelAndJoin() }
    }
}
