package me.rerere.rikkahub.data.orbis.plugins

import android.app.Application
import android.content.Context
import android.util.AtomicFile
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.ai.mcp.*
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.mcpToolsForAssistant
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.FilesRepository
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import kotlin.uuid.Uuid

/** Isolated emulator only. The AppScope is cancelled BEFORE manager construction: these tests
 * cannot open OAuth, perform discovery, access an account or send a network request. */
@RunWith(AndroidJUnit4::class)
class PluginMcpScopeDeviceTest {
    private class Fixture : AutoCloseable {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        init {
            check(InstrumentationRegistry.getInstrumentation() is IsolatedGenerationLoopRunner)
            check(context.applicationContext.javaClass == Application::class.java)
            check(GlobalContext.getOrNull() == null)
        }
        val dormant = AppScope().also { it.cancel() }
        val owner = Assistant(localTools = listOf(LocalToolOption.PersonalPlugins))
        val settings = SettingsStore(context, dormant).also { it.settingsFlow.value = Settings(assistants = listOf(owner), assistantId = owner.id, mcpServers = emptyList()) }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val manager = McpManager(settings, dormant, FilesManager(context, FilesRepository(db.managedFileDao()), dormant))
        val repo = openPlugins(context, owner.id.toString())
        val grants = pluginGrants(context, owner.id.toString())
        val body = PluginManifest("mcp_probe", "合成插件", "仅隔离验证", "不连接任何实际服务", "return {};",
            permissions = listOf("network", "mcp.connection", "mcp.call"), networkHosts = listOf("api.suno.com", "studio-api-prod.suno.com"))
        var entry = repo.propose(body, null, 0).let { pending ->
            grants.approve(pending.id, pending.versions.single(), body.permissions.toSet(), null)
            repo.activate(pending.id, pending.revision, 1)
        }
        val policy = PluginMcpPolicy(settings) { context }
        val ids = mutableSetOf<String>()
        init {
            startKoin { modules(module {
                single<Context> { context }; single { settings }; single { manager }
                single { PebbleEngine.Builder().build() }
            }) }
            try {
                // A synthetic UI snapshot is not a trusted disk read. Keep the manager dormant,
                // but initialize the real read/write guard before testing settings transactions.
                runBlocking { withTimeout(10_000) {
                    check(!settings.settingsFlowRaw.first().init)
                    check(settings.update { latest -> latest.copy(assistants = listOf(owner),
                        assistantId = owner.id, mcpServers = emptyList()) })
                    val initialized = settings.settingsFlow.value
                    // Real settings reads restore built-in assistants alongside this synthetic owner.
                    check(initialized.assistantId == owner.id)
                    check(initialized.assistants.single { it.id == owner.id }.localTools == owner.localTools)
                    check(initialized.mcpServers.isEmpty())
                } }
            } catch (failure: Throwable) {
                stopKoin(); db.close()
                throw failure
            }
        }
        suspend fun connect(onDispatch: () -> Unit = {}, checkPermission: (String) -> Unit = {}) = pluginMcpRequest(context, owner.id.toString(), entry.id,
            entry.active()!!.hash, "mcp.connection", buildJsonObject { put("action", "connect"); put("url", "https://api.suno.com/mcp") }, checkPermission, onDispatch)
            .also { readPluginMcpBinding(context, owner.id.toString(), entry.id)?.let { ids += it.serverId } }
        fun config() = settings.settingsFlow.value.mcpServers.single()
        fun binding() = readPluginMcpBinding(context, owner.id.toString(), entry.id)!!
        override fun close() {
            settings.settingsFlow.value.mcpServers.forEach { policy.cancel(it.id) }
            readPluginMcpBinding(context, owner.id.toString(), entry.id)?.let { ids += it.serverId }
            stopKoin(); db.close()
            repo.root.deleteRecursively()
            File(context.noBackupFilesDir, "personal-plugin-grants/${owner.id}").deleteRecursively()
            File(context.noBackupFilesDir, "personal-plugin-mcp/${owner.id}").deleteRecursively()
            ids.forEach { File(context.noBackupFilesDir, "personal-plugin-mcp-retired/$it.json").delete() }
        }
    }

    @Test fun explicitConnectReturnsAuthorizingBeforeQueuedOAuthWorkRuns() = runBlocking {
        Fixture().use { f ->
            // The cancelled AppScope prevents every OAuth coroutine from running or networking.
            // Both the first click and a retry must still return the new state synchronously.
            val first = f.connect()
            assertEquals("authorizing", first["status"]?.jsonPrimitive?.content)
            val config = f.config()
            assertEquals(McpStatus.Authorizing, f.manager.syncingStatus.value[config.id])
            f.manager.cancelAuthorization(config)
            assertEquals(McpStatus.NeedsAuthorization, f.manager.syncingStatus.value[config.id])
            val retry = f.connect()
            assertEquals("authorizing", retry["status"]?.jsonPrimitive?.content)
            assertEquals(McpStatus.Authorizing, f.manager.syncingStatus.value[config.id])
        }
    }

    @Test fun renamedConnectionCannotEnterAnyAssistantsOrdinaryMcpTools() = runBlocking {
        Fixture().use { f ->
            f.connect(); val original = f.config(); assertTrue(f.policy.allowed(original))
            val renamed = original.clone(commonOptions = original.commonOptions.copy(name = "ordinary", tools = listOf(McpTool(name = "synthetic"))))
            val other = Assistant(mcpServers = setOf(renamed.id))
            f.settings.settingsFlow.value = f.settings.settingsFlow.value.copy(assistants = listOf(f.owner, other), mcpServers = listOf(renamed))
            assertTrue(isPluginMcpConfig(renamed, f.context)); assertFalse(f.policy.allowed(renamed))
            assertTrue(mcpToolsForAssistant(f.settings.settingsFlow.value, other).isEmpty())
            val failure = runCatching { f.manager.callTool(renamed.id, "synthetic", JsonObject(emptyMap())) }.exceptionOrNull()
            assertEquals("plugin_human_action_required", failure?.message)
            assertTrue(f.policy.allowed(McpServerConfig.StreamableHTTPServer(commonOptions = McpCommonOptions(name = "ordinary"), url = "http://127.0.0.1:1/mcp")))
        }
    }

    @Test fun masterSwitchOwnerGrantAndPluginDisableInvalidateLiveScope() = runBlocking {
        Fixture().use { f ->
            f.connect(); val config = f.config(); val baseline = f.settings.settingsFlow.value
            f.settings.settingsFlow.value = baseline.copy(assistants = listOf(f.owner.copy(localTools = emptyList())))
            assertFalse(f.policy.allowed(config))
            f.settings.settingsFlow.value = baseline.copy(assistants = emptyList()); assertFalse(f.policy.allowed(config))
            f.settings.settingsFlow.value = baseline; assertTrue(f.policy.allowed(config))
            f.grants.revoke(f.entry.id); assertFalse(f.policy.allowed(config))
            f.grants.approve(f.entry.id, f.entry.active()!!, f.body.permissions.toSet(), null)
            f.entry = f.repo.setEnabled(f.entry.id, f.entry.revision, false)
            assertFalse(f.policy.allowed(config))
        }
    }

    @Test fun disconnectAndUninstallCannotBeUndoneByGenericEnableOrRename() = runBlocking {
        Fixture().use { f ->
            f.connect(); val config = f.config()
            disablePluginMcpConnection(f.context, f.owner.id.toString(), f.entry.id, f.settings)
            f.settings.settingsFlow.value = f.settings.settingsFlow.value.copy(mcpServers = listOf(config))
            assertFalse(f.policy.allowed(config)); assertFalse(f.binding().connectionEnabled)
            disablePluginMcpConnection(f.context, f.owner.id.toString(), f.entry.id, f.settings, remove = true)
            val renamed = config.clone(commonOptions = config.commonOptions.copy(name = "restored"))
            f.settings.settingsFlow.value = f.settings.settingsFlow.value.copy(mcpServers = listOf(renamed))
            assertTrue(isPluginMcpConfig(renamed, f.context)); assertFalse(f.policy.allowed(renamed)); assertTrue(f.binding().retired)
        }
    }

    @Test fun permissionFailureImmediatelyAfterEnableRollsBackHostAndSettings() = runBlocking {
        Fixture().use { f ->
            var checks = 0
            val result = runCatching { f.connect { permission ->
                if (permission == "mcp.connection" && ++checks == 3) {
                    f.entry = f.repo.setEnabled(f.entry.id, f.entry.revision, false)
                    error("synthetic_permission_revoked")
                }
            } }
            assertEquals("synthetic_permission_revoked", result.exceptionOrNull()?.message)
            assertFalse(f.config().commonOptions.enable); assertFalse(f.binding().connectionEnabled)
            assertFalse(f.policy.allowed(f.config()))
        }
    }

    @Test fun postDispatchPermissionFailureInMcpConnectMarksDispatchedNeverNotStarted() = runBlocking {
        Fixture().use { f ->
            var checks = 0
            var dispatched = false
            val result = runCatching {
                f.connect(
                    checkPermission = { permission ->
                        if (permission == "mcp.connection" && ++checks == 4) {
                            error("plugin_permission_denied")
                        }
                    },
                    onDispatch = { dispatched = true },
                )
            }
            val failure = result.exceptionOrNull()
            assertNotNull(failure)
            assertEquals("plugin_permission_denied", pluginError(failure!!))
            assertTrue("Post-startAuthorization check must happen after onDispatch()", dispatched)
            assertFalse(
                "Post-dispatch plugin_permission_denied must NEVER be classified as not_started",
                pluginHostCallRejectedBeforeExecution(failure, "plugin_permission_denied", dispatched),
            )
            assertFalse(f.config().commonOptions.enable)
        }
    }

    @Test fun newVersionUsesNewServerIdAndOldIdentityIsNeverReauthorized() = runBlocking {
        Fixture().use { f ->
            f.connect(); val oldConfig = f.config(); val oldBinding = f.binding()
            val pending = f.repo.propose(f.body.copy(summary = "新版合成说明"), f.entry.id, f.entry.revision)
            val version = pending.versions.last()
            f.grants.approve(pending.id, version, f.body.permissions.toSet(), null)
            f.entry = f.repo.activate(pending.id, pending.revision, version.number)
            assertFalse(f.policy.allowed(oldConfig))
            f.connect(); assertNotEquals(oldConfig.id, f.config().id)
            assertTrue(f.policy.allowed(f.config())); assertFalse(f.policy.allowed(oldConfig))
            val renamedOld = oldConfig.clone(commonOptions = oldConfig.commonOptions.copy(name = "old_restored"))
            assertTrue(isPluginMcpConfig(renamedOld, f.context))
            assertTrue(allPluginMcpBindings(f.context).any { it.serverId == oldBinding.serverId && it.retired })
            assertFalse(f.config().commonOptions.oauth!!.isAuthorized)
        }
    }
}
