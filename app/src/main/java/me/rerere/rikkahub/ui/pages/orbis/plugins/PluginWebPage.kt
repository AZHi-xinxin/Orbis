package me.rerere.rikkahub.ui.pages.orbis.plugins

import android.annotation.SuppressLint
import android.webkit.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.plugins.*
import java.io.ByteArrayInputStream
import java.io.File

private const val PLUGIN_WEB_ORIGIN="https://plugin.orbis.invalid"
/** Local HTML owns its layout; host calls keep the same identity/grants as chat tools. */
@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable internal fun PluginWebPage(host: PluginHost, entry: PluginEntry, close: ()->Unit) {
    val version=entry.active() ?: return
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var web by remember {mutableStateOf<WebView?>(null)}
    var status by remember {mutableStateOf("")}
    var pickRequest by remember {mutableStateOf<String?>(null)}
    var saveRequest by remember {mutableStateOf<Pair<String,String>?>(null)}
    val files=remember(entry.id) {PluginFiles(File(host.repository.root,"data/${entry.id}"))}
    fun reply(id:String, response:JsonObject) {
        val target=web ?: return
        target.post {if(web===target) target.evaluateJavascript("window.__orbisResult(${JsonPrimitive(id)},$response);",null)}
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {uri ->
        val id=pickRequest;pickRequest=null
        if(id!=null) scope.launch(Dispatchers.Main.immediate) {
            val result=try {
                if(uri==null) JsonNull else withContext(Dispatchers.IO) {
                    val original=context.contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)?.use {if(it.moveToFirst()) it.getString(0) else null}.orEmpty()
                    val ext=original.substringAfterLast('.',"").lowercase().takeIf {it.matches(Regex("[a-z0-9]{1,10}"))}
                    val name="input-${java.util.UUID.randomUUID()}"+(ext?.let {".$it"} ?: "")
                    context.contentResolver.openInputStream(uri)!!.use {input ->pluginFileInfo(files.writeStream(name,input) {
                        check(host.runnable(entry.id,version.hash) && host.hasPermission(entry.id,version.hash,"filesystem.write")) {"plugin_permission_denied"}
                    })}
                }
            } catch(e:CancellationException) {throw e}
            catch(e:Exception) {reply(id,buildJsonObject {put("ok",false);put("error",pluginError(e))});return@launch}
            reply(id,buildJsonObject {put("ok",true);put("result",result)})
        }
    }
    val saver=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {uri ->
        val pending=saveRequest;saveRequest=null
        if(pending!=null) scope.launch(Dispatchers.Main.immediate) {
            try {
                if(uri!=null) withContext(Dispatchers.IO) {files.binary(pending.second).inputStream().use {input ->context.contentResolver.openOutputStream(uri)!!.use {input.copyTo(it)}}}
                reply(pending.first,buildJsonObject {put("ok",true);put("result",uri!=null)})
            } catch(e:CancellationException) {throw e}
            catch(e:Exception) {reply(pending.first,buildJsonObject {put("ok",false);put("error",pluginError(e))})}
        }
    }
    DisposableEffect(entry.id,version.hash) {onDispose {web?.stopLoading();web?.removeJavascriptInterface("OrbisBridge");web?.destroy();web=null}}
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.fillMaxWidth().fillMaxHeight(.94f),shape=MaterialTheme.shapes.extraLarge) {
            Column {
                Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),horizontalArrangement=Arrangement.SpaceBetween) {
                    Text(version.body.title,Modifier.weight(1f).padding(vertical=16.dp))
                    TextButton(onClick=close) {Text("关闭")}
                }
                if(status.isNotBlank()) Text(status,Modifier.padding(horizontal=16.dp),style=MaterialTheme.typography.bodySmall)
                AndroidView(modifier=Modifier.weight(1f).fillMaxWidth(),factory={
                    WebView(context).apply {
                        web=this
                        settings.javaScriptEnabled=true
                        settings.domStorageEnabled=false
                        settings.allowFileAccess=false;settings.allowContentAccess=false
                        settings.blockNetworkLoads=true
                        settings.mediaPlaybackRequiresUserGesture=true
                        val boot="""<script>
                            (()=>{let seq=0;const pending=new Map();
                            window.__orbisResult=(id,r)=>{const p=pending.get(id);if(!p)return;pending.delete(id);r.ok?p.resolve(r.result):p.reject(new Error(r.error||'plugin_failed'));};
                            const invoke=(entry,args={})=>new Promise((resolve,reject)=>{const id=String(++seq);pending.set(id,{resolve,reject});OrbisBridge.post(JSON.stringify({id,entry,arguments:args}));});
                            const request=(method,params={})=>invoke('@host',{method,params});
                            window.orbis=Object.freeze({run:args=>invoke(null,args),call:(name,args)=>invoke(name,args),request,
                              tools:{list:p=>request('tools.list',p),call:(name,args={})=>request('tools.call',{name,arguments:args})},
                              network:{request:p=>request('network.request',p),download:p=>request('network.download',p),upload:p=>request('network.upload',p)},
                              files:{list:()=>request('files.list'),read:name=>request('files.read',{name}),write:(name,text)=>request('files.write',{name,text}),url:name=>'/files/'+encodeURIComponent(name),pick:()=>invoke('@pick'),save:name=>invoke('@save',{name})},
                              secrets:{get:name=>request('secrets.get',{name}),set:(name,value)=>request('secrets.set',{name,value}),remove:name=>request('secrets.remove',{name})},
                              media:{open:name=>request('media.open',{name})},music:{request:p=>request('music.request',p),import:p=>request('music.import',p)}});
                            })();</script>""".trimIndent()
                        val document=(boot+version.body.pageHtml).toByteArray(Charsets.UTF_8)
                        webViewClient=object:WebViewClient() {
                            override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest)=
                                request.url.scheme!="https" || request.url.host!="plugin.orbis.invalid"
                            override fun shouldInterceptRequest(view:WebView,request:WebResourceRequest):WebResourceResponse? {
                                if(request.url.scheme=="data" && !request.isForMainFrame) return null
                                return try {
                                    check(host.runnable(entry.id,version.hash))
                                    check(request.method=="GET" && request.url.scheme=="https" && request.url.host=="plugin.orbis.invalid")
                                    if(request.url.path=="/") return WebResourceResponse("text/html","UTF-8",ByteArrayInputStream(document))
                                    check(host.hasPermission(entry.id,version.hash,"filesystem.read") && request.url.path?.startsWith("/files/")==true)
                                    val file=files.binary(request.url.path!!.removePrefix("/files/"))
                                    WebResourceResponse(pluginFileInfo(file)["mime"]!!.jsonPrimitive.content,null,file.inputStream())
                                } catch(_:Exception) {WebResourceResponse("text/plain","UTF-8",404,"Not found",emptyMap(),ByteArrayInputStream(byteArrayOf()))}
                            }
                        }
                        val bridge=object {
                            @JavascriptInterface fun post(message:String) {
                                if(message.toByteArray().size>96*1024) return
                                scope.launch(Dispatchers.Main.immediate) {
                                    var requestId: String?=null
                                    val response=try {
                                        val p=pluginJson.parseToJsonElement(message).jsonObject
                                        requestId=p["id"]!!.jsonPrimitive.content
                                        val args=p["arguments"] as? JsonObject ?: JsonObject(emptyMap())
                                        if(p["entry"]?.jsonPrimitive?.content=="@pick") {
                                            check(pickRequest==null && host.runnable(entry.id,version.hash) && host.hasPermission(entry.id,version.hash,"filesystem.write")) {"plugin_permission_denied"}
                                            pickRequest=requestId;picker.launch(arrayOf("*/*"));return@launch
                                        }
                                        if(p["entry"]?.jsonPrimitive?.content=="@save") {
                                            check(saveRequest==null && host.runnable(entry.id,version.hash) && host.hasPermission(entry.id,version.hash,"filesystem.read")) {"plugin_permission_denied"}
                                            val name=args["name"]!!.jsonPrimitive.content;files.binary(name)
                                            saveRequest=requestId!! to name;saver.launch(name);return@launch
                                        }
                                        host.execute(entry.id,version.hash,args,humanInitiated=true,entryPoint=p["entry"]?.jsonPrimitive?.contentOrNull,
                                            progress={text,_->scope.launch(Dispatchers.Main.immediate) {status=text}})
                                    } catch(e:CancellationException) {throw e}
                                    catch(e:Exception) {buildJsonObject {put("ok",false);put("error",pluginError(e))}}
                                    val id=requestId ?: return@launch
                                    if(web===this@apply) reply(id,response)
                                }
                            }
                        }
                        addJavascriptInterface(bridge,"OrbisBridge")
                        loadUrl(PLUGIN_WEB_ORIGIN+"/")
                    }
                })
            }
        }
    }
}
