# Orbis 第一辑 · 稳定编号概览

这层目录让人类和 AI **先看图选编号，再下载选中的原素材**。覆盖已公开的 18 组 / 72 张透明 PNG、2 张底纹及 5 份原生矢量 JSON，共 79 项；没有私人猫院壁纸、头像、聊天截图或未公开素材。

## 浏览与选择

1. 打开 `index.html` 或 `pages/contact-sheet-00.jpg`。四页均从 `page=0` 开始，每页最多 24 项；前三页各 24 项，第四页 7 项。
2. 从图中选择稳定编号，例如 `SB001`。同一编号永远指向同一个 `asset_id`；后续增加素材只追加编号，不重排旧号。
3. 在 `manifest.json` 的 `items` 中按 `display_number` 或 `asset_id` 精确定位。`asset_id` 是原目录内相对路径，例如 `png/autumn-courtyard--paper.png`；`original_id` 保留原文件名，`family_id` 保留原风格 ID。
4. 仅下载选中的 `source_url`，先核对 `bytes` 与 `sha256`。它固定指向原公开提交 `866d401016a27e4b263984545f1f79da0d986fd3`，不是可变的分支地址。
5. PNG 可按原素材说明用于图片、HTML 或主题素材；矢量项的 `kind=vector` / `media_type=application/json` 是 Orbis 装饰定义，不能冒充图片导入。应读取原 JSON 并按其 `drawing/travel/motion` 字段使用，或通过已授权工作区下载工具保存原文件。

## 给 AI 的流程

- 先请求目录第 0 页，读图后选择；必要时翻页，勿凭名称猜图案。
- 选择时同时带上 `catalog_version=scrapbook-20261128-numbered-v1` 与 `display_number` / `asset_id`，避免拿另一个版本的编号下载。
- 工具返回的概览必须与同页清单一致；编号只作选择别名，下载与完整性校验使用原 ID / 路径 / SHA-256。
- 客户端应将这里的 `pages[].path` 拼到**已核验并固定的目录发布提交**下形成不可变概览 URL；先校验页面字节数和 SHA-256，再显示给模型。manifest 本身不通过可变远端数据接受任意外链。
- 不预先下载 79 张原图，不把整套图片塞进每轮上下文。每页是一个紧凑概览，只按明确选择下载原件。

## 概览说明

- 联系表由 HTML 排版原 PNG，棋盘格仅帮助识别透明区；未重绘、调色、裁切或改写原素材。
- 矢量缩略图使用原 JSON 中的路径，在 1200 ms 采样其图层 motion 作静态示意。整张贴纸沿聊天边缘的 `travel` 需要宿主几何，概览不演示它；原 JSON 保持原样。
- `pages/*.html` 保留原图排版，离线打开需把整个第一辑目录一同保留；`pages/*.jpg` 是便于模型和用户查看的概览，不能代替原 PNG 或矢量源文件。
- 原文件、原 ID、原许可保持不变。现有旧概览 / 提示词 / 许可证等不是新增的可下载图案条目。

## 文件

- `manifest.json`：版本、分页、编号、原ID、精确 URL、哈希、大小、媒体类型、图片尺寸、许可与来源。
- `index.html`：离线浏览与原文件下载链接，无脚本和外部资源请求。
- `pages/contact-sheet-00..03.jpg`：四页带编号概览；对应 HTML 为排版来源。

原生成图片沿用 CC0-1.0，原矢量及目录代码沿用 MIT。详见上级 `LICENSE-ART.txt` 和 `LICENSE-CODE.txt`。只对贡献者可授予的权利作许可；本概览未添加第三方作品。
