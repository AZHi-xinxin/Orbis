package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.AiBrain01
import me.rerere.hugeicons.stroke.Calendar03
import me.rerere.hugeicons.stroke.Connect
import me.rerere.hugeicons.stroke.Favourite
import me.rerere.hugeicons.stroke.Files02
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.Package
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkahub.data.ai.tools.orbisToolGroupsForLauncher
import me.rerere.rikkahub.data.ai.tools.withStoppedToolGroup
import androidx.compose.ui.platform.testTag
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.orbis.spaces.CompanionSpaceSection
import me.rerere.rikkahub.ui.components.ai.OrbisStickerPanel
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.pages.setting.SettingVM
import org.koin.androidx.compose.koinViewModel

/** One entry per capability. Configuration belongs to system settings, not this launcher. */
@Composable
fun OrbisToolsPage(
    vm: SettingVM = koinViewModel(),
    ownerAssistantId: String? = null,
    conversationId: String? = null,
    initialToolId: String? = null,
    popOnDirectClose: Boolean = false,
) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val owner = orbisToolsScope(settings, ownerAssistantId, conversationId)?.assistant?.id?.toString()
    if (owner == null) OrbisInterfaceTheme { OrbisToolsContent(vm, ownerAssistantId, conversationId, initialToolId, popOnDirectClose) }
    else AssistantThemeProvider(owner) { OrbisInterfaceTheme { OrbisToolsContent(vm, ownerAssistantId, conversationId, initialToolId, popOnDirectClose) } }
}

@Composable private fun OrbisToolsContent(
    vm: SettingVM,
    ownerAssistantId: String?,
    conversationId: String?,
    initialToolId: String? = null,
    popOnDirectClose: Boolean = false,
) {
    val navigator = LocalNavController.current
    val workspace = LocalOrbisWorkspace.current
    val settings by vm.settings.collectAsStateWithLifecycle()
    val ownerScope = orbisToolsScope(settings, ownerAssistantId, conversationId)
    val selected = ownerScope?.assistant
    var directDismissed by rememberSaveable(initialToolId) { mutableStateOf(false) }
    fun startsOpen(id: String): Boolean = !directDismissed && initialToolId == id
    fun closeOverlay(id: String, reset: () -> Unit) {
        reset()
        if (popOnDirectClose && initialToolId == id && !directDismissed) {
            directDismissed = true
            navigator.popBackStack()
        }
    }
    var showToolCatalog by rememberSaveable(initialToolId, selected?.id?.toString()) { mutableStateOf(startsOpen("TOOL_CATALOG")) }
    var showIntroduction by rememberSaveable { mutableStateOf(false) }
    val introductionOwner = if (ownerAssistantId != null || conversationId != null)
        if (selected == null && !settings.init) "原助手或会话入口不可用，请从原聊天重新打开；没有切换到其他助手。"
        else "格子、秘密基地与生图作品归当前会话的助手所有；不会更改全局助手。"
        else "这是通用工具入口，内容归属上方显示的全局助手。"
    var showGames by rememberSaveable(initialToolId) { mutableStateOf(startsOpen("GAMES")) }
    var showStickers by rememberSaveable(initialToolId) { mutableStateOf(startsOpen("STICKERS")) }
    var showPet by rememberSaveable(initialToolId, selected?.id?.toString()) { mutableStateOf(startsOpen("PET")) }
    var showStudy by rememberSaveable(initialToolId, selected?.id?.toString()) { mutableStateOf(startsOpen("STUDY")) }
    var showMusic by rememberSaveable(initialToolId) { mutableStateOf(startsOpen("MUSIC")) }
    var showPlugins by rememberSaveable(initialToolId, selected?.id?.toString()) { mutableStateOf(startsOpen("PLUGINS")) }
    var showAgentWork by rememberSaveable(initialToolId, selected?.id?.toString()) { mutableStateOf(startsOpen("AGENT_WORK")) }
    var showHealth by rememberSaveable(initialToolId) { mutableStateOf(startsOpen("HUMAN_HEALTH")) }
    var showBody by rememberSaveable(initialToolId, selected?.id?.toString()) { mutableStateOf(startsOpen("BODY")) }
    val activityScope = rememberCoroutineScope()
    val activitySettings = org.koin.compose.koinInject<me.rerere.rikkahub.data.datastore.SettingsStore>()
    var showCalls by rememberSaveable(initialToolId, selected?.id?.toString()) { mutableStateOf(startsOpen("CALLS")) }
    var showConnections by rememberSaveable(initialToolId, selected?.id?.toString()) { mutableStateOf(startsOpen("CONNECTIONS")) }
    var showGallery by rememberSaveable(initialToolId, selected?.id?.toString()) { mutableStateOf(startsOpen("GALLERY")) }
    var showMarket by rememberSaveable(initialToolId, selected?.id?.toString()) { mutableStateOf(startsOpen("MARKET")) }
    var showTopicReminder by rememberSaveable(initialToolId, selected?.id?.toString()) { mutableStateOf(startsOpen("TOPIC_REMINDER")) }
    var showCommunity by rememberSaveable(initialToolId) { mutableStateOf(startsOpen("COMMUNITY")) }
    var showWerewolf by rememberSaveable(initialToolId) { mutableStateOf(startsOpen("BOARDGAMES")) }
    var showTabletop by rememberSaveable(initialToolId) { mutableStateOf(startsOpen("TABLETOP")) }
    var showEncounter by rememberSaveable(initialToolId, selected?.id?.toString()) { mutableStateOf(startsOpen("ENCOUNTER")) }
    var showPrivateRoom by rememberSaveable(initialToolId, selected?.id?.toString()) { mutableStateOf(startsOpen("PRIVATE_ROOM")) }
    var companionSpace by rememberSaveable(initialToolId, selected?.id?.toString()) {
        mutableStateOf(
            when {
                startsOpen("SECRET_BASE") -> CompanionSpaceSection.SECRET
                startsOpen("SHARED_SPACE") -> CompanionSpaceSection.SOCIAL
                startsOpen("PHOTO_WALL") -> CompanionSpaceSection.PHOTOS
                else -> null
            }
        )
    }
    val context = LocalContext.current
    var galleryName by remember(selected?.id) { mutableStateOf("") }
    LaunchedEffect(selected?.id, showGallery) {
        if (!showGallery && selected != null) galleryName = withContext(Dispatchers.IO) {
            runCatching { me.rerere.rikkahub.data.orbis.gallery.openGallery(context, selected.id.toString()).snapshot().customName }.getOrDefault("")
        }
    }
    val chatService = org.koin.compose.koinInject<me.rerere.rikkahub.service.ChatService>()

    OrbisPageSurface {
        val colors = OrbisTheme.colors
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                OrbisPageHeader(title = "工具与娱乐", subtitle = selected?.let { "内容归属：${it.name.ifBlank { "未命名助手" }}" }
                    ?: if (settings.init) "正在读取助手配置…" else "助手配置不可用，未切换到其他助手",
                    avatar = { Icon(HugeIcons.Package, contentDescription = null) },
                    titleAccessory = {
                        IconButton(onClick = { showIntroduction = true },
                            modifier = Modifier.testTag("tools-help-button")) {
                            Icon(HugeIcons.Idea01, "工具与娱乐使用说明", Modifier.size(22.dp), tint = colors.accent)
                        }
                    },
                    navigationIcon = { BackButton() }, modifier = Modifier.statusBarsPadding())
            },
            bottomBar = { OrbisChatDock(currentLabel = "当前 工具", ownerAssistantId = ownerAssistantId, conversationId = conversationId) },
        ) { innerPadding ->
            val launcher = remember(context, selected?.id) { selected?.let {
                me.rerere.rikkahub.data.orbis.theme.openThemes(context, it.id.toString())
            } }
            OrbisLauncherGrid(launcher, Modifier.fillMaxSize().padding(innerPadding), header = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OrbisTodayCareCard(
                        assistantId = selected?.id?.toString(),
                        assistantName = selected?.name.orEmpty(),
                    )
                    OrbisInterfaceActionButton(onClick = { showToolCatalog = true },
                        enabled = selected != null && !settings.init,
                        modifier = Modifier.fillMaxWidth().testTag("open-ai-tool-catalog")) {
                        Text("AI工具目录 · 分组管理")
                    }
                    }
            }, assistantName = selected?.name.orEmpty(), toolGroupsForEntry = ::orbisToolGroupsForLauncher,
                onStopToolGroups = if (selected != null && !settings.init) {
                    { ids: Set<String> ->
                        val capturedOwner = selected.id.toString()
                        activitySettings.update { latest ->
                            ids.fold(latest) { current, group ->
                                current.withStoppedToolGroup(capturedOwner, group, true)
                            }
                        }
                    }
                } else null, onOpenToolCatalog = { showToolCatalog = true }) { id, editing, tileModifier ->
                val item = orbisToolEntries.firstOrNull { it.destination.name == id }
                if (item != null) {
                    val enabled = item.destination !in setOf(OrbisToolDestination.LOCAL_CAPABILITIES,
                        OrbisToolDestination.GALLERY, OrbisToolDestination.MARKET, OrbisToolDestination.COMMUNITY, OrbisToolDestination.PRIVATE_ROOM,
                        OrbisToolDestination.SECRET_BASE, OrbisToolDestination.SHARED_SPACE, OrbisToolDestination.PHOTO_WALL,
                        OrbisToolDestination.CHARACTER, OrbisToolDestination.IMAGE_WORKSHOP, OrbisToolDestination.PET,
                        OrbisToolDestination.STUDY, OrbisToolDestination.BODY, OrbisToolDestination.HUMAN_HEALTH,
                        OrbisToolDestination.PLUGINS) || selected != null
                    val tile = if (item.destination == OrbisToolDestination.GALLERY) item.copy(title = "${galleryName.ifBlank { selected?.name?.ifBlank { "伙伴" } ?: "伙伴" }}的格子") else item
                    ToolsTile(tile, enabled, tileModifier) { if (!editing) {
when (item.destination) {
                                                        OrbisToolDestination.MUSIC -> showMusic = true
                                                        OrbisToolDestination.PLUGINS -> showPlugins = true
                                                        OrbisToolDestination.PET -> showPet = true
                                                        OrbisToolDestination.STUDY -> showStudy = true
                                                        OrbisToolDestination.BODY -> showBody = true
                                                        OrbisToolDestination.HUMAN_HEALTH -> showHealth = true
                                                        OrbisToolDestination.WORKSPACE -> navigator.navigate(Screen.Workspaces)
                                                        OrbisToolDestination.ATTACHMENTS -> navigator.navigate(Screen.SettingFiles)
                                                        OrbisToolDestination.LOCAL_CAPABILITIES -> selected?.id?.toString()?.let {
                                                            navigator.navigate(Screen.AssistantLocalTool(it))
                                                        }
                                                        OrbisToolDestination.IMAGE_WORKSHOP -> ownerScope?.let { navigator.navigate(it.imageWorkshopRoute()) }
                                                        OrbisToolDestination.GAMES -> {
                                                            val gameOriginConversationId = ownerScope?.conversationId ?: conversationId
                                                            if (workspace != null) {
                                                                workspace.openFullscreenGame(
                                                                    OrbisActiveGameSession.GameSheet(
                                                                        assistantId = selected?.id?.toString(),
                                                                        originConversationId = gameOriginConversationId,
                                                                    )
                                                                )
                                                            } else {
                                                                showGames = true
                                                            }
                                                        }
                                                        OrbisToolDestination.STICKERS -> showStickers = true
                                                        OrbisToolDestination.BLUETOOTH_TOY -> navigator.navigate(Screen.OrbisToy)
                                                        OrbisToolDestination.GALLERY -> showGallery = true
                                                        OrbisToolDestination.MARKET -> showMarket = true
                                                        OrbisToolDestination.COMMUNITY -> showCommunity = true
                                                        OrbisToolDestination.SCHEDULE -> navigator.navigate(Screen.OrbisSchedule)
                                                        OrbisToolDestination.PRIVATE_ROOM -> showPrivateRoom = true
                                                        OrbisToolDestination.SECRET_BASE -> companionSpace = CompanionSpaceSection.SECRET
                                                        OrbisToolDestination.SHARED_SPACE -> companionSpace = CompanionSpaceSection.SOCIAL
                                                        OrbisToolDestination.PHOTO_WALL -> companionSpace = CompanionSpaceSection.PHOTOS
                                                        OrbisToolDestination.CHARACTER -> selected?.let {
                                                            me.rerere.rikkahub.ui.activity.OrbisCharacterActivity.launch(context, it.id.toString())
                                                        }
                                                    }
                    } }
                } else {
                    val action: () -> Unit = { if (!editing) when (id) {
                        "TABLETOP" -> {
                            if (workspace != null && selected != null) {
                                workspace.openFullscreenGame(
                                    OrbisActiveGameSession.Tabletop(
                                        sessionId = OrbisActiveGameSession.tabletopSessionId(selected.id.toString(), "tabletop"),
                                        assistantId = selected.id.toString(),
                                        originConversationId = ownerScope?.conversationId,
                                        gameKind = "tabletop",
                                    )
                                )
                            } else {
                                showTabletop = true
                            }
                        }
                        "BOARDGAMES" -> showWerewolf = true
                        "ENCOUNTER" -> {
                            val encounterConvId = ownerScope?.conversationId ?: conversationId
                            if (workspace != null && selected != null) {
                                workspace.openFullscreenGame(
                                    OrbisActiveGameSession.Encounter(
                                        sessionId = OrbisActiveGameSession.encounterSessionId(selected.id.toString()),
                                        assistantId = selected.id.toString(),
                                        originConversationId = encounterConvId,
                                    )
                                )
                            } else {
                                showEncounter = true
                            }
                        }
                        "TOPIC_REMINDER" -> showTopicReminder = true
                        "AGENT_WORK" -> showAgentWork = true
                        "CONNECTIONS" -> showConnections = true
                        "CALLS" -> showCalls = true
                    } }
                    if (id in setOf("TOPIC_REMINDER", "AGENT_WORK", "CONNECTIONS", "CALLS")) {
                        val label = when (id) {
                            "TOPIC_REMINDER" -> "✧ 开启 AI 话题提醒"
                            "AGENT_WORK" -> "任务与能力 · 工具诊断与手机操作"
                            "CONNECTIONS" -> {
                                val pending = settings.connectionProposals.count { it.owner == selected?.id?.toString() && it.status == "pending" }
                                if (pending > 0) "AI 连接建议 · $pending 条待查看" else "AI 连接建议 · 原生配置与以后允许"
                            }
                            else -> "通话记录 · 摘要与完整文字记录"
                        }
                        OrbisInterfaceActionButton(onClick = action, enabled = selected != null, modifier = tileModifier,
                            contentPadding = PaddingValues(horizontal = if (editing) 48.dp else 16.dp, vertical = 8.dp)) { Text(label) }
                    } else if (id == "ENCOUNTER") {
                        OrbisEncounterBannerCard(
                            title = me.rerere.rikkahub.data.orbis.theme.themeLauncherCatalog.getValue(id),
                            subtitle = "双人原野 · 与当前助手同游",
                            badgeText = "进入原野 ›",
                            onClick = action,
                            modifier = tileModifier,
                            enabled = selected != null,
                        )
                    } else {
                        OrbisToolEntryCard(
                            me.rerere.rikkahub.data.orbis.theme.themeLauncherCatalog.getValue(id),
                            if (id == "TABLETOP") "星夜圆桌 · 人机搭档" else "狼人杀 · 你画我猜",
                            onClick = action, modifier = tileModifier, enabled = selected != null,
                        ) {
                            Icon(
                                if (id == "TABLETOP") HugeIcons.Files02 else HugeIcons.Sparkles,
                                null, Modifier.size(30.dp), tint = colors.indigo,
                            )
                        }
                    }
                }
            }
        }
        if (showIntroduction) OrbisToolsHelpDialog(introductionOwner) { showIntroduction = false }
        if (showToolCatalog && selected != null)
            OrbisToolCatalogManager(selected.id.toString()) { closeOverlay("TOOL_CATALOG") { showToolCatalog = false } }
        if (showGames) {
            val gameOriginConversationId = ownerScope?.conversationId ?: conversationId
            if (workspace != null) {
                LaunchedEffect(Unit) {
                    workspace.openFullscreenGame(
                        OrbisActiveGameSession.GameSheet(
                            assistantId = selected?.id?.toString(),
                            originConversationId = gameOriginConversationId,
                        )
                    )
                    closeOverlay("GAMES") { showGames = false }
                }
            } else {
                OrbisGameSheet(
                    onDismiss = { closeOverlay("GAMES") { showGames = false } },
                    originConversationId = gameOriginConversationId,
                )
            }
        }
        if (showMusic) me.rerere.rikkahub.ui.pages.orbis.music.MusicLibraryLauncher(selected?.name ?: "AI") { closeOverlay("MUSIC") { showMusic = false } }
        if (selected != null) key(selected.id) {
            if (showAgentWork) AgentWorkbenchPage(selected.id.toString()) { closeOverlay("AGENT_WORK") { showAgentWork = false } }
            if (showPlugins) me.rerere.rikkahub.ui.pages.orbis.plugins.PluginLibraryPage(selected.id.toString(), selected.name,
                conversationId, close = { closeOverlay("PLUGINS") { showPlugins = false } })
            if (showHealth) OrbisHealthPage { closeOverlay("HUMAN_HEALTH") { showHealth = false } }
            if (showBody) OrbisBodyDetails(selected.id.toString(), conversationId) { closeOverlay("BODY") { showBody = false } }
            if (showConnections) OrbisConnectionProposals(selected.id.toString(), onClose = { closeOverlay("CONNECTIONS") { showConnections = false } })
            if (showPet) OrbisPetPage(selected.id.toString(), selected.name, selected.orbisPetEnabled,
                onToggle = { value -> activityScope.launch { activitySettings.update { current ->
                    current.copy(assistants = current.assistants.map { if(it.id == selected.id) it.copy(orbisPetEnabled = value) else it })
                } } }, onClose = { closeOverlay("PET") { showPet = false } }, conversationId = conversationId)
            if (showStudy) OrbisStudyPage(selected.id.toString(), selected.name, selected.orbisStudyEnabled,
                onToggle = { value -> activityScope.launch { activitySettings.update { current ->
                    current.copy(assistants = current.assistants.map { if(it.id == selected.id) it.copy(orbisStudyEnabled = value) else it })
                } } }, onClose = { closeOverlay("STUDY") { showStudy = false } })
            companionSpace?.let { space ->
                val spaceKey = when (space) {
                    CompanionSpaceSection.SECRET -> "SECRET_BASE"
                    CompanionSpaceSection.SOCIAL -> "SHARED_SPACE"
                    CompanionSpaceSection.PHOTOS -> "PHOTO_WALL"
                }
                OrbisCompanionSpacesPage(selected.id.toString(), selected.name,
                    space, onClose = { closeOverlay(spaceKey) { companionSpace = null } })
            }
            if (showPrivateRoom) OrbisPrivateRoomPage(selected.id.toString(), selected.name,
                onClose = { closeOverlay("PRIVATE_ROOM") { showPrivateRoom = false } })
            if (showGallery) OrbisGalleryPage(selected.id.toString(), selected.name, onClose = { closeOverlay("GALLERY") { showGallery = false } })
            if (showMarket) me.rerere.rikkahub.ui.pages.orbis.market.OrbisMarketPage(selected.id.toString(), conversationId) { closeOverlay("MARKET") { showMarket = false } }
            if (showTopicReminder) me.rerere.rikkahub.ui.pages.orbis.market.TopicReminderPanel(selected.id.toString(),conversationId) { closeOverlay("TOPIC_REMINDER") { showTopicReminder = false } }
            if (showCommunity) me.rerere.rikkahub.ui.pages.orbis.community.CommunityPage(selected.id.toString()) { closeOverlay("COMMUNITY") { showCommunity = false } }
            if (showWerewolf) OrbisTabletopPage(selected.id.toString(),ownerScope.conversationId,gameKind="boardgames") { closeOverlay("BOARDGAMES") { showWerewolf = false } }
            if (showTabletop) {
                if (workspace != null) {
                    LaunchedEffect(selected.id) {
                        workspace.openFullscreenGame(
                            OrbisActiveGameSession.Tabletop(
                                sessionId = OrbisActiveGameSession.tabletopSessionId(selected.id.toString(), "tabletop"),
                                assistantId = selected.id.toString(),
                                originConversationId = ownerScope.conversationId,
                                gameKind = "tabletop",
                            )
                        )
                        closeOverlay("TABLETOP") { showTabletop = false }
                    }
                } else {
                    OrbisTabletopPage(selected.id.toString(),ownerScope.conversationId) { closeOverlay("TABLETOP") { showTabletop = false } }
                }
            }
            if (showEncounter) {
                val encounterConvId = ownerScope?.conversationId ?: conversationId
                if (workspace != null) {
                    LaunchedEffect(selected.id) {
                        workspace.openFullscreenGame(
                            OrbisActiveGameSession.Encounter(
                                sessionId = OrbisActiveGameSession.encounterSessionId(selected.id.toString()),
                                assistantId = selected.id.toString(),
                                originConversationId = encounterConvId,
                            )
                        )
                        closeOverlay("ENCOUNTER") { showEncounter = false }
                    }
                } else {
                    OrbisEncounterPage(
                        assistantId = selected.id.toString(),
                        originConversationId = encounterConvId,
                        close = { closeOverlay("ENCOUNTER") { showEncounter = false } },
                    )
                }
            }
            if (showCalls) OrbisVoiceCallHistorySheet(chatService.voiceCalls,
                assistantId = selected.id.toString(), onRetry = chatService::retryVoiceCallArchive,
                onDismiss = { closeOverlay("CALLS") { showCalls = false } })
        }
        if (showStickers) AlertDialog(
            onDismissRequest = { closeOverlay("STICKERS") { showStickers = false } }, containerColor = colors.panel,
            title = { Text("你和伙伴的表情库", fontSize = 18.sp) },
            text = { OrbisStickerPanel() },
            confirmButton = { TextButton(onClick = { closeOverlay("STICKERS") { showStickers = false } }) { Text("完成") } },
        )
    }
}

@Composable
internal fun ToolsTile(item: OrbisToolEntry, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = OrbisTheme.colors
    val artwork = when (item.destination) {
        OrbisToolDestination.GAMES -> OrbisEntryArtwork.ARCADE
        OrbisToolDestination.SECRET_BASE -> OrbisEntryArtwork.SEALED_LETTER
        OrbisToolDestination.MARKET -> OrbisEntryArtwork.SEALED_LETTER
        OrbisToolDestination.PRIVATE_ROOM -> OrbisEntryArtwork.PRIVATE_ROOM
        else -> null
    }
    if (artwork != null) {
        OrbisDecorativeEntryCard(artwork, item.title, if (enabled) item.subtitle else "请先选择 AI 配置",
            onClick, modifier, enabled, compact = true)
        return
    }
    val icon = when (item.destination) {
        OrbisToolDestination.WORKSPACE -> HugeIcons.Folder01
        OrbisToolDestination.ATTACHMENTS -> HugeIcons.Files02
        OrbisToolDestination.LOCAL_CAPABILITIES -> HugeIcons.AiBrain01
        OrbisToolDestination.STICKERS -> HugeIcons.Sparkles
        OrbisToolDestination.PLUGINS -> HugeIcons.Sparkles
        OrbisToolDestination.BLUETOOTH_TOY -> HugeIcons.Connect
        OrbisToolDestination.GALLERY -> HugeIcons.Package
        OrbisToolDestination.SCHEDULE -> HugeIcons.Calendar03
        OrbisToolDestination.SHARED_SPACE, OrbisToolDestination.BODY, OrbisToolDestination.HUMAN_HEALTH -> HugeIcons.Favourite
        OrbisToolDestination.PHOTO_WALL, OrbisToolDestination.IMAGE_WORKSHOP -> HugeIcons.Image02
        else -> HugeIcons.Package
    }
    OrbisToolEntryCard(item.title, if (enabled) item.subtitle else "请先选择 AI 配置",
        onClick, modifier, enabled) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(30.dp), tint = colors.indigo)
    }
}
