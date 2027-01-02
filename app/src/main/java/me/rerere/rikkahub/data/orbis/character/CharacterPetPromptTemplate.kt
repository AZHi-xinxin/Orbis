package me.rerere.rikkahub.data.orbis.character

enum class OrbisPetPromptMode(val label: String, val shortHint: String) {
    FULL_16_POSES(
        label = "完整 16 动作（推荐）",
        shortHint = "15 张独立透明 PNG，支持眨眼、侧边探头、挂顶边、拎起晃腿、趴键盘打盹全套桌宠动画",
    ),
    QUICK_4_POSES(
        label = "轻量 4 动作（快速）",
        shortHint = "4 张独立透明 PNG，出图更快，适合先做一套基础小部件与可点换姿势桌宠",
    ),
}

data class OrbisPetPoseSpec(
    val id: String,
    val tag: String,
    val label: String,
    val emotion: String,
    val category: String,
    val reusePngOfId: String? = null,
    val artDirection: String,
)

object OrbisPetPromptTemplate {
    const val CANVAS_EDGE_PX = 512
    const val PACK_FORMAT = "orbis.character/1"

    val interactivePoses: List<OrbisPetPoseSpec> = listOf(
        OrbisPetPoseSpec(
            id = "pose-neutral",
            tag = "pose-neutral",
            label = "自然站立",
            emotion = "calm",
            category = "互动",
            artDirection = "正面 Q 版自然站立，先画好这一张作为全套角色视觉基准（同时用作 portrait.png）",
        ),
        OrbisPetPoseSpec(
            id = "pose-wave",
            tag = "pose-wave",
            label = "挥手打招呼",
            emotion = "smile",
            category = "互动",
            artDirection = "面带微笑举起一只手向屏幕前挥手打招呼",
        ),
        OrbisPetPoseSpec(
            id = "pose-smile",
            tag = "pose-smile",
            label = "开心微笑",
            emotion = "smile",
            category = "互动",
            artDirection = "开心柔和地笑（可结合角色特色做抱小宠物/轻扶配饰等可爱动作）",
        ),
        OrbisPetPoseSpec(
            id = "pose-cup",
            tag = "pose-cup",
            label = "捧杯",
            emotion = "calm",
            category = "互动",
            artDirection = "双手捧着温热小杯子或饮品，神态放松惬意",
        ),
    )

    val ambientPoses: List<OrbisPetPoseSpec> = listOf(
        OrbisPetPoseSpec(
            id = "pose-stand",
            tag = "pose-stand",
            label = "站立",
            emotion = "calm",
            category = "桌宠生态",
            reusePngOfId = "pose-neutral",
            artDirection = "直接复用 pose-neutral 的同一张 PNG 与 SHA-256（不要重复画第二张，也不要在 ZIP 里放两份相同文件）",
        ),
        OrbisPetPoseSpec(
            id = "pose-stand-blink",
            tag = "pose-stand-blink",
            label = "站立眨眼",
            emotion = "calm",
            category = "桌宠生态",
            artDirection = "与 pose-neutral 身体、轮廓、位置完全对齐，仅双眼自然闭合（防止眨眼时画面跳动）",
        ),
        OrbisPetPoseSpec(
            id = "pose-side",
            tag = "pose-side",
            label = "侧边探头",
            emotion = "calm",
            category = "桌宠生态",
            artDirection = "【方向关键】身体和手贴紧画面「左边缘」扒着边沿，脸和上半身向「右」探出张望；Orbis 停靠屏幕右侧时会自动水平镜像，切勿反画",
        ),
        OrbisPetPoseSpec(
            id = "pose-side-blink",
            tag = "pose-side-blink",
            label = "探头眨眼",
            emotion = "calm",
            category = "桌宠生态",
            artDirection = "与 pose-side 位置构图完全对齐（同样扒左边缘向右探头），仅闭眼",
        ),
        OrbisPetPoseSpec(
            id = "pose-top",
            tag = "pose-top",
            label = "挂在上沿",
            emotion = "calm",
            category = "桌宠生态",
            artDirection = "双手紧抓画布最顶部边缘，身体自然向下悬垂、微微晃动",
        ),
        OrbisPetPoseSpec(
            id = "pose-top-wave",
            tag = "pose-top-wave",
            label = "挂着挥手",
            emotion = "calm",
            category = "桌宠生态",
            artDirection = "一只手抓画布顶边，另一只手开心挥手，头部与 pose-top 对齐",
        ),
        OrbisPetPoseSpec(
            id = "pose-lift-a",
            tag = "pose-lift-a",
            label = "拎起晃腿A",
            emotion = "calm",
            category = "桌宠生态",
            artDirection = "被从后衣领轻轻拎起悬空，双腿向左侧摆动，表情微愣或可爱",
        ),
        OrbisPetPoseSpec(
            id = "pose-lift-b",
            tag = "pose-lift-b",
            label = "拎起晃腿B",
            emotion = "calm",
            category = "桌宠生态",
            artDirection = "与 pose-lift-a 同一拎起高度和头部位置，双腿回到居中微收（晃腿循环过渡帧）",
        ),
        OrbisPetPoseSpec(
            id = "pose-lift-c",
            tag = "pose-lift-c",
            label = "拎起晃腿C",
            emotion = "calm",
            category = "桌宠生态",
            artDirection = "与 pose-lift-a/b 同一拎起高度和头部位置，双腿向右侧摆动（与 A/B 组成 3 帧晃腿循环）",
        ),
        OrbisPetPoseSpec(
            id = "pose-rest",
            tag = "pose-rest",
            label = "趴在底边",
            emotion = "calm",
            category = "桌宠生态",
            artDirection = "双手托腮或手臂交叠趴在画布最下沿（停靠键盘上沿时展示），睁眼看过来",
        ),
        OrbisPetPoseSpec(
            id = "pose-rest-blink",
            tag = "pose-rest-blink",
            label = "趴着眨眼",
            emotion = "calm",
            category = "桌宠生态",
            artDirection = "与 pose-rest 完全对齐，仅双眼自然闭合",
        ),
        OrbisPetPoseSpec(
            id = "pose-doze",
            tag = "pose-doze",
            label = "趴着打盹",
            emotion = "sleepy",
            category = "桌宠生态",
            artDirection = "趴在画布最下沿安静闭眼打盹小睡，神态柔软放松",
        ),
    )

    fun posesFor(mode: OrbisPetPromptMode): List<OrbisPetPoseSpec> = when (mode) {
        OrbisPetPromptMode.FULL_16_POSES -> interactivePoses + ambientPoses
        OrbisPetPromptMode.QUICK_4_POSES -> interactivePoses
    }

    fun uniqueImageCount(mode: OrbisPetPromptMode): Int =
        posesFor(mode).count { it.reusePngOfId == null }

    fun normalizeCharacterTitle(raw: String?): String =
        raw.orEmpty()
            .filterNot { it.isISOControl() }
            .trim()
            .take(CharacterWardrobeStore.MAX_NAME_CHARS)

    private fun jsonEscape(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (!ch.isISOControl()) append(ch)
            }
        }
    }

    fun buildPrompt(
        characterName: String = "",
        appearanceNotes: String = "",
        mode: OrbisPetPromptMode = OrbisPetPromptMode.FULL_16_POSES,
    ): String {
        val cleanName = normalizeCharacterTitle(characterName)
        val displayTitle = cleanName.ifEmpty { "我的桌宠" }
        val escapedTitle = jsonEscape(displayTitle)
        val cleanAppearance = appearanceNotes
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .filterNot { it.isISOControl() && it != '\n' }
            .trim()
            .take(300)

        val poses = posesFor(mode)
        val uniquePngCount = uniqueImageCount(mode)
        val totalZipEntries = uniquePngCount + 3 // manifest.json + portrait.png + presentation.json

        val poseLines = poses.mapIndexed { index, spec ->
            val reuseHint = if (spec.reusePngOfId != null) "（复用 ${spec.reusePngOfId} 的 PNG 与 SHA-256）" else ""
            "${index + 1}. `id`/`tag`: `${spec.tag}`｜名称 `${spec.label}`｜`emotion`: `${spec.emotion}`$reuseHint — ${spec.artDirection}"
        }.joinToString("\n")

        val modeTitle = when (mode) {
            OrbisPetPromptMode.FULL_16_POSES -> "完整 16 动作（${uniquePngCount} 张独立透明 PNG + 16 条动作索引，含眨眼/探头/挂边/拎起/趴键盘全套动画）"
            OrbisPetPromptMode.QUICK_4_POSES -> "轻量 4 动作（${uniquePngCount} 张独立透明 PNG + 4 条基础互动动作）"
        }

        val sampleSecondAsset = if (mode == OrbisPetPromptMode.FULL_16_POSES) {
            """
                ,
                    {
                      "id": "pose-stand",
                      "kind": "POSE",
                      "tag": "pose-stand",
                      "label": "站立",
                      "emotion": "calm",
                      "sha256": "<与 pose-neutral 相同的64位小写SHA-256>",
                      "width": 512,
                      "height": 512
                    }
            """.trimIndent()
        } else {
            ""
        }

        val appearanceBlock = if (cleanAppearance.isNotEmpty()) {
            cleanAppearance
        } else {
            "请严格以我上传的角色参考图为准（发色、瞳色、发型、服装与配饰保持一致）；如果我未上传参考图，请先向我确认角色外观再开始生图。"
        }

        val characterNameLine = if (cleanName.isNotEmpty()) {
            "- 角色 / 套装名称：$cleanName"
        } else {
            "- 角色 / 套装名称：【请替换为你的角色名，1~24 字，将直接作为 Orbis 衣柜套装名】"
        }

        return """
请你帮我制作一套可直接导入 **Orbis** 手机端（小部件 & 桌面悬浮桌宠 & 形象衣柜）的专属 Q 版桌宠角色包 `.zip`。

## 一、角色设定
$characterNameLine
- 外观与穿搭要求：$appearanceBlock
- 制作规格：$modeTitle
- 若我同时附上了 Orbis 导出的官方桌宠 `.zip` 样板，可参考其目录结构与动作构图，但所有角色图片必须全部按本角色重新绘制，不要复用原样板图像。

## 二、生图流程与画面规范（务必严格遵守）
1. **先定基准图**：先单独生成第 1 张自然站立 Q 版图（`pose-neutral`），锁定 2～2.5 头身可爱 Q 版比例、统一赛璐璐/柔和手绘线条、发色、瞳色、五官和服装细节；后续所有动作都以这张基准图为参考，只改变姿势和表情，保持角色高度一致。
2. **逐张独立生成，严禁拼图切割**：全部 $uniquePngCount 张 PNG 必须逐张独立生成，**不要**生成九宫格/大图合集再切分（避免边缘残缺、糊边或比例走样）。
3. **画布与透明底硬要求**：
   - 每张图均为真实 **RGBA 透明背景 PNG**（不是 JPEG 改后缀，背景和四角 alpha 必须为 `0`，不要留白底、灰底或假透明棋盘格）。
   - 统一导出为 **`${CANVAS_EDGE_PX} × ${CANVAS_EDGE_PX}`** 像素正方形 PNG；人物居中完整、留适度呼吸边距（挂边/探头/趴底动作按对应边缘紧贴），不可裁断头顶、发丝或脚尖，不要出现任何文字、签名或水印。
   - 配对动画帧（站立与眨眼、探头与眨眼、挂顶与挥手、拎起 A/B/C、趴着与眨眼）必须保持角色头身大小与锚点位置一致，切换时不乱跳。

## 三、需要生成的动作清单（共 ${poses.size} 条索引 / $uniquePngCount 张独立 PNG）
$poseLines

## 四、Orbis 标准 ZIP 打包规范（严格校验，错一个字段都会导入失败）
请用 Python 脚本把所有校验通过的图片打包成扁平 `.zip`（推荐命名 `${displayTitle}_Orbis桌宠.zip`）：
1. **严禁子目录与多余文件**：ZIP 根目录必须完全扁平，**不能**包一层文件夹，**不能**包含 `__MACOSX`、`.DS_Store`、`preview.png`、`README` 或预览 HTML 等任何额外文件。
   - 根目录只允许存在以下 $totalZipEntries 个文件：
     - `manifest.json`
     - `portrait.png`（直接复制 `pose-neutral` 的 512×512 PNG 字节）
     - `presentation.json`
     - 共 $uniquePngCount 个 `asset-<64位小写SHA-256>.png`（文件名中的 SHA-256 必须与该 PNG 文件真实字节的 SHA-256 完全一致；被多条动作复用的同一张图在 ZIP 中只存一份，不要存未被引用的多余 `asset-*.png`）。
2. **严禁添加未列出的 JSON 字段**：Orbis 解析器开启了 `ignoreUnknownKeys = false`，`manifest.json` 和 `presentation.json` 中**绝不能**增加 `version`、`author`、`description`、`notes` 等任何额外字段！
3. **`manifest.json` 严格模板**：
```json
{
  "format": "$PACK_FORMAT",
  "title": "$escapedTitle",
  "image": "portrait.png",
  "sha256": "<portrait.png 的64位小写SHA-256>",
  "width": $CANVAS_EDGE_PX,
  "height": $CANVAS_EDGE_PX,
  "regions": [
    {"id": "head", "label": "头部", "x": 0.18, "y": 0.02, "width": 0.66, "height": 0.48},
    {"id": "shoulder", "label": "肩部", "x": 0.20, "y": 0.52, "width": 0.60, "height": 0.20},
    {"id": "hand", "label": "手部", "x": 0.30, "y": 0.82, "width": 0.42, "height": 0.14}
  ]
}
```
4. **`presentation.json` 严格模板**（`assets` 按上方清单逐条填齐共 ${poses.size} 条，`kind` 全部为 `"POSE"`，不要填写 `colorModel`）：
```json
{
  "assets": [
    {
      "id": "pose-neutral",
      "kind": "POSE",
      "tag": "pose-neutral",
      "label": "自然站立",
      "emotion": "calm",
      "sha256": "<pose-neutral 的64位小写SHA-256>",
      "width": $CANVAS_EDGE_PX,
      "height": $CANVAS_EDGE_PX
    }$sampleSecondAsset
  ],
  "widgetAssetId": "pose-neutral",
  "card": "transparent"
}
```
5. **字段约束速查**：
   - `title`：1～24 字，不含控制字符；`label`：1～16 字中文动作名。
   - `id` 与 `tag`：仅允许小写字母开头，匹配 `[a-z][a-z0-9_-]{0,47}`；`id` 全部唯一；桌宠生态动作的 `tag` 必须与清单逐字一致且不可重复。
   - `emotion`：仅允许 `calm`、`smile`、`cry`、`think`、`angry`、`shy`、`sleepy`、`excited` 这 8 个值。
   - `width` / `height` 必须等于 PNG 实际解码尺寸（$CANVAS_EDGE_PX × $CANVAS_EDGE_PX），单图 ≤ 16 MiB，总包 ≤ 128 MiB。

## 五、交付前自动校验与输出
请你在打包完成后运行一段 Python 校验脚本，确认以下 6 项全部通过再把文件发给我：
1. ZIP 内无目录项、无隐藏/多余文件，恰好为 `manifest.json`、`portrait.png`、`presentation.json` 与全部被引用的 `asset-<sha256>.png`（共 $totalZipEntries 项）。
2. 所有 PNG 均可被真实解码为 `PNG`（RGBA，带透明通道），尺寸与 JSON 中的 `width`/`height` 一致，且无残留纯色背景。
3. `manifest.json` 的 `sha256` 等于 `portrait.png` 的实际 SHA-256；`presentation.json` 中每条资产的 `sha256` 均与对应 `asset-<sha256>.png` 字节哈希完全一致。
4. JSON 键名严格限于上方模板白名单，无任何多余字段，`widgetAssetId` 存在于 `assets` 中。
5. 将严格合规的主文件 **`${displayTitle}_Orbis桌宠.zip`** 提供下载链接给我（我下载后即可直接在 Orbis 的「小部件设置 → 人物与素材 → 形象衣柜 → ＋ 导入套装到衣柜」一键导入换装）。
6. 如果你还想附赠独立透明 PNG 合集或浏览器拖拽试玩 HTML，请作为**单独的额外文件**提供，切勿塞进 Orbis 桌宠主 ZIP 里。
""".trimIndent()
    }
}
