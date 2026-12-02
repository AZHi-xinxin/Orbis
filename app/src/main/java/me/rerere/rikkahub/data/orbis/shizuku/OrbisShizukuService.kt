package me.rerere.rikkahub.data.orbis.shizuku

import android.content.Context
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.annotation.Keep
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Constructed by Shizuku in its shell/root process; never registered as an Android Service. */
@Keep
class OrbisShizukuService(context: Context) : IOrbisShizuku.Stub() {
    private val serviceContext = context
    private val ownerUid = context.applicationInfo.uid
    private val jobs = ConcurrentHashMap<String, Command>()
    private val executor = Executors.newCachedThreadPool()

    private fun checkCaller() {
        check(Binder.getCallingUid() == ownerUid) { "shizuku_caller_mismatch" }
    }
    override fun getUid(): Int { checkCaller(); return android.os.Process.myUid() }

    override fun readMiFitness(fromDate: String, throughDate: String): String {
        checkCaller()
        return me.rerere.rikkahub.data.orbis.health.MiFitnessRootReader.readFromService(serviceContext, fromDate, throughDate)
    }

    override fun readMiFitnessBound(fromDate: String, throughDate: String, expectedBinding: String): String {
        checkCaller()
        return me.rerere.rikkahub.data.orbis.health.MiFitnessRootReader.readFromService(serviceContext, fromDate, throughDate, expectedBinding)
    }

    override fun execute(id: String, command: String, output: ParcelFileDescriptor) {
        checkCaller()
        require(command.isNotBlank()) { "shizuku_command_required" }
        val job = Command(output)
        check(jobs.putIfAbsent(id, job) == null) { "shizuku_duplicate_command" }
        executor.execute {
            try { job.run(command) }
            finally { jobs.remove(id, job); job.close() }
        }
    }

    override fun cancel(id: String) { checkCaller(); jobs[id]?.close() }

    override fun destroy() {
        val caller = Binder.getCallingUid()
        check(caller == ownerUid || caller == android.os.Process.myUid() || caller == 0 || caller == 2000)
        closeCommands()
        kotlin.system.exitProcess(0)
    }

    internal fun closeCommands() {
        jobs.values.forEach { it.close() }
        executor.shutdownNow()
    }

    private class Command(fd: ParcelFileDescriptor) {
        private val stopped = AtomicBoolean(false)
        private val output = DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(fd))
        private val group = File("/system/bin/setsid").canExecute()
        @Volatile private var processGroup: Int? = null
        @Volatile private var process: Process? = null

        fun run(command: String) {
            try {
                synchronized(this) {
                    if (stopped.get()) return
                    // The child publishes its PID, then waits until cancellation can address its group.
                    val script = "printf '%s\\n' \"\$\$\"; IFS= read -r ready || exit 125; exec /system/bin/sh -c " + shizukuShellQuote(command)
                    process = ProcessBuilder(if (group) listOf("/system/bin/setsid", "/system/bin/sh", "-c", script)
                        else listOf("/system/bin/sh", "-c", script)).start()
                }
                val p = process!!
                val pidText = StringBuilder()
                while (true) {
                    val next = p.inputStream.read()
                    check(next >= 0) { "shizuku_shell_start_failed" }
                    if (next == 10) break
                    pidText.append(next.toChar())
                }
                synchronized(this) {
                    if (stopped.get()) return
                    processGroup = pidText.toString().toInt()
                    p.outputStream.write("go\n".toByteArray())
                    p.outputStream.close() // Noninteractive command: stdin is EOF.
                }
                val stderr = thread(name = "orbis-shizuku-stderr") {
                    try { copy(p.errorStream, ShizukuWire.STDERR) }
                    catch (_: Exception) { close() }
                }
                copy(p.inputStream, ShizukuWire.STDOUT)
                val code = p.waitFor()
                stderr.join()
                if (!stopped.get()) ShizukuWire.write(output, ShizukuWire.EXIT, code.toString().toByteArray())
            } catch (e: Exception) {
                if (!stopped.get()) runCatching { ShizukuWire.write(output, ShizukuWire.ERROR,
                    (e.message ?: e.javaClass.simpleName).toByteArray()) }
            }
        }

        private fun copy(input: java.io.InputStream, channel: Int) = input.use {
            val bytes = ByteArray(8192)
            while (!stopped.get()) {
                val size = it.read(bytes)
                if (size < 0) break
                ShizukuWire.write(output, channel, bytes, size)
            }
        }

        fun close() = synchronized(this) {
            if (!stopped.compareAndSet(false, true)) return@synchronized
            process?.let { p ->
                // setsid gives this command its own process group, including foreground child processes.
                if (group) processGroup?.let { pid -> runCatching { Os.kill(-pid, OsConstants.SIGKILL) } }
                runCatching { p.destroyForcibly() }
                runCatching { p.inputStream.close() }
                runCatching { p.errorStream.close() }
            }
            runCatching { output.close() }
        }
    }
}
