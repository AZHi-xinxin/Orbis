package me.rerere.rikkahub.ui.pages.chat

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dokar.sonner.rememberToasterState
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.boundary.AssistantBoundary
import me.rerere.rikkahub.data.orbis.boundary.BOUNDARY_CATEGORIES
import me.rerere.rikkahub.data.orbis.boundary.BoundaryChoice
import me.rerere.rikkahub.data.orbis.boundary.BoundaryHost
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.ai.ModelSelector
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ModelSelectionPersistenceAndUiDeviceTest {
    @get:Rule
    val compose = createShellComposeRule()

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    companion object {
        @Volatile
        private var sharedStore: SettingsStore? = null
        private val sharedScope = AppScope()

        @Synchronized
        private fun ensureStore(appContext: Context): SettingsStore {
            sharedStore?.let { return it }
            if (GlobalContext.getOrNull() != null) stopKoin()
            val lazyStore = lazy { SettingsStore(appContext, sharedScope) }
            startKoin {
                modules(
                    module {
                        single<PebbleEngine> { PebbleEngine.Builder().build() }
                        single<SettingsStore> { lazyStore.value }
                        single { ProviderManager(OkHttpClient(), appContext) }
                    }
                )
            }
            return lazyStore.value.also { sharedStore = it }
        }
    }

    private fun withIsolatedSettingsStore(
        block: suspend (store: SettingsStore, boundaryHost: BoundaryHost) -> Unit,
    ) = runBlocking {
        val store = ensureStore(context.applicationContext)
        val originalSettings = withTimeout(5_000) {
            store.settingsFlow.first { !it.init }
        }
        val boundaryHost = BoundaryHost.get(context)
        try {
            block(store, boundaryHost)
        } finally {
            runCatching {
                store.update { originalSettings.copy(readRevision = it.readRevision) }
            }
        }
    }

    @Test
    fun realAndroidPersistenceClearsBoundaryOverrideAndSurvivesReload() = withIsolatedSettingsStore { store, boundaryHost ->
        val ownerId = Uuid.random()
        val ownerKey = ownerId.toString()
        val modelAlpha = Model(modelId = "persist-alpha", displayName = "Persist Alpha", type = ModelType.CHAT)
        val modelBeta = Model(modelId = "persist-beta", displayName = "Persist Beta", type = ModelType.CHAT)
        val modelBlocked = Model(modelId = "persist-blocked", displayName = "Persist Blocked", type = ModelType.CHAT)
        val provider = ProviderSetting.OpenAI(
            name = "PersistTestProvider",
            enabled = true,
            models = listOf(modelAlpha, modelBeta, modelBlocked),
        )
        val assistant = Assistant(
            id = ownerId,
            name = "PersistTester",
            chatModelId = modelAlpha.id,
        )

        try {
            val saved = store.update { current ->
                current.copy(
                    assistants = listOf(assistant),
                    assistantId = ownerId,
                    providers = listOf(provider),
                )
            }
            assertTrue(saved)

            boundaryHost.update(ownerKey) {
                AssistantBoundary(
                    grants = BOUNDARY_CATEGORIES,
                    models = mapOf(modelBlocked.id.toString() to BoundaryChoice(enabled = false)),
                    modelOverride = "stale-override-model",
                )
            }

            // 1. Stale snapshot guard leaves persisted model and boundary override intact.
            store.updateAssistantModel(ownerId, modelBeta.id) { false }
            assertEquals(
                modelAlpha.id,
                store.settingsFlow.value.assistants.single { it.id == ownerId }.chatModelId,
            )
            assertEquals("stale-override-model", boundaryHost.state(ownerKey).modelOverride)

            // 2. Boundary-disabled model guard throws and preserves existing state.
            try {
                store.updateAssistantModel(ownerId, modelBlocked.id) { current ->
                    conversationComposerCanSelectModel(current, ownerId, modelBlocked.id)
                }
                fail("Expected disabled model selection to fail")
            } catch (_: IllegalArgumentException) {
                // Expected.
            }
            assertEquals(
                modelAlpha.id,
                store.settingsFlow.value.assistants.single { it.id == ownerId }.chatModelId,
            )
            assertEquals("stale-override-model", boundaryHost.state(ownerKey).modelOverride)

            // 3. Valid human selection updates DataStore and atomically clears modelOverride on disk.
            store.updateAssistantModel(ownerId, modelBeta.id) { current ->
                conversationComposerCanSelectModel(current, ownerId, modelBeta.id)
            }
            val boundaryFile = File(context.filesDir, "orbis-boundaries/state.json")
            val settingsFile = File(context.filesDir, "datastore/settings.preferences_pb")
            assertTrue(settingsFile.exists())
            assertTrue(boundaryFile.exists())
            val persistedBoundaryJson = boundaryFile.readText()
            assertTrue(!persistedBoundaryJson.contains("stale-override-model"))
            val boundaryState = boundaryHost.state(ownerKey)
            assertNull(boundaryState.modelOverride)
            assertTrue(boundaryState.events.any { it.actor == "human" && it.action == "select_model" && it.target == modelBeta.id.toString() })

            val reloadedStore = SettingsStore(context.applicationContext, AppScope().also { it.cancel() })
            val reloadedSettings = withTimeout(5_000) {
                reloadedStore.settingsFlowRaw.first { !it.init }
            }
            assertEquals(
                modelBeta.id,
                reloadedSettings.assistants.single { it.id == ownerId }.chatModelId,
            )
        } finally {
            boundaryHost.update(ownerKey) { AssistantBoundary() }
        }
    }

    @Test
    fun chatComposerModelSelectorUiClearsOverrideAndPersistsSelection() = withIsolatedSettingsStore { store, boundaryHost ->
        val ownerId = Uuid.random()
        val ownerKey = ownerId.toString()
        val modelAlpha = Model(modelId = "composer-alpha", displayName = "Composer Alpha", type = ModelType.CHAT)
        val modelBeta = Model(modelId = "composer-beta", displayName = "Composer Beta", type = ModelType.CHAT)
        val modelGamma = Model(modelId = "composer-gamma", displayName = "Composer Gamma", type = ModelType.CHAT)
        val provider = ProviderSetting.OpenAI(
            name = "ComposerTestProvider",
            enabled = true,
            models = listOf(modelAlpha, modelBeta, modelGamma),
        )
        val assistant = Assistant(
            id = ownerId,
            name = "ComposerTester",
            chatModelId = modelAlpha.id,
        )

        try {
            assertTrue(
                store.update { current ->
                    current.copy(
                        assistants = listOf(assistant),
                        assistantId = ownerId,
                        providers = listOf(provider),
                    )
                }
            )
            boundaryHost.update(ownerKey) {
                AssistantBoundary(
                    grants = BOUNDARY_CATEGORIES,
                    modelOverride = "composer-stale-override",
                )
            }

            var activeConversationOwnerId by mutableStateOf(ownerId)

            compose.setContent {
                val currentSettings by store.settingsFlow.collectAsState()
                val scope = rememberCoroutineScope()
                val toaster = rememberToasterState()
                val currentOwner = currentSettings.assistants.singleOrNull { it.id == ownerId }
                MaterialTheme {
                    CompositionLocalProvider(
                        LocalSettings provides currentSettings,
                        LocalNavController provides Navigator(mutableListOf()),
                        LocalToaster provides toaster,
                    ) {
                        Column {
                            ModelSelector(
                                modelId = currentOwner?.chatModelId,
                                providers = currentSettings.providers,
                                type = ModelType.CHAT,
                                modifier = Modifier.testTag("chat-composer-model"),
                                onSelect = { chosen ->
                                    scope.launch {
                                        store.updateAssistantModel(ownerId, chosen.id) { current ->
                                            activeConversationOwnerId == ownerId &&
                                                conversationComposerCanSelectModel(current, ownerId, chosen.id)
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            compose.onNodeWithTag("chat-composer-model").assertTextContains("Composer Alpha")
            compose.onNodeWithTag("chat-composer-model").performClick()
            waitForNodeText(compose, "Composer Beta")
            compose.onNodeWithText("Composer Beta").performClick()

            compose.waitUntil(5_000) {
                store.settingsFlow.value.assistants.singleOrNull { it.id == ownerId }?.chatModelId == modelBeta.id &&
                    boundaryHost.state(ownerKey).modelOverride == null
            }
            compose.onNodeWithTag("chat-composer-model").assertTextContains("Composer Beta")

            // Switching the active owner simulates a stale picker turn: selection must not overwrite Beta.
            activeConversationOwnerId = Uuid.random()
            compose.onNodeWithTag("chat-composer-model").performClick()
            waitForNodeText(compose, "Composer Gamma")
            compose.onNodeWithText("Composer Gamma").performClick()
            compose.waitForIdle()

            assertEquals(
                modelBeta.id,
                store.settingsFlow.value.assistants.single { it.id == ownerId }.chatModelId,
            )
            compose.onNodeWithTag("chat-composer-model").assertTextContains("Composer Beta")
        } finally {
            boundaryHost.update(ownerKey) { AssistantBoundary() }
        }
    }

    @Test
    fun gardenQuickChatModelSelectorUiEnforcesOwnerGuardAndClearsOverride() = withIsolatedSettingsStore { store, boundaryHost ->
        val ownerId = Uuid.random()
        val ownerKey = ownerId.toString()
        val modelAlpha = Model(modelId = "garden-alpha", displayName = "Garden Alpha", type = ModelType.CHAT)
        val modelBeta = Model(modelId = "garden-beta", displayName = "Garden Beta", type = ModelType.CHAT)
        val modelDisabled = Model(modelId = "garden-gamma", displayName = "Garden Gamma", type = ModelType.CHAT)
        val provider = ProviderSetting.OpenAI(
            name = "GardenTestProvider",
            enabled = true,
            models = listOf(modelAlpha, modelBeta, modelDisabled),
        )
        val assistant = Assistant(
            id = ownerId,
            name = "GardenTester",
            chatModelId = modelAlpha.id,
        )

        try {
            assertTrue(
                store.update { current ->
                    current.copy(
                        assistants = listOf(assistant),
                        assistantId = ownerId,
                        providers = listOf(provider),
                    )
                }
            )
            boundaryHost.update(ownerKey) {
                AssistantBoundary(
                    grants = BOUNDARY_CATEGORIES,
                    models = mapOf(modelDisabled.id.toString() to BoundaryChoice(enabled = false)),
                    modelOverride = "garden-stale-override",
                )
            }

            var notice by mutableStateOf<String?>(null)
            compose.setContent {
                val currentSettings by store.settingsFlow.collectAsState()
                val scope = rememberCoroutineScope()
                val toaster = rememberToasterState()
                val currentOwner = currentSettings.assistants.singleOrNull { it.id == ownerId }
                MaterialTheme {
                    CompositionLocalProvider(
                        LocalSettings provides currentSettings,
                        LocalNavController provides Navigator(mutableListOf()),
                        LocalToaster provides toaster,
                    ) {
                        Column {
                            notice?.let { Text(it, modifier = Modifier.testTag("garden-quick-chat-notice")) }
                            ModelSelector(
                                modelId = currentOwner?.chatModelId,
                                providers = currentSettings.providers,
                                type = ModelType.CHAT,
                                modifier = Modifier.testTag("garden-quick-chat-model"),
                                onSelect = { chosen ->
                                    scope.launch {
                                        try {
                                            store.updateAssistantModel(ownerId, chosen.id) { current ->
                                                current.assistantId == ownerId &&
                                                    conversationComposerCanSelectModel(current, ownerId, chosen.id)
                                            }
                                            notice = null
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (_: Exception) {
                                            notice = "聊天模型未能保存，请回原窗口核对。"
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }

            compose.onNodeWithTag("garden-quick-chat-model").assertTextContains("Garden Alpha")
            compose.onNodeWithTag("garden-quick-chat-model").performClick()
            waitForNodeText(compose, "Garden Gamma")
            compose.onNodeWithText("Garden Gamma").performClick()

            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("聊天模型未能保存，请回原窗口核对。").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(
                modelAlpha.id,
                store.settingsFlow.value.assistants.single { it.id == ownerId }.chatModelId,
            )
            assertEquals("garden-stale-override", boundaryHost.state(ownerKey).modelOverride)

            compose.onNodeWithTag("garden-quick-chat-model").performClick()
            waitForNodeText(compose, "Garden Beta")
            compose.onNodeWithText("Garden Beta").performClick()

            compose.waitUntil(5_000) {
                store.settingsFlow.value.assistants.singleOrNull { it.id == ownerId }?.chatModelId == modelBeta.id &&
                    boundaryHost.state(ownerKey).modelOverride == null
            }
            compose.onNodeWithTag("garden-quick-chat-model").assertTextContains("Garden Beta")
        } finally {
            boundaryHost.update(ownerKey) { AssistantBoundary() }
        }
    }

    private fun waitForNodeText(rule: AndroidComposeTestRule<*, *>, text: String) {
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
