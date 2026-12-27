package me.rerere.rikkahub.ui.pages.orbis

import android.webkit.WebView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.lover.connect.ui.components.StarSwitch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.orbis.GomokuRules
import me.rerere.rikkahub.data.orbis.OrbisGameMatch
import me.rerere.rikkahub.data.orbis.OrbisGameRecord
import me.rerere.rikkahub.data.orbis.OrbisGameRepository
import me.rerere.rikkahub.data.orbis.OrbisGames
import me.rerere.rikkahub.data.orbis.OrbisMiniGames
import me.rerere.rikkahub.data.orbis.OrbisMiniGameRepository
import me.rerere.rikkahub.data.orbis.OrbisMiniGameSession
import me.rerere.rikkahub.data.orbis.OrbisInstalledGame
import me.rerere.rikkahub.data.orbis.OrbisGameModelOpponent
import me.rerere.rikkahub.data.orbis.NativeGomokuTrueSelfOutcome
import me.rerere.rikkahub.data.orbis.NativeGomokuTrueSelfStage
import me.rerere.rikkahub.data.orbis.ORBIS_NATIVE_GOMOKU_GAME_ID
import me.rerere.rikkahub.data.orbis.OrbisCoPlayTurnSubmission
import me.rerere.rikkahub.data.orbis.OrbisMiniGameAiTurnRequest
import me.rerere.rikkahub.data.orbis.OrbisMiniGameAiTurnResult
import me.rerere.rikkahub.data.orbis.OrbisMiniGameCoPlayBus
import me.rerere.rikkahub.data.orbis.OrbisMiniGameCoPlayMode
import me.rerere.rikkahub.data.orbis.OrbisMiniGameLiveCoPlaySession
import me.rerere.rikkahub.data.orbis.ORBIS_MINIGAME_DM_DEFAULT_MAX_CALLS
import me.rerere.rikkahub.data.orbis.OrbisMiniGameDmRequest
import me.rerere.rikkahub.data.orbis.OrbisMiniGameDmResolvedSource
import me.rerere.rikkahub.data.orbis.OrbisMiniGameDmResult
import me.rerere.rikkahub.data.orbis.OrbisMiniGameDmRunner
import me.rerere.rikkahub.data.orbis.OrbisMiniGameModelRunner
import me.rerere.rikkahub.data.orbis.buildNativeGomokuChatTurnMessagePart
import me.rerere.rikkahub.data.orbis.buildOrbisMiniGameBanterContextPart
import me.rerere.rikkahub.data.orbis.buildOrbisMiniGameChatTurnMessagePart
import me.rerere.rikkahub.data.orbis.buildOrbisMiniGameCustomEventScript
import me.rerere.rikkahub.data.orbis.formatNativeGomokuBoardSummary
import me.rerere.rikkahub.data.orbis.missingAuxiliaryModelSlugFor
import me.rerere.rikkahub.data.orbis.nativeGomokuCoPlaySessionId
import me.rerere.rikkahub.data.orbis.parseNativeGomokuCoPlayMove
import me.rerere.rikkahub.data.orbis.runNativeGomokuTrueSelfTurn
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.ai.provider.ProviderManager
import org.koin.compose.koinInject
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

/** One game-machine entry: native verified chess and separately sandboxed, game-reported HTML. */
@Composable
internal fun OrbisGameSheet(
    onDismiss: () -> Unit,
    useDialog: Boolean = true,
    floatingMode: Boolean = false,
    originConversationId: String? = null,
    initialGameId: String? = null,
    autoEnableCoPlay: Boolean = false,
    launchToken: Long = 0L,
) {
    OrbisInterfaceTheme {
        val context = LocalContext.current.applicationContext
        var repository by remember { mutableStateOf<OrbisGameRepository?>(null) }
        var miniRepository by remember { mutableStateOf<OrbisMiniGameRepository?>(null) }
        val settingsStore = koinInject<SettingsStore>()
        val providerManager = koinInject<ProviderManager>()
        val chatService = koinInject<ChatService>()
        val conversationRepo = koinInject<ConversationRepository>()
        val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
        val selectedAssistant = settings.assistants.find { it.id == settings.assistantId }
        val modelOpponent = remember(settingsStore, providerManager) { OrbisGameModelOpponent(settingsStore, providerManager) }
        val miniGameModelRunner = remember(settingsStore, providerManager) { OrbisMiniGameModelRunner(settingsStore, providerManager) }
        val miniGameDmRunner = remember(context, settingsStore) { OrbisMiniGameDmRunner(context, settingsStore) }
        var dmSettingsDialogOpen by remember { mutableStateOf(false) }
        var dmConfigRefreshTick by remember { mutableIntStateOf(0) }
        if (dmSettingsDialogOpen) {
            OrbisSoupDmSettingsDialog(
                onDismiss = {
                    dmSettingsDialogOpen = false
                    dmConfigRefreshTick++
                },
                forMiniGame = true,
            )
        }
        val missingAuxSlug = remember(settings, selectedAssistant?.id) {
            missingAuxiliaryModelSlugFor(settings, selectedAssistant?.id?.toString())
        }
        var fallbackConversationId by remember(selectedAssistant?.id) { mutableStateOf<String?>(null) }
        LaunchedEffect(originConversationId, selectedAssistant?.id) {
            if (!originConversationId.isNullOrBlank()) {
                fallbackConversationId = originConversationId
            } else {
                val aid = selectedAssistant?.id ?: return@LaunchedEffect
                fallbackConversationId = withContext(Dispatchers.IO) {
                    runCatching {
                        conversationRepo.getConversationsOfAssistantPage(aid, 0, 1).items.firstOrNull()?.id?.toString()
                    }.getOrNull()
                }
            }
        }
        val effectiveConversationId = originConversationId?.takeIf { it.isNotBlank() } ?: fallbackConversationId
        val boundConvUuid = remember(effectiveConversationId) {
            effectiveConversationId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
        }
        LaunchedEffect(boundConvUuid) {
            if (boundConvUuid != null) {
                runCatching { chatService.initializeDisplayedConversation(boundConvUuid) }
            }
        }
        val liveConversation = if (boundConvUuid != null) {
            chatService.getDisplayedConversationFlow(boundConvUuid).collectAsStateWithLifecycle().value
        } else null
        val liveGenJob = if (boundConvUuid != null) {
            chatService.getGenerationJobStateFlow(boundConvUuid).collectAsStateWithLifecycle(initialValue = null).value
        } else null
        val liveMessages = remember(liveConversation) { liveConversation?.currentMessages.orEmpty() }
        val liveChatGenerating = liveGenJob?.isActive == true
        val userName = settings.displaySetting.userNickname.ifBlank { "我" }
        val userAvatar = selectedAssistant?.effectiveUserAvatar(settings.displaySetting.userAvatar)
            ?: settings.displaySetting.userAvatar
        val assistantAvatar = selectedAssistant?.avatar ?: Avatar.Dummy
        var loadFailed by remember { mutableStateOf(false) }
        var retry by remember { mutableStateOf(0) }
        LaunchedEffect(context, retry) {
            loadFailed = false
            try {
                repository = withContext(Dispatchers.IO) { OrbisGames.open(context) }
                miniRepository = withContext(Dispatchers.IO) { OrbisMiniGames.open(context) }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { loadFailed = true }
        }
        val colors = OrbisTheme.colors
        val renderSheetContent: @Composable () -> Unit = {
          Surface(Modifier.fillMaxSize(), color = colors.panel) {
           Box(Modifier.fillMaxSize().then(if (!floatingMode) Modifier.windowInsetsPadding(WindowInsets.safeDrawing) else Modifier)) {
            val ready = repository
            val miniReady = miniRepository
            if (ready != null && miniReady != null) GameContent(ready, miniReady,
                selectedAssistant?.id?.toString(), selectedAssistant?.name?.ifBlank { "当前 AI" } ?: "未选择 AI",
                modelOpponent::chooseMove, onDismiss, enableBackHandler = !floatingMode,
                chooseHtmlAiTurn = miniGameModelRunner::chooseTurn,
                originConversationId = effectiveConversationId,
                initialGameId = initialGameId,
                autoEnableCoPlay = autoEnableCoPlay,
                launchToken = launchToken,
                missingAuxModelSlug = missingAuxSlug,
                submitChatCoPlayTurn = { convId, part ->
                    runCatching { Uuid.parse(convId) }.getOrNull()?.let { cid ->
                        chatService.submitAutomatedCoPlayTurnIfIdle(cid, listOf(part))
                    } ?: OrbisCoPlayTurnSubmission.Blocked("未绑定有效聊天窗口，未发送。")
                },
                peekChatCoPlayBlockReason = { convId ->
                    runCatching { Uuid.parse(convId) }.getOrNull()?.let { cid ->
                        chatService.peekAutomatedCoPlayBlockReason(cid)
                    }
                },
                isChatTurnBusy = { convId ->
                    runCatching { Uuid.parse(convId) }.getOrNull()?.let { cid ->
                        chatService.isConversationTurnBusy(cid)
                    } ?: false
                },
                awaitChatTurnIdle = { convId ->
                    runCatching { Uuid.parse(convId) }.getOrNull()?.let { cid ->
                        chatService.awaitConversationTurnIdle(cid)
                    }
                },
                ensureChatInitialized = { convId ->
                    runCatching { Uuid.parse(convId) }.getOrNull()?.let { cid ->
                        chatService.ensureConversationInitializedForCoPlay(cid)
                    }
                },
                assistantAvatar = assistantAvatar,
                userName = userName,
                userAvatar = userAvatar,
                liveMessages = liveMessages,
                liveChatGenerating = liveChatGenerating,
                faceToFaceEnabled = true,
                floatingMode = floatingMode,
                sendQuickChatBanter = { convId, text, gameTitle, boardBrief ->
                    runCatching { Uuid.parse(convId) }.getOrNull()?.let { cid ->
                        val parts = buildList<UIMessagePart> {
                            add(UIMessagePart.Text(text))
                            if (!boardBrief.isNullOrBlank()) {
                                add(buildOrbisMiniGameBanterContextPart(gameTitle, boardBrief))
                            }
                        }
                        chatService.sendMessage(cid, parts, answer = true)
                    } ?: false
                },
                runHtmlDmTurn = miniGameDmRunner::runDmTurn,
                resolveHtmlDmSource = miniGameDmRunner::resolveSource,
                dmConfigRefreshTick = dmConfigRefreshTick,
                onOpenDmSettings = { dmSettingsDialogOpen = true })
            else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                GameHeading("游戏机", "原生五子棋与 AI 写的小游戏", onDismiss)
                Text(if (loadFailed) "无法读取本地游戏记录。原文件保留，未重置、覆盖或生成示例战绩。" else "正在读取本地游戏记录…",
                    fontSize = 13.sp, lineHeight = 20.sp, color = colors.mutedInk)
                if (loadFailed) TextButton(onClick = { retry++ }) { Text("重试读取") }
            }
           }
          }
        }
        val sheetBody: @Composable () -> Unit = {
            val ownerId = selectedAssistant?.id?.toString()
            if (ownerId != null) {
                AssistantThemeProvider(owner = ownerId, conversationId = effectiveConversationId) {
                    renderSheetContent()
                }
            } else {
                renderSheetContent()
            }
        }
        // Keep one dialog and one GameContent composition while switching library/play views. A game
        // must not restart merely because its surrounding chrome becomes full-screen or is resized.
        if (useDialog) {
            Dialog(onDismissRequest = onDismiss,
                properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
                OrbisFullScreenDialogBars()
                Box(Modifier.fillMaxSize()) {
                    sheetBody()
                    OrbisGlobalDialogFloatingChatOverlay(ownerAssistantId = selectedAssistant?.id?.toString())
                }
            }
        } else {
            sheetBody()
        }
    }
}

private data class OpenHtmlGame(val session: OrbisMiniGameSession, val source: OrbisInstalledGame)
private data class PendingNativeGomokuTurn(
    val requestId: String,
    val ticket: OrbisGameMatch,
    val attempt: Int,
    val moveSignal: CompletableDeferred<Boolean> = CompletableDeferred(),
)

@Composable
internal fun GameContent(
    repository: OrbisGameRepository,
    miniRepository: OrbisMiniGameRepository,
    assistantId: String?,
    assistantName: String,
    chooseModelMove: suspend (OrbisGameMatch) -> Int,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    enableBackHandler: Boolean = true,
    chooseHtmlAiTurn: (suspend (assistantId: String, gameTitle: String, request: OrbisMiniGameAiTurnRequest) -> OrbisMiniGameAiTurnResult)? = null,
    originConversationId: String? = null,
    initialGameId: String? = null,
    autoEnableCoPlay: Boolean = false,
    launchToken: Long = 0L,
    missingAuxModelSlug: String? = null,
    submitChatCoPlayTurn: ((conversationId: String, part: UIMessagePart.Text) -> OrbisCoPlayTurnSubmission)? = null,
    peekChatCoPlayBlockReason: ((conversationId: String) -> String?)? = null,
    isChatTurnBusy: ((conversationId: String) -> Boolean)? = null,
    awaitChatTurnIdle: (suspend (conversationId: String) -> Unit)? = null,
    ensureChatInitialized: (suspend (conversationId: String) -> Unit)? = null,
    assistantAvatar: Avatar = Avatar.Dummy,
    userName: String = "我",
    userAvatar: Avatar = Avatar.Dummy,
    liveMessages: List<UIMessage> = emptyList(),
    liveChatGenerating: Boolean = false,
    faceToFaceEnabled: Boolean = false,
    floatingMode: Boolean = false,
    sendQuickChatBanter: ((conversationId: String, text: String, gameTitle: String, boardBrief: String?) -> Boolean)? = null,
    runHtmlDmTurn: (suspend (gameTitle: String, request: OrbisMiniGameDmRequest, expectedSourceId: String?, expectedConfigFingerprint: String?, beforeDispatch: (() -> Unit)?) -> OrbisMiniGameDmResult)? = null,
    resolveHtmlDmSource: (suspend () -> OrbisMiniGameDmResolvedSource?)? = null,
    dmConfigRefreshTick: Int = 0,
    onOpenDmSettings: (() -> Unit)? = null,
) {
    val state by repository.state.collectAsStateWithLifecycle()
    val miniState by miniRepository.state.collectAsStateWithLifecycle()
    val nativeWriteBlocked by repository.writeBlocked.collectAsStateWithLifecycle()
    val miniWriteBlocked by miniRepository.writeBlocked.collectAsStateWithLifecycle()
    val writeBlocked = nativeWriteBlocked || miniWriteBlocked
    var viewedId by rememberSaveable { mutableStateOf<String?>(null) }
    var htmlGame by remember { mutableStateOf<OpenHtmlGame?>(null) }
    var htmlCrashed by remember { mutableStateOf(false) }
    var htmlRestartChoice by remember { mutableStateOf<OrbisMiniGameSession?>(null) }
    var pendingDeleteGame by remember { mutableStateOf<OrbisInstalledGame?>(null) }
    var repairGuideCopied by remember { mutableStateOf(false) }
    var htmlRecordsExpanded by rememberSaveable { mutableStateOf(false) }
    var nativeRecordsExpanded by rememberSaveable { mutableStateOf(false) }
    var htmlRecordsPage by rememberSaveable { mutableStateOf(0) }
    var nativeRecordsPage by rememberSaveable { mutableStateOf(0) }
    var useModel by rememberSaveable { mutableStateOf(false) }
    var nativeTrueSelf by rememberSaveable { mutableStateOf(false) }
    val canUseNativeTrueSelf = !originConversationId.isNullOrBlank() && submitChatCoPlayTurn != null
    var callLimit by rememberSaveable { mutableStateOf(40) }
    var busy by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    var modelBusy by remember { mutableStateOf(false) }
    var modelError by remember { mutableStateOf<String?>(null) }
    var nativeTrueSelfStage by remember { mutableStateOf<NativeGomokuTrueSelfStage?>(null) }
    var modelJob by remember { mutableStateOf<Job?>(null) }
    var modelAttempt by remember { mutableStateOf(0) }
    val pendingNativeTurnRef = remember { AtomicReference<PendingNativeGomokuTurn?>(null) }
    var pendingNativeTurn by remember { mutableStateOf<PendingNativeGomokuTurn?>(null) }
    var detailsExpanded by rememberSaveable { mutableStateOf(false) }
    var tabletopMat by rememberSaveable { mutableStateOf(OrbisGameTabletopMat.FOLLOW_THEME) }
    var latestAiComment by remember { mutableStateOf<String?>(null) }
    var latestAiCommentAtMs by remember { mutableStateOf(0L) }
    var latestHumanQuickLine by remember { mutableStateOf<String?>(null) }
    var showRecentChatDialog by remember { mutableStateOf(false) }
    var quickChatBusy by remember { mutableStateOf(false) }
    val tabletopPalette = rememberTabletopPalette(tabletopMat)
    val gameListState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val colors = OrbisTheme.colors
    val clipboard = LocalClipboardManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    fun stopModel() {
        modelAttempt++
        pendingNativeTurnRef.getAndSet(null)?.moveSignal?.complete(false)
        pendingNativeTurn = null
        nativeTrueSelfStage = null
        modelJob?.cancel()
        modelJob = null
        modelBusy = false
    }
    fun requestModel(matchId: String) {
        if (modelBusy || busy || writeBlocked || viewedId != matchId ||
            !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val expectedSnapshot = repository.state.value.active?.takeIf { it.id == matchId } ?: return
        val expectedMoves = expectedSnapshot.moves
        modelBusy = true
        modelError = null
        nativeTrueSelfStage = null
        val attempt = ++modelAttempt
        val useTrueSelfNow = nativeTrueSelf && canUseNativeTrueSelf && !originConversationId.isNullOrBlank() && submitChatCoPlayTurn != null
        val boundConvId = originConversationId
        modelJob = scope.launch {
            try {
                if (useTrueSelfNow && boundConvId != null && submitChatCoPlayTurn != null) {
                    val outcome = runNativeGomokuTrueSelfTurn(
                        conversationId = boundConvId,
                        matchId = matchId,
                        expectedMoves = expectedMoves,
                        assistantName = assistantName,
                        isStillEligible = {
                            attempt == modelAttempt &&
                                viewedId == matchId &&
                                nativeTrueSelf &&
                                canUseNativeTrueSelf &&
                                !writeBlocked &&
                                originConversationId == boundConvId &&
                                lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                        },
                        readActiveMatch = { repository.state.value.active },
                        isChatTurnBusy = { isChatTurnBusy?.invoke(boundConvId) == true },
                        awaitChatTurnIdle = { awaitChatTurnIdle?.invoke(boundConvId) },
                        ensureChatInitialized = { ensureChatInitialized?.invoke(boundConvId) },
                        peekBlockReason = { peekChatCoPlayBlockReason?.invoke(boundConvId) },
                        reserveTurn = { id -> withContext(Dispatchers.IO) { repository.reserveModelTurn(id) } },
                        onPendingCreated = { reqId, ticket ->
                            val pending = PendingNativeGomokuTurn(reqId, ticket, attempt)
                            pendingNativeTurnRef.set(pending)
                            pendingNativeTurn = pending
                            pending.moveSignal
                        },
                        onPendingCleared = { reqId ->
                            pendingNativeTurnRef.get()?.takeIf { it.requestId == reqId }?.let {
                                if (pendingNativeTurnRef.compareAndSet(it, null)) {
                                    pendingNativeTurn = null
                                }
                            }
                        },
                        submitTurn = submitChatCoPlayTurn,
                        onStageChanged = { stage ->
                            if (attempt == modelAttempt) nativeTrueSelfStage = stage
                        },
                    )
                    if (attempt == modelAttempt && outcome is NativeGomokuTrueSelfOutcome.Failed) {
                        modelError = outcome.message
                    }
                } else {
                    val ticket = withContext(Dispatchers.IO) { repository.reserveModelTurn(matchId) }
                    val cell = chooseModelMove(ticket)
                    ensureActive()
                    withContext(Dispatchers.IO) {
                        ensureActive()
                        repository.applyModelMove(matchId, ticket.moves, ticket.modelCalls, cell)
                    }
                }
            } catch (_: TimeoutCancellationException) {
                if (attempt == modelAttempt) modelError = "模型等待已超时，本次已计入次数，没有替它落棋。"
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { if (attempt == modelAttempt) modelError = gameModelErrorLabel(error.message, missingAuxModelSlug, canUseChatLive = canUseNativeTrueSelf) }
            finally {
                pendingNativeTurnRef.get()?.takeIf { it.attempt == attempt }?.let {
                    if (pendingNativeTurnRef.compareAndSet(it, null)) {
                        it.moveSignal.complete(false)
                        pendingNativeTurn = null
                    }
                }
                if (attempt == modelAttempt) {
                    nativeTrueSelfStage = null
                    modelBusy = false
                    modelJob = null
                }
            }
        }
    }
    fun leaveBoard() {
        stopModel(); viewedId = null; htmlGame = null; htmlRestartChoice = null; modelError = null; detailsExpanded = false
        scope.launch { gameListState.scrollToItem(0) }
    }
    fun perform(action: () -> Unit, onSuccess: () -> Unit = {}) {
        if (busy) return
        busy = true
        saveFailed = false
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                busy = false
                onSuccess()
            }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { saveFailed = true }
            finally { busy = false }
        }
    }
    fun startNative() {
        stopModel()
        perform({ repository.start(
            opponent = if (useModel) GomokuRules.MODEL_OPPONENT else GomokuRules.BOT_VERSION,
            opponentLabel = if (useModel) assistantName.take(200) else "本地规则程序",
            opponentAssistantId = if (useModel) assistantId else null,
            modelCallLimit = callLimit,
        ) }, { viewedId = repository.state.value.active?.id; modelError = null; detailsExpanded = false })
    }
    fun startHtml(gameId: String, sessionId: String? = null) {
        if (busy) return
        busy = true
        saveFailed = false
        scope.launch {
            try {
                // Same monitor as the repository mutations: source and session revision are atomic.
                val opened = withContext(Dispatchers.IO) { synchronized(miniRepository) {
                    val before = miniRepository.readSnapshot()
                    val pending = if (sessionId == null) before.sessions.lastOrNull { it.gameId == gameId && it.finishedAt == null }
                        else before.sessions.single { it.id == sessionId && it.gameId == gameId && it.finishedAt == null }
                    val currentSource = before.games.single { it.id == gameId }
                    if (pending != null && (pending.checkpoint == null || pending.gameSha256 != currentSource.sha256))
                        return@synchronized pending to null
                    val session = miniRepository.openSession(gameId, sessionId)
                    val source = miniRepository.readSnapshot().games.single {
                        it.id == session.gameId && it.sha256 == session.gameSha256
                    }
                    null to OpenHtmlGame(session, source)
                } }
                htmlCrashed = false
                detailsExpanded = false
                htmlRestartChoice = opened.first
                repairGuideCopied = false
                htmlGame = opened.second
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { saveFailed = true }
            finally { busy = false }
        }
    }
    // Auto-open built-in 9x9 Gomoku or a specific HTML mini-game when launched from an in-chat Action Card.
    var handledLaunchKey by remember { mutableStateOf<String?>(null) }
    var nativeAutoEnabledKey by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(initialGameId, launchToken, miniState.games, state.active, assistantId, canUseNativeTrueSelf) {
        val targetId = initialGameId?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        val key = "$targetId:$launchToken"
        if (handledLaunchKey == key) return@LaunchedEffect
        if (targetId == ORBIS_NATIVE_GOMOKU_GAME_ID) {
            handledLaunchKey = key
            htmlGame = null
            htmlRestartChoice = null
            modelError = null
            detailsExpanded = false
            val wantModel = assistantId != null
            useModel = wantModel
            if (autoEnableCoPlay && canUseNativeTrueSelf) {
                nativeAutoEnabledKey = key
                nativeTrueSelf = true
            }
            val existing = state.active
            if (existing != null) {
                viewedId = existing.id
            } else if (!writeBlocked) {
                stopModel()
                perform({
                    repository.start(
                        opponent = if (wantModel) GomokuRules.MODEL_OPPONENT else GomokuRules.BOT_VERSION,
                        opponentLabel = if (wantModel) assistantName.take(200) else "本地规则程序",
                        opponentAssistantId = if (wantModel) assistantId else null,
                        modelCallLimit = callLimit,
                    )
                }, {
                    viewedId = repository.state.value.active?.id
                    modelError = null
                    detailsExpanded = false
                })
            }
        } else if (miniState.games.any { it.id == targetId }) {
            handledLaunchKey = key
            if (htmlGame?.source?.id != targetId) {
                startHtml(targetId)
            }
        }
    }
    LaunchedEffect(initialGameId, autoEnableCoPlay, launchToken, canUseNativeTrueSelf) {
        val targetId = initialGameId?.takeIf { it == ORBIS_NATIVE_GOMOKU_GAME_ID } ?: return@LaunchedEffect
        val key = "$targetId:$launchToken"
        if (autoEnableCoPlay && canUseNativeTrueSelf && nativeAutoEnabledKey != key) {
            nativeAutoEnabledKey = key
            nativeTrueSelf = true
        }
    }
    // If a game is removed (e.g. by the human or by an approved AI delete), clear stale overlays safely.
    LaunchedEffect(miniState.games) {
        val ids = miniState.games.mapTo(mutableSetOf()) { it.id }
        if (htmlGame?.source?.id?.let { it !in ids } == true) {
            htmlGame = null
            htmlCrashed = false
        }
        if (htmlRestartChoice?.gameId?.let { it !in ids } == true) {
            htmlRestartChoice = null
        }
        if (pendingDeleteGame?.id?.let { it !in ids } == true) {
            pendingDeleteGame = null
        }
    }
    pendingDeleteGame?.let { target ->
        val relatedSessions = miniState.sessions.filter { it.gameId == target.id }
        val unfinishedCount = relatedSessions.count { it.finishedAt == null }
        AlertDialog(
            onDismissRequest = { if (!busy) pendingDeleteGame = null },
            title = { Text("删除小游戏「${target.title}」？") },
            text = {
                val detail = buildString {
                    append("作者：${target.authorName}。")
                    if (relatedSessions.isEmpty()) {
                        append("将删除该作品源码，不影响内置五子棋与其他小游戏。")
                    } else {
                        append("将同时删除该作品源码与 ${relatedSessions.size} 条关联游戏记录")
                        if (unfinishedCount > 0) append("（含 $unfinishedCount 局未完成进度）")
                        append("，删除后无法恢复；不影响内置五子棋与其他小游戏。")
                    }
                }
                Text(detail, fontSize = 13.sp, lineHeight = 20.sp)
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && !writeBlocked,
                    modifier = Modifier.testTag("html-delete-confirm-${target.id}"),
                    onClick = {
                        perform({ miniRepository.delete(target.id) }) {
                            if (htmlGame?.source?.id == target.id) leaveBoard()
                            if (htmlRestartChoice?.gameId == target.id) htmlRestartChoice = null
                            pendingDeleteGame = null
                        }
                    },
                ) { Text("确认删除", color = Color(0xFFC62828)) }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { pendingDeleteGame = null }) { Text("取消") }
            },
        )
    }
    htmlRestartChoice?.let { previous ->
        AlertDialog(onDismissRequest = { htmlRestartChoice = null }, title = { Text("旧局尚不能恢复") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (previous.checkpoint == null)
                    "这份游戏只留下了未结束记录，没有保存盘面，因此无法恢复上次进度。返回后，这局仍会列在游戏库顶部的「待继续」。请让写游戏的 AI 补上保存和恢复能力，之后的新局才能续玩。"
                    else "游戏已经更新，旧存档不能直接用于新版。返回后仍可在游戏库顶部的「待继续」找到这局；请让写游戏的 AI 检查版本兼容，或明确结束旧局再开始。")
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString("请检查你写的小游戏「${previous.gameTitle}」（game_id=${previous.gameId}）的续局功能。" +
                        "先查询 orbis_games_library，使用该 game_id、include_html=true、include_template=true 读取实际源码和进度接口说明。" +
                        "每次打开先读取 OrbisGame.loadState()；只有 state=null 才初始化新局，初始化及每次有效操作后调用 saveState 并检查 ok/revision。" +
                        "保存完整可恢复状态，失败时显示提示并暂停推进；更新前使用当前 sha256，保留原玩法与外观。" +
                        "这局${if (previous.checkpoint == null) "从未保存盘面，不能宣称找回旧进度" else "存档与当前源码版本不一致，请先检查兼容性"}。"))
                    repairGuideCopied = true
                }) { Text(if (repairGuideCopied) "已复制，回聊天粘贴给 AI" else "复制给 AI 的修复说明") }
            } },
            confirmButton = { TextButton(onClick = {
                perform({ miniRepository.abandon(previous.id) }, { htmlRestartChoice = null; scope.launch { kotlinx.coroutines.yield(); startHtml(previous.gameId) } })
            }, enabled = !busy) { Text("结束旧局并重开") } },
            dismissButton = { TextButton(onClick = {
                // Keep the user beside the persistent entry, not outside the entire game machine.
                leaveBoard()
            }, modifier = Modifier.heightIn(min = 48.dp)) { Text("保留记录，回游戏库") } })
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) stopModel() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer); stopModel() }
    }
    val active = state.active?.takeIf { it.id == viewedId }
    val finished = state.records.find { it.match.id == viewedId }
    val match = active ?: finished?.match
    DisposableEffect(
        active?.id,
        active?.opponent,
        active?.moves?.size,
        active?.modelCalls,
        nativeTrueSelf,
        canUseNativeTrueSelf,
        assistantId,
        originConversationId,
        pendingNativeTurn,
    ) {
        val liveActive = active
        val regId = liveActive?.let { nativeGomokuCoPlaySessionId(it.id) }
        if (liveActive != null &&
            regId != null &&
            liveActive.opponent == GomokuRules.MODEL_OPPONENT &&
            nativeTrueSelf &&
            canUseNativeTrueSelf &&
            assistantId != null
        ) {
            OrbisMiniGameCoPlayBus.register(
                OrbisMiniGameLiveCoPlaySession(
                    sessionId = regId,
                    gameId = ORBIS_NATIVE_GOMOKU_GAME_ID,
                    gameTitle = "九路五子棋",
                    assistantId = assistantId,
                    coPlayEnabled = true,
                    callsUsed = liveActive.modelCalls,
                    maxCalls = liveActive.modelCallLimit,
                    busy = modelBusy,
                    coPlayMode = OrbisMiniGameCoPlayMode.CHAT_LIVE,
                    conversationId = originConversationId,
                    pendingTurnRequestId = pendingNativeTurn?.requestId,
                    pendingStateSummary = pendingNativeTurn?.let { formatNativeGomokuBoardSummary(it.ticket.moves, userName, assistantName) },
                    pendingLegalActions = emptyList(),
                    pendingPrompt = if (pendingNativeTurn != null) "请选空位坐标（如 r4c4 或 0..80）执白落子" else null,
                    resolvePendingTurn = { action, comment, revision ->
                        val cur = pendingNativeTurnRef.get() ?: return@OrbisMiniGameLiveCoPlaySession false
                        if (cur.ticket.id != liveActive.id || cur.ticket.moves.size.toLong() != revision) {
                            return@OrbisMiniGameLiveCoPlaySession false
                        }
                        val cell = parseNativeGomokuCoPlayMove(action, cur.ticket.moves)
                            ?: throw IllegalArgumentException("coplay_illegal_move")
                        if (!pendingNativeTurnRef.compareAndSet(cur, null)) {
                            return@OrbisMiniGameLiveCoPlaySession false
                        }
                        try {
                            withContext(Dispatchers.IO) {
                                repository.applyModelMove(cur.ticket.id, cur.ticket.moves, cur.ticket.modelCalls, cell)
                            }
                            cur.moveSignal.complete(true)
                            scope.launch {
                                pendingNativeTurn = null
                                nativeTrueSelfStage = null
                                modelBusy = false
                                modelError = null
                                if (comment.isNotBlank()) {
                                    latestAiComment = comment
                                    latestAiCommentAtMs = System.currentTimeMillis()
                                }
                            }
                            true
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            pendingNativeTurnRef.compareAndSet(null, cur)
                            throw error
                        }
                    },
                    dispatchChatAction = { action, comment, revision ->
                        val curActive = repository.state.value.active?.takeIf {
                            it.id == liveActive.id && it.opponent == GomokuRules.MODEL_OPPONENT
                        } ?: return@OrbisMiniGameLiveCoPlaySession false
                        if (curActive.moves.size.toLong() != revision) {
                            return@OrbisMiniGameLiveCoPlaySession false
                        }
                        val cell = parseNativeGomokuCoPlayMove(action, curActive.moves)
                            ?: throw IllegalArgumentException("coplay_illegal_move")
                        val applied = runCatching {
                            val ticket = if (curActive.modelCalls > 0) {
                                curActive
                            } else {
                                repository.reserveModelTurn(curActive.id)
                            }
                            repository.applyModelMove(ticket.id, ticket.moves, ticket.modelCalls, cell)
                        }.isSuccess
                        if (applied) {
                            pendingNativeTurnRef.getAndSet(null)?.moveSignal?.complete(true)
                            scope.launch {
                                pendingNativeTurn = null
                                nativeTrueSelfStage = null
                                modelBusy = false
                                modelError = null
                                if (comment.isNotBlank()) {
                                    latestAiComment = comment
                                    latestAiCommentAtMs = System.currentTimeMillis()
                                }
                            }
                        }
                        applied
                    },
                    currentRevision = {
                        repository.state.value.active?.takeIf { it.id == liveActive.id }?.moves?.size?.toLong()
                    },
                    boardSnapshot = {
                        repository.state.value.active?.takeIf { it.id == liveActive.id }?.let {
                            formatNativeGomokuBoardSummary(it.moves, userName, assistantName)
                        }
                    },
                ),
            )
        } else if (regId != null) {
            OrbisMiniGameCoPlayBus.unregister(regId)
        }
        onDispose {
            if (regId != null) OrbisMiniGameCoPlayBus.unregister(regId)
        }
    }
    val nativeHistory = gameRecordPage(state.records, nativeRecordsPage)
    val htmlHistory = gameRecordPage(miniState.sessions, htmlRecordsPage)
    val opened = htmlGame
    val htmlSession = opened?.let { shown -> miniState.sessions.find { it.id == shown.session.id } ?: shown.session }
    LaunchedEffect(viewedId, detailsExpanded) {
        if (opened == null) gameListState.scrollToItem(0)
    }
    BackHandler(enabled = enableBackHandler && (viewedId != null || opened != null)) { leaveBoard() }
    BoxWithConstraints(modifier.fillMaxSize().testTag("orbis-game-content")) {
     // Notices remain readable by scrolling without taking the entire play viewport on short
     // windows. With no notice this wrapper consumes no height and normal boards stay unchanged.
     val noticeMaxHeight = minOf(maxHeight * .2f, 144.dp).coerceAtLeast(1.dp)
     val compactStage = floatingMode || maxHeight < 560.dp
     val useStageForHtml = faceToFaceEnabled && opened != null && htmlSession != null
     val useStageForNative = faceToFaceEnabled && opened == null && match != null
     Column(Modifier.fillMaxSize()) {
        if (!useStageForHtml && !useStageForNative) {
            GameHeading(opened?.source?.title ?: if (match != null) "九路五子棋" else "游戏机",
                when {
                    opened != null -> "${opened.source.authorName} 写的游戏 · 独立本地沙箱"
                    match != null -> "你执黑先手 · ${match.opponentLabel}"
                    else -> "原生五子棋与 AI 写的小游戏，收藏在这里。"
                }, { stopModel(); onDismiss() },
                onDetails = if (match != null || opened != null) ({ detailsExpanded = !detailsExpanded }) else null,
                detailsExpanded = detailsExpanded)
        }
        if (writeBlocked || saveFailed) {
          Column(Modifier.fillMaxWidth().heightIn(max = noticeMaxHeight)
              .verticalScroll(rememberScrollState()).testTag("orbis-game-storage-notice")) {
            Text(if (writeBlocked) "上次保存结果尚不确定，已暂停落子和记账，避免旧状态覆盖新记录。请先重新读取并核验本地记录；核验失败时不会解锁或清空。"
                else "操作未完成，未显示为成功。请确认当前棋局状态后再试。",
                Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 12.sp,
                lineHeight = 18.sp, color = colors.onSand)
            TextButton(onClick = { perform({ repository.reloadFromStorage(); miniRepository.reloadFromStorage() }) },
                enabled = !busy, modifier = Modifier.padding(horizontal = 8.dp).heightIn(min = 48.dp)) {
                Text("重新读取并核验记录")
            }
          }
        }
        if (opened != null && htmlSession != null) {
          val sessionId = opened.session.id
          val htmlWebViewHolder = remember(sessionId) { arrayOfNulls<WebView>(1) }
          val canUseChatLive = !originConversationId.isNullOrBlank() && submitChatCoPlayTurn != null
          var coPlayMode by remember(sessionId, canUseChatLive) {
              mutableStateOf(if (canUseChatLive) OrbisMiniGameCoPlayMode.CHAT_LIVE else OrbisMiniGameCoPlayMode.STANDALONE)
          }
          val coPlayModeRef = remember(sessionId) { AtomicReference(coPlayMode) }
          coPlayModeRef.set(coPlayMode)
          var coPlaySnap by remember(sessionId) {
              mutableStateOf(OrbisMiniGameCoPlaySnapshot(enabled = false, busy = false, callsUsed = 0, maxCalls = 30))
          }
          var coPlayNote by remember(sessionId) { mutableStateOf<String?>(null) }
          var coPlayJob by remember(sessionId) { mutableStateOf<Job?>(null) }
          val pendingTurnRef = remember(sessionId) { AtomicReference<OrbisMiniGameAiTurnRequest?>(null) }
          var pendingChatTurn by remember(sessionId) { mutableStateOf<OrbisMiniGameAiTurnRequest?>(null) }
          var latestDmSource by remember(sessionId) { mutableStateOf<OrbisMiniGameDmResolvedSource?>(null) }
          val confirmedDmSourceRef = remember(sessionId) { AtomicReference<OrbisMiniGameDmResolvedSource?>(null) }
          val dmRefreshGuard = remember(sessionId) { OrbisMiniGameDmRefreshGuard() }
          var dmSnap by remember(sessionId) {
              mutableStateOf(
                  OrbisMiniGameDmSnapshot(
                      enabled = false,
                      configured = false,
                      busy = false,
                      callsUsed = htmlSession.dmCallsUsed,
                      maxCalls = ORBIS_MINIGAME_DM_DEFAULT_MAX_CALLS,
                  )
              )
          }
          var dmJob by remember(sessionId) { mutableStateOf<Job?>(null) }
          var showDmEnableConfirmDialog by remember(sessionId) { mutableStateOf(false) }
          val dmGate = remember(sessionId, runHtmlDmTurn) {
              if (runHtmlDmTurn != null) {
                  var gateRef: OrbisMiniGameDmGate? = null
                  OrbisMiniGameDmGate(
                      initialCallsUsed = htmlSession.dmCallsUsed,
                      reservePersistentCall = {
                          miniRepository.reserveDmCall(sessionId, ORBIS_MINIGAME_DM_DEFAULT_MAX_CALLS)
                      },
                      deferCallAccountingToDispatch = true,
                      onRequestDm = { req ->
                          if (gateRef?.isRequestActive(req.requestId, req.turnToken) != true) return@OrbisMiniGameDmGate
                          val confirmed = confirmedDmSourceRef.get()
                          if (confirmed == null) {
                              if (gateRef?.pauseAndFailTurn(req.requestId, "dm_source_changed", req.turnToken) == true) {
                                  coPlayNote = "独立 DM 主持线路未确认或已变更，已暂停，请重新确认后再开启。"
                              }
                              return@OrbisMiniGameDmGate
                          }
                          dmJob?.cancel()
                          coPlayNote = "独立 DM 正在推演本回合…"
                          var launchedJob: Job? = null
                          launchedJob = scope.launch(start = CoroutineStart.LAZY) {
                              try {
                                  if (gateRef?.isRequestActive(req.requestId, req.turnToken) != true) return@launch
                                  val reply = runHtmlDmTurn(
                                      opened.source.title,
                                      req,
                                      confirmed.sourceId,
                                      confirmed.configFingerprint,
                                      {
                                          // Persist call count ONLY after source & turn generation are verified, right before upstream call.
                                          gateRef?.commitPersistentCall(req.requestId, req.turnToken)
                                              ?: error("dm_cancelled")
                                      },
                                  )
                                  ensureActive()
                                  if (gateRef?.isRequestActive(req.requestId, req.turnToken) != true) return@launch
                                  if (gateRef?.completeTurn(reply, req.turnToken) == true) {
                                      coPlayNote = "独立 DM 已回应"
                                  }
                              } catch (_: TimeoutCancellationException) {
                                  if (gateRef?.failTurn(req.requestId, "dm_timeout", req.turnToken) == true) {
                                      coPlayNote = "独立 DM 响应超时，本次已计次。"
                                  }
                              } catch (error: CancellationException) {
                                  throw error
                              } catch (error: Exception) {
                                  val code = error.message?.takeIf { it.matches(Regex("[a-z0-9_]{1,64}")) } ?: "dm_request_failed"
                                  if (code == "dm_source_changed" || code == "dm_not_configured") {
                                      // Pause immediately BEFORE suspending to refresh source metadata!
                                      if (gateRef?.pauseAndFailTurn(req.requestId, code, req.turnToken) == true) {
                                          confirmedDmSourceRef.compareAndSet(confirmed, null)
                                          coPlayNote = if (code == "dm_source_changed") {
                                              "独立 DM 主持线路已变更，已暂停本局独立 DM（未扣次数），请重新确认新线路后再开启。"
                                          } else {
                                              "尚未配置独立 DM 或所选主持模型已失效，请点「独立 DM」重新核对设置。"
                                          }
                                          dmRefreshGuard.runLatest(
                                              resolve = { resolveHtmlDmSource?.invoke() },
                                              onApply = { refreshed ->
                                                  latestDmSource = refreshed
                                                  gateRef?.setConfigured(refreshed != null)
                                              },
                                          )
                                      }
                                  } else if (code == "dm_cancelled") {
                                      // Already cancelled/closed before dispatch; do not overwrite newer UI note.
                                  } else if (gateRef?.failTurn(req.requestId, code, req.turnToken) == true) {
                                      coPlayNote = when (code) {
                                          "dm_budget_exhausted" -> "本局独立 DM 次数已用完。"
                                          "dm_invalid_json_reply" -> "独立 DM 返回格式不符，可重试本回合。"
                                          else -> "独立 DM 调用失败，请检查独立 DM 主持线路与网络。"
                                      }
                                  }
                              } finally {
                                  if (dmJob === launchedJob) {
                                      dmJob = null
                                  }
                              }
                          }
                          dmJob = launchedJob
                          launchedJob.start()
                      },
                      onDeliverEvent = { eventName, detailJson ->
                          val script = buildOrbisMiniGameCustomEventScript(eventName, detailJson)
                          val webView = htmlWebViewHolder[0]
                          webView?.post { webView.evaluateJavascript(script, null) }
                      },
                      onStateChange = { nextSnap ->
                          scope.launch { dmSnap = nextSnap }
                      },
                  ).also { gateRef = it }
              } else null
          }
          LaunchedEffect(sessionId, dmGate, dmConfigRefreshTick) {
              if (dmGate != null && resolveHtmlDmSource != null) {
                  dmRefreshGuard.runLatest(
                      resolve = { resolveHtmlDmSource.invoke() },
                      onApply = { live ->
                          latestDmSource = live
                          val confirmed = confirmedDmSourceRef.get()
                          if (confirmed != null && (live == null || live.sourceId != confirmed.sourceId || live.configFingerprint != confirmed.configFingerprint)) {
                              confirmedDmSourceRef.set(null)
                              dmJob?.cancel()
                              dmJob = null
                              dmGate.setEnabled(false)
                              coPlayNote = "独立 DM 主持线路已变更，已暂停本局独立 DM，请重新确认后再开启。"
                          }
                          dmGate.setConfigured(live != null)
                      },
                  )
              }
          }
          val coPlayGate = remember(sessionId, assistantId, chooseHtmlAiTurn, canUseChatLive, originConversationId) {
              if (assistantId != null && (canUseChatLive || chooseHtmlAiTurn != null)) {
                  var gateRef: OrbisMiniGameCoPlayGate? = null
                  OrbisMiniGameCoPlayGate(
                      onRequestTurn = { req ->
                          coPlayJob?.cancel()
                          val activeMode = coPlayModeRef.get()
                          if (activeMode == OrbisMiniGameCoPlayMode.CHAT_LIVE && canUseChatLive && originConversationId != null && submitChatCoPlayTurn != null) {
                              pendingTurnRef.set(req)
                              pendingChatTurn = req
                              coPlayNote = "已通知当前聊天窗口的 $assistantName，等待 TA 落子…"
                              coPlayJob = scope.launch {
                                  try {
                                      ensureChatInitialized?.invoke(originConversationId)
                                      var dispatchedJob: Job? = null
                                      while (dispatchedJob == null) {
                                          if (isChatTurnBusy?.invoke(originConversationId) == true) {
                                              coPlayNote = "等 $assistantName 说完上一步就自动发棋盘…"
                                              awaitChatTurnIdle?.invoke(originConversationId)
                                          }
                                          if (pendingTurnRef.get() !== req) return@launch
                                          val rev = withContext(Dispatchers.IO) {
                                              miniRepository.checkpoint(sessionId).checkpointRevision
                                          }
                                          if (pendingTurnRef.get() !== req) return@launch
                                          val part = buildOrbisMiniGameChatTurnMessagePart(
                                              gameTitle = opened.source.title,
                                              sessionId = sessionId,
                                              checkpointRevision = rev,
                                              request = req,
                                          )
                                          when (val submission = submitChatCoPlayTurn(originConversationId, part)) {
                                              OrbisCoPlayTurnSubmission.BusyRetryLater -> {
                                                  coPlayNote = "等 $assistantName 说完上一步就自动发棋盘…"
                                                  awaitChatTurnIdle?.invoke(originConversationId)
                                              }
                                              is OrbisCoPlayTurnSubmission.Blocked -> {
                                                  if (pendingTurnRef.compareAndSet(req, null)) {
                                                      pendingChatTurn = null
                                                  }
                                                  gateRef?.failTurn(req.requestId, "coplay_chat_blocked")
                                                  coPlayNote = submission.reason
                                                  return@launch
                                              }
                                              is OrbisCoPlayTurnSubmission.Dispatched -> {
                                                  dispatchedJob = submission.turnJob
                                                  coPlayNote = "已通知当前聊天窗口的 $assistantName，等待 TA 落子…"
                                              }
                                          }
                                      }
                                      val finishedWithinLimit = kotlinx.coroutines.withTimeoutOrNull(180_000L) {
                                          dispatchedJob.join()
                                          true
                                      }
                                      if (pendingTurnRef.compareAndSet(req, null)) {
                                          pendingChatTurn = null
                                          if (finishedWithinLimit == true) {
                                              gateRef?.failTurn(req.requestId, "coplay_turn_no_move")
                                              coPlayNote = "$assistantName 本轮已结束但尚未出招，可再试一步。"
                                          } else {
                                              gateRef?.failTurn(req.requestId, "coplay_timeout")
                                              coPlayNote = "等待 $assistantName 回复超时，可切回聊天看看或再试。"
                                          }
                                      }
                                  } catch (error: CancellationException) {
                                      throw error
                                  } catch (_: Exception) {
                                      if (pendingTurnRef.compareAndSet(req, null)) {
                                          pendingChatTurn = null
                                      }
                                      gateRef?.failTurn(req.requestId, "coplay_turn_failed")
                                      coPlayNote = "通知 $assistantName 出招失败，请重试。"
                                  } finally {
                                      coPlayJob = null
                                  }
                              }
                          } else if (chooseHtmlAiTurn != null) {
                              pendingTurnRef.set(null)
                              pendingChatTurn = null
                              coPlayNote = "$assistantName 正在思考下一步…"
                              coPlayJob = scope.launch {
                                  try {
                                      val reply = chooseHtmlAiTurn(assistantId, opened.source.title, req)
                                      ensureActive()
                                      if (gateRef?.completeTurn(reply) == true) {
                                          if (reply.comment.isNotBlank()) {
                                              latestAiComment = reply.comment
                                              latestAiCommentAtMs = System.currentTimeMillis()
                                          }
                                          coPlayNote = if (reply.comment.isNotBlank()) {
                                              "$assistantName：${reply.comment}"
                                          } else {
                                              "$assistantName 已出招（${reply.action}）"
                                          }
                                      }
                                  } catch (_: TimeoutCancellationException) {
                                      gateRef?.failTurn(req.requestId, "coplay_timeout")
                                      coPlayNote = "等待 $assistantName 出招超时，本次已计次。"
                                  } catch (error: CancellationException) {
                                      throw error
                                  } catch (error: Exception) {
                                      val code = error.message?.takeIf { it.matches(Regex("[a-z0-9_]{1,64}")) } ?: "coplay_turn_failed"
                                      gateRef?.failTurn(req.requestId, code)
                                      coPlayNote = gameModelErrorLabel(error.message, missingAuxModelSlug, canUseChatLive = canUseChatLive)
                                  } finally {
                                      coPlayJob = null
                                  }
                              }
                          } else {
                              gateRef?.failTurn(req.requestId, "coplay_unavailable")
                          }
                      },
                      onDeliverEvent = { eventName, detailJson ->
                          val script = buildOrbisMiniGameCustomEventScript(eventName, detailJson)
                          val webView = htmlWebViewHolder[0]
                          webView?.post {
                              webView.evaluateJavascript(script, null)
                          }
                      },
                      onStateChange = { nextSnap ->
                          scope.launch { coPlaySnap = nextSnap }
                      },
                  ).also { gateRef = it }
              } else null
          }
          // When opened via an explicit in-chat "浮窗开玩" card tap, auto-enable AI co-play once.
          var autoEnabledOnce by remember(sessionId, launchToken) { mutableStateOf(false) }
          LaunchedEffect(sessionId, autoEnableCoPlay, launchToken, coPlayGate) {
              if (autoEnableCoPlay && !autoEnabledOnce && opened.source.id == initialGameId &&
                  htmlSession.finishedAt == null && coPlayGate != null
              ) {
                  autoEnabledOnce = true
                  coPlayGate.setEnabled(true)
                  coPlayNote = if (canUseChatLive) {
                      "已自动连上当前窗口的 $assistantName（真身同局 · 无需额外配置）"
                  } else {
                      "已自动开启 AI 同局（可与 $assistantName 实时互动）"
                  }
              }
          }
          DisposableEffect(sessionId, assistantId, coPlayGate, htmlSession.finishedAt, coPlaySnap, coPlayMode, pendingChatTurn) {
              if (assistantId != null && coPlayGate != null && htmlSession.finishedAt == null) {
                  OrbisMiniGameCoPlayBus.register(
                      OrbisMiniGameLiveCoPlaySession(
                          sessionId = sessionId,
                          gameId = opened.source.id,
                          gameTitle = opened.source.title,
                          assistantId = assistantId,
                          coPlayEnabled = coPlaySnap.enabled,
                          callsUsed = coPlaySnap.callsUsed,
                          maxCalls = coPlaySnap.maxCalls,
                          busy = coPlaySnap.busy,
                          coPlayMode = coPlayMode,
                          conversationId = originConversationId,
                          pendingTurnRequestId = pendingChatTurn?.requestId,
                          pendingStateSummary = pendingChatTurn?.stateSummary,
                          pendingLegalActions = pendingChatTurn?.legalActions.orEmpty(),
                          pendingPrompt = pendingChatTurn?.prompt,
                          resolvePendingTurn = { action, comment, _ ->
                              val pending = pendingTurnRef.getAndSet(null)
                              if (pending == null) {
                                  false
                              } else {
                                  scope.launch {
                                      coPlayJob?.cancel()
                                      coPlayJob = null
                                      pendingChatTurn = null
                                  }
                                  val ok = coPlayGate.completeTurn(
                                      OrbisMiniGameAiTurnResult(
                                          requestId = pending.requestId,
                                          action = action,
                                          comment = comment,
                                      ),
                                  )
                                  if (ok) {
                                      scope.launch {
                                          if (comment.isNotBlank()) {
                                              latestAiComment = comment
                                              latestAiCommentAtMs = System.currentTimeMillis()
                                          }
                                          coPlayNote = if (comment.isNotBlank()) {
                                              "$assistantName：$comment"
                                          } else {
                                              "$assistantName 已落子（$action）"
                                          }
                                      }
                                  }
                                  ok
                              }
                          },
                          dispatchChatAction = { action, comment, revision ->
                              val ok = coPlayGate.deliverChatAction(action, comment, revision)
                              if (ok) {
                                  scope.launch {
                                      if (comment.isNotBlank()) {
                                          latestAiComment = comment
                                          latestAiCommentAtMs = System.currentTimeMillis()
                                      }
                                      coPlayNote = if (comment.isNotBlank()) {
                                          "$assistantName（聊天同局）：$comment"
                                      } else {
                                          "$assistantName（聊天同局）已发送动作：$action"
                                      }
                                  }
                              }
                              ok
                          },
                      ),
                  )
              } else {
                  OrbisMiniGameCoPlayBus.unregister(sessionId)
              }
              onDispose {
                  OrbisMiniGameCoPlayBus.unregister(sessionId)
              }
          }
          DisposableEffect(sessionId, coPlayGate, dmGate) {
              onDispose {
                  pendingTurnRef.set(null)
                  coPlayJob?.cancel()
                  coPlayJob = null
                  dmJob?.cancel()
                  dmJob = null
                  dmRefreshGuard.invalidatePending()
                  confirmedDmSourceRef.set(null)
                  coPlayGate?.close()
                  dmGate?.close()
                  OrbisMiniGameCoPlayBus.unregister(sessionId)
              }
          }
          LaunchedEffect(htmlSession.finishedAt) {
              if (htmlSession.finishedAt != null) {
                  pendingTurnRef.set(null)
                  pendingChatTurn = null
                  coPlayJob?.cancel()
                  coPlayJob = null
                  dmJob?.cancel()
                  dmJob = null
                  confirmedDmSourceRef.set(null)
                  coPlayGate?.setEnabled(false)
                  dmGate?.setEnabled(false)
                  showDmEnableConfirmDialog = false
                  OrbisMiniGameCoPlayBus.unregister(sessionId)
              }
          }
          if (showDmEnableConfirmDialog && dmGate != null) {
              val candidateSource = latestDmSource
              AlertDialog(
                  onDismissRequest = { showDmEnableConfirmDialog = false },
                  title = { Text("为本局开启独立 DM 主持？") },
                  text = {
                      val src = candidateSource?.disclosureLabel ?: "尚未检测到有效的独立 DM 线路"
                      Text(
                          "当前主持线路与计费：$src\n\n" +
                              "• 本局配额：已用 ${dmSnap.callsUsed}/${dmSnap.maxCalls} 次（按局持久化，退出重开不重置），每次调用间隔 ≥ 3 秒，仅允许单回合在途且可随时取消。\n" +
                              "• 隔离与绑定：仅发送小游戏标题、规则说明、当前场景与玩家行动，不携带主聊天记忆、私聊历史或任何工具权限；若随后在设置里切换主持线路，本局将自动暂停并要求重新确认。"
                      )
                  },
                  confirmButton = {
                      TextButton(
                          enabled = candidateSource != null,
                          onClick = {
                              val confirmed = candidateSource ?: return@TextButton
                              showDmEnableConfirmDialog = false
                              dmRefreshGuard.invalidatePending()
                              confirmedDmSourceRef.set(confirmed)
                              if (dmGate.setEnabled(true)) {
                                  coPlayNote = "已为本局开启独立 DM：${confirmed.disclosureLabel}"
                              } else {
                                  confirmedDmSourceRef.set(null)
                              }
                          }
                      ) { Text("确认开启") }
                  },
                  dismissButton = {
                      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                          if (onOpenDmSettings != null) {
                              TextButton(
                                  onClick = {
                                      showDmEnableConfirmDialog = false
                                      onOpenDmSettings.invoke()
                                  }
                              ) { Text("更换线路") }
                          }
                          TextButton(onClick = { showDmEnableConfirmDialog = false }) { Text("取消") }
                      }
                  },
              )
          }
          val htmlDialogue = remember(liveMessages, latestAiComment, latestAiCommentAtMs, latestHumanQuickLine, coPlaySnap.busy, liveChatGenerating) {
              extractFaceToFaceDialogue(
                  messages = liveMessages,
                  latestAiGameComment = latestAiComment,
                  latestAiGameCommentAtMs = latestAiCommentAtMs,
                  latestHumanQuickSend = latestHumanQuickLine,
                  coPlayBusy = coPlaySnap.busy,
                  chatGenerating = liveChatGenerating,
              )
          }
          if (showRecentChatDialog) {
              OrbisGameRecentChatDialog(
                  assistantName = assistantName,
                  userName = userName,
                  turns = htmlDialogue.recentTurns,
                  onDismiss = { showRecentChatDialog = false },
              )
          }
          if (useStageForHtml) {
              val themeJson = remember(tabletopPalette) { tabletopPalette.toThemeJson() }
              val themeScript = remember(tabletopPalette) { tabletopPalette.toInjectionScript() }
              OrbisTabletopBackdrop(
                  palette = tabletopPalette,
                  modifier = Modifier
                      .weight(1f)
                      .fillMaxWidth()
                      .then(if (!floatingMode) Modifier.imePadding() else Modifier)
                      .testTag("orbis-html-play-area"),
              ) {
                  Column(Modifier.fillMaxSize()) {
                      OrbisGameStageTopBar(
                          title = opened.source.title,
                          palette = tabletopPalette,
                          mat = tabletopMat,
                          onCycleMat = { tabletopMat = tabletopMat.next() },
                          onBackToLibrary = { leaveBoard() },
                          onToggleDetails = { detailsExpanded = !detailsExpanded },
                          onClose = { stopModel(); onDismiss() },
                      ) {
                          if (htmlSession.finishedAt == null && coPlayGate != null) {
                              OrbisStagePillButton(
                                  label = if (coPlaySnap.enabled) "AI 同局 ${coPlaySnap.callsUsed}/${coPlaySnap.maxCalls}" else "AI 同局：关",
                                  selected = coPlaySnap.enabled,
                                  palette = tabletopPalette,
                                  onClick = {
                                      val next = !coPlaySnap.enabled
                                      if (!next) {
                                          pendingTurnRef.set(null)
                                          pendingChatTurn = null
                                          coPlayJob?.cancel()
                                          coPlayJob = null
                                      }
                                      coPlayGate.setEnabled(next)
                                      coPlayNote = if (next) {
                                          if (coPlayMode == OrbisMiniGameCoPlayMode.CHAT_LIVE && canUseChatLive) {
                                              "已连上当前窗口的 $assistantName（真身同局）"
                                          } else {
                                              "已开启独立快下同局"
                                          }
                                      } else null
                                  },
                                  modifier = Modifier.testTag("orbis-html-coplay-toggle"),
                              )
                              if (canUseChatLive && chooseHtmlAiTurn != null) {
                                  OrbisStagePillButton(
                                      label = if (coPlayMode == OrbisMiniGameCoPlayMode.CHAT_LIVE) "真身同局" else "独立快下",
                                      selected = false,
                                      palette = tabletopPalette,
                                      onClick = {
                                          val nextMode = if (coPlayMode == OrbisMiniGameCoPlayMode.CHAT_LIVE) {
                                              OrbisMiniGameCoPlayMode.STANDALONE
                                          } else {
                                              OrbisMiniGameCoPlayMode.CHAT_LIVE
                                          }
                                          coPlayMode = nextMode
                                          coPlayNote = if (nextMode == OrbisMiniGameCoPlayMode.CHAT_LIVE) {
                                              "已切为当前窗口真身同局"
                                          } else {
                                              "已切为独立快下模式"
                                          }
                                      },
                                      modifier = Modifier.testTag("orbis-html-coplay-mode"),
                                  )
                              }
                              if (coPlaySnap.busy) {
                                  OrbisStagePillButton(
                                      label = "取消思考",
                                      palette = tabletopPalette,
                                      onClick = {
                                          pendingTurnRef.set(null)
                                          pendingChatTurn = null
                                          coPlayJob?.cancel()
                                          coPlayJob = null
                                          coPlayGate.cancelInFlight()
                                          coPlayNote = "已取消本次思考"
                                      },
                                      modifier = Modifier.testTag("orbis-html-coplay-cancel"),
                                  )
                              }
                          }
                          if (htmlSession.finishedAt == null && dmGate != null) {
                              OrbisStagePillButton(
                                  label = when {
                                      !dmSnap.configured -> "独立 DM：未配"
                                      dmSnap.enabled -> "独立 DM ${dmSnap.callsUsed}/${dmSnap.maxCalls}"
                                      else -> "独立 DM：关"
                                  },
                                  selected = dmSnap.enabled,
                                  palette = tabletopPalette,
                                  onClick = {
                                      if (!dmSnap.configured) {
                                          onOpenDmSettings?.invoke()
                                      } else if (!dmSnap.enabled) {
                                          scope.launch {
                                              dmRefreshGuard.runLatest(
                                                  resolve = { resolveHtmlDmSource?.invoke() },
                                                  onApply = { fresh ->
                                                      latestDmSource = fresh
                                                      dmGate.setConfigured(fresh != null)
                                                      if (fresh != null) {
                                                          showDmEnableConfirmDialog = true
                                                      } else {
                                                          onOpenDmSettings?.invoke()
                                                      }
                                                  },
                                              )
                                          }
                                      } else {
                                          dmJob?.cancel()
                                          dmJob = null
                                          confirmedDmSourceRef.set(null)
                                          dmGate.setEnabled(false)
                                          coPlayNote = null
                                      }
                                  },
                                  modifier = Modifier.testTag("orbis-html-dm-toggle"),
                              )
                              if (dmSnap.busy) {
                                  OrbisStagePillButton(
                                      label = "取消 DM",
                                      palette = tabletopPalette,
                                      onClick = {
                                          dmJob?.cancel()
                                          dmJob = null
                                          dmGate.cancelInFlight()
                                          coPlayNote = "已取消本次独立 DM 推演"
                                      },
                                      modifier = Modifier.testTag("orbis-html-dm-cancel"),
                                  )
                              }
                          }
                          if (htmlSession.finishedAt == null) {
                              OrbisStagePillButton(
                                  label = "结束本局",
                                  enabled = !busy,
                                  palette = tabletopPalette,
                                  onClick = { perform({ miniRepository.abandon(opened.session.id) }, { leaveBoard() }) },
                              )
                          }
                      }
                      if (detailsExpanded) {
                          Box(Modifier.padding(horizontal = 12.dp, vertical = 2.dp)) {
                              GameExplanation(
                                  "这是 ${opened.source.authorName} 写的自包含小游戏。上方显示 $assistantName 的实时回复与落子吐槽，底下可直接边下边聊（消息同步到你们的真实聊天窗口）。点右上角「桌布」可切换对弈桌面风格。"
                              )
                          }
                      }
                      OrbisTopOpponentSeat(
                          assistantName = assistantName,
                          assistantAvatar = assistantAvatar,
                          dialogue = htmlDialogue,
                          palette = tabletopPalette,
                          compact = compactStage,
                          onBubbleClick = { showRecentChatDialog = true },
                      )
                      Surface(
                          modifier = Modifier
                              .weight(1f)
                              .fillMaxWidth()
                              .padding(horizontal = 10.dp, vertical = 4.dp),
                          shape = RoundedCornerShape(22.dp),
                          color = tabletopPalette.boardFrame,
                          border = BorderStroke(1.5.dp, tabletopPalette.boardBorder),
                          shadowElevation = 6.dp,
                      ) {
                          if (htmlCrashed) {
                              Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                  Text(
                                      "游戏画面已停止。已保存记录和进度保留；可以回游戏库继续或处理旧局。",
                                      Modifier.padding(24.dp),
                                      color = tabletopPalette.chromeInk,
                                  )
                              }
                          } else {
                              OrbisMiniGameWebView(
                                  sessionId = opened.session.id,
                                  html = opened.source.html,
                                  onFinish = { result ->
                                      try {
                                          miniRepository.finish(opened.session.id, result.result, result.moveCount, result.score, result.maxTile, result.scoringVersion)
                                      } catch (error: Exception) {
                                          scope.launch { saveFailed = true }; throw error
                                      }
                                  },
                                  onRendererFailure = { htmlCrashed = true },
                                  modifier = Modifier.fillMaxSize().testTag("orbis-html-game"),
                                  onLoadState = { miniRepository.checkpoint(opened.session.id).let { it.checkpointRevision to it.checkpoint } },
                                  onSaveState = { revision, payload -> miniRepository.saveCheckpoint(opened.session.id, revision, payload) },
                                  coPlayGate = coPlayGate,
                                  dmGate = dmGate,
                                  onWebViewChanged = { view -> htmlWebViewHolder[0] = view },
                                  themeJson = themeJson,
                                  themeUpdateScript = themeScript,
                              )
                          }
                      }
                      Column(
                          modifier = Modifier.fillMaxWidth().testTag("orbis-html-controls"),
                          verticalArrangement = Arrangement.spacedBy(2.dp),
                      ) {
                          if (htmlSession.finishedAt != null) {
                              Text(
                                  "${resultLabel(htmlSession.result ?: "")} · ${if (htmlSession.result == "abandoned") "主动结束" else "游戏上报 / 宿主计时"}",
                                  Modifier.padding(horizontal = 14.dp, vertical = 2.dp).testTag("orbis-html-result"),
                                  color = tabletopPalette.chromeMuted,
                                  fontSize = 11.sp,
                              )
                          } else {
                              val statusLine = coPlayNote?.takeIf {
                                  it.contains("失败") || it.contains("超时") || it.contains("缺少") || it.contains("忙") || it.contains("取消") || it.contains("独立 DM")
                              }
                              if (!statusLine.isNullOrBlank()) {
                                  Text(
                                      text = statusLine,
                                      modifier = Modifier.padding(horizontal = 14.dp, vertical = 1.dp).testTag("orbis-html-coplay-status"),
                                      color = tabletopPalette.chromeMuted,
                                      fontSize = 11.sp,
                                      maxLines = 1,
                                      overflow = TextOverflow.Ellipsis,
                                  )
                              }
                          }
                          OrbisBottomHumanSeat(
                              userName = userName,
                              userAvatar = userAvatar,
                              humanLine = htmlDialogue.humanLine,
                              palette = tabletopPalette,
                              compact = compactStage,
                              onBubbleClick = { showRecentChatDialog = true },
                          )
                          OrbisGameQuickChatBar(
                              assistantName = assistantName,
                              enabled = !originConversationId.isNullOrBlank() && sendQuickChatBanter != null,
                              sending = quickChatBusy,
                              palette = tabletopPalette,
                              onOpenHistory = { showRecentChatDialog = true },
                              onSend = { text ->
                                  val convId = originConversationId ?: return@OrbisGameQuickChatBar
                                  val sender = sendQuickChatBanter ?: return@OrbisGameQuickChatBar
                                  latestHumanQuickLine = text
                                  quickChatBusy = true
                                  scope.launch {
                                      try {
                                          val brief = withContext(Dispatchers.IO) {
                                              val pendingSummary = pendingChatTurn?.stateSummary?.takeIf { it.isNotBlank() }
                                              if (pendingSummary != null) {
                                                  pendingSummary.take(280)
                                              } else {
                                                  val cp = runCatching { miniRepository.checkpoint(sessionId) }.getOrNull()
                                                  val raw = cp?.checkpoint?.trim().orEmpty()
                                                  if (raw.isNotEmpty()) "rev=${cp?.checkpointRevision ?: 0}, state=${raw.take(220)}"
                                                  else if (coPlaySnap.enabled) "AI 同局已开启（已互动 ${coPlaySnap.callsUsed}/${coPlaySnap.maxCalls} 次）"
                                                  else null
                                              }
                                          }
                                          val ok = sender(convId, text, opened.source.title, brief)
                                          if (!ok) {
                                              coPlayNote = "当前聊天窗口正忙，稍后再试发送。"
                                          }
                                      } finally {
                                          quickChatBusy = false
                                      }
                                  }
                              },
                          )
                      }
                  }
              }
              return@Column
          }
          BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().testTag("orbis-html-play-area")) {
           // The game gets at least 55% of the remaining viewport even with large fonts or an
           // expanded explanation. The same WebView stays mounted when chrome is folded/scrolled.
           val chromeMaxHeight = minOf(maxHeight * .45f, 240.dp).coerceAtLeast(1.dp)
           Column(Modifier.fillMaxSize()) {
            if (htmlCrashed) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Text("游戏画面已停止。已保存记录和进度保留；可以回游戏库继续或处理旧局。", Modifier.padding(24.dp), color = colors.ink)
                }
            } else OrbisMiniGameWebView(opened.session.id, opened.source.html,
                onFinish = { result ->
                    try { miniRepository.finish(opened.session.id, result.result, result.moveCount, result.score, result.maxTile, result.scoringVersion) }
                    catch (error: Exception) { scope.launch { saveFailed = true }; throw error }
                }, onRendererFailure = { htmlCrashed = true },
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("orbis-html-game"),
                onLoadState = { miniRepository.checkpoint(opened.session.id).let { it.checkpointRevision to it.checkpoint } },
                onSaveState = { revision, payload -> miniRepository.saveCheckpoint(opened.session.id, revision, payload) },
                coPlayGate = coPlayGate,
                dmGate = dmGate,
                onWebViewChanged = { view -> htmlWebViewHolder[0] = view })
            Column(Modifier.fillMaxWidth().heightIn(max = chromeMaxHeight)
                .verticalScroll(rememberScrollState()).testTag("orbis-html-controls")) {
             // Exit controls come first, so expanding details never buries the way out.
             FlowRow(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OutlinedButton(onClick = { leaveBoard() }, modifier = Modifier.weight(1f)) { Text("回游戏库") }
                if (htmlSession.finishedAt == null) Button(onClick = {
                    perform({ miniRepository.abandon(opened.session.id) }, { leaveBoard() })
                }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("结束本局") }
             }
             if (htmlSession.finishedAt == null && coPlayGate != null) {
                 FlowRow(
                     Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
                     horizontalArrangement = Arrangement.spacedBy(8.dp),
                     verticalArrangement = Arrangement.Center,
                 ) {
                     FilterChip(
                         selected = coPlaySnap.enabled,
                         onClick = {
                             val next = !coPlaySnap.enabled
                             if (!next) {
                                 pendingTurnRef.set(null)
                                 pendingChatTurn = null
                                 coPlayJob?.cancel()
                                 coPlayJob = null
                             }
                             coPlayGate.setEnabled(next)
                             coPlayNote = if (next) {
                                 if (coPlayMode == OrbisMiniGameCoPlayMode.CHAT_LIVE && canUseChatLive) {
                                     "已开启当前窗口真身同局（$assistantName 带完整记忆直接陪玩）"
                                 } else {
                                     "已开启独立快下同局（省上下文模式）"
                                 }
                             } else null
                         },
                         label = { Text(if (coPlaySnap.enabled) "AI 同局：开（${coPlaySnap.callsUsed}/${coPlaySnap.maxCalls}）" else "AI 同局：关") },
                         modifier = Modifier.testTag("orbis-html-coplay-toggle"),
                     )
                     if (canUseChatLive && chooseHtmlAiTurn != null) {
                         FilterChip(
                             selected = coPlayMode == OrbisMiniGameCoPlayMode.CHAT_LIVE,
                             onClick = {
                                 val nextMode = if (coPlayMode == OrbisMiniGameCoPlayMode.CHAT_LIVE) {
                                     OrbisMiniGameCoPlayMode.STANDALONE
                                 } else {
                                     OrbisMiniGameCoPlayMode.CHAT_LIVE
                                 }
                                 coPlayMode = nextMode
                                 coPlayNote = if (nextMode == OrbisMiniGameCoPlayMode.CHAT_LIVE) {
                                     "已切为「当前窗口真身同局」（无需辅助线路，带完整记忆陪玩）"
                                 } else {
                                     "已切为「独立快下模式」（不占主聊天上下文）"
                                 }
                             },
                             label = { Text(if (coPlayMode == OrbisMiniGameCoPlayMode.CHAT_LIVE) "真身同局" else "独立快下") },
                             modifier = Modifier.testTag("orbis-html-coplay-mode"),
                         )
                     }
                     if (coPlaySnap.busy) {
                         TextButton(
                             onClick = {
                                 pendingTurnRef.set(null)
                                 pendingChatTurn = null
                                 coPlayJob?.cancel()
                                 coPlayJob = null
                                 coPlayGate.cancelInFlight()
                                 coPlayNote = "已取消本次 AI 思考。"
                             },
                             modifier = Modifier.testTag("orbis-html-coplay-cancel"),
                         ) { Text("取消思考") }
                     }
                     if (dmGate != null) {
                         FilterChip(
                             selected = dmSnap.enabled,
                             onClick = {
                                 if (!dmSnap.configured) {
                                     onOpenDmSettings?.invoke()
                                 } else if (!dmSnap.enabled) {
                                     scope.launch {
                                         dmRefreshGuard.runLatest(
                                             resolve = { resolveHtmlDmSource?.invoke() },
                                             onApply = { fresh ->
                                                 latestDmSource = fresh
                                                 dmGate.setConfigured(fresh != null)
                                                 if (fresh != null) {
                                                     showDmEnableConfirmDialog = true
                                                 } else {
                                                     onOpenDmSettings?.invoke()
                                                 }
                                             },
                                         )
                                     }
                                 } else {
                                     dmJob?.cancel()
                                     dmJob = null
                                     confirmedDmSourceRef.set(null)
                                     dmGate.setEnabled(false)
                                     coPlayNote = null
                                 }
                             },
                             label = {
                                 Text(
                                     when {
                                         !dmSnap.configured -> "独立 DM：配置"
                                         dmSnap.enabled -> "独立 DM：开（${dmSnap.callsUsed}/${dmSnap.maxCalls}）"
                                         else -> "独立 DM：关"
                                     }
                                 )
                             },
                             modifier = Modifier.testTag("orbis-html-dm-toggle"),
                         )
                         if (dmSnap.busy) {
                             TextButton(
                                 onClick = {
                                     dmJob?.cancel()
                                     dmJob = null
                                     dmGate.cancelInFlight()
                                     coPlayNote = "已取消本次独立 DM 推演。"
                                 },
                                 modifier = Modifier.testTag("orbis-html-dm-cancel"),
                             ) { Text("取消 DM") }
                         }
                     }
                 }
                 coPlayNote?.takeIf { it.isNotBlank() }?.let { note ->
                     Text(
                         text = note,
                         modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp).testTag("orbis-html-coplay-status"),
                         color = colors.mutedInk,
                         fontSize = 11.sp,
                         lineHeight = 16.sp,
                         maxLines = 2,
                         overflow = TextOverflow.Ellipsis,
                     )
                 }
             }
             if (htmlSession.finishedAt != null) Text("${resultLabel(htmlSession.result ?: "")} · ${if (htmlSession.result == "abandoned") "主动结束" else "游戏上报 / 宿主计时"}",
                 Modifier.padding(horizontal = 8.dp, vertical = 2.dp).testTag("orbis-html-result"), color = colors.mutedInk, fontSize = 11.sp)
             if (detailsExpanded) GameExplanation(
                 "这是 ${opened.source.authorName} 写的自包含游戏。结果由游戏上报，非宿主验胜负；时长由宿主记录。接入进度保存接口的游戏会在重新打开时恢复同一局；开启「AI 同局」后，接入 OrbisGame.requestAiTurn 或聊天 orbis_games_coplay 的小游戏可由 $assistantName 实时参与（默认关闭，限 30 次/局）。")
            }
           }
          }
            return@Column
        }
        if (useStageForNative && match != null) {
            val nativeDialogue = remember(liveMessages, latestAiComment, latestAiCommentAtMs, latestHumanQuickLine, modelBusy, liveChatGenerating) {
                extractFaceToFaceDialogue(
                    messages = liveMessages,
                    latestAiGameComment = latestAiComment,
                    latestAiGameCommentAtMs = latestAiCommentAtMs,
                    latestHumanQuickSend = latestHumanQuickLine,
                    coPlayBusy = modelBusy,
                    chatGenerating = liveChatGenerating,
                )
            }
            if (showRecentChatDialog) {
                OrbisGameRecentChatDialog(
                    assistantName = assistantName,
                    userName = userName,
                    turns = nativeDialogue.recentTurns,
                    onDismiss = { showRecentChatDialog = false },
                )
            }
            val position = remember(match.moves) { GomokuRules.replay(match.moves) }
            OrbisTabletopBackdrop(
                palette = tabletopPalette,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .then(if (!floatingMode) Modifier.imePadding() else Modifier)
                    .testTag("orbis-game-play-area"),
            ) {
                Column(Modifier.fillMaxSize()) {
                    OrbisGameStageTopBar(
                        title = "九路五子棋",
                        palette = tabletopPalette,
                        mat = tabletopMat,
                        onCycleMat = { tabletopMat = tabletopMat.next() },
                        onBackToLibrary = { leaveBoard() },
                        onToggleDetails = { detailsExpanded = !detailsExpanded },
                        onClose = { stopModel(); onDismiss() },
                    ) {
                        if (active?.opponent == GomokuRules.MODEL_OPPONENT) {
                            if (canUseNativeTrueSelf) {
                                OrbisStagePillButton(
                                    label = if (nativeTrueSelf) "真身对弈 · 耗Token" else "独立快棋",
                                    selected = nativeTrueSelf,
                                    palette = tabletopPalette,
                                    modifier = Modifier.testTag("orbis-gomoku-trueself-toggle"),
                                    onClick = {
                                        stopModel()
                                        nativeTrueSelf = !nativeTrueSelf
                                        modelError = null
                                    },
                                )
                            }
                            OrbisStagePillButton(
                                label = "${if (nativeTrueSelf && canUseNativeTrueSelf) "真身" else "模型"} ${active.modelCalls}/${active.modelCallLimit}",
                                selected = true,
                                palette = tabletopPalette,
                                onClick = {
                                    if (!modelBusy && !position.humanTurn && !busy && !writeBlocked && active.modelCalls < active.modelCallLimit) {
                                        requestModel(active.id)
                                    }
                                },
                            )
                            if (modelBusy) {
                                OrbisStagePillButton(
                                    label = "停止等待",
                                    palette = tabletopPalette,
                                    onClick = { stopModel() },
                                )
                            }
                            OrbisStagePillButton(
                                label = "转本地对手",
                                enabled = !busy && !writeBlocked,
                                palette = tabletopPalette,
                                onClick = { stopModel(); perform({ repository.switchToLocal(active.id) }) },
                            )
                        }
                        if (active != null) {
                            OrbisStagePillButton(
                                label = "结束本局",
                                enabled = !busy && !writeBlocked,
                                palette = tabletopPalette,
                                onClick = { stopModel(); perform({ repository.abandon(active.id) }) },
                            )
                        } else {
                            OrbisStagePillButton(
                                label = "再开一局",
                                accentTone = true,
                                enabled = !busy && !writeBlocked,
                                palette = tabletopPalette,
                                onClick = { startNative() },
                            )
                        }
                    }
                    if (detailsExpanded) {
                        Box(Modifier.padding(horizontal = 12.dp, vertical = 2.dp)) {
                            GameExplanation("你执黑先手，连成五子获胜。默认走独立快棋（省钱、不占主聊天上下文）；点上方「独立快棋 / 真身对弈」可随时切换为当前聊天窗口里的 $assistantName 带完整记忆直接落子（会消耗当前窗口上下文 Token）。底下可直接边下边聊。")
                        }
                    }
                    OrbisTopOpponentSeat(
                        assistantName = assistantName,
                        assistantAvatar = assistantAvatar,
                        dialogue = nativeDialogue,
                        palette = tabletopPalette,
                        compact = compactStage,
                        onBubbleClick = { showRecentChatDialog = true },
                    )
                    Text(
                        text = when {
                            busy -> "正在核验并保存…"
                            modelBusy -> if (nativeTrueSelf && canUseNativeTrueSelf) {
                                if (nativeTrueSelfStage == NativeGomokuTrueSelfStage.WAITING_PREVIOUS_TURN) {
                                    "已落黑，等 $assistantName 说完上一步就自动发棋盘…"
                                } else {
                                    "已通知当前窗口的 $assistantName 真身落子…"
                                }
                            } else "${match.opponentLabel} 正在落子…"
                            writeBlocked -> "显示的是上次确认状态 · 先重读记录才能继续"
                            finished != null -> "${resultLabel(finished.result)} · 宿主已核验并保存"
                            !position.humanTurn -> if (nativeTrueSelf && canUseNativeTrueSelf) "轮到 $assistantName 真身 · 点上方「真身」可重试或切回快棋" else "轮到 ${match.opponentLabel} · 点上方「模型」可重试或转本地"
                            else -> "轮到你了 · 黑棋先手，连成五子获胜"
                        },
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp),
                        fontSize = 11.sp,
                        color = tabletopPalette.chromeMuted,
                    )
                    modelError?.let { err ->
                        Text(
                            text = err,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 1.dp),
                            fontSize = 11.sp,
                            color = tabletopPalette.chromeInk,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BoxWithConstraints(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = if (compactStage) 6.dp else 10.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        val pad = if (compactStage) 4.dp else 8.dp
                        val side = minOf(maxWidth - pad, maxHeight - pad).coerceAtLeast(1.dp)
                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = tabletopPalette.boardFrame,
                            border = BorderStroke(1.5.dp, tabletopPalette.boardBorder),
                            shadowElevation = 6.dp,
                        ) {
                            Box(Modifier.padding(if (compactStage) 4.dp else 6.dp)) {
                                GomokuBoard(
                                    position = position,
                                    lastMove = match.moves.lastOrNull(),
                                    enabled = active != null && position.humanTurn && !busy && !modelBusy && !writeBlocked,
                                    modifier = Modifier.size(side),
                                ) { cell ->
                                    perform({ repository.play(match.id, cell) }, {
                                        val next = repository.state.value.active
                                        if (viewedId == match.id && next?.id == match.id && next.opponent == GomokuRules.MODEL_OPPONENT && !GomokuRules.replay(next.moves).humanTurn) {
                                            requestModel(match.id)
                                        }
                                    })
                                }
                            }
                        }
                    }
                    OrbisBottomHumanSeat(
                        userName = userName,
                        userAvatar = userAvatar,
                        humanLine = nativeDialogue.humanLine,
                        palette = tabletopPalette,
                        compact = compactStage,
                        onBubbleClick = { showRecentChatDialog = true },
                    )
                    OrbisGameQuickChatBar(
                        assistantName = assistantName,
                        enabled = !originConversationId.isNullOrBlank() && sendQuickChatBanter != null,
                        sending = quickChatBusy,
                        palette = tabletopPalette,
                        onOpenHistory = { showRecentChatDialog = true },
                        onSend = { text ->
                            val convId = originConversationId ?: return@OrbisGameQuickChatBar
                            val sender = sendQuickChatBanter ?: return@OrbisGameQuickChatBar
                            latestHumanQuickLine = text
                            quickChatBusy = true
                            scope.launch {
                                try {
                                    val brief = "九路五子棋，已落 ${match.moves.size} 子，当前${if (finished != null) "已结束(${resultLabel(finished.result)})" else if (position.humanTurn) "轮到人类黑棋" else "轮到对手白棋"}"
                                    sender(convId, text, "九路五子棋", brief)
                                } finally {
                                    quickChatBusy = false
                                }
                            }
                        },
                    )
                }
            }
            return@Column
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().testTag("orbis-game-play-area")) {
          // The finite viewport is measured outside the scrolling list. Portrait boards use nearly
          // all its width; short/landscape windows use its height instead and never stretch a square.
          val boardSide = minOf(maxWidth - 8.dp, maxHeight - 4.dp).coerceAtLeast(1.dp)
          LazyColumn(Modifier.fillMaxSize().testTag("orbis-game-list"), state = gameListState,
            contentPadding = if (match != null) PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                else PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(if (match != null) 6.dp else 12.dp)) {
            if (match != null) {
                item("board-status") {
                    Text(when {
                        busy -> "正在核验并保存…"
                        modelBusy -> "${match.opponentLabel} 正在落子…"
                        writeBlocked -> "显示的是上次确认状态 · 先重读记录才能继续"
                        finished != null -> "${resultLabel(finished.result)} · 宿主已核验并保存"
                        !GomokuRules.replay(match.moves).humanTurn -> "轮到模型 · 可继续模型落子，或改用本地对手"
                        else -> "轮到你了 · 黑棋先手，连成五子获胜"
                    }, modifier = Modifier.padding(horizontal = 4.dp), fontSize = 12.sp, lineHeight = 18.sp, color = colors.ink)
                }
                if (detailsExpanded) item("native-game-details") {
                    GameExplanation("你执黑先手，连成五子获胜。回游戏库或关闭会保留未完棋局并停止模型请求；点结束本局才记为退出，退出不计胜负。模型请求失败或取消也计次，可以重试或转本地继续。")
                }
                item("board") {
                    val position = remember(match.moves) { GomokuRules.replay(match.moves) }
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                     GomokuBoard(position, match.moves.lastOrNull(),
                        enabled = active != null && position.humanTurn && !busy && !modelBusy && !writeBlocked,
                        modifier = Modifier.size(boardSide)) { cell ->
                        perform({ repository.play(match.id, cell) }, {
                            val next = repository.state.value.active
                            if (viewedId == match.id && next?.id == match.id && next.opponent == GomokuRules.MODEL_OPPONENT && !GomokuRules.replay(next.moves).humanTurn)
                                requestModel(match.id)
                        })
                    }
                    }
                }
                if (active?.opponent == GomokuRules.MODEL_OPPONENT) item("model-controls") {
                    Text("模型请求 ${active.modelCalls}/${active.modelCallLimit} 次 · 失败或取消也计次",
                        fontSize = 11.sp, color = colors.mutedInk)
                    modelError?.let { Text(it,
                        Modifier.padding(top = 6.dp), fontSize = 12.sp, color = colors.ink)
                    }
                    if (active.modelCalls >= active.modelCallLimit) Text("本局模型次数已用完，仍可切回本地把本局下完。",
                        Modifier.padding(top = 6.dp), fontSize = 12.sp, color = colors.ink)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (canUseNativeTrueSelf) {
                            FilterChip(
                                selected = nativeTrueSelf,
                                onClick = {
                                    stopModel()
                                    nativeTrueSelf = !nativeTrueSelf
                                    modelError = null
                                },
                                label = { Text(if (nativeTrueSelf) "真身对弈（耗Token）" else "切到真身对弈") },
                                modifier = Modifier.testTag("orbis-gomoku-trueself-toggle"),
                            )
                        }
                        if (modelBusy) TextButton(onClick = { stopModel() }) { Text("停止等待") }
                        else if (!GomokuRules.replay(active.moves).humanTurn) TextButton(onClick = { requestModel(active.id) },
                            enabled = !busy && !writeBlocked && active.modelCalls < active.modelCallLimit) {
                            Text(if (modelError != null) "重试模型落子" else "继续模型落子")
                        }
                        TextButton(onClick = { stopModel(); perform({ repository.switchToLocal(active.id) }) }, enabled = !busy && !writeBlocked) {
                            Text("关闭模型，转本地")
                        }
                    }
                }
                item("board-actions") {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        OutlinedButton(onClick = { leaveBoard() }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                            Text("回游戏库", fontSize = 12.sp)
                        }
                        if (active != null) {
                            Button(onClick = { stopModel(); perform({ repository.abandon(active.id) }) }, enabled = !busy && !writeBlocked,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent)) {
                                Text("结束本局", fontSize = 12.sp)
                            }
                        } else {
                            Button(onClick = { startNative() }, enabled = !busy && !writeBlocked, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                Text("再开一局", fontSize = 12.sp)
                            }
                        }
                    }
                }
            } else {
                val pendingHtml = miniState.sessions.filter { it.finishedAt == null }.asReversed()
                if (pendingHtml.isNotEmpty()) {
                    item("pending-heading") {
                        Text("待继续", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = colors.ink)
                        Text("未完成的游戏都在这里，不用到历史记录里找。", fontSize = 11.sp, color = colors.mutedInk)
                    }
                    items(pendingHtml, key = { "pending-${it.id}" }) { session ->
                        val source = miniState.games.find { it.id == session.gameId } ?: return@items
                        val resumable = session.checkpoint != null && session.gameSha256 == source.sha256
                        Surface(shape = RoundedCornerShape(18.dp), color = colors.tintedPanel,
                            modifier = Modifier.fillMaxWidth().testTag("html-pending-${session.id}")) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(session.gameTitle, fontWeight = FontWeight.SemiBold, color = colors.ink)
                                Text(when {
                                    resumable -> "进度已保存 · 可以接着玩"
                                    session.checkpoint == null -> "只保留了记录 · 此游戏未保存盘面"
                                    else -> "旧存档仍保留 · 游戏版本已更新"
                                }, fontSize = 12.sp, color = colors.mutedInk)
                                Button(onClick = { startHtml(session.gameId, session.id) }, enabled = !busy && !writeBlocked,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("html-resume-${session.id}")) {
                                    Text(if (resumable) "继续这一局" else "查看旧局与处理办法")
                                }
                            }
                        }
                    }
                }
                item("built-in-game") {
                    Surface(shape = RoundedCornerShape(20.dp), color = colors.panel,
                        border = BorderStroke(1.dp, colors.border)) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            OrbisEntryArt(OrbisEntryArtwork.ARCADE, Modifier.fillMaxWidth().height(88.dp))
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Surface(Modifier.size(52.dp), shape = RoundedCornerShape(16.dp), color = colors.accent) {
                                    Box(contentAlignment = Alignment.Center) { Text("●○", fontSize = 23.sp, color = colors.onAccent) }
                                }
                                Column(Modifier.weight(1f)) {
                                    Text("九路五子棋", fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, color = colors.ink)
                                    Text("内置原生游戏 · 本地规则或当前 AI 对手", fontSize = 10.sp, lineHeight = 16.sp, color = colors.mutedInk)
                                }
                            }
                            if (!state.collected) {
                                Text("这是随开发版提供的内置作品，并非当前聊天模型新写的游戏。",
                                    fontSize = 11.sp, lineHeight = 17.sp, color = colors.mutedInk)
                                OutlinedButton(onClick = { perform({ repository.collect() }) }, enabled = !busy && !writeBlocked,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("收藏到游戏机") }
                            }
                            val current = state.active
                            if (current != null) {
                                Text("有一局尚未结束 · 已落 ${current.moves.size} 子", fontSize = 12.sp, color = colors.mutedInk)
                                Button(onClick = { viewedId = current.id }, enabled = !busy,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("继续本局") }
                            } else {
                                ModelOpponentOptions(
                                    enabled = useModel,
                                    assistantName = assistantName,
                                    available = assistantId != null,
                                    limit = callLimit,
                                    onEnabled = { useModel = it },
                                    onLimit = { callLimit = it },
                                    canUseTrueSelf = canUseNativeTrueSelf,
                                    trueSelf = nativeTrueSelf,
                                    onTrueSelf = { nativeTrueSelf = it },
                                )
                                Button(onClick = { startNative() }, enabled = !busy && !writeBlocked && (!useModel || assistantId != null),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("开局") }
                            }
                        }
                    }
                }
                item("html-heading") {
                    Text("AI 写的小游戏", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = colors.ink)
                    Text("让 AI 把自包含 HTML/JS 游戏放进游戏机，点开就能玩。安装不运行；游戏不能联网、读文件或调用其他本机能力。",
                        Modifier.padding(top = 6.dp), fontSize = 11.sp, lineHeight = 17.sp, color = colors.mutedInk)
                    if (miniState.games.isEmpty()) Text("游戏架还空着，等一份新作品。", Modifier.padding(top = 12.dp), color = colors.mutedInk, fontSize = 12.sp)
                }
                items(miniState.games.chunked(2), key = { "html-grid-${it.first().id}" }) { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        row.forEach { game ->
                            val pending = miniState.sessions.lastOrNull { it.gameId == game.id && it.finishedAt == null }
                            val label = when {
                                pending == null -> "开始游玩"
                                pending.checkpoint != null && pending.gameSha256 == game.sha256 -> "继续本局"
                                else -> "查看未完成的旧局"
                            }
                            MiniGameCard(
                                game = game,
                                enabled = !busy && !writeBlocked,
                                modifier = Modifier.weight(1f),
                                action = label,
                                onOpen = { startHtml(game.id) },
                                onDelete = { pendingDeleteGame = game },
                            )
                        }
                        if (row.size == 1) Box(Modifier.weight(1f))
                    }
                }
                if (miniState.sessions.isNotEmpty()) item("html-records") {
                    GameHistoryToggle("小游戏记录", miniState.sessions.size, htmlRecordsExpanded, "html-records-toggle") {
                        htmlRecordsExpanded = !htmlRecordsExpanded
                    }
                    if (htmlRecordsExpanded) {
                    htmlHistory.records.forEach { session ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("html-record-${session.id}")) {
                            Text("${session.gameTitle} · ${session.result?.let(::resultLabel) ?: "未结算"}", fontSize = 12.sp, color = colors.ink)
                            Text(if (session.finishedAt == null) "未上报结果；离开页面不会自动判负。"
                                else "${session.moveCount ?: 0} 步 · ${(session.finishedAt - session.startedAt) / 1000} 秒" +
                                    (session.score?.let { " · $it 分" } ?: "") + (session.maxTile?.let { " · 最大方块 $it" } ?: "") +
                                    " · ${if (session.result == "abandoned") "主动结束" else "游戏上报 / 宿主计时"}",
                                fontSize = 10.sp, color = colors.mutedInk)
                            if (session.finishedAt == null) {
                                val source = miniState.games.find { it.id == session.gameId }
                                if (source != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    TextButton(onClick = { startHtml(session.gameId, session.id) }, enabled = !busy && !writeBlocked,
                                        modifier = Modifier.testTag("html-history-resume-${session.id}")) {
                                        Text(if (session.checkpoint != null && session.gameSha256 == source.sha256) "继续这一局" else "查看旧局与处理办法")
                                    }
                                    TextButton(onClick = { perform({ miniRepository.abandon(session.id) }) }, enabled = !busy && !writeBlocked) { Text("结束这局") }
                                }
                            }
                        }
                    }
                    GameHistoryPager(htmlHistory.index, htmlHistory.pages, "html-records") { htmlRecordsPage = it }
                    }
                }
                item("native-records-toggle") {
                    GameHistoryToggle("五子棋战绩", state.records.size, nativeRecordsExpanded, "native-records-toggle") {
                        nativeRecordsExpanded = !nativeRecordsExpanded
                    }
                }
                if (nativeRecordsExpanded) {
                item("stats") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf("win", "loss", "draw", "abandoned").forEach { result ->
                            Surface(Modifier.weight(1f), shape = RoundedCornerShape(12.dp), color = colors.tintedPanel) {
                                Text("${resultLabel(result)} ${state.records.count { it.result == result }}",
                                    Modifier.padding(horizontal = 7.dp, vertical = 11.dp), fontSize = 12.sp, lineHeight = 17.sp, color = colors.ink)
                            }
                        }
                    }
                }
                item("record-heading") {
                    Text("最近对局", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = colors.ink,
                        modifier = Modifier.semantics { heading() })
                    Text("只保存此设备上的原生五子棋对局。完成、平局和主动退出分别统计；异常关闭不自动判输。",
                        Modifier.padding(top = 6.dp), fontSize = 11.sp, lineHeight = 17.sp, color = colors.mutedInk)
                    if (state.records.isEmpty()) Text("还没有结束的对局。", Modifier.padding(top = 12.dp),
                        fontSize = 12.sp, color = colors.mutedInk)
                }
                items(nativeHistory.records, key = { it.match.id }) { record ->
                    RecordRow(record) { viewedId = record.match.id }
                }
                item("native-records-pages") {
                    GameHistoryPager(nativeHistory.index, nativeHistory.pages, "native-records") { nativeRecordsPage = it }
                }
                }
                item("game-boundaries") {
                    Text("游戏与记录保存在本应用私有目录。AI 查询战绩时会收到结果摘要；开启模型五子棋会发送该局棋盘，不发送聊天记录。HTML 游戏结果来自游戏自身上报，并不等于宿主验胜负。游戏及记录尚未纳入备份 ZIP，卸载或清除数据会丢失。",
                        fontSize = 11.sp, lineHeight = 18.sp, color = colors.mutedInk)
                }
            }
        }
        }
    }
    }
}

@Composable
internal fun ModelOpponentOptions(
    enabled: Boolean,
    assistantName: String,
    available: Boolean,
    limit: Int,
    onEnabled: (Boolean) -> Unit,
    onLimit: (Int) -> Unit,
    canUseTrueSelf: Boolean = false,
    trueSelf: Boolean = false,
    onTrueSelf: (Boolean) -> Unit = {},
) {
    val colors = OrbisTheme.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("跟当前 AI 下", fontSize = 14.sp, color = colors.ink)
            Text(
                if (enabled) {
                    if (trueSelf && canUseTrueSelf) "真身对弈 · 由当前聊天窗口里的 $assistantName 带完整记忆直接落子（耗上下文 Token）"
                    else "独立快棋 · 使用 $assistantName 配置的模型，不携带主聊天历史（省 Token）"
                } else "关闭时使用本地规则程序，不请求模型",
                fontSize = 11.sp, lineHeight = 17.sp, color = colors.mutedInk,
            )
        }
        StarSwitch(checked = enabled, onCheckedChange = onEnabled, enabled = available,
            modifier = Modifier.testTag("orbis-game-model-toggle").semantics { contentDescription = "跟当前 AI 下" })
    }
    if (enabled && canUseTrueSelf) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("当前窗口真身对弈（耗 Token）", fontSize = 13.sp, color = colors.ink)
                Text(
                    if (trueSelf) "已开启：落子走当前聊天窗口，共享记忆与 ST，但每步消耗当前窗口上下文 Token"
                    else "默认关闭以省钱；开启后可让当前窗口里的 $assistantName 真身直接和你下棋",
                    fontSize = 11.sp, lineHeight = 16.sp, color = colors.mutedInk,
                )
            }
            StarSwitch(
                checked = trueSelf,
                onCheckedChange = onTrueSelf,
                modifier = Modifier.testTag("orbis-gomoku-trueself-start-toggle")
                    .semantics { contentDescription = "当前窗口真身对弈" },
            )
        }
    }
    if (enabled) {
        Text("每局模型请求上限（重试也计次）", fontSize = 11.sp, color = colors.mutedInk)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(10, 20, 40).forEach { count -> FilterChip(selected = count == limit, onClick = { onLimit(count) }, label = { Text("$count 次") }) }
        }
    }
}

@Composable
private fun MiniGameCard(
    game: OrbisInstalledGame,
    enabled: Boolean,
    modifier: Modifier,
    action: String,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = OrbisTheme.colors
    Surface(modifier.clip(RoundedCornerShape(18.dp)).clickable(enabled = enabled, role = Role.Button,
        onClickLabel = "$action · ${game.title}", onClick = onOpen), shape = RoundedCornerShape(18.dp), color = colors.tintedPanel,
        border = BorderStroke(1.dp, colors.border)) {
        Column(Modifier.padding(14.dp).heightIn(min = 120.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OrbisEntryArt(OrbisEntryArtwork.ARCADE, Modifier.fillMaxWidth().height(70.dp))
            Text(game.title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = colors.ink)
            Text(game.description.ifBlank { "点开游玩" }, maxLines = 3, fontSize = 11.sp, color = colors.mutedInk)
            Text("${game.authorName} · 本地游戏", maxLines = 1, fontSize = 10.sp, color = colors.mutedInk)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(action, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = colors.ink)
                IconButton(
                    onClick = onDelete,
                    enabled = enabled,
                    modifier = Modifier
                        .size(32.dp)
                        .testTag("html-delete-${game.id}"),
                ) {
                    Icon(
                        imageVector = HugeIcons.Delete01,
                        contentDescription = "删除 ${game.title}",
                        tint = colors.mutedInk,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun GameHeading(title: String, subtitle: String, onDismiss: () -> Unit,
    onDetails: (() -> Unit)? = null, detailsExpanded: Boolean = false) {
    val colors = OrbisTheme.colors
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 18.sp, lineHeight = 22.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = colors.ink, modifier = Modifier.semantics { heading() })
            Text(subtitle, fontSize = 10.sp, lineHeight = 14.sp, color = colors.mutedInk,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onDetails != null) TextButton(onClick = onDetails, contentPadding = PaddingValues(horizontal = 8.dp),
            modifier = Modifier.testTag("orbis-game-info-toggle")) {
            Text(if (detailsExpanded) "收起" else "说明", fontSize = 11.sp, maxLines = 1)
        }
        IconButton(onClick = onDismiss) { Icon(HugeIcons.Cancel01, "关闭游戏机并保留未完局", tint = colors.mutedInk) }
    }
}

@Composable
private fun GomokuBoard(position: GomokuRules.Position, lastMove: Int?, enabled: Boolean,
    modifier: Modifier = Modifier, onMove: (Int) -> Unit) {
    Box(modifier.aspectRatio(1f).testTag("orbis-gomoku-board")
        .clip(RoundedCornerShape(12.dp)).background(Color(0xFFE2CCA6)).padding(4.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            val cell = size.width / GomokuRules.SIZE
            val start = cell / 2f
            val end = size.width - start
            for (index in 0 until GomokuRules.SIZE) {
                val offset = start + index * cell
                drawLine(Color(0xFF9D845F), Offset(start, offset), Offset(end, offset), 1.dp.toPx())
                drawLine(Color(0xFF9D845F), Offset(offset, start), Offset(offset, end), 1.dp.toPx())
            }
            listOf(20, 24, 40, 56, 60).forEach { point ->
                drawCircle(Color(0xFF806B4E), 2.dp.toPx(), Offset(start + point % 9 * cell, start + point / 9 * cell))
            }
        }
        Column(Modifier.fillMaxSize()) {
            for (row in 0 until GomokuRules.SIZE) Row(Modifier.weight(1f)) {
                for (col in 0 until GomokuRules.SIZE) {
                    val cell = row * 9 + col
                    val piece = position.board[cell]
                    val label = "第${row + 1}行第${col + 1}列，${when (piece) { 1 -> "黑棋"; 2 -> "白棋"; else -> "空位" }}"
                    Box(Modifier.weight(1f).fillMaxHeight().semantics { contentDescription = label }
                        .clickable(enabled = enabled && piece == 0, role = Role.Button,
                            onClickLabel = "在此落黑棋") { onMove(cell) }, contentAlignment = Alignment.Center) {
                        if (piece != 0) {
                            Surface(Modifier.fillMaxSize(.8f).aspectRatio(1f), shape = CircleShape,
                                color = if (piece == 1) Color(0xFF282732) else Color(0xFFFFFCF2),
                                border = BorderStroke(1.dp, Color(0xFF8B7761)), shadowElevation = 2.dp) {
                                if (cell == lastMove) Box(contentAlignment = Alignment.Center) {
                                    Box(Modifier.size(5.dp).background(Color(0xFFBE7B56), CircleShape))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GameExplanation(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.fillMaxWidth().testTag("orbis-game-explanation").padding(horizontal = 8.dp, vertical = 6.dp),
        fontSize = 11.sp, lineHeight = 17.sp, color = OrbisTheme.colors.mutedInk)
}

@Composable
private fun RecordRow(record: OrbisGameRecord, onClick: () -> Unit) {
    val colors = OrbisTheme.colors
    val date = remember(record.finishedAt) { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(record.finishedAt)) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button,
        onClickLabel = "查看棋谱", onClick = onClick).heightIn(min = 48.dp).padding(vertical = 9.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(date, fontSize = 11.sp, color = colors.mutedInk)
            Text("${resultLabel(record.result)} · 已核验", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = colors.ink)
        }
        Text("${record.match.moves.size} 手 · ${record.match.opponentLabel} · 点按查看棋谱", Modifier.padding(top = 4.dp),
            fontSize = 10.sp, color = colors.mutedInk)
        HorizontalDivider(Modifier.padding(top = 9.dp), color = colors.border.copy(alpha = .6f))
    }
}

private fun resultLabel(result: String) = when (result) {
    "win" -> "胜"; "loss" -> "负"; "draw" -> "平"; "completed" -> "完成"; else -> "退出"
}

/** Known machine codes only; provider exceptions may contain private endpoint/account details. */
internal fun gameModelErrorLabel(
    code: String?,
    missingAuxModelSlug: String? = null,
    canUseChatLive: Boolean = false,
): String = when (code) {
    "game_model_auxiliary_alias_missing" -> buildString {
        if (!missingAuxModelSlug.isNullOrBlank()) {
            append("独立快下模式缺少辅助线路「$missingAuxModelSlug」。")
        } else {
            append("当前网关缺少这个模型对应的辅助任务连接。")
        }
        if (canUseChatLive) {
            append("可直接点上方切回「真身同局」（无需配辅助线路），或在模型目录添加该辅助线路。")
        } else {
            append("请从该网关模型目录勾选添加对应 --auxiliary-no-memory 线路，或从聊天卡片进「真身同局」。")
        }
    }
    "game_model_assistant_missing", "game_model_not_configured", "game_model_provider_missing", "game_model_provider_disabled", "game_model_not_chat" ->
        "这局绑定的 AI 或模型连接暂不可用。可以修复连接后重试，或切回本地对手。"
    "game_model_call_limit_reached" -> "本局模型次数已用完，可以切回本地把本局下完。"
    "game_model_invalid_reply", "game_model_illegal_move", "game_model_unexpected_tool" ->
        "模型没有返回合法落子，没有替它落棋。可重试（再计一次）或切回本地。"
    else -> "这次模型落子未完成，没有替它落棋。可重试（再计一次）或切回本地。"
}
