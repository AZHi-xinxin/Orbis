package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.ai.provider.ModelType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Download01
import androidx.compose.ui.platform.testTag
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ai.ModelSelector
import me.rerere.rikkahub.ui.components.ui.Select
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.setting.SettingVM
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

/** Existing configuration and connection state only. Opening/expanding never runs a connection test. */
@Composable
fun OrbisSettingsPage(
    vm: SettingVM = koinViewModel(),
    startAtMcp: Boolean = false,
    ownerAssistantId: String? = null,
    conversationId: String? = null,
    initialTarget: String? = null,
    popOnDirectOverlayClose: Boolean = false,
) {
    val navigator = LocalNavController.current
    val toaster = LocalToaster.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val settingsStore = koinInject<SettingsStore>()
    // This is the application's shared manager (also used by SettingVM), not a new client.
    val mcpManager = koinInject<McpManager>()
    val connectionStates by mcpManager.syncingStatus.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    val expandedDefaults = remember(startAtMcp, initialTarget) {
        orbisSettingsExpandedSections(startAtMcp, initialTarget)
    }
    var dmOpen by rememberSaveable(initialTarget) { mutableStateOf(initialTarget == OrbisSettingsTarget.SOUP_DM) }
    var updateOpen by rememberSaveable(initialTarget) { mutableStateOf(initialTarget == OrbisSettingsTarget.VERSION_UPDATE) }
    var connectionsOpen by rememberSaveable(initialTarget) { mutableStateOf(initialTarget == OrbisSettingsTarget.CONNECTIONS) }
    var translationOpen by rememberSaveable(initialTarget) { mutableStateOf(initialTarget == OrbisSettingsTarget.THINKING_TRANSLATION) }
    var connectionExpanded by rememberSaveable(startAtMcp, initialTarget) { mutableStateOf(OrbisSettingsTarget.CONNECTION in expandedDefaults) }
    var mcpExpanded by rememberSaveable(startAtMcp, initialTarget) { mutableStateOf(OrbisSettingsTarget.MCP in expandedDefaults) }
    var displayExpanded by rememberSaveable(startAtMcp, initialTarget) { mutableStateOf(OrbisSettingsTarget.DISPLAY in expandedDefaults) }
    var speechExpanded by rememberSaveable(startAtMcp, initialTarget) { mutableStateOf(OrbisSettingsTarget.SPEECH in expandedDefaults) }
    var dataExpanded by rememberSaveable(startAtMcp, initialTarget) { mutableStateOf(OrbisSettingsTarget.DATA in expandedDefaults) }
    var advancedExpanded by rememberSaveable(startAtMcp, initialTarget) { mutableStateOf(OrbisSettingsTarget.ADVANCED in expandedDefaults) }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = orbisSettingsInitialItem(startAtMcp, initialTarget))

    // Never fall back to a different assistant when the selected identity is missing.
    val selected = orbisSettingsAssistant(settings, ownerAssistantId)
    val boundaryHost = me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(androidx.compose.ui.platform.LocalContext.current)
    val boundaryStates by boundaryHost.states.collectAsStateWithLifecycle()
    val selectedBoundary = selected?.let { boundaryStates[it.id.toString()] }
    val selectedId = selected?.id?.toString()
    val selectedLabel = selected?.let { orbisSettingsLabel(it.name, "默认 AI") }
    val selectedUnavailable = when {
        settings.init -> "正在读取设置"
        ownerAssistantId != null -> "当前会话的 AI 配置已不可用；不会改用其他 AI"
        else -> "没有可用的选中配置"
    }
    val model = selected?.let { settings.findModelById(it.chatModelId ?: settings.chatModelId) }
    val provider = model?.findProvider(settings.providers)
    val ttsProvider = if (settings.init) null else settings.ttsProviders.find { it.id == settings.selectedTTSProviderId }
    val canSave = !settings.init && !saving
    var voiceWakeOpen by rememberSaveable(initialTarget) { mutableStateOf(initialTarget == OrbisSettingsTarget.VOICE_WAKE) }

    // Read the latest store state when the user acts; do not overwrite it from a rendered snapshot.
    fun savePreference(transform: (Settings) -> Settings) {
        if (settings.init || saving) return
        saving = true
        scope.launch {
            try {
                settingsStore.update { current -> if (current.init) current else transform(current) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                toaster.show("设置未能完整保存，请重新进入核对。", type = ToastType.Error)
            } finally {
                saving = false
            }
        }
    }
    fun setSpeechRule(rule: OrbisSpeechRule, checked: Boolean) {
        savePreference { current ->
            val display = current.displaySetting
            val next = OrbisSpeechRules(display.autoPlayTTSAfterGeneration, display.ttsOnlyReadQuoted,
                display.ttsOnlyReadOutsideBrackets).withRule(rule, checked)
            current.copy(displaySetting = display.copy(
                autoPlayTTSAfterGeneration = next.autoRead,
                ttsOnlyReadQuoted = next.quotedOnly,
                ttsOnlyReadOutsideBrackets = next.outsideBrackets,
            ))
        }
    }

    if (connectionsOpen) {
        OrbisConnectionsPage(ownerAssistantId, conversationId) {
            connectionsOpen = false
            if (popOnDirectOverlayClose && initialTarget == OrbisSettingsTarget.CONNECTIONS) {
                navigator.popBackStack()
            }
        }
        return
    }

    OrbisPageSurface {
        val colors = OrbisTheme.colors
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                OrbisPageHeader(
                    title = "系统设置", subtitle = "模型连接、MCP、声音与数据",
                    avatar = { Icon(HugeIcons.Settings03, contentDescription = null) },
                    navigationIcon = { BackButton() }, modifier = Modifier.statusBarsPadding(),
                )
            },
            bottomBar = { OrbisChatDock(currentLabel = "当前 系统设置", ownerAssistantId = ownerAssistantId, conversationId = conversationId) },
        ) { innerPadding ->
            LazyColumn(
                state = listState, modifier = Modifier.fillMaxSize().padding(innerPadding),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Keep this as a single item: MCP is always index 1 for the existing deep link.
                item("connection") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = colors.panel,
                            shape = RoundedCornerShape(20.dp),
                            border = BorderStroke(1.dp, colors.border.copy(alpha = .65f)),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text("SETTINGS", fontSize = 10.sp, lineHeight = 14.sp, letterSpacing = 1.5.sp,
                                    fontWeight = FontWeight.Bold, color = colors.onSand)
                                Text("日常高频，复杂折叠", fontSize = 23.sp, lineHeight = 29.sp,
                                    fontWeight = FontWeight.Bold, color = colors.ink,
                                    modifier = Modifier.semantics { heading() })
                                Text("连接与数据集中管理；外观在聊天侧栏，手机权限在「后台与权限」。",
                                    fontSize = 11.sp, lineHeight = 17.sp, color = colors.mutedInk)
                            }
                        }
                        OrbisSettingsSection("模型与连接", "自定义接口与当前 AI 的模型", "◉",
                            connectionExpanded, { connectionExpanded = !connectionExpanded }) {
                            if (selected != null && canSave) {
                                ModelSelector(
                                    modelId = selected.chatModelId ?: settings.chatModelId,
                                    providers = settings.providers,
                                    type = ModelType.CHAT,
                                    modifier = Modifier.fillMaxWidth(),
                                    onSelect = { chosen ->
                                        savePreference { current ->
                                            current.copy(assistants = current.assistants.map { assistant ->
                                                if (assistant.id == selected.id) assistant.copy(chatModelId = chosen.id) else assistant
                                            })
                                        }
                                    },
                                )
                            }
                            if (model == null && !settings.init) {
                                OrbisSettingsNote("先添加连接，再添加模型；已有模型可直接点击「选择模型」。")
                            }
                            OrbisSettingsFact("所选 AI", selectedLabel ?: selectedUnavailable)
                            OrbisSettingsFact("聊天模型", model?.let {
                                orbisSettingsLabel(it.displayName.ifBlank { it.modelId }, "已配置模型（名称已隐藏）")
                            } ?: if (settings.init) "正在读取" else "尚未选择")
                            OrbisSettingsFact("连接", provider?.let {
                                orbisSettingsLabel(it.name, "已配置提供商（名称已隐藏）") +
                                    if (it.enabled) " · 配置已开启" else " · 配置已关闭"
                            } ?: "选择模型后显示")
                            OrbisSettingsNote("连接健康：尚未检查")
                            OrbisSettingsLink("自定义连接与模型", "管理已有连接，或填写自己的接口地址和模型",
                                { navigator.navigate(Screen.SettingProvider) })
                            OrbisGatewayModelEntry(ownerAssistantId = ownerAssistantId)
                            OrbisChatGptPlanEntry()
                            OrbisProactiveDecisionEntry()
                        }
                        OrbisCloudSettingsEntry()
                        OrbisSettingsCardLink("连接管理", "ST 星盘 · TechHub · 咨询室", HugeIcons.Connect,
                            modifier = Modifier.testTag("open-connection-management")) { connectionsOpen = true }
                    }
                }
                item("mcp") {
                    OrbisSettingsSection("MCP 与工具", "服务状态与 AI 选用", "⌁",
                        mcpExpanded, { mcpExpanded = !mcpExpanded }) {
                        OrbisSettingsNote(selectedLabel?.let {
                            if (ownerAssistantId != null) "当前会话的 AI 配置：$it（影响同配置会话）"
                            else "当前 AI 配置：$it（影响同配置会话）"
                        } ?: selectedUnavailable)
                        selectedBoundary?.let { OrbisSettingsNote("当前 AI 选择版本：${it.revision}；连接状态是共用服务状态。") }
                        if (settings.init) {
                            OrbisSettingsFact("服务列表", "正在读取")
                        } else if (settings.mcpServers.isEmpty()) {
                            OrbisSettingsFact("服务列表", "尚未添加 MCP 服务")
                        } else {
                            settings.mcpServers.forEach { server ->
                                val summary = orbisMcpOverview(server.commonOptions.enable,
                                    selected?.let { server.id in it.mcpServers }, connectionStates[server.id],
                                    aiPermitted = selectedBoundary?.permits("mcp", server.id.toString()) != false,
                                    aiHidden = selectedBoundary?.hidden("mcp", server.id.toString()) == true)
                                Surface(color = colors.raisedPanel, shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, colors.border.copy(alpha = .6f))) {
                                    Column(Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 9.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(orbisSettingsLabel(server.commonOptions.displayTitle, "未命名服务"),
                                            fontSize = 12.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = colors.ink)
                                        Text(summary.configured + " · " + summary.selected, fontSize = 10.sp,
                                            lineHeight = 15.sp, color = colors.mutedInk)
                                        Text(summary.connection, fontSize = 10.sp, lineHeight = 15.sp, color = colors.mutedInk)
                                    }
                                }
                            }
                        }
                        OrbisSettingsLink("添加、导入与高级管理", "管理全局服务连接与授权，不更改 AI 选用",
                            { navigator.navigate(Screen.SettingMcp) })
                        OrbisSettingsLink("管理当前 AI 的选用", selectedLabel?.let { "所选配置：$it" } ?: selectedUnavailable,
                            selectedId?.let { id -> { navigator.navigate(Screen.AssistantMcp(id)) } })
                        OrbisSettingsLink("云端工具授权 · 可选", "仅用于远端服务；本机共读、花园与海龟汤无需此授权",
                            { navigator.navigate(Screen.OrbisCloudToolCredentials) })
                        OrbisSettingsLink("独立 DM API", "海龟汤主持专用，不沿用主聊天上下文", { dmOpen = true })
                    }
                }
                item("display") {
                    OrbisSettingsSection("聊天偏好", "用量摘要与阅读交互", "◐",
                        displayExpanded, { displayExpanded = !displayExpanded }) {
                        OrbisSettingsLink("打开聊天偏好", "宫格管理发送、滚动、用量与阅读方式",
                            { navigator.navigate(Screen.SettingPreferencesGeneral) })
                        OrbisSettingsLink("思考翻译", if (settings.displaySetting.reasoningTranslationEnabled)
                            "小图标、目标语言与自动翻译" else "已关闭 · 图标和自动翻译均隐藏",
                            { translationOpen = true })
                    }
                }
                item("speech") {
                    OrbisSettingsSection("语音与朗读", "声音与自动朗读规则", "◖",
                        speechExpanded, { speechExpanded = !speechExpanded }) {
                        OrbisSettingsLink("语音唤醒", "最多三个唤醒词 · 可绑定同一窗口 · 支持后台与锁屏", { voiceWakeOpen = true })
                        OrbisSettingsNote("本 App 全局，影响所有会话")
                        OrbisSettingsFact("朗读服务", if (settings.init) "正在读取" else
                            ttsProvider?.let { orbisSettingsLabel(it.name, "已配置服务（名称已隐藏）") }
                                ?: "未找到已选择的服务")
                        OrbisSettingsFact("默认播放语速", if (settings.init) "正在读取" else
                            orbisSavedPlaybackSpeed(settings.defaultTTSPlaybackSpeed))
                        if (canSave) Select(
                            options = (5..20).map { it / 10f },
                            selectedOption = settings.defaultTTSPlaybackSpeed,
                            onOptionSelected = { speed -> savePreference { it.copy(defaultTTSPlaybackSpeed = speed) } },
                            optionToString = { "${it}×" },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OrbisSettingsToggle("生成结束后自动朗读", "回复完成后自动播放声音",
                            settings.displaySetting.autoPlayTTSAfterGeneration, canSave) { setSpeechRule(OrbisSpeechRule.AUTO_READ, it) }
                        OrbisSettingsDivider()
                        OrbisSettingsToggle("仅朗读引号内内容", "只读被引号包围的文字",
                            settings.displaySetting.ttsOnlyReadQuoted, canSave) { setSpeechRule(OrbisSpeechRule.QUOTED_ONLY, it) }
                        OrbisSettingsDivider()
                        OrbisSettingsToggle("跳过括号内内容", "朗读时略过括号中的文字",
                            settings.displaySetting.ttsOnlyReadOutsideBrackets, canSave) { setSpeechRule(OrbisSpeechRule.OUTSIDE_BRACKETS, it) }
                        OrbisSettingsLink("语音服务与音色 · 高级", "选择朗读服务、音色和语音识别",
                            { navigator.navigate(Screen.SettingSpeech) })
                    }
                }
                item("data") {
                    OrbisSettingsSection("本地数据与诊断", "备份、恢复与请求记录", "◔",
                        dataExpanded, { dataExpanded = !dataExpanded }) {
                        OrbisSettingsLink("备份与恢复", "导出或恢复本机数据",
                            { navigator.navigate(Screen.Backup) })
                        OrbisSettingsLink("收藏夹", "查看已收藏的正文与思考快照",
                            { navigator.navigate(Screen.Favorite) })
                        OrbisSettingsNote("当前备份 ZIP 不包含图片表情库和工作区，卸载前请另行备份。")
                        OrbisSettingsLink("请求日志", "查看已有请求记录", { navigator.navigate(Screen.Log) })
                        OrbisSettingsNote("原始日志可能含聊天内容和连接信息，请勿直接公开分享。")
                    }
                }
                item("advanced") {
                    OrbisSettingsCardLink("版本更新与回退", "查看更新说明、备份提示与官方安装包", HugeIcons.Download01,
                        modifier = Modifier.padding(bottom = 10.dp).testTag("open-version-updates")) { updateOpen = true }
                    OrbisSettingsSection("高级连接与通知", "更多模型、网络与通知选项", "⋯",
                        advancedExpanded, { advancedExpanded = !advancedExpanded }) {
                        OrbisSettingsLink("默认模型与提示词", "各项功能使用的模型与提示词",
                            { navigator.navigate(Screen.SettingModels) })
                        OrbisSettingsLink("网络搜索", "搜索提供商与选项", { navigator.navigate(Screen.SettingSearch) })
                        OrbisSettingsLink("网页端连接", "网页服务、端口与访问配置", { navigator.navigate(Screen.SettingWeb) })
                        OrbisSettingsLink("网络偏好", "连接与请求的网络设置", { navigator.navigate(Screen.SettingPreferencesNetwork) })
                        OrbisSettingsLink("通知与后台悬浮窗", "生成完成通知、后台 AI 头像悬浮球与快速回复", { navigator.navigate(Screen.SettingPreferencesNotification) })
                        OrbisSettingsLink("赞助与发电致谢", "爱发电支持 Orbis 后续开发 · 查看赞助用户列表", { navigator.navigate(Screen.SettingDonate) })
                        OrbisSettingsLink("关于与开源许可", "版本信息与保留的第三方许可证", { navigator.navigate(Screen.SettingAbout) })
                    }
                }
            }
        }
    }
    if (voiceWakeOpen) VoiceWakeSettingsDialog(onDismiss = { voiceWakeOpen = false })
    if (dmOpen) OrbisSoupDmSettingsDialog(onDismiss = { dmOpen = false })
    if (updateOpen) OrbisUpdateDialog(onDismiss = { updateOpen = false }, providers = settings.providers)
    if (translationOpen) me.rerere.rikkahub.ui.components.message.ReasoningTranslationSettingsDialog(
        settings = settings,
        onDismiss = { translationOpen = false },
        onSave = { enabled, auto, tag ->
            savePreference { current -> current.copy(displaySetting = current.displaySetting.copy(
                reasoningTranslationEnabled = enabled, autoTranslateReasoning = auto,
                reasoningTranslationLanguage = tag)) }
            translationOpen = false
        },
        onModel = { id -> savePreference { it.copy(translateModeId = id) } },
    )
}
