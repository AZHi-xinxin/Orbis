package me.rerere.workspace

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WorkspaceSessionsTest {
    private val scope=WorkspaceSessionScope("assistant-a","workspace-a","root-a")
    private fun await(check: ()->Boolean) {
        val deadline=System.nanoTime()+8_000_000_000L
        while(!check()) { if(System.nanoTime()>deadline) error("condition timed out"); Thread.sleep(10) }
    }
    private fun fixture(block: (WorkspaceSessions,File,AtomicBoolean,AtomicInteger)->Unit) {
        val dir=Files.createTempDirectory("workspace-session-test").toFile()
        val allowed=AtomicBoolean(true); val starts=AtomicInteger()
        val sessions=WorkspaceSessions(File(dir,"state"),{ _,command,_ ->
            starts.incrementAndGet(); ProcessBuilder("/bin/bash","--noprofile","--norc","-c",command).directory(dir).start()
        },{ allowed.get() },outputLimit=8192,inputTimeoutMs=150)
        try { block(sessions,dir,allowed,starts) } finally {
            sessions.stopAll(); await { sessions.activeCount()==0 }; sessions.close(); dir.deleteRecursively()
        }
    }
    private fun running(s: WorkspaceSessions,id: String) { s.launch(id); await { s.read(scope,id).state.phase=="running" } }
    @Test fun shellStartupFailureAndRecoveryAreObservedWithoutSavingCommandOutput() {
        val health = WorkspaceShellHealth()
        val stderr = listOf("shell-init", "job-working-directory", "chdir").joinToString("\n") {
            "$it: error retrieving current directory: getcwd: cannot access parent directories: Function not implemented"
        } + "\nrikkahub: line 1: cd: /workspace: Function not implemented"
        val result = WorkspaceCommandResult(1, "", stderr)
        fun observe(raw: WorkspaceCommandResult): WorkspaceShellHealth.Status {
            health.begin(scope.root)(classifyWorkspaceShellResult(raw))
            return health.status(scope.root)
        }
        assertEquals(WorkspaceShellHealth.Status.UNCHECKED, observe(result.copy(timedOut = true)))
        assertEquals(WorkspaceShellHealth.Status.UNCHECKED, observe(result.copy(exitCode = 182, stderr = "")))
        assertEquals(WorkspaceShellHealth.Status.UNCHECKED, observe(result.copy(stderr = "cd: /workspace: Function not implemented")))
        assertEquals(WorkspaceShellHealth.Status.CWD_UNSUPPORTED, observe(result))
        assertEquals(WorkspaceShellHealth.Status.STARTED, observe(result.copy(exitCode = 0)))
        assertEquals(WorkspaceShellHealth.Status.START_FAILED,
            observe(WorkspaceCommandResult(127, "", "", capabilityError = "workspace_proot_start_failed")))
    }
    @Test fun startupErrorReachesHealthAndReceiptWithoutRetry() {
        val health = WorkspaceShellHealth()
        val dir = Files.createTempDirectory("launch-health").toFile()
        val starts = AtomicInteger()
        val message = "shell-init: error retrieving current directory: getcwd: cannot access parent directories: Function not implemented\n" +
            "rikkahub: line 1: cd: /workspace: Function not implemented"
        val sessions = WorkspaceSessions(dir, { _,cmd,_ ->
            starts.incrementAndGet()
            if (cmd == "missing") error("workspace_proot_missing")
            ProcessBuilder("/bin/bash", "--noprofile", "--norc", "-c", cmd).start()
        }, { true }, shellHealth = health)
        try {
            fun launch(key: String, command: String): WorkspaceSessionOutput {
                val id = sessions.prepare(scope, key, command).sessionId
                sessions.launch(id)
                await { !sessions.read(scope,id).state.active }
                return sessions.read(scope,id)
            }
            val failure = launch("start-1", "printf '%s' '$message' >&2; exit 1")
            assertEquals(message, failure.text)
            assertEquals(1, failure.state.exitCode)
            assertEquals("workspace_proot_cwd_unsupported", failure.state.code)
            assertEquals(WorkspaceShellHealth.Status.CWD_UNSUPPORTED, health.status(scope.root))
            assertEquals(1, starts.get())
            assertEquals(0, launch("start-2", "true").state.exitCode)
            assertEquals(WorkspaceShellHealth.Status.STARTED, health.status(scope.root))
            assertNull(launch("start-3", "printf '%s' '$message'; exit 1").state.code)
            assertEquals(WorkspaceShellHealth.Status.STARTED, health.status(scope.root))
            val noisy = launch("start-4", "printf '%s\n' '$message' >&2; printf '%08000d' 0 >&2; exit 1")
            assertEquals("workspace_proot_cwd_unsupported", noisy.state.code)
            assertEquals("workspace_proot_missing", launch("start-5", "missing").state.code)
            assertEquals(WorkspaceShellHealth.Status.PROOT_MISSING, health.status(scope.root))
            assertEquals(5, starts.get())
        } finally { sessions.close(); dir.deleteRecursively() }
    }
    @Test fun pendingDoesNotExecuteAndStartRetriesAreDeduplicated()=fixture { s,_,_,count ->
        val first=s.prepare(scope,"start-1","printf exactly-once")
        assertEquals(0,count.get()); assertEquals(first,s.prepare(scope,"start-1","printf exactly-once"))
        assertThrows(IllegalStateException::class.java) { s.prepare(scope,"start-1","printf different") }
        s.launch(first.sessionId); s.launch(first.sessionId)
        await { !s.read(scope,first.sessionId).state.active }
        assertEquals("exactly-once",s.read(scope,first.sessionId).text)
        assertEquals(1,count.get()); assertEquals("exited",s.prepare(scope,"start-1","printf exactly-once").status)
        s.launch(first.sessionId); assertEquals(1,count.get())
    }
    @Test fun bashKeepsEnvironmentAndCwdAcrossCalls()=fixture { s,dir,_,_ ->
        File(dir,"sub").mkdir()
        val id=s.prepare(scope,"bash","exec /bin/bash --noprofile --norc -s").sessionId; running(s,id)
        s.write(scope,"first",id,"cd sub; export REMEMBER=retained\n")
        await { s.lookup(scope,"first")?.status=="written" }
        s.write(scope,"second",id,"printf '%s:%s' \"\$REMEMBER\" \"\${PWD##*/}\"\n")
        await { s.read(scope,id).text=="retained:sub" }
        val before=s.read(scope,id).nextCursor
        assertEquals("",s.read(scope,id,before).text)
        s.write(scope,"exit",id,"exit 7\n")
        await { !s.read(scope,id).state.active }
        assertEquals(7,s.read(scope,id).state.exitCode)
    }
    @Test fun stdinRetryIsNotWrittenTwiceAndCanCloseInput()=fixture { s,_,_,_ ->
        val id=s.prepare(scope,"cat","exec cat").sessionId; running(s,id)
        s.write(scope,"send",id,"once\n")
        await { s.lookup(scope,"send")?.status=="written" }
        assertEquals("written",s.write(scope,"send",id,"once\n").status)
        assertThrows(IllegalStateException::class.java) { s.write(scope,"send",id,"different") }
        await { s.read(scope,id).text=="once\n" }
        s.write(scope,"eof",id,"",true)
        await { !s.read(scope,id).state.active }
        assertEquals("once\n",s.read(scope,id).text)
    }
    @Test fun outputFloodIsDrainedAndBoundedWithByteCursors()=fixture { s,_,_,_ ->
        val id=s.prepare(scope,"flood","head -c 400000 /dev/zero | tr '\\0' x; printf END >&2").sessionId
        s.launch(id); await { !s.read(scope,id).state.active }
        val out=s.read(scope,id,0,4096)
        assertTrue(out.truncated); assertTrue(out.oldestCursor>0); assertTrue(out.more)
        val rest=s.read(scope,id,out.nextCursor,4096)
        assertEquals(8192,out.text.toByteArray().size+rest.text.toByteArray().size)
        assertFalse(rest.more); assertEquals(0,out.state.exitCode)
    }
    @Test fun blockedStdinReturnsQueuedThenUnknownWithoutReplay()=fixture { s,_,_,_ ->
        val id=s.prepare(scope,"sleep","exec sleep 30").sessionId; running(s,id)
        val text="a".repeat(16384)
        var blocked: String?=null
        // Capacity varies with the host's concurrent pipe quota; reach an actual blocked write.
        for(index in 0..64) {
            val key="blocked-$index"
            val started=System.nanoTime(); assertEquals("queued",s.write(scope,key,id,text).status)
            assertTrue((System.nanoTime()-started)<1_000_000_000L)
            await { s.lookup(scope,key)?.status!="queued" }
            if(s.lookup(scope,key)?.status=="unknown") { blocked=key; break }
        }
        assertNotNull(blocked)
        await { !s.read(scope,id).state.active }
        assertEquals("unknown",s.write(scope,blocked!!,id,text).status)
    }
    @Test fun foreignAssistantOrWorkspaceCannotReadWriteStopOrLookUp()=fixture { s,_,_,_ ->
        val id=s.prepare(scope,"private","exec cat").sessionId; running(s,id)
        for(other in listOf(scope.copy(owner="assistant-b"),scope.copy(workspace="workspace-b"),scope.copy(root="root-b"))) {
            assertThrows(IllegalStateException::class.java) { s.read(other,id) }
            assertThrows(IllegalStateException::class.java) { s.write(other,"intrusion",id,"x") }
            assertThrows(IllegalStateException::class.java) { s.stop(other,id) }
            assertNull(s.lookup(other,"private")); assertTrue(s.list(other).isEmpty())
        }
    }
    @Test fun leaseBlocksDestructiveChangesUntilProcessActuallyExits()=fixture { s,_,_,_ ->
        val id=s.prepare(scope,"lease","exec sleep 30").sessionId; running(s,id)
        assertThrows(IllegalStateException::class.java) { WorkspaceRuntimeLease.acquire(scope.root) }
        s.stop(scope,id); await { s.activeCount()==0 }
        WorkspaceRuntimeLease.acquire(scope.root).close()
    }
    @Test fun disablingStopsAllAndRejectsNewRuns()=fixture { s,_,allowed,_ ->
        val id=s.prepare(scope,"disable","exec cat").sessionId; running(s,id)
        allowed.set(false)
        await { !s.read(scope,id).state.active }
        assertThrows(IllegalStateException::class.java) { s.prepare(scope,"again","true") }
    }
    @Test fun pendingCancellationAndForegroundFailureNeverExecute()=fixture { s,_,_,count ->
        val one=s.prepare(scope,"cancel","touch should-not-exist").sessionId
        s.stop(scope,one); s.launch(one)
        val two=s.prepare(scope,"failure","touch should-not-exist").sessionId
        s.failPending(two,"notification_denied"); s.launch(two)
        assertEquals(0,count.get()); assertEquals("stopped",s.read(scope,one).state.phase)
        assertEquals("failed",s.read(scope,two).state.phase)
    }
    @Test fun metadataRecoveryMarksInterruptedAndNeverRestarts() {
        val dir=Files.createTempDirectory("session-recovery").toFile()
        val first=WorkspaceSessions(dir,{ _,_,_->error("must not launch") },{true})
        val request=first.prepare(scope,"lost","dangerous command")
        // Snapshot while a pending intent exists; the second runtime represents a new host.
        val recoveredDir=Files.createTempDirectory("session-recovered").toFile(); dir.copyRecursively(recoveredDir,true)
        first.stopAll(); first.close()
        val second=WorkspaceSessions(recoveredDir,{ _,_,_->error("must not launch") },{true})
        try {
            assertEquals("interrupted",second.read(scope,request.sessionId).state.phase)
            assertEquals("interrupted",second.prepare(scope,"lost","dangerous command").status)
            assertEquals(0,second.activeCount())
        } finally { second.close(); dir.deleteRecursively(); recoveredDir.deleteRecursively() }
    }
    @Test fun cancellationDuringStartKeepsLeaseUntilSpawnIsReaped() {
        val dir=Files.createTempDirectory("session-delayed").toFile()
        val entered=java.util.concurrent.CountDownLatch(1)
        val release=java.util.concurrent.CountDownLatch(1)
        val sessions=WorkspaceSessions(dir,{ _,_,_->
            entered.countDown(); release.await(); ProcessBuilder("/bin/sleep","30").start()
        },{true})
        try {
            val id=sessions.prepare(scope,"delayed","ignored").sessionId
            sessions.launch(id); assertTrue(entered.await(2,java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("stopping",sessions.stop(scope,id).phase)
            assertThrows(IllegalStateException::class.java) { WorkspaceRuntimeLease.acquire(scope.root) }
            release.countDown(); await { sessions.activeCount()==0 }
            assertEquals("stopped",sessions.read(scope,id).state.phase)
            WorkspaceRuntimeLease.acquire(scope.root).close()
        } finally { release.countDown(); sessions.stopAll(); await { sessions.activeCount()==0 }; sessions.close(); dir.deleteRecursively() }
    }
    @Test fun spawnFailureDoesNotFallBackOrLeaveRuntimeLease() {
        val dir=Files.createTempDirectory("session-spawn-fail").toFile()
        val starts=AtomicInteger()
        val sessions=WorkspaceSessions(dir,{ _,_,_->starts.incrementAndGet(); error("workspace_rootfs_missing") },{true})
        try {
            val id=sessions.prepare(scope,"missing","echo forbidden").sessionId
            sessions.launch(id); await { sessions.activeCount()==0 }
            assertEquals("failed",sessions.read(scope,id).state.phase)
            sessions.launch(id); assertEquals(1,starts.get())
            WorkspaceRuntimeLease.acquire(scope.root).close()
        } finally { sessions.close(); dir.deleteRecursively() }
    }
    @Test fun unicodeChunksDoNotSplitValidUtf8AndOutputSurvivesRestart()=fixture { s,dir,_,_ ->
        val id=s.prepare(scope,"unicode","printf '昕昕你好🙂结尾'").sessionId
        s.launch(id); await { !s.read(scope,id).state.active }
        var cursor=0L; val text=StringBuilder()
        do { val out=s.read(scope,id,cursor,4); text.append(out.text); cursor=out.nextCursor } while(out.more)
        assertEquals("昕昕你好🙂结尾",text.toString())
        val otherDir=Files.createTempDirectory("session-output-recovery").toFile()
        File(dir,"state").copyRecursively(otherDir,true)
        val reopened=WorkspaceSessions(otherDir,{ _,_,_->error("no restart") },{true},outputLimit=8192)
        try { assertEquals("昕昕你好🙂结尾",reopened.read(scope,id).text) }
        finally { reopened.close(); otherDir.deleteRecursively() }
    }
    @Test fun partialUtf8AtLiveEndKeepsCursorUntilTheRestArrives()=fixture { s,_,_,_ ->
        val id=s.prepare(scope,"split","printf '\\360\\237'; sleep 0.4; printf '\\231\\202'; sleep 1").sessionId
        running(s,id)
        Thread.sleep(120)
        val partial=s.read(scope,id)
        assertEquals("",partial.text); assertEquals(0L,partial.nextCursor)
        await { s.read(scope,id).text=="🙂" }
        assertEquals(4L,s.read(scope,id).nextCursor)
    }
}
