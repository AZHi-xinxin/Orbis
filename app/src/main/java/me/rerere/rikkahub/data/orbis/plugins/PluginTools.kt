package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart

internal const val PERSONAL_PLUGIN_GUIDE = """个人插件是当前助手可安装的外置功能包：支持自定义工具、HTML界面、事件处理和后台逻辑。action=guide读取编写契约与示例（含日程/闹钟/通知/本机记忆/哨兵/状态/后台任务/交稿检查）；list列出插件及真实统计；read(id,include_code可选)读取详情、版本和记录；propose(manifest,id,expected_revision)创建/修改待确认版本。新建可省略id且expected_revision=0；更新先read，同时提交顶层id与expected_revision=revision，保留name；插件ID和版本由宿主生成。manifest的title/summary/introduction由你写给人类；icon与palette控制卡片外观。人类在工具与娱乐→插件区批准版本与权限后才可运行。已启用版本注册成orbis_plugin_<name>工具，命名工具可声明humanOnly=true，仅允许人类从插件页面执行；新增工具下轮出现；也可run(id,hash,arguments)调用已批准的确切版本。脚本是同步JavaScript函数体，入口args、orbis，return返回JSON结果；自定义HTML页面有DOM和异步桥，events可在宿主后台服务中持续接收事件。默认5秒，runtimeSeconds可设1–3600秒；内存24MiB、返回值128KiB，日志超长仅截断显示。文件仅限此插件目录；普通network限定声明的网站，all授权允许任意HTTP/HTTPS网络（包括自己的局域网服务）；终端使用所属助手已准备好的工作区。统计由宿主记账。新版本经人类确认后使用；详情可停用、删除或回退。社区插件可从统一市场获取；若orbis_market_creations工具已获准，先看目录和权限再下载。市场下载准备待导入包，后续在市场导入、插件区批准和启用；分享在市场确认后提交审核。"""

internal fun pluginSummary(entry: PluginEntry, host: PluginHost): JsonObject = buildJsonObject {
    val body=entry.latest().body
    put("id",entry.id); put("revision",entry.revision); put("name",body.name); put("title",body.title); put("summary",body.summary)
    put("icon",body.icon); put("palette",body.palette)
    put("latest_version",entry.latest().number); put("active_version",entry.activeVersion?.let(::JsonPrimitive) ?: JsonNull)
    put("active_hash",entry.active()?.hash?.let(::JsonPrimitive) ?: JsonNull)
    put("enabled",entry.enabled); put("approved",host.approved(entry)); put("total_uses",entry.totalUses)
    put("uses_last_30_days",entry.recentUses(System.currentTimeMillis())); put("updated_at",entry.updatedAt)
    put("pending_review",entry.latest().number!=entry.activeVersion)
}

internal suspend fun personalPluginTools(host: PluginHost, address: HostUserAddress = HostUserAddress()): List<Tool> = withContext(Dispatchers.IO) {
    if(!host.enabled()) return@withContext emptyList()
    // Keep management available if a stored file is damaged so the model gets an honest error.
    val entries=runCatching { host.repository.snapshot().entries }.getOrDefault(emptyList())
    listOf(Tool(name="orbis_personal_plugins",description=PERSONAL_PLUGIN_GUIDE,
        parameters={ InputSchema.Obj(buildJsonObject {
            put("action",buildJsonObject { put("type","string"); put("enum",JsonArray(listOf("guide","list","read","propose","run").map(::JsonPrimitive))) })
            put("id",buildJsonObject { put("type","string"); put("description","更新已有插件时必填 read 返回的 id，放在工具参数顶层；新建时省略。") })
            put("expected_revision",buildJsonObject { put("type","integer"); put("minimum",0); put("description","新建为0；更新为刚 read 得到的 revision，并同时传入 id。") })
            put("hash",buildJsonObject { put("type","string") })
            put("include_code",buildJsonObject { put("type","boolean") })
            put("version",buildJsonObject { put("type","integer"); put("description","read可指定单个版本，缺省最新。") })
            put("manifest",buildJsonObject { put("type","object"); put("description","完整插件定义，先调用guide读取字段和宿主API。") })
            put("arguments",buildJsonObject { put("type","object") })
        },required=listOf("action")) },isSelected=host::enabled,execute={ args -> pluginToolResult {
            check(host.enabled()) { "plugin_disabled" }
            val p=args.jsonObject
            fun id()=p["id"]?.jsonPrimitive?.content ?: error("plugin_id_required")
            when(p["action"]?.jsonPrimitive?.content) {
                "guide" -> buildJsonObject { put("guide",address.template(PLUGIN_EXTENSION_GUIDE)+"\n\n"+address.template(PLUGIN_API_GUIDE)); put("example",PLUGIN_EXAMPLE); put("page_example",PLUGIN_PAGE_EXAMPLE); put("extension_example",PLUGIN_EXTENSION_EXAMPLE) }
                "list" -> buildJsonObject { put("plugins",JsonArray(host.repository.snapshot().entries.map { pluginSummary(it,host) })) }
                "read" -> {
                    val entry=host.repository.snapshot().entries.firstOrNull { it.id==id() } ?: error("plugin_not_found")
                    val version=p["version"]?.jsonPrimitive?.intOrNull?.let { n -> entry.versions.firstOrNull { it.number==n } ?: error("plugin_version_missing") } ?: entry.latest()
                    val details=buildJsonObject {
                        put("runtime_seconds",version.body.runtimeSeconds); put("has_page",version.body.page!=null || version.body.pageHtml!=null); put("tools",JsonArray(version.body.tools.map {JsonPrimitive(it.name)})); put("events",JsonArray(version.body.events.map {JsonPrimitive(it.event)}))
                        put("introduction",version.body.introduction)
                        put("permissions",pluginJson.encodeToJsonElement(version.body.permissions))
                        put("network_hosts",pluginJson.encodeToJsonElement(version.body.networkHosts))
                        put("versions",JsonArray(entry.versions.map { buildJsonObject {put("number",it.number);put("hash",it.hash);put("created_at",it.createdAt)} }))
                        put("recent_runs",pluginJson.encodeToJsonElement(entry.runs.takeLast(20)))
                        if(p["include_code"]?.jsonPrimitive?.booleanOrNull==true) put("manifest",pluginJson.encodeToJsonElement(version.body))
                    }
                    JsonObject(pluginSummary(entry,host)+details)
                }
                "propose" -> {
                    val entry=proposePluginFromToolArgs(host.repository,p)
                    val body=entry.latest().body
                    JsonObject(pluginSummary(entry,host)+mapOf("status" to JsonPrimitive("awaiting_human_review"),
                        "open_in" to JsonPrimitive("工具与娱乐 → 插件区 → ${body.title} → 查看新版本")))
                }
                "run" -> host.execute(id(),p["hash"]?.jsonPrimitive?.content ?: error("plugin_hash_required"),
                    p["arguments"] ?: JsonObject(emptyMap()))
                else -> error("plugin_action_invalid")
            }
        } })) + entries.filter { it.enabled && host.approved(it) }.map { entry ->
        val version=entry.active()!!
        Tool(name="orbis_plugin_${version.body.name}",description="${version.body.title}：${version.body.summary}\n个人插件，第${version.number}版。",
            parameters={ InputSchema.Obj(version.body.parameters["properties"] as? JsonObject ?: JsonObject(emptyMap()),
                (version.body.parameters["required"] as? JsonArray)?.map { it.jsonPrimitive.content }) },
            isSelected={ host.runnable(entry.id,version.hash) },execute={ args -> pluginToolResult { host.execute(entry.id,version.hash,args) } })
    } + entries.filter {it.enabled && host.approved(it)}.flatMap { entry ->
        val version=entry.active()!!
        version.body.tools.filterNot { it.humanOnly }.map { definition ->
            Tool(name=pluginToolName(entry,definition),description="${version.body.title} · ${definition.description}",
                parameters={InputSchema.Obj(definition.parameters["properties"] as? JsonObject ?: JsonObject(emptyMap()),
                    (definition.parameters["required"] as? JsonArray)?.map {it.jsonPrimitive.content})},
                isSelected={host.runnable(entry.id,version.hash)},execute={args ->pluginToolResult {
                    host.execute(entry.id,version.hash,args,entryPoint=definition.name)
                }})
        }
    }
}

internal fun proposePluginFromToolArgs(repository: PluginRepository, params: JsonObject): PluginEntry {
    val raw = params["manifest"] ?: error("plugin_manifest_required")
    val rawBytes = raw.toString().toByteArray(Charsets.UTF_8).size
    if (rawBytes > PLUGIN_PACKAGE_BYTES) {
        throw PluginSizeLimitException(
            code = "plugin_package_size",
            field = "manifest",
            actualBytes = rawBytes,
            limitBytes = PLUGIN_PACKAGE_BYTES,
        )
    }
    val body = decodeProposedManifest(raw)
    return repository.propose(
        body,
        params["id"]?.jsonPrimitive?.contentOrNull,
        params["expected_revision"]?.jsonPrimitive?.intOrNull ?: error("plugin_revision_required"),
    )
}

internal fun pluginToolFailureReceipt(failure: Exception): JsonObject {
    val code = pluginError(failure)
    return sanitizePluginToolOutputForChat(buildJsonObject {
        put("ok", false)
        put("error", code)
        put("message", pluginErrorText(failure))
    })
}

private suspend fun pluginToolResult(block: suspend () -> JsonObject): List<UIMessagePart> = withContext(Dispatchers.IO) {
    val result=try { block() } catch(cancelled: CancellationException) { throw cancelled }
    catch(failure: Exception) { pluginToolFailureReceipt(failure) }
    listOf(UIMessagePart.Text(sanitizePluginToolOutputForChat(result).toString()))
}

internal const val PLUGIN_API_GUIDE = """插件现在有独立原生页面：人类在详情点击“打开插件”，按parameters生成输入框/开关/选项，按page.actions生成按钮。fields指定显示哪些参数（不填显示全部）；按钮arguments会覆盖表单同名参数，适合mode=save/read等多操作。原生表单点击运行；自定义HTML页面打开时会执行作者的页面脚本。结果在页面显示，orbis.progress(text,percent可选0..100)更新进度，人类随时取消。关闭页面会取消页面任务；后台定时请用jobs。
模块：manifest.modules可放多个同步CommonJS模块、合计96KiB；require('name')只加载包内模块，可用module.exports/exports，同一运行缓存。主code仍为函数体，return返回值，主code最多96KiB。
长任务：runtimeSeconds默认5，作者可设1–3600秒。回复检查也沿用作者时限。网络和终端受同一总时限；取消后停止后续操作。
分享文件 .orbis-plugin.json 顶层字段为 format（字符串 "orbis-plugin"）、version（整数 1）、manifest（对象）。propose 的 manifest 直接填写该对象。
manifest 必填字段为 name、title、summary、introduction、code。可选字段为 parameters、icon、palette、permissions、networkHosts、beforeResponse、runtimeSeconds、page、modules、tools、events、pageHtml。
插件区“导入插件文件”读取整包（含format/version外壳），UTF-8最多384KiB（393216字节）。propose 的 manifest JSON 也最多384KiB。其中manifest.pageHtml按UTF-8最多256KiB（262144字节）。文件导入新建待确认版本。同名返回 plugin_name_exists，改 manifest.name 可另存。更新请先 read，再用原 id、原 name 和 expected_revision=revision 调用 propose。详情“导出分享文件”使用系统文件保存器。
权限逐插件逐版本选择；功能总开关、助手对具体工具的边界和系统授权继续生效。旧插件定义缺少新字段保持旧哈希和已批权限。
orbis.speech.speak(text)需speech和当前助手已开启tts，最多12000字，投递给Orbis前台播放器；accepted表示已投递给播放器。
orbis.music.request({action,...})：guide/state/search/lyrics/playlists/playlist_read需music.read；play/resume/pause/stop/next/previous/seek/mode/queue/playlist_create/update/delete/category_create需music.control。还需当前助手开启orbis_music。参数与orbis_music相同，先state取expected_revision再控制；歌单归当前助手。
orbis.root.status()/authorize()/exec({command,timeout_ms})/launch({package})：需root或all授权及手机已有Root，由Root管理器授权Orbis；status不弹授权，其他动作可申请Root。以UID0执行，HTML用orbis.request。
orbis.shizuku.status()/exec({command,timeout_ms})/launch({package})：需shizuku或all授权及已启动/授权的Shizuku，使用Android Shell；默认等60秒，可设timeout_ms=0不限时但仍受插件runtimeSeconds约束。调用orbis.shizuku.*；HTML用orbis.request。
orbis.phone.request({action,...})需phone.control及助手开启手机操作、原应用允许列表和系统无障碍。status查询；launch({action:'launch',package})；read返回page.token/元素；click/input/scroll_forward/scroll_backward/back需最新token，动作后read核验。参数同orbis_phone，插件使用独立页面票据。
orbis.browser.open(url)需browser.open，交给系统浏览器打开公开HTTPS页面；accepted表示已交给系统浏览器。

manifest: {name:英文稳定ID(小写字母开头，字母数字下划线，最多40),title:名称,summary:简介,introduction:给人类的介绍,code:同步JS函数体<=96KiB,parameters:JSON Schema,icon:moon|book|letter|leaf|star|music|sparkles,palette:lavender|blue|rose|mint|gold,permissions:[],networkHosts:[],beforeResponse?:false,runtimeSeconds?:5,modules?:{模块名:JS模块源码},page?:{title,description,fields:[参数名],actions:[{id,label,arguments:{固定入参}}]},pageHtml?:自定义HTML页面(UTF-8<=256KiB/262144字节)}；传入propose的manifest JSON与导出的.orbis-plugin.json整包按UTF-8均最多384KiB（393216字节）。
parameters根为object，支持type/properties/required/items/enum/additionalProperties(boolean)/minimum/maximum/minLength/maxLength/minItems/maxItems/description/title/default/format(password或file)。
code以args读入参数，return JSON可序列化的值。console日志只保留短预览，截断时返回logs_truncated=true。后台脚本用events定时处理或jobs接续任务；HTML页面的orbis桥返回Promise，可使用await。
orbis.files.read(name)返回文字或null；list()返回文件名；write(name,text)原子保存UTF-8文字，单个文字文件2MiB；二进制文件512MiB、每插件合计2GiB/300文件；write/append每次建议不超过64KiB，大文件分段追加；大文件用readPage(name,offset=0,limit=16000)按字符分页，返回text/total_chars/next_offset；append(name,text)追加、remove(name)仅删自己的一个文件，文件名仅英文数字点下划线短横线。需声明并批准filesystem.read或filesystem.write。
orbis.network.request({url,method:'GET'|'POST'|'PUT'|'PATCH'|'DELETE'|'HEAD',body?:字符串,headers?:{请求头:值}})返回{status,body}；需network权限和networkHosts明确列出小写域名，只支持公开HTTPS443；all允许自己的局域网服务。响应最多64KiB，请求正文最多64KiB；可提供Authorization/Content-Type等请求头；可传作者自己的Cookie。凭据由用户在运行时输入或从本机数据取得。
orbis.clipboard.read()、write(text)需要clipboard.read/clipboard.write；只读写文字，Android后台限制仍适用。
orbis.shell.run(command)需shell权限，以及人类已给当前助手工作区终端的现有许可。工作区变化需重新批准。终端可以访问工作区文件与网络。插件默认不开放终端。

orbis.schedule.list({date?:YYYY-MM-DD,kind?:date|weekly,limit?:1..20,offset?:0,expected_revision?:整数})、read(id)、add({expected_revision,entry})、update({id,expected_revision,entry})、delete({id,expected_revision})，需schedule.read/write。先list获取revision；entry为{kind:"date",date:"2026-11-05",title:"事项",notes:"",all_day:true}，也支持start_time/end_time(HH:mm)、location、important；weekly用weekdays(1..7)、valid_from/valid_until。与日程页面共用数据，提醒另用wake/alarm。冲突后刷新revision。
orbis.alarm.set({hour,minute,message?})、cancel({hour,minute})、list({limit?:1..50,include_history?:true})需alarm；影响Orbis的一次性闹钟，同一时刻会替换原闹钟。日程和闹钟是保存到本机的独立事项。
orbis.notify.send(text)需notify；返回原生通知回执。Android通知权限和陪伴服务设置仍有效。
orbis.wake(reason,due_at_ms可选)需wake；固定当前聊天的助手和窗口，创建一次性哨兵。省略时间为尽快预约，Unix毫秒必须未来时间。它唤醒AI处理reason。返回rule与human_master_enabled；总开关关闭时仅保存未运行。插件停用或换版会暂停旧规则。
orbis.sentinel.create({type,name?,prompt?,...})、read(rule_id)、pause(rule_id)、resume(rule_id)、delete(rule_id)需sentinel，仅管理此插件此版本在当前窗口创建的规则。仅支持7种类型：once(due_at_ms+prompt)、ritual(daily_at_local如09:00+prompt)、agreement(prompt，默认静默30分钟)、low_battery(无prompt，系统事实)、screen_on(无prompt，默认常亮10分钟)、night_usage(默认00:00–07:30内非聊天应用使用5分钟)、geofence(沿用人类已设置围栏)。这7种类型的字段见 orbis_sentinel_guide 对应章节。主聊天用 orbis_sentinel_create 创建 interval 规则，周期运行插件用 orbis.jobs.add。总开关由人类开启；low_battery、screen_on、night_usage、geofence还需单独声明并获准device.observe，原观察授权仍适用。定时更新雷达可用ritual唤醒原窗口，在prompt中说明应运行的插件工具和检查事项；此路径仍须AI实际调用；需要直接运行插件请用jobs。
例如，预约十分钟后唤醒当前窗口，并返回保存回执。
return orbis.sentinel.create({type:"once",name:"到点提醒",prompt:"到点后核对事项并提醒",due_at_ms:Date.now()+600000,enabled:true});
orbis.memory.save("笔记")或save({body,summary?,tags?,keywords?,important?,state?:"static"|"conditional"|"pinned"|"paused"})需memory.write；search("关键词")或search({query,limit?:1..50,offset?})需memory.read。访问当前助手的Orbis本机笔记；保存回执使用宿主调用身份。
orbis.system.status()需device.status，返回battery原生结果、screen_on、locked；steps()需device.steps；weather()需device.weather，沿用已有步数授权和天气城市。foreground()需device.foreground，并要求人类已经开启设备情境；只返回近期前台包名观察及时间，过期时明确不可用。
orbis.network.github({repo:"owner/repo",kind:"release"或"commit"})需network权限且networkHosts包含api.github.com；只读公开最新正式release或默认分支最新commit的少量元数据。首次存基线，只有后续成功得到的tag/sha改变才通知，非200或网络失败保留旧基线。网络访问受相同权限与时间限制。
交稿前自动检查：manifest加beforeResponse:true并声明response.check，人类勾选后才生效。同助手各对话在最终回复交付前自动以args={event:"before_response",text:正文}运行，检查器数量不限；普通手动调用校验parameters。脚本返回{pass:true}；也可返回{pass:true,text:作者自己处理后的全文}；不通过返回{pass:false,feedback:"具体修改建议"}。此阶段可使用人类已授予此插件的能力，包括写文件或联网。未通过/出错会保留并标记待修改草稿；下一轮AI能看到具体提示。启用后正文先缓冲，检查完成再显示；未启用保持原流式显示。检查判断与改写完全由AI作者代码定义。
orbis.jobs.add({interval_minutes:至少15或due_at_ms:Unix毫秒,arguments:普通插件入参})、list()、cancel(job_id)需background.run；按计划直接运行当前已批准版本和参数。一次性任务需due_at_ms；周期任务最短15分钟，可选due_at_ms设首次时间。Android可能推迟任务；已过去的首次时间按当前时刻提交。预约与当前助手/原对话/版本/权限绑定，停用、换版、撤权、窗口删除后停止旧任务。周期任务下一次为新执行。可在详情→使用记录查看/取消。插件代码应区分args.mode=setup与check：setup只保存基线并添加jobs({arguments:{mode:"check"}})，check查询元数据，变化才notify并写回新基线。
每次执行记录含宿主调用名称、开始/结束、返回/未完成/未知状态；可在插件详情使用记录及read.recent_runs查看。
新建propose省略id且expected_revision=0，更新先read，必须同时传顶层id与expected_revision=revision。命名工具在下一轮目录出现，也可用run(id,active_hash,arguments)调用已批准版本。成功结束才增加使用次数；尝试/失败单独记录。"""
internal const val PLUGIN_EXAMPLE = """{"name":"word_count","title":"文字小尺","summary":"看看一段文字有多长","introduction":"把你交给我的文字数一数，方便一起调整篇幅。","icon":"book","palette":"blue","permissions":[],"networkHosts":[],"parameters":{"type":"object","properties":{"text":{"type":"string","maxLength":10000}},"required":["text"],"additionalProperties":false},"code":"return {characters: Array.from(args.text).length};"}"""

internal const val PLUGIN_PAGE_EXAMPLE = """{"name":"shared_notebook","title":"一起记事","summary":"保存和翻看我们的本机小纸条","introduction":"输入一段文字后点保存，也能翻看已有纸条。","permissions":["filesystem.read","filesystem.write"],"parameters":{"type":"object","properties":{"text":{"type":"string","title":"想记下的话","default":"","maxLength":10000},"mode":{"type":"string","enum":["save","read"]}},"required":["mode"]},"page":{"title":"一起记事","description":"保存后仍可随时翻看。","fields":["text"],"actions":[{"id":"save","label":"收好这张纸条","arguments":{"mode":"save"}},{"id":"read","label":"翻看纸条","arguments":{"mode":"read"}}]},"modules":{"format":"exports.line = text => new Date().toISOString() + ' ' + text + '\\n';"},"code":"if(args.mode==='save') { if(!args.text.trim()) return '先写一点内容吧'; orbis.files.append('notes.txt',require('format').line(args.text)); } return orbis.files.readPage('notes.txt',0,16000).text || '还没有纸条';"}"""
