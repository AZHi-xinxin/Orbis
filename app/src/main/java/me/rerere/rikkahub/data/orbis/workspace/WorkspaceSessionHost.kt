package me.rerere.rikkahub.data.orbis.workspace

import android.content.Context
import android.content.Intent
import android.util.AtomicFile
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.WorkspaceSessionService
import me.rerere.workspace.*
import org.koin.core.context.GlobalContext
import java.io.File

/** Human consent and runtime data are local-only; neither is included in ordinary backups. */
class WorkspaceSessionHost private constructor(private val context: Context) {
    private val policyLock=Any()
    private val revision = MutableStateFlow(0L)
    val changes = revision.asStateFlow()
    private val sessionLabels = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val presetSessions = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun labelForSession(sessionId: String): String? = sessionLabels[sessionId]
    fun activeSessionForPreset(root: String, presetId: String): String? {
        val sid = presetSessions["$root:$presetId"] ?: return null
        return sid.takeIf { id -> sessions.humanList(root).any { it.id == id && it.active } }
    }
    fun startPreset(scope: WorkspaceSessionScope, preset: WorkspaceServicePreset): WorkspaceSessionReceipt {
        val receipt = start(
            scope = scope,
            requestId = "human-preset-${preset.id}-${java.util.UUID.randomUUID()}",
            command = preset.command,
            cwd = preset.cwd,
        )
        sessionLabels[receipt.sessionId] = preset.name
        presetSessions["${scope.root}:${preset.id}"] = receipt.sessionId
        revision.value = revision.value + 1
        return receipt
    }
    val sessions: WorkspaceSessions by lazy {
        WorkspaceSessions(File(context.noBackupFilesDir,"workspace-sessions/runs"),
            shellHealth = GlobalContext.get().get<WorkspaceRepository>().shellHealth,
            starter = { scope,command,cwd ->
                check(allowed(scope)) { "workspace_session_disabled_or_unbound" }
                val repo=GlobalContext.get().get<WorkspaceRepository>()
                val workspace=runBlocking { repo.getById(scope.workspace) }
                check(workspace?.root==scope.root && workspace.shellStatus==WorkspaceShellStatus.READY.name) { "workspace_rootfs_missing" }
                // Start on the session's dedicated waiting worker, not a temporary coroutine thread.
                GlobalContext.get().get<WorkspaceManager>().startSessionProcess(scope.root,command,cwd)
            }, allowed = ::allowed, changed = { revision.value=revision.value+1 })
    }
    private fun policy(root: String): AtomicFile {
        require(root.matches(Regex("[a-zA-Z0-9_-]{1,100}")))
        return AtomicFile(File(context.noBackupFilesDir,"workspace-sessions/policy/$root.enabled"))
    }
    fun enabled(root: String): Boolean = synchronized(policyLock) { runCatching {
        policy(root).openRead().use { it.readBytes().contentEquals("enabled-v1".toByteArray()) }
    }.getOrDefault(false) }
    fun setEnabled(root: String,value: Boolean) {
        synchronized(policyLock) {
            val target=policy(root); target.baseFile.parentFile!!.mkdirs()
            val bytes=(if(value) "enabled-v1" else "disabled-v1").toByteArray()
            val stream=target.startWrite()
            try { stream.write(bytes); target.finishWrite(stream) }
            catch(e: Exception) { target.failWrite(stream); throw e }
            check(target.openRead().use { it.readBytes().contentEquals(bytes) }) { "workspace_session_policy_save_failed" }
        }
        // Do not hold policyLock while taking the engine lock (allowed reads in the opposite direction).
        if(!value) sessions.stopRoot(root)
        revision.value=revision.value+1
    }
    fun allowed(scope: WorkspaceSessionScope): Boolean = enabled(scope.root) &&
        GlobalContext.get().get<SettingsStore>().settingsFlow.value.assistants.any {
            it.id.toString()==scope.owner && it.workspaceId?.toString()==scope.workspace
        }
    fun start(scope: WorkspaceSessionScope,requestId: String,command: String,cwd: String): WorkspaceSessionReceipt {
        val receipt=sessions.prepare(scope,requestId,command,cwd)
        // Same request returns its existing receipt. The service launch itself is repeat-safe;
        // launchPending has a single claim and never reruns an exited command.
        if(receipt.status=="pending") try {
            ContextCompat.startForegroundService(context,Intent(context,WorkspaceSessionService::class.java)
                .putExtra("session",receipt.sessionId))
        } catch(_: Exception) { sessions.failPending(receipt.sessionId,"workspace_foreground_unavailable") }
        return sessions.lookup(scope,requestId) ?: receipt
    }
    companion object {
        @Volatile private var instance: WorkspaceSessionHost?=null
        fun get(context: Context): WorkspaceSessionHost = instance ?: synchronized(this) {
            instance ?: WorkspaceSessionHost(context.applicationContext).also { instance=it }
        }
    }
}
