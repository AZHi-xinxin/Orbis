package me.rerere.workspace

import android.os.ParcelFileDescriptor
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Pipe-backed process supervised by a native subreaper. Parent death, stop, force and normal
 * command exit all reap the owned tree, including descendants that called setsid. Completion
 * is published only after that cleanup; it does not depend on PRoot's signal handlers.
 * This is deliberately not a PTY and does not expose another terminal's descriptors. */
internal class WorkspaceSessionProcess private constructor(handles: LongArray) : Process() {
    private val childHandle = handles[0]
    private val input = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.adoptFd(handles[1].toInt()))
    private val error = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.adoptFd(handles[2].toInt()))
    private val output = ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.adoptFd(handles[3].toInt()))
    private val done = CountDownLatch(1)
    @Volatile private var result = -1
    init {
        Thread({ try { result = Native.waitFor(childHandle) } finally { done.countDown() } },
            "workspace-session-reaper").apply { isDaemon = true; start() }
    }
    override fun getInputStream(): InputStream = input
    override fun getErrorStream(): InputStream = error
    override fun getOutputStream(): OutputStream = output
    override fun waitFor(): Int { done.await(); return result }
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = done.await(timeout, unit)
    override fun exitValue(): Int { if (isAlive) throw IllegalThreadStateException(); return result }
    override fun isAlive(): Boolean = done.count != 0L
    override fun destroy() { Native.kill(childHandle, false) }
    override fun destroyForcibly(): Process { Native.kill(childHandle, true); return this }

    private object Native {
        init { System.loadLibrary("workspace") }
        external fun spawn(argv: Array<ByteArray>, cwd: ByteArray, env: Array<ByteArray>): LongArray
        external fun waitFor(handle: Long): Int
        external fun kill(handle: Long, force: Boolean)
    }
    companion object {
        fun start(argv: List<String>, cwd: File, env: Map<String, String>): Process = try {
            WorkspaceSessionProcess(Native.spawn(argv.map { it.toByteArray(Charsets.UTF_8) }.toTypedArray(),
                cwd.absolutePath.toByteArray(Charsets.UTF_8),
                env.entries.map { "${it.key}=${it.value}".toByteArray(Charsets.UTF_8) }.toTypedArray()))
        } catch (failure: LinkageError) {
            throw java.io.IOException("workspace_session_native_unavailable",failure)
        }
    }
}
