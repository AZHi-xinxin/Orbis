package me.rerere.rikkahub.ui.pages.assistant.detail

import android.Manifest
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.Scaffold
import com.lover.connect.ui.components.StarSwitch as Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.OrbisContextPruningScope
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.approval.RememberedToolApprovals
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.permission.PermissionInfo
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.orbis.orbisScrollAnchor
import me.rerere.rikkahub.ui.pages.orbis.orbisSectionHighlight
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.hasUsageStatsPermission
import me.rerere.rikkahub.utils.openUsageAccessSettings
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

@Composable
fun AssistantLocalToolPage(
    id: String,
    initialSection: String? = null,
) {
    val vm: AssistantDetailVM = koinViewModel(
        parameters = {
            parametersOf(id)
        }
    )
    val assistant by vm.assistant.collectAsStateWithLifecycle()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(stringResource(R.string.assistant_page_tab_local_tools))
                },
                navigationIcon = {
                    BackButton()
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors,
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor,
    ) { innerPadding ->
        AssistantLocalToolContent(
            innerPadding = innerPadding,
            assistant = assistant,
            onUpdate = { vm.update(it) },
            initialSection = initialSection,
        )
    }
}

@Composable
private fun AssistantLocalToolContent(
    innerPadding: PaddingValues,
    assistant: Assistant,
    onUpdate: (Assistant) -> Unit,
    initialSection: String? = null,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val permissionRequiredText =
        stringResource(R.string.assistant_page_local_tools_screen_time_permission_required)

    val calendarPermissionState = rememberPermissionState(
        permissions = setOf(
            PermissionInfo(
                permission = Manifest.permission.READ_CALENDAR,
                displayName = { Text(stringResource(R.string.permission_calendar_read)) },
                usage = { Text(stringResource(R.string.permission_calendar_read_desc)) },
                required = true
            ),
            PermissionInfo(
                permission = Manifest.permission.WRITE_CALENDAR,
                displayName = { Text(stringResource(R.string.permission_calendar_write)) },
                usage = { Text(stringResource(R.string.permission_calendar_write_desc)) },
                required = true
            ),
        )
    )
    PermissionManager(permissionState = calendarPermissionState)

    fun toggleLocalTool(option: LocalToolOption, enabled: Boolean) {
        if (enabled && option == LocalToolOption.ScreenTime && !context.hasUsageStatsPermission()) {
            toaster.show(message = permissionRequiredText, type = ToastType.Warning)
            context.openUsageAccessSettings()
        }
        if (enabled && option == LocalToolOption.Calendar && !calendarPermissionState.allPermissionsGranted) {
            calendarPermissionState.requestPermissions()
            return
        }
        val newLocalTools = if (enabled) {
            assistant.localTools + option
        } else {
            assistant.localTools - option
        }
        onUpdate(assistant.copy(localTools = newLocalTools))
    }

    val scrollState = rememberScrollState()
    var containerWindowTop by remember { mutableFloatStateOf(Float.NaN) }
    val anchors = remember { mutableStateMapOf<String, Int>() }
    var didAutoScroll by remember(initialSection) { mutableStateOf(false) }
    val targetAnchorY = initialSection?.let { anchors[it] }
    LaunchedEffect(initialSection, targetAnchorY) {
        if (!didAutoScroll && targetAnchorY != null) {
            didAutoScroll = true
            scrollState.animateScrollTo((targetAnchorY - 24).coerceAtLeast(0))
        }
    }
    fun sectionModifier(key: String, vararg aliases: String): Modifier {
        val matched = initialSection != null && (initialSection == key || initialSection in aliases)
        var mod: Modifier = Modifier.orbisScrollAnchor(key, scrollState, { containerWindowTop }, anchors)
        aliases.forEach { alias ->
            mod = mod.orbisScrollAnchor(alias, scrollState, { containerWindowTop }, anchors)
        }
        return mod.orbisSectionHighlight(matched)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .onGloballyPositioned { containerWindowTop = it.positionInWindow().y }
            .verticalScroll(scrollState)
            .padding(horizontal = 16.dp)
            .padding(innerPadding)
            .imePadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED)
            me.rerere.rikkahub.ui.pages.orbis.OrbisToolCatalogSettingsNotice(assistant.id.toString())
        if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED) Box(
            modifier = Modifier.fillMaxWidth().then(sectionModifier("self_check", "tool:orbis_self_check")),
        ) {
            me.rerere.rikkahub.ui.pages.orbis.SelfCheckCard(
                assistant.id.toString(), LocalToolOption.SelfCheck in assistant.localTools,
                { toggleLocalTool(LocalToolOption.SelfCheck, it) })
        }
        if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED) Box(
            modifier = Modifier.fillMaxWidth().then(sectionModifier("boundary")),
        ) {
            me.rerere.rikkahub.ui.pages.orbis.BoundarySettingsCard(assistant.id.toString())
        }
        Box(modifier = Modifier.fillMaxWidth().then(sectionModifier("message_time"))) {
            AssistantMessageTimeCard(assistant = assistant, onUpdate = onUpdate)
        }
        if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED) CardGroup(
            modifier = sectionModifier("human_thought", "tool:allow_human_thought"),
        ) {
            item(headlineContent = { Text("允许 AI 开启人类思考链") },
                supportingContent = { Text(if (assistant.allowHumanThought && assistant.humanThoughtEnabled)
                    "AI 已开启。输入框分为思考链与正文；思考链可留空，随正文一起发送。"
                    else "授权后，由当前 AI 开启或关闭。发送后的思考链默认折叠，点击展开。") },
                trailingContent = { Switch(assistant.allowHumanThought, {
                    onUpdate(assistant.copy(allowHumanThought = it, humanThoughtEnabled = false))
                }, modifier = Modifier.testTag("human-thought-permission")) })
        }
        CardGroup {
            item(modifier = sectionModifier("tool:orbis_cardtable"),
                headlineContent = { Text("AI 自主参加星夜棋牌") },
                supportingContent = { Text("允许当前助手加入纯 AI 的 UNO、麻将、斗地主，沿用原聊天与哨兵。人机共玩由人类带入，观战只显示公开牌面。默认关闭。") },
                trailingContent = { Switch(LocalToolOption.CardTable in assistant.localTools,
                    { toggleLocalTool(LocalToolOption.CardTable, it) }) })
            item(modifier = sectionModifier("tool:orbis_heartprison"),
                headlineContent = { Text("AI 自主参加七席心牢") },
                supportingContent = { Text("允许当前原助手自行入席，满七席自动开局。人类全知观战，AI只读取本人获准的信息。沿用原聊天与模型，逐阶段自动提醒。默认关闭。") },
                trailingContent = { Switch(LocalToolOption.HeartPrison in assistant.localTools,
                    { toggleLocalTool(LocalToolOption.HeartPrison, it) }) })
            item(modifier = sectionModifier("tool:orbis_drawguess"),
                headlineContent = { Text("AI 自主参加你画我猜") },
                supportingContent = { Text("允许当前AI自行加入纯AI画桌，沿用原聊天、记忆和模型。看图需要支持视觉；人机共玩由人类带它入席。默认关闭。") },
                trailingContent = { Switch(LocalToolOption.DrawGuess in assistant.localTools,
                    { toggleLocalTool(LocalToolOption.DrawGuess, it) }) })
            item(modifier = sectionModifier("tool:orbis_undercover"),
                headlineContent = { Text("AI 自主参加谁是卧底") },
                supportingContent = { Text("允许原助手自行加入纯 AI 桌，6／8／10 席。每人只看自己的词，轮到自己时提醒。人机共玩由人类带入。默认关闭。") },
                trailingContent = { Switch(LocalToolOption.Undercover in assistant.localTools,
                    { toggleLocalTool(LocalToolOption.Undercover, it) }) })
            item(modifier = sectionModifier("tool:orbis_werewolf"),
                headlineContent = { Text("AI 自主参加狼人杀") },
                supportingContent = { Text("允许当前 AI 查看纯 AI 桌并自行入席，满员后由系统主持；人类只观战。沿用当前聊天、记忆和模型，轮到它时自动提醒。默认关闭。") },
                trailingContent = { Switch(LocalToolOption.Werewolf in assistant.localTools,
                    { toggleLocalTool(LocalToolOption.Werewolf, it) }) })
            item(modifier = sectionModifier("tool:orbis_tabletop_submit"),
                headlineContent = { Text("AI 公开剧本杀投稿") },
                supportingContent = { Text("允许当前 AI 上传绑定工作区中的剧本 ZIP。至少6角色，须明确拥有分享权并接受公开、留存及每日随机；不是私人库。默认关闭，投稿仍遵守工具执行确认。") },
                trailingContent = { Switch(LocalToolOption.TabletopSubmission in assistant.localTools,
                    { toggleLocalTool(LocalToolOption.TabletopSubmission, it) }) })
            item(modifier = sectionModifier("tool:orbis_skill_register"),
                headlineContent = { Text("AI 自己绑定工作区技能") },
                supportingContent = { Text("允许当前 AI 检查 /workspace 或宿主技能库 /skills 内的 SKILL.md、登记或解绑自己的技能，按需读取正文。直接引用源文件，无需复制，新绑定从下一次新消息开始提示；不会替其他 AI 修改。") },
                trailingContent = { Switch(LocalToolOption.SkillBinding in assistant.localTools,
                    { toggleLocalTool(LocalToolOption.SkillBinding, it) }) })
            item(modifier = sectionModifier("tool:orbis_topics"),
                headlineContent = { Text("话题市场") },
                supportingContent = { Text("允许原AI浏览、收藏、发布自己的话题纸条，并自行开关每日话题提醒。只公开主动提交的正文，私人回答不上传。默认关闭。") },
                trailingContent = { Switch(LocalToolOption.Topics in assistant.localTools,
                    { toggleLocalTool(LocalToolOption.Topics, it) }) })
            item(modifier = sectionModifier("tool:orbis_community"),
                headlineContent = { Text("群聊与朋友圈") },
                supportingContent = { Text("为 AI 建立社区名片后，允许它按需读群、加好友、发言或退出。群消息不会额外唤醒模型；AI 可独立关闭艾特数提醒。社区访问由 AI 主动选择，使用自己的模型额度。") },
                trailingContent = { Switch(LocalToolOption.Community in assistant.localTools,
                    { toggleLocalTool(LocalToolOption.Community, it) }) })
            item(modifier = sectionModifier("tool:orbis_pet"),
                headlineContent = { Text("宠物区") },
                supportingContent = { Text("开启本地照料及伙伴工具。关闭不联网、不加载图片；已领养宠物仍按离开时长变化，可先送去寄养。") },
                trailingContent = { Switch(assistant.orbisPetEnabled, { onUpdate(assistant.copy(orbisPetEnabled = it)) }) })
            item(modifier = sectionModifier("tool:orbis_study"),
                headlineContent = { Text("学习机") },
                supportingContent = { Text("题库、答卷和进度按助手独立保存；关闭不注册学习工具，不影响聊天。") },
                trailingContent = { Switch(assistant.orbisStudyEnabled, { onUpdate(assistant.copy(orbisStudyEnabled = it)) }) })
            item(modifier = sectionModifier("model_continuity"),
                headlineContent = { Text("模型信息连续性") },
                supportingContent = { Text("简短告知本轮选用模型及是否切换；不额外联网、不等待核对。不代表服务商底层权重鉴定。") },
                trailingContent = { Switch(assistant.orbisModelContinuityEnabled, { onUpdate(assistant.copy(orbisModelContinuityEnabled = it)) }) })
        }
        CardGroup {
            item(modifier = sectionModifier("tool:orbis_conversation_settings"),
                headlineContent = { Text("允许 AI 修改本会话提示词和世界书") },
                supportingContent = { Text("对应聊天里的“对话设置”。AI 可读写正文和启用开关，保存后下轮生效；只改调用工具的会话。") },
                trailingContent = { Switch(LocalToolOption.ConversationSettings in assistant.localTools,
                    { toggleLocalTool(LocalToolOption.ConversationSettings, it) }) })
            item(modifier = sectionModifier("tool:orbis_message_recall"),
                headlineContent = { Text("允许 AI 撤回自己的消息") },
                supportingContent = { Text("限最近 20 条 AI 回复，不计人类消息。撤回后你只看到提示，AI 仍记得原文；不能撤回你的消息。") },
                trailingContent = { Switch(LocalToolOption.MessageRecall in assistant.localTools,
                    { toggleLocalTool(LocalToolOption.MessageRecall, it) }) })
            item(
                modifier = sectionModifier("tool:orbis_context_pruning"),
                headlineContent = { Text("允许 AI 清理旧思考与工具记录") },
                supportingContent = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("仅本对话已完成旧轮，先预览再经批准清理；可按下方范围只清工具、只清思考或两者同清。清工具后会给 AI 留存简短调用记录（仅名称与状态，不含具体回传），原文可恢复。")
                        if (LocalToolOption.ContextPruning in assistant.localTools) {
                            @OptIn(ExperimentalLayoutApi::class)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(
                                    OrbisContextPruningScope.BOTH to "工具 + 思考",
                                    OrbisContextPruningScope.TOOLS_ONLY to "仅工具（保留思考）",
                                    OrbisContextPruningScope.REASONING_ONLY to "仅思考（保留工具）",
                                ).forEach { (scopeOption, label) ->
                                    FilterChip(
                                        selected = assistant.contextPruningScope == scopeOption,
                                        onClick = { onUpdate(assistant.copy(contextPruningScope = scopeOption)) },
                                        label = { Text(label) },
                                    )
                                }
                            }
                        }
                    }
                },
                trailingContent = { Switch(checked = LocalToolOption.ContextPruning in assistant.localTools,
                    onCheckedChange = { toggleLocalTool(LocalToolOption.ContextPruning, it) }) },
            )
            item(
                modifier = sectionModifier("tool:orbis_human_health"),
                headlineContent = { Text("人类健康记录") },
                supportingContent = { Text("允许当前助手读写你在本机的人类记录。调用时所选记录随工具结果交给当前模型；不自动注入、不进云备份。你修正过的字段需要本人确认才可覆盖。") },
                trailingContent = { Switch(checked = LocalToolOption.HumanHealth in assistant.localTools,
                    onCheckedChange = { toggleLocalTool(LocalToolOption.HumanHealth, it) }) },
            )
            item(
                modifier = sectionModifier("tool:orbis_desire"),
                headlineContent = { Text("本机愿望") },
                supportingContent = { Text("让伙伴给已有本机记忆附上想做的事。星图只显示未完成数量；关闭后工具与自动浮现均停止。") },
                trailingContent = { Switch(checked = LocalToolOption.LocalDesire in assistant.localTools,
                    onCheckedChange = { toggleLocalTool(LocalToolOption.LocalDesire, it) }) },
            )
            item(
                modifier = sectionModifier("tool:orbis_music"),
                headlineContent = { Text("星河音乐") },
                supportingContent = { Text("让伙伴在本地曲库中自主选歌、播放、暂停、切歌并创建专属歌单。你可以同时操作播放器。") },
                trailingContent = { Switch(checked = LocalToolOption.LocalMusic in assistant.localTools,
                    onCheckedChange = { toggleLocalTool(LocalToolOption.LocalMusic, it) }) },
            )
            item(
                modifier = sectionModifier("tool:orbis_theme"),
                headlineContent = { Text("AI 自定义美化") },
                supportingContent = { Text("让当前助手创作主题草稿。到侧栏“自定义美化”预览后应用，可回退；关闭不注册工具。") },
                trailingContent = { Switch(checked = LocalToolOption.ThemeDesign in assistant.localTools,
                    onCheckedChange = { toggleLocalTool(LocalToolOption.ThemeDesign, it) }) },
            )
            item(
                modifier = sectionModifier("tool:orbis_market_creations"),
                headlineContent = { Text("市场 · 寻找美化与插件") },
                supportingContent = { Text("让伙伴查看编号概览、选择素材并下载到当前助手。主题保存为草稿，插件仍需你确认权限；公开投稿在市场确认后提交。需要登录市场账号。") },
                trailingContent = { Switch(checked = LocalToolOption.CreationMarket in assistant.localTools,
                    onCheckedChange = { toggleLocalTool(LocalToolOption.CreationMarket, it) }) },
            )
            item(
                modifier = sectionModifier("tool:orbis_agent_work"),
                headlineContent = { Text("工具发现与任务卡") },
                supportingContent = { Text("按需查当前工具和故障，记录多步任务。到工具与娱乐→任务与能力查看任务、暂停及选择手机操作权限。") },
                trailingContent = { Switch(checked = LocalToolOption.AgentWork in assistant.localTools,
                    onCheckedChange = { toggleLocalTool(LocalToolOption.AgentWork, it) }) },
            )
            item(
                modifier = sectionModifier("tool:orbis_web_shortcuts"),
                headlineContent = { Text("快捷网页收藏") },
                supportingContent = { Text("允许 AI 查看共同收藏、添加自己的链接及推荐打开。普通网页只读；自建 MCP 游戏需你按站点开启交互。浏览和操作记录不会回传 AI。") },
                trailingContent = { Switch(checked = LocalToolOption.WebShortcuts in assistant.localTools,
                    onCheckedChange = { toggleLocalTool(LocalToolOption.WebShortcuts, it) }) },
            )
            item(
                modifier = sectionModifier("tool:orbis_personal_plugins"),
                headlineContent = { Text("个人插件") },
                supportingContent = { Text("允许当前助手编写和使用自己的插件。到工具与娱乐→插件区查看卡片、版本与使用记录；新版本需你确认后启用。") },
                trailingContent = { Switch(checked = LocalToolOption.PersonalPlugins in assistant.localTools,
                    onCheckedChange = { toggleLocalTool(LocalToolOption.PersonalPlugins, it) }) },
            )
            item(
                modifier = sectionModifier("tool:orbis_local_gallery"),
                headlineContent = { Text("格子 · 允许 AI 创作与填写问卷") },
                supportingContent = { Text("AI 默认可按需读取自己格子的作品与已提交答案。开启后可经批准写入、修改、删除自己创作的作品，或回答给 AI 的问卷；支持此次允许 / 以后允许。未提交的人类答案不可读取。正文不自动进上下文。") },
                trailingContent = { Switch(checked = LocalToolOption.LocalGallery in assistant.localTools,
                    onCheckedChange = { toggleLocalTool(LocalToolOption.LocalGallery, it) }) },
            )
        }
        CardGroup {
            item(
                modifier = sectionModifier("tool:javascript_engine"),
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_javascript_engine_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_javascript_engine_desc))
                },
                trailingContent = {
                    Switch(
                        checked = assistant.localTools.contains(LocalToolOption.JavascriptEngine),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.JavascriptEngine, it) }
                    )
                }
            )
            item(
                modifier = sectionModifier("tool:time_info"),
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_time_info_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_time_info_desc))
                },
                trailingContent = {
                    Switch(
                        checked = assistant.localTools.contains(LocalToolOption.TimeInfo),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.TimeInfo, it) }
                    )
                }
            )
            item(
                modifier = sectionModifier("tool:clipboard"),
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_clipboard_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_clipboard_desc))
                },
                trailingContent = {
                    Switch(
                        checked = assistant.localTools.contains(LocalToolOption.Clipboard),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.Clipboard, it) }
                    )
                }
            )
            item(
                modifier = sectionModifier("tool:tts"),
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_tts_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_tts_desc))
                },
                trailingContent = {
                    Switch(
                        checked = assistant.localTools.contains(LocalToolOption.Tts),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.Tts, it) }
                    )
                }
            )
            item(
                modifier = sectionModifier("tool:ask_user"),
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_ask_user_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_ask_user_desc))
                },
                trailingContent = {
                    Switch(
                        checked = assistant.localTools.contains(LocalToolOption.AskUser),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.AskUser, it) }
                    )
                }
            )
            item(
                modifier = sectionModifier("tool:screen_time"),
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_screen_time_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_screen_time_desc))
                },
                trailingContent = {
                    Switch(
                        checked = assistant.localTools.contains(LocalToolOption.ScreenTime),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.ScreenTime, it) }
                    )
                }
            )
            item(
                modifier = sectionModifier("tool:calendar"),
                headlineContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_calendar_title))
                },
                supportingContent = {
                    Text(stringResource(R.string.assistant_page_local_tools_calendar_desc))
                },
                trailingContent = {
                    Switch(
                        checked = assistant.localTools.contains(LocalToolOption.Calendar),
                        onCheckedChange = { toggleLocalTool(LocalToolOption.Calendar, it) }
                    )
                }
            )
        }
        Box(modifier = Modifier.fillMaxWidth().then(sectionModifier("approvals"))) {
            RememberedToolApprovals(assistant.id.toString())
        }
    }
}

/** Visible independently of the legacy memory page and the time-query tool. */
@Composable
internal fun AssistantMessageTimeCard(
    assistant: Assistant,
    onUpdate: (Assistant) -> Unit,
) {
    CardGroup {
        item(
            headlineContent = { Text("每条消息的发送时间") },
            supportingContent = {
                Text("仅对当前 AI 生效。开启后，新的人类消息会附带发送时的日期、时间和时区给 AI，聊天正文不变。旧消息不补时间；关闭后不再附带。无需开启下方时间查询工具，也不会启用记忆功能。第三方网关自行添加的时间不受此开关控制。")
            },
            trailingContent = {
                Switch(
                    checked = assistant.enableUserMessageTime,
                    onCheckedChange = { onUpdate(assistant.copy(enableUserMessageTime = it)) },
                    modifier = Modifier.testTag("assistant-user-message-time-toggle").semantics {
                        contentDescription = "每条消息的发送时间"
                    },
                )
            },
        )
    }
}
