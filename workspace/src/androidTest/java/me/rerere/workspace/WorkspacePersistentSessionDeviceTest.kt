package me.rerere.workspace

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Run only in an isolated emulator/test APK. All files are synthetic, underneath target cache.
 * PRoot cases require a separately staged Linux fixture; absent fixture is an explicit skip. */
@RunWith(AndroidJUnit4::class)
class WorkspacePersistentSessionDeviceTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private fun directory()=File(context.cacheDir,"workspace-session-test-${UUID.randomUUID()}").apply { mkdirs() }
    private fun native(command: String,dir: File)=WorkspaceSessionProcess.start(
        listOf("/system/bin/sh","-c",command),dir,mapOf("PATH" to "/system/bin","TMPDIR" to dir.path))
    private fun await(check: ()->Boolean) { val end=System.nanoTime()+10_000_000_000L
        while(!check()) { if(System.nanoTime()>end) error("device condition timed out"); Thread.sleep(20) } }

    @Test(timeout=30_000) fun nativePipePersistsEnvironmentAndUnicodeCwdUntilEof() {
        val base=directory(); val dir=File(base,"昕昕🙂").apply { mkdirs() }
        val process=native("exec /system/bin/sh",dir)
        try {
            val reader=process.inputStream.bufferedReader()
            process.outputStream.write("export REMEMBER='听到🙂'; cd ..\n".toByteArray()); process.outputStream.flush()
            process.outputStream.write("printf '%s\\n' \"\$REMEMBER\"; pwd\n".toByteArray()); process.outputStream.flush()
            assertEquals("听到🙂",reader.readLine()); assertEquals(base.canonicalPath,reader.readLine())
            val concurrent=native("exec /system/bin/cat",dir)
            try {
                // The second guardian must not retain the first session's stdin writer.
                process.outputStream.close(); assertTrue(process.waitFor(5,TimeUnit.SECONDS)); assertEquals(0,process.exitValue())
                assertTrue(concurrent.isAlive)
                concurrent.outputStream.close(); assertTrue(concurrent.waitFor(5,TimeUnit.SECONDS)); assertEquals(0,concurrent.exitValue())
            } finally { concurrent.destroyForcibly(); concurrent.waitFor(5,TimeUnit.SECONDS) }
        } finally { process.destroyForcibly(); process.waitFor(5,TimeUnit.SECONDS); base.deleteRecursively() }
    }
    @Test(timeout=30_000) fun nativeExecArgumentUsesStandardUtf8() {
        val dir=directory(); val process=native("printf '补充字符🙂𠮷'",dir)
        try { assertEquals("补充字符🙂𠮷",process.inputStream.bufferedReader().readText())
            assertTrue(process.waitFor(5,TimeUnit.SECONDS)); assertEquals(0,process.exitValue())
            val before=directChildren()
            assertThrows(IOException::class.java) { WorkspaceSessionProcess.start(
                listOf("/synthetic-no-such-workspace-executable"),dir,emptyMap()) }
            await { directChildren().all { (pid,born)->before[pid]==born } }
            val after=native("exit 42",dir)
            assertTrue(after.waitFor(5,TimeUnit.SECONDS)); assertEquals(42,after.exitValue())
        }
        finally { process.destroyForcibly(); dir.deleteRecursively() }
    }
    @Test(timeout=60_000) fun nativeConcurrentKillAndReapDoNotTouchSubsequentRuns() {
        val dir=directory()
        try { repeat(32) {
            val first=native("exit 0",dir)
            val stopper=Thread { repeat(20) { first.destroy(); first.destroyForcibly() } }.apply { start() }
            assertTrue(first.waitFor(5,TimeUnit.SECONDS)); stopper.join()
            val second=native("printf alive",dir)
            repeat(20) { first.destroyForcibly() } // obsolete opaque handle must be inert
            assertEquals("alive",second.inputStream.bufferedReader().readText())
            assertTrue(second.waitFor(5,TimeUnit.SECONDS)); assertEquals(0,second.exitValue())
        } } finally { dir.deleteRecursively() }
    }
    @Test(timeout=30_000) fun nativeParentThreadDeathKillsChild() {
        val dir=directory(); val spawned=CountDownLatch(1); val release=CountDownLatch(1)
        var process: Process?=null
        val owner=Thread { process=native("exec sleep 60",dir); spawned.countDown(); release.await() }.apply { start() }
        try {
            assertTrue(spawned.await(5,TimeUnit.SECONDS)); assertTrue(process!!.isAlive)
            release.countDown(); owner.join(5000)
            assertTrue(process!!.waitFor(5,TimeUnit.SECONDS)); assertEquals(137,process!!.exitValue())
        } finally { release.countDown(); process?.destroyForcibly(); dir.deleteRecursively() }
    }

    private fun rootfs(): File {
        // Fixed cache-only fixture: never accept a user's real workspace/rootfs path.
        val fixture=File(context.cacheDir,"workspace-session-fixture/linux")
        assumeTrue("PRoot Linux fixture missing; stage isolated cache/workspace-session-fixture/linux",File(fixture,"bin/bash").isFile)
        return fixture
    }
    private fun proot(dir: File,rootfs: File,command: String): Process =
        ProotShellRunner(File(context.applicationInfo.nativeLibraryDir)).startProcess(WorkspaceShellContext(
            "device-test",command,"",dir,rootfs,File(dir,"tmp").apply { mkdirs() },dir,Long.MAX_VALUE))

    @Test(timeout=45_000) fun prootBashRetainsCwdEnvironmentAndStdinAcrossCalls() {
        val linux=rootfs(); val dir=directory(); File(dir,"子目录🙂").mkdir()
        val scope=WorkspaceSessionScope("synthetic-assistant","synthetic-workspace","synthetic-root")
        val sessions=WorkspaceSessions(File(dir,"records"),{ _,command,_->proot(dir,linux,command) },{true})
        try {
            val id=sessions.prepare(scope,"start","exec /bin/bash --noprofile --norc -s").sessionId
            sessions.launch(id); await { sessions.read(scope,id).state.phase=="running" }
            sessions.write(scope,"one",id,"cd '子目录🙂'; export STATE='还记得🙂'\n")
            await { sessions.lookup(scope,"one")?.status=="written" }
            sessions.write(scope,"two",id,"printf '%s:%s' \"\$STATE\" \"\${PWD##*/}\"\n")
            await { sessions.read(scope,id).text.contains("还记得🙂:子目录🙂") }
            assertThrows(IllegalStateException::class.java) { WorkspaceRuntimeLease.acquire(scope.root) }
            sessions.stop(scope,id); await { sessions.activeCount()==0 }
            WorkspaceRuntimeLease.acquire(scope.root).close()
        } finally { sessions.stopAll(); await { sessions.activeCount()==0 }; sessions.close(); dir.deleteRecursively() }
    }
    @Test(timeout=90_000) fun prootParentThreadDeathReapsDetachedTracees() {
        val linux=rootfs()
        // Same PID+starttime checks for each exit path. Never weaken this to PRoot-only exit:
        // an orphan created with setsid survives a simple process-group kill.
        listOf("parent", "natural", "stop", "force").forEach { mode -> detachedLifecycle(linux,mode) }
    }
    private fun detachedLifecycle(linux:File,mode:String) {
        val dir=directory(); val spawned=CountDownLatch(1); val release=CountDownLatch(1)
        var process: Process?=null
        val command="setsid /bin/sh -c 'echo \$\$ > /workspace/detached.pid; exec sleep 60' & echo \$\$ > /workspace/shell.pid; " +
            if(mode=="natural") "while [ ! -e /workspace/finish ]; do sleep 0.05; done; exit 7" else "wait"
        val owner=Thread { process=proot(dir,linux,command); spawned.countDown(); release.await() }.apply { start() }
        var pids=emptyMap<Int,String>()
        try {
            assertTrue(spawned.await(5,TimeUnit.SECONDS))
            await { File(dir,"detached.pid").length()>0 && File(dir,"shell.pid").length()>0 }
            pids=listOf("detached.pid","shell.pid").map { File(dir,it).readText().trim().toInt() }
                .associateWith { processIdentity(it)!!.second }
            assertTrue(pids.all { (pid,born)->alive(pid,born) })
            when(mode) {
                "parent" -> { release.countDown(); owner.join(5000); assertFalse(owner.isAlive) }
                "natural" -> File(dir,"finish").writeText("synthetic finish")
                "stop" -> process!!.destroy()
                "force" -> process!!.destroyForcibly()
                else -> error("unknown synthetic lifecycle")
            }
            assertTrue("$mode must wait for its guardian",process!!.waitFor(5,TimeUnit.SECONDS))
            await { pids.none { (pid,born)->alive(pid,born) } }
        } finally {
            release.countDown(); owner.join(5000); process?.destroyForcibly(); process?.waitFor(5,TimeUnit.SECONDS)
            pids.filter { (pid,born)->alive(pid,born) }.forEach { (pid,_)->runCatching { android.system.Os.kill(pid,9) } }
            dir.deleteRecursively()
        }
    }
    private fun directChildren():Map<Int,String> = File("/proc").listFiles().orEmpty().mapNotNull { entry ->
        val pid=entry.name.toIntOrNull() ?: return@mapNotNull null
        runCatching {
            val fields=File(entry,"stat").readText().substringAfterLast(") ").split(' ')
            if(fields[1].toInt()==android.os.Process.myPid()) pid to fields[19] else null
        }.getOrNull()
    }.toMap()
    private fun processIdentity(pid: Int): Pair<Char,String>?=runCatching {
        val fields=File("/proc/$pid/stat").readText().substringAfterLast(") ").split(' ')
        fields[0].single() to fields[19]
    }.getOrNull()
    private fun alive(pid: Int,born: String): Boolean=processIdentity(pid)?.let {
        it.second==born && it.first!='Z' && it.first!='X'
    } ?: false
}
