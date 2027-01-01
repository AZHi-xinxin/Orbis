package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.data.orbis.privateroom.hasPrivateRoomToolContent

import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.data.model.orbisStartupContentReady
import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisDeepSeekStyle

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.adaptive.currentWindowDpSize
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import dev.chrisbanes.haze.hazeSource
import me.rerere.rikkahub.data.orbis.theme.hasMaterial
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.datetime.toInstant
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.LeftToRightListBullet
import me.rerere.hugeicons.stroke.Menu03
import me.rerere.hugeicons.stroke.MessageAdd01
import me.rerere.rikkahub.R
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.ui.pages.orbis.OrbisChatDock
import me.rerere.rikkahub.ui.pages.orbis.OrbisManualEntry
import me.rerere.rikkahub.ui.pages.orbis.OrbisContextBudgetButton
import me.rerere.rikkahub.data.orbis.theme.nativeContextFrame
import me.rerere.rikkahub.data.orbis.theme.nativeContextMeter
import me.rerere.rikkahub.data.model.deriveOrbisContextBudget
import me.rerere.rikkahub.data.ai.compaction.estimateCurrentContext
import me.rerere.rikkahub.data.ai.compaction.CompactionContextEstimate
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import androidx.compose.runtime.snapshotFlow
import me.rerere.rikkahub.ui.pages.orbis.OrbisCompactionUiState
import me.rerere.ai.registry.ModelRegistry
import me.rerere.rikkahub.ui.pages.orbis.OrbisHeaderIconButton
import me.rerere.rikkahub.ui.pages.orbis.OrbisHeaderControlSurface
import me.rerere.rikkahub.ui.pages.orbis.OrbisChatBackdrop
import me.rerere.rikkahub.ui.pages.orbis.emotionViewportClip
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.ui.pages.orbis.OrbisVisualTheme
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.data.model.orbisChatDrawerVisible
import me.rerere.rikkahub.ui.hooks.rememberSharedPreferenceBoolean
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.importSystemSharedAttachments
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.ui.components.ai.ChatAttachmentPickerActions
import me.rerere.rikkahub.ui.components.ai.ChatInput
import me.rerere.rikkahub.ui.activity.OrbisScreenShareActivity
import me.rerere.rikkahub.ui.components.ai.FilesPicker
import me.rerere.rikkahub.ui.components.ai.InjectionQuickConfigSheet
import me.rerere.rikkahub.ui.components.ai.CompressContextDialog
import me.rerere.rikkahub.data.model.OrbisComposerAction
import me.rerere.rikkahub.data.model.dispatchOrbisCapability
import me.rerere.rikkahub.ui.components.ai.completion.WorkspaceCompletionProvider
import me.rerere.rikkahub.ui.components.ai.rememberChatAttachmentPickerActions
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.utils.navigateToChatPage
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.koin.core.parameter.parametersOf
import kotlin.uuid.Uuid

@Composable
private fun <T> kotlinx.coroutines.flow.StateFlow<T>.collectAsStatePaused(
    paused: Boolean,
): androidx.compose.runtime.State<T> = if (paused) {
    remember(this) { mutableStateOf(value) }
} else {
    collectAsStateWithLifecycle()
}

@Composable
fun ChatPage(
    id: Uuid, text: String?, files: List<Uri>, nodeId: Uuid? = null,
    draftId: String? = null,
    onDrawerVisibilityChange: (Boolean) -> Unit = {},
    onStartupReady: (() -> Unit)? = null,
    embeddedInFloatingWindow: Boolean = false,
    coveredByFullscreenGame: Boolean = false,
) {
    val vm: ChatVM = koinViewModel(
        parameters = {
            parametersOf(id.toString())
        }
    )
    val filesManager: FilesManager = koinInject()
    val sharedAttachmentToaster = LocalToaster.current
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    val suspendHiddenUi = coveredByFullscreenGame && !embeddedInFloatingWindow
    val setting by vm.settings.collectAsStatePaused(suspendHiddenUi)
    val conversation by vm.conversation.collectAsStatePaused(suspendHiddenUi)
    val archiveContext=LocalContext.current

    if (conversation.isConsultation) {
        Text(if (me.rerere.rikkahub.data.orbis.consultation.consultationFeature.enabled)
            "这是咨询室会话，请从咨询室查看公开段或使用已授权的开发者查验入口。"
        else "正在开发，暂未开放")
        return
    }
    val loadingJob by vm.conversationJob.collectAsStatePaused(suspendHiddenUi)
    if (!embeddedInFloatingWindow) {
        ReportForegroundChat(conversation.id.toString(), BuildConfig.ORBIS_ENABLED && !setting.init)
        ObserveChatPresence(BuildConfig.ORBIS_ENABLED && !setting.init && setting.aiGlobalObservation,
            conversation.id.toString())
    }
    val processingStatus by vm.processingStatus.collectAsStatePaused(suspendHiddenUi)
    val processingToaster = LocalToaster.current
    LaunchedEffect(processingStatus) {
        val status = processingStatus ?: return@LaunchedEffect
        if (status.contains("已省略视频音轨字幕")) {
            processingToaster.show(status, type = ToastType.Warning)
        }
    }
    val composerScope = conversationComposerScope(setting, conversation.assistantId)
    val currentChatModel = composerScope?.model
    val enableWebSearch = composerScope?.assistant?.enableWebSearch == true
    val errors by vm.errors.collectAsStatePaused(suspendHiddenUi)

    var manualContextOpen by remember(id) { mutableStateOf(false) }
    var manualSummaryOpen by remember(id) { mutableStateOf(false) }
    LaunchedEffect(conversation.messageNodes, conversation.compactionEpoch) {
        vm.invalidateManualContextPreview()
    }
    // Refresh the persisted per-conversation switch after owner, setting or generation changes.
    LaunchedEffect(conversation.assistantId, conversation.orbisPrompt.pairedCompactionEnabled, loadingJob == null, vm.initialLoadSettled) {
        if (BuildConfig.ORBIS_ENABLED && vm.initialLoadSettled && !vm.initialLoadFailed) vm.refreshPairedCompactionState()
    }
    if (manualContextOpen && BuildConfig.ORBIS_ENABLED) {
        me.rerere.rikkahub.ui.pages.orbis.OrbisManualContextSheet(
            conversation = conversation,
            busy = vm.manualContextBusy || loadingJob != null,
            preview = vm.manualContextPreview,
            error = vm.manualContextError,
            archiveId = vm.manualContextArchiveId,
            onPreview = vm::previewManualContext,
            onApply = vm::applyManualContext,
            onInvalidate = vm::invalidateManualContextPreview,
            onDismiss = { manualContextOpen = false; vm.resetManualContext() },
            onGenerate = { manualContextOpen = false; manualSummaryOpen = true; vm.manualSummary.open() },
        )
    }
    if (manualSummaryOpen && BuildConfig.ORBIS_ENABLED) {
        me.rerere.rikkahub.ui.pages.orbis.OrbisManualSummarySheet(conversation, vm.manualSummary,
            onDismiss = { manualSummaryOpen = false })
    }

    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val softwareKeyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    if (!embeddedInFloatingWindow) {
        HandleForegroundChatReturn(conversation.id.toString(), drawerState) {
            manualContextOpen = false
            focusManager.clearFocus(force = true)
            softwareKeyboardController?.hide()
        }
    }

    // Handle back press when drawer is open
    BackHandler(enabled = !embeddedInFloatingWindow && drawerState.isOpen) {
        scope.launch {
            drawerState.close()
        }
    }

    // Clear input focus so popup transitions cannot reopen the keyboard.
    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) {
            focusManager.clearFocus(force = true)
            softwareKeyboardController?.hide()
        }
    }

    val windowAdaptiveInfo = currentWindowDpSize()
    val isBigScreen =
        windowAdaptiveInfo.width > windowAdaptiveInfo.height && windowAdaptiveInfo.width >= 1100.dp

    var drawerWidthPx by remember { mutableIntStateOf(0) }
    val reportDrawerVisibility by rememberUpdatedState(onDrawerVisibilityChange)
    val drawerVisible = orbisChatDrawerVisible(isBigScreen, drawerState.isOpen,
        drawerState.targetValue == DrawerValue.Open, drawerState.currentOffset, drawerWidthPx)
    SideEffect { reportDrawerVisibility(drawerVisible) }
    DisposableEffect(id) {
        val clearThisRoute = onDrawerVisibilityChange
        onDispose { clearThisRoute(false) }
    }

    // 进入大屏（永久抽屉）模式时重置抽屉状态为关闭，
    // 避免从横屏旋转回竖屏后，模态抽屉残留为打开状态且无法关闭（#1304）
    LaunchedEffect(isBigScreen) {
        if (isBigScreen && drawerState.isOpen) {
            drawerState.close()
        }
    }

    val startVoiceMode = rememberVoiceModeStarter(vm, setting)
    val startVideoMode = rememberVoiceModeStarter(vm, setting, video = true)
    if (!embeddedInFloatingWindow) {
        me.rerere.rikkahub.ui.pages.orbis.OrbisVoiceCallOverlay(vm.voiceRuntime,
            setting.getAssistantById(conversation.assistantId), vm.voiceCalls,
            currentConversationId = conversation.id,
            summaryCallIds = conversation.messageNodes.mapNotNull { node ->
                node.currentMessage.takeIf { it.orbisVoiceCallKind != null }?.orbisVoiceCallId
            }.toSet())
    }

    val inputState = vm.inputState
    val chatLifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    LaunchedEffect(vm) {
        var sawInitialEmission = false
        snapshotFlow {
            Triple(
                inputState.isEditing(),
                inputState.textContent.text.toString(),
                inputState.humanThoughtContent.text.toString(),
            )
        }.distinctUntilChanged().collectLatest { (editing, draftText, draftThought) ->
            if (!sawInitialEmission) {
                sawInitialEmission = true
                return@collectLatest
            }
            if (!editing) {
                delay(350)
                vm.saveInputDraft(draftText, draftThought)
            }
        }
    }
    DisposableEffect(vm, chatLifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) {
                vm.syncInputDraftNow()
            }
        }
        chatLifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            chatLifecycleOwner.lifecycle.removeObserver(observer)
            vm.syncInputDraftNow()
            inputState.orbisQuote = null
        }
    }

    // 初始化输入状态（处理传入的 files 和 text 参数）
    ConsumeIncomingChatDraft(id.toString(), draftId, text, files.map { it.toString() }) {
        if (files.isNotEmpty()) {
            val parts = importSystemSharedAttachments(files, filesManager) { notice ->
                sharedAttachmentToaster.show(notice, type = ToastType.Error)
            }
            // Keep an existing draft if every imported item failed; never send automatically.
            if (parts.isNotEmpty()) inputState.messageContent = inputState.messageContent + parts
        }
        val decodedText = decodeChatRouteDraft(text)
        if (text != null && decodedText == null) {
            sharedAttachmentToaster.show("未能读取带入聊天的文字，请返回原页面重新带回。原有草稿未修改。", type = ToastType.Error)
        } else if (!decodedText.isNullOrEmpty()) {
            inputState.setMessageText(decodedText)
        }
    }

    val chatListState = rememberLazyListState()
    val bottomFollowState = rememberChatBottomFollowState(chatListState, conversation.id.toString())
    LaunchedEffect(nodeId, conversation.messageNodes.size) {
        if (!vm.chatListInitialized && conversation.messageNodes.isNotEmpty()) {
            if (nodeId != null) {
                val index = conversation.messageNodes.indexOfFirst { it.id == nodeId }
                if (index >= 0) {
                    bottomFollowState.stopForNavigation()
                    chatListState.scrollToItem(archiveTimelineIndex(archiveContext, conversation, index))
                }
            } else {
                bottomFollowState.followBottom()
                chatListState.requestScrollToItem(conversation.currentMessages.size + 5)
            }
            vm.chatListInitialized = true
        }
    }

    if (suspendHiddenUi) {
        // When a fullscreen game (e.g. Encounter WebView) completely covers the main ChatPage,
        // detach the heavy visual tree (ChatList Markdown layout, hazeSource blur layers,
        // ChatDrawerContent, and imePadding relayouts) so streaming AI replies and WebView IME
        // input never contend with hidden Compose redraws on the UI/RenderThread.
        // ViewModel, scroll/bottom-follow state, draft sync, voice call, TTS auto-play, and MCP
        // approval hosts remain alive and resume synchronously the instant the game exits.
        val mcpManager: me.rerere.rikkahub.data.ai.mcp.McpManager = koinInject()
        val batchVoiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
        me.rerere.rikkahub.ui.components.ai.McpElicitationHost(
            mcpManager.elicitationBroker, conversation.assistantId.toString(), conversation.id.toString(),
        )
        if (BuildConfig.ORBIS_ENABLED) me.rerere.rikkahub.ui.components.ai.StSelfModelAuthHost(
            mcpManager = mcpManager,
            assistantId = conversation.assistantId,
            conversationId = conversation.id.toString(),
        )
        if (BuildConfig.ORBIS_ENABLED) me.rerere.rikkahub.ui.pages.orbis.OrbisConnectionSetupPrompt(
            conversation.assistantId.toString(), conversation.id.toString(), setting,
            inCall = batchVoiceState.phase != VoicePhase.Off,
        )
        TTSAutoPlay(vm = vm, setting = setting, conversation = conversation)
        Box(Modifier.fillMaxSize())
        return
    }

    me.rerere.rikkahub.ui.pages.orbis.AssistantThemeProvider(conversation.assistantId.toString(),
        conversationId = conversation.id.toString().takeUnless { conversation.isConsultation },
        bodyEnabled = !conversation.isConsultation && setting.assistants.firstOrNull {
            it.id == conversation.assistantId
        }?.orbisBodyEnabled == true) {
    when {
        embeddedInFloatingWindow -> {
            ChatPageContent(
                onStartVoiceMode = startVoiceMode,
                onStartVideoMode = startVideoMode,
                onManualContext = { vm.resetManualContext(); manualContextOpen = true },
                inputState = inputState,
                loadingJob = loadingJob,
                processingStatus = processingStatus,
                setting = setting,
                conversation = conversation,
                drawerState = drawerState,
                navController = navController,
                vm = vm,
                chatListState = chatListState,
                bottomFollowState = bottomFollowState,
                enableWebSearch = enableWebSearch,
                currentChatModel = currentChatModel,
                bigScreen = false,
                errors = errors,
                onDismissError = { vm.dismissError(it) },
                onClearAllErrors = { vm.clearAllErrors() },
                onStartupReady = null,
                embeddedInFloatingWindow = true,
            )
        }

        isBigScreen -> {
            PermanentNavigationDrawer(
                drawerContent = {
                    ChatDrawerContent(
                        navController = navController,
                        current = conversation,
                        vm = vm,
                        settings = setting
                    )
                }
            ) {
                ChatPageContent(
                    onStartVoiceMode = startVoiceMode,
                    onStartVideoMode = startVideoMode,
                    onManualContext = { vm.resetManualContext(); manualContextOpen = true },
                    inputState = inputState,
                    loadingJob = loadingJob,
                    processingStatus = processingStatus,
                    setting = setting,
                    conversation = conversation,
                    drawerState = drawerState,
                    navController = navController,
                    vm = vm,
                    chatListState = chatListState,
                    bottomFollowState = bottomFollowState,
                    enableWebSearch = enableWebSearch,
                    currentChatModel = currentChatModel,
                    bigScreen = true,
                    errors = errors,
                    onDismissError = { vm.dismissError(it) },
                    onClearAllErrors = { vm.clearAllErrors() },
                    onStartupReady = onStartupReady,
                )
            }
        }

        else -> {
            // Drawer opens from the right; only its container uses RTL. Chat and drawer
            // content retain the actual language direction, not mirrored text/actions.
            val contentDirection = LocalLayoutDirection.current
            CompositionLocalProvider(LocalLayoutDirection provides
                if (BuildConfig.ORBIS_ENABLED) LayoutDirection.Rtl else contentDirection) {
            ModalNavigationDrawer(
                drawerState = drawerState,
                drawerContent = {
                    CompositionLocalProvider(LocalLayoutDirection provides contentDirection) {
                    Box(Modifier.onSizeChanged { drawerWidthPx = it.width }) {
                    ChatDrawerContent(
                        navController = navController,
                        current = conversation,
                        vm = vm,
                        settings = setting,
                        onClose = { scope.launch { drawerState.close() } },
                        drawerOpen = drawerState.isOpen,
                    )
                    }
                    }
                }
            ) {
                CompositionLocalProvider(LocalLayoutDirection provides contentDirection) {
                ChatPageContent(
                    onStartVoiceMode = startVoiceMode,
                    onStartVideoMode = startVideoMode,
                    onManualContext = { vm.resetManualContext(); manualContextOpen = true },
                    inputState = inputState,
                    loadingJob = loadingJob,
                    processingStatus = processingStatus,
                    setting = setting,
                    conversation = conversation,
                    drawerState = drawerState,
                    navController = navController,
                    vm = vm,
                    chatListState = chatListState,
                    bottomFollowState = bottomFollowState,
                    enableWebSearch = enableWebSearch,
                    currentChatModel = currentChatModel,
                    bigScreen = false,
                    errors = errors,
                    onDismissError = { vm.dismissError(it) },
                    onClearAllErrors = { vm.clearAllErrors() },
                    onStartupReady = onStartupReady,
                )
                }
            }
            }
            BackHandler(drawerState.isOpen) {
                scope.launch { drawerState.close() }
            }
        }
    }
    }
}

private suspend fun archiveTimelineIndex(context: android.content.Context, conversation: Conversation, index: Int): Int {
    val (archives, segmentState) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val gameArchives = me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveStore(context)
            .indexes(conversation.assistantId.toString()).filter { it.conversation == conversation.id.toString() }
        val segState = runCatching {
            me.rerere.rikkahub.data.ai.segmentarchive.AndroidSegmentArchive
                .open(context, conversation.assistantId, conversation.id)
                .snapshot()
        }.getOrNull()
        gameArchives to segState
    }
    return orbisTimelineIndex(conversation.messageNodes, index, BuildConfig.ORBIS_ENABLED, archives, segmentState)
}

@Composable
private fun ChatPageContent(
    onStartVoiceMode: () -> Unit,
    onStartVideoMode: () -> Unit,
    onManualContext: () -> Unit,
    inputState: ChatInputState,
    loadingJob: Job?,
    processingStatus: String? = null,
    setting: Settings,
    bigScreen: Boolean,
    conversation: Conversation,
    drawerState: DrawerState,
    navController: Navigator,
    vm: ChatVM,
    chatListState: LazyListState,
    bottomFollowState: ChatBottomFollowState,
    enableWebSearch: Boolean,
    currentChatModel: Model?,
    errors: List<ChatError>,
    onDismissError: (Uuid) -> Unit,
    onClearAllErrors: () -> Unit,
    onStartupReady: (() -> Unit)? = null,
    embeddedInFloatingWindow: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    val workspace = me.rerere.rikkahub.ui.pages.orbis.LocalOrbisWorkspace.current
    // The same activity-provided ASR controller used by ChatInput, not a second recorder.
    // Read state.value at each send/recheck so image IO cannot capture a stale recording flag.
    val composerAsr = me.rerere.rikkahub.ui.context.LocalASRState.current
    val screenShareContext = LocalContext.current
    val workspaceRepository: WorkspaceRepository = koinInject()
    var previewMode by rememberSaveable { mutableStateOf(false) }
    val hazeState = rememberHazeState()
    val bubbleBackdrop = remember(conversation.assistantId) { dev.chrisbanes.haze.HazeState() }
    val batchVoiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
    val eventInbox by vm.eventInbox.collectAsStateWithLifecycle()
    val assistant = setting.getCurrentAssistant()
    val composerAssistant = conversationComposerScope(setting, conversation.assistantId)?.assistant
    val mcpManager: me.rerere.rikkahub.data.ai.mcp.McpManager = koinInject()
    if (!embeddedInFloatingWindow) {
        me.rerere.rikkahub.ui.components.ai.McpElicitationHost(
            mcpManager.elicitationBroker, conversation.assistantId.toString(), conversation.id.toString(),
        )
        if (BuildConfig.ORBIS_ENABLED) me.rerere.rikkahub.ui.components.ai.StSelfModelAuthHost(
            mcpManager = mcpManager,
            assistantId = conversation.assistantId,
            conversationId = conversation.id.toString(),
        )
        if (BuildConfig.ORBIS_ENABLED) me.rerere.rikkahub.ui.pages.orbis.OrbisConnectionSetupPrompt(
            conversation.assistantId.toString(), conversation.id.toString(), setting,
            inCall = batchVoiceState.phase != VoicePhase.Off)
    }

    val startupAppearance = setting.displaySetting.appearanceForStyle(LocalOrbisDeepSeekStyle.current)
    val activeTheme = me.rerere.rikkahub.ui.pages.orbis.LocalChatTheme.current
    val needsBubbleMaterial = activeTheme?.body?.hasMaterial() == true
    val startupInheritBackground = activeTheme == null && !startupAppearance.backgroundEnabled &&
        (assistant.background != null || assistant.useGradientBackground)
    val startupImage = when {
        activeTheme != null -> activeTheme.image
        BuildConfig.ORBIS_ENABLED && !startupInheritBackground ->
            startupAppearance.backgroundImage?.takeIf { startupAppearance.backgroundEnabled && it.isNotBlank() }
        assistant.useGradientBackground -> null
        else -> assistant.background?.toString()
    }
    var startupImageSettled by remember(startupImage) { mutableStateOf(startupImage == null) }
    var startupLaidOut by remember { mutableStateOf(false) }
    val currentStartupImage by rememberUpdatedState(startupImage)
    val reportStartupReady by rememberUpdatedState(onStartupReady)
    val imageSettled: (() -> Unit)? = if (onStartupReady == null) null else remember(startupImage) {
        { if (currentStartupImage == startupImage) startupImageSettled = true }
    }
    // Settings and Conversation initially contain placeholders. A completed repository load
    // alone is not enough: wait until this UI has collected the actual current snapshots.
    if (onStartupReady != null) LaunchedEffect(setting, conversation, vm.initialLoadSettled,
        vm.initialLoadFailed, startupImageSettled, startupLaidOut) {
        fun contentReady() = orbisStartupContentReady(!setting.init, vm.initialLoadSettled,
            vm.initialLoadFailed, setting === vm.settings.value && conversation === vm.conversation.value,
            setting.getCurrentAssistant().id == conversation.assistantId, startupImageSettled, startupLaidOut)
        if (contentReady()) {
            withFrameNanos { }
            withFrameNanos { }
            if (contentReady()) reportStartupReady?.invoke()
        }
    }
    var showFilesSheet by remember { mutableStateOf(false) }
    var showOrbisExtensions by remember { mutableStateOf(false) }
    var showOrbisPrompt by rememberSaveable(conversation.id.toString()) { mutableStateOf(false) }
    var showWindowHistoryCleanupDialog by remember(conversation.id) { mutableStateOf(false) }
    var windowHistoryCleanupStats by remember(conversation.id) {
        mutableStateOf<me.rerere.rikkahub.service.ChatService.WindowHistoryCleanupStats?>(null)
    }
    var windowHistoryCleanupBusy by remember(conversation.id) { mutableStateOf(false) }
    val attachmentPickerActions = rememberChatAttachmentPickerActions(
        inputState = inputState,
        setting = setting,
        onAttachmentAdded = { showFilesSheet = false },
    )
    val allowAudioVideoAttachments =
        currentChatModel?.findProvider(setting.providers) is ProviderSetting.Google

    val completionProviders = remember(assistant.workspaceId, conversation.workspaceCwd, workspaceRepository) {
        assistant.workspaceId?.let { workspaceId ->
            listOf(
                WorkspaceCompletionProvider(
                    workspaceId = workspaceId.toString(),
                    repository = workspaceRepository,
                    currentCwd = conversation.workspaceCwd,
                )
            )
        }.orEmpty()
    }

    if (!embeddedInFloatingWindow) {
        TTSAutoPlay(vm = vm, setting = setting, conversation = conversation)
    }

    val patEffectsEnabled = BuildConfig.ORBIS_ENABLED &&
        setting.displaySetting.orbisPatEffectsEnabled &&
        !conversation.isConsultation
    val patReducedMotion = remember(screenShareContext) {
        me.rerere.rikkahub.ui.pages.orbis.isSystemReducedMotionEnabled(screenShareContext)
    }
    var patCustomKeywords by remember(assistant.id) { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(assistant.id, conversation.messageNodes.size) {
        if (BuildConfig.ORBIS_ENABLED && !conversation.isConsultation) {
            patCustomKeywords = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    me.rerere.rikkahub.data.orbis.pat.OrbisPatStore.open(screenShareContext)
                        .config(assistant.id.toString()).customKeywords
                }.getOrDefault(emptyMap())
            }
        }
    }
    var activeEffectRequest by remember(conversation.id) {
        mutableStateOf<me.rerere.rikkahub.ui.pages.orbis.OrbisEffectPlaybackRequest?>(null)
    }
    var patNoteDialogTarget by remember(conversation.id) { mutableStateOf<String?>(null) }

    val patEffectTriggerKey = remember(conversation.id, conversation.messageNodes, loadingJob != null) {
        val nodes = conversation.messageNodes
        val isGen = loadingJob != null
        val lastCompletedIdx = if (isGen && nodes.lastOrNull()?.currentMessage?.role == me.rerere.ai.core.MessageRole.ASSISTANT) {
            nodes.lastIndex - 1
        } else {
            nodes.lastIndex
        }
        val tail = nodes.getOrNull(lastCompletedIdx)?.currentMessage
        val prev = nodes.getOrNull(lastCompletedIdx - 1)?.currentMessage
        listOf(
            conversation.id,
            (lastCompletedIdx + 1).coerceAtLeast(0),
            tail?.id,
            tail?.finishedAt,
            tail?.orbisPat?.createdAtMs,
            tail?.orbisRecalled == true,
            prev?.id,
            prev?.orbisPat?.createdAtMs,
        )
    }

    LaunchedEffect(patEffectTriggerKey, patEffectsEnabled, patReducedMotion, patCustomKeywords) {
        if (!BuildConfig.ORBIS_ENABLED || conversation.isConsultation) return@LaunchedEffect
        val isGenerating = loadingJob != null
        val nodesSnapshot = conversation.messageNodes
        val convKey = conversation.id.toString()
        val evaluation = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val savedWatermark = me.rerere.rikkahub.ui.pages.orbis.OrbisEffectWatermarkStore.get(screenShareContext, convKey)
            val tz = kotlinx.datetime.TimeZone.currentSystemDefault()
            val scanItems = ArrayList<me.rerere.rikkahub.data.orbis.pat.OrbisPatEffects.EffectScanItem>(nodesSnapshot.size)
            nodesSnapshot.forEachIndexed { idx, node ->
                val msg = node.currentMessage
                if (msg.orbisRecalled) return@forEachIndexed
                val pat = msg.orbisPat
                if (pat != null) {
                    scanItems += me.rerere.rikkahub.data.orbis.pat.OrbisPatEffects.EffectScanItem(
                        timestampMs = pat.createdAtMs,
                        precomputedEffectId = pat.effectId,
                    )
                    return@forEachIndexed
                }
                if (msg.orbisEvent != null) return@forEachIndexed
                if (msg.role != me.rerere.ai.core.MessageRole.USER && msg.role != me.rerere.ai.core.MessageRole.ASSISTANT) return@forEachIndexed
                if (isGenerating && idx == nodesSnapshot.lastIndex && msg.role == me.rerere.ai.core.MessageRole.ASSISTANT) return@forEachIndexed
                val msgMs = (msg.finishedAt ?: msg.createdAt).toInstant(tz).toEpochMilliseconds()
                scanItems += me.rerere.rikkahub.data.orbis.pat.OrbisPatEffects.EffectScanItem(
                    timestampMs = msgMs,
                    needsTextMatch = true,
                    readText = { msg.toText() },
                )
            }
            me.rerere.rikkahub.data.orbis.pat.OrbisPatEffects.evaluatePendingWatermarkEffect(
                items = scanItems,
                savedWatermark = savedWatermark,
                effectsEnabled = patEffectsEnabled,
                reducedMotion = patReducedMotion,
                customKeywords = patCustomKeywords,
            )
        }
        evaluation.newWatermarkMs?.let { newMax ->
            me.rerere.rikkahub.ui.pages.orbis.OrbisEffectWatermarkStore.set(screenShareContext, convKey, newMax)
        }
        evaluation.effectIdToPlay?.let { latestEffect ->
            activeEffectRequest = me.rerere.rikkahub.ui.pages.orbis.OrbisEffectPlaybackRequest(
                playId = System.nanoTime(),
                effectId = latestEffect,
            )
        }
    }

    val patInteraction = remember(
        conversation.id,
        assistant.id,
        patEffectsEnabled,
        patReducedMotion,
        patCustomKeywords,
    ) {
        me.rerere.rikkahub.ui.pages.orbis.OrbisPatInteractionCallbacks(
            onPatAvatar = { target, openDialog ->
                if (!conversation.isConsultation) {
                    if (openDialog) {
                        patNoteDialogTarget = target
                    } else {
                        scope.launch {
                            vm.humanPat(target, null).onSuccess {
                                bottomFollowState.followForSend(chatListState.isScrollInProgress)
                            }.onFailure { err ->
                                toaster.show(err.message ?: "拍一拍失败", type = ToastType.Error)
                            }
                        }
                    }
                }
            },
            onReplayEffect = { effectId ->
                if (patEffectsEnabled && !patReducedMotion) {
                    activeEffectRequest = me.rerere.rikkahub.ui.pages.orbis.OrbisEffectPlaybackRequest(
                        playId = System.nanoTime(),
                        effectId = effectId,
                    )
                }
            },
            customKeywords = patCustomKeywords,
            effectsEnabled = patEffectsEnabled,
            reducedMotion = patReducedMotion,
        )
    }

    val reasoningOptState by vm.reasoningOptimizationState.collectAsStateWithLifecycle()
    var undoingReasoningOpt by remember(conversation.id) { mutableStateOf(false) }
    var pendingOptimizeRequest by remember(conversation.id) {
        mutableStateOf<PendingReasoningOptimizeRequest?>(null)
    }
    var optimizeDialogIncludeAll by remember(conversation.id) { mutableStateOf(false) }
    var optimizeDialogModelFilter by remember(conversation.id) {
        mutableStateOf(me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter.ALL_MODELS)
    }
    var optimizeDialogContextMode by remember(conversation.id) {
        mutableStateOf(me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningContextMode.FULL_CONTEXT)
    }
    var optimizeDialogPlan by remember(conversation.id) {
        mutableStateOf<me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizePlan?>(null)
    }
    var optimizeDialogLoadingPlan by remember(conversation.id) { mutableStateOf(false) }
    var optimizeDialogPlanError by remember(conversation.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(pendingOptimizeRequest, optimizeDialogIncludeAll, optimizeDialogModelFilter) {
        val req = pendingOptimizeRequest ?: return@LaunchedEffect
        optimizeDialogLoadingPlan = true
        optimizeDialogPlan = null
        optimizeDialogPlanError = null
        try {
            optimizeDialogPlan = vm.previewReasoningOptimization(
                scope = req.scope,
                includeAllHistory = req.allowIncludeAllToggle && optimizeDialogIncludeAll,
                specificMessageIds = req.specificMessageIds,
                targetModelFilter = if (req.allowIncludeAllToggle) {
                    optimizeDialogModelFilter
                } else {
                    me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter.ALL_MODELS
                },
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            optimizeDialogPlanError = error.message ?: "无法统计待优化的思考链，请稍后重试。"
        } finally {
            optimizeDialogLoadingPlan = false
        }
    }

    var selectionState by remember(conversation.id) { mutableStateOf(ChatMessageSelectionState()) }
    var showMultiSelectExportSheet by remember(conversation.id) { mutableStateOf(false) }
    var exportSnapshotMessages by remember(conversation.id) { mutableStateOf<List<me.rerere.ai.ui.UIMessage>>(emptyList()) }
    var showMultiSelectDeleteConfirm by remember(conversation.id) { mutableStateOf(false) }
    var multiSelectBatchBusy by remember(conversation.id) { mutableStateOf(false) }

    LaunchedEffect(conversation.messageNodes) {
        if (selectionState.active) {
            val validIds = conversation.messageNodes.mapTo(HashSet()) { it.id }
            selectionState = selectionState.pruneMissing(validIds)
        }
    }
    LaunchedEffect(previewMode) {
        if (previewMode && selectionState.active) {
            selectionState = selectionState.exit()
        }
    }
    BackHandler(enabled = selectionState.active) {
        selectionState = selectionState.exit()
    }
    val selectionSummary = remember(conversation.messageNodes, selectionState.selectedNodeIds) {
        summarizeSelectedMessages(conversation.messageNodes, selectionState.selectedNodeIds)
    }
    val undoReasoningAction: () -> Unit = {
        if (!undoingReasoningOpt) {
            undoingReasoningOpt = true
            scope.launch {
                try {
                    val restored = vm.undoLastReasoningOptimization().getOrThrow()
                    val statusMsg = vm.reasoningOptimizationState.value
                        .takeIf { it.lastBatch?.undone == true }
                        ?.statusText
                    if (restored == 0) {
                        toaster.show(
                            statusMsg ?: "上次整理的思考链已被后续修改覆盖，已保留最新内容（未覆盖）",
                            type = ToastType.Warning,
                        )
                    } else {
                        toaster.show(
                            statusMsg ?: "已撤回思考链优化（恢复了 $restored 条原思考链）",
                            type = ToastType.Success,
                        )
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    toaster.show(error.message ?: "撤回失败", type = ToastType.Error)
                } finally {
                    undoingReasoningOpt = false
                }
            }
        }
    }
    val retryReasoningAction: () -> Unit = {
        vm.retryLastReasoningOptimization().onFailure { err ->
            toaster.show(err.message ?: "无法重新发起优化", type = ToastType.Warning)
        }
    }
    val resumeReasoningAction: () -> Unit = {
        vm.resumeReasoningOptimization().onFailure { err ->
            toaster.show(err.message ?: "无法从断点继续优化", type = ToastType.Warning)
        }
    }

    CompositionLocalProvider(
        me.rerere.rikkahub.ui.components.message.LocalBubbleBackdrop provides if (needsBubbleMaterial) bubbleBackdrop else null,
        me.rerere.rikkahub.ui.pages.orbis.LocalOrbisPatInteraction provides patInteraction,
    ) {
    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxSize().then(if (onStartupReady != null)
            Modifier.onGloballyPositioned { startupLaidOut = it.size.width > 0 && it.size.height > 0 } else Modifier)
    ) {
        if (BuildConfig.ORBIS_ENABLED) {
            val appearance = setting.displaySetting.appearanceForStyle(LocalOrbisDeepSeekStyle.current)
            val inheritBackground = activeTheme == null && !appearance.backgroundEnabled &&
                (assistant.background != null || assistant.useGradientBackground)
            if (inheritBackground) AssistantBackground(setting = setting, modifier = Modifier.hazeSource(hazeState).then(if (needsBubbleMaterial) Modifier.hazeSource(bubbleBackdrop) else Modifier),
                onImageSettled = imageSettled)
            OrbisChatBackdrop(appearance = appearance, drawBackground = !inheritBackground,
                modifier = Modifier.fillMaxSize().hazeSource(hazeState).then(if (needsBubbleMaterial) Modifier.hazeSource(bubbleBackdrop) else Modifier), onImageSettled = imageSettled)
            // Let the wallpaper continue through the system status area without a
            // separate tinted strip. The top bar still reserves its existing insets;
            // RouteActivity/Theme own icon contrast, independently of debug labels.
        } else AssistantBackground(setting = setting, modifier = Modifier.hazeSource(hazeState).then(if (needsBubbleMaterial) Modifier.hazeSource(bubbleBackdrop) else Modifier),
            onImageSettled = imageSettled)
        Scaffold(
            contentWindowInsets = if (embeddedInFloatingWindow) WindowInsets(0, 0, 0, 0) else androidx.compose.material3.ScaffoldDefaults.contentWindowInsets,
            topBar = {
                if (selectionState.active) {
                    OrbisMultiSelectTopBar(
                        selectedCount = selectionSummary.selectedCount,
                        totalCount = conversation.messageNodes.size,
                        embeddedInFloatingWindow = embeddedInFloatingWindow,
                        onCancel = { selectionState = selectionState.exit() },
                        onToggleSelectAll = {
                            val allIds = conversation.messageNodes.map { it.id }
                            selectionState = if (selectionSummary.selectedCount >= allIds.size && allIds.isNotEmpty()) {
                                selectionState.clearSelection()
                            } else {
                                selectionState.selectAll(allIds)
                            }
                        },
                    )
                } else {
                    TopBar(
                        settings = setting,
                        conversation = conversation,
                        compactionState = vm.compactionUiState,
                        onOpenCompaction = vm::refreshCompactionState,
                        onSaveCompactionThreshold = vm::saveCompactionThreshold,
                        onDeleteCompactionEvent = vm::deleteCompactionEvent,
                        onDeleteCompactionEventsBatch = vm::deleteCompactionEventsBatch,
                        onRollbackCompaction = vm::rollbackLatestCompaction,
                        onSetPairedCompactionEnabled = vm::setPairedCompactionEnabled,
                        onManualContext = onManualContext,
                        sustainedReasoningOptimizationEnabled = assistant.deepSeekReasoningFilter.isSustainedOptimizationEnabled,
                        reasoningOptimizationState = reasoningOptState,
                        onToggleSustainedReasoningOptimization = { enabled ->
                            vm.setSustainedReasoningOptimization(enabled)
                            toaster.show(
                                if (enabled) "已开启「保持思考链优化」（屏蔽工具/哨兵旧思考并启用增强压缩引导）"
                                else "已关闭「保持思考链优化」",
                                type = ToastType.Success,
                            )
                        },
                        onRequestOneTapReasoningOptimize = {
                            optimizeDialogIncludeAll = false
                            optimizeDialogModelFilter = me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter.ALL_MODELS
                            optimizeDialogContextMode = me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningContextMode.FULL_CONTEXT
                            pendingOptimizeRequest = PendingReasoningOptimizeRequest(
                                title = "一键优化本窗口思考链",
                                scope = me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
                                allowIncludeAllToggle = true,
                            )
                        },
                        onCancelReasoningOptimize = { vm.cancelReasoningOptimization() },
                        onUndoReasoningOptimize = undoReasoningAction,
                        onRetryReasoningOptimize = retryReasoningAction,
                        onResumeReasoningOptimize = resumeReasoningAction,
                        onDiscardReasoningResume = { vm.discardReasoningResumeCheckpoint() },
                        onRetryReadReasoningCheckpoint = { vm.retryRestoreReasoningResumeCheckpoint() },
                        onRetryClearReasoningCheckpointFile = { vm.retryClearReasoningCheckpointFile() },
                        isGenerating = loadingJob != null,
                        bigScreen = bigScreen,
                        drawerState = drawerState,
                        previewMode = previewMode,
                        onNewChat = {
                            navigateToChatPage(navController)
                        },
                        onClickMenu = {
                            previewMode = !previewMode
                        },
                        onUpdateTitle = {
                            vm.updateTitle(it)
                        },
                        embeddedInFloatingWindow = embeddedInFloatingWindow,
                    )
                }
            },
            bottomBar = {
                if (selectionState.active) {
                    val clipboardContext = LocalContext.current
                    OrbisMultiSelectBottomBar(
                        summary = selectionSummary,
                        busy = multiSelectBatchBusy || loadingJob != null || reasoningOptState.isRunning,
                        embeddedInFloatingWindow = embeddedInFloatingWindow,
                        onOptimizeReasoning = {
                            val ids = selectionSummary.optimizableMessageIds
                            if (ids.isEmpty()) {
                                toaster.show("所选消息中没有可优化的思考链", type = ToastType.Warning)
                            } else {
                                optimizeDialogIncludeAll = false
                                optimizeDialogContextMode = me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningContextMode.FULL_CONTEXT
                                pendingOptimizeRequest = PendingReasoningOptimizeRequest(
                                    title = "优化已选 ${ids.size} 条思考链",
                                    scope = me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES,
                                    allowIncludeAllToggle = false,
                                    specificMessageIds = ids,
                                    exitMultiSelectOnConfirm = true,
                                )
                            }
                        },
                        onToggleScrubReasoning = {
                            val ids = selectionSummary.scrubToggleableMessageIds
                            val nextExcluded = !selectionSummary.allScrubExcluded
                            if (ids.isEmpty() || multiSelectBatchBusy) return@OrbisMultiSelectBottomBar
                            multiSelectBatchBusy = true
                            scope.launch {
                                try {
                                    val changed = vm.setReasoningScrubExclusionBatch(ids, nextExcluded)
                                    selectionState = selectionState.exit()
                                    toaster.show(
                                        if (nextExcluded) "已将 $changed 条消息设为回传时置空思考（0 Token，本地原文保留）"
                                        else "已恢复 $changed 条消息的思考链回传",
                                        type = ToastType.Success,
                                    )
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    toaster.show(error.message ?: "批量切换失败", type = ToastType.Error)
                                } finally {
                                    multiSelectBatchBusy = false
                                }
                            }
                        },
                        onCopy = {
                            val humanLabel = setting.displaySetting.userNickname.trim().ifBlank { "我" }
                            val textToCopy = formatSelectedMessagesForCopy(
                                nodes = selectionSummary.selectedNodes,
                                assistantName = assistant.name.ifBlank { "AI" },
                                humanName = humanLabel,
                            )
                            if (textToCopy.isNotBlank()) {
                                val cm = clipboardContext.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                cm.setPrimaryClip(android.content.ClipData.newPlainText("chat_messages", textToCopy))
                                toaster.show("已复制 ${selectionSummary.selectedCount} 条消息", type = ToastType.Success)
                                selectionState = selectionState.exit()
                            }
                        },
                        onShareExport = {
                            val msgs = selectionSummary.selectedNodes.map { it.currentMessage }
                            if (msgs.isNotEmpty()) {
                                exportSnapshotMessages = msgs
                                showMultiSelectExportSheet = true
                            }
                        },
                        onToggleFavorite = {
                            val nodes = selectionSummary.selectedNodes
                            val targetFav = !selectionSummary.allFavorited
                            if (nodes.isEmpty() || multiSelectBatchBusy) return@OrbisMultiSelectBottomBar
                            multiSelectBatchBusy = true
                            scope.launch {
                                try {
                                    val changed = vm.batchSetMessagesFavorite(nodes, targetFav)
                                    selectionState = selectionState.exit()
                                    toaster.show(
                                        if (targetFav) "已收藏 $changed 条消息" else "已取消收藏 $changed 条消息",
                                        type = ToastType.Success,
                                    )
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    toaster.show(error.message ?: "批量收藏失败", type = ToastType.Error)
                                } finally {
                                    multiSelectBatchBusy = false
                                }
                            }
                        },
                        onDelete = {
                            if (selectionSummary.selectedCount > 0) {
                                showMultiSelectDeleteConfirm = true
                            }
                        },
                    )
                } else {
                val messageQueue by vm.messageQueue.collectAsStateWithLifecycle()
                val gatewayStopNotice by vm.gatewayStopNotice.collectAsStateWithLifecycle()
                val queueRecovery by vm.messageQueueRecovery.collectAsStateWithLifecycle()
                val persistenceWarning by vm.humanContinuationPersistenceWarning.collectAsStateWithLifecycle(initialValue = null)
                val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
                Column(if (BuildConfig.ORBIS_ENABLED && !embeddedInFloatingWindow) Modifier.navigationBarsPadding().imePadding() else Modifier) {
                TransientContinuationNotice(persistenceWarning)
                me.rerere.rikkahub.ui.pages.orbis.BoundaryInput(conversation.assistantId.toString(), conversation.id.toString(),
                    onRequest = vm::requestBoundaryResume, pausedActions = {
                        if (BuildConfig.ORBIS_ENABLED && setting.displaySetting.orbisChatDockHidden) {
                            Box(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                me.rerere.rikkahub.ui.components.ai.OrbisNavigationVisibilityPill(true, vm::setOrbisChatDockHidden)
                            }
                        }
                    }) {
                ChatInput(
                    embeddedInFloatingWindow = embeddedInFloatingWindow,
                    onStartVoiceMode = onStartVoiceMode,
                    onStartVideoMode = onStartVideoMode,
                    voiceState = voiceState,
                    onStopVoiceMode = vm.voiceRuntime::hangUp,
                    state = inputState,
                    messageQueue = messageQueue,
                    onRemoveQueuedMessage = vm::removeQueuedMessage,
                    onBeginEditQueuedMessage = vm::beginEditQueuedMessage,
                    onFinishEditQueuedMessage = vm::finishEditQueuedMessage,
                    onResumeMessageQueue = vm::resumeMessageQueue,
                    onContinueFreshInput = vm::dismissPauseAndContinueFreshInput,
                    onStopGatewayWait = vm::stopGatewayWait,
                    gatewayStopNotice = gatewayStopNotice,
                    queueRecovery = queueRecovery,
                    onDismissQueueRecoveryResult = vm::dismissQueueRecoveryResult,
                    loading = loadingJob != null,
                    settings = setting,
                    onSetOrbisNavigationHidden = vm::setOrbisChatDockHidden,
                    assistant = composerAssistant,
                    chatModel = currentChatModel,
                    hazeState = hazeState,
                    completionProviders = completionProviders,
                    onCancelClick = {
                        vm.stopGeneration()
                    },
                    enableSearch = enableWebSearch,
                    onUpdateSearchMode = { mode ->
                        vm.setConversationSearchMode(conversation.assistantId, currentChatModel?.id, mode)
                    },
                    onSendClick = {
                        if (reasoningOptState.isRunning) {
                            toaster.show("正在整理思考链，请稍候或先取消。", type = ToastType.Warning)
                            return@ChatInput
                        }
                        if (currentChatModel == null) {
                            navController.navigate(Screen.SettingProvider)
                            return@ChatInput
                        }
                        val wasEditing = inputState.isEditing()
                        if (wasEditing) {
                            vm.handleMessageEdit(
                                parts = inputState.getContents(),
                                messageId = inputState.editingMessage!!,
                            )
                        } else {
                            if (!vm.handleMessageSend(inputState.getContents(
                                humanThoughtEnabled = composerAssistant?.let { it.allowHumanThought && it.humanThoughtEnabled } == true),
                                orbisQuote = inputState.orbisQuote)) return@ChatInput
                            bottomFollowState.followForSend(chatListState.isScrollInProgress)
                        }
                        inputState.clearInput(preserveHumanThought = !inputState.hasExistingHumanThought &&
                            composerAssistant?.let { it.allowHumanThought && it.humanThoughtEnabled } != true)
                        if (!wasEditing) vm.syncInputDraftNow()
                    },
                    onLongSendClick = {
                        if (reasoningOptState.isRunning) {
                            toaster.show("正在整理思考链，请稍候或先取消。", type = ToastType.Warning)
                            return@ChatInput
                        }
                        val wasEditing = inputState.isEditing()
                        if (wasEditing) {
                            vm.handleMessageEdit(
                                parts = inputState.getContents(),
                                messageId = inputState.editingMessage!!,
                            )
                        } else {
                            if (!vm.handleMessageSend(content = inputState.getContents(
                                humanThoughtEnabled = composerAssistant?.let { it.allowHumanThought && it.humanThoughtEnabled } == true), answer = false,
                                orbisQuote = inputState.orbisQuote)) return@ChatInput
                            bottomFollowState.followForSend(chatListState.isScrollInProgress)
                        }
                        inputState.clearInput(preserveHumanThought = !inputState.hasExistingHumanThought &&
                            composerAssistant?.let { it.allowHumanThought && it.humanThoughtEnabled } != true)
                        if (!wasEditing) vm.syncInputDraftNow()
                    },
                    onUpdateChatModel = {
                        vm.setChatModel(ownerId = conversation.assistantId, model = it)
                    },
                    onUpdateAssistant = {
                        if (it.id == conversation.assistantId) {
                            vm.setConversationReasoning(conversation.assistantId, currentChatModel?.id, it.reasoningLevel)
                        }
                    },
                    onUpdateSearchService = { index ->
                        vm.setSearchService(index)
                    },
                    onMoreClick = {
                        showFilesSheet = true
                    },
                    onOrbisPromptClick = { showOrbisPrompt = true },
                    orbisPromptActive = conversation.orbisPrompt.isActive(),
                    onOrbisSendSticker = { id ->
                        if (reasoningOptState.isRunning) {
                            toaster.show("正在整理思考链，请稍候或先取消。", type = ToastType.Warning)
                            false
                        } else {
                            val outcome = vm.sendOrbisStickerOutcome(id, isRecording = { composerAsr.state.value.isRecording })
                            val accepted = outcome != me.rerere.rikkahub.data.model.OrbisStickerSendOutcome.IGNORED
                            if (accepted) {
                                bottomFollowState.followForSend(chatListState.isScrollInProgress)
                                if (outcome == me.rerere.rikkahub.data.model.OrbisStickerSendOutcome.TEXT_REFERENCE_SENT) {
                                    toaster.show("当前模型不支持图片输入，已自动以表情代号发送", type = ToastType.Normal)
                                }
                            }
                            accepted
                        }
                    },
                    onOrbisAttachSticker = { id ->
                        val outcome = vm.attachOrbisStickerToDraft(id)
                        when (outcome) {
                            me.rerere.rikkahub.data.model.OrbisStickerDraftAttachOutcome.IMAGE_ATTACHED -> {
                                toaster.show("已将表情加入输入框，可继续输入文字后一起发送", type = ToastType.Success)
                                true
                            }
                            me.rerere.rikkahub.data.model.OrbisStickerDraftAttachOutcome.TEXT_REFERENCE_ATTACHED -> {
                                toaster.show("当前模型不支持图片输入，已以表情代号加入输入框", type = ToastType.Normal)
                                true
                            }
                            me.rerere.rikkahub.data.model.OrbisStickerDraftAttachOutcome.IGNORED -> false
                        }
                    },
                    onOrbisSendTextEmotion = { text ->
                        if (reasoningOptState.isRunning) {
                            toaster.show("正在整理思考链，请稍候或先取消。", type = ToastType.Warning)
                            false
                        } else {
                            vm.sendOrbisTextEmotion(text, isRecording = { composerAsr.state.value.isRecording }).also { accepted ->
                                if (accepted) bottomFollowState.followForSend(chatListState.isScrollInProgress)
                            }
                        }
                    },
                    onOrbisSendVoiceNote = { audio ->
                        if (reasoningOptState.isRunning) {
                            toaster.show("正在整理思考链，请稍候或先取消。", type = ToastType.Warning)
                            false
                        } else if (currentChatModel == null) {
                            navController.navigate(Screen.SettingProvider)
                            false
                        } else if (inputState.isEditing()) {
                            false
                        } else {
                            val accepted = vm.handleMessageSend(
                                content = listOf(audio),
                                orbisQuote = inputState.orbisQuote,
                            )
                            if (accepted) {
                                inputState.orbisQuote = null
                                bottomFollowState.followForSend(chatListState.isScrollInProgress)
                            }
                            accepted
                        }
                    },
                    onClearWindowToolRecords = {
                        showWindowHistoryCleanupDialog = true
                        windowHistoryCleanupStats = null
                        scope.launch {
                            try {
                                windowHistoryCleanupStats = vm.inspectWindowHistoryCleanup()
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                showWindowHistoryCleanupDialog = false
                                toaster.show(error.message ?: "读取本窗口记录失败，请稍后重试。", type = ToastType.Warning)
                            }
                        }
                    },
                    onClearStuckQueueAndTools = {
                        scope.launch {
                            try {
                                val res = vm.clearStuckQueueAndTools()
                                val msg = if (res.hadWork) {
                                    "已清理 ${res.clearedQueueCount} 条滞留队列与 ${res.clearedToolCount} 个未完成旧工具，窗口已恢复正常（聊天记录未删）"
                                } else {
                                    "当前窗口正常，没有卡住的队列或未完成工具"
                                }
                                toaster.show(msg, type = ToastType.Success)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                toaster.show(error.message ?: "清理失败，请先停止当前回复后重试。", type = ToastType.Warning)
                            }
                        }
                    },
                    onOrbisCapability = { action ->
                        dispatchOrbisCapability(
                            action = action,
                            takePicture = attachmentPickerActions.onTakePicture,
                            pickImage = attachmentPickerActions.onPickImage,
                            pickVideo = attachmentPickerActions.onPickVideo,
                            pickAlbum = attachmentPickerActions.onPickAlbum,
                            shoot = attachmentPickerActions.onShoot,
                            pickLocation = attachmentPickerActions.onPickLocation,
                            pickFile = attachmentPickerActions.onPickFile,
                            openMcpSettings = {
                                navController.navigate(Screen.OrbisConversationMcpSettings(
                                    conversation.assistantId.toString(), conversation.id.toString())) {
                                    launchSingleTop = true
                                }
                            },
                            openContext = onManualContext,
                            openExtensions = { showOrbisExtensions = true },
                            openScreenShare = {
                                // Use this conversation's owner, never a global selected-assistant
                                // preference which may have changed in another window.
                                screenShareContext.startActivity(OrbisScreenShareActivity.intent(
                                    screenShareContext, conversation.assistantId.toString(), conversation.id.toString()))
                            },
                        )
                    },
                )
                }
                if (BuildConfig.ORBIS_ENABLED && !setting.displaySetting.orbisChatDockHidden) OrbisChatDock(
                    ownerAssistantId = conversation.assistantId.toString(),
                    conversationId = conversation.id.toString(),
                    dockVisible = !WindowInsets.isImeVisible,
                    dockWindowInsets = if (embeddedInFloatingWindow) WindowInsets(0, 0, 0, 0) else null,
                )
                }
                }
            },
            containerColor = Color.Transparent,
        ) { innerPadding ->
            Box(Modifier.fillMaxSize()) {
            val currentConversationForActions by rememberUpdatedState(conversation)
            val currentOnManualContextForActions by rememberUpdatedState(onManualContext)
            val chatActionCallbacks = remember(conversation.id, conversation.assistantId) {
                me.rerere.rikkahub.ui.components.message.OrbisChatActionCallbacks(
                    conversationId = conversation.id.toString(),
                    assistantId = conversation.assistantId.toString(),
                    onOpenCompactionSheet = { currentOnManualContextForActions() },
                    onOpenReasoningOptimize = {
                        optimizeDialogIncludeAll = false
                        optimizeDialogModelFilter = me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter.ALL_MODELS
                        optimizeDialogContextMode = me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningContextMode.FULL_CONTEXT
                        pendingOptimizeRequest = PendingReasoningOptimizeRequest(
                            title = "一键优化本窗口思考链",
                            scope = me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
                            allowIncludeAllToggle = true,
                        )
                    },
                    onOpenExportSheet = {
                        val msgs = currentConversationForActions.currentMessages
                        if (msgs.isNotEmpty()) {
                            exportSnapshotMessages = msgs
                        } else {
                            toaster.show("当前窗口还没有可导出的聊天记录", type = ToastType.Warning)
                        }
                    },
                )
            }
            CompositionLocalProvider(
                me.rerere.rikkahub.ui.components.message.LocalOrbisChatActionCallbacks provides chatActionCallbacks,
            ) {
            val pendingNotifications = remember(
                eventInbox.events,
                conversation.id,
                conversation.assistantId,
                conversation.messageNodes.size,
            ) {
                orbisPendingConversationNotifications(eventInbox.events, conversation)
            }
            ChatList(
                innerPadding = innerPadding,
                conversation = conversation,
                notifications = pendingNotifications,
                onDismissNotification = vm::dismissOrbisNotification,
                state = chatListState,
                bottomFollowState = bottomFollowState,
                loading = loadingJob != null,
                processingStatus = processingStatus,
                previewMode = previewMode,
                readReceiptVisible = (bigScreen || (drawerState.currentValue == DrawerValue.Closed &&
                    drawerState.targetValue == DrawerValue.Closed)) && !showFilesSheet && !showOrbisExtensions &&
                    !showOrbisPrompt && batchVoiceState.phase == VoicePhase.Off,
                settings = setting,
                hazeState = hazeState,
                errors = errors,
                onDismissError = onDismissError,
                onClearAllErrors = onClearAllErrors,
                onRegenerate = {
                    vm.regenerateAtMessage(it)
                },
                onEdit = {
                    // Never put hidden original content in an editable draft, or save a redacted
                    // presentation over the assistant's original tool/context record.
                    if (!it.hasPrivateRoomToolContent()) {
                        inputState.orbisQuote = null // Editing keeps the original message's quote, not a new draft quote.
                        inputState.editingMessage = it.id
                        inputState.setContents(it.parts)
                    }
                },
                onForkMessage = {
                    scope.launch {
                        val fork = vm.forkMessage(message = it) ?: return@launch
                        navigateToChatPage(navController, chatId = fork.id)
                    }
                },
                onDelete = {
                    if (loadingJob != null) {
                        vm.showDeleteBlockedWhileGeneratingError()
                    } else {
                        vm.deleteMessage(it)
                    }
                },
                onRecall = { message -> scope.launch {
                    try { vm.recallMessage(message) }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                    catch (error: Exception) { toaster.show(error.message ?: "撤回未成功，请稍后重试", type = ToastType.Error) }
                } },
                onEventPresentation = { edit -> vm.saveOrbisEventPresentation(conversation.id, edit) },
                onDeleteToolRecord = { messageId, toolCallId ->
                    scope.launch {
                        try {
                            vm.deleteToolRecord(messageId, toolCallId)
                            toaster.show("已清理该条工具记录（AI 仍保留简短调用记录），可在该回复下撤销")
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            toaster.show(error.message ?: "删除失败，原记录未变", type = ToastType.Error)
                        }
                    }
                },
                onRestoreToolRecord = { messageId, toolCallId ->
                    scope.launch {
                        try {
                            vm.restoreToolRecord(messageId, toolCallId)
                            toaster.show("工具记录已恢复，不会重新执行")
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            toaster.show(error.message ?: "恢复失败", type = ToastType.Error)
                        }
                    }
                },
                onUpdateMessage = { newNode ->
                    vm.selectMessageNode(newNode.id, newNode.selectIndex)
                },
                onVoiceNotePlayed = vm::saveVoiceNotePlayed,
                onClickSuggestion = { suggestion ->
                    inputState.orbisQuote = null
                    inputState.editingMessage = null
                    inputState.setMessageText(suggestion)
                },
                onTranslate = { message, locale ->
                    vm.translateMessage(message, locale)
                },
                onClearTranslation = { message ->
                    vm.clearTranslationField(message.id)
                },
                onJumpToMessage = { index ->
                    bottomFollowState.stopForNavigation()
                    previewMode = false
                    scope.launch {
                        chatListState.requestScrollToItem(archiveTimelineIndex(screenShareContext, conversation, index))
                    }
                },
                onToolApproval = { toolCallId, approved, reason, remember ->
                    vm.handleToolApproval(toolCallId, approved, reason, remember)
                },
                onToolAnswer = { toolCallId, answer ->
                    vm.handleToolAnswer(toolCallId, answer)
                },
                onToggleFavorite = { node ->
                    vm.toggleMessageFavorite(node)
                },
                onOptimizeMessageReasoning = { message ->
                    optimizeDialogIncludeAll = false
                    optimizeDialogContextMode = me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningContextMode.FULL_CONTEXT
                    pendingOptimizeRequest = PendingReasoningOptimizeRequest(
                        title = "优化本条消息思考链",
                        scope = me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES,
                        allowIncludeAllToggle = false,
                        specificMessageIds = listOf(message.id),
                    )
                },
                selectionState = selectionState,
                onSelectionStateChange = { selectionState = it },
                onToggleReasoningScrubExclusion = { message ->
                    scope.launch {
                        try {
                            val excluded = vm.toggleReasoningScrubExclusion(message.id)
                            toaster.show(
                                if (excluded) "已设为回传时置空此思考（本地原文保留）"
                                else "已恢复回传此思考"
                            )
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            toaster.show(error.message ?: "切换失败", type = ToastType.Error)
                        }
                    }
                },
                historyMutationDisabledReason = when {
                    loadingJob != null -> "正在生成，请等待当前回复结束。"
                    batchVoiceState.isActive -> "正在通话，请结束通话后再整理消息。"
                    else -> null
                },
                onPreviewMessageBatch = vm::previewMessageBatch,
                onApplyMessageBatch = vm::applyMessageBatch,
                onQuote = { node ->
                    try {
                        inputState.orbisQuote = vm.prepareQuotedReply(node)
                    } catch (error: Exception) {
                        toaster.show(error.message ?: "无法引用这条消息", type = ToastType.Error)
                    }
                },
                onQuoteJump = { quote ->
                    val index = if (quote.sourceConversationId == conversation.id)
                        conversation.messageNodes.indexOfFirst { it.id == quote.sourceNodeId &&
                            it.messages.any { message -> message.id == quote.sourceMessageId } } else -1
                    if (index < 0) {
                        toaster.show("原消息不在当前窗口或已删除，引用正文快照仍保留。")
                    } else {
                        bottomFollowState.stopForNavigation()
                        previewMode = false
                        scope.launch { chatListState.requestScrollToItem(archiveTimelineIndex(screenShareContext, conversation, index)) }
                        if (conversation.messageNodes[index].currentMessage.id != quote.sourceMessageId)
                            toaster.show("已定位消息；当前显示另一个回答，引用仍是当时选中的正文。")
                    }
                },
                onConversationSystemPromptChange = { newPrompt ->
                    vm.updateConversation(conversation.copy(customSystemPrompt = newPrompt))
                    vm.saveConversationAsync()
                },
            )
            }
            if (BuildConfig.ORBIS_ENABLED) me.rerere.rikkahub.ui.pages.orbis.ThemeEmotionScene(
                "viewport", "front", Modifier.fillMaxSize().emotionViewportClip(innerPadding))
            if (BuildConfig.ORBIS_ENABLED && !conversation.isConsultation) {
                me.rerere.rikkahub.ui.pages.orbis.OrbisFullscreenEffectOverlay(
                    request = activeEffectRequest,
                    reducedMotion = patReducedMotion,
                    onDismiss = { activeEffectRequest = null },
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (BuildConfig.ORBIS_ENABLED && !conversation.isConsultation) me.rerere.rikkahub.ui.pages.orbis.music.MusicOverlay(
                ownerName = setting.assistants.firstOrNull { it.id == conversation.assistantId }?.name ?: "AI",
                modifier = Modifier.fillMaxSize().padding(innerPadding).padding(horizontal = 8.dp))
            if (!conversation.isConsultation && !selectionState.active) {
                val activeMergeRollback by vm.activeMergeRollback.collectAsStateWithLifecycle()
                var undoingMerge by remember(conversation.id) { mutableStateOf(false) }
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(
                            top = innerPadding.calculateTopPadding() + 6.dp,
                            start = 12.dp,
                            end = 12.dp,
                        ),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OrbisMergeUndoBanner(
                        summary = activeMergeRollback,
                        busy = undoingMerge,
                        onUndo = {
                            if (undoingMerge) return@OrbisMergeUndoBanner
                            undoingMerge = true
                            scope.launch {
                                try {
                                    val undone = vm.undoConversationMerge(conversation.id).getOrThrow()
                                    val msg = buildString {
                                        append("已撤回与「${undone.secondaryTitle}」的合并")
                                        if (undone.restoredSentinelCount > 0) {
                                            append("，并恢复 ${undone.restoredSentinelCount} 条原窗哨兵")
                                        }
                                    }
                                    toaster.show(msg, type = ToastType.Success)
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    toaster.show(error.message ?: "撤回合并失败", type = ToastType.Error)
                                } finally {
                                    undoingMerge = false
                                }
                            }
                        },
                    )
                    me.rerere.rikkahub.ui.pages.orbis.OrbisReasoningOptimizationBanner(
                        state = reasoningOptState,
                        undoing = undoingReasoningOpt,
                        onCancel = { vm.cancelReasoningOptimization() },
                        onUndo = undoReasoningAction,
                        onRetry = retryReasoningAction,
                        onDismiss = { vm.dismissReasoningOptimizationBanner() },
                        onResume = resumeReasoningAction,
                        onRetryReadCheckpoint = { vm.retryRestoreReasoningResumeCheckpoint() },
                        onRetryClearCheckpointFile = { vm.retryClearReasoningCheckpointFile() },
                    )
                }
            }
            }
        }

        pendingOptimizeRequest?.let { req ->
            me.rerere.rikkahub.ui.pages.orbis.OrbisReasoningOptimizeConfirmDialog(
                title = req.title,
                allowIncludeAllToggle = req.allowIncludeAllToggle,
                includeAllHistory = optimizeDialogIncludeAll,
                onIncludeAllHistoryChange = { optimizeDialogIncludeAll = it },
                targetModelFilter = optimizeDialogModelFilter,
                onTargetModelFilterChange = { optimizeDialogModelFilter = it },
                contextMode = optimizeDialogContextMode,
                onContextModeChange = { optimizeDialogContextMode = it },
                plan = optimizeDialogPlan,
                loadingPlan = optimizeDialogLoadingPlan,
                planError = optimizeDialogPlanError,
                onConfirm = {
                    val includeAll = req.allowIncludeAllToggle && optimizeDialogIncludeAll
                    val modelFilter = if (req.allowIncludeAllToggle) {
                        optimizeDialogModelFilter
                    } else {
                        me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter.ALL_MODELS
                    }
                    val chosenContextMode = optimizeDialogContextMode
                    pendingOptimizeRequest = null
                    if (req.exitMultiSelectOnConfirm) {
                        selectionState = selectionState.exit()
                    }
                    vm.startReasoningOptimization(
                        scope = req.scope,
                        includeAllHistory = includeAll,
                        specificMessageIds = req.specificMessageIds,
                        targetModelFilter = modelFilter,
                        contextMode = chosenContextMode,
                    ).onFailure { err ->
                        toaster.show(err.message ?: "无法启动思考链优化", type = ToastType.Warning)
                    }
                },
                onDismiss = { pendingOptimizeRequest = null },
            )
        }

        ChatExportSheet(
            visible = showMultiSelectExportSheet,
            onDismissRequest = {
                showMultiSelectExportSheet = false
                exportSnapshotMessages = emptyList()
                selectionState = selectionState.exit()
            },
            conversation = conversation,
            selectedMessages = exportSnapshotMessages,
        )

        if (showMultiSelectDeleteConfirm) {
            val targetIds = selectionState.selectedNodeIds
            AlertDialog(
                onDismissRequest = { if (!multiSelectBatchBusy) showMultiSelectDeleteConfirm = false },
                title = { Text("确认删除所选消息") },
                text = {
                    Text("将从当前窗口删除已选的 ${targetIds.size} 条消息及其所有回答分支，此操作不可撤销。确定删除吗？")
                },
                dismissButton = {
                    TextButton(
                        enabled = !multiSelectBatchBusy,
                        onClick = { showMultiSelectDeleteConfirm = false },
                    ) { Text("取消") }
                },
                confirmButton = {
                    TextButton(
                        enabled = !multiSelectBatchBusy && targetIds.isNotEmpty(),
                        onClick = {
                            if (multiSelectBatchBusy) return@TextButton
                            multiSelectBatchBusy = true
                            scope.launch {
                                try {
                                    val removed = vm.deleteMessageNodesBatch(targetIds)
                                    showMultiSelectDeleteConfirm = false
                                    selectionState = selectionState.exit()
                                    toaster.show("已删除 $removed 条消息", type = ToastType.Success)
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    toaster.show(error.message ?: "批量删除失败", type = ToastType.Error)
                                } finally {
                                    multiSelectBatchBusy = false
                                }
                            }
                        },
                    ) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
                },
            )
        }

        patNoteDialogTarget?.let { target ->
            me.rerere.rikkahub.ui.pages.orbis.OrbisPatNoteDialog(
                targetLabel = if (target == "human") "自己" else assistant.name.ifBlank { "AI" },
                humanSuffix = setting.displaySetting.orbisHumanPatSuffix,
                onSaveHumanSuffix = { newSuffix ->
                    vm.updateHumanPatSuffix(newSuffix)
                    toaster.show(
                        if (newSuffix.isBlank()) "已清空我的被拍后缀" else "已保存被拍后缀：$newSuffix",
                        type = ToastType.Success,
                    )
                },
                onConfirm = { note ->
                    patNoteDialogTarget = null
                    scope.launch {
                        vm.humanPat(target, note).onSuccess {
                            bottomFollowState.followForSend(chatListState.isScrollInProgress)
                        }.onFailure { err ->
                            toaster.show(err.message ?: "拍一拍失败", type = ToastType.Error)
                        }
                    }
                },
                onDismiss = { patNoteDialogTarget = null },
            )
        }

        if (BuildConfig.ORBIS_ENABLED && showOrbisPrompt) {
            val promptAssistant = setting.assistants.firstOrNull { it.id == conversation.assistantId }
            val promptModel = promptAssistant?.let { setting.findModelById(it.chatModelId ?: setting.chatModelId) }
            OrbisConversationPromptSheet(
                conversationId = conversation.id.toString(),
                prompt = conversation.orbisPrompt,
                generating = loadingJob != null,
                composerOpacity = setting.displaySetting.appearanceForStyle(LocalOrbisDeepSeekStyle.current).composerOpacity,
                onSave = vm::saveOrbisPrompt,
                onDismiss = { showOrbisPrompt = false },
                assistant = promptAssistant,
                model = promptModel,
                provider = promptModel?.findProvider(setting.providers),
                onSaveGenerationParameters = vm::saveOrbisGenerationParameters,
                audioAnalysisContent = {
                    promptAssistant?.let {
                        me.rerere.rikkahub.ui.components.ai.OrbisAudioAnalysisAssistantSetting(it.id, setting)
                    }
                },
            )
        }
        if (BuildConfig.ORBIS_ENABLED && showWindowHistoryCleanupDialog) {
            val stats = windowHistoryCleanupStats
            AlertDialog(
                onDismissRequest = { if (!windowHistoryCleanupBusy) showWindowHistoryCleanupDialog = false },
                title = { Text("一键清理本窗口工具 / 思考记录") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "清理工具记录会隐藏本窗口所有已完成工具卡片（等同逐条点垃圾桶），不删聊天正文也不删思考记录；AI 侧会留存一份简短调用记录（仅工具名与状态，不含具体参数与回传内容），防止 AI 误以为没调用过。所有清理均可随时撤销。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (stats == null) {
                            Text("正在统计本窗口记录…", style = MaterialTheme.typography.bodySmall)
                        } else {
                            Text(
                                text = "当前可清理工具：${stats.clearableToolCount} 条 · 可单独清理旧思考：${stats.prunableReasoningCount} 条",
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Button(
                                onClick = {
                                    if (windowHistoryCleanupBusy) return@Button
                                    windowHistoryCleanupBusy = true
                                    scope.launch {
                                        try {
                                            val res = vm.clearAllToolRecords()
                                            showWindowHistoryCleanupDialog = false
                                            if (res.affectedTools > 0) {
                                                toaster.show(
                                                    "已清理 ${res.affectedTools} 条工具记录（AI 仍保留简短调用记录，可随时撤销）",
                                                    type = ToastType.Success,
                                                )
                                            } else {
                                                toaster.show("当前窗口没有可清理的已完成工具记录", type = ToastType.Normal)
                                            }
                                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                            throw cancelled
                                        } catch (error: Exception) {
                                            toaster.show(error.message ?: "清理失败，请先停止当前回复后重试。", type = ToastType.Warning)
                                        } finally {
                                            windowHistoryCleanupBusy = false
                                        }
                                    }
                                },
                                enabled = !windowHistoryCleanupBusy && stats.clearableToolCount > 0,
                                modifier = Modifier.fillMaxWidth().testTag("orbis-confirm-clear-all-tools"),
                            ) {
                                Text("清理全部工具记录（${stats.clearableToolCount} 条，保留思考）")
                            }
                            OutlinedButton(
                                onClick = {
                                    if (windowHistoryCleanupBusy) return@OutlinedButton
                                    windowHistoryCleanupBusy = true
                                    scope.launch {
                                        try {
                                            val count = vm.pruneWindowReasoningOnly()
                                            showWindowHistoryCleanupDialog = false
                                            if (count > 0) {
                                                toaster.show("已单独清理 $count 条旧思考记录（保留工具，可随时恢复）", type = ToastType.Success)
                                            } else {
                                                toaster.show("当前没有可单独清理的旧思考记录（最近两轮及仍带工具的旧轮受保护）", type = ToastType.Normal)
                                            }
                                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                            throw cancelled
                                        } catch (error: Exception) {
                                            toaster.show(error.message ?: "清理失败，请先停止当前回复后重试。", type = ToastType.Warning)
                                        } finally {
                                            windowHistoryCleanupBusy = false
                                        }
                                    }
                                },
                                enabled = !windowHistoryCleanupBusy && stats.prunableReasoningCount > 0,
                                modifier = Modifier.fillMaxWidth().testTag("orbis-confirm-prune-reasoning-only"),
                            ) {
                                Text("仅清理旧思考记录（${stats.prunableReasoningCount} 条，保留工具）")
                            }
                            if (stats.restorableToolCount > 0) {
                                TextButton(
                                    onClick = {
                                        if (windowHistoryCleanupBusy) return@TextButton
                                        windowHistoryCleanupBusy = true
                                        scope.launch {
                                            try {
                                                val res = vm.restoreAllToolRecords()
                                                showWindowHistoryCleanupDialog = false
                                                toaster.show("已恢复 ${res.affectedTools} 条工具记录（不会重新执行）", type = ToastType.Success)
                                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                throw cancelled
                                            } catch (error: Exception) {
                                                toaster.show(error.message ?: "恢复失败", type = ToastType.Warning)
                                            } finally {
                                                windowHistoryCleanupBusy = false
                                            }
                                        }
                                    },
                                    enabled = !windowHistoryCleanupBusy,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("恢复本窗口全部已清理工具记录（${stats.restorableToolCount} 条）")
                                }
                            }
                            if (stats.activeReasoningBatches > 0) {
                                TextButton(
                                    onClick = {
                                        if (windowHistoryCleanupBusy) return@TextButton
                                        windowHistoryCleanupBusy = true
                                        scope.launch {
                                            try {
                                                val count = vm.restoreWindowReasoningBatches()
                                                showWindowHistoryCleanupDialog = false
                                                toaster.show("已恢复 $count 批旧思考记录", type = ToastType.Success)
                                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                throw cancelled
                                            } catch (error: Exception) {
                                                toaster.show(error.message ?: "恢复失败", type = ToastType.Warning)
                                            } finally {
                                                windowHistoryCleanupBusy = false
                                            }
                                        }
                                    },
                                    enabled = !windowHistoryCleanupBusy,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("恢复已清理的旧思考批次（${stats.activeReasoningBatches} 批）")
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = { showWindowHistoryCleanupDialog = false },
                        enabled = !windowHistoryCleanupBusy,
                    ) {
                        Text("关闭")
                    }
                },
            )
        }
        if (BuildConfig.ORBIS_ENABLED && showOrbisExtensions) {
            InjectionQuickConfigSheet(
                conversation = conversation, assistant = assistant, settings = setting,
                onUpdateAssistant = { updated ->
                    vm.updateSettings(setting.copy(assistants = setting.assistants.map {
                        if (it.id == updated.id) me.rerere.rikkahub.data.ai.tools.mergeAssistantEditPreservingToolGroups(it, updated) else it
                    }))
                },
                onUpdateConversation = { updated -> vm.saveConversationConfiguration(conversation, updated) },
                onDismiss = { showOrbisExtensions = false },
                onDismissAll = { showOrbisExtensions = false },
            )
        }
        if (showFilesSheet) {
            ChatFilesPickerSheet(
                inputState = inputState,
                setting = setting,
                conversation = conversation,
                assistant = assistant,
                vm = vm,
                attachmentPickerActions = attachmentPickerActions,
                onStartVoiceMode = onStartVoiceMode,
                onStartVideoMode = onStartVideoMode,
                onDismiss = { showFilesSheet = false },
            )
        }
    }
    }
}

@Composable
private fun ChatFilesPickerSheet(
    inputState: ChatInputState,
    setting: Settings,
    conversation: Conversation,
    assistant: Assistant,
    vm: ChatVM,
    attachmentPickerActions: ChatAttachmentPickerActions,
    onStartVoiceMode: () -> Unit,
    onStartVideoMode: () -> Unit,
    onDismiss: () -> Unit,
) {
    val voiceState by vm.voiceSession.state.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    var showInjectionSheet by remember { mutableStateOf(false) }
    var showCompressDialog by remember { mutableStateOf(false) }

    fun dismissAll() {
        showInjectionSheet = false
        showCompressDialog = false
        onDismiss()
    }

    val filesSheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
    )
    ModalBottomSheet(
        sheetState = filesSheetState,
        onDismissRequest = { dismissAll() },
    ) {
        FilesPicker(
            conversation = conversation,
            state = inputState,
            assistant = assistant,
            mcpManager = vm.mcpManager,
            onCompressContext = { additionalPrompt, targetTokens, keepRecentMessages ->
                vm.handleCompressContext(additionalPrompt, targetTokens, keepRecentMessages)
            },
            onUpdateAssistant = {
                vm.updateSettings(
                    setting.copy(
                        assistants = setting.assistants.map { assistant ->
                            if (assistant.id == it.id) {
                                me.rerere.rikkahub.data.ai.tools.mergeAssistantEditPreservingToolGroups(assistant, it)
                            } else {
                                assistant
                            }
                        }
                    )
                )
            },
            onUpdateConversation = {
                vm.saveConversationConfiguration(conversation, it)
            },
            showInjectionSheet = showInjectionSheet,
            onShowInjectionSheetChange = { showInjectionSheet = it },
            showCompressDialog = showCompressDialog,
            onShowCompressDialogChange = { showCompressDialog = it },
            onDismiss = { dismissAll() },
            onTakePic = attachmentPickerActions.onTakePicture,
            onPickImage = attachmentPickerActions.onPickImage,
            onPickVideo = attachmentPickerActions.onPickVideo,
            onPickAudio = attachmentPickerActions.onPickAudio,
            onPickFile = attachmentPickerActions.onPickFile,
            // The starter performs the shared local preflight and explains a missing setting.
            // Do not hide this entry solely because a provider uses local rather than server VAD.
            onStartVoiceMode = if (
                voiceState.phase == VoicePhase.Off
            ) {
                {
                    dismissAll()
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    onStartVoiceMode()
                }
            } else null,
            onStartVideoMode = if (BuildConfig.ORBIS_ENABLED && voiceState.phase == VoicePhase.Off) {
                {
                    dismissAll()
                    focusManager.clearFocus(force = true)
                    keyboardController?.hide()
                    onStartVideoMode()
                }
            } else null,
        )
    }
}

@Composable
private fun TopBar(
    settings: Settings,
    conversation: Conversation,
    compactionState: OrbisCompactionUiState,
    onOpenCompaction: () -> Unit,
    onSaveCompactionThreshold: (Int) -> Unit,
    onDeleteCompactionEvent: (Uuid) -> Unit,
    onDeleteCompactionEventsBatch: ((List<Uuid>) -> Unit)? = null,
    onRollbackCompaction: () -> Unit,
    onSetPairedCompactionEnabled: (Boolean) -> Unit,
    onManualContext: () -> Unit,
    sustainedReasoningOptimizationEnabled: Boolean,
    reasoningOptimizationState: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState,
    onToggleSustainedReasoningOptimization: (Boolean) -> Unit,
    onRequestOneTapReasoningOptimize: () -> Unit,
    onCancelReasoningOptimize: () -> Unit,
    onUndoReasoningOptimize: () -> Unit,
    onRetryReasoningOptimize: () -> Unit,
    onResumeReasoningOptimize: () -> Unit = {},
    onDiscardReasoningResume: () -> Unit = {},
    onRetryReadReasoningCheckpoint: () -> Unit = {},
    onRetryClearReasoningCheckpointFile: () -> Unit = {},
    isGenerating: Boolean,
    drawerState: DrawerState,
    bigScreen: Boolean,
    previewMode: Boolean,
    onClickMenu: () -> Unit,
    onNewChat: () -> Unit,
    onUpdateTitle: suspend (String) -> Boolean,
    embeddedInFloatingWindow: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    var titleDraft by remember(conversation.id) { mutableStateOf<String?>(null) }
    var titleSaving by remember(conversation.id) { mutableStateOf(false) }
    var titleError by remember(conversation.id) { mutableStateOf<String?>(null) }
    fun openTitleEditor() {
        titleDraft = conversation.title
        titleError = null
    }

    if (BuildConfig.ORBIS_ENABLED) {
        var manualVisible by rememberSharedPreferenceBoolean("orbis_chat_manual_visible", true)
        val assistant = settings.getAssistantById(conversation.assistantId) ?: settings.getCurrentAssistant()
        var originalArchivesOpen by remember(assistant.id) { mutableStateOf(false) }
        if (originalArchivesOpen) me.rerere.rikkahub.ui.pages.orbis.OrbisOriginalArchives(assistant.id) { originalArchivesOpen = false }
        val model = settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
        // A 350K conversation must not be re-serialized on the main thread for every streamed token.
        val usageConfiguration = remember(assistant, model, conversation.customSystemPrompt,
            conversation.orbisPrompt, conversation.modeInjectionIds, conversation.lorebookIds, conversation.workspaceCwd) {
            me.rerere.rikkahub.data.ai.preparedContextConfiguration(assistant, model,
                conversation.customSystemPrompt, conversation.orbisPrompt, conversation.modeInjectionIds,
                conversation.lorebookIds, conversation.workspaceCwd)
        }
        val topBarContext = LocalContext.current
        val topBarPruningRepo = remember(conversation.id, assistant.id) {
            me.rerere.rikkahub.data.ai.contextpruning.AndroidContextPruning.open(
                topBarContext,
                assistant.id,
                conversation.id,
            )
        }
        var topBarPruningState by remember(topBarPruningRepo) {
            mutableStateOf<me.rerere.rikkahub.data.ai.contextpruning.ContextPruningState?>(null)
        }
        LaunchedEffect(topBarPruningRepo) {
            try {
                withContext(Dispatchers.IO) { topBarPruningRepo.snapshot() }
                topBarPruningRepo.states.collect { topBarPruningState = it }
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                topBarPruningState = null
            }
        }
        // Key the async value itself too: produceState retains its old value until its effect runs.
        val estimateKey = listOf(conversation.id, conversation.compactionEpoch, usageConfiguration,
            isGenerating, topBarPruningState, if (isGenerating) null else conversation.messageNodes)
        val estimation by produceState<Pair<List<Any?>, Triple<CompactionContextEstimate, me.rerere.rikkahub.data.ai.ResolvedDisplayContextUsage?, me.rerere.rikkahub.data.ai.compaction.OrbisContextBreakdown>>?>(null,
            conversation.id, conversation.compactionEpoch, usageConfiguration, isGenerating, topBarPruningState,
            if (isGenerating) null else conversation.messageNodes) {
            value = null
            if (!isGenerating) value = withContext(Dispatchers.Default) {
                val rawMessages = conversation.currentMessages
                val effectiveMessages = topBarPruningState?.let {
                    me.rerere.rikkahub.data.ai.contextpruning.projectContextPruningForRequest(rawMessages, it)
                } ?: rawMessages
                estimateKey to Triple(
                    me.rerere.rikkahub.data.ai.compaction.estimateActiveMessageBodies(effectiveMessages),
                    me.rerere.rikkahub.data.ai.resolveDisplayPreparedContextUsage(rawMessages, conversation.compactionEpoch,
                        assistant.id, model?.id, usageConfiguration, pruningState = topBarPruningState),
                    me.rerere.rikkahub.data.ai.compaction.estimateActiveContextBreakdown(effectiveMessages),
                )
            }
        }
        val estimate = estimation?.takeIf { it.first == estimateKey }?.second
        val requestUsage = estimate?.second
        val budget = remember(conversation.messageNodes, conversation.compactionEpoch, model?.id, model?.modelId,
            assistant.compactionThresholdTokens, isGenerating, estimate) {
            deriveOrbisContextBudget(
                currentMessages = conversation.currentMessages,
                currentModelId = model?.id,
                referenceLimit = model?.modelId?.let { ModelRegistry.MODEL_CONTEXT_LENGTH.getData(it) },
                isGenerating = isGenerating,
                reminderThresholdTokens = assistant.compactionThresholdTokens,
                currentUsageTokens = requestUsage?.tokens,
                currentUsageSource = requestUsage?.let {
                    if (it.approximate) "carried_prepared_request_estimate" else "prepared_request_estimate"
                },
                currentUsageApproximate = requestUsage?.approximate == true,
                currentEstimatePending = !isGenerating && estimate == null,
                requirePreparedRequest = true,
                bodyUsageTokens = estimate?.first?.tokens,
                requestPreparedAtMillis = requestUsage?.preparedAtMillis,
                breakdown = estimate?.third,
            )
        }
        val headerOpacity = settings.displaySetting.appearanceForStyle(LocalOrbisDeepSeekStyle.current).headerOpacity
        val smallWindow = me.rerere.rikkahub.ui.pages.orbis.rememberOrbisSmallWindowMetrics(embeddedInFloatingWindow)
        // Photos affect system status-icon contrast, not the selected day/night control palette.
        OrbisVisualTheme {
        Column {
            OrbisChatHeaderLayout(
                modifier = if (embeddedInFloatingWindow) {
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp)
                } else {
                    Modifier.fillMaxWidth().statusBarsPadding()
                        .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                        .padding(horizontal = if (smallWindow.isCompact) 8.dp else 10.dp)
                },
                maxActionScale = smallWindow.topBarActionMaxScale,
                minimumRowHeightDp = smallWindow.topBarRowMinHeightDp,
                title = {
                    Box(Modifier.heightIn(min = smallWindow.topBarTitleMinHeightDp.dp).clickable { openTitleEditor() },
                        contentAlignment = Alignment.CenterStart) {
                        OrbisHeaderControlSurface(headerOpacity) {
                            Column(
                                Modifier.padding(
                                    horizontal = smallWindow.topBarTitleHorizontalPaddingDp.dp,
                                    vertical = smallWindow.topBarTitleVerticalPaddingDp.dp,
                                ),
                            ) {
                                Text(assistant.name.ifBlank { "AI" },
                                    fontSize = smallWindow.topBarTitleFontSizeSp.sp,
                                    lineHeight = smallWindow.topBarTitleLineHeightSp.sp,
                                    maxLines = 1,
                                    color = OrbisTheme.colors.ink, overflow = TextOverflow.Ellipsis)
                                if (conversation.title.isNotBlank() && conversation.title != assistant.name)
                                    Text(conversation.title, fontSize = 10.sp, lineHeight = 14.sp, maxLines = 1,
                                        color = OrbisTheme.colors.mutedInk, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                },
                leadingActions = buildList {
                    if (assistant.orbisBodyEnabled && !conversation.isConsultation) add(OrbisChatHeaderAction("body") {
                        me.rerere.rikkahub.ui.pages.orbis.OrbisBodyEntry(assistant.id.toString(), conversation.id.toString(), assistantName = assistant.name)
                    })
                    if (!conversation.isConsultation) add(OrbisChatHeaderAction("web") {
                        me.rerere.rikkahub.ui.pages.orbis.OrbisWebEntry(assistant.id.toString(), conversation.id.toString())
                    })
                },
                trailingActions = buildList {
                    if (!conversation.isConsultation) add(OrbisChatHeaderAction("community") {
                        me.rerere.rikkahub.ui.pages.orbis.community.CommunityEntry(assistant.id.toString())
                    })
                    add(OrbisChatHeaderAction("music") { me.rerere.rikkahub.ui.pages.orbis.music.MusicEntry() })
                    add(OrbisChatHeaderAction("budget") {
                        val budgetContext = LocalContext.current
                        val budgetScope = rememberCoroutineScope()
                        val budgetSegRepo = remember(conversation.id, conversation.assistantId) {
                            me.rerere.rikkahub.data.ai.segmentarchive.AndroidSegmentArchive.open(
                                budgetContext, conversation.assistantId, conversation.id
                            )
                        }
                        var budgetSegState by remember(budgetSegRepo) {
                            mutableStateOf<me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveState?>(null)
                        }
                        LaunchedEffect(budgetSegRepo) {
                            try {
                                withContext(Dispatchers.IO) { budgetSegRepo.snapshot() }
                                budgetSegRepo.states.collect { budgetSegState = it }
                            } catch (cancel: kotlinx.coroutines.CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                budgetSegState = null
                            }
                        }
                        val budgetSegItems = remember(
                            budgetSegState,
                            if (isGenerating) conversation.messageNodes.size else conversation.messageNodes,
                        ) {
                            val archives = budgetSegState?.archives.orEmpty()
                            if (archives.isEmpty()) return@remember emptyList()
                            val live = conversation.currentMessages
                            archives.reversed().map { record ->
                                record to me.rerere.rikkahub.data.ai.segmentarchive.segmentArchiveProjectionStatus(live, record)
                            }
                        }
                        OrbisHeaderControlSurface(headerOpacity, shape = CircleShape) {
                            OrbisContextBudgetButton(
                                budget = budget,
                                nativeFrame = remember(settings.themeId, settings.customThemes) {
                                    settings.customThemes.firstOrNull { it.id == settings.themeId }?.nativeContextFrame()
                                },
                                nativeMeter = remember(settings.themeId, settings.customThemes) {
                                    settings.customThemes.firstOrNull { it.id == settings.themeId }?.nativeContextMeter()
                                },
                                modelLabel = model?.let { it.displayName.ifBlank { it.modelId } } ?: "未选择",
                                compactionState = compactionState.copy(busy = compactionState.busy || isGenerating),
                                onSaveThreshold = onSaveCompactionThreshold,
                                onDeleteEvent = onDeleteCompactionEvent,
                                onDeleteEventsBatch = onDeleteCompactionEventsBatch,
                                onRollbackLatest = onRollbackCompaction,
                                onSetPairedCompactionEnabled = onSetPairedCompactionEnabled.takeUnless { conversation.isConsultation },
                                onOpen = onOpenCompaction,
                                onManualContext = onManualContext.takeIf { conversation.messageNodes.isNotEmpty() },
                                onOriginalArchives = { originalArchivesOpen = true },
                                segmentArchiveRecords = budgetSegItems,
                                onDeleteRestoredSegmentArchive = { record ->
                                    budgetScope.launch {
                                        try {
                                            withContext(Dispatchers.IO) { budgetSegRepo.deleteRestored(record) }
                                            toaster.show("已删除归档记录，聊天原文已保留。", type = ToastType.Success)
                                        } catch (cancel: kotlinx.coroutines.CancellationException) {
                                            throw cancel
                                        } catch (error: me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveRejected) {
                                            toaster.show(error.detail, type = ToastType.Warning)
                                        } catch (_: Exception) {
                                            toaster.show("删除归档记录失败，请稍后重试。", type = ToastType.Error)
                                        }
                                    }
                                },
                                onRestoreSegmentArchive = { archiveId ->
                                    budgetScope.launch {
                                        runCatching {
                                            withContext(Dispatchers.IO) { budgetSegRepo.restore(archiveId) }
                                        }
                                    }
                                },
                                onToggleColdSegmentArchive = { archiveId, cold ->
                                    budgetScope.launch {
                                        runCatching {
                                            withContext(Dispatchers.IO) { budgetSegRepo.setColdArchived(archiveId, cold) }
                                        }
                                    }
                                },
                                sustainedReasoningOptimizationEnabled = sustainedReasoningOptimizationEnabled,
                                reasoningOptimizationState = reasoningOptimizationState,
                                onToggleSustainedReasoningOptimization = onToggleSustainedReasoningOptimization.takeUnless { conversation.isConsultation },
                                onRequestOneTapReasoningOptimize = onRequestOneTapReasoningOptimize.takeUnless { conversation.isConsultation },
                                onCancelReasoningOptimize = onCancelReasoningOptimize,
                                onUndoReasoningOptimize = onUndoReasoningOptimize,
                                onRetryReasoningOptimize = onRetryReasoningOptimize,
                                onResumeReasoningOptimize = onResumeReasoningOptimize,
                                onDiscardReasoningResume = onDiscardReasoningResume,
                                onRetryReadReasoningCheckpoint = onRetryReadReasoningCheckpoint,
                                onRetryClearReasoningCheckpointFile = onRetryClearReasoningCheckpointFile,
                            )
                        }
                    })
                },
                navigationActions = buildList {
                    add(OrbisChatHeaderAction("menu") {
                        OrbisHeaderIconButton(onClick = onClickMenu, backgroundOpacity = headerOpacity) {
                            Icon(if (previewMode) HugeIcons.Cancel01 else HugeIcons.LeftToRightListBullet,
                                "切换对话目录")
                        }
                    })
                    if (!bigScreen && !embeddedInFloatingWindow) add(OrbisChatHeaderAction("drawer") {
                        OrbisHeaderIconButton(onClick = { scope.launch { drawerState.open() } },
                            backgroundOpacity = headerOpacity) {
                            Icon(HugeIcons.Menu03, "打开右侧会话栏")
                        }
                    })
                },
            )
        if (manualVisible && !embeddedInFloatingWindow) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OrbisManualEntry(Modifier.weight(1f))
            IconButton(onClick = { manualVisible = false }, modifier = Modifier.size(48.dp)) {
                Icon(HugeIcons.Cancel01, "关闭说明书提示", modifier = Modifier.size(16.dp))
            }
        }
        }
        }
    } else TopAppBar(
        colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
        navigationIcon = {
            if (!bigScreen) {
                IconButton(
                    onClick = {
                        scope.launch { drawerState.open() }
                    }
                ) {
                    Icon(HugeIcons.Menu03, "Messages")
                }
            }
        },
        title = {
            val editTitleWarning = stringResource(R.string.chat_page_edit_title_warning)
            Surface(
                onClick = {
                    if (conversation.messageNodes.isNotEmpty()) {
                        openTitleEditor()
                    } else {
                        toaster.show(editTitleWarning, type = ToastType.Warning)
                    }
                },
                color = Color.Transparent,
            ) {
                Column {
                    val assistant = settings.getCurrentAssistant()
                    val model = settings.getCurrentChatModel()
                    val provider = model?.findProvider(providers = settings.providers, checkOverwrite = false)
                    Text(
                        text = conversation.title.ifBlank { stringResource(R.string.chat_page_new_chat) },
                        maxLines = 1,
                        style = MaterialTheme.typography.bodyMedium,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (model != null && provider != null) {
                        Text(
                            text = "${assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) }} / ${model.displayName} (${provider.name})",
                            overflow = TextOverflow.Ellipsis,
                            maxLines = 1,
                            color = LocalContentColor.current.copy(0.65f),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 8.sp,
                            )
                        )
                    }
                }
            }
        },
        actions = {
            IconButton(
                onClick = {
                    onClickMenu()
                }
            ) {
                Icon(if (previewMode) HugeIcons.Cancel01 else HugeIcons.LeftToRightListBullet, "Chat Options")
            }

            IconButton(
                onClick = {
                    onNewChat()
                }
            ) {
                Icon(HugeIcons.MessageAdd01, "New Message")
            }
        },
    )
    titleDraft?.let { title ->
        AlertDialog(
            onDismissRequest = { if (!titleSaving) titleDraft = null },
            title = { Text(stringResource(R.string.chat_page_edit_title)) },
            text = {
                OutlinedTextField(
                    value = title,
                    onValueChange = { titleDraft = it; titleError = null },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    enabled = !titleSaving,
                    isError = titleError != null,
                    supportingText = { Text(titleError ?: "标题为 1–60 个可见字符") },
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !titleSaving,
                    onClick = {
                        val normalized = try {
                            me.rerere.rikkahub.data.model.normalizeConversationTitle(title)
                        } catch (_: IllegalArgumentException) {
                            titleError = "标题为 1–60 个可见字符"
                            return@TextButton
                        }
                        titleSaving = true
                        scope.launch {
                            try {
                                if (onUpdateTitle(normalized)) titleDraft = null
                                else titleError = "窗口尚未保存或不存在，未修改标题。"
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                titleError = "标题保存失败，输入已保留，请稍后再试。"
                            } finally {
                                titleSaving = false
                            }
                        }
                    }
                ) { Text(if (titleSaving) "保存中…" else stringResource(R.string.chat_page_save)) }
            },
            dismissButton = {
                TextButton(enabled = !titleSaving, onClick = { titleDraft = null }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }
}

private data class PendingReasoningOptimizeRequest(
    val title: String,
    val scope: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope,
    val allowIncludeAllToggle: Boolean,
    val specificMessageIds: List<Uuid> = emptyList(),
    val exitMultiSelectOnConfirm: Boolean = false,
)
