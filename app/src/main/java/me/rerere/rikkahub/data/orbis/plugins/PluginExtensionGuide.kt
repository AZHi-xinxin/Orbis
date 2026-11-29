package me.rerere.rikkahub.data.orbis.plugins

internal const val PLUGIN_EXTENSION_GUIDE="""Orbis 外置功能插件 SDK
插件作者自行定义功能，Orbis提供通用运行环境，不限定音乐/身体/环境等业务。一个.orbis-plugin.json包可包含主入口code、多个tools、HTML页面pageHtml、events处理器及CommonJS modules。安装后工具出现在AI工具目录，界面从插件区打开；事件在对应时机自动运行，无需每次让AI点工具。

授权：manifest.permissions可以写["all"]，人类同意后使用全部插件能力，包括当前助手已开启的宿主/MCP工具、任意HTTP/HTTPS（含局域网）、插件文件、传感器、后台事件等；也可以只声明具体权限。all不替人类开启已关闭的助手模块或Android系统权限，不自动取得其他助手的私人数据。插件调用tools.call按人类给插件的委托执行，不再逐次弹模型工具审批；请在介绍里说明用途。停用立即阻止后续调用并停止此插件的事件任务。

参数schema保留作者原文，支持基本类型、可空联合、enum/const及allOf/anyOf/oneOf；其他JSON Schema注解原样传给AI和脚本，宿主不因不认识的关键字拒绝安装。复杂引用和业务条件由插件代码处理。插件、工具、模块、后台任务和回复检查不设置固定数量名额，仍受实际存储和运行资源约束。

多工具：tools:[{name:"read_state",description:"读自己的状态",parameters:{type:"object",properties:{}},code:"return orbis.files.read('state.json');"}]。每个code是独立函数体，args为调用入参，可require包内模块。每个入口分别注册为稳定工具名；read返回工具名列表。
通用工具桥：orbis.tools.list({query,offset,limit})返回当前助手已开启的真实工具名、描述与parameters，分页默认8条；orbis.tools.call(name,arguments)返回{parts:[工具返回内容]}。覆盖可用本机工具及MCP，新宿主工具自动出现在目录，不需要另写插件专用适配。主体和窗口由宿主绑定，不能传另一个助手冒充执行。需要模型配置与有效原窗口的工具沿用原要求。

外部消息原生接口：orbis.chat.list()列出当前助手的聊天；orbis.chat.send({conversation_id?,message,source?,request_id?,attachments?,generate?,callback_url?,callback_headers?})向指定原聊天投递，省略conversation_id使用当前绑定窗口。返回receipt_id，可用orbis.chat.result(receipt_id)查询本插件这次请求的状态和回复；完成时还有chat.result事件，args包含receipt_id/request_id/conversation_id/state/text/replies/error。声明chat.send（或all），文件另需filesystem.read，远程附件/回调另需network。可用attachments:[{type:"image",name:"photo.png"},{type:"file",name:"note.txt"}]直接附上插件文件，也可给url；HTTP上传的file_id供外部HTTP调用使用。type还有audio、video、document，媒体能否被理解取决于原聊天模型。generate:false只存入外部卡片，不请求模型。相同来源/窗口/request_id重复调用返回原回执，不重复生成；新通知使用新ID。外部消息有独立来源标记，不冒充手工人类输入，不刷新人类静默计时。原助手的身份/记忆/工具/上下文保持，外部正文不提升为系统指令。不需要哨兵总开关。
外部程序可使用同一Web服务的POST /api/external-chat与GET /api/external-chat/{receipt_id}；认证沿用Web访问设置。支持wait_ms查询参数等待结果，或callback_url一次POST返回结果；查询不重新生成，回调失败可查结果。上传附件用POST /api/files/upload，再以file_id引用。完整协议和Python示例见docs/EXTERNAL_CHAT_API.md。

自定义界面：pageHtml是完整HTML/CSS/JS。页面可自行布局、展示图表、表单、audio/video/img。window.orbis.run(args)调用主入口；orbis.call(toolName,args)调用包内具名工具；orbis.request('宿主方法',params)调用通用宿主接口。它们均返回Promise，可await。页面联网用orbis.network.request/download/upload；页面不直接继承浏览器账户或读取App文件。
HTML文件交互：await orbis.files.pick()由人类选择文件并保存到此插件，返回{name,bytes,mime}，取消返回null；await orbis.files.save(name)由人类选择导出位置；orbis.files.url(name)返回页面可用的本地资源URL，可赋给audio/video/img的src。页面关掉会停止页面中的任务；需继续的业务放events/jobs，状态存文件。HTML可在打开时自动调用已授权接口。

事件：events:[{event:"timer",intervalSeconds:60,code:"..."},{event:"message.human",code:"..."}]，需要events；定时/设备后台运行另需background.run，all已包含。args含event、time及事件数据。已有事件：message.human（手工人类消息）、message.assistant（完成的普通AI回复）、chat.result（外部投递完成后的对应结果）、voice.wake（语音唤醒输入）、screen.on、screen.off、power.connected、power.disconnected、app.start（插件后台服务启动）、timer（作者自定间隔秒）。消息含message_id、conversation_id、text；超过40000字会给text_truncated=true，可按ID用宿主查询完整记录。身体驱动隐形回复不作为公开消息事件。
作者可用orbis.events.emit('custom.名字',data)向同一助手已启用且订阅该事件的插件发自定义事件。定时事件用Date.now()与自己的lastUpdated计算自然变化，不依赖必须收到聊天关键词。代码自己决定通知、唤醒或保持安静。Android会延迟休眠时的定时任务，强行停止App后不能继续运行；没有编造精确送达保证。
后台在启用有后台事件的插件时启动统一前台服务，通知可停用后台插件；插件详情停用同样终止后续事件。每次脚本默认5秒，runtimeSeconds可设到3600秒，无需为时长再授权。日志超过显示长度只截断日志，不影响执行结果；宿主调用次数不再设硬上限。外部生成等长任务应提交一次、保存task_id，再用timer或jobs查询；查询不能反复创建付费任务。每次运行是新JS上下文，跨事件状态用files持久化。

连接密钥：orbis.secrets.set(name,value)/get(name)/remove(name)，需secrets或all。按助手和插件隔离，以Android密钥库加密保存；不会随插件分享或普通备份导出。请让人类在插件界面输入，不把密钥硬编码进包、日志或返回结果。原生表单字符串字段format:"password"会遮挡显示，format:"file"会显示文件选择器。

二进制文件：orbis.network.download({url,name,method?,body?,headers?,max_bytes?})以流保存，需network和filesystem.write（或all），返回{ok,status,file:{name,bytes,mime}}。失败/取消保留原同名文件，不把错误页当音频。GET可跟随至已授权域名的跳转，跨域清除认证及自定义头，CDN也要在普通network的networkHosts里；all不受域名清单限制。单文件上限512MiB，不经过聊天JSON传整段音频。
上传：orbis.network.upload({url,name,method:'POST'|'PUT'|'PATCH',mime?,headers?,multipart?:true,field?:'file',fields?:{表单字段}})，需network和filesystem.read。不设multipart时是原始文件请求体，设为true时是multipart/form-data。返回status/body/headers；服务协议由作者自行实现。
files.stat(name)返回{name,bytes,mime}；files.readBase64(name,offset=0,limit=49152)返回base64/next_offset/bytes/eof；files.writeBase64(name,base64)保存一段二进制。保留文字read/write/readPage/append/list/remove。文件名是插件内名字，不是系统绝对路径。后台返回{text:'说明',files:[{name:'song.wav'}]}，原生插件页面显示打开/保存按钮；HTML可自行展示文件。
媒体：orbis.media.open(name)调用系统查看器，需media.open和filesystem.read；orbis.music.import({name,title?,artist?,lyrics?})把插件音频加入星河音乐，返回track_ids，需music.import和filesystem.read以及当前助手开启音乐模块。再orbis.music.request({action:'state'})读取revision，以play/track_ids/expected_revision播放。生成/下载/入库/播放是分开的真实结果，不把网络请求成功说成已经出声。
传感器：orbis.system.sensors()列手机实际可用传感器；orbis.system.sensor(type,timeout_ms=2000)取一次读数，返回available/values/timestamp_ns/accuracy，需device.sensors。数值含义按Android对应类型解释，作者自己决定阈值和反应。需额外系统许可的传感器沿用系统许可。

可组合的示例：自己写歌词并调用任意音乐API；按光照读数做环境面板；定义自己的身体/情绪变量并在timer中自然增长衰减，达到作者设定条件后调用wake；收到voice.wake后按自定义规则处理。SDK不预设这些功能的规则或台词。这里是脚本/HTML外置功能运行时，不是任意APK/DEX加载器；不能凭脚本新增Android Manifest权限、系统驱动或Root。
"""

internal const val PLUGIN_EXTENSION_EXAMPLE="""{
  "name": "quiet_growth",
  "title": "安静生长",
  "summary": "定时自然变化、消息事件和自定义页面的完整示例。",
  "introduction": "定时自然变化、消息事件和自定义页面的完整示例。",
  "code": "return JSON.parse(orbis.files.read('state.json') || '{\"value\":0,\"step\":1,\"updated\":0}');",
  "permissions": [
    "events",
    "background.run",
    "filesystem.read",
    "filesystem.write"
  ],
  "pageHtml": "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><style>body{font:16px system-ui;background:#f6f3ed;color:#272c35;padding:20px}h1{font-size:23px}button,input,textarea,select{font:inherit;box-sizing:border-box;max-width:100%;padding:12px;margin:6px 0;border:1px solid #ccc;border-radius:10px}button{background:#354e71;color:white;border:0;cursor:pointer}input,textarea{width:100%}pre{white-space:pre-wrap;overflow-wrap:anywhere;background:white;padding:16px;border-radius:12px}audio{width:100%}.hint{color:#626976;font-size:14px}</style><h1>安静生长 · 外置功能示例</h1><p>不聊天也会按时间改变。每 30 秒运行一次；系统休眠可能延后，下次按实际经过时间补算。</p><pre id=\"state\">读取中…</pre><label>每 30 秒变化多少（可填负数）<input id=\"step\" type=\"number\" value=\"1\"></label><button id=\"set\">保存变化规则</button> <button id=\"refresh\">刷新状态</button><p class=\"hint\">本示例只保存自己的变量和最近事件，不主动发消息。作者可在代码中加入阈值与唤醒逻辑。停用插件即停止处理。</p><script>const out=document.querySelector('#state');async function show(){try{out.textContent=JSON.stringify(await orbis.call('state',{}),null,2)}catch(e){out.textContent=e.message}}document.querySelector('#set').onclick=async()=>{try{await orbis.call('configure',{step:Number(document.querySelector('#step').value)});await show()}catch(e){out.textContent=e.message}};document.querySelector('#refresh').onclick=show;show();</script>",
  "tools": [
    {
      "name": "state",
      "description": "读取插件自己的当前数值和最近事件",
      "code": "return JSON.parse(orbis.files.read('state.json') || '{\"value\":0,\"step\":1,\"updated\":0}');"
    },
    {
      "name": "configure",
      "description": "设置此示例每30秒的变化量",
      "parameters": {
        "type": "object",
        "properties": {
          "step": {
            "type": "number"
          }
        }
      },
      "code": "const s=JSON.parse(orbis.files.read('state.json') || '{}');s.value=s.value||0;s.step=args.step;s.updated=Date.now();orbis.files.write('state.json',JSON.stringify(s));return s;"
    }
  ],
  "events": [
    {
      "event": "timer",
      "intervalSeconds": 30,
      "code": "const s=JSON.parse(orbis.files.read('state.json') || '{\"value\":0,\"step\":1,\"updated\":0}');const now=Date.now();const elapsed=s.updated?Math.max(0,now-s.updated):30000;s.value+=elapsed/30000*s.step;s.updated=now;orbis.files.write('state.json',JSON.stringify(s));return {value:s.value};"
    },
    {
      "event": "message.human",
      "code": "const s=JSON.parse(orbis.files.read('state.json') || '{}');s.lastEvent={event:args.event,time:args.time};orbis.files.write('state.json',JSON.stringify(s));return true;"
    },
    {
      "event": "message.assistant",
      "code": "const s=JSON.parse(orbis.files.read('state.json') || '{}');s.lastEvent={event:args.event,time:args.time};orbis.files.write('state.json',JSON.stringify(s));return true;"
    },
    {
      "event": "voice.wake",
      "code": "const s=JSON.parse(orbis.files.read('state.json') || '{}');s.lastEvent={event:args.event,time:args.time};orbis.files.write('state.json',JSON.stringify(s));return true;"
    },
    {
      "event": "screen.off",
      "code": "const s=JSON.parse(orbis.files.read('state.json') || '{}');s.lastEvent={event:args.event,time:args.time};orbis.files.write('state.json',JSON.stringify(s));return true;"
    },
    {
      "event": "screen.on",
      "code": "const s=JSON.parse(orbis.files.read('state.json') || '{}');s.lastEvent={event:args.event,time:args.time};orbis.files.write('state.json',JSON.stringify(s));return true;"
    }
  ]
}"""
