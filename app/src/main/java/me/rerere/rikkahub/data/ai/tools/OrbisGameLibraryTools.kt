package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.ORBIS_MINIGAME_COPLAY_MAX_ACTION_CHARS
import me.rerere.rikkahub.data.orbis.ORBIS_MINIGAME_COPLAY_MAX_COMMENT_CHARS
import me.rerere.rikkahub.data.orbis.ORBIS_NATIVE_GOMOKU_GAME_ID
import me.rerere.rikkahub.data.orbis.OrbisDeletedGameSummary
import me.rerere.rikkahub.data.orbis.OrbisInstalledGame
import me.rerere.rikkahub.data.orbis.OrbisMiniGameCoPlayBus
import me.rerere.rikkahub.data.orbis.OrbisMiniGameLiveCoPlaySession
import me.rerere.rikkahub.data.orbis.OrbisMiniGameRepository
import me.rerere.rikkahub.data.orbis.OrbisMiniGameState
import me.rerere.rikkahub.data.orbis.OrbisMiniGameTemplates

internal const val ORBIS_GAMES_COPLAY_TOOL_NAME = "orbis_games_coplay"

internal data class OrbisGameInstallRequest(
    val title: String, val description: String, val html: String,
    val gameId: String?, val expectedSha256: String?,
)

internal data class OrbisGameDeleteRequest(
    val gameId: String,
    val expectedSha256: String,
)

internal fun createOrbisGameLibraryTools(
    readLibrary: suspend () -> OrbisMiniGameState,
    install: suspend (OrbisGameInstallRequest) -> OrbisInstalledGame,
): List<Tool> = createOrbisGameLibraryTools(HostUserAddress(), readLibrary, install, null)

internal fun createOrbisGameLibraryTools(
    address: HostUserAddress,
    readLibrary: suspend () -> OrbisMiniGameState,
    install: suspend (OrbisGameInstallRequest) -> OrbisInstalledGame,
    delete: (suspend (OrbisGameDeleteRequest) -> OrbisDeletedGameSummary)? = null,
): List<Tool> = buildList {
    add(Tool(
        name = "orbis_games_install",
        description = "将你写的自包含单文件HTML/JS小游戏保存到本机游戏机，用户点开才运行。新建必须省略game_id和expected_sha256，由宿主返回新ID；更新必须使用目录中已有game_id及其当前expected_sha256。可先用orbis_games_library(include_template=true)按需读取自适应井字棋模板。结局用 window.OrbisGame.finish(JSON.stringify({result:'win',move_count:5})) 回流；result为人类玩家视角的win/loss/draw/completed，move_count为非负手数，返回JSON字符串ok回执。进度用OrbisGame.loadState()/saveState(JSON.stringify({revision,state}))，读取与保存都检查ok；完整接口和示例见include_template=true。时长由宿主记录，旧战绩保留。",
        parameters = { InputSchema.Obj(buildJsonObject {
            put("title", buildJsonObject { put("type", "string"); put("maxLength", 100) })
            put("description", buildJsonObject { put("type", "string"); put("maxLength", 2000) })
            put("html", buildJsonObject { put("type", "string"); put("maxLength", OrbisMiniGameRepository.MAX_HTML_CHARS) })
            put("game_id", buildJsonObject { put("type", "string"); put("description", "仅更新时填写目录返回的已有ID；新建省略。") })
            put("expected_sha256", buildJsonObject { put("type", "string"); put("description", "仅更新时必填，使用目录返回的当前sha256；新建省略。") })
        }, required = listOf("title", "html")) },
        needsApproval = { true },
        hostApproval = HostToolApproval("orbis:games:install", "self-contained-html-v1", "游戏机 · 安装或更新小游戏"),
        execute = { args -> gameLibraryResult(installing = true) {
            val obj = args as? JsonObject ?: error("invalid_game_parameters")
            require(obj.keys.all { it in setOf("title", "description", "html", "game_id", "expected_sha256") }) { "invalid_game_parameters" }
            fun string(key: String, optional: Boolean = false): String? {
                val raw = obj[key] ?: return if (optional) null else error("invalid_game_parameters")
                require(raw is JsonPrimitive && raw.isString) { "invalid_game_parameters" }
                return raw.content
            }
            val id = string("game_id", true)
            val revision = string("expected_sha256", true)
            require(id == null || id.matches(Regex("[A-Za-z0-9_-]{1,100}"))) { "invalid_game_parameters" }
            require(id != null || revision == null) { "new_game_has_no_revision" }
            require(id == null || revision != null) { "update_requires_current_revision" }
            require(revision == null || revision.matches(Regex("[0-9a-f]{64}"))) { "invalid_game_parameters" }
            val game = install(OrbisGameInstallRequest(string("title")!!, string("description", true).orEmpty(),
                string("html")!!, id, revision))
            buildJsonObject {
                put("ok", true); put("game", game.publicMetadata()); put("installed_not_launched", true)
                put("action_card_rendered", true)
                put("open_in", "工具与娱乐 → 游戏机 → AI写的小游戏")
                put("host_note", "宿主已在回复下方自动渲染可点击的「浮窗开玩」小游戏卡片，${address.human}点一下即可浮窗开玩并自动连上当前窗口真身同局。")
                put("results", "${address.user}点击游戏并上报结局后，调用orbis_games_records(game_id=此game.id)读取。HTML结果标为game_reported。")
            }
        } },
    ))
    add(Tool(
        name = "orbis_games_library",
        description = "只读本机游戏机的内置五子棋信息及AI写入的HTML小游戏目录、版本hash及局次数。若想下系统自带九路五子棋，无需重写HTML，直接用 orbis_offer_action(kind=\"mini_game\", game_id=\"native-gomoku\") 递浮窗开下卡即可。game_id可查单个HTML作品；include_html=true可读该单个作品源码；include_template=true按需附带完整HTML/JS起手模板。",
        parameters = { InputSchema.Obj(buildJsonObject {
            put("game_id", buildJsonObject { put("type", "string") })
            put("include_html", buildJsonObject { put("type", "boolean"); put("default", false) })
            put("include_template", buildJsonObject { put("type", "boolean"); put("default", false); put("description", "读取完整HTML/JS起手模板。") })
        }) },
        execute = { args -> gameLibraryResult {
            val obj = args as? JsonObject ?: error("invalid_game_parameters")
            require(obj.keys.all { it in setOf("game_id", "include_html", "include_template") }) { "invalid_game_parameters" }
            val id = obj["game_id"]?.let { require(it is JsonPrimitive && it.isString) { "invalid_game_parameters" }; it.content.takeIf(String::isNotEmpty) }
            fun boolean(key: String) = obj[key]?.let {
                (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.booleanOrNull ?: error("invalid_game_parameters")
            } ?: false
            val includeHtml = boolean("include_html")
            val includeTemplate = boolean("include_template")
            require(!includeHtml || id != null) { "source_requires_game_id" }
            val snapshot = readLibrary()
            val games = snapshot.games.filter { id == null || it.id == id }
            require(id == null || games.isNotEmpty()) { "game_not_found" }
            buildJsonObject {
                put("ok", true); put("read_only", true); put("network_requested", false)
                if (id == null) {
                    put("builtin_games", buildJsonArray {
                        add(buildJsonObject {
                            put("id", ORBIS_NATIVE_GOMOKU_GAME_ID)
                            put("title", "九路五子棋（系统内置）")
                            put("supports_true_self_coplay", true)
                            put("open_card_hint", "直接调用 orbis_offer_action(kind=\"mini_game\", game_id=\"$ORBIS_NATIVE_GOMOKU_GAME_ID\") 即可递出浮窗开下卡并连上当前窗口真身对弈，无需自己重写 HTML 五子棋。")
                        })
                    })
                }
                put("games", buildJsonArray { games.forEach { game -> add(buildJsonObject {
                    game.publicMetadata().forEach { (key, value) -> put(key, value) }
                    put("finished_sessions", snapshot.sessions.count { it.gameId == game.id && it.finishedAt != null })
                    val unfinished = snapshot.sessions.filter { it.gameId == game.id && it.finishedAt == null }
                    put("unfinished_sessions", unfinished.size)
                    put("resumable_sessions", unfinished.count { it.checkpoint != null && it.gameSha256 == game.sha256 })
                    put("sessions_without_checkpoint", unfinished.count { it.checkpoint == null })
                    put("sessions_with_changed_source", unfinished.count { it.checkpoint != null && it.gameSha256 != game.sha256 })
                    if (includeHtml) put("html", game.html)
                }) } })
                put("result_bridge", "window.OrbisGame.finish(JSON.stringify({result:'win',move_count:5,score:1500,max_tile:256,scoring_version:'2048-v1'})); score/max_tile/scoring_version可省略；score范围0到JS安全整数上限，max_tile范围1到1073741824。返回JSON字符串，ok=true表示已保存。同局同结果幂等；同游戏同计分版本比较纪录，缺少版本时按源码版本分别比较。")
                put("sandbox", "自包含HTML/JS，资源支持data/blob格式")
                put("progress_bridge", "可续局游戏接入存档：启动时读取JSON.parse(OrbisGame.loadState())的ok/revision/state，state=null时初始化。初始化及每次有效操作后调用saveState(JSON.stringify({revision,state:完整可恢复状态}))，检查ok并更新revision；保存失败时提示并暂停推进。${address.human}入口：工具与娱乐→游戏机→顶部待继续，或历史记录中的对应局。存档按源码版本匹配。include_template=true可读取完整示例。")
                put("coplay_bridge", "AI同局通道（需${address.human}在游戏页手动打开「AI 同局」开关，默认关闭，限30次/局）：1) 游戏内调用 JSON.parse(OrbisGame.coPlayStatus()) 查看开启状态与余量；2) 轮到AI时调用 OrbisGame.requestAiTurn(JSON.stringify({request_id:'t1',state_summary:'盘面摘要',legal_actions:['a','b'],prompt:'可选短提示'}))，异步监听 window.addEventListener('orbis:ai-turn', e => { /* e.detail: {ok,request_id,action,comment} */ })；3) 也可监听 window.addEventListener('orbis:ai-action', e => { /* e.detail: {source:'chat_tool',action,revision,comment} */ }) 接收聊天侧 orbis_games_coplay 发送的实时动作。")
                put("dm_bridge", "独立DM/主持人通道（默认关闭，需${address.human}先配置海龟汤同款独立DM API并在游戏页手动打开「独立 DM」，每局限20次且冷却3秒，与AI同局身份隔离、无工具、无主记忆、密钥不入WebView）：1) 调用 JSON.parse(OrbisGame.dmStatus()) 查 {enabled,configured,busy,calls_used,max_calls,remaining,cooldown_ms}；2) 调用 OrbisGame.requestDm(JSON.stringify({request_id:'d1',system_prompt:'可选规则与文风摘要(≤2400字)',scene_state:'当前剧情/状态(≤6000字)',player_input:'玩家行动(≤1500字)',response_format:'text'|'json'}))；3) 监听 window.addEventListener('orbis:dm-turn', e => { /* e.detail: {ok,request_id,narrative,data?,error?} */ })。")
                if (includeTemplate) put("starter_template", buildJsonObject {
                    put("id", OrbisMiniGameTemplates.ID)
                    put("usage", OrbisMiniGameTemplates.usage)
                    put("html", OrbisMiniGameTemplates.html)
                    put("installed", false)
                })
            }
        } },
    ))
    if (delete != null) add(Tool(
        name = "orbis_games_delete",
        description = "删除你自己写入本机游戏机的单个 HTML/JS 小游戏及其关联对局记录。必须先查 orbis_games_library 取得 game_id 与当前 sha256（填入 expected_sha256），每次删除都需要${address.human}当次弹窗确认。不能删除其他作者的作品或内置五子棋。",
        parameters = { InputSchema.Obj(buildJsonObject {
            put("game_id", buildJsonObject { put("type", "string"); put("description", "目录返回的已有作品ID。") })
            put("expected_sha256", buildJsonObject { put("type", "string"); put("description", "目录返回的该作品当前sha256，防止误删已更新版本。") })
        }, required = listOf("game_id", "expected_sha256")) },
        needsApproval = { true },
        requiresFreshApproval = { true },
        hostApproval = HostToolApproval("orbis:games:delete", "delete-own-html-game-v1", "游戏机 · 删除自己写的小游戏", rememberable = false),
        execute = { args -> gameLibraryResult(deleting = true) {
            val obj = args as? JsonObject ?: error("invalid_game_parameters")
            require(obj.keys.all { it in setOf("game_id", "expected_sha256") }) { "invalid_game_parameters" }
            fun requiredString(key: String): String {
                val raw = obj[key] ?: error("invalid_game_parameters")
                require(raw is JsonPrimitive && raw.isString) { "invalid_game_parameters" }
                return raw.content
            }
            val id = requiredString("game_id")
            val revision = requiredString("expected_sha256")
            require(id.matches(Regex("[A-Za-z0-9_-]{1,100}"))) { "invalid_game_parameters" }
            require(revision.matches(Regex("[0-9a-f]{64}"))) { "invalid_game_parameters" }
            val deleted = delete(OrbisGameDeleteRequest(id, revision))
            buildJsonObject {
                put("ok", true)
                put("deleted", true)
                put("game", deleted.game.publicMetadata())
                put("removed_finished_sessions", deleted.removedFinishedSessions)
                put("removed_unfinished_sessions", deleted.removedUnfinishedSessions)
            }
        } },
    ))
}

private fun OrbisInstalledGame.publicMetadata(): JsonObject = buildJsonObject {
    put("id", id); put("title", title); put("description", description); put("sha256", sha256)
    put("author_name", authorName); put("created_at_epoch_ms", createdAt); put("updated_at_epoch_ms", updatedAt)
}

private suspend fun gameLibraryResult(
    installing: Boolean = false,
    deleting: Boolean = false,
    block: suspend () -> JsonObject,
): List<UIMessagePart> = try {
    listOf(UIMessagePart.Text(block().toString()))
} catch (error: CancellationException) { throw error }
catch (error: Exception) {
    val known = setOf("invalid_game_parameters", "invalid_game_metadata", "invalid_game_html", "game_not_found",
        "game_belongs_to_another_author", "game_revision_changed_query_library_first", "new_game_has_no_revision",
        "game_storage_reload_required", "game_storage_too_large", "source_requires_game_id", "update_requires_current_revision")
    val code = error.message?.takeIf { it in known } ?: "game_storage_unavailable"
    val note = when (code) {
        "game_not_found" -> when {
            deleting -> "未删除：未找到该作品，可能已被删除；可先查 orbis_games_library 核对。"
            installing -> "未写入：game_id仅用于更新已有作品。新建请省略game_id和expected_sha256；若要更新，先查orbis_games_library取得已有ID与sha256。"
            else -> "未找到该作品；可省略game_id读取目录，核对宿主返回的ID。"
        }
        "update_requires_current_revision", "game_revision_changed_query_library_first" -> if (deleting) {
            "未删除：作品版本已变化；请先查 orbis_games_library 核对最新 sha256，确认仍要删除后再提交。"
        } else {
            "未写入：更新须使用目录返回的已有game_id与当前sha256（填入expected_sha256）。先查询核对，再提交修正后的更新；若是新建，请同时省略game_id和expected_sha256。"
        }
        "new_game_has_no_revision" -> "未写入：新建必须同时省略game_id和expected_sha256，宿主会分配ID。"
        "game_belongs_to_another_author" -> if (deleting) {
            "未删除：只能删除你自己创作的作品，不能删除其他作者的小游戏。"
        } else {
            "未写入：不能覆盖其他作者的作品；可省略game_id和expected_sha256另存为自己的新作品。"
        }
        "invalid_game_parameters", "invalid_game_metadata", "invalid_game_html", "source_requires_game_id" -> if (deleting) {
            "参数不合法，未删除；须传入目录中的 game_id 与 64 位 expected_sha256。"
        } else {
            "参数或内容不合法，未写入；按工具参数说明修正后可重新提交。读取源码须指定game_id。"
        }
        else -> "存储未确认成功时不要自动重试写入，可先查目录核对；游戏机可重新读取存储。"
    }
    listOf(UIMessagePart.Text(buildJsonObject {
        put("ok", false)
        put("error", code)
        put("note", note)
    }.toString()))
}

/**
 * Chat-side live co-play tool for mounted HTML mini-games.
 * Never reads private checkpoints or dispatches moves unless the human explicitly toggled
 * "AI 同局：开" on the active game session.
 */
internal fun createOrbisMiniGameCoPlayTool(
    assistantId: String,
    address: HostUserAddress = HostUserAddress(),
    readLibrary: suspend () -> OrbisMiniGameState,
    liveSessions: () -> List<OrbisMiniGameLiveCoPlaySession> = { OrbisMiniGameCoPlayBus.listForAssistant(assistantId) },
): Tool = Tool(
    name = ORBIS_GAMES_COPLAY_TOOL_NAME,
    description = "与${address.human}当前打开的系统内置九路五子棋或 HTML 小游戏实时同局互动（需${address.human}通过 orbis_offer_action(kind=\"mini_game\", game_id=\"native-gomoku\") 卡片打开或在游戏画面开启「真身对弈 / AI 同局」）。action=status 查看正在进行的同局状态与当前盘面；action=submit_action 向活跃对局发送一步落子/动作（需匹配 expected_revision）。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("status", "submit_action").map(::JsonPrimitive)))
                    put("description", "status 查看当前挂载的 HTML 小游戏同局状态；submit_action 向已开启 AI 同局的页面发送一步动作。")
                })
                put("session_id", buildJsonObject {
                    put("type", "string")
                    put("description", "submit_action 必填：status 返回的活跃 session_id。")
                })
                put("expected_revision", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 0)
                    put("description", "submit_action 必填：status 返回的当前 checkpoint_revision，防止对旧盘面出招。")
                })
                put("move", buildJsonObject {
                    put("type", "string")
                    put("maxLength", ORBIS_MINIGAME_COPLAY_MAX_ACTION_CHARS)
                    put("description", "submit_action 必填：发给 HTML 小游戏监听器的动作字符串（最多 120 字）。")
                })
                put("comment", buildJsonObject {
                    put("type", "string")
                    put("maxLength", ORBIS_MINIGAME_COPLAY_MAX_COMMENT_CHARS)
                    put("description", "submit_action 选填：随动作显示的简短一句互动点评（最多 200 字）。")
                })
            },
            required = listOf("action"),
        )
    },
    needsApproval = { false },
    execute = { rawArgs ->
        try {
            val args = rawArgs as? JsonObject ?: error("invalid_coplay_parameters")
            val op = (args["action"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("invalid_coplay_parameters")
            val liveMap = liveSessions().associateBy { it.sessionId }
            val snapshot = readLibrary()
            when (op) {
                "status" -> {
                    require(args.keys.all { it in setOf("action", "session_id") }) { "invalid_coplay_parameters" }
                    val filterId = args["session_id"]?.let {
                        (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim() ?: error("invalid_coplay_parameters")
                    }?.takeIf { it.isNotEmpty() }
                    val rows = liveMap.values
                        .filter { filterId == null || it.sessionId == filterId }
                        .mapNotNull { live ->
                            val isNative = live.currentRevision != null
                            val stored = if (isNative) null else {
                                snapshot.sessions.firstOrNull { it.id == live.sessionId && it.finishedAt == null }
                                    ?: return@mapNotNull null
                            }
                            val revision = if (isNative) {
                                live.currentRevision?.invoke() ?: return@mapNotNull null
                            } else {
                                stored!!.checkpointRevision
                            }
                            val exposedCheckpoint = if (isNative) live.boardSnapshot?.invoke() else stored?.checkpoint
                            buildJsonObject {
                                put("session_id", live.sessionId)
                                put("game_id", live.gameId)
                                put("title", live.gameTitle)
                                put("coplay_enabled", live.coPlayEnabled)
                                put("coplay_mode", live.coPlayMode.name.lowercase())
                                put("busy", live.busy)
                                put("calls_used", live.callsUsed)
                                put("max_calls", live.maxCalls)
                                put("checkpoint_revision", revision)
                                if (live.coPlayEnabled && !live.pendingTurnRequestId.isNullOrBlank()) {
                                    put("pending_turn", buildJsonObject {
                                        put("request_id", live.pendingTurnRequestId)
                                        live.pendingStateSummary?.let { put("state_summary", it.take(4_096)) }
                                        if (live.pendingLegalActions.isNotEmpty()) {
                                            put("legal_actions", JsonArray(live.pendingLegalActions.map(::JsonPrimitive)))
                                        }
                                        live.pendingPrompt?.takeIf { it.isNotBlank() }?.let { put("prompt", it) }
                                    })
                                }
                                // Only expose live checkpoint JSON when the human explicitly opted into AI co-play.
                                if (live.coPlayEnabled && exposedCheckpoint != null) {
                                    put("checkpoint", exposedCheckpoint.take(16_384))
                                } else {
                                    put("checkpoint_available", exposedCheckpoint != null)
                                }
                            }
                        }
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", true)
                        put("read_only", true)
                        put("active_live_sessions", JsonArray(rows))
                        if (rows.isEmpty()) {
                            put("note", "当前没有正在运行中的真身同局画面；你可以直接调用 orbis_offer_action(kind=\"mini_game\", game_id=\"$ORBIS_NATIVE_GOMOKU_GAME_ID\") 递出系统内置九路五子棋浮窗开下卡（无需重写 HTML），或请${address.human}在游戏机打开游戏并开启「真身对弈 / AI 同局」。")
                        }
                    }.toString()))
                }
                "submit_action" -> {
                    require(args.keys.all { it in setOf("action", "session_id", "expected_revision", "move", "comment") }) {
                        "invalid_coplay_parameters"
                    }
                    val sessionId = (args["session_id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                        ?.takeIf { it.isNotEmpty() } ?: error("invalid_coplay_parameters")
                    val expectedRev = (args["expected_revision"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
                        ?.takeIf { it >= 0L } ?: error("invalid_coplay_parameters")
                    val move = (args["move"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                        ?.takeIf { it.isNotEmpty() && it.length <= ORBIS_MINIGAME_COPLAY_MAX_ACTION_CHARS }
                        ?: error("invalid_coplay_parameters")
                    val comment = if ("comment" !in args) "" else {
                        val p = args["comment"] as? JsonPrimitive
                        require(p != null && p.isString) { "invalid_coplay_parameters" }
                        p.content.trim().also { require(it.length <= ORBIS_MINIGAME_COPLAY_MAX_COMMENT_CHARS) { "invalid_coplay_parameters" } }
                    }
                    val live = liveMap[sessionId] ?: error("coplay_session_not_active")
                    require(live.coPlayEnabled) { "coplay_disabled_by_human" }
                    val currentRev = if (live.currentRevision != null) {
                        live.currentRevision.invoke() ?: error("coplay_session_not_active")
                    } else {
                        val stored = snapshot.sessions.firstOrNull { it.id == sessionId && it.finishedAt == null }
                            ?: error("coplay_session_not_active")
                        stored.checkpointRevision
                    }
                    require(currentRev == expectedRev) { "coplay_revision_mismatch" }
                    if (live.pendingLegalActions.isNotEmpty() && move !in live.pendingLegalActions) {
                        return@Tool listOf(UIMessagePart.Text(buildJsonObject {
                            put("ok", false)
                            put("error", "coplay_illegal_move")
                            put("legal_actions", JsonArray(live.pendingLegalActions.map(::JsonPrimitive)))
                            put("note", "动作 \"$move\" 不在当前合法动作列表内，请严格从 legal_actions 中选一个再提交。")
                        }.toString()))
                    }
                    val resolvedTurn = if (!live.pendingTurnRequestId.isNullOrBlank() && live.resolvePendingTurn != null) {
                        live.resolvePendingTurn.invoke(move, comment, currentRev)
                    } else {
                        false
                    }
                    val deliveredEvent = if (resolvedTurn) {
                        "orbis:ai-turn"
                    } else {
                        val delivered = live.dispatchChatAction(move, comment, currentRev)
                        check(delivered) { "coplay_delivery_failed" }
                        "orbis:ai-action"
                    }
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("ok", true)
                        put("delivered", true)
                        put("session_id", sessionId)
                        put("revision", currentRev)
                        put("move", move)
                        if (comment.isNotEmpty()) put("comment", comment)
                        put("event", deliveredEvent)
                    }.toString()))
                }
                else -> error("invalid_coplay_parameters")
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val known = setOf(
                "invalid_coplay_parameters",
                "coplay_session_not_active",
                "coplay_disabled_by_human",
                "coplay_revision_mismatch",
                "coplay_delivery_failed",
                "coplay_illegal_move",
            )
            val code = error.message?.takeIf { it in known } ?: "coplay_unavailable"
            val note = when (code) {
                "coplay_session_not_active" -> "该小游戏画面未打开或本局已结束，未发送动作。"
                "coplay_disabled_by_human" -> "${address.human}尚未在游戏画面开启「AI 同局」，未读取盘面也未发送动作。"
                "coplay_revision_mismatch" -> "盘面已更新（checkpoint_revision 已变化），请先重新调用 action=status 读取最新盘面后再出招。"
                "coplay_delivery_failed" -> "动作未能送达游戏画面（画面可能已关闭），请先用 action=status 核对。"
                "coplay_illegal_move" -> "坐标不合法或该位置已有棋子，请选一个空位（`.`）坐标如 r4c4（0..8行0..8列）或 0..80 编号后重提。"
                else -> "参数有误；请先调用 orbis_games_coplay(action=status) 查看活跃对局与当前 expected_revision。"
            }
            listOf(UIMessagePart.Text(buildJsonObject {
                put("ok", false)
                put("error", code)
                put("note", note)
            }.toString()))
        }
    },
)
