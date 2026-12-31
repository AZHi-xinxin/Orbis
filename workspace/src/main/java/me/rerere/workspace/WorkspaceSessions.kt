package me.rerere.workspace

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class WorkspaceSessionScope(val owner: String, val workspace: String, val root: String) {
    init { require(listOf(owner, workspace, root).all { it.matches(Regex("[a-zA-Z0-9_-]{1,100}")) }) }
}
data class WorkspaceSessionState(val id: String, val scope: WorkspaceSessionScope,
    val created: Long, val phase: String, val code: String? = null, val exitCode: Int? = null) {
    val active: Boolean get() = phase in setOf("pending", "starting", "running", "stopping")
}
data class WorkspaceSessionOutput(val state: WorkspaceSessionState, val text: String,
    val nextCursor: Long, val oldestCursor: Long, val truncated: Boolean, val more: Boolean)
data class WorkspaceSessionReceipt(val requestId: String, val operation: String, val sessionId: String,
    val status: String, val fingerprint: String)

/** One host process owns these runs. Metadata is not a resume recipe. All commands are explicit.
 * Bytes are always drained; only the latest [outputLimit] bytes are retained. Receipts are written
 * before side effects and keyed by the complete host-derived scope, never a model-supplied path. */
class WorkspaceSessions(
    private val directory: File,
    private val starter: (WorkspaceSessionScope, String, String) -> Process,
    private val allowed: (WorkspaceSessionScope) -> Boolean,
    private val changed: () -> Unit = {},
    private val outputLimit: Int = 128 * 1024,
    private val inputTimeoutMs: Long = 2_000,
    private val shellHealth: WorkspaceShellHealth? = null,
) : Closeable {
    private val workers = Executors.newCachedThreadPool { Thread(it, "workspace-session").apply { isDaemon = true } }
    private val timer = Executors.newSingleThreadScheduledExecutor { Thread(it, "workspace-session-watch").apply { isDaemon = true } }
    private val states = linkedMapOf<String, WorkspaceSessionState>()
    private val runs = mutableMapOf<String, Run>()
    private var closed = false
    private data class Run(val scope: WorkspaceSessionScope, val command: String, val cwd: String,
        val lease: Closeable, var process: Process? = null, var writing: String? = null,
        val buffer: OutputBuffer, var dirty: Boolean = false)

    init {
        require(outputLimit in 4096..1024*1024)
        directory.mkdirs()
        directory.listFiles { f -> f.name.endsWith(".meta") }?.forEach { file ->
            val previous = readState(load(file))
            val current = if (previous.active) previous.copy(phase = "interrupted", code = "workspace_host_interrupted") else previous
            states[current.id] = current
            if (current != previous) saveState(current)
        }
        timer.scheduleWithFixedDelay({
            synchronized(this) {
                runs.toMap().forEach { (id, run) ->
                    if (!runCatching { allowed(run.scope) }.getOrDefault(false)) stopInternal(id, "workspace_session_disabled_or_unbound")
                    if (run.dirty) try { flush(id,run) } catch (_: Exception) { stopInternal(id,"workspace_session_storage_failed") }
                }
            }
        }, 1, 1, TimeUnit.SECONDS)
    }

    @Synchronized fun list(scope: WorkspaceSessionScope): List<WorkspaceSessionState> =
        states.values.filter { it.scope == scope }.sortedWith(compareByDescending<WorkspaceSessionState> { it.active }.thenByDescending { it.created }).take(50)
    @Synchronized fun humanList(root: String): List<WorkspaceSessionState> =
        states.values.filter { it.scope.root == root }.sortedWith(compareByDescending<WorkspaceSessionState> { it.active }.thenByDescending { it.created }).take(50)
    @Synchronized fun activeCount(): Int = runs.size
    @Synchronized fun lookup(scope: WorkspaceSessionScope, requestId: String): WorkspaceSessionReceipt? {
        val file = receiptFile(scope,requestId)
        if (!file.exists()) return null
        val p = load(file)
        check(readScope(p) == scope && p.getProperty("requestId") == requestId) { "workspace_session_receipt_invalid" }
        val prior = receipt(p)
        val state = states[prior.sessionId]
        val resolved = if (prior.operation == "write" && prior.status == "queued" && prior.sessionId !in runs)
            prior.copy(status="unknown")
        else if (prior.operation == "start" && state?.active == false && prior.status in setOf("pending","started"))
            prior.copy(status=state.phase) else prior
        if(resolved != prior) saveReceipt(scope,resolved)
        return resolved
    }

    /** Persists a pending receipt before asking Android to start a visible foreground service. */
    @Synchronized fun prepare(scope: WorkspaceSessionScope, requestId: String, command: String,
        cwd: String = ""): WorkspaceSessionReceipt {
        check(!closed && allowed(scope)) { "workspace_session_disabled_or_unbound" }
        require(command.isNotBlank() && command.toByteArray().size <= 16384 && '\u0000' !in command) { "workspace_session_command_invalid" }
        require(cwd.length <= 4096 && '\u0000' !in cwd) { "workspace_session_cwd_invalid" }
        val fingerprint = digest("start\u0000$command\u0000$cwd")
        duplicate(scope,requestId,fingerprint)?.let { return it }
        check(runs.size < 16 && runs.values.count { it.scope == scope } < 4) { "workspace_session_limit" }
        val id = UUID.randomUUID().toString()
        val run = Run(scope,command,cwd,WorkspaceRuntimeLease.acquireRuntime(scope.root,"session:$id"),buffer=OutputBuffer(outputLimit))
        val result = WorkspaceSessionReceipt(requestId,"start",id,"pending",fingerprint)
        try {
            put(WorkspaceSessionState(id,scope,System.currentTimeMillis(),"pending"))
            saveReceipt(scope,result)
            atomic(File(directory,"$id.start"),requestId.toByteArray())
            runs[id] = run
            changed()
            timer.schedule({ failPending(id,"workspace_foreground_unavailable") },10,TimeUnit.SECONDS)
        } catch (e: Exception) { run.lease.close(); throw e }
        return result
    }

    fun launch(id: String) { workers.execute { launchOnWorker(id) } }
    private fun launchOnWorker(id: String) {
        val run: Run
        synchronized(this) {
            run = runs[id] ?: return
            if (states[id]?.phase != "pending") return
            if (!allowed(run.scope)) { finish(id,run,"stopped","workspace_session_disabled_or_unbound"); return }
            try { put(states.getValue(id).copy(phase="starting")) }
            catch (_: Exception) { finish(id,run,"failed","workspace_session_storage_failed"); return }
        }
        var process: Process? = null
        try {
            // This worker remains alive until waitFor completes. Native parent-death is tied
            // to the spawning Linux thread as well as to the Android process.
            val observe = shellHealth?.begin(run.scope.root)
            process = try {
                starter(run.scope,run.command,run.cwd)
            } catch (failure: Exception) {
                if (failure.message == "workspace_proot_missing" || failure.message == "workspace_proot_start_failed")
                    observe?.invoke(WorkspaceCommandResult(127, "", "", capabilityError = failure.message))
                throw failure
            }
            synchronized(this) {
                run.process = process
                if (states[id]?.phase == "stopping" || !allowed(run.scope)) process.destroyForcibly()
                else put(states.getValue(id).copy(phase="running"))
                updateStartReceipt(run.scope,id,"started")
            }
            val out = drain(id,run,process.inputStream)
            val startupError = if (observe != null) java.io.ByteArrayOutputStream() else null
            val err = drain(id,run,process.errorStream,startupError)
            val exit = process.waitFor()
            out.join(1000); err.join(1000)
            synchronized(this) {
                val state = states.getValue(id)
                val stopped = state.phase == "stopping"
                var code = state.code
                if (!stopped && observe != null && (exit == 0 || exit == 1)) {
                    val startup = if (exit == 1 && !err.isAlive) startupError?.toString("UTF-8").orEmpty() else ""
                    if (isStartupCwdFailure(startup)) code = WorkspaceShellHealth.Status.CWD_UNSUPPORTED.error
                    observe(WorkspaceCommandResult(exit, "", startup, capabilityError = code))
                }
                finish(id,run,if (stopped) "stopped" else "exited",code,exit)
            }
        } catch (failure: Exception) {
            process?.destroyForcibly()
            // Never release a live process's destructive-operation lease.
            if (process != null) runCatching { process.waitFor() }
            synchronized(this) { finish(id,run,"failed",failure.message?.takeIf {
                it.matches(Regex("workspace_[a-z_]+")) } ?: "workspace_session_start_or_io_failed") }
        } finally {
            process?.let { p -> listOf<Closeable>(p.inputStream,p.errorStream,p.outputStream).forEach { runCatching { it.close() } } }
        }
    }

    @Synchronized fun failPending(id: String, code: String) {
        val run = runs[id] ?: return
        if(states[id]?.phase != "pending") return
        finish(id,run,"failed",code)
    }
    @Synchronized fun read(scope: WorkspaceSessionScope,id: String,cursor: Long=0,maxBytes: Int=16384): WorkspaceSessionOutput {
        val state = owned(scope,id)
        require(cursor >= 0 && maxBytes in 4..65536) { "workspace_session_cursor_invalid" }
        val buffer = runs[id]?.buffer ?: readBuffer(id)
        return buffer.read(state,cursor,maxBytes)
    }
    @Synchronized fun write(scope: WorkspaceSessionScope, requestId: String,id: String,text: String,
        closeInput: Boolean=false): WorkspaceSessionReceipt {
        owned(scope,id)
        check(!closed && allowed(scope)) { "workspace_session_disabled_or_unbound" }
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 16384 && (bytes.isNotEmpty() || closeInput)) { "workspace_session_input_invalid" }
        val fingerprint = digest("write\u0000$id\u0000$closeInput\u0000$text")
        duplicate(scope,requestId,fingerprint)?.let { return it }
        val run = runs[id] ?: error("workspace_session_not_running")
        check(states[id]?.phase == "running" && run.writing == null) { "workspace_session_not_ready_for_input" }
        val result = WorkspaceSessionReceipt(requestId,"write",id,"queued",fingerprint)
        saveReceipt(scope,result)
        run.writing = requestId
        workers.execute {
            var completed = false
            try {
                check(allowed(scope)) { "workspace_session_disabled_or_unbound" }
                val stream = run.process!!.outputStream
                stream.write(bytes); stream.flush()
                if(closeInput) stream.close()
                completed = true
            } catch (_: Exception) { /* A partial pipe write is unknown, never safe to replay. */ }
            synchronized(this) {
                val previous = lookup(scope,requestId)
                if (previous?.status == "queued") runCatching {
                    saveReceipt(scope,previous.copy(status=if(completed) "written" else "unknown"))
                }.onFailure { stopInternal(id,"workspace_session_receipt_failed") }
                if(run.writing == requestId) run.writing=null
            }
        }
        timer.schedule({ synchronized(this) {
            if (run.writing == requestId) {
                runCatching { saveReceipt(scope,result.copy(status="unknown")) }
                stopInternal(id,"workspace_session_input_timeout_unknown")
            }
        } },inputTimeoutMs,TimeUnit.MILLISECONDS)
        return result
    }

    @Synchronized fun stop(scope: WorkspaceSessionScope,id: String): WorkspaceSessionState {
        owned(scope,id); stopInternal(id); return states.getValue(id)
    }
    @Synchronized fun stopRoot(root: String) { runs.filterValues { it.scope.root==root }.keys.toList().forEach { stopInternal(it) } }
    @Synchronized fun stopAll() { runs.keys.toList().forEach { stopInternal(it) } }
    @Synchronized fun humanStop(root: String,id: String) {
        check(states[id]?.scope?.root == root) { "workspace_session_scope_denied" }; stopInternal(id)
    }
    @Synchronized fun humanReadTail(root: String, id: String, maxBytes: Int = 8192): String {
        val state = states[id] ?: error("workspace_session_not_found")
        check(state.scope.root == root) { "workspace_session_scope_denied" }
        val buffer = runs[id]?.buffer ?: readBuffer(id)
        val probe = buffer.read(state, 0L, 4)
        val total = probe.oldestCursor + (if (probe.more) maxOf(probe.nextCursor - probe.oldestCursor, 0L) else 0L)
        val start = maxOf(probe.oldestCursor, (buffer.read(state, Long.MAX_VALUE / 2, 4).nextCursor) - maxBytes)
        return buffer.read(state, start.coerceAtLeast(0L), maxBytes.coerceIn(64, 65536)).text
    }
    private fun stopInternal(id: String, code: String?=null) {
        val run=runs[id] ?: return
        if(states[id]?.phase == "pending") { finish(id,run,"stopped",code); return }
        if(states[id]?.phase == "stopping") return
        val state=states.getValue(id).copy(phase="stopping",code=code)
        states[id]=state
        runCatching { saveState(state) }; changed()
        run.process?.let { p ->
            p.destroy()
            timer.schedule({ if(p.isAlive) p.destroyForcibly() },500,TimeUnit.MILLISECONDS)
        }
        // If start is still in flight, launchOnWorker kills it before running any stdin.
    }
    private fun finish(id: String,run: Run,phase: String,code: String?,exit: Int?=null) {
        if(runs[id] !== run) return
        try {
            flush(id,run)
            put(states.getValue(id).copy(phase=phase,code=code,exitCode=exit))
            updateStartReceipt(run.scope,id,if(phase=="failed") "failed" else phase)
        } catch (_: Exception) {
            states[id]=states.getValue(id).copy(phase=phase,code="workspace_session_storage_failed",exitCode=exit)
        } finally { runs.remove(id); run.lease.close(); changed() }
    }
    private fun drain(id: String,run: Run,stream: java.io.InputStream,
                      prefix: java.io.ByteArrayOutputStream? = null) = Thread({
        try { stream.use { input ->
            val bytes=ByteArray(8192)
            while(true) { val count=input.read(bytes); if(count<0) break
                if (prefix != null && prefix.size() < 4096) prefix.write(bytes,0,minOf(count,4096-prefix.size()))
                synchronized(this) { if(runs[id] === run) { run.buffer.append(bytes,count); run.dirty=true } }
            }
        } } catch (_: Exception) { /* Shutdown closes pipes; never escape a daemon thread. */ }
    },"workspace-session-output").apply { isDaemon=true; start() }

    private fun owned(scope: WorkspaceSessionScope,id: String): WorkspaceSessionState {
        val state=states[id] ?: error("workspace_session_not_found")
        check(state.scope==scope) { "workspace_session_scope_denied" }; return state
    }
    private fun duplicate(scope: WorkspaceSessionScope,requestId: String,fingerprint: String): WorkspaceSessionReceipt? =
        lookup(scope,requestId)?.also { check(it.fingerprint==fingerprint) { "workspace_session_request_conflict" } }
    private fun put(state: WorkspaceSessionState) { saveState(state); states[state.id]=state; changed() }
    private fun saveState(s: WorkspaceSessionState) { val p=scopeProperties(s.scope)
        p["id"]=s.id; p["created"]=s.created.toString(); p["phase"]=s.phase
        s.code?.let { p["code"]=it }; s.exitCode?.let { p["exitCode"]=it.toString() }; save(File(directory,"${s.id}.meta"),p)
    }
    private fun readState(p: Properties)=WorkspaceSessionState(p.getProperty("id").also { UUID.fromString(it) },readScope(p),
        p.getProperty("created").toLong(),p.getProperty("phase"),p.getProperty("code"),p.getProperty("exitCode")?.toInt())
    private fun receipt(p: Properties)=WorkspaceSessionReceipt(p.getProperty("requestId"),p.getProperty("operation"),
        p.getProperty("sessionId"),p.getProperty("status"),p.getProperty("fingerprint"))
    private fun receiptFile(scope: WorkspaceSessionScope,requestId: String): File {
        require(requestId.matches(Regex("[A-Za-z0-9_.:-]{1,128}"))) { "workspace_session_request_id_invalid" }
        return File(directory,"${digest("${scope.owner}\u0000${scope.workspace}\u0000${scope.root}\u0000$requestId")}.receipt")
    }
    private fun saveReceipt(scope: WorkspaceSessionScope,r: WorkspaceSessionReceipt) {
        val p=scopeProperties(scope); p["requestId"]=r.requestId; p["operation"]=r.operation; p["sessionId"]=r.sessionId
        p["status"]=r.status; p["fingerprint"]=r.fingerprint; save(receiptFile(scope,r.requestId),p)
    }
    private fun updateStartReceipt(scope: WorkspaceSessionScope,id: String,status: String) {
        // Retain the start request key in a tiny index: recovery never needs a directory-wide receipt scan.
        val index=File(directory,"$id.start")
        if(index.exists()) lookup(scope,index.readText())?.let { saveReceipt(scope,it.copy(status=status)) }
        else directory.listFiles { f->f.name.endsWith(".receipt") }?.firstOrNull { f ->
            val p=load(f); p.getProperty("sessionId")==id && p.getProperty("operation")=="start"
        }?.let { val r=receipt(load(it)); atomic(index,r.requestId.toByteArray()); saveReceipt(scope,r.copy(status=status)) }
    }
    private fun scopeProperties(s: WorkspaceSessionScope)=Properties().apply { put("owner",s.owner); put("workspace",s.workspace); put("root",s.root) }
    private fun readScope(p: Properties)=WorkspaceSessionScope(p.getProperty("owner"),p.getProperty("workspace"),p.getProperty("root"))
    private fun flush(id: String,run: Run) { atomic(File(directory,"$id.output"),run.buffer.encode()); run.dirty=false }
    private fun readBuffer(id: String)=OutputBuffer(outputLimit).apply {
        val f=File(directory,"$id.output"); if(f.exists()) decode(f.readBytes())
    }
    private fun load(f: File)=Properties().apply { f.inputStream().use { load(it) } }
    private fun save(f: File,p: Properties) { val bytes=java.io.ByteArrayOutputStream(); p.store(bytes,null); atomic(f,bytes.toByteArray()) }
    private fun atomic(f: File,bytes: ByteArray) {
        val tmp=File(directory,"${f.name}.tmp")
        FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
        Files.move(tmp.toPath(),f.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
    }
    override fun close() { synchronized(this) { closed=true; stopAll() }
        // Workers/reaper retain the lease until children exit. Timer remains until all runs stop.
        workers.execute { while(activeCount()>0) Thread.sleep(20); timer.shutdown(); workers.shutdown() }
    }
    companion object { private fun digest(value: String)=MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) } }
}

private class OutputBuffer(private val limit: Int) {
    private val ring=ByteArray(limit)
    private var end=0L
    private var length=0
    fun append(bytes: ByteArray,count: Int) { for(i in 0 until count) { ring[(end%limit).toInt()]=bytes[i]; end++ }; length=minOf(limit,length+count) }
    private fun bytes(start: Long,count: Int)=ByteArray(count) { ring[((start+it)%limit).toInt()] }
    fun read(state: WorkspaceSessionState,cursor: Long,max: Int): WorkspaceSessionOutput {
        val oldest=end-length
        require(cursor<=end) { "workspace_session_cursor_ahead" }
        var start=maxOf(oldest,cursor)
        // Skip a torn leading UTF-8 continuation byte. Cursors are byte offsets, not characters.
        while(start<end && (ring[(start%limit).toInt()].toInt() and 0xc0)==0x80) start++
        var next=minOf(end,start+max)
        if(next<end || state.active) {
            var lead=next-1
            while(lead>start && (ring[(lead%limit).toInt()].toInt() and 0xc0)==0x80) lead--
            if(lead>=start) {
                val byte=ring[(lead%limit).toInt()].toInt() and 0xff
                val expected=when(byte) { in 0xc2..0xdf->2; in 0xe0..0xef->3; in 0xf0..0xf4->4; else->1 }
                if(next-lead<expected) next=lead
            }
        }
        return WorkspaceSessionOutput(state,bytes(start,(next-start).toInt()).toString(Charsets.UTF_8),next,oldest,cursor<oldest,next<end && next>start)
    }
    fun encode(): ByteArray=java.nio.ByteBuffer.allocate(8+length).putLong(end).put(bytes(end-length,length)).array()
    fun decode(encoded: ByteArray) { require(encoded.size in 8..limit+8)
        val b=java.nio.ByteBuffer.wrap(encoded); val savedEnd=b.long; val saved=ByteArray(b.remaining()); b.get(saved)
        require(savedEnd>=saved.size); end=savedEnd-saved.size; length=0; append(saved,saved.size)
    }
}
