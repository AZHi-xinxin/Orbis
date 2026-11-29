package me.rerere.rikkahub.data.orbis.plugins

import me.rerere.ai.ui.UIMessagePart
import android.app.Application
import android.os.SystemClock
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.AppScope
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class PluginSandboxDeviceTest {
    private class Fixture : AutoCloseable {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        init {
            check(InstrumentationRegistry.getInstrumentation() is IsolatedGenerationLoopRunner)
            check(context.packageName.endsWith(".bodylab") && context.applicationContext.javaClass==Application::class.java)
        }
        val scope=AppScope().also {it.cancel()}
        val assistant=Assistant(localTools=listOf(LocalToolOption.PersonalPlugins))
        val settings=SettingsStore(context,scope).also {it.settingsFlow.value=Settings(assistants=listOf(assistant),assistantId=assistant.id)}
        val db=Room.inMemoryDatabaseBuilder(context,AppDatabase::class.java).addCallback(object: androidx.room.RoomDatabase.Callback() {
            override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE message_fts (text TEXT,node_id TEXT,message_id TEXT,conversation_id TEXT,title TEXT,update_at TEXT)")
            }
        }).build()
        var ownsKoin=false
        val workspaceRoot=File(context.cacheDir,"plugin-test-${Uuid.random()}")
        val manager=WorkspaceManager(workspaceRoot)
        val workspaces=WorkspaceRepository(db.workspaceDao(),manager,RootfsInstaller(manager),settings)
        val host=PluginHost(context,assistant.id.toString(),settings,workspaces)
        fun body(code: String,permissions: List<String> = emptyList(),hosts: List<String> = emptyList())=
            PluginManifest("probe","隔离测试","只用于自动化测试","合成数据，测试结束后删除。",code,permissions=permissions,networkHosts=hosts)
        suspend fun install(body: PluginManifest,permissions: Set<String> = body.permissions.toSet()): PluginEntry {
            val e=host.repository.propose(body,null,0)
            host.approve(e.id,e.revision,1,permissions)
            return host.repository.snapshot().entries.single()
        }
        suspend fun run(e: PluginEntry,args: JsonElement=JsonObject(emptyMap()))=host.execute(e.id,e.active()!!.hash,args)
        suspend fun bindConversation(factory: Boolean = false): PluginHost {
            check(org.koin.core.context.GlobalContext.getOrNull()==null)
            val files=me.rerere.rikkahub.data.files.FilesManager(context,me.rerere.rikkahub.data.repository.FilesRepository(db.managedFileDao()),scope)
            val repo=me.rerere.rikkahub.data.repository.ConversationRepository(db.conversationDao(),db.messageNodeDao(),db.favoriteDao(),db,files,me.rerere.rikkahub.data.db.fts.MessageFtsManager(db))
            val conversation=me.rerere.rikkahub.data.model.Conversation(assistantId=assistant.id,messageNodes=emptyList())
            repo.insertConversation(conversation)
            org.koin.core.context.startKoin { modules(org.koin.dsl.module {
                single {settings};single {workspaces};single {repo};single {files};single {me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRepository(db)}
                if(factory) single { me.rerere.rikkahub.data.ai.tools.ChatToolFactory(
                    me.rerere.rikkahub.utils.JsonInstant,me.rerere.rikkahub.data.repository.MemoryRepository(db.memoryDao()),repo,
                    me.rerere.rikkahub.data.ai.tools.local.LocalTools(context,me.rerere.rikkahub.data.event.AppEventBus(),me.rerere.tts.provider.TTSManager(context),settings),
                    me.rerere.rikkahub.data.ai.mcp.McpManager(settings,scope,files),me.rerere.rikkahub.data.files.SkillManager(context,settings),
                    workspaces,context,settingsStore=settings) }
            }) };ownsKoin=true
            return PluginHost(context,assistant.id.toString(),settings,workspaces,conversation.id.toString())
        }
        override fun close() {
            if(ownsKoin) {
                pluginJobs(context,assistant.id.toString()).list().forEach { runCatching {PluginJobScheduler.cancel(context,assistant.id.toString(),it.id)} }
                org.koin.core.context.stopKoin()
            }
            File(context.noBackupFilesDir,"personal-plugin-jobs/${assistant.id}").deleteRecursively()
            host.repository.root.deleteRecursively()
            File(context.noBackupFilesDir,"personal-plugin-grants/${assistant.id}").deleteRecursively()
            File(context.noBackupFilesDir,"personal-plugin-bindings/${assistant.id}").deleteRecursively()
            File(context.noBackupFilesDir,"personal-plugin-secrets/${assistant.id}").deleteRecursively()
            workspaceRoot.deleteRecursively();db.close()
        }
    }

    @Test fun chatSdkListsBoundAssistantsConversationsFromActualJavascript() = runBlocking {
        Fixture().use { f ->
            val bound=f.bindConversation()
            val e=f.install(f.body("return {windows:orbis.chat.list(),send:typeof orbis.chat.send,result:typeof orbis.chat.result};",listOf("chat.send")))
            val result=bound.execute(e.id,e.active()!!.hash,JsonObject(emptyMap()))
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            val output=result["result"]!!.jsonObject
            assertEquals(1,output["windows"]!!.jsonArray.size)
            assertEquals("function",output["send"]!!.jsonPrimitive.content)
            assertEquals("function",output["result"]!!.jsonPrimitive.content)
        }
    }

    @Test fun verboseLogsAndMoreThan128CallsKeepSuccessfulResult()=runBlocking {
        Fixture().use { f ->
            val e=f.install(f.body("console.log('日志'.repeat(6000)); for(let i=0;i<140;i++)orbis.files.write('last.txt',String(i));return {done:true};",listOf("filesystem.write")).copy(runtimeSeconds=60))
            val result=f.run(e)
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            assertTrue(result["logs_truncated"]!!.jsonPrimitive.boolean)
            assertTrue(result["result"]!!.jsonObject["done"]!!.jsonPrimitive.boolean)
            assertEquals("139",File(f.host.repository.root,"data/${e.id}/last.txt").readText())
            val history=f.host.repository.snapshot().entries.single().runs.last()
            assertEquals("succeeded",history.status)
            assertEquals(140,history.calls.last().index)
        }
    }

    @Test fun exportsSyntheticFixtureForFormalBackgroundServiceAcceptance()=runBlocking {
        Fixture().use {f ->
            val e=f.install(f.body("return true;",listOf("events","background.run","filesystem.read","filesystem.write")).copy(
                events=listOf(PluginEventHandler("timer","const n=Number(orbis.files.read('ticks.txt')||0);orbis.files.write('ticks.txt',String(n+1));return n+1;",1),
                    PluginEventHandler("screen.off","orbis.files.write('screen.txt','off');return true;"))))
            val root=File(f.context.getExternalFilesDir(null),"plugin-host-fixture").apply {mkdirs()}
            File(root,"plugins.json").writeText(File(f.host.repository.root,"plugins.json").readText())
            File(root,"grant.json").writeText(pluginJson.encodeToJsonElement(f.host.grants.read(e.id,1)!!).toString())
            File(root,"binding.json").writeText(pluginBindingFile(f.context,f.assistant.id.toString(),e.id).readText())
            File(root,"assistant.json").writeText(me.rerere.rikkahub.utils.JsonInstant.encodeToJsonElement(f.assistant).toString())
            File(root,"ids.json").writeText(buildJsonObject {put("owner",f.assistant.id.toString());put("id",e.id);put("hash",e.active()!!.hash)}.toString())
        }
    }
    @Test fun genericToolBridgeDiscoversAndCallsTheRealHostCatalogue()=runBlocking {
        Fixture().use {f ->
            val bound=f.bindConversation(factory=true)
            val model=me.rerere.ai.provider.Model(modelId="synthetic")
            val provider=me.rerere.ai.provider.ProviderSetting.OpenAI(models=listOf(model),apiKey="",baseUrl="https://unused.invalid")
            f.settings.settingsFlow.value=f.settings.settingsFlow.value.copy(providers=listOf(provider),chatModelId=model.id,
                assistants=listOf(f.assistant.copy(localTools=listOf(LocalToolOption.PersonalPlugins,LocalToolOption.TimeInfo))))
            val e=f.install(f.body("const t=orbis.tools.list({query:'get_time_info'}); const tool=t.tools.find(x=>x.name==='get_time_info'); if(!tool)throw Error('missing time'); return {catalog:t,result:orbis.tools.call(tool.name,{})};",listOf("all")).copy(runtimeSeconds=30))
            val result=bound.execute(e.id,e.active()!!.hash,JsonObject(emptyMap()))
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            assertTrue(result.toString(),result["result"]!!.jsonObject["result"]!!.jsonObject["parts"]!!.jsonArray.isNotEmpty())
            assertTrue(result.toString(),result["result"]!!.toString().contains("timestamp_ms"))
            assertFalse(result.toString(),result["result"]!!.toString().contains("orbis_personal_plugins"))
        }
    }
    @Test fun subscribedEventRunsThroughWorkManagerOnceAndStopsAfterDisable()=runBlocking {
        Fixture().use {f ->
            f.bindConversation()
            if(runCatching {androidx.work.WorkManager.getInstance(f.context)}.isFailure)
                androidx.work.WorkManager.initialize(f.context,androidx.work.Configuration.Builder().build())
            val e=f.install(f.body("return true;",listOf("events","filesystem.write")).copy(events=listOf(
                PluginEventHandler("message.human","orbis.files.append('events.txt',args.text+';');return true;"))))
            val source=Uuid.random().toString()
            emitPluginEvent(f.context,"message.human",source,buildJsonObject {put("text","synthetic")},f.assistant.id.toString())
            val out=File(f.host.repository.root,"data/${e.id}/events.txt")
            withTimeout(30_000) {while(!out.exists()) delay(100)}
            emitPluginEvent(f.context,"message.human",source,buildJsonObject {put("text","duplicate")},f.assistant.id.toString())
            f.host.setEnabled(e.id,e.revision,false)
            emitPluginEvent(f.context,"message.human",Uuid.random().toString(),buildJsonObject {put("text","disabled")},f.assistant.id.toString())
            delay(700)
            assertEquals("synthetic;",out.readText())
        }
    }
    @Test fun realNetworkDownloadsBinaryThenUploadsItThroughSandbox()=runBlocking {
        Fixture().use {f ->
            f.bindConversation()
            f.settings.settingsFlow.value=f.settings.settingsFlow.value.copy(assistants=listOf(f.assistant.copy(localTools=listOf(LocalToolOption.PersonalPlugins,LocalToolOption.LocalMusic))))
            val count=8000*16;val wav=java.nio.ByteBuffer.allocate(44+count*2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            wav.put("RIFF".toByteArray()).putInt(36+count*2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            wav.putInt(8000).putInt(16000).putShort(2).putShort(16).put("data".toByteArray()).putInt(count*2)
            repeat(count) {wav.putShort((it%5).toShort())}
            val bytes=wav.array()
            val server=java.net.ServerSocket(0,5,java.net.InetAddress.getByName("127.0.0.1"))
            val traffic=async(Dispatchers.IO) {
                repeat(2) {i -> server.accept().use {socket ->
                    socket.soTimeout=10000
                    val input=java.io.BufferedInputStream(socket.getInputStream())
                    fun line():String {val b=java.io.ByteArrayOutputStream();while(true){val c=input.read();check(c>=0);if(c==10)break;b.write(c)};return b.toString("UTF-8").trimEnd('\r')}
                    line();val headers=mutableMapOf<String,String>()
                    while(true) {val l=line();if(l.isEmpty())break;headers[l.substringBefore(':').lowercase()]=l.substringAfter(':').trim()}
                    if(i==1) {val payload=ByteArray(headers.getValue("content-length").toInt());java.io.DataInputStream(input).readFully(payload);assertArrayEquals(bytes,payload)}
                    val body=if(i==0)bytes else "{\"uploaded\":true}".toByteArray()
                    socket.getOutputStream().apply {write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray());write(body);flush()}
                }}
            }
            try {
                val url="http://127.0.0.1:${server.localPort}"
                val e=f.install(f.body("const d=orbis.network.download({url:'$url/file',name:'sample.wav'}); const u=orbis.network.upload({url:'$url/upload',name:'sample.wav'}); return {download:d,upload:u,imported:orbis.music.import({name:'sample.wav',title:'Synthetic plugin song',artist:'Synthetic author'})};",listOf("all")).copy(runtimeSeconds=30))
                val result=f.run(e);assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
                assertEquals(200,result["result"]!!.jsonObject["upload"]!!.jsonObject["status"]!!.jsonPrimitive.int)
                assertArrayEquals(bytes,File(f.host.repository.root,"data/${e.id}/sample.wav").readBytes())
                val imported=result["result"]!!.jsonObject["imported"]!!.jsonObject
                assertTrue(imported.toString(),imported["ok"]!!.jsonPrimitive.boolean)
                val track=me.rerere.rikkahub.data.orbis.music.MusicRuntime.get(f.context).store.track(imported["track_ids"]!!.jsonArray.single().jsonPrimitive.content)
                assertEquals("Synthetic plugin song",track.title);assertEquals("Synthetic author",track.artist)
                assertTrue(track.durationMs>0)
                withTimeout(15000){traffic.await()}
            } finally {server.close();traffic.cancelAndJoin()}
        }
    }

    @Test fun extensionRegistersMultipleToolsAndCanHandleEventsWithGrantedFullAccess()=runBlocking {
        Fixture().use {f ->
            val body=f.body("return 'main';",listOf("all")).copy(tools=listOf(
                PluginToolDefinition("put","保存状态","orbis.files.write('state.txt',args.text);return 'saved';",buildJsonObject {
                    put("type","object");put("properties",buildJsonObject {put("text",buildJsonObject {put("type","string")})});put("required",JsonArray(listOf(JsonPrimitive("text"))))
                }),PluginToolDefinition("get","读取状态","return orbis.files.read('state.txt');")),
                events=listOf(PluginEventHandler("custom.test","orbis.files.write('event.txt',args.text);return true;")))
            val e=f.install(body)
            val tools=personalPluginTools(f.host)
            assertEquals(4,tools.size)
            val put=tools.first {it.name.contains("_put_")};val get=tools.first {it.name.contains("_get_")}
            put.execute(buildJsonObject {put("text","由新工具保存")})
            assertTrue((get.execute(buildJsonObject {}).single() as UIMessagePart.Text).text.contains("由新工具保存"))
            val event=f.host.execute(e.id,e.active()!!.hash,buildJsonObject {put("text","合成事件")},entryPoint="event:custom.test")
            assertTrue(event.toString(),event["ok"]!!.jsonPrimitive.boolean)
            assertEquals("合成事件",File(f.host.repository.root,"data/${e.id}/event.txt").readText())
            f.host.setEnabled(e.id,e.revision,false)
            assertFalse(pluginBindingFile(f.context,f.assistant.id.toString(),e.id).exists())
        }
    }
    @Test fun binaryAndPrivateConnectionApisCrossRealSandboxWithoutExportingKeys()=runBlocking {
        Fixture().use {f ->
            val e=f.install(f.body("orbis.secrets.set('service_key','synthetic-only'); orbis.files.writeBase64('test.bin','AAEC/w=='); return {key:orbis.secrets.get('service_key'),file:orbis.files.stat('test.bin'),data:orbis.files.readBase64('test.bin')};",listOf("all")))
            val r=f.run(e);assertTrue(r.toString(),r["ok"]!!.jsonPrimitive.boolean)
            val value=r["result"]!!.jsonObject;assertEquals("synthetic-only",value["key"]!!.jsonPrimitive.content)
            assertEquals(4,value["file"]!!.jsonObject["bytes"]!!.jsonPrimitive.int)
            assertEquals("AAEC/w==",value["data"]!!.jsonObject["base64"]!!.jsonPrimitive.content)
            val secret=File(f.context.noBackupFilesDir,"personal-plugin-secrets/${f.assistant.id}/${e.id}/service_key.enc")
            assertTrue(secret.isFile);assertFalse(secret.readText().contains("synthetic-only"))
            assertFalse(encodePluginPackage(e.active()!!.body.copy(code="return true;")).contains("synthetic-only"))
        }
    }

    @Test fun packagedNotebookModulesAndProgressRunInIsolatedWorker()=runBlocking {
        Fixture().use { f ->
            val body=pluginJson.decodeFromString<PluginManifest>(PLUGIN_PAGE_EXAMPLE)
            val e=f.install(body.copy(code="orbis.progress('正在保存',50); "+body.code))
            val progress=mutableListOf<String>()
            val args=pluginPageArguments(body.parameters,mapOf("text" to "合成纸条"),body.page!!.actions.first())
            val result=f.host.execute(e.id,e.active()!!.hash,args,progress={ text,_ ->progress+=text })
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            assertTrue(result["result"]!!.jsonPrimitive.content.contains("合成纸条"))
            assertEquals(listOf("正在保存"),progress)
        }
    }
    @Test fun longerTaskUsesAuthorRuntimeWithoutExtraGrant()=runBlocking {
        Fixture().use {f ->
            val b=f.body("const end=Date.now()+5500; while(Date.now()<end){}; return 'done';",listOf("runtime.long")).copy(runtimeSeconds=10)
            val e=f.install(b)
            val result=f.run(e)
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            assertEquals("done",result["result"]!!.jsonPrimitive.content)
        }
        Fixture().use {f ->
            val e=f.install(f.body("return 1",listOf("runtime.long")).copy(runtimeSeconds=10),emptySet())
            val result=f.run(e)
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            assertEquals(1,result["result"]!!.jsonPrimitive.int)
        }
    }

    @Test fun newNativeCapabilitiesStillRequireOriginalAssistantModule()=runBlocking {
        Fixture().use {f ->
            val bound=f.bindConversation()
            val e=f.install(f.body("const failures=[]; for(const fn of [()=>orbis.speech.speak('合成'),()=>orbis.music.request({action:'search'}),()=>orbis.phone.request({action:'status'})]) {try {fn();failures.push('unexpected');} catch(e) {failures.push(e.message);}} return failures;",listOf("speech","music.read","phone.control")))
            val result=bound.execute(e.id,e.active()!!.hash,JsonObject(emptyMap()))
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            assertEquals(List(3) {"plugin_module_disabled"},result["result"]!!.jsonArray.map {it.jsonPrimitive.content})
            f.settings.settingsFlow.value=f.settings.settingsFlow.value.copy(assistants=listOf(f.assistant.copy(localTools=listOf(LocalToolOption.PersonalPlugins,LocalToolOption.PhoneControl))))
            val next=f.host.repository.propose(f.body("return orbis.phone.request({action:'status'});",listOf("phone.control")),e.id,e.revision)
            f.host.approve(next.id,next.revision,2,setOf("phone.control"))
            val enabled=f.host.repository.snapshot().entries.single()
            val status=bound.execute(enabled.id,enabled.active()!!.hash,JsonObject(emptyMap()))
            assertTrue(status.toString(),status["ok"]!!.jsonPrimitive.boolean)
            assertTrue(status["result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean)
            assertFalse(status["result"]!!.jsonObject["result"]!!.jsonObject["connected"]!!.jsonPrimitive.boolean)
        }
    }

    @Test fun realQuickJsNamedToolReturnsResultAndCountsAfterSuccess()=runBlocking {
        Fixture().use {f ->
            val e=f.install(f.body("console.log('ready'); return {answer: 6 * 7, node: typeof process, moduleLoader: typeof require, dom: typeof document};"))
            val tools=personalPluginTools(f.host)
            val named=tools.single {it.name=="orbis_plugin_probe"}
            val text=(named.execute(JsonObject(emptyMap())).single() as me.rerere.ai.ui.UIMessagePart.Text).text
            val result=pluginJson.parseToJsonElement(text).jsonObject
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            assertEquals(42,result["result"]!!.jsonObject["answer"]!!.jsonPrimitive.int)
            assertEquals("undefined",result["result"]!!.jsonObject["node"]!!.jsonPrimitive.content)
            assertEquals("function",result["result"]!!.jsonObject["moduleLoader"]!!.jsonPrimitive.content)
            assertEquals(1L,f.host.repository.snapshot().entries.single().totalUses)
            assertTrue(result["logs"]!!.jsonPrimitive.content.contains("ready"))
        }
    }
    @Test fun nativeSdkDeniesUncheckedPermissionAndRecordsNoDispatch()=runBlocking {
        Fixture().use { f ->
            val e=f.install(f.body("return orbis.notify.send('合成通知，不应发送');",listOf("notify")),emptySet())
            assertEquals("plugin_permission_denied",f.run(e)["error"]!!.jsonPrimitive.content)
            val call=f.host.repository.snapshot().entries.single().runs.single().calls.single()
            assertEquals("notify.send",call.method);assertEquals("not_started",call.outcome)
        }
    }
    @Test fun automaticCheckerReceivesDraftAndUsesApprovedCapabilities()=runBlocking {
        Fixture().use { f ->
            val body=f.body("if(args.event==='before_response') return {pass:args.text.length>3,feedback:'字数不足'}; return {};",listOf("response.check")).copy(beforeResponse=true)
            val e=f.install(body)
            val result=f.host.execute(e.id,e.active()!!.hash,buildJsonObject {put("event","before_response");put("text","短")},true)
            assertFalse(pluginCheckVerdict(result,"短").passed)
            assertEquals("plugin_response_check_failed",f.host.repository.snapshot().entries.single().runs.single().error)
        }
        Fixture().use { f ->
            val e=f.install(f.body("orbis.files.write('should-not-exist.txt','x'); return {pass:true};",listOf("response.check","filesystem.write")).copy(beforeResponse=true))
            val result=f.host.execute(e.id,e.active()!!.hash,buildJsonObject {put("event","before_response");put("text","正文")},true)
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            assertEquals("x",File(f.host.repository.root,"data/${e.id}/should-not-exist.txt").readText())
        }
    }
    @Test fun generationBuffersStreamingDraftUntilAutomaticPluginCheck()=runBlocking {
        Fixture().use {f ->
            f.bindConversation()
            f.install(f.body("return {pass:false,feedback:'合成检查：需要修改'};",listOf("response.check")).copy(beforeResponse=true))
            val response="data: {\"id\":\"synthetic\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"UNCHECKED_DRAFT\"}}]}\n\ndata: {\"id\":\"synthetic\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
            PluginLoopbackServer(listOf(response)).use {server ->
                val model=me.rerere.ai.provider.Model(modelId="synthetic")
                val provider=me.rerere.ai.provider.ProviderSetting.OpenAI(models=listOf(model),baseUrl=server.url+"/v1",apiKey="")
                val assistant=f.assistant.copy(streamOutput=true)
                val settings=f.settings.settingsFlow.value.copy(providers=listOf(provider),assistants=listOf(assistant),chatModelId=model.id)
                f.settings.settingsFlow.value=settings
                val client=okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).callTimeout(10,java.util.concurrent.TimeUnit.SECONDS).build()
                try {
                    val loop=me.rerere.rikkahub.data.ai.GenerationLoop(f.context,me.rerere.ai.provider.ProviderManager(client,f.context),Json)
                    val chunks=loop.generateText(settings,model,listOf(me.rerere.ai.ui.UIMessage.user("合成测试")),assistant=assistant,
                        conversationId=Uuid.random(),maxSteps=1).toList()
                    val texts=chunks.filterIsInstance<me.rerere.rikkahub.data.ai.GenerationChunk.Messages>()
                        .map {it.messages.last().toText()}.filter {it.contains("UNCHECKED_DRAFT")}
                    assertTrue(texts.toString(),texts.isNotEmpty())
                    assertTrue(texts.toString(),texts.all {it.contains("待修改草稿") && it.contains("需要修改")})
                    server.verify()
                } finally {client.dispatcher.cancelAll();client.connectionPool.evictAll()}
            }
        }
    }

    @Test fun realBackgroundJobRunsApprovedScriptWithoutModelAndRecordsCompletion()=runBlocking {
        Fixture().use {f ->
            val bound=f.bindConversation()
            // Production initializes WorkManager via RikkaHubApp/Koin. The isolated Application deliberately does not.
            if(runCatching {androidx.work.WorkManager.getInstance(f.context)}.isFailure)
                androidx.work.WorkManager.initialize(f.context,androidx.work.Configuration.Builder().build())
            val e=f.install(f.body("if(args.mode==='check') {orbis.files.write('background-result.txt','done');return {done:true};} return orbis.jobs.add({due_at_ms:Date.now()+1500,arguments:{mode:'check'}});",listOf("background.run","filesystem.write")))
            val result=bound.execute(e.id,e.active()!!.hash,JsonObject(emptyMap()))
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            assertTrue(result.toString(),result["result"]!!.jsonObject["scheduler_requested"]!!.jsonPrimitive.boolean)
            val jobId=result["result"]!!.jsonObject["job_id"]!!.jsonPrimitive.content
            withTimeout(30_000) {while(pluginJobs(f.context,f.assistant.id.toString()).list().first {it.id==jobId}.status!="completed") delay(100)}
            assertEquals("done",File(f.host.repository.root,"data/${e.id}/background-result.txt").readText())
            assertEquals(2L,f.host.repository.snapshot().entries.single().totalUses)
        }
    }
    @Test fun nativeMemoryAndScheduleUseBoundOwnerAndReturnRealReceipts()=runBlocking {
        Fixture().use {f ->
            val bound=f.bindConversation()
            val e=f.install(f.body("const s=orbis.schedule.list();const n=orbis.schedule.add({expected_revision:s.revision,entry:{kind:'date',date:'2030-01-01',title:'合成日程',all_day:true}});const d=orbis.schedule.delete({id:n.entry.id,expected_revision:n.revision});const m=orbis.memory.save('合成插件记忆');return {schedule:n,deleted:d,memory:m,found:orbis.memory.search('合成插件记忆')};",listOf("schedule.read","schedule.write","memory.read","memory.write")))
            val result=bound.execute(e.id,e.active()!!.hash,JsonObject(emptyMap()))
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            val value=result["result"]!!.jsonObject
            assertFalse(value["schedule"]!!.jsonObject["reminder_scheduled"]!!.jsonPrimitive.boolean)
            assertTrue(value["memory"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean)
            assertTrue(value["found"]!!.toString().contains("合成插件记忆"))
        }
    }

    @Test fun infiniteLoopIsKilledThenFreshWorkerStillWorks()=runBlocking {
        Fixture().use {f ->
            var e=f.install(f.body("while(true) {}"))
            val start=SystemClock.elapsedRealtime();val result=f.run(e)
            assertFalse(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            assertEquals("plugin_timeout",result["error"]!!.jsonPrimitive.content)
            assertTrue("deadline ${SystemClock.elapsedRealtime()-start}",SystemClock.elapsedRealtime()-start<9_500)
            assertEquals(0L,f.host.repository.snapshot().entries.single().totalUses)
            e=f.host.repository.propose(f.body("return 'alive';"),e.id,e.revision)
            f.host.approve(e.id,e.revision,2,emptySet());e=f.host.repository.snapshot().entries.single()
            assertEquals("alive",f.run(e)["result"]!!.jsonPrimitive.content)
        }
    }
    @Test fun undeclaredNetworkFailsBeforeAnyNetworkRequest()=runBlocking {
        Fixture().use {f ->
            val e=f.install(f.body("return orbis.network.request({url:'https://example.invalid/never'});"))
            val result=f.run(e)
            assertFalse(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            assertEquals("plugin_permission_denied",result["error"]!!.jsonPrimitive.content)
            assertEquals(0L,f.host.repository.snapshot().entries.single().totalUses)
        }
    }
    @Test fun declaredButUncheckedPermissionAlsoFails()=runBlocking {
        Fixture().use {f ->
            val e=f.install(f.body("return orbis.files.write('test.txt','value');",listOf("filesystem.write")),emptySet())
            assertEquals("plugin_permission_denied",f.run(e)["error"]!!.jsonPrimitive.content)
            assertFalse(File(f.host.repository.root,"data/${e.id}/test.txt").exists())
        }
    }
    @Test fun approvedFilesPersistButTraversalIsRefused()=runBlocking {
        Fixture().use {f ->
            val e=f.install(f.body("orbis.files.write('note.txt','hello'); return orbis.files.read('note.txt');",listOf("filesystem.read","filesystem.write")))
            assertEquals("hello",f.run(e)["result"]!!.jsonPrimitive.content)
            val next=f.host.repository.propose(f.body("return orbis.files.read('../plugins.json');",listOf("filesystem.read")),e.id,e.revision)
            f.host.approve(e.id,next.revision,2,setOf("filesystem.read"))
            val result=f.run(f.host.repository.snapshot().entries.single())
            assertEquals("plugin_file_name_invalid",result["error"]!!.jsonPrimitive.content)
        }
    }
    @Test fun outputLimitAndScriptErrorsLeaveHonestFailedRecords()=runBlocking {
        Fixture().use {f ->
            var e=f.install(f.body("return 'x'.repeat(160000);"))
            assertEquals("plugin_output_limit",f.run(e)["error"]!!.jsonPrimitive.content)
            e=f.host.repository.propose(f.body("throw new Error('synthetic failure');"),e.id,e.revision)
            f.host.approve(e.id,e.revision,2,emptySet());e=f.host.repository.snapshot().entries.single()
            assertEquals("plugin_script_error",f.run(e)["error"]!!.jsonPrimitive.content)
            assertEquals(0L,f.host.repository.snapshot().entries.single().totalUses)
        }
    }
    @Test fun disabledOwnerHasNoCatalogueAndFrozenToolCannotRun()=runBlocking {
        Fixture().use {f ->
            val e=f.install(f.body("return 1;"));val tool=personalPluginTools(f.host).single {it.name=="orbis_plugin_probe"}
            f.settings.settingsFlow.value=f.settings.settingsFlow.value.copy(assistants=listOf(f.assistant.copy(localTools=emptyList())))
            assertTrue(personalPluginTools(f.host).isEmpty());assertFalse(tool.isSelected())
            val text=(tool.execute(JsonObject(emptyMap())).single() as me.rerere.ai.ui.UIMessagePart.Text).text
            assertTrue(text,text.contains("plugin_disabled"));assertTrue(f.host.repository.snapshot().entries.single().runs.isEmpty())
        }
    }
    @Test fun audioF0ExampleCanAnalyzeSyntheticSamplesWithoutExternalCapability()=runBlocking {
        Fixture().use {f ->
            val code="""
                const rate=8000, n=800, samples=Array.from({length:n},(_,i)=>Math.sin(2*Math.PI*200*i/rate));
                let best=-Infinity, lag=0;
                for(let k=20;k<=100;k++) {let a=0,b=0,c=0;for(let i=0;i<n-k;i++){a+=samples[i]*samples[i+k];b+=samples[i]**2;c+=samples[i+k]**2;}
                  let corr=a/Math.sqrt(b*c);if(corr>best+1e-9){best=corr;lag=k;}}
                return {hz:rate/lag,confidence:best};
            """.trimIndent()
            val e=f.install(f.body(code).copy(name="audio_f0",title="音高小尺"))
            val result=f.run(e)
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            assertEquals(200.0,result["result"]!!.jsonObject["hz"]!!.jsonPrimitive.double,.1)
        }
    }
    @Test fun liveRevocationPreventsWriteAndDoesNotCountSuccess()=runBlocking {
        Fixture().use {f ->
            val e=f.install(f.body("const until=Date.now()+1200; while(Date.now()<until){}; return orbis.files.write('late.txt','blocked');",listOf("filesystem.write")))
            val pending=async {f.run(e)}
            withTimeout(3_000) {while(f.host.repository.snapshot().entries.single().runs.isEmpty()) delay(10)}
            f.host.setEnabled(e.id,e.revision,false)
            assertEquals("plugin_disabled",pending.await()["error"]!!.jsonPrimitive.content)
            assertFalse(File(f.host.repository.root,"data/${e.id}/late.txt").exists())
            assertEquals(0L,f.host.repository.snapshot().entries.single().totalUses)
        }
    }
    @Test fun cancellingBusyWorkerAllowsNextInvocationAndRecordsInterruption()=runBlocking {
        Fixture().use {f ->
            var e=f.install(f.body("while(true){}"))
            val pending=launch {f.run(e)}
            withTimeout(3_000) {while(f.host.repository.snapshot().entries.single().runs.isEmpty()) delay(10)}
            delay(300);pending.cancelAndJoin()
            assertEquals("cancelled",f.host.repository.snapshot().entries.single().runs.single().status)
            e=f.host.repository.propose(f.body("return 7;"),e.id,e.revision)
            f.host.approve(e.id,e.revision,2,emptySet())
            assertEquals(7,f.run(f.host.repository.snapshot().entries.single())["result"]!!.jsonPrimitive.int)
        }
    }
    @Test fun rootNativeBridgeUsesRealShellWithoutWorkspaceOrAiToolToggle()=runBlocking {
        Fixture().use { f ->
            assertFalse(LocalToolOption.Root in f.assistant.localTools)
            check(me.rerere.rikkahub.data.orbis.root.OrbisRoot.request(f.context,buildJsonObject {put("action","authorize")})["ok"]?.jsonPrimitive?.boolean==true)
            val e=f.install(f.body("return orbis.root.exec({command:'id -u'});",listOf("root")).copy(runtimeSeconds=30))
            val result=f.run(e)
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            val native=result["result"]!!.jsonObject
            assertEquals(native.toString(),0,native["uid"]!!.jsonPrimitive.int)
            assertEquals("0",native["stdout"]!!.jsonPrimitive.content.trim())
        }
    }
    @Test fun undeclaredRootCannotExecute()=runBlocking {
        Fixture().use { f ->
            val e=f.install(f.body("return orbis.root.exec({command:'id -u'});"))
            val result=f.run(e)
            assertFalse(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
        }
    }

    @Test fun shizukuNativeBridgeUsesRealShellWithoutWorkspaceOrAiToolToggle()=runBlocking {
        Fixture().use { f ->
            assertFalse(LocalToolOption.Shizuku in f.assistant.localTools)
            withTimeout(15000) { while(me.rerere.rikkahub.data.orbis.shizuku.OrbisShizuku.status(f.context)["ready"]?.jsonPrimitive?.boolean!=true) delay(100) }
            val e=f.install(f.body("return orbis.shizuku.exec({command:'id -u'});",listOf("shizuku")).copy(runtimeSeconds=30))
            val result=f.run(e)
            assertTrue(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
            val native=result["result"]!!.jsonObject
            assertEquals(native.toString(),2000,native["uid"]!!.jsonPrimitive.int)
            assertEquals("2000",native["stdout"]!!.jsonPrimitive.content.trim())
        }
    }
    @Test fun undeclaredShizukuCannotExecute()=runBlocking {
        Fixture().use { f ->
            val e=f.install(f.body("return orbis.shizuku.exec({command:'id -u'});"))
            val result=f.run(e)
            assertFalse(result.toString(),result["ok"]!!.jsonPrimitive.boolean)
        }
    }

}
