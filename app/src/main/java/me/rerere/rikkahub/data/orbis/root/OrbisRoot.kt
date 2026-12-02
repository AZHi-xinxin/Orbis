package me.rerere.rikkahub.data.orbis.root

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.shizuku.IOrbisShizuku
import me.rerere.rikkahub.data.orbis.shizuku.OrbisShizuku
import me.rerere.rikkahub.data.orbis.shizuku.shizukuLaunchCommand
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object OrbisRoot {
    private data class Binding(val connection: ServiceConnection, val service: IOrbisShizuku)
    @Volatile private var binding: Binding? = null
    private val mutex = Mutex()

    // Merely visiting settings or asking status never starts su or displays an authorization prompt.
    fun status(): JsonObject {
        val ready = binding?.service?.asBinder()?.pingBinder() == true
        return buildJsonObject {
            put("su_found", System.getenv("PATH").orEmpty().split(':').any { File(it, "su").canExecute() })
            put("ready", ready); put("connected", ready)
            if (ready) put("uid", 0)
            put("mode", if (ready) "root" else "unavailable")
            put("setup", "工具与娱乐→任务与能力→Root。手机需已有真正Root；点击申请授权，由Magisk/KernelSU等管理器授权Orbis。这里不会解锁或刷机。")
        }
    }

    suspend fun disconnect() = withContext(Dispatchers.Main.immediate) {
        mutex.withLock {
            binding?.let { RootService.unbind(it.connection) }
            binding = null
            withContext(Dispatchers.IO) { runCatching { Shell.getCachedShell()?.close() } }
        }
    }

    private suspend fun service(context: Context): IOrbisShizuku = withContext(Dispatchers.Main.immediate) {
        mutex.withLock {
            binding?.takeIf { it.service.asBinder().pingBinder() }?.let { return@withLock it.service }
            binding = null
            val root = withContext(Dispatchers.IO) {
                // A previous denial may have produced a non-root fallback shell. Close it so a
                // deliberate new request can ask the root manager again; never run commands in it.
                Shell.getCachedShell()?.takeIf { !it.isRoot }?.close()
                Shell.getShell().isRoot
            }
            check(root) { "root_unavailable_or_denied：手机未Root，或Root管理器未授权Orbis。" }
            var connection: ServiceConnection? = null
            try {
                val remote = withTimeout(15_000) {
                    suspendCancellableCoroutine<IOrbisShizuku> { continuation ->
                        val conn = object : ServiceConnection {
                            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                                if (!continuation.isActive) return
                                if (binder != null && binder.pingBinder()) continuation.resume(IOrbisShizuku.Stub.asInterface(binder))
                                else continuation.resumeWithException(IllegalStateException("root_service_disconnected"))
                            }
                            override fun onServiceDisconnected(name: ComponentName?) {
                                if (binding?.connection === this) binding = null
                                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("root_service_disconnected"))
                            }
                        }
                        connection = conn
                        try { RootService.bind(Intent(context, OrbisRootService::class.java), conn) }
                        catch (e: Exception) { continuation.resumeWithException(e) }
                    }
                }
                check(withContext(Dispatchers.IO) { remote.uid } == 0) { "root_uid_required" }
                binding = Binding(connection!!, remote)
                remote
            } catch (e: Exception) {
                connection?.let { runCatching { RootService.unbind(it) } }
                throw e
            }
        }
    }

    suspend fun request(context: Context, args: JsonObject, allowed: () -> Unit = {}): JsonObject {
        try {
            allowed()
            val action = args["action"]?.jsonPrimitive?.content ?: "status"
            if (action == "status") return status()
            val command = when (action) {
                "authorize" -> null
                "exec" -> args["command"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: error("root_command_required")
                "launch" -> shizukuLaunchCommand(args["package"]?.jsonPrimitive?.content ?: context.packageName, android.os.Process.myUid() / 100000)
                else -> error("root_action_invalid")
            }
            val timeout = args["timeout_ms"]?.jsonPrimitive?.longOrNull ?: 60_000L
            require(timeout >= 0) { "root_timeout_invalid" }
            val block: suspend () -> JsonObject = {
                val remote = service(context)
                allowed()
                if (command == null) buildJsonObject { put("ok", true); put("uid", 0); put("mode", "root") }
                else coroutineScope {
                    val monitor = launch { while (isActive) { delay(500); allowed(); check(remote.asBinder().pingBinder()) { "root_service_disconnected" } } }
                    try {
                        val result = OrbisShizuku.runCommand(remote, command)
                        buildJsonObject {
                            put("ok", result.exitCode == 0); put("exit_code", result.exitCode)
                            put("stdout", result.stdout); put("stderr", result.stderr); put("uid", 0); put("mode", "root")
                        }
                    } finally { monitor.cancel() }
                }
            }
            return if (timeout == 0L) block() else withTimeout(timeout) { block() }
        } catch (e: TimeoutCancellationException) {
            return buildJsonObject { put("ok", false); put("code", "root_timeout"); put("message", "等待超时，已请求停止本次命令；timeout_ms可调整，0不限时。已完成动作不会撤销。") }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            return buildJsonObject { put("ok", false); put("code", "root_failed"); put("message", e.message ?: e.javaClass.simpleName) }
        }
    }

    /** Native opt-in health sync only; not exposed as an AI command or arbitrary database reader. */
    internal suspend fun readMiFitness(context: Context, from: String, through: String, expectedBinding: String = "", allowed: () -> Unit): String {
        me.rerere.rikkahub.data.orbis.health.validateMiFitnessBinding(expectedBinding)
        allowed()
        val remote = service(context)
        allowed()
        return withContext(Dispatchers.IO) { remote.readMiFitnessBound(from, through, expectedBinding) }.also { allowed() }
    }
}
