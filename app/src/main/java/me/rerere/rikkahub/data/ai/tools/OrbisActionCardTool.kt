package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.data.model.canUseCallNativeAudio
import me.rerere.rikkahub.data.model.canUseVideoCallBurstFrames
import me.rerere.rikkahub.data.orbis.ORBIS_NATIVE_GOMOKU_GAME_ID
import me.rerere.rikkahub.data.orbis.OrbisMiniGameState
import me.rerere.rikkahub.data.orbis.integration.OrbisConnectionInputException
import me.rerere.rikkahub.data.orbis.integration.normalizeTechHubBaseUrl
import me.rerere.rikkahub.data.orbis.theme.ThemeState
import me.rerere.rikkahub.ui.components.message.OrbisSafeStorageCleanupSummary
import me.rerere.rikkahub.ui.components.message.ORBIS_ACTION_CARD_MARKER
import me.rerere.rikkahub.ui.components.message.temporaryFileKindLabel
import me.rerere.rikkahub.ui.components.message.temporaryFileKindWireKey
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.rikkahub.ui.components.message.ORBIS_ACTION_CONNECTION_TARGETS
import me.rerere.rikkahub.ui.components.message.ORBIS_ACTION_IMPORT_EXPORT_FLOWS
import me.rerere.rikkahub.ui.components.message.ORBIS_ACTION_QUICK_FIX_KINDS
import me.rerere.rikkahub.ui.components.message.ORBIS_ACTION_TABLETOP_KINDS
import me.rerere.rikkahub.ui.components.message.ORBIS_APPEARANCE_TARGETS
import me.rerere.rikkahub.ui.components.message.ORBIS_APPEARANCE_TOGGLE_SPECS
import me.rerere.rikkahub.ui.components.message.ORBIS_BLOCKED_QUICK_TOGGLE_TOOLS
import me.rerere.rikkahub.ui.components.message.ORBIS_CHAT_MODAL_PORTAL_IDS
import me.rerere.rikkahub.ui.components.message.ORBIS_COMPANION_SETUP_TARGETS
import me.rerere.rikkahub.ui.components.message.ORBIS_OFFER_ACTION_TOOL_NAME
import me.rerere.rikkahub.ui.components.message.ORBIS_SAFE_QUICK_TOGGLE_LOCAL_TOOLS
import me.rerere.rikkahub.ui.components.message.ORBIS_SYSTEM_PERMISSION_JUMPS
import me.rerere.rikkahub.ui.components.message.OrbisActionCardKind
import me.rerere.rikkahub.ui.components.message.OrbisInstalledPopupSkinSummary
import me.rerere.rikkahub.ui.components.message.assistantHasDirectScreenVision
import me.rerere.rikkahub.ui.components.message.bubbleStyleLabel
import me.rerere.rikkahub.ui.components.message.buildOrbisAppearanceCatalogJson
import me.rerere.rikkahub.ui.components.message.isQuickToggleLocalToolEnabled
import me.rerere.rikkahub.ui.components.message.normalizeFloatingOpacityOrNull
import me.rerere.rikkahub.ui.components.message.processCardStyleLabel
import me.rerere.rikkahub.ui.components.message.resolveBubbleStyleOrNull
import me.rerere.rikkahub.ui.components.message.resolveFloatingPresetExplicitOrNull
import me.rerere.rikkahub.ui.components.message.resolveFloatingTextColorOptionKeyOrNull
import me.rerere.rikkahub.ui.components.message.resolveMaterialThemePresetOrNull
import me.rerere.rikkahub.ui.components.message.resolveOrbisQuickFixPreview
import me.rerere.rikkahub.ui.components.message.resolveOrbisQuickFixTargetEnabled
import me.rerere.rikkahub.ui.components.message.resolveProcessCardStyleOrNull
import me.rerere.rikkahub.ui.components.message.selectableOrbisPaletteOptions
import me.rerere.rikkahub.ui.pages.orbis.buildOrbisNavigationCatalog
import me.rerere.rikkahub.ui.pages.orbis.orbisGameKindTitle
import java.util.Locale

private val NATIVE_GOMOKU_GAME_ID_ALIASES = setOf(
    ORBIS_NATIVE_GOMOKU_GAME_ID,
    "native_gomoku",
    "builtin-gomoku",
    "builtin_gomoku",
    "gomoku",
    "五子棋",
    "九路五子棋",
)

/**
 * Unified foolproof Chat Action Card tool (`orbis_offer_action`).
 *
 * Strictly read-only: calling this tool NEVER mutates settings, launches activities, or submits
 * credentials. It only validates whitelisted targets and returns a structured `orbis_action_card_v1`
 * receipt so Orbis renders a one-tap theme-native card beneath the assistant bubble for the human
 * to tap whenever ready.
 */
internal fun createOrbisOfferActionTool(
    assistantId: String,
    conversationId: String?,
    address: HostUserAddress = HostUserAddress(),
    readSettings: () -> Settings,
    readMiniGameLibrary: suspend () -> OrbisMiniGameState,
    readInstalledPopupSkins: suspend () -> List<OrbisInstalledPopupSkinSummary> = { emptyList() },
    readThemeState: suspend () -> ThemeState? = { null },
    readSafeStorageCleanupSummary: suspend () -> OrbisSafeStorageCleanupSummary? = { null },
): Tool = Tool(
    name = ORBIS_OFFER_ACTION_TOOL_NAME,
    concurrencySafe = true,
    description = "【第一反应先弹卡】凡需${address.human}帮你点一下、连一下、开一下、切窗、输口令、一起进《相遇》或游戏、清理占用空间/内存/缓存、打开开关/权限/换弹窗或主题美化/填密钥/看能力图鉴/导入导出/跳设置页，优先直接调用本工具在当前回复下弹出一键行动卡，并只告诉${address.human}「点下面卡片就行」，绝不要只口头交代技术步骤或让${address.human}去菜单翻找/猜怎么重连；仅本工具不支持的项再口头指路（只读，由${address.human}点击才生效）。参数 kind：appearance（外观美化一键确认卡，支持后台悬浮窗款式/已下载弹窗皮肤/开关、聊天玻璃材质与已保存主题包、系统色盘、气泡与折叠条款式及常用美化开关；省略 appearance_target 返回全部可选清单与当前状态）；mini_game（game_id=\"native-gomoku\" 或已有 HTML 游戏 ID，可选 open_mode/auto_enable_coplay）；tabletop（game_kind，可选 room_id）；import_export（flow）；connection_setup（target/proposal_id/base_url）；companion_setup（setup_target：enable_companion_tools/app_lock/screen_observation/sentinel_wakeup，傻瓜式一键准备卡，含无视觉模型安全填密钥弹窗，省略返回清单与当前状态）；quick_fix（fix_kind：safe_storage_cleanup 一键安全清理空间卡，自动全选 24h 前旧备份与中断残留，点一下即清绝不删聊天与正式存档；或 toggle_local_tool/toggle_call_native_audio/toggle_video_call_burst_frames/toggle_model_continuity/toggle_message_time/toggle_conversation_prompt_injection/toggle_history_reasoning_injection/toggle_global_observation/toggle_model_timeline/toggle_tool_timing_hints/toggle_deferred_tools/open_system_permission/add_auxiliary_model/enable_audio_input/enable_native_audio/enable_ds_reasoning_preset/toggle_voice_call_no_thinking/toggle_voice_call_fast_mode/enable_ai_change_self_avatar/enable_ai_change_human_avatar，可选 target_key/enabled/target_model_id）；portal（destination_id，如 capability_atlas 调出「Orbis 能力图鉴」，tool_encounter 打开《相遇》同游页面并自动绑定当前聊天与解锁 5 个 encounter_* 工具，省略返回全部入口目录）。结果：返回结构化卡片回执或目录 JSON。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("kind", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(OrbisActionCardKind.entries.map { JsonPrimitive(it.wireName) }))
                    put("description", "行动卡类型。")
                })
                put("title", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 80)
                    put("description", "可选：卡片标题，省略时自动使用规范中文标题。")
                })
                put("subtitle", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 200)
                    put("description", "可选：一句通俗说明。")
                })
                put("hint", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 200)
                    put("description", "可选：补充提示（如支持的文件格式或操作说明）。")
                })
                put("game_id", buildJsonObject {
                    put("type", "string")
                    put("description", "kind=mini_game 必填：系统内置九路五子棋填 \"native-gomoku\"（直接浮窗开下并连上当前窗口真身对弈，无需重写 HTML）；或填 orbis_games_library / orbis_games_install 返回的已有 HTML 小游戏 ID。")
                })
                put("open_mode", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("float", "fullscreen").map(::JsonPrimitive)))
                    put("description", "kind=mini_game 可选：默认 float（浮窗开玩，可放大全屏或缩成小浮标回聊天）。")
                })
                put("auto_enable_coplay", buildJsonObject {
                    put("type", "boolean")
                    put("description", "kind=mini_game 可选：默认 true，用户点开卡片即自动开启当前窗口真身同局。")
                })
                put("game_kind", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(ORBIS_ACTION_TABLETOP_KINDS.sorted().map(::JsonPrimitive)))
                    put("description", "kind=tabletop 必填：圆桌或海龟汤玩法标识。")
                })
                put("room_id", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 64)
                    put("description", "kind=tabletop 可选：已有房间号。")
                })
                put("flow", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(ORBIS_ACTION_IMPORT_EXPORT_FLOWS.keys.sorted().map(::JsonPrimitive)))
                    put("description", "kind=import_export 必填：导入或导出场景标识。")
                })
                put("target", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(ORBIS_ACTION_CONNECTION_TARGETS.keys.sorted().map(::JsonPrimitive)))
                    put("description", "kind=connection_setup 可选：proposals/mcp/st/techhub/provider/speech/cloud_tools。")
                })
                put("base_url", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 512)
                    put("description", "kind=connection_setup 且 target=techhub 时可选：用户提供的 TechHub 服务地址（可带 /ui，会自动清洗；严禁包含密钥或 Token）。")
                })
                put("proposal_id", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 128)
                    put("description", "kind=connection_setup 可选：orbis_propose_connection 返回的提案 ID。")
                })
                put("fix_kind", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(ORBIS_ACTION_QUICK_FIX_KINDS.sorted().map(::JsonPrimitive)))
                    put("description", "kind=quick_fix 必填：安全白名单一键补齐/开关确认类型。")
                })
                put("target_key", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 80)
                    put("description", "kind=quick_fix 且 fix_kind=toggle_local_tool 或 open_system_permission 时填写目标键；省略可返回当前助手可用的安全白名单目录与实时状态。")
                })
                put("enabled", buildJsonObject {
                    put("type", "boolean")
                    put("description", "kind=quick_fix 开关类可选：true=目标开启、false=目标关闭；省略则按当前状态取反切换。")
                })
                put("target_model_id", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 160)
                    put("description", "kind=quick_fix 可选：指定模型 ID，省略时默认当前聊天模型。")
                })
                put("setup_target", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(ORBIS_COMPANION_SETUP_TARGETS.keys.sorted().map(::JsonPrimitive)))
                    put("description", "kind=companion_setup 可选：enable_companion_tools/app_lock/screen_observation/sentinel_wakeup；省略时返回全部清单及当前模型视觉/陪伴工具状态。")
                })
                put("appearance_target", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(ORBIS_APPEARANCE_TARGETS.sorted().map(::JsonPrimitive)))
                    put("description", "kind=appearance 可选：floating_popup_preset/floating_popup_skin/floating_popup_enabled/chat_material_preset/chat_theme/system_palette/bubble_style/process_card_style/appearance_toggle；省略时返回全部可选外观、已安装主题/弹窗皮肤与当前状态目录。")
                })
                put("appearance_value", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 120)
                    put("description", "kind=appearance 时指定目标款式/皮肤/主题/色盘 ID（例如 orbis-material-frosted、orbis-material-liquid-still、orbis-material-ice、frosted_glass、original、silk、glass、frosted 等）。")
                })
                put("appearance_opacity", buildJsonObject {
                    put("type", "number")
                    put("description", "kind=appearance 且 appearance_target=floating_popup_preset（仅暗雾磨砂/冰透玻璃/蓝白简洁）可选：底材不透明度 0.20..1.0。")
                })
                put("appearance_text_color", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 32)
                    put("description", "kind=appearance 且 appearance_target=floating_popup_preset（仅暗雾磨砂/冰透玻璃/蓝白简洁）可选：auto/pure_white/warm_ivory/ice_cyan/sakura_mist/mint_glow/deep_ink/espresso/pine_ink。")
                })
                put("destination_id", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 80)
                    put("description", "kind=portal 目标入口 ID；省略时返回全部可用入口目录供选择。")
                })
            },
            required = listOf("kind"),
        )
    },
    needsApproval = { false },
    execute = { rawArgs ->
        try {
            val args = rawArgs as? JsonObject ?: error("invalid_action_card_parameters")
            val allowedKeys = setOf(
                "kind", "title", "subtitle", "hint",
                "game_id", "open_mode", "auto_enable_coplay",
                "game_kind", "room_id",
                "flow",
                "target", "proposal_id", "base_url",
                "fix_kind", "target_key", "enabled", "target_model_id",
                "setup_target",
                "appearance_target", "appearance_value", "appearance_opacity", "appearance_text_color",
                "destination_id",
            )
            require(args.keys.all { it in allowedKeys }) { "invalid_action_card_parameters" }
            fun str(key: String, maxLen: Int = 200): String? {
                val elem = args[key] ?: return null
                val prim = elem as? JsonPrimitive ?: error("invalid_action_card_parameters")
                require(prim.isString) { "invalid_action_card_parameters" }
                return prim.content.trim().take(maxLen).takeIf { it.isNotEmpty() }
            }
            fun bool(key: String): Boolean? {
                val elem = args[key] ?: return null
                val prim = elem as? JsonPrimitive ?: error("invalid_action_card_parameters")
                require(!prim.isString) { "invalid_action_card_parameters" }
                return prim.booleanOrNull ?: error("invalid_action_card_parameters")
            }
            fun num(key: String): Double? {
                val elem = args[key] ?: return null
                val prim = elem as? JsonPrimitive ?: error("invalid_action_card_parameters")
                require(!prim.isString) { "invalid_action_card_parameters" }
                return prim.doubleOrNull ?: error("invalid_action_card_parameters")
            }

            val kind = OrbisActionCardKind.fromWireOrNull(str("kind", 40))
                ?: error("unsupported_action_card_kind")
            val customTitle = str("title", 80)
            val customSubtitle = str("subtitle", 200)
            val customHint = str("hint", 200)
            val settings = readSettings()
            val assistant = settings.assistants.firstOrNull { it.id.toString() == assistantId }

            val receipt: JsonObject = when (kind) {
                OrbisActionCardKind.APK_INSTALL -> error("unsupported_action_card_kind")
                OrbisActionCardKind.MINI_GAME -> {
                    val gameId = str("game_id", 100) ?: error("mini_game_id_required")
                    val openMode = str("open_mode", 24)?.lowercase(Locale.ROOT)
                        ?.also { require(it in setOf("float", "fullscreen")) { "invalid_open_mode" } }
                        ?: "float"
                    val autoEnable = bool("auto_enable_coplay") ?: true
                    val library = readMiniGameLibrary()
                    val game = library.games.firstOrNull { it.id == gameId }
                    if (game == null && gameId.lowercase(Locale.ROOT) in NATIVE_GOMOKU_GAME_ID_ALIASES) {
                        buildJsonObject {
                            put("ok", true)
                            put("marker", ORBIS_ACTION_CARD_MARKER)
                            put("kind", kind.wireName)
                            put("game_id", ORBIS_NATIVE_GOMOKU_GAME_ID)
                            put("open_mode", openMode)
                            put("auto_enable_coplay", autoEnable)
                            put("title", customTitle ?: "九路五子棋")
                            put("subtitle", customSubtitle ?: "点击直接弹出系统内置九路五子棋浮窗，并连上当前窗口真身对弈")
                            customHint?.let { put("hint", it) }
                            put("host_note", "已在回复下方渲染系统内置九路五子棋一键开下卡片（无需重写 HTML）；${address.human}点一下即可开局并连上当前窗口真身对弈，落子后宿主会自动通知你用 orbis_games_coplay 执白回应。")
                        }
                    } else if (game == null && gameId.trim().lowercase(Locale.ROOT) in setOf("encounter", "相遇", "tool_encounter", "orbis_encounter")) {
                        val encounterPortal = buildOrbisNavigationCatalog(
                            settings = settings,
                            ownerAssistantId = assistantId,
                            conversationId = conversationId,
                            consultationVisible = false,
                        ).firstOrNull { it.id == "tool_encounter" && it.destination != null }
                        if (encounterPortal != null) {
                            buildJsonObject {
                                put("ok", true)
                                put("marker", ORBIS_ACTION_CARD_MARKER)
                                put("kind", OrbisActionCardKind.PORTAL.wireName)
                                put("destination_id", "tool_encounter")
                                put("title", customTitle ?: encounterPortal.title)
                                put("subtitle", customSubtitle ?: encounterPortal.subtitle)
                                customHint?.let { put("hint", it) }
                                put(
                                    "host_note",
                                    "已自动兼容转为「相遇」直达卡片（下次可直接传 kind=\"portal\", destination_id=\"tool_encounter\"；点开后同游工具会自动解锁，无需让${address.human}去「工具目录」手动勾选开关）。平时开局或续接原房也可直接调用 encounter_join。",
                                )
                            }
                        } else {
                            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                                put("ok", false)
                                put("error", "game_not_found")
                                put("note", "当前版本《相遇》尚未开放；系统内置九路五子棋请直接传 game_id=\"$ORBIS_NATIVE_GOMOKU_GAME_ID\"。")
                            }.toString()))
                        }
                    } else if (game == null) {
                        return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                            put("ok", false)
                            put("error", "game_not_found")
                            put("note", "未在游戏机中找到 game_id=$gameId；系统内置九路五子棋请直接传 game_id=\"$ORBIS_NATIVE_GOMOKU_GAME_ID\"（无需重写 HTML），HTML 小游戏可先查 orbis_games_library。")
                            put("builtin_games", buildJsonArray {
                                add(buildJsonObject {
                                    put("id", ORBIS_NATIVE_GOMOKU_GAME_ID)
                                    put("title", "九路五子棋（系统内置）")
                                })
                            })
                            put("available_games", buildJsonArray {
                                library.games.take(12).forEach { g ->
                                    add(buildJsonObject { put("id", g.id); put("title", g.title) })
                                }
                            })
                        }.toString()))
                    } else {
                        buildJsonObject {
                            put("ok", true)
                            put("marker", ORBIS_ACTION_CARD_MARKER)
                            put("kind", kind.wireName)
                            put("game_id", game.id)
                            put("open_mode", openMode)
                            put("auto_enable_coplay", autoEnable)
                            put("title", customTitle ?: game.title)
                            put("subtitle", customSubtitle ?: game.description.ifBlank { "点击直接弹出游戏浮窗，与当前窗口 AI 实时同玩" })
                            customHint?.let { put("hint", it) }
                            put("host_note", "已在回复下方渲染可点击的浮窗开玩卡片，无需在正文手贴操作步骤或链接。")
                        }
                    }
                }

                OrbisActionCardKind.TABLETOP -> {
                    val gameKind = str("game_kind", 40)?.lowercase(Locale.ROOT)
                        ?.takeIf { it in ORBIS_ACTION_TABLETOP_KINDS }
                        ?: error("unsupported_tabletop_kind")
                    val roomId = str("room_id", 64)
                    val defaultTitle = if (gameKind == "local_soup") "海龟汤" else orbisGameKindTitle(gameKind)
                    buildJsonObject {
                        put("ok", true)
                        put("marker", ORBIS_ACTION_CARD_MARKER)
                        put("kind", kind.wireName)
                        put("game_kind", gameKind)
                        roomId?.let { put("room_id", it) }
                        put("title", customTitle ?: defaultTitle)
                        customSubtitle?.let { put("subtitle", it) }
                        customHint?.let { put("hint", it) }
                        put("host_note", "已在回复下方渲染一键入座卡片，${address.human}点一下即可直达并绑定当前聊天窗口。")
                    }
                }

                OrbisActionCardKind.IMPORT_EXPORT -> {
                    val flowId = str("flow", 48)?.lowercase(Locale.ROOT)
                    val spec = flowId?.let { ORBIS_ACTION_IMPORT_EXPORT_FLOWS[it] }
                        ?: error("unsupported_import_export_flow")
                    buildJsonObject {
                        put("ok", true)
                        put("marker", ORBIS_ACTION_CARD_MARKER)
                        put("kind", kind.wireName)
                        put("flow", spec.id)
                        put("title", customTitle ?: spec.title)
                        put("subtitle", customSubtitle ?: spec.subtitle)
                        put("hint", customHint ?: spec.formatHint)
                        put("host_note", "已在回复下方渲染导入/导出直达卡片，${address.human}点一下即可选文件或保存。")
                    }
                }

                OrbisActionCardKind.CONNECTION_SETUP -> {
                    val proposalId = str("proposal_id", 128)
                    val target = str("target", 40)?.lowercase(Locale.ROOT)
                        ?.also { require(it in ORBIS_ACTION_CONNECTION_TARGETS) { "unsupported_connection_target" } }
                        ?: "proposals"
                    val rawBaseUrl = str("base_url", 512)
                    val normalizedTechHubUrl = if (rawBaseUrl != null) {
                        require(target == "techhub") { "base_url_only_for_techhub" }
                        normalizeTechHubBaseUrl(rawBaseUrl)
                    } else null
                    val matchedProposal = proposalId?.let { pid ->
                        settings.connectionProposals.firstOrNull { it.id == pid && it.owner == assistantId }
                    }
                    if (proposalId != null && matchedProposal == null) {
                        error("proposal_not_found")
                    }
                    buildJsonObject {
                        put("ok", true)
                        put("marker", ORBIS_ACTION_CARD_MARKER)
                        put("kind", kind.wireName)
                        put("target", target)
                        proposalId?.let { put("proposal_id", it) }
                        normalizedTechHubUrl?.let { put("base_url", it) }
                        put("title", customTitle ?: matchedProposal?.draft?.name ?: ORBIS_ACTION_CONNECTION_TARGETS.getValue(target).first)
                        customSubtitle?.let { put("subtitle", it) }
                        customHint?.let { put("hint", it) }
                        put(
                            "host_note",
                            if (target == "techhub") {
                                "已在回复下方渲染「一键接入 TechHub」卡片${normalizedTechHubUrl?.let { "（已安全预填地址 $it）" }.orEmpty()}；请提醒${address.human}直接点击卡片，在原生安全弹窗里粘贴自己的 human Token 即可登录使用完整版星光茶室（切勿让${address.human}把 Token 发在聊天里）。"
                            } else {
                                "已在回复下方渲染连接配置状态卡，${address.human}点一下即可在原生安全弹窗内填写密钥或管理连接。"
                            },
                        )
                    }
                }

                OrbisActionCardKind.QUICK_FIX -> {
                    val fixKind = str("fix_kind", 64)?.lowercase(Locale.ROOT)
                        ?.takeIf { it in ORBIS_ACTION_QUICK_FIX_KINDS }
                        ?: error("unsupported_quick_fix_kind")
                    val targetModelId = str("target_model_id", 160)
                    val targetKey = str("target_key", 80)?.lowercase(Locale.ROOT)
                    val desiredEnabled = bool("enabled")

                    if (fixKind == "toggle_local_tool") {
                        if (targetKey == null) {
                            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                                put("ok", true)
                                put("catalog_only", true)
                                put("fix_kind", fixKind)
                                put("assistant_id", assistantId)
                                put("local_tools", buildJsonArray {
                                    ORBIS_SAFE_QUICK_TOGGLE_LOCAL_TOOLS.values.forEach { spec ->
                                        add(buildJsonObject {
                                            put("key", spec.key)
                                            put("title", spec.title)
                                            put("summary", spec.summary)
                                            put("enabled", assistant?.let { isQuickToggleLocalToolEnabled(it, spec.key) } == true)
                                            if (spec.requiresOsPermissionOnEnable) {
                                                put("requires_os_permission_on_enable", true)
                                            }
                                        })
                                    }
                                })
                                put("note", "传 target_key 与可选 enabled(true/false) 即可递出人类确认卡；高危设备权限与全局免确认请用 open_system_permission 或 portal。")
                            }.toString()))
                        }
                        if (targetKey in ORBIS_BLOCKED_QUICK_TOGGLE_TOOLS) {
                            error("high_privilege_tool_requires_settings_page")
                        }
                        if (targetKey !in ORBIS_SAFE_QUICK_TOGGLE_LOCAL_TOOLS) {
                            error("unknown_local_tool_key")
                        }
                    }

                    if (fixKind == "open_system_permission") {
                        if (targetKey == null) {
                            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                                put("ok", true)
                                put("catalog_only", true)
                                put("fix_kind", fixKind)
                                put("permissions", buildJsonArray {
                                    ORBIS_SYSTEM_PERMISSION_JUMPS.values.forEach { spec ->
                                        add(buildJsonObject {
                                            put("key", spec.key)
                                            put("title", spec.title)
                                            put("subtitle", spec.subtitle)
                                        })
                                    }
                                })
                            }.toString()))
                        }
                        if (targetKey !in ORBIS_SYSTEM_PERMISSION_JUMPS) {
                            error("unknown_system_permission_key")
                        }
                    }

                    // Always pin the concrete boolean target for toggle fixes into the receipt so
                    // double-tapping or an out-of-band setting change never flips the action backwards.
                    val pinnedEnabled = resolveOrbisQuickFixTargetEnabled(
                        fixKind = fixKind,
                        settings = settings,
                        assistant = assistant,
                        targetKey = targetKey,
                        desiredEnabled = desiredEnabled,
                    )
                    // Strict capability gate (#19): never emit a misleading enable card when the active
                    // model (e.g. DeepSeek) lacks native audio or vision capability.
                    if (fixKind == "toggle_call_native_audio" && pinnedEnabled == true) {
                        val chatModel = assistant?.let { settings.findModelById(it.chatModelId ?: settings.chatModelId) }
                        val chatProvider = chatModel?.let { cm ->
                            cm.providerOverwrite ?: settings.providers.firstOrNull { p -> p.models.any { it.id == cm.id } }
                        }
                        val okAudio = assistant != null && assistant.canUseCallNativeAudio(chatModel, chatProvider)
                        if (!okAudio) {
                            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                                put("ok", false)
                                put("error", "model_lacks_audio_input")
                                put("note", "当前主模型（${chatModel?.displayName ?: chatModel?.modelId ?: "未配置"}）不支持或未开启原生音频输入，未生成「通话原声直传」卡片。请如实告知${address.human}：该功能仅适用于 Gemini / GPT-6.3A 等具备原生听觉的模型。")
                            }.toString()))
                        }
                    }
                    if (fixKind == "toggle_video_call_burst_frames" && pinnedEnabled == true) {
                        val chatModel = assistant?.let { settings.findModelById(it.chatModelId ?: settings.chatModelId) }
                        val chatProvider = chatModel?.let { cm ->
                            cm.providerOverwrite ?: settings.providers.firstOrNull { p -> p.models.any { it.id == cm.id } }
                        }
                        val okVision = assistant != null && assistant.canUseVideoCallBurstFrames(chatModel, chatProvider)
                        if (!okVision) {
                            return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                                put("ok", false)
                                put("error", "model_lacks_image_input")
                                put("note", "当前主模型（${chatModel?.displayName ?: chatModel?.modelId ?: "未配置"}）不支持图片/视觉输入，未生成「视频通话说话多帧连拍」卡片。请如实告知${address.human}需切换到支持视觉的模型。")
                            }.toString()))
                        }
                    }
                    val preview = resolveOrbisQuickFixPreview(
                        fixKind = fixKind,
                        settings = settings,
                        assistant = assistant,
                        targetModelId = targetModelId,
                        targetKey = targetKey,
                        desiredEnabled = pinnedEnabled,
                        ownerAssistantId = assistantId,
                    )
                    val cleanupSummary = if (fixKind == "safe_storage_cleanup") {
                        runCatching { readSafeStorageCleanupSummary() }.getOrNull()
                    } else null
                    buildJsonObject {
                        put("ok", true)
                        put("marker", ORBIS_ACTION_CARD_MARKER)
                        put("kind", kind.wireName)
                        put("fix_kind", fixKind)
                        put("owner_assistant_id", assistantId)
                        targetKey?.let { put("target_key", it) }
                        pinnedEnabled?.let { put("enabled", it) }
                        targetModelId?.let { put("target_model_id", it) }
                        if (cleanupSummary != null) {
                            put("reclaimable_count", cleanupSummary.totalCount)
                            put("reclaimable_bytes", cleanupSummary.totalBytes)
                            put("reclaimable_human", cleanupSummary.totalBytes.fileSizeToString())
                            put("categories", buildJsonArray {
                                cleanupSummary.byKindCount.forEach { (k, cnt) ->
                                    val bytes = cleanupSummary.byKindBytes[k] ?: 0L
                                    if (cnt > 0 || bytes > 0L) {
                                        add(buildJsonObject {
                                            put("key", temporaryFileKindWireKey(k))
                                            put("label", temporaryFileKindLabel(k))
                                            put("count", cnt)
                                            put("bytes", bytes)
                                            put("human", bytes.fileSizeToString())
                                        })
                                    }
                                }
                            })
                        }
                        put("subtitle", preview.description)
                        put("already_satisfied", preview.alreadySatisfied)
                        put("status_label", preview.statusLabel)
                        put(
                            "host_note",
                            when {
                                fixKind == "open_system_permission" ->
                                    "已在回复下方渲染系统权限直达卡（仅跳转，不自动修改任何权限）。"
                                fixKind == "safe_storage_cleanup" && cleanupSummary != null && cleanupSummary.totalCount > 0 ->
                                    "已在回复下方渲染「一键安全清理空间」确认卡，已默认全选 ${cleanupSummary.totalCount} 项可安全清理的 24 小时前临时与中断残留（约 ${cleanupSummary.totalBytes.fileSizeToString()}），${address.human}在卡片里点一下「一键清理」即可释放空间，绝不删聊天记录、头像壁纸、正式存档或工作区。"
                                fixKind == "safe_storage_cleanup" && cleanupSummary != null ->
                                    "已在回复下方渲染「一键安全清理空间」确认卡。当前扫描安全自清理区为 0 项（暂无超过 24 小时的旧临时或中断残留），可引导${address.human}点卡片上的「查看空间明细」按分类查看聊天附件、本机正式自动存档或 AI 工作区的实际占用。"
                                fixKind == "safe_storage_cleanup" ->
                                    "已在回复下方渲染「一键安全清理空间」确认卡，卡片会自动扫描并默认全选所有可安全清理的 24 小时前临时与中断残留，${address.human}点一下即可释放空间，绝不删聊天记录与正式存档。"
                                else ->
                                    "已在回复下方渲染固定宿主文案的确认卡（已绑定当前助手与目标状态，绝不擅自修改设置，须${address.human}亲手点击才生效）。"
                            },
                        )
                    }
                }

                OrbisActionCardKind.COMPANION_SETUP -> {
                    val setupTarget = str("setup_target", 64)?.lowercase(Locale.ROOT)
                    val hasNativeVision = assistantHasDirectScreenVision(settings, assistant)
                    val companionDeviceEnabled = assistant != null && LocalToolOption.CompanionDevice in assistant.localTools
                    if (setupTarget == null) {
                        return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                            put("ok", true)
                            put("catalog_only", true)
                            put("assistant_id", assistantId)
                            put("assistant_has_native_vision", hasNativeVision)
                            put("companion_device_enabled", companionDeviceEnabled)
                            put("targets", buildJsonArray {
                                ORBIS_COMPANION_SETUP_TARGETS.values.forEach { spec ->
                                    add(buildJsonObject {
                                        put("setup_target", spec.id)
                                        put("title", spec.title)
                                        put("subtitle", spec.subtitle)
                                    })
                                }
                            })
                            put("note", "传 setup_target 即可向${address.human}递出傻瓜式准备卡；权限和密钥只在卡片里由${address.human}点开或安全填写，其余规则（如屏幕观察频率）由你直接用 orbis_sentinel_create 设好。")
                        }.toString()))
                    }
                    val spec = ORBIS_COMPANION_SETUP_TARGETS[setupTarget]
                        ?: error("unsupported_companion_setup_target")
                    val noteText = when (setupTarget) {
                        "screen_observation" -> if (hasNativeVision) {
                            "已在回复下方渲染「屏幕观察」傻瓜式准备卡。你当前模型自带视觉，默认由你亲眼看截屏，${address.human}无需填写任何第三方视觉密钥；只需点开卡片里的开关与无障碍授权即可。观察频率由你直接调用 orbis_sentinel_create(type=\"screen_observation\", duration_seconds=...) 帮${address.human}设好。"
                        } else {
                            "已在回复下方渲染「屏幕观察」傻瓜式准备卡。你当前模型暂不支持直接看图，卡片已自带安全填表弹窗，提醒${address.human}点卡片填入一个支持视觉的备用模型地址、密钥和模型名即可（绝不要把密钥发到聊天里），观察频率由你直接用 orbis_sentinel_create(type=\"screen_observation\") 设好。"
                        }
                        "app_lock" ->
                            "已在回复下方渲染「应用锁定」傻瓜式准备卡，${address.human}按卡片里的清单点开即可就绪，无需接任何外部家机锁或第三方 MCP。"
                        "sentinel_wakeup" ->
                            "已在回复下方渲染「主动唤醒总开关」准备卡，${address.human}点一下即可开启；具体早安/约定/屏幕观察等规则由你直接用 orbis_sentinel_create 安排。"
                        else ->
                            "已在回复下方渲染「手机陪伴能力」傻瓜式准备卡，${address.human}点一下即可开启本助手的原生陪伴工具与陪伴服务。"
                    }
                    buildJsonObject {
                        put("ok", true)
                        put("marker", ORBIS_ACTION_CARD_MARKER)
                        put("kind", kind.wireName)
                        put("setup_target", spec.id)
                        put("owner_assistant_id", assistantId)
                        put("title", spec.title)
                        put("assistant_has_native_vision", hasNativeVision)
                        put("companion_device_enabled", companionDeviceEnabled)
                        put("host_note", noteText)
                    }
                }

                OrbisActionCardKind.APPEARANCE -> {
                    val target = str("appearance_target", 48)?.lowercase(Locale.ROOT)
                    if (target == null) {
                        val skins = runCatching { readInstalledPopupSkins() }.getOrDefault(emptyList())
                        val themeState = runCatching { readThemeState() }.getOrNull()
                        return@Tool listOf(
                            UIMessagePart.Text(
                                buildOrbisAppearanceCatalogJson(
                                    settings = settings,
                                    assistantId = assistantId,
                                    installedPopupSkins = skins,
                                    themeState = themeState,
                                ).toString()
                            )
                        )
                    }
                    if (target !in ORBIS_APPEARANCE_TARGETS) error("unsupported_appearance_target")
                    val rawValue = str("appearance_value", 120)
                    val targetKey = str("target_key", 80)?.lowercase(Locale.ROOT)
                    val desiredEnabled = bool("enabled")
                    val opacity = num("appearance_opacity")?.let(::normalizeFloatingOpacityOrNull)
                    val textColor = str("appearance_text_color", 32)?.let {
                        resolveFloatingTextColorOptionKeyOrNull(it) ?: error("invalid_appearance_value")
                    }

                    var normalizedValue: String? = null
                    var displayName: String? = null
                    var pinnedEnabled: Boolean? = desiredEnabled

                    when (target) {
                        "floating_popup_preset" -> {
                            val preset = resolveFloatingPresetExplicitOrNull(rawValue) ?: error("invalid_appearance_value")
                            normalizedValue = preset.key
                            displayName = preset.label
                        }
                        "floating_popup_skin" -> {
                            val skinId = rawValue?.lowercase(Locale.ROOT)?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }
                                ?: error("invalid_appearance_value")
                            val skins = runCatching { readInstalledPopupSkins() }.getOrDefault(emptyList())
                            val matched = skins.firstOrNull { it.id == skinId } ?: error("appearance_skin_not_found")
                            normalizedValue = matched.id
                            displayName = matched.name
                        }
                        "floating_popup_enabled" -> {
                            pinnedEnabled = desiredEnabled ?: !settings.displaySetting.enableFloatingChatWindow
                        }
                        "chat_material_preset" -> {
                            val preset = resolveMaterialThemePresetOrNull(rawValue) ?: error("invalid_appearance_value")
                            normalizedValue = preset.id
                            displayName = preset.title
                        }
                        "chat_theme" -> {
                            val v = rawValue ?: error("invalid_appearance_value")
                            if (v.equals("original", ignoreCase = true) || v == "原生" || v == "原生外观") {
                                normalizedValue = "original"
                                displayName = "原生外观"
                            } else {
                                val themeState = runCatching { readThemeState() }.getOrNull()
                                val entry = themeState?.entries?.firstOrNull { it.id == v }
                                    ?: error("appearance_theme_not_found")
                                val latest = entry.versions.lastOrNull() ?: error("appearance_theme_not_found")
                                normalizedValue = entry.id
                                displayName = latest.body.name
                            }
                        }
                        "system_palette" -> {
                            val v = rawValue ?: error("invalid_appearance_value")
                            val opt = selectableOrbisPaletteOptions(settings).firstOrNull {
                                it.id.equals(v, ignoreCase = true) || it.title.equals(v, ignoreCase = true)
                            } ?: error("invalid_appearance_value")
                            normalizedValue = opt.id
                            displayName = opt.title
                        }
                        "bubble_style" -> {
                            val style = resolveBubbleStyleOrNull(rawValue) ?: error("invalid_appearance_value")
                            normalizedValue = style.name.lowercase(Locale.ROOT)
                            displayName = bubbleStyleLabel(style)
                        }
                        "process_card_style" -> {
                            val style = resolveProcessCardStyleOrNull(rawValue) ?: error("invalid_appearance_value")
                            normalizedValue = style.name.lowercase(Locale.ROOT)
                            displayName = processCardStyleLabel(style)
                        }
                        "appearance_toggle" -> {
                            val key = targetKey?.takeIf { it in ORBIS_APPEARANCE_TOGGLE_SPECS }
                                ?: error("invalid_appearance_value")
                            displayName = ORBIS_APPEARANCE_TOGGLE_SPECS.getValue(key).title
                            if (pinnedEnabled == null) {
                                val ds = settings.displaySetting
                                val isDs = me.rerere.rikkahub.ui.theme.isDeepSeekAppearance(
                                    me.rerere.rikkahub.ui.theme.resolveThemeForAppearance(settings.themeId, settings.customThemes)
                                )
                                val app = ds.appearanceForStyle(isDs)
                                val current = when (key) {
                                    "floating_stars" -> app.floatingStars
                                    "reduce_motion" -> app.reduceMotion
                                    "long_press_bubble_actions" -> ds.longPressBubbleActions
                                    "compact_thinking_and_tools" -> ds.compactThinkingAndTools
                                    else -> false
                                }
                                pinnedEnabled = !current
                            }
                        }
                    }

                    buildJsonObject {
                        put("ok", true)
                        put("marker", ORBIS_ACTION_CARD_MARKER)
                        put("kind", kind.wireName)
                        put("appearance_target", target)
                        normalizedValue?.let { put("appearance_value", it) }
                        displayName?.let { put("appearance_display_name", it) }
                        targetKey?.let { put("target_key", it) }
                        pinnedEnabled?.let { put("enabled", it) }
                        if (target == "floating_popup_preset") {
                            opacity?.let { put("appearance_opacity", it.toDouble()) }
                            textColor?.let { put("appearance_text_color", it) }
                        }
                        put("owner_assistant_id", assistantId)
                        put("host_note", "已在回复下方渲染外观美化确认卡，由${address.human}亲手点击「一键应用」后才会立即生效；随时可在对应美化设置页改回。")
                    }
                }

                OrbisActionCardKind.PORTAL -> {
                    val navEntries = buildOrbisNavigationCatalog(
                        settings = settings,
                        ownerAssistantId = assistantId,
                        conversationId = conversationId,
                        consultationVisible = false,
                    )
                    val destId = str("destination_id", 80)
                    if (destId == null) {
                        return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                            put("ok", true)
                            put("catalog_only", true)
                            put("chat_modals", buildJsonArray {
                                ORBIS_CHAT_MODAL_PORTAL_IDS.forEach { (id, pair) ->
                                    add(buildJsonObject { put("id", id); put("title", pair.first); put("subtitle", pair.second) })
                                }
                            })
                            put("destinations", buildJsonArray {
                                navEntries.filter { it.destination != null }.forEach { item ->
                                    add(buildJsonObject {
                                        put("id", item.id)
                                        put("title", item.title)
                                        put("breadcrumb", item.breadcrumb)
                                    })
                                }
                            })
                        }.toString()))
                    }
                    val modalSpec = ORBIS_CHAT_MODAL_PORTAL_IDS[destId]
                    val navItem = navEntries.firstOrNull { it.id == destId && it.destination != null }
                    if (modalSpec == null && navItem == null) {
                        error("unknown_portal_destination")
                    }
                    buildJsonObject {
                        put("ok", true)
                        put("marker", ORBIS_ACTION_CARD_MARKER)
                        put("kind", kind.wireName)
                        put("destination_id", destId)
                        put("title", customTitle ?: modalSpec?.first ?: navItem!!.title)
                        put("subtitle", customSubtitle ?: modalSpec?.second ?: navItem!!.subtitle)
                        customHint?.let { put("hint", it) }
                        put(
                            "host_note",
                            if (destId == "tool_encounter") {
                                "已在回复下方渲染「相遇」一键直达卡片（${address.human}点一下就能直接打开《相遇》同游画面并自动绑定当前聊天、解锁同游工具，无需去菜单翻找也无需手动勾选）。你可以直接告诉${address.human}「点下面的卡片进来就行」；而你自己后台静默入座或续接原房可直接调用 encounter_join(resume=true)，不需要麻烦${address.human}口头帮你重连。"
                            } else {
                                "已在回复下方渲染直达卡片，${address.human}点一下即可跳转。"
                            },
                        )
                    }
                }
            }
            listOf(UIMessagePart.Text(receipt.toString()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val code = when (error) {
                is OrbisConnectionInputException -> error.code
                else -> error.message?.takeIf { it.matches(Regex("[a-z0-9_]{1,64}")) } ?: "invalid_action_card_parameters"
            }
            val note = when (code) {
                "unknown_portal_destination" -> "未识别的 destination_id；可先调用 orbis_offer_action(kind=\"portal\") 省略 destination_id 查询完整白名单目录。"
                "proposal_not_found" -> "未找到当前助手名下对应的连接建议 ID，请先用 orbis_propose_connection(action=\"status\") 核对。"
                "unsupported_import_export_flow" -> "flow 必须是 ${ORBIS_ACTION_IMPORT_EXPORT_FLOWS.keys.sorted().joinToString("/")} 之一。"
                "unsupported_tabletop_kind" -> "game_kind 必须是 ${ORBIS_ACTION_TABLETOP_KINDS.sorted().joinToString("/")} 之一；若要下系统内置九路五子棋，请用 kind=\"mini_game\", game_id=\"$ORBIS_NATIVE_GOMOKU_GAME_ID\"。"
                "unsupported_quick_fix_kind" -> "fix_kind 必须是 ${ORBIS_ACTION_QUICK_FIX_KINDS.sorted().joinToString("/")} 之一。"
                "unsupported_companion_setup_target" -> "setup_target 必须是 ${ORBIS_COMPANION_SETUP_TARGETS.keys.sorted().joinToString("/")} 之一。"
                "unsupported_appearance_target" -> "appearance_target 必须是 ${ORBIS_APPEARANCE_TARGETS.sorted().joinToString("/")} 之一；省略 appearance_target 可查询全部可选清单。"
                "invalid_appearance_value" -> "外观参数不匹配可选清单；可先调用 orbis_offer_action(kind=\"appearance\") 省略 appearance_target 查看本机全部可用选项。"
                "appearance_skin_not_found" -> "本机尚未下载该弹窗皮肤；可先调 orbis_offer_action(kind=\"appearance\") 查看已下载皮肤，或弹 portal(destination_id=\"market\") 引导前往市场「弹窗」分类下载。"
                "appearance_theme_not_found" -> "当前助手主题库中未找到该已发布主题；可先调 orbis_offer_action(kind=\"appearance\") 查看本机已保存主题列表。"
                "high_privilege_tool_requires_settings_page" -> "该能力涉及高危设备控制或全局免确认授权，不支持通过快捷开关卡修改；请改用 quick_fix(fix_kind=\"open_system_permission\", target_key=\"phone_connection\" 或 \"tool_approvals\") 或 portal 跳转原授权页由人类核对。"
                "unknown_local_tool_key" -> "未识别的 target_key；可调用 orbis_offer_action(kind=\"quick_fix\", fix_kind=\"toggle_local_tool\") 省略 target_key 查询白名单与实时状态。"
                "unknown_system_permission_key" -> "未识别的系统权限键；可调用 orbis_offer_action(kind=\"quick_fix\", fix_kind=\"open_system_permission\") 省略 target_key 查询可用列表。"
                "https_required" -> "公网 TechHub 地址必须以 https:// 开头；局域网（192.168.x.x / 10.x.x.x）或 Tailscale（100.x.x.x）可直接用 http://。"
                "invalid_address" -> "TechHub 地址格式不合法（不可含用户名密码、查询参数或非法字符）；可省略 base_url 直接弹卡让人类填写。"
                "base_url_only_for_techhub" -> "base_url 仅在 target=\"techhub\" 时使用。"
                else -> "行动卡参数不合法，请按参数说明修正后重试。"
            }
            listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", false)
                put("error", code)
                put("note", note)
            }.toString()))
        }
    },
)
