package me.rerere.rikkahub.ui.pages.orbis.plugins

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.plugins.*

/** Human input is submitted only by a button; displaying/importing a plugin never executes it. */
@Composable internal fun PluginWorkbench(host: PluginHost, entry: PluginEntry, close: () -> Unit) {
    val version=entry.active() ?: return
    val body=version.body
    val page=body.page ?: PluginPage()
    val properties=body.parameters["properties"] as? JsonObject ?: JsonObject(emptyMap())
    val fields=page.fields.ifEmpty { properties.keys.toList() }
    var values by remember(entry.id,version.hash) { mutableStateOf(fields.mapNotNull { key ->
        val field=properties[key] as? JsonObject ?: JsonObject(emptyMap())
        val value=field["default"] ?: if(pluginSchemaType(field)=="boolean") JsonPrimitive(false) else return@mapNotNull null
        key to if(value is JsonPrimitive) value.content else value.toString()
    }.toMap()) }
    var job by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf("") }
    var percent by remember { mutableStateOf<Int?>(null) }
    var result by remember { mutableStateOf("") }
    var raw by remember { mutableStateOf(false) }
    var artifacts by remember {mutableStateOf<List<String>>(emptyList())}
    var selectedField by remember {mutableStateOf<String?>(null)}
    var exporting by remember {mutableStateOf<String?>(null)}
    val context=LocalContext.current
    val files=remember(entry.id) {PluginFiles(File(host.repository.root,"data/${entry.id}"))}
    val scope=rememberCoroutineScope()
    val importer=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {uri ->
        val field=selectedField;selectedField=null
        if(uri!=null && field!=null) scope.launch {
            try {
                val name=withContext(Dispatchers.IO) {
                    val original=context.contentResolver.query(uri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)?.use {c ->if(c.moveToFirst()) c.getString(0) else null}.orEmpty()
                    val extension=original.substringAfterLast('.',"").lowercase().takeIf {it.matches(Regex("[a-z0-9]{1,10}"))}
                    val name="input-${java.util.UUID.randomUUID()}"+(extension?.let {".$it"} ?: "")
                    context.contentResolver.openInputStream(uri)!!.use {files.writeStream(name,it) {
                        check(host.runnable(entry.id,version.hash) && host.hasPermission(entry.id,version.hash,"filesystem.write")) {"plugin_permission_denied"}
                    }}
                    name
                }
                values=values+(field to name);status="文件已选入此插件"
            } catch(e: CancellationException) {throw e}
            catch(e: Exception) {status=pluginErrorText(pluginError(e))}
        }
    }
    val exporter=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) {uri ->
        val name=exporting;exporting=null
        if(uri!=null && name!=null) scope.launch {
            try {withContext(Dispatchers.IO) {files.binary(name).inputStream().use {input ->context.contentResolver.openOutputStream(uri)!!.use {out ->input.copyTo(out)}}};status="文件已保存"}
            catch(e: CancellationException) {throw e}
            catch(_:Exception) {status="文件保存失败"}
        }
    }
    fun leave() { job?.cancel(); close() }
    Dialog(onDismissRequest=::leave,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.fillMaxWidth().fillMaxHeight(.9f),shape=MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(20.dp)) {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    Text(page.title.ifBlank { body.title },style=MaterialTheme.typography.titleLarge,modifier=Modifier.weight(1f))
                    TextButton(onClick=::leave) {Text("关闭")}
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    if(page.description.isNotBlank()) Text(page.description)
                    fields.forEach { key ->
                        val field=properties[key] as? JsonObject ?: JsonObject(emptyMap())
                        val label=field["title"]?.jsonPrimitive?.content ?: key
                        val type=pluginSchemaType(field) ?: "string"
                        val value=values[key].orEmpty()
                        val choices=field["enum"] as? JsonArray
                        val format=field["format"]?.jsonPrimitive?.content
                        when {
                            choices!=null -> {
                                Text(label)
                                choices.forEach { choice ->
                                    val candidate=if(choice is JsonPrimitive) choice.content else choice.toString()
                                    Row {
                                        RadioButton(value==candidate,{values=values+(key to candidate)},enabled=job==null)
                                        TextButton(onClick={values=values+(key to candidate)},enabled=job==null) {Text(candidate)}
                                    }
                                }
                            }
                            type=="boolean" -> Row {
                                Checkbox(value=="true",{values=values+(key to it.toString())},enabled=job==null); Text(label)
                            }
                            format=="file" -> Column {
                                Text(label);if(value.isNotBlank()) Text(value)
                                TextButton(onClick={selectedField=key;importer.launch(arrayOf("*/*"))},enabled=job==null) {Text("选择文件")}
                            }
                            else -> OutlinedTextField(value,{values=values+(key to it)},label={Text(label)},enabled=job==null,
                                visualTransformation=if(format=="password") PasswordVisualTransformation() else VisualTransformation.None,
                                supportingText={field["description"]?.jsonPrimitive?.content?.let {Text(it)}},
                                modifier=Modifier.fillMaxWidth().testTag("plugin-input-$key"),minLines=if(type=="string") 2 else 1,maxLines=8)
                        }
                    }
                    page.actions.forEach { action ->
                        FilledTonalButton(onClick={
                            job=scope.launch {
                                status="正在运行"; result=""; percent=null;artifacts=emptyList()
                                try {
                                    val args=pluginPageArguments(body.parameters,values,action)
                                    val response=host.execute(entry.id,version.hash,args,humanInitiated=true,progress={text,value ->
                                        scope.launch {status=text;percent=value}
                                    })
                                    result=if(response["ok"]?.jsonPrimitive?.booleanOrNull==true) {
                                        val value=response["result"] ?: JsonNull
                                        artifacts=pluginResultFiles(value).filter {runCatching {files.binary(it)}.isSuccess}
                                        if(value is JsonPrimitive && value.isString) value.content else Json {prettyPrint=true}.encodeToString(JsonElement.serializer(),value)
                                    } else {
                                        val msg=response["message"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                            ?: pluginErrorText(response["error"]?.jsonPrimitive?.content ?: "plugin_execution_failed")
                                        val step=response["failed_step_label"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                        if(step!=null) "$step：$msg" else msg
                                    }
                                    status=if(response["ok"]?.jsonPrimitive?.booleanOrNull==true) "已完成" else "未完成"
                                } catch(e: CancellationException) {status="已停止";throw e}
                                catch(e: Exception) {result=pluginErrorText(pluginError(e));status="未完成"}
                                finally {job=null}
                            }
                        },enabled=job==null && host.runnable(entry.id,version.hash),modifier=Modifier.fillMaxWidth().testTag("plugin-action-${action.id}")) {Text(action.label)}
                    }
                    if(job!=null) {
                        if(percent==null) LinearProgressIndicator(Modifier.fillMaxWidth())
                        else LinearProgressIndicator(progress={percent!!/100f},modifier=Modifier.fillMaxWidth())
                        TextButton(onClick={job?.cancel()},modifier=Modifier.testTag("plugin-cancel")) {Text("停止这次运行")}
                    }
                    if(status.isNotBlank()) Text(status,modifier=Modifier.testTag("plugin-progress"))
                    if(result.isNotBlank()) SelectionContainer {Text(result,modifier=Modifier.testTag("plugin-result"))}
                    artifacts.forEach { name ->
                        OutlinedCard(Modifier.fillMaxWidth().testTag("plugin-file-$name")) {
                            Column(Modifier.padding(12.dp)) {
                                Text(name)
                                Row {
                                    TextButton(onClick={try {pluginOpenFile(context,files.binary(name))} catch(_:Exception) {status="没有可打开此文件的应用，可先保存文件"}}) {Text("打开 / 播放")}
                                    TextButton(onClick={exporting=name;exporter.launch(name)}) {Text("保存到…")}
                                }
                            }
                        }
                    }
                    TextButton(onClick={raw=!raw}) {Text(if(raw) "收起参数" else "编辑完整参数")}
                    if(raw) {
                        var json by remember(values) {mutableStateOf(JsonObject(values.mapValues { JsonPrimitive(it.value) }).toString())}
                        OutlinedTextField(json,{json=it},label={Text("字段值（对象和数组填写 JSON）")},modifier=Modifier.fillMaxWidth())
                        TextButton(onClick={try { values=pluginJson.parseToJsonElement(json).jsonObject.mapValues { (_,v) -> if(v is JsonPrimitive) v.content else v.toString() } } catch(_:Exception) {status="参数格式有误"}},enabled=job==null) {Text("应用参数")}
                    }
                }
            }
        }
    }
}
