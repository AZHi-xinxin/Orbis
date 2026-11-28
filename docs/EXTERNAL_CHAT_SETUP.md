# 把外部事件交给 Orbis 原聊天

这份教程适用于已包含通用外部会话接口的 Orbis 3.0.3 版本，按 3.0.3-rc.19 实现核对于 2026-11-28。旧版未必提供这些接口；本文不会为旧安装包增加能力。

你可以让电脑、VPS 或已有业务服务，把通知投递到选定的 Orbis 聊天。助手继续使用那个聊天的身份、记忆、上下文、模型和工具，不需要另建机器人。外部输入保留来源，不冒充人类亲手输入，也不参与身体层的人类发言计数。

它不依赖内置哨兵总开关。手机上的 Orbis Web 服务和进程仍须可用；熄屏、省电策略、私有网络断开或进程被结束，都可能影响到达，不能保证关掉应用后仍随时唤醒。

## 1. 找到手机服务地址

在 Orbis 打开「系统设置 → 网页端连接」：

1. 如果服务正在运行，先停止服务，再设置端口、Web 访问密码和访问认证。
2. 外部电脑或 VPS 需要直连时，关闭「仅限本机」。仅手机自己访问时可保留。
3. 启动 Web 服务，记下页面显示的端口和手机可达地址。

这是**你手机上的服务**，不是 Orbis 官方云端地址，也不是 ST、TechHub 或模型接口。基础地址只写协议、地址和端口，例如 `http://orbis-phone.example:8080`；这里是占位示例，须替换，且不要在后面再加 `/api`。

公网 VPS 通常无法直接访问手机的 `192.168.x.x` 局域网地址。双方应处于已有可达的私有网络（例如同一 Tailscale 网络），或使用自己管理的加密隧道。客户端应填实际可达的手机地址；`0.0.0.0` 是监听地址，不是客户端目标。不要为了接入直接把带聊天权限的未加密 Web 服务开放到公网。HTTP 本身不加密；私有网络或隧道的保护范围由相应配置决定。

## 2. 获取 Web token

开启访问认证后，向同一基础地址请求：

```http
POST /api/auth/token
Content-Type: application/json

{"password":"你在网页端连接设置的访问密码"}
```

返回 JSON 的 `token` 用于后续请求，`expiresAt` 是到期时间的毫秒时间戳。其他请求带：

```http
Authorization: Bearer <Web token>
```

到期后重新获取 token。Web token 能访问对应 Web API，是私密凭证；不要放进 Git、公开插件、群消息或反馈截图。

这不是模型 API Key，也不是 TechHub token。旧 `POST /api/orbis/events` 使用另一套专用事件 token，不能与这里的 Web JWT 混用。

## 3. 选定一个聊天并保存 ID

先在手机上选中目标助手，再使用 Web token：

```http
GET /api/conversations
Authorization: Bearer <Web token>
```

返回的是当前助手的聊天列表。找到所需聊天，把那一项的 `id` 保存为后续的 `conversation_id`。这是**聊天窗口的 UUID**，不是助手 ID。后续固定使用这个值，不要每次取列表第一项或“最近聊天”，以免通知进入错误窗口。接口不会在目标不存在时偷偷新建聊天。

## 4. 保存事件身份，再投递

每个上游事件保存一份稳定记录：`source`、`conversation_id`、`request_id` 和完整请求内容。第一次发请求之前就保存，而不是失败后临时重建。

```http
POST /api/external-chat
Authorization: Bearer <Web token>
Content-Type: application/json
```

```json
{
  "conversation_id": "00000000-0000-4000-8000-000000000001",
  "source": "我的VPS通知",
  "request_id": "upstream-event-123",
  "message": "这是这次事件的真实内容。",
  "generate": true
}
```

UUID 是示例占位值。`generate:true` 请求原助手回应；`false` 只保存消息。模型调用沿用原聊天配置，可能产生相应费用。

同一来源、同一聊天、同一 `request_id` 的相同请求会返回原回执。沿用旧 ID 却改变正文、附件、`generate` 等内容，会产生冲突。一个新业务事件用新 ID；同一事件的故障排查保持原 ID 与完整内容。不要每次执行脚本都生成新的 UUID。

## 5. 查同一回执，确认真正完成

保存响应中的 `receipt_id`，之后查询：

```http
GET /api/external-chat/<receipt_id>?wait_ms=60000
Authorization: Bearer <Web token>
```

- `accepted`、`queued`、`generating`：处理中。
- `displayed` 且原请求 `generate:false`：保存完成。
- `replied`：这次请求的回应已完成。
- `pending_tool`：等待工具处理或人类批准，去原聊天检查。
- `failed`、`skipped`、`suppressed`、`target_invalid`、`unknown`：查看 `error` 并核对，不能当成功。

HTTP 202 仅表示接收或处理中。即使 HTTP 200，也要看 `state`；查询路由可对尚未完成的状态返回 200。`finished:true` 表示该状态已结束，并不等于成功回复。`wait_ms` 等待到期只返回当前状态，不会重新开始一轮生成。

如果客户端断线，有 `receipt_id` 就继续查询它。没有收到回执 ID，不代表服务端没有收到请求：先人工核对原聊天与调用记录，确需重取时使用**完全相同**的请求。示例不自动重发。去重依赖本机仍保留的回执，清理历史或清除应用数据后不能把重放旧事件视为安全恢复。

## 使用 Python 示例

示例只依赖 Python 标准库：[external_chat_client.py](examples/external_chat_client.py)。先保存脚本，再在自己的电脑或 VPS 设置环境。以下地址和 UUID 都是占位值。

```bash
export ORBIS_URL='http://orbis-phone.example:8080'
read -rsp 'Web 访问密码：' ORBIS_WEB_PASSWORD
printf '\n'
export ORBIS_WEB_PASSWORD

# 只查当前助手的聊天列表，不投递。
python3 external_chat_client.py --list-conversations
```

也可以设置 `ORBIS_WEB_TOKEN` 使用已有 token；同时提供时优先使用 token。密码或 token 至少提供一个。选定聊天后：

```bash
export ORBIS_CONVERSATION_ID='00000000-0000-4000-8000-000000000001'
export ORBIS_SOURCE='我的VPS通知'
export ORBIS_MESSAGE='这是一次外部接入测试，请结合原聊天回应。'

# 先在业务记录里持久保存本次 ID 与消息，再执行一次。
python3 external_chat_client.py --request-id 'upstream-event-123'
```

`--request-id` 也可用 `ORBIS_REQUEST_ID` 环境变量提供；缺少时脚本会在联网前报错，不会偷偷生成新 ID。输出里有聊天回应，保存日志时也应按私人聊天处理。

保存返回的回执 UUID 后，只查询：

```bash
python3 external_chat_client.py --receipt-id '00000000-0000-4000-8000-000000000002'
```

查询模式不会 POST 消息，不要求再提供消息或聊天 ID。连接失败、401、409 都不会触发脚本自动重试。退出使用后按自己的凭证管理方式清除环境中的密码或 token。

## 接不通时看哪里

| 现象 | 核对内容 |
| --- | --- |
| 连接超时或被拒绝 | 手机 Web 服务是否启动、可达地址/端口、仅本机开关、私有网络、防火墙、手机后台限制 |
| 401 | Web 认证和 token 到期情况；不能换用其他服务的 token |
| 聊天列表为空或找不到目标 | 手机当前助手，以及保存的完整聊天 UUID |
| 404 | rc.19 的通用 `Not Found` 不能单独证明接口不存在；先按下方探针确认路由，再核对聊天或回执 ID |
| 409 | 相同事件 ID 的请求内容发生变化；核对持久请求，别换 ID 盲发 |
| 接收后没有回复 | 查询同一回执的状态和错误，并查看原聊天模型、权限、工具批准状态 |

### rc.19 返回通用 404 时，先确认路由

3.0.3-rc.19 会把部分业务 404（例如聊天或回执不存在）的错误说明替换成通用 `Not Found`。因此，即使看到 `{"error":"Not Found","code":404}`，也不能仅凭它判断 `/api/external-chat` 没有注册，更不能据此要求开启哨兵总开关。

可以向**同一地址、端口**发一次以下探针，沿用获取聊天列表时的 Web 认证。`wait_ms=-1` 必须保留，正文只发 `{}`：

```http
POST /api/external-chat?wait_ms=-1
Authorization: Bearer <Web token>
Content-Type: application/json

{}
```

按 rc.19 实现，预期收到 HTTP **400**：

```json
{"error":"external_chat_wait_invalid","code":400}
```

这是预期的参数拒绝：该路由先检查负数等待时间，再读取业务正文、调用发送逻辑；所以这个探针不会写入消息、创建投递回执或调用模型。不要去掉 `wait_ms=-1`，也不要往探针里放真实消息。

- 收到上述 400：已经到达外部聊天路由。再用同一认证 `GET /api/conversations`，从目标聊天那一项复制 **`id`** 为 `conversation_id`，不要复制旁边的 `assistantId`；查询回执时则使用之前返回的 `receipt_id`。
- 收到 401：先处理 Web 认证或 token 到期。
- 仍收到通用 404：保留响应，核对实际安装版本、请求方法和完整路径、地址与端口；这一步尚不能判定目标聊天有问题，也不要用真实消息反复试发。

探针只确认路由与参数检查，不代表原业务请求已送达。核对 ID 后仍按前文保存原事件身份、查询原回执，不要为同一事件换新 `request_id` 盲重发。

附件上传、回调和本机插件权限见[完整 API 说明](EXTERNAL_CHAT_API.md)。这些步骤已按实现核对，但不代表你的 VPS 网络、厂商后台保活或实际模型服务已经通过测试；首次接入应使用自己选定的测试窗口验证一次。
