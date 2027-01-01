package me.rerere.rikkahub.data.orbis.plugins

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceShellStatus
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal fun openPlugins(context: Context, owner: String): PluginRepository {
    require(owner.matches(Regex("[A-Za-z0-9_-]{1,80}")))
    return PluginRepository(File(context.filesDir.canonicalFile,"orbis-plugins/$owner"))
}
internal fun pluginGrants(context: Context, owner: String): PluginGrantStore {
    require(owner.matches(Regex("[A-Za-z0-9_-]{1,80}")))
    return PluginGrantStore(File(context.noBackupFilesDir.canonicalFile,"personal-plugin-grants/$owner"))
}

/** Capability broker in the app process; no Context, file handles or app secrets cross into JavaScript. */
internal class PluginHost(
    private val context: Context,
    val owner: String,
    private val settings: SettingsStore,
    private val workspaces: WorkspaceRepository,
    private val conversationId: String? = null,
) {
    val repository=openPlugins(context,owner)
    val grants=pluginGrants(context,owner)
    private fun assistant()=settings.settingsFlow.value.assistants.firstOrNull { it.id.toString()==owner }
    fun enabled()=assistant()?.localTools?.contains(LocalToolOption.PersonalPlugins)==true &&
        me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(context).permits(owner,"tool","orbis_personal_plugins")
    fun approved(entry: PluginEntry, version: PluginVersion?=entry.active()): Boolean = version?.let {
        runCatching { grants.read(entry.id,it.number)?.hash==it.hash }.getOrDefault(false)
    } ?: false
    fun runnable(id: String, hash: String): Boolean = enabled() && runCatching {
        repository.snapshot().entries.firstOrNull { it.id==id }?.let { it.enabled && it.active()?.hash==hash && approved(it) &&
            me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(context).permits(owner,"tool","orbis_plugin_${it.active()!!.body.name}") }==true
    }.getOrDefault(false)
    fun hasPermission(id: String, hash: String, permission: String): Boolean = runCatching {
        val version=repository.snapshot().entries.first { it.id==id }.active() ?: return@runCatching false
            version.hash==hash && pluginPermissionGranted(permission,version.body.permissions,grants.read(id,version.number)?.permissions.orEmpty())
    }.getOrDefault(false)

    suspend fun approve(id: String, revision: Int, version: Int, permissions: Set<String>) = withContext(Dispatchers.IO) {
        val entry=repository.snapshot().entries.firstOrNull { it.id==id } ?: error("plugin_not_found")
        check(entry.revision==revision) { "plugin_revision_conflict" }
        val target=entry.versions.firstOrNull { it.number==version } ?: error("plugin_version_missing")
        val workspace=assistant()?.workspaceId?.toString()
        if("shell" in permissions) checkWorkspace(workspace)
        pausePluginSentinels(context,owner,id)
        repository.locked {
            check(repository.snapshot().entries.firstOrNull { it.id==id }?.revision==revision) { "plugin_revision_conflict" }
            grants.approve(id,target,permissions,workspace)
            repository.activate(id,revision,version)
        }
        disablePluginMcpConnection(context,owner,id,settings)
        if(target.body.events.isNotEmpty() && pluginPermissionGranted("events",target.body.permissions,permissions)) {
            bindPluginEvents(context,PluginBinding(owner,id,target.hash,conversationId))
            if(pluginPermissionGranted("background.run",target.body.permissions,permissions)) PluginBackgroundService.start(context)
        }
    }
    suspend fun setEnabled(id: String, revision: Int, value: Boolean) = withContext(Dispatchers.IO) {
        check(repository.snapshot().entries.firstOrNull {it.id==id}?.revision==revision) {"plugin_revision_conflict"}
        if(!value) pausePluginSentinels(context,owner,id)
        repository.locked {
            val entry=repository.snapshot().entries.firstOrNull { it.id==id } ?: error("plugin_not_found")
            if(value) check(approved(entry)) { "plugin_not_approved" }
            repository.setEnabled(id,revision,value)
        }
        if(!value) disablePluginMcpConnection(context,owner,id,settings)
        if(value) {
            val current=repository.snapshot().entries.first {it.id==id}.active()!!
            if(current.body.events.isNotEmpty() && hasPermission(id,current.hash,"events")) {
                bindPluginEvents(context,PluginBinding(owner,id,current.hash,conversationId))
                if(hasPermission(id,current.hash,"background.run")) PluginBackgroundService.start(context)
            }
        }
    }
    suspend fun delete(id: String, revision: Int) = withContext(Dispatchers.IO) {
        check(repository.snapshot().entries.firstOrNull {it.id==id}?.revision==revision) {"plugin_revision_conflict"}
        pausePluginSentinels(context,owner,id)
        repository.locked {
            repository.delete(id,revision); grants.revoke(id)
            PluginFiles(File(repository.root,"data/$id")).deleteAll()
            PluginAssets(File(repository.root,"assets/$id")).deleteAll()
            PluginSecrets(context,owner,id).deleteAll()
            PluginLocalDiagnostics.open(context,owner,id).deleteAll()
        }
        disablePluginMcpConnection(context,owner,id,settings,remove=true)
    }
    fun assets(id: String): PluginAssets = PluginAssets(File(repository.root,"assets/$id"))
    fun localDiagnostics(id: String): List<PluginLocalFailureDiagnostic> = PluginLocalDiagnostics.open(context,owner,id).readAll()
    private suspend fun checkWorkspace(id: String?) {
        check(id!=null && assistant()?.workspaceId?.toString()==id) { "plugin_workspace_changed" }
        val workspace=workspaces.getById(id) ?: error("plugin_workspace_changed")
        check(workspace.shellStatus==WorkspaceShellStatus.READY.name) { "plugin_workspace_approval_required" }
    }

    suspend fun execute(id: String, hash: String, arguments: JsonElement, beforeResponse: Boolean = false,
        jobGuard: () -> Unit = {}, progress: (String, Int?) -> Unit = { _, _ -> }, entryPoint: String? = null, humanInitiated: Boolean = false): JsonObject = withContext(Dispatchers.IO) {
        jobGuard()
        check(runnable(id,hash)) { "plugin_disabled" }
        val entry=repository.snapshot().entries.first { it.id==id }
        val version=entry.active() ?: error("plugin_not_approved")
        check(version.hash==hash) { "plugin_revision_conflict" }
        if(beforeResponse) check(version.body.beforeResponse && hasPermission(id,hash,"response.check")) { "plugin_permission_denied" }
        val script=when {
            entryPoint==null -> {if(!beforeResponse) PluginSchema.validateArguments(version.body.parameters,arguments);version.body.code}
            entryPoint=="@host" -> "return orbis.host(args.method,args.params);"
            entryPoint.startsWith("event:") -> {
                check(hasPermission(id,hash,"events")) {"plugin_permission_denied"}
                version.body.events.firstOrNull {it.event==entryPoint.removePrefix("event:")}?.code ?: error("plugin_event_missing")
            }
            else -> version.body.tools.firstOrNull {it.name==entryPoint}?.let {
                check(!it.humanOnly || humanInitiated) { "plugin_human_action_required" }
                PluginSchema.validateArguments(it.parameters,arguments);it.code
            } ?: error("plugin_tool_missing")
        }
        val timeoutMs=version.body.runtimeSeconds*1000L
        repository.recoverInterrupted()
        val run=repository.begin(id,hash)
        val executionJob=currentCoroutineContext()[Job]!!
        val active=AtomicBoolean(true)
        val start=SystemClock.elapsedRealtime()
        val calls=AtomicInteger(0)
        val callOutcomes=ConcurrentHashMap<Int,PluginRecordedCallOutcome>()
        val hostFailures=ConcurrentHashMap<Int,PluginHostBridgeFailure>()
        val files=PluginFiles(File(repository.root,"data/$id"))
        val clientBuilder=OkHttpClient.Builder().callTimeout(timeoutMs,TimeUnit.MILLISECONDS).connectTimeout(minOf(timeoutMs,15_000),TimeUnit.MILLISECONDS)
            .proxy(java.net.Proxy.NO_PROXY)
            .readTimeout(minOf(timeoutMs,30_000),TimeUnit.MILLISECONDS).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).cookieJar(CookieJar.NO_COOKIES).cache(null).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
            .dns { host -> InetAddress.getAllByName(host).toList().also { addresses ->
                check(addresses.isNotEmpty() && (hasPermission(id,hash,"all") || addresses.all(::publicPluginAddress))) { "plugin_network_private_address" }
            } }
        fun current(): PluginGrant {
            jobGuard()
            check(executionJob.isActive) { "plugin_interrupted" }
            check(active.get() && SystemClock.elapsedRealtime()-start<timeoutMs) { "plugin_timeout" }
            check(runnable(id,hash)) { "plugin_disabled" }
            val grant=grants.read(id,version.number)?.takeIf { it.hash==hash } ?: error("plugin_not_approved")
            return grant
        }
        fun requirePermission(permission: String): PluginGrant {
            val grant=current()
            check(pluginPermissionGranted(permission,version.body.permissions,grant.permissions)) { "plugin_permission_denied" }
            return grant
        }
        fun checkUrl(url: HttpUrl) {
            requirePermission("network")
            check(hasPermission(id,hash,"all") || (url.isHttps && url.port==443 && url.username.isEmpty() && url.password.isEmpty() && url.host in version.body.networkHosts)) { "plugin_network_host_denied" }
        }
        val client = clientBuilder.addInterceptor { chain ->
            checkUrl(chain.request().url)
            chain.proceed(chain.request())
        }.build()
        // Revoke an in-flight plugin HTTP exchange as well as preventing the next poll.
        val revocationWatch = CoroutineScope(currentCoroutineContext()).launch(Dispatchers.IO) {
            while(active.get()) {
                delay(100)
                if(!runnable(id,hash)) { client.dispatcher.cancelAll(); break }
            }
        }
        fun host(request: String): String {
          var journalIndex: Int?=null
          var journalMethod: String?=null
          var dispatched=false
          val markDispatched: () -> Unit = {
              dispatched=true
              val idx=journalIndex
              val m=journalMethod
              if(idx!=null && m!=null) callOutcomes[idx]=PluginRecordedCallOutcome(idx,m,"unknown")
          }
          return try {
            current(); val index=calls.incrementAndGet()
            val p=pluginJson.parseToJsonElement(request).jsonObject
            val method=p["method"]?.jsonPrimitive?.content ?: error("plugin_host_arguments_invalid")
            repository.recordCall(id,run.id,index,method)
            journalIndex=index; journalMethod=method
            // Expose in-flight state to outer timeout/crash recovery immediately, matching the durable journal.
            callOutcomes[index]=PluginRecordedCallOutcome(index,method,"unknown")
            val params=p["params"] as? JsonObject ?: JsonObject(emptyMap())
            fun text(key: String)=(params[key] as? JsonPrimitive)?.contentOrNull ?: error("plugin_host_arguments_invalid")
            val value: JsonElement=when(method) {
                "secrets.get" -> {requirePermission("secrets");PluginSecrets(context,owner,id).get(text("name"))?.let(::JsonPrimitive) ?: JsonNull}
                "secrets.set" -> {requirePermission("secrets");val name=text("name");val secret=text("value");markDispatched();PluginSecrets(context,owner,id).set(name,secret);JsonPrimitive(true)}
                "secrets.remove" -> {requirePermission("secrets");val name=text("name");markDispatched();JsonPrimitive(PluginSecrets(context,owner,id).remove(name))}
                "progress" -> {
                    val message=text("text"); require(message.length<=240) { "plugin_host_arguments_invalid" }
                    val percent=params["percent"]?.jsonPrimitive?.intOrNull
                    require(percent==null || percent in 0..100) { "plugin_host_arguments_invalid" }
                    markDispatched(); progress(message,percent); JsonPrimitive(true)
                }
                "files.readPage" -> {
                    requirePermission("filesystem.read")
                    val value=files.read(text("name"))
                    val offset=params["offset"]?.jsonPrimitive?.intOrNull ?: 0
                    val limit=params["limit"]?.jsonPrimitive?.intOrNull ?: 16000
                    require(offset in 0..PLUGIN_FILE_BYTES && limit in 1..16000) { "plugin_host_arguments_invalid" }
                    buildJsonObject { put("text",value?.drop(offset)?.take(limit)?.let(::JsonPrimitive) ?: JsonNull)
                        put("total_chars",value?.length ?: 0); if(value!=null && offset+limit<value.length) put("next_offset",offset+limit) }
                }
                "files.stat" -> {requirePermission("filesystem.read"); pluginFileInfo(files.binary(text("name")))}
                "files.readBase64" -> {
                    requirePermission("filesystem.read")
                    val file=files.binary(text("name"))
                    val (base64,next)=files.readBase64(file.name,params["offset"]?.jsonPrimitive?.longOrNull ?: 0,
                        params["limit"]?.jsonPrimitive?.intOrNull ?: 48*1024)
                    buildJsonObject {put("base64",base64);put("next_offset",next);put("bytes",file.length());put("eof",next>=file.length())}
                }
                "files.writeBase64" -> {
                    requirePermission("filesystem.write")
                    val name=text("name")
                    val bytes=try {java.util.Base64.getDecoder().decode(text("base64"))} catch(_:IllegalArgumentException) {error("plugin_base64_invalid")}
                    markDispatched()
                    pluginFileInfo(bytes.inputStream().use {files.writeStream(name,it) {requirePermission("filesystem.write")}})
                }
                "network.download" -> {
                    requirePermission("network");requirePermission("filesystem.write")
                    val name=text("name")
                    val url=text("url").toHttpUrlOrNull() ?: error("plugin_network_host_denied")
                    checkUrl(url)
                    val req=pluginHttpRequest(url,params)
                    val maxBytes=params["max_bytes"]?.jsonPrimitive?.longOrNull ?: PLUGIN_BINARY_BYTES.toLong()
                    markDispatched()
                    pluginDownload(client,req,files,name,maxBytes,::checkUrl) {
                        requirePermission("network");requirePermission("filesystem.write")
                    }
                }
                "files.remove" -> { requirePermission("filesystem.write"); val name=text("name"); markDispatched(); JsonPrimitive(files.remove(name) { requirePermission("filesystem.write") }) }
                "files.append" -> { requirePermission("filesystem.write"); val name=text("name"); val body=text("text"); markDispatched(); files.append(name,body) { requirePermission("filesystem.write") }; JsonPrimitive(true) }
                "files.read" -> { requirePermission("filesystem.read"); files.read(text("name"))?.let(::JsonPrimitive) ?: JsonNull }
                "files.list" -> { requirePermission("filesystem.read"); JsonArray(files.list().map(::JsonPrimitive)) }
                "files.write" -> { repository.locked {
                    requirePermission("filesystem.write"); val name=text("name"); val body=text("text"); markDispatched(); files.write(name,body) { requirePermission("filesystem.write") }
                }; JsonPrimitive(true) }
                "network.request", "network.github", "network.upload" -> {
                    requirePermission("network")
                    val metadata=method=="network.github"
                    val url=(if(metadata) pluginGithubUrl(params) else text("url")).toHttpUrlOrNull() ?: error("plugin_network_host_denied")
                    checkUrl(url)
                    val upload=if(method=="network.upload") {requirePermission("filesystem.read");files.binary(text("name"))} else null
                    val requestParams=if(metadata) JsonObject(emptyMap()) else if(upload!=null && "method" !in params) JsonObject(params+("method" to JsonPrimitive("POST"))) else params
                    val req=pluginHttpRequest(url,requestParams,upload)
                    markDispatched()
                    client.newCall(req).execute().use { response ->
                        val bytes=response.body.byteStream().use { input ->
                            val out=java.io.ByteArrayOutputStream(); val buffer=ByteArray(2048)
                            while(true) { val n=input.read(buffer); if(n<0) break; check(out.size()+n<=if(metadata) 1024*1024 else 64*1024) { "plugin_output_limit" }; out.write(buffer,0,n) }
                            out.toByteArray()
                        }
                        current(); if(metadata) pluginGithubMetadata(response.code,bytes.toString(Charsets.UTF_8),params["kind"]?.jsonPrimitive?.content ?: "release")
                            else buildJsonObject { put("status",response.code); put("body",bytes.toString(Charsets.UTF_8))
                                put("headers",JsonObject(response.headers.toMap().mapValues {JsonPrimitive(it.value)})) }
                    }
                }
                "clipboard.read" -> {
                    requirePermission("clipboard.read")
                    val clipboard=context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    // Plain text only: do not coerce arbitrary URIs (which could read other providers).
                    val value=clipboard.primaryClip?.takeIf { it.itemCount>0 }?.getItemAt(0)?.text?.toString().orEmpty()
                    check(value.toByteArray().size<=24*1024) { "plugin_output_limit" }; JsonPrimitive(value)
                }
                "clipboard.write" -> {
                    requirePermission("clipboard.write"); val text=text("text")
                    check(text.toByteArray().size<=24*1024) { "plugin_output_limit" }
                    markDispatched()
                    (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Orbis 插件",text))
                    JsonPrimitive(true)
                }
                "shell.run" -> {
                    val grant=requirePermission("shell"); val command=text("command")
                    require(command.toByteArray().size<=4096) { "plugin_request_size" }
                    runBlocking {
                        checkWorkspace(grant.workspaceId)
                        markDispatched()
                        val answer=withTimeout((timeoutMs-(SystemClock.elapsedRealtime()-start)).coerceAtLeast(1)) {
                            workspaces.executeCommand(grant.workspaceId!!,command,timeoutMillis=(timeoutMs-(SystemClock.elapsedRealtime()-start)).coerceAtLeast(1))
                        }
                        current(); buildJsonObject { put("result",answer.toString().take(24*1024)) }
                    }
                }
                else -> runBlocking {
                    withTimeout((timeoutMs-(SystemClock.elapsedRealtime()-start)).coerceAtLeast(1)) {
                        PluginNativeBridge(context,owner,conversationId,id,hash,"${run.id}:$index",humanInitiated,
                            onDispatch=markDispatched) { requirePermission(it) }.execute(method,params)
                    }
                }
            }
            markDispatched()
            current()
            val outcome=if(value is JsonObject && value["ok"]?.jsonPrimitive?.booleanOrNull==false)
                if(value["outcome"]?.jsonPrimitive?.contentOrNull=="unknown") "unknown" else "not_completed" else "returned"
            val serialized=buildJsonObject { put("ok",true); put("value",value) }.toString()
            check(serialized.toByteArray().size<=PLUGIN_OUTPUT_BYTES) { "plugin_output_limit" }
            repository.recordCall(id,run.id,index,method,outcome)
            callOutcomes[index]=PluginRecordedCallOutcome(index,method,outcome)
            journalIndex=null
            serialized
        } catch(failure: Exception) {
            val code=pluginError(failure)
            val rejectedBeforeExecution=pluginHostCallRejectedBeforeExecution(failure,code,dispatched)
            val callOutcome=if(rejectedBeforeExecution) "not_started" else "unknown"
            val safeMessage=pluginHostErrorMessage(failure,code,callOutcome)
            val failIndex=journalIndex ?: calls.incrementAndGet()
            journalIndex?.let { index ->
                val methodName=journalMethod!!
                runCatching { repository.recordCall(id,run.id,index,methodName,callOutcome) }
                callOutcomes[index]=PluginRecordedCallOutcome(index,methodName,callOutcome)
            }
            hostFailures[failIndex]=PluginHostBridgeFailure(failIndex,journalMethod ?: "host",code,safeMessage,callOutcome)
            buildJsonObject {
                put("ok",false); put("error",code); put("message",safeMessage)
                put("call_index",failIndex)
                journalMethod?.let { put("method",it) }
                put("call_outcome",callOutcome)
                if(rejectedBeforeExecution) put("execution_performed",false)
            }.toString()
        }
        }
        try {
            val result=PluginSandbox.run(context,script,arguments,timeoutMs,version.body.modules,::host)
            // Revocation wins even if a worker's successful callback is already in flight.
            current()
            val checked= !beforeResponse || pluginCheckVerdict(result,(arguments as? JsonObject)?.get("text")?.jsonPrimitive?.content.orEmpty()).passed
            val success=result["ok"]?.jsonPrimitive?.booleanOrNull==true && checked
            val (code, uncaughtHostIndex)=pluginResolveSandboxFailureCode(result,checked,hostFailures)
            repository.finish(id,run.id,if(success) "succeeded" else "failed",SystemClock.elapsedRealtime()-start,code)
            val snapshotCalls=callOutcomes.values.sortedBy { it.index }
            val preliminary=pluginExecutionReceipt(result,run.id,version.number,success,code,uncaughtHostIndex,hostFailures,snapshotCalls)
            val savedDiag=if(!success) runCatching {
                PluginLocalDiagnostics.open(context,owner,id).append(PluginLocalFailureDiagnostic(
                    runId=run.id,
                    version=version.number,
                    recordedAt=System.currentTimeMillis(),
                    error=code ?: "plugin_execution_failed",
                    message=preliminary["message"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    failedStep=preliminary["failed_step"]?.jsonPrimitive?.contentOrNull,
                    failedCallIndex=preliminary["failed_call_index"]?.jsonPrimitive?.intOrNull,
                    failedCallOutcome=preliminary["failed_call_outcome"]?.jsonPrimitive?.contentOrNull,
                    runExecutionState=preliminary["run_execution_state"]?.jsonPrimitive?.contentOrNull,
                    priorCallsCompleted=preliminary["prior_calls_completed"]?.jsonPrimitive?.intOrNull ?: 0,
                    priorCallsUnknown=preliminary["prior_calls_unknown"]?.jsonPrimitive?.intOrNull ?: 0,
                    detail=result["detail"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    logs=result["logs"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    logsTruncated=result["logs_truncated"]?.jsonPrimitive?.booleanOrNull == true,
                ))
                true
            }.getOrDefault(false) else false
            if(savedDiag) JsonObject(preliminary+("local_diagnostic_saved" to JsonPrimitive(true))) else preliminary
        } catch(cancelled: CancellationException) {
            repository.finish(id,run.id,"cancelled",SystemClock.elapsedRealtime()-start,"plugin_interrupted"); throw cancelled
        } catch(failure: Exception) {
            val code=pluginError(failure)
            repository.finish(id,run.id,if(code=="plugin_timeout") "timed_out" else "failed",SystemClock.elapsedRealtime()-start,code)
            val snapshotCalls=callOutcomes.values.sortedBy { it.index }
            val preliminary=pluginExecutionReceipt(
                result=buildJsonObject { put("ok",false); put("error",code) },
                runId=run.id,
                versionNumber=version.number,
                success=false,
                code=code,
                uncaughtHostCallIndex=null,
                hostFailures=hostFailures,
                callOutcomes=snapshotCalls,
            )
            val savedDiag=runCatching {
                PluginLocalDiagnostics.open(context,owner,id).append(PluginLocalFailureDiagnostic(
                    runId=run.id,
                    version=version.number,
                    recordedAt=System.currentTimeMillis(),
                    error=code,
                    message=preliminary["message"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    runExecutionState=preliminary["run_execution_state"]?.jsonPrimitive?.contentOrNull,
                    priorCallsCompleted=preliminary["prior_calls_completed"]?.jsonPrimitive?.intOrNull ?: 0,
                    priorCallsUnknown=preliminary["prior_calls_unknown"]?.jsonPrimitive?.intOrNull ?: 0,
                ))
                true
            }.getOrDefault(false)
            if(savedDiag) JsonObject(preliminary+("local_diagnostic_saved" to JsonPrimitive(true))) else preliminary
        } finally { active.set(false); revocationWatch.cancel(); client.dispatcher.cancelAll(); client.connectionPool.evictAll() }
    }
}

internal fun publicPluginAddress(address: InetAddress): Boolean {
    if(address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress) return false
    val b=address.address.map { it.toInt() and 255 }
    if(b.size==4) return b[0] !in setOf(0,10,127) && b[0]<224 && !(b[0]==100 && b[1] in 64..127) &&
        !(b[0]==169 && b[1]==254) && !(b[0]==172 && b[1] in 16..31) && !(b[0]==192 && b[1]==168) &&
        !(b[0]==198 && b[1] in 18..19)
    // Only global-unicast IPv6. ULA, link-local, mapped/private and transition addresses are excluded.
    return b.size==16 && (b[0] and 0xe0)==0x20 && !(b[0]==0x20 && b[1]==0x02)
}
