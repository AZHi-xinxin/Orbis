# 外部程序与插件接入原聊天

这套接口把外部程序的通知、文字和附件交给已有 Orbis 助手。继续使用该聊天的身份、记忆、上下文、模型与工具；不会创建另一个无上下文的 AI。通知源、业务流程、轮询间隔、回传后的动作由开发者自己编写。

外部消息显示为可折叠来源卡片，模型输入也保留来源。它不是人类当场输入，不重置人类静默计时，不把正文提升成系统指令。不依赖哨兵总开关。应用仍需运行；Android 熄屏和进程管理会影响网络可达性。

上面描述的是 `/api/external-chat` 的通知输入。外部系统已经生成好的助手正文，可使用下方独立的“追加助手消息”接口；两种入口的角色和生成语义不同。

## HTTP

开启 Orbis 的 Web 服务，使用该服务的地址和访问认证。已开启密码认证时，先 `POST /api/auth/token`，JSON 为 `{"password":"你的Web访问密码"}`；后续带 `Authorization: Bearer <token>`。不要使用模型 API Key 或旧哨兵事件 token 代替 Web token。关闭 Web 服务就关闭此网络入口。

现有 `GET /api/conversations` 可查聊天 ID；文件先通过 `POST /api/files/upload` 的 multipart 文件字段上传，返回文件的 `id`。这些入口与新接口采用相同认证。

### 追加已经生成的助手消息

`POST /api/conversations/{id}/assistant-message`

把外部系统已生成的纯文字原样追加为目标会话的一条 `ASSISTANT` 消息。本次接收不调用模型，也不触发标题生成、建议回复或自动接着生成；后续正常聊天仍可能调用模型，并把这条消息作为助手历史使用。这不等于已经替外部 ST 写入长期记忆。

```json
{
  "request_id": "vps-wake-20261201-001",
  "text": "外部系统已经写好的完整正文。\n换行和首尾空白按原文保存。",
  "source": "vps-wake"
}
```

- `text` 是唯一必填字段，必须为非空白字符串；不会 `trim`、改写或截断。首版只接收文字，不接收 `role`、`parts`、工具记录、附件、模型用量或 `generate` 等额外字段。
- `source` 默认为 `external`，是调用方声明的来源标签，不是认证凭据，也不证明该内容确实来自某个模型。
- `request_id` 可使用现有上游事件编号或 UUID，不要求签名或计算摘要。省略时由服务生成，并在回执中返回；响应丢失时，未保存 ID 的调用方无法据此去重，因此自动化建议提前持久保存一个稳定 ID。
- 幂等范围为宿主认证调用身份、目标会话、`source` 和 `request_id`。同一范围、同一正文返回原回执；同一范围却更换正文返回 409。重试须保留来源、ID 和正文，改变 `source` 属于另一条请求。
- 首次写入时会话必须已经存在；不存在或普通聊天入口不可见时返回 404，不创建会话。会话正在生成、整理或仍有受保护恢复状态时可能返回 409；接口不会替调用方停止生成、解除暂停或重放旧任务。
- 整个 JSON 请求最多 1 MiB；消息还须满足既有 768 KiB 编码节点容量（包含元信息）。超限明确拒绝，不保存截断正文。

首次完成持久保存返回 **201**；相同请求的重复回执返回 **200**，不会返回表示排队的 202：

```json
{
  "request_id": "vps-wake-20261201-001",
  "message_id": "本机消息UUID",
  "conversation_id": "目标会话UUID",
  "assistant_id": "会话所属助手UUID",
  "created_at": "2026-12-01T00:00:00Z",
  "duplicate": false,
  "message_present": true,
  "message_selected": true,
  "status": "committed",
  "role": "ASSISTANT"
}
```

回执时间由接收端记录，不冒充外部模型的生成耗时；不会编造本机模型或 token 用量。`message_present` 表示原消息 ID 仍在会话的某个保存分支中，`message_selected` 表示它仍在当前选中消息流中。编辑会新增分支，原消息通常仍存在，此时可为 `true / false`；删除原消息或整个会话后为 `false / false`。已有幂等回执的重复请求仍返回原回执，不重新插入或恢复已删除内容；普通聊天入口的可见性限制仍适用。

错误格式沿用 `{"error":"固定错误码","code":409}`。缺少文字或请求格式不符为 400，编码节点超限为 413，未知会话为 404，重复 ID 正文冲突或历史忙碌为 409。500、超时和断线都不能当作“肯定未写入”；保留同一 `source` / `request_id` / 正文，待服务可达后以同一请求核对，不能自动换 ID 再发。

旧 `POST /api/conversations/{id}/messages` 仍是用户发送并生成回复；旧 `/api/external-chat` 仍是外部 `USER` 通知输入，`generate:false` 只关闭其回复生成。新接口不会改变这两者，也没有新增本机插件的助手代写权限。

手机 Web 服务必须开启且外部系统能访问该地址。手机离线、应用被系统结束或网络不可达时，由外部系统保存待投递消息；此接口不是云端离线收件箱。示例 [assistant_message_client.py](examples/assistant_message_client.py) 只发送一次，不自动重试或触发业务生成。

### 投递

`POST /api/external-chat`

```json
{
  "conversation_id": "已有聊天的UUID",
  "source": "我的通知插件",
  "request_id": "upstream-event-123",
  "message": "新事件的原始文字",
  "attachments": [
    {"type": "image", "file_id": 42},
    {"type": "file", "file_id": 43, "filename": "detail.md"}
  ],
  "generate": true
}
```

- `conversation_id` 必填。不存在时返回错误，不偷偷新建聊天。
- `message` 和 `attachments` 至少一个非空；可以只发附件。
- `source` 为作者自定来源名称，默认 `external`。
- `request_id` 可省略，由宿主生成；建议使用上游事件唯一 ID。同一来源、同一聊天、同一 ID 重复提交只返回原回执。换了内容却沿用旧 ID 会返回 409；新消息使用新 ID。
- `generate` 默认 `true`；`false` 只保存消息，不请求模型。
- `occurred_at` 可选，毫秒时间戳，表示来源报告的发生时间。
- 附件 `type` 支持 `image`、`file`/`document`、`audio`、`video`。HTTP 调用可用 `file_id` 或 `url`，两者择一。`url` 接受 HTTP/HTTPS，下载后存入托管附件；`filename`、`mime_type` 可覆盖名称和类型。模型能否理解相应媒体取决于原聊天模型能力；不改变用户模型。
- 本机文件不能通过随意传手机私有路径读取。HTTP 用上传文件 ID；插件用自己的文件名。
- 可选 `callback_url` 和 `callback_headers`，结束后以 JSON POST 一次对应结果。支持局域网服务。不会因为回调失败重新发消息或生成。

默认立即返回 202 和回执。加 `?wait_ms=60000` 可等待本次结果；等待超时返回当前状态，生成继续，不会重新启动一轮。不要把 202 当成已经回复。

### 查询结果

`GET /api/external-chat/{receipt_id}`，也支持 `?wait_ms=60000`。

```json
{
  "receipt_id": "宿主回执UUID",
  "request_id": "upstream-event-123",
  "conversation_id": "原聊天UUID",
  "assistant_id": "原助手UUID",
  "state": "replied",
  "finished": true,
  "duplicate": false,
  "message_id": "外部消息UUID",
  "replies": [{"id": "对应回复UUID", "parts": [{"type": "text", "text": "对应回复"}]}],
  "text": "对应回复",
  "error": null,
  "callback_status": null
}
```

`accepted/queued/generating` 表示处理中；`displayed` 且 `generate:false` 表示保存完成；`replied` 表示已完成回复；`pending_tool` 表示等待工具处理或人类批准。`failed/skipped/suppressed/target_invalid/unknown` 带有错误信息，不能当成功。查询只读取，不恢复或重放旧生成。

HTTP结果中的本地附件URL使用 `/api/files/path/...`，以同一Web地址和认证读取。最终结果在本机回执中保留，之后切换聊天分支不会串入其他答案；显式清理历史仍会清理相应内容。

`replies` 只包含本次外部输入之后、下一条用户输入或独立外部助手消息之前的公开回复内容，不混入其他请求的答案，不返回思考链、工具内部输出或隐藏身体驱动记录。`text` 是这些回复的文字合并。回调状态为 `sending/sent/http_<状态码>/failed`；应用在回调途中退出时可能停留在 `sending`，调用方可查询结果核对。进程被系统结束后不会自动重复投递或回调。

遇到独立追加的外部助手消息时，也会结束前一条外部通知的回复收集；直接追加的正文及其后消息不会被误算成前一通知的模型回复。

## 本机插件

权限写 `chat.send`，或使用人类已批准的 `all`。附件读取还需 `filesystem.read`；远程附件与回调需要 `network`。已有网络域名和局域网权限规则继续生效。

```js
const windows = orbis.chat.list();
const ticket = orbis.chat.send({
  // 不传 conversation_id 就用本插件当前绑定窗口。
  source: "传感器通知",
  request_id: "sample-123",
  message: "这里是这次检测内容。",
  attachments: [{type: "image", name: "photo.png"}]
});
return ticket;
```

`name` 是插件文件目录的文件名，发送时复制成聊天附件；插件更新或删除自身文件不会使已发送附件消失。远程附件可直接用 `url`，或者先用 `orbis.network.download` 下载并按 `name` 发送。`file_id` 属于外部 Web 上传流程，不用于插件读取其他窗口文件。

```js
return orbis.chat.result(args.receipt_id);
```

完成时可订阅 `chat.result` 事件（需要 `events`），事件参数是上述结果结构并带 `event/time`。用 `request_id` 或 `receipt_id` 关联自己的业务；不要在完成事件里无条件再发一次相同消息。也可以把票据存进插件文件，再由自己设置的定时事件查询。

插件可选择同一助手的不同聊天，不能冒充其他助手。停用插件或撤回授权后，尚未开始的投递不会继续请求模型；已完成的聊天记录仍保留。HTML 插件页面用 `orbis.request("chat.send", params)` 和 `orbis.request("chat.result", {receipt_id})`，返回 Promise。

## 最小 Python 客户端

见 [external_chat_client.py](examples/external_chat_client.py)。参数从环境变量读服务地址、Web 密码与聊天 ID；不把凭据硬编码进插件包。示例只执行一次投递，结果未完成时按同一回执查询，不重新发送。

本接口只提供通用接入能力，不包含某一家通知服务或音乐生成服务的业务实现。模型和外部服务仍使用用户已有配置与账号。
