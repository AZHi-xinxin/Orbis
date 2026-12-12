Orbis 可选官方音乐插件包生成器

本目录只生成独立 .orbis-plugin.json 文件，不随主 App 自动导入、启用或授权。
人类从插件区导入后，查看权限并启用。包不包含账户、Token、OAuth 回执或私人音频。

生成（无网络）：
  python3 -B tools/official_music_plugins/build.py --output /绝对路径/official
假宿主测试（无网络、无 Android、无服务计费，需 Node.js 22+）：
  node tools/official_music_plugins/test.mjs /绝对路径/official

Suno
  包名 orbis_suno_music。connection 接受 action=status/connect/tools/disconnect，
  只调用 https://api.suno.com/mcp 的宿主 MCP 连接。
  网络声明另含 studio-api-prod.suno.com 与 suno.com，用于官方元数据/授权端点；
  实际服务连接仍固定为 api.suno.com/mcp，包不能选择其他 MCP 地址。
  call 接受 name 和 arguments；名称/参数由实际 MCP 发现结果给出，包内不臆造生成 API。
  通过 Suno 官方 OAuth 登录，不要求 API Key。页面可连接/断开/读取能力与参数/手动调用。
  连接失败显示宿主的安全短原因（例如 HTTP 403），不显示原始异常或凭据。
  仅在人类点击连接后，最多12次、间隔500ms读取本机连接状态；成功、失败或离开页面即停。
  刷新连接只读状态，不重新注册或授权；需要重试时由人类再次点击登录并连接。

Kits
  包名 orbis_kits_voice。configure 接受 token，空串删除；connection 只回 has_key。
  Token 通过宿主 secrets 保存在当前助手+当前插件的加密私有范围。
  voices(myModels=true) 每页10个，遍历全部官方分页，返回 data.voices:[{id,title,isUsable}]。
  isUsable 仅在官方明确为 true 时为 true，false/缺失为尚未就绪；保留这些条目供查看训练进度。
  ID 返回十进制字符串，避免 JS 大整数失真；超过100页或输出上限时整体失败，不静默截断。
  create(action,name,voiceId?)：action 为 convert 或 separate；name 是当前插件私有文件名。
  Native hub 先把用户选定音轨复制入该插件文件区；本包检查扩展名/大小、再单次上传。
  convert: POST /voice-conversions, soundFile + voiceModelId, WAV/MP3/FLAC, <=100 MiB。
  separate: POST /vocal-separations, inputFile, WAV/WEBM/MP3/FLAC, <=50 MiB。
  query(action,id)：只 GET 已存在任务，不重新提交。创建/查询成功返回原官方 JSON 到 data。
  现有官方音色可在 hub 使用；建立新克隆声音使用 Kits 官方入口，不宣称本包有未核实的克隆 API。

返回约定
  成功 {ok:true,data:...}；失败 {ok:false,error,http_status?,outcome}。
  上传中断、成功响应损坏、HTTP 5xx 和 MCP 调用中断为 outcome=unknown。
  所有脚本均不自动重试或轮询服务任务；未知提交应由 hub 保留意图并人工核对/查询，不直接重新创建。
  HTTP 错误只返回状态，不返回可能含密钥的正文/响应头。异常只返回固定错误码。
  主入口只返回说明。所有网络/凭据具名工具 humanOnly=true；没有事件或后台计划。
  页面打开不自动发远端请求；页面用 textContent 显示远端文本，不解释服务返回的 HTML。

校验
  manifest.json 记录包 SHA256 与预期 PluginManifest.hash、源文件 SHA256。
  canonical JSON 按 Kotlin 字段声明顺序，encodeDefaults=true，EncodeDefault.NEVER 默认值省略。
  Android 宿主应再 decode + validate + hash 验证；Python/Node 通过不等于 QuickJS/Android 实测。
  官方歌曲 hub 必须比对精确 manifest hash；用户改写包仍可作为普通插件，不冒充官方集成。
  androidTest/assets 只可用于测试 fixture；不要复制到主 app/assets 或默认导入路径。

本轮检查不接真实账号、不登录、不上传音频、不产生付费服务调用。
