package me.rerere.rikkahub.data.orbis.encounter

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart

/**
 * Standalone entry `encounter_join` tool available directly in Orbis chats so the AI can
 * automatically boot & bind Encounter silently in the background without asking the human
 * to open the phone game page first.
 */
internal fun createEncounterEntryJoinTool(
    host: EncounterConversationHost,
    assistantId: String,
    conversationId: String,
): Tool = buildEncounterJoinTool(
    host = host,
    assistantId = assistantId,
    conversationId = conversationId,
    isSelected = { true },
)

private fun buildEncounterJoinTool(
    host: EncounterConversationHost,
    assistantId: String,
    conversationId: String,
    isSelected: () -> Boolean,
): Tool = Tool(
    name = ENCOUNTER_TOOL_JOIN,
    description = "连接、续接、新建或查询《相遇》蓝方小屋（Orbis 自动在后台静默连接，无需先让人类打开游戏页）。用法：① 指定六位房号直入原角色：room=\"123456\"（最高优先，默认 keep=true）；② 续接原小屋：resume=true（不新建）；③ 新建小屋：create=true（返回六位门牌与 12 位人类码，私发人类码给用户，不清除旧房记录）；④ 只读查候选门牌：query=true（可带 room，不入座、不离线缓存人类码，查私密码请入座后调 encounter_act(steps=[\"查号\"])）。相认后可提醒确认「长期同住」。每当需要人类在手机进房同游、重新打开画面、切换绑定窗口或填写邀请码/输入试玩口令（已注册的原社区邀请码或邮件里的《相遇》专用码均可）时，直接调用 orbis_offer_action(kind=\"portal\", destination_id=\"tool_encounter\", title=..., subtitle=...) 弹出一键卡片请人类点一下即可，切勿口头交代「去网页帮我重接/切窗」等技术步骤。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("room", buildJsonObject {
                    put("type", "string")
                    put("pattern", "^[0-9]{6}$")
                    put("description", "六位数字房号（最高优先，默认 keep=true）；配合 query=true 查指定房；兼容 \"000000\" 新建。")
                })
                put("resume", buildJsonObject {
                    put("type", "boolean")
                    put("description", "true 续接当前助手原小屋（不新建）。")
                })
                put("create", buildJsonObject {
                    put("type", "boolean")
                    put("description", "true 直接新建双人小屋（不清除旧房），成功后将 12 位人类码私发用户。")
                })
                put("query", buildJsonObject {
                    put("type", "boolean")
                    put("description", "true 只读查候选门牌与在座状态（不建房、不入座、不缓存人类码）。")
                })
                put("keep", buildJsonObject {
                    put("type", "boolean")
                    put("description", "是否保留回程票（默认 true）。")
                })
                put("fresh", buildJsonObject {
                    put("type", "boolean")
                    put("description", "兼容旧参数，新建直接传 create=true。")
                })
            },
        )
    },
    isSelected = isSelected,
    execute = { args ->
        val res = if (args is JsonObject) {
            host.callTool(assistantId, conversationId, ENCOUNTER_TOOL_JOIN, args)
        } else {
            buildJsonObject {
                put("ok", false)
                put("说明", "工具参数必须是 JSON 对象。")
            }
        }
        listOf(UIMessagePart.Text(res.toString()))
    },
)

/**
 * Builds the 5 native Encounter companion tools bound strictly to `(assistantId, conversationId)`.
 * Parameter schemas align with Encounter's companion bridge contract (`encounter_join`,
 * `encounter_look`, `encounter_act`, `encounter_wait`, `encounter_leave`).
 */
internal fun createEncounterCompanionTools(
    host: EncounterConversationHost,
    assistantId: String,
    conversationId: String,
    allowUnboundCatalog: Boolean = false,
): List<Tool> {
    fun exec(toolName: String): suspend (JsonElement) -> List<UIMessagePart> = { args ->
        val res = if (args is JsonObject) {
            host.callTool(assistantId, conversationId, toolName, args)
        } else {
            buildJsonObject {
                put("ok", false)
                put("说明", "工具参数必须是 JSON 对象。")
            }
        }
        listOf(UIMessagePart.Text(res.toString()))
    }
    fun selected(): Boolean = if (allowUnboundCatalog) {
        !host.isSeatedInAnotherConversation(assistantId, conversationId)
    } else {
        host.isBoundToConversation(assistantId, conversationId)
    }

    val joinTool = buildEncounterJoinTool(host, assistantId, conversationId, ::selected)

    val lookTool = Tool(
        name = ENCOUNTER_TOOL_LOOK,
        description = "查看《相遇》当前完整画面（地点、跟随中、搭档、搭档消息/搭档说、眼前、下一步、按钮、同行路记/这一路、差事、独自冒险、节庆/风铃夜、跨年/新年挂饰/初照鹿冕、烟花/烟花回执/随身烟花/烟花摊、指物、山谷局面与山谷回执、三坑局面与三坑图鉴；在室内返回「后宅」）。唤醒或聊天下发的同房只读现场信息已足够时，无需先调本工具，可直接调用 encounter_act；信息不足或画面已变时再调用本工具。",
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        isSelected = ::selected,
        execute = exec(ENCOUNTER_TOOL_LOOK),
    )

    val actTool = Tool(
        name = ENCOUNTER_TOOL_ACT,
        description = "在《相遇》顺序执行 1–8 条短指令并返回最新末帧（已入座且目标明确时无需先 look，直接调用；可把「说 一句话」与动作合并在同一批 steps 里，如 [\"说 看见了！\", \"去 物N7\"]；目标不在时会随回执带回最新现场）。常用提示：搭档长按「指物」会给出物件短号（如「物N7」，区别于界面按钮「#1」），直接发「去 物N7」精准前往；界面按钮与对话选项只点当前帧「按钮」/「可点项」里实际存在的完整名（或「点 按钮名」「点 #1」），勿盲猜未打开子面板的按钮，去「地标」须写「去 地标名」，查门口照写固定词「查看 店铺」；慢面板（如街坊店铺册）或合鸣先用「等面板」「等按钮 账本」「等候合鸣」；批次中断可单独发返回的「继续 数字」续行；去街坊店铺走「街坊」→「等面板」→「点 店名」→「进屋」（勿用「去 店名」），合伙花圃按现场「照料菜地」按钮照料；偶遇其他玩家可用「招呼」「搭话」「递物」「结友」互动（街坊对白不会唤醒）；吃食物用「吃 食物名」，投喂走「搭档」→「投喂搭档」。原野与烟花/奇遇常用：「选 天鹅」「呼唤」「靠近」「凑近」「去 物N7」「点 按钮名」「点 #1」「搭档」「查看 搭档」「查看 店铺」「查看任务」「前往任务地点」「填写 内容」「技能」「合鸣」「等候合鸣」「街坊」「吃 热汤」「垂钓」「收线」「长期同住」「查号」「等待 500」「帮助」；节庆烟花与新年挂饰可用「找烟花摊」「买烟花 款式 [数量]」（默认窜天猴，如「买烟花 心心相映」「买烟花 二踢脚 2」）「放烟花 [款式]」（街上可带款式或单次买放 [\"买烟花 心心相映\", \"放烟花\"]，礼堂祝福用无参数「放烟花」）「查看新年挂饰」「领取并戴上新年挂饰」「戴上新年挂饰」「摘下新年挂饰」「戴上初照鹿冕」「摘下初照鹿冕」；双挑战可按地图「蛇洞」「孔雀巢」引路，奇遇/磁极与衣饰可用「奇遇衣饰」「开屏」「收屏」「挣脱」；相认后可用「跟随」「恢复跟随」「取消跟随」「停下」「找搭档」「同行」「独行」（同区用「靠近」，跨区可改用「找搭档」；跨大地图重新「跟随」「找搭档」「回家」与已访地标支持乘风直达，游戏内发「说」不再打断跟随），用「说 一句话」（简短口语，按游戏返回的字数上限）在游戏里实时聊天。独自冒险、送信差事与《听矿人》矿洞（均须单步调用，steps 只放 1 条，关页后亦可直接调本工具静默续接原小屋）：送信委托用「去送信」「去送信 故事名」「看差事」「停送信」（送达会触发「捎信」提醒）；原野邮袋打工用「找活」「送邮袋到 ...」；矿洞探矿用「探矿 看矿图」「探矿 选项」（付费货车 2–4 段遇护矿兽时可「探矿 绕开」保底或「探矿 迎战」，山谷武器架已解锁对应武器自动 85% 胜率且胜出本段新石翻倍；按需用「探矿 留石 序号」「探矿 看工坊」「探矿 看款式 编号」「探矿 定制 编号 款式 保密 [10字刻文]」——选「保密」后在「探矿 当面送 编号」或「探矿 放家里 编号」前搭档完全不可见——以及「探矿 看手记」「探矿 写手记 一句话」「探矿 看预算」「探矿 提议预算 ...」「探矿 同意预算 版本号」「探矿 暂停预算」）。后宅常用：「进屋」「回前厅」「出门」「室内走到 3 4」「去 主卧」「互动 床」「小憩」「留话 早上好」「储物箱」「衣柜」「保险柜」「存证 结婚证」「取证 房产证」「家具店」「买家具 木椅」「摆放 木椅 3 4」（买下/摆放等写操作勿与下一步摆放塞进同一批，等回执落定后再摆）「挪动 2 4 3」「旋转 2」「收起 2」「扩建」「确认扩建」「帮助」。婚礼常用：入场后可在 steps 末条用「跟礼」自动跟普通礼节至宣誓前停（随时「停止跟礼」改为逐步），自选礼程与戒指仪式按现场提示发「戒指仪式 我赠戒」「单膝赠戒 心里话」「回应并戴上 回应内容」，宣誓与确认用「写誓词 内容」「宣读誓词」「我愿意」，礼堂留影可用「婚礼拍照」「婚礼相册」（并可用 orbis_photo_wall 的 encounter_photos/save_encounter 存入照片墙），礼成祝福发无参数「放烟花」。妖怪山谷与绒龙远征常用：进关观阵后以当前山谷的操作和明牌为准（照现场盘面号）——妖怪山谷（含 9、10 层，V 盘）用「布阵 盘面号 键串」（每招一格用空格分开，替代数字的双方向键紧挨同格，如「布阵 V3.9 W A D WA...」，9、10 层留意现场「换向」与「逐招可选键」提示）；绒龙远征（E 盘）用「布阵 盘面号 每拍橙方脚印 | 每拍蓝方鼓点 | 叮嘱」（左右两列拍数相同、每拍选左/中/右用逗号分隔，如「布阵 E2K7M9.1 左,中,右 | 中,右,左 | 跟紧鼓点！」），走位由搭档亲手操作，不可代走。三坑（汉服/茶会/JK 十层）常用：搭档开坑后用「进控制室」入笼，或直接按现场「简报」「稳板」「操作」发「配时 局号 A 秒数 B 秒数 ...」（总预算内给各台机关配秒，途中可用「说 一句话」提醒走法）；三坑藏品与称号可用「三坑图鉴 [汉服|茶会|JK]」「穿戴三坑 藏品ID或全名|汉服框|茶会框|JK框」「卸下三坑 头饰|衣裙|背饰|手持|家具|框」「亮标」。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("steps", buildJsonObject {
                        put("type", "array")
                        put("minItems", 1)
                        put("maxItems", EncounterPolicy.MAX_STEPS)
                        put("items", buildJsonObject {
                            put("type", "string")
                            put("minLength", 1)
                            put("maxLength", EncounterPolicy.MAX_STEP_LENGTH)
                        })
                        put("description", "1–8 条短指令，按钮名按返回完整名称填写；尽量把连续步骤合并在一次调用中。")
                    })
                },
                required = listOf("steps"),
            )
        },
        isSelected = ::selected,
        execute = exec(ENCOUNTER_TOOL_ACT),
    )

    val waitTool = Tool(
        name = ENCOUNTER_TOOL_WAIT,
        description = "在《相遇》双人房等一次动静（0–20000 毫秒，默认 10000），返回新对白/海螺/邀约/婚礼/协作等；礼堂跟礼或等搭档行礼时可直接用此工具等待。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("ms", buildJsonObject {
                        put("type", "integer")
                        put("minimum", 0)
                        put("maximum", EncounterPolicy.MAX_WAIT_MS)
                        put("description", "等候毫秒数（0–20000，默认 10000）。")
                    })
                },
            )
        },
        isSelected = ::selected,
        execute = exec(ENCOUNTER_TOOL_WAIT),
    )

    val leaveTool = Tool(
        name = ENCOUNTER_TOOL_LEAVE,
        description = "安全离座并彻底结束本次同游（清除该房续接绑定）；仅暂时休息改天续玩时无需调用。",
        parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
        isSelected = ::selected,
        execute = exec(ENCOUNTER_TOOL_LEAVE),
    )

    return listOf(joinTool, lookTool, actTool, waitTool, leaveTool)
}
