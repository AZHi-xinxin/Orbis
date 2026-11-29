package me.rerere.rikkahub.data.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import me.rerere.rikkahub.data.model.ToolInitiative
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.time.Duration.Companion.seconds

class ToolInitiativeSettingsTest {
    @get:Rule val files = TemporaryFolder()

    @Test fun newAndLegacySettingsDefaultToNormalWithoutInjection() {
        assertEquals(ToolInitiative.NORMAL, Settings().toolInitiative)
        assertNull(SettingsStore.readSettings(emptyPreferences()).toolInitiative.prompt)
        val legacy = JsonInstant.decodeFromString(Settings.serializer(), """{"aiGlobalObservation":true}""")
        assertEquals(ToolInitiative.NORMAL, legacy.toolInitiative)
        val future = JsonInstant.decodeFromString(Settings.serializer(), """{"toolInitiative":"new-future-level"}""")
        assertEquals(ToolInitiative.NORMAL, future.toolInitiative)
    }

    @Test fun settingsRoundTripKeepsPreferenceSeparateFromObservationAndToolGrants() {
        val before = Settings(aiGlobalObservation = false, aiModelTimelineAwareness = false,
            toolInitiative = ToolInitiative.HIGH)
        val reopened = JsonInstant.decodeFromString(Settings.serializer(), JsonInstant.encodeToString(Settings.serializer(), before))
        assertEquals(ToolInitiative.HIGH, reopened.toolInitiative)
        assertFalse(reopened.aiGlobalObservation)
        assertFalse(reopened.aiModelTimelineAwareness)
        assertEquals(before.assistants, reopened.assistants)
        assertEquals(before.mcpServers, reopened.mcpServers)
    }

    @Test fun realDataStoreReopensAllChoicesAndPreservesIndependentPreferences() = runTest(timeout = 30.seconds) {
        val file = files.newFolder().resolve("initiative.preferences_pb")
        withStore(file) { store ->
            val initial = SettingsStore.updatePersistedSettings(store, { it.copy(titlePrompt = "synthetic saved prompt") })
            val high = SettingsStore.updatePersistedSettings(store, { it.copy(toolInitiative = ToolInitiative.HIGH) })
            assertEquals("high", store.data.first()[SettingsStore.TOOL_INITIATIVE])
            assertFalse(high.aiGlobalObservation)
            assertFalse(high.aiModelTimelineAwareness)
            assertEquals(initial.assistants, high.assistants)
            assertEquals(initial.mcpServers, high.mcpServers)
        }
        withStore(file) { store ->
            assertEquals(ToolInitiative.HIGH, SettingsStore.readSettings(store.data.first()).toolInitiative)
            val low = SettingsStore.updatePersistedSettings(store, {
                it.copy(toolInitiative = ToolInitiative.LOW, aiGlobalObservation = true)
            })
            assertTrue(low.aiGlobalObservation)
            assertEquals("low", store.data.first()[SettingsStore.TOOL_INITIATIVE])
        }
        withStore(file) { store ->
            assertEquals(ToolInitiative.LOW, SettingsStore.readSettings(store.data.first()).toolInitiative)
            val normal = SettingsStore.updatePersistedSettings(store, { it.copy(toolInitiative = ToolInitiative.NORMAL) })
            assertTrue(normal.aiGlobalObservation)
            assertEquals("synthetic saved prompt", normal.titlePrompt)
            assertEquals("normal", store.data.first()[SettingsStore.TOOL_INITIATIVE])
        }
        withStore(file) { store ->
            val normal = SettingsStore.readSettings(store.data.first())
            assertEquals(ToolInitiative.NORMAL, normal.toolInitiative)
            assertNull(normal.toolInitiative.prompt)
        }
    }

    @Test fun unknownStoredChoiceDoesNotBlockReadingOrRewriteDataDuringRead() = runTest(timeout = 30.seconds) {
        val file = files.newFolder().resolve("future.preferences_pb")
        withStore(file) { store ->
            store.edit { it[SettingsStore.TOOL_INITIATIVE] = "future-level" }
            val decoded = SettingsStore.readSettings(store.data.first())
            assertEquals(ToolInitiative.NORMAL, decoded.toolInitiative)
            assertNull(decoded.toolInitiative.prompt)
            assertEquals("future-level", store.data.first()[SettingsStore.TOOL_INITIATIVE])
        }
    }

    private suspend fun withStore(file: File, block: suspend (DataStore<Preferences>) -> Unit) {
        val job = SupervisorJob()
        val store = PreferenceDataStoreFactory.create(scope = CoroutineScope(job + Dispatchers.IO), produceFile = { file })
        try { block(store) } finally { job.cancelAndJoin() }
    }
}
