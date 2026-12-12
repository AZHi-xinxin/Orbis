# WebDAV 备份协议与自建服务器接入

此文对应加入普通 WebDAV 版本化兼容的源码候选；旧安装包可能仍要求 `bundle-v2`。发布时请以发行说明确认包含此改动。

## 普通服务器如何使用

WsgiDAV、NAS 等普通 WebDAV 无需实现 Orbis 私有扩展。填写真正的 WebDAV 根地址、备份目录与账号后，自动存档和“现在存一份”使用同一流程：查询能力，没有扩展时按独立版本保存；每份上传完成并下载校验后才记录成功。恢复列表兼容原有固定存档与版本存档，按生成时间排序。

如果为了绕过旧版提示而手工加过 `X-Orbis-Atomic-Replace: bundle-v2`，应移除这个虚假声明。仅加响应头没有实现覆盖协议，会让客户端选择错误的路径。真正实现下文完整扩展的服务器可以保留声明。

传统 WebDAV 页的手动 ZIP 备份仍保留数据库/附件选择和 `backup_*.zip` 格式，在原页面恢复。该入口不需要覆盖扩展；它也使用条件创建、禁止隐式重传的上传客户端，并下载核对大小与 SHA-256。它不会自动进入连续存档的版本列表。手动 ZIP 上传中断可能留下未完成 ZIP，不应据文件存在判断完整；恢复时仍检查归档格式。

## 通用 HTTP 要求

- 基于配置地址的同一目录；HTTPS 推荐，凭据用 HTTP Basic，不写入 URL。
- `PROPFIND`（Depth 0/1）、`MKCOL`（目录不存在时）、`PUT`、`GET`；版本保留清理使用 `DELETE`。
- 新对象 `PUT` 使用 `If-None-Match: *`，已存在应返回 `412` 并保持原字节。不要忽略这个条件后覆盖同名文件。
- `OPTIONS` 返回 2xx 但没有精确 `X-Orbis-Atomic-Replace: bundle-v2`，或返回 405/501：普通版本化模式。401/403、其他错误或网络故障仍是失败，不降级掩盖。
- `PROPFIND` 仅明确 404 才创建配置的末级目录；父目录应事先存在。鉴权、权限、锁定、服务错误不触发建目录。返回标准 DAV XML href/resourcetype。
- 不重定向上传到其他地址，不自动重发 PUT/MOVE。服务端/反向代理需允许大小足够的流式上传，保持对象字节不变。当前单份 ZIP 上限 8 GiB、目录响应上限 2 MiB、完成条目最多 10,000；设备空间和单次约八分钟期限也可能提前限制任务。
- 上传响应丢失或错误时，对同一对象 GET 一次核对。仅实际内容完全匹配才继续；不再次 PUT、不删除未知结果的原件。能力探测失败不会发起上传。

`If-None-Match: *` 的标准语义见 [RFC 9110 §13.1.2](https://www.rfc-editor.org/rfc/rfc9110.html#name-if-none-match)。基础 DAV 操作见 [RFC 4918](https://www.rfc-editor.org/rfc/rfc4918.html)。WsgiDAV 配置见[官方文档](https://wsgidav.readthedocs.io/en/latest/user_guide_configure.html)。

## 普通模式：版本化 v1

每次新快照生成新的小写 UUID，不复用失败上传的名称。目录内两对象：

```text
orbis_v1_<uuid>.payload          原始 ZIP 字节
orbis_v1_<uuid>.complete.json    完成标记，最后上传
```

完成标记为 UTF-8 JSON、最多 4096 字节，例如：

```json
{
  "version": 1,
  "id": "12345678-1234-4234-8234-123456789abc",
  "createdAt": 1796169600000,
  "bytes": 12345,
  "sha256": "<64位小写SHA-256十六进制>",
  "includesDatabase": true,
  "includesFiles": true,
  "includesConnectionSecrets": false
}
```

`createdAt` 是 UTC Unix 毫秒；`bytes`、`sha256` 描述 payload，不是 JSON。示例摘要是占位符。客户端先条件 PUT payload，再 GET 检查精确长度和摘要；随后条件 PUT 完成标记，再 GET 严格核对元数据。只展示合法完成标记，没有标记的 payload 不算成功。恢复先重新核对标记，再下载 payload、核对长度/摘要，之后才交给原有归档恢复验证器。HTTP 200 或 ETag 本身不是完整性证明。

首次绑定新位置若发现已有完成存档，会先提示查看恢复；不会默默用空的新安装轮换旧资料。之后每次成功发布才按所选数量保留版本，至少 3 个；清理先删除旧标记，再删除其对应 payload，忽略无标记上传和无关文件。固定 v2 原件不由 v1 清理删除。清理失败保留新完成存档及旧对象，不把失败说成全部清理成功。多设备共享目录应自行确认资料归属；此功能是独立备份，不合并设备资料。不要主动删除陌生文件或别人的上传。

## 可选模式：原子覆盖 bundle-v2

该扩展仅适用于有完整实现的服务器。普通 WebDAV MOVE/Overwrite 并不足以提供下面的并发条件。

### 文件格式

固定目标 `orbis_latest_v2.backup`；每次临时对象 `orbis_upload_<uuid>.tmp`，与目标同一目录。对象内容连续为：

1. 8 字节 ASCII magic：`ORBISB2\n`（最后一字节 LF）。
2. 4 字节无符号大端整数 N，范围 1..4096。
3. N 字节 UTF-8 JSON，结构同 v1，但 `version` 必须 2，`id` 为该版本 UUID。
4. 恰好 `bytes` 字节原始 ZIP；SHA-256 指该 ZIP，不包括头部。

最大总长为 ZIP 上限加 4108 字节，不允许尾随内容。固定对象前缀读取使用 `GET Range: bytes=0-4107`；服务器可回 206（Content-Range 必须从 0 开始），或回完整 200，客户端只读有界头部。完整恢复/提交确认会再下载整个对象核验。

### 能力与提交请求

`OPTIONS <collection>/` 的成功响应包含精确值：

```http
X-Orbis-Atomic-Replace: bundle-v2
```

客户端先条件 PUT 临时对象，并 GET 校验全部字节。然后同目录 MOVE：

```http
MOVE /dav/orbis/orbis_upload_<uuid>.tmp HTTP/1.1
Destination: https://example.invalid/dav/orbis/orbis_latest_v2.backup
Overwrite: T
X-Orbis-Expected-Generation: <当前固定对象头部的id，或absent>
X-Orbis-Require-Empty: 0
```

首次未确认过旧存档的空目录发布使用 `Expected-Generation: absent` 和 `Require-Empty: 1`。更新现有固定对象使用其头部 UUID，`Require-Empty: 0`。两个条件不可用普通 ETag 或先 HEAD 后 MOVE 代替。

### 服务器必须在同一个原子提交区间完成

1. 校验来源/目标同源、同目录且名称精确合法；认证、授权、路径及上传体限制按正常 DAV 检查，拒绝越界名称与跨目录目的地。
2. 对该目录采用覆盖所有相关写入途径的共同互斥/事务；锁不能只保护带自定义头的 MOVE，却允许其他 PUT/DELETE/MOVE 绕过。
3. 在锁内检查临时对象有效且完整，解析目标当前 generation。`absent` 要求目标不存在；UUID 要求目标存在且 generation 精确一致；冲突返回非成功（建议 412），目标和来源不得因此被破坏。
4. 当 `Require-Empty: 1` 时，在同一锁内还要求没有任何合法 `orbis_v1_<uuid>.complete.json` 完成标记。即使预先查询为空，只要提交前出现标记也必须拒绝。
5. 原子替换目标为完整临时对象，失败必须保留原固定对象。不能先 DELETE 旧目标，再 PUT/MOVE 新对象。提交持久化后才回成功。
6. 成功返回 `201` 或 `204`，并包含 `X-Orbis-Atomic-Replace: bundle-v2`。响应丢失时客户端只读固定对象核对自己的完整 generation/长度/摘要，不重发 MOVE。并发别人已再次更新则不能凭旧回执声称自己的版本仍为最新。

若不能提供上述保证，请不要声明扩展；使用普通版本化即可。故障或冲突后不得偷偷改成无条件覆盖来“修好”错误。自定义 MOVE 在执行前会再次探测能力，能力中途消失则停止该提交，不重放为别的写入。

成功覆盖后，客户端先重新验证固定对象，再逐个验证旧 v1 完成对；只清理时间不晚于新固定存档、且 payload 可完整验证的旧对。更新中的、较新的、损坏的或无关对象不清理。服务器切换能力后，v1/v2 会共同列出并按生成时间排序，避免旧固定对象遮挡新版本。

## 本地互操作验证

仓库提供仅绑定 `127.0.0.1`、仅写自己临时目录的脚本，不接收真实服务器地址：

```sh
python -m venv .venv-webdav
.venv-webdav/bin/pip install WsgiDAV==4.3.3
.venv-webdav/bin/python -B tools/tests/webdav_interop.py --run
```

覆盖无扩展/OPTIONS 405/501、鉴权与服务错误、条件创建冲突、写入后响应失败的只读确认、损坏上传不发完成标记、两格式并存、目录 404 创建。它验证 Python 协议样例与真实 WsgiDAV 互操作，不等于 Android 客户端已经编译或真机验收。Android/Ktor 回归在 `WebDavOverwriteTransportTest`，发布/恢复流程在 `VersionedBackupTest`、`OverwriteBackupTest`、`BackupUploadVerificationTest`。服务器作者实现可选扩展时，还应测试并发 generation 冲突、空目录检查竞态、替换过程中失败、响应丢失以及断电持久化；不能仅凭 OPTIONS 响应头验收。
