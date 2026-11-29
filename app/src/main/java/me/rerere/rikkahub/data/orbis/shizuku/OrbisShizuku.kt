package me.rerere.rikkahub.data.orbis.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import rikka.shizuku.Shizuku
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object OrbisShizuku {
    const val MANAGER = "moe.shizuku.privileged.api"
    private val readers = Executors.newCachedThreadPool()

    fun status(context: Context): JsonObject {
        val alive = Shizuku.pingBinder()
        val authorized = alive && runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)
        val version = if (alive) runCatching { Shizuku.getVersion() }.getOrNull() else null
        val uid = if (authorized) runCatching { Shizuku.getUid() }.getOrNull() else null
        return buildJsonObject {
            put("installed", runCatching { context.packageManager.getPackageInfo(MANAGER, 0) }.isSuccess)
            put("running", alive); put("authorized", authorized)
            put("ready", authorized && (version ?: 0) >= 13)
            version?.let { put("version", it) }; uid?.let { put("uid", it) }
            put("mode", when (uid) { 0 -> "root"; 2000 -> "adb_shell"; else -> "unavailable" })
            put("setup", "工具与娱乐→任务与能力→Shizuku。手机需安装并启动Shizuku，再授权Orbis。非Root方式通常在手机重启后需要重新启动Shizuku。")
        }
    }

    fun requireReady() {
        check(Shizuku.pingBinder()) { "shizuku_not_running" }
        check(Shizuku.getVersion() >= 13) { "shizuku_update_required" }
        check(Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) { "shizuku_permission_required" }
    }

    fun requestPermission() {
        check(Shizuku.pingBinder()) { "请先打开并启动Shizuku" }
        check(Shizuku.getVersion() >= 13) { "请更新Shizuku到13或更新版本" }
        Shizuku.requestPermission(3401)
    }

    suspend fun request(context: Context, args: JsonObject, allowed: () -> Unit = {}): JsonObject {
        try {
            allowed()
            val action = args["action"]?.jsonPrimitive?.content ?: "status"
            if (action == "status") return status(context)
            requireReady()
            val command = when (action) {
                "exec" -> args["command"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: error("shizuku_command_required")
                "launch" -> shizukuLaunchCommand(args["package"]?.jsonPrimitive?.content ?: context.packageName,
                    android.os.Process.myUid() / 100000)
                else -> error("shizuku_action_invalid")
            }
            val timeout = args["timeout_ms"]?.jsonPrimitive?.longOrNull ?: 60_000L
            require(timeout >= 0) { "shizuku_timeout_invalid" }
            val block: suspend () -> JsonObject = { execute(context, command, allowed) }
            return if (timeout == 0L) block() else withTimeout(timeout) { block() }
        } catch (e: TimeoutCancellationException) {
            return buildJsonObject { put("ok", false); put("code", "shizuku_timeout"); put("message", "本次命令等待超时，已请求停止；可按任务需要调整timeout_ms，0为不限时。已完成的系统动作不会撤销。") }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            return buildJsonObject { put("ok", false); put("code", "shizuku_failed"); put("message", e.message ?: e.javaClass.simpleName) }
        }
    }

    private data class Binding(val args: Shizuku.UserServiceArgs, val connection: ServiceConnection,
        val service: IOrbisShizuku, val manager: IBinder?)
    private val connectionMutex = Mutex()
    private var binding: Binding? = null // Accessed on Main; one live connection follows this app process.
    init {
        Shizuku.addBinderDeadListener {
            binding?.let { old -> runCatching { old.service.destroy() } }
            binding = null
        }
    }

    private suspend fun service(context: Context): IOrbisShizuku = withContext(Dispatchers.Main.immediate) {
        connectionMutex.withLock {
            val old = binding
            if (old != null && old.manager === Shizuku.getBinder() && old.service.asBinder().pingBinder())
                return@withLock old.service
            if (old != null) {
                runCatching { old.service.destroy() }
                runCatching { Shizuku.unbindUserService(old.args, old.connection, false) }
                binding = null
            }
            val args = Shizuku.UserServiceArgs(ComponentName(context, OrbisShizukuService::class.java))
                .tag("orbis-shizuku-shell-v1-${android.os.Process.myUid()}")
                .version(1).daemon(false).processNameSuffix("orbis_shizuku")
            var connection: ServiceConnection? = null
            try {
                val remote = withTimeout(15_000) {
                    suspendCancellableCoroutine<IOrbisShizuku> { continuation ->
                        val conn = object : ServiceConnection {
                            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                                if (continuation.isActive) {
                                    if (binder != null && binder.pingBinder()) continuation.resume(IOrbisShizuku.Stub.asInterface(binder))
                                    else continuation.resumeWithException(IllegalStateException("shizuku_service_disconnected"))
                                }
                            }
                            override fun onServiceDisconnected(name: ComponentName?) {
                                if (binding?.connection === this) binding = null
                                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("shizuku_service_disconnected"))
                            }
                        }
                        connection = conn
                        try { Shizuku.bindUserService(args, conn) }
                        catch (e: Exception) { continuation.resumeWithException(e) }
                    }
                }
                // Keep this connection registered. Removing the last callback would lose the
                // client-death notification which stops a non-daemon UserService.
                binding = Binding(args, connection!!, remote, Shizuku.getBinder())
                remote
            } catch (e: Exception) {
                connection?.let { runCatching { Shizuku.unbindUserService(args, it, true) } }
                throw e
            }
        }
    }

    private suspend fun execute(context: Context, command: String, allowed: () -> Unit): JsonObject = coroutineScope {
        val service = service(context)
        requireReady(); allowed()
        val uid = withContext(Dispatchers.IO) { service.uid }
        val monitor = launch {
            while (isActive) { delay(500); requireReady(); allowed() }
        }
        try {
            val result = runCommand(service, command)
            buildJsonObject {
                put("ok", result.exitCode == 0); put("exit_code", result.exitCode)
                put("stdout", result.stdout); put("stderr", result.stderr)
                put("uid", uid); put("mode", if (uid == 0) "root" else "adb_shell")
            }
        } finally { monitor.cancel() }
    }

    internal suspend fun runCommand(service: IOrbisShizuku, command: String): ShizukuWire.Result =
        suspendCancellableCoroutine { continuation ->
            val id = UUID.randomUUID().toString()
            val pipe = ParcelFileDescriptor.createPipe()
            val input = ParcelFileDescriptor.AutoCloseInputStream(pipe[0])
            continuation.invokeOnCancellation {
                runCatching { input.close() }
                readers.execute { runCatching { service.cancel(id) } }
            }
            readers.execute {
                try {
                    // Start before checking cancellation again, so cancel cannot race ahead of registration.
                    if (!continuation.isActive) return@execute
                    service.execute(id, command, pipe[1])
                    pipe[1].close()
                    if (!continuation.isActive) { service.cancel(id); return@execute }
                    val result = input.use { ShizukuWire.read(it) }
                    if (continuation.isActive) continuation.resume(result)
                } catch (e: Exception) {
                    runCatching { service.cancel(id) }
                    if (continuation.isActive) continuation.resumeWithException(e)
                } finally { runCatching { pipe[1].close() }; runCatching { input.close() } }
            }
        }
}
