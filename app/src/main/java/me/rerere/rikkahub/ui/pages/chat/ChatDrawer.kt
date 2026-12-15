package me.rerere.rikkahub.ui.pages.chat

import me.rerere.rikkahub.ui.pages.orbis.LocalInterfaceTheme
import me.rerere.rikkahub.ui.pages.orbis.OrbisInterfaceOverlayCanvas
import me.rerere.rikkahub.ui.pages.orbis.OrbisInterfaceSurface

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.compose.collectAsLazyPagingItems
import com.dokar.sonner.ToastType
import kotlin.uuid.Uuid
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Bookshelf01
import me.rerere.hugeicons.stroke.ChartColumn
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Folder01
import me.rerere.hugeicons.stroke.FolderAdd
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.InLove
import me.rerere.hugeicons.stroke.LanguageCircle
import me.rerere.hugeicons.stroke.LookTop
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.hugeicons.stroke.Sun01
import me.rerere.hugeicons.stroke.TransactionHistory
import me.rerere.rikkahub.R
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.normalizeConversationTitle
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.Folder
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.ui.components.ai.AssistantPicker
import me.rerere.rikkahub.ui.components.ui.BackupReminderCard
import me.rerere.rikkahub.ui.components.ui.Tooltip
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.hooks.EditStateContent
import me.rerere.rikkahub.ui.hooks.readBooleanPreference
import me.rerere.rikkahub.ui.hooks.rememberSharedPreferenceBoolean
import me.rerere.rikkahub.ui.hooks.useEditState
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.ui.pages.orbis.OrbisAppearancePanel
import me.rerere.rikkahub.ui.pages.orbis.OrbisVisualTheme
import me.rerere.rikkahub.utils.navigateToChatPage
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

@Composable
fun ChatDrawerContent(
    navController: Navigator,
    vm: ChatVM,
    settings: Settings,
    current: Conversation,
    onClose: (() -> Unit)? = null,
    drawerOpen: Boolean? = null,
) = me.rerere.rikkahub.ui.pages.orbis.OrbisInterfaceTheme {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val personalSettingsStore: SettingsStore = koinInject()
    val colors = OrbisTheme.colors
    var manualVisible by rememberSharedPreferenceBoolean("orbis_chat_manual_visible", true)
    val configuration = LocalConfiguration.current
    val closeFocusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    // Modal drawer content stays composed while closed. Only an actual opening transition
    // should move focus; recomposition, typing, and permanent sidebars must not dismiss IME.
    LaunchedEffect(drawerOpen) {
        if (BuildConfig.ORBIS_ENABLED && drawerOpen == true && onClose != null) {
            withFrameNanos { }
            closeFocusRequester.requestFocus()
            keyboardController?.hide()
        }
    }
    val compactLayout = configuration.screenHeightDp < 560 || LocalDensity.current.fontScale > 1.5f
    val drawerWidth = (configuration.screenWidthDp.dp * if (BuildConfig.ORBIS_ENABLED) .88f else .92f)
        .coerceAtMost(if (BuildConfig.ORBIS_ENABLED) 360.dp else 380.dp)
    val selectedAssistant = settings.assistants.firstOrNull { it.id == current.assistantId }
    val assistantName = selectedAssistant?.name?.ifBlank { null }
    val repo = koinInject<ConversationRepository>()

    val activity = context as ComponentActivity
    val drawerVm: ChatDrawerVM = koinViewModel(viewModelStoreOwner = activity)
    LaunchedEffect(current.assistantId) { drawerVm.bindAssistant(current.assistantId) }
    val searchQuery by drawerVm.searchQuery.collectAsStateWithLifecycle()
    val searchResults by drawerVm.searchResults.collectAsStateWithLifecycle()
    val searchBusy by drawerVm.searchBusy.collectAsStateWithLifecycle()
    val searchError by drawerVm.searchError.collectAsStateWithLifecycle()

    val conversations = drawerVm.conversations.collectAsLazyPagingItems()
    val folders by drawerVm.folders.collectAsStateWithLifecycle()
    val selectedFolderId by drawerVm.selectedFolderId.collectAsStateWithLifecycle()
    val conversationListState = rememberLazyListState(
        initialFirstVisibleItemIndex = drawerVm.scrollIndex,
        initialFirstVisibleItemScrollOffset = drawerVm.scrollOffset,
    )

    LaunchedEffect(conversationListState) {
        snapshotFlow {
            conversationListState.firstVisibleItemIndex to
                conversationListState.firstVisibleItemScrollOffset
        }
            .distinctUntilChanged()
            .collectLatest { (index, offset) ->
                drawerVm.saveScrollPosition(index, offset)
            }
    }

    val conversationJobs by vm.conversationJobs.collectAsStateWithLifecycle(
        initialValue = emptyMap(),
    )

    val saveUserNickname: (String) -> Unit = { nickname ->
        scope.launch {
            try {
                personalSettingsStore.updateUserNickname(nickname)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled
            } catch (_: IllegalArgumentException) {
                toaster.show("昵称最多 80 个字符，且不能包含换行或控制字符。", type = ToastType.Error)
            } catch (_: Exception) {
                toaster.show("昵称未保存，请稍后重试。", type = ToastType.Error)
            }
        }
    }
    // Both the old nickname dialog and the explicit personal card use the narrow persisted update.
    val nicknameEditState = useEditState<String>(saveUserNickname)

    val saveHostUserAddress: (String) -> Unit = { address ->
        scope.launch {
            try {
                personalSettingsStore.updateHostUserAddress(address)
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled
            } catch (_: IllegalArgumentException) {
                toaster.show("系统注入称呼最多 80 个字，且不能包含换行或控制字符。", type = ToastType.Error)
            } catch (_: Exception) {
                toaster.show("称呼未保存，请稍后重试。", type = ToastType.Error)
            }
        }
    }

    // 移动对话状态
    var showMoveToAssistantSheet by remember { mutableStateOf(false) }
    var conversationToMove by remember { mutableStateOf<Conversation?>(null) }
    val bottomSheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)

    // 文件夹相关状态
    var showMoveToFolderSheet by remember { mutableStateOf(false) }
    var conversationToMoveFolder by remember { mutableStateOf<Conversation?>(null) }
    val folderSheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
    var showCreateFolderDialog by remember { mutableStateOf(false) }
    var folderToRename by remember { mutableStateOf<Folder?>(null) }
    var folderToDelete by remember { mutableStateOf<Folder?>(null) }

    // Menu popup 状态
    var showMenuPopup by remember { mutableStateOf(false) }

    var showSavedProfiles by remember { mutableStateOf(false) }
    var conversationToRename by remember { mutableStateOf<Conversation?>(null) }
    var renameText by remember { mutableStateOf("") }
    var renameError by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    val beginRename: (Conversation) -> Unit = { item ->
        conversationToRename = item; renameText = item.title; renameError = null
    }

    // 聊天列表多选与批量操作状态
    var batchSelection by remember { mutableStateOf(ConversationBatchSelectionState()) }
    var batchBusy by remember { mutableStateOf(false) }
    var batchMoveFolderTargets by remember { mutableStateOf<List<Conversation>>(emptyList()) }
    var batchMoveAssistantTargets by remember { mutableStateOf<List<Conversation>>(emptyList()) }
    var batchDeleteConfirmTargets by remember { mutableStateOf<List<Conversation>>(emptyList()) }

    // 窗口合并状态（支持长按单窗选目标，也支持多选两窗直接合并）
    var mergeAnchorForPicker by remember { mutableStateOf<Conversation?>(null) }
    var mergePickerCandidates by remember { mutableStateOf<List<Conversation>>(emptyList()) }
    var mergePickerLoading by remember { mutableStateOf(false) }
    var mergePair by remember { mutableStateOf<Pair<Conversation, Conversation>?>(null) }
    var mergeBusy by remember { mutableStateOf(false) }
    var mergeError by remember { mutableStateOf<String?>(null) }

    val beginMergeFromSingle: (Conversation) -> Unit = { anchor ->
        mergeAnchorForPicker = anchor
        mergePickerCandidates = emptyList()
        mergePickerLoading = true
        mergeError = null
        scope.launch {
            try {
                mergePickerCandidates = vm.loadMergeCandidateConversations(anchor.assistantId, anchor.id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mergePickerCandidates = emptyList()
                toaster.show("读取可合并窗口失败，请重试", type = ToastType.Error)
            } finally {
                mergePickerLoading = false
            }
        }
    }

    val openBatchMerge: () -> Unit = {
        val selected = batchSelection.selectedList
        if (selected.size == 2) {
            val first = selected[0]
            val second = selected[1]
            // Prefer the currently opened or pinned window as default Primary (user can 1-tap swap).
            val ordered = when {
                second.id == current.id && first.id != current.id -> second to first
                second.isPinned && !first.isPinned && first.id != current.id -> second to first
                else -> first to second
            }
            mergeError = null
            mergePair = ordered
        }
    }

    val filteredSearchResults = remember(searchQuery, searchResults, current.assistantId) {
        if (searchQuery.isBlank()) null
        else searchResults.filter { it.conversation.assistantId == current.assistantId }
    }
    val visibleConversations = remember(
        filteredSearchResults,
        conversations.itemSnapshotList,
        current.assistantId,
    ) {
        if (filteredSearchResults != null) {
            filteredSearchResults.map { it.conversation }
        } else {
            conversations.itemSnapshotList.items
                .mapNotNull { (it as? ConversationListItem.Item)?.conversation }
                .filter { !BuildConfig.ORBIS_ENABLED || it.assistantId == current.assistantId }
        }
    }
    LaunchedEffect(drawerOpen, current.assistantId, selectedFolderId) {
        if (drawerOpen == false && batchSelection.active && !batchBusy) {
            batchSelection = batchSelection.exit()
        }
    }
    LaunchedEffect(current.assistantId, selectedFolderId) {
        if (batchSelection.active && !batchBusy) {
            batchSelection = batchSelection.exit()
        }
    }
    LaunchedEffect(visibleConversations) {
        if (batchSelection.active) {
            batchSelection = batchSelection.syncWithVisible(visibleConversations)
        }
    }
    BackHandler(enabled = batchSelection.active && drawerOpen != false && !batchBusy) {
        batchSelection = batchSelection.exit()
    }

    val triggerBatchPin: (ConversationBatchPinAction) -> Unit = { action ->
        val targets = batchSelection.selectedList
        if (targets.isNotEmpty() && !batchBusy) {
            batchBusy = true
            scope.launch {
                try {
                    val isPinned = action == ConversationBatchPinAction.PIN
                    val updated = vm.setConversationsPinnedBatch(targets, isPinned)
                    conversations.refresh()
                    drawerVm.refreshSearch()
                    batchSelection = batchSelection.exit()
                    val label = if (isPinned) "已置顶" else "已取消置顶"
                    toaster.show(
                        if (updated > 0) "$label $updated 个会话" else "所选会话置顶状态无需更改",
                        type = ToastType.Success,
                    )
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    toaster.show("批量修改置顶状态失败，请重试。", type = ToastType.Error)
                } finally {
                    batchBusy = false
                }
            }
        }
    }

    val triggerBatchRegenerateTitles: () -> Unit = {
        val targets = batchSelection.selectedList
        if (targets.isNotEmpty() && !batchBusy) {
            batchSelection = batchSelection.exit()
            toaster.show("正在为 ${targets.size} 个会话重新生成标题…")
            vm.regenerateTitlesBatch(targets) { res ->
                scope.launch {
                    if (res.missingFastModel) {
                        toaster.show("请先在「系统设置 → 默认模型与提示词」配置快速模型后再重新生成标题。", type = ToastType.Warning)
                        return@launch
                    }
                    conversations.refresh()
                    drawerVm.refreshSearch()
                    val msg = if (res.skippedMissing > 0) {
                        "已为 ${res.attempted} 个会话重新生成标题，${res.skippedMissing} 个已不存在"
                    } else {
                        "已完成 ${res.attempted} 个会话的标题重新生成"
                    }
                    toaster.show(msg, type = ToastType.Success)
                }
            }
        }
    }

    val openBatchMoveToFolder: () -> Unit = {
        val targets = batchSelection.selectedList
        if (targets.isNotEmpty() && !batchBusy) {
            conversationToMoveFolder = null
            batchMoveFolderTargets = targets
            showMoveToFolderSheet = true
        }
    }

    val openBatchMoveToAssistant: () -> Unit = {
        val targets = batchSelection.selectedList
        if (targets.isNotEmpty() && !batchBusy) {
            conversationToMove = null
            batchMoveAssistantTargets = targets
            showMoveToAssistantSheet = true
        }
    }

    val openBatchDeleteConfirm: () -> Unit = {
        val targets = batchSelection.selectedList
        if (targets.isNotEmpty() && !batchBusy) {
            batchDeleteConfirmTargets = targets
        }
    }


    ModalDrawerSheet(
        modifier = Modifier.width(drawerWidth),
        drawerShape = if (BuildConfig.ORBIS_ENABLED) RoundedCornerShape(0.dp) else RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp),
        drawerContainerColor = if (LocalInterfaceTheme.current != null) Color.Transparent else colors.page,
        drawerContentColor = colors.ink,
    ) {
        OrbisInterfaceOverlayCanvas("drawer", Modifier.fillMaxSize()) {
        OrbisInterfaceSurface("drawer", Modifier.fillMaxSize(), shape = RoundedCornerShape(0.dp), radius = 0,
            color = colors.page) {
        Column(
            modifier = Modifier.fillMaxSize()
                .then(if (LocalInterfaceTheme.current == null) Modifier.background(Brush.verticalGradient(listOf(colors.panel, colors.page))) else Modifier)
                .padding(horizontal = 12.dp, vertical = if (BuildConfig.ORBIS_ENABLED || compactLayout) 6.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (BuildConfig.ORBIS_ENABLED || compactLayout) 6.dp else 10.dp),
        ) {
            // Fixed identity header; appearance has its own drawer page below it.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (BuildConfig.ORBIS_ENABLED) {
                    UIAvatar(assistantName ?: "当前 AI", selectedAssistant?.avatar ?: Avatar.Emoji("✦"), Modifier.size(39.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("${assistantName ?: "当前 AI"}的会话", fontSize = 13.sp, lineHeight = 18.sp,
                            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("同一个${assistantName ?: "AI"} · 不拆成多个助手", fontSize = 9.sp, lineHeight = 13.sp,
                            color = colors.mutedInk)
                    }
                } else {
                UIAvatar(
                    name = settings.displaySetting.userNickname.ifBlank { stringResource(R.string.user_default_name) },
                    value = settings.displaySetting.userAvatar,
                    onUpdate = { newAvatar ->
                        vm.updateSettings(
                            settings.copy(
                                displaySetting = settings.displaySetting.copy(userAvatar = newAvatar)
                            )
                        )
                    },
                    modifier = Modifier.size(48.dp),
                )
                Column(
                    modifier = Modifier.weight(1f)
                        .clickable(role = Role.Button) { nicknameEditState.open(settings.displaySetting.userNickname) }
                        .heightIn(min = 48.dp),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        settings.displaySetting.userNickname.ifBlank { stringResource(R.string.user_default_name) },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!compactLayout) {
                        Text(
                            text = assistantName?.let { "与${it}的会话" } ?: "会话与历史",
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.mutedInk,
                        )
                    }
                }
                }
                Box {
                    IconButton(onClick = { showMenuPopup = true }, modifier = Modifier.size(48.dp)) {
                        Icon(HugeIcons.MoreVertical, contentDescription = "会话与更多选项")
                    }
                    DropdownMenu(expanded = showMenuPopup, onDismissRequest = { showMenuPopup = false }) {
                        DropdownMenuItem(
                            text = { Text("当前会话配置") },
                            leadingIcon = { Icon(HugeIcons.Settings03, null) },
                            onClick = {
                                showMenuPopup = false
                                navController.navigate(Screen.AssistantDetail(id = current.assistantId.toString()))
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("已有配置与备份") },
                            leadingIcon = { Icon(HugeIcons.LookTop, null) },
                            onClick = { showMenuPopup = false; showSavedProfiles = true },
                        )
                        DropdownMenuItem(
                            text = { Text("修改昵称") },
                            leadingIcon = { Icon(HugeIcons.PencilEdit01, null) },
                            onClick = {
                                showMenuPopup = false
                                nicknameEditState.open(settings.displaySetting.userNickname)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.favorite_page_title)) },
                            leadingIcon = { Icon(HugeIcons.InLove, null) },
                            onClick = { showMenuPopup = false; navController.navigate(Screen.Favorite) },
                        )
                        DropdownMenuItem(
                            text = { Text("使用统计") },
                            leadingIcon = { Icon(HugeIcons.ChartColumn, null) },
                            onClick = { showMenuPopup = false; navController.navigate(Screen.Stats) },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_page_menu_ai_translator)) },
                            leadingIcon = { Icon(HugeIcons.LanguageCircle, null) },
                            onClick = { showMenuPopup = false; navController.navigate(Screen.Translator) },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_page_menu_image_generation)) },
                            leadingIcon = { Icon(HugeIcons.Image02, null) },
                            onClick = {
                                showMenuPopup = false
                                navController.navigate(if (BuildConfig.ORBIS_ENABLED)
                                    Screen.ImageWorkshop(current.assistantId.toString(), current.id.toString())
                                else Screen.ImageGen)
                            },
                        )
                    }
                }
                if (BuildConfig.ORBIS_ENABLED && onClose != null) {
                    Surface(shape = RoundedCornerShape(13.dp), border = BorderStroke(1.dp, colors.border), color = colors.panel) {
                        IconButton(onClick = onClose, modifier = Modifier.size(48.dp)
                            .focusRequester(closeFocusRequester)
                            .focusProperties { canFocus = true }) {
                            Text("×", fontSize = 20.sp, modifier = Modifier.semantics { contentDescription = "关闭会话侧栏" })
                        }
                    }
                }
            }

            if (BuildConfig.ORBIS_ENABLED) {
                HorizontalDivider(color = colors.border)
                OrbisDrawerPages(
                    ownerKey = current.assistantId.toString(), drawerOpen = drawerOpen,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    newConversation = {
                            Button(onClick = { selectedAssistant?.let { assistant ->
                                creating = true
                                scope.launch {
                                    try {
                                        val id = drawerVm.createConversation(assistant)
                                        onClose?.invoke(); navigateToChatPage(navController, id)
                                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled
                                    } catch (_: Exception) { toaster.show("新会话未创建，请重试。", type = ToastType.Error)
                                    } finally { creating = false }
                                }
                            } }, enabled = selectedAssistant != null && !creating, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                shape = RoundedCornerShape(13.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)) {
                                Text(if (creating) "正在创建…" else "+  新建同一${assistantName ?: "AI"}会话", fontSize = 11.sp)
                            }
                    },
                    appearance = { backToHistory ->
                OrbisAppearancePanel(
                    displaySetting = settings.displaySetting,
                    assistant = settings.assistants.firstOrNull { it.id == current.assistantId },
                    onUpdateDisplay = { transform ->
                        val latest = vm.settings.value
                        if (!latest.init) vm.updateSettings(latest.copy(displaySetting = transform(latest.displaySetting)))
                    },
                    onUpdateUserNickname = saveUserNickname,
                    onUpdateHostUserAddress = saveHostUserAddress,
                    onUpdateAssistantAvatar = { avatar ->
                        val latest = vm.settings.value
                        if (!latest.init) vm.updateSettings(latest.copy(assistants = latest.assistants.map { item ->
                            if (item.id == current.assistantId) item.copy(avatar = avatar, useAssistantAvatar = true) else item
                        }))
                    },
                    onNavigate = { navController.navigate(it) },
                    onBack = backToHistory,
                    embedded = true,
                    showDoneButton = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                    if (!manualVisible) TextButton(onClick = { manualVisible = true; onClose?.invoke() },
                        modifier = Modifier.fillMaxWidth()) { Text("重新显示聊天说明书提示", fontSize = 11.sp) }
                    },
                    history = {
                if (batchSelection.active) {
                    ConversationBatchHeaderBar(
                        selectedCount = batchSelection.count,
                        allVisibleSelected = batchSelection.isAllVisibleSelected(visibleConversations),
                        hasVisibleItems = visibleConversations.isNotEmpty(),
                        busy = batchBusy,
                        onToggleSelectAll = { batchSelection = batchSelection.toggleSelectAll(visibleConversations) },
                        onExit = { batchSelection = batchSelection.exit() },
                    )
                }
                ConversationList(
                    current = current, conversations = conversations, conversationJobs = conversationJobs.keys,
                    listState = conversationListState, modifier = Modifier.fillMaxWidth().weight(1f),
                    orbis = true, assistant = selectedAssistant, onRename = beginRename,
                    onClick = { onClose?.invoke(); navigateToChatPage(navController, it.id) },
                    onSearchResult = { hit -> onClose?.invoke(); navigateToChatPage(navController, hit.conversation.id, nodeId = hit.nodeId) },
                    searchResults = filteredSearchResults,
                    onRegenerateTitle = { vm.generateTitle(it, true) },
                    onDelete = { item -> scope.launch {
                        vm.deleteConversation(item).join(); conversations.refresh()
                        if (item.id == current.id) navigateToChatPage(navController)
                    } },
                    onPin = { vm.updatePinnedStatus(it) },
                    onMoveToAssistant = {
                        batchMoveAssistantTargets = emptyList()
                        conversationToMove = it
                        showMoveToAssistantSheet = true
                    },
                    onMoveToFolder = {
                        batchMoveFolderTargets = emptyList()
                        conversationToMoveFolder = it
                        showMoveToFolderSheet = true
                    },
                    onMergeWith = beginMergeFromSingle,
                    selectionMode = batchSelection.active,
                    selectedIds = batchSelection.selectedIds,
                    onToggleSelect = { batchSelection = batchSelection.toggle(it) },
                    onEnterSelectionMode = { batchSelection = batchSelection.enter(it) },
                    header = {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("同一身份下的聊天窗口；聊天与外观保存在本机。", fontSize = 9.sp,
                                lineHeight = 14.sp, color = colors.mutedInk)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                TextButton(onClick = { beginRename(current) },
                                    modifier = Modifier.weight(1f, fill = false).heightIn(min = 48.dp),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.textButtonColors(containerColor = colors.sand, contentColor = colors.onSand)) {
                                    Text("✎ 重命名当前窗口", fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (!batchSelection.active) {
                                    TextButton(
                                        onClick = { batchSelection = batchSelection.enter() },
                                        modifier = Modifier.heightIn(min = 48.dp).testTag("drawer-multiselect-toggle"),
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.textButtonColors(
                                            containerColor = colors.tintedPanel,
                                            contentColor = colors.indigo,
                                        ),
                                    ) {
                                        Text("☑ 多选整理", fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                OutlinedTextField(searchQuery, drawerVm::search, Modifier.weight(1f).heightIn(min = 48.dp), singleLine = true,
                                    shape = RoundedCornerShape(13.dp), textStyle = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                    placeholder = { Text("搜索标题、正文关键词…", fontSize = 11.sp) })
                                TextButton(onClick = { drawerVm.search("") }, modifier = Modifier.size(48.dp)) { Text("清", fontSize = 12.sp) }
                            }
                            if (searchQuery.isBlank()) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text("本地历史 · 长按可整理", Modifier.weight(1f), fontSize = 9.sp,
                                        lineHeight = 13.sp, color = colors.mutedInk)
                                    OrbisFolderMenu(folders, selectedFolderId, drawerVm::selectFolder,
                                        onCreate = { showCreateFolderDialog = true },
                                        onRename = { folderToRename = it }, onDelete = { folderToDelete = it })
                                }
                            } else Text(when {
                                searchBusy -> "正在本机搜索…"
                                searchError != null -> searchError!!
                                searchQuery.isNotBlank() -> "本 AI 全部文件夹 · ${searchResults.size} 个匹配会话（最多 50 条）"
                                else -> "本 AI 的本地搜索结果"
                            }, fontSize = 9.sp, lineHeight = 13.sp, color = colors.mutedInk)
                            if (searchError != null) TextButton(onClick = { navController.navigate(Screen.MessageSearch) }) { Text("打开完整搜索") }
                        }
                    },
                )
                if (batchSelection.active) {
                    ConversationBatchActionBar(
                        selected = batchSelection.selectedList,
                        busy = batchBusy,
                        onMoveToFolder = openBatchMoveToFolder,
                        onMoveToAssistant = openBatchMoveToAssistant,
                        onPinAction = triggerBatchPin,
                        onRegenerateTitles = triggerBatchRegenerateTitles,
                        onDelete = openBatchDeleteConfirm,
                        onMergeSelected = openBatchMerge,
                    )
                }
                    },
                )
            } else {
            DrawerActions(navController = navController, compact = compactLayout)

            // Keep the existing assistant-scoped folder filter and its CRUD actions.
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.weight(1f)) {
                    FolderBar(
                        folders = folders,
                        selectedFolderId = selectedFolderId,
                        onSelect = { drawerVm.selectFolder(it) },
                        onCreate = { showCreateFolderDialog = true },
                        onRename = { folderToRename = it },
                        onDelete = { folderToDelete = it },
                    )
                }
                if (!batchSelection.active) {
                    TextButton(
                        onClick = { batchSelection = batchSelection.enter() },
                        modifier = Modifier.heightIn(min = 36.dp).testTag("drawer-multiselect-toggle"),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) { Text("多选", fontSize = 12.sp) }
                }
            }
            if (batchSelection.active) {
                ConversationBatchHeaderBar(
                    selectedCount = batchSelection.count,
                    allVisibleSelected = batchSelection.isAllVisibleSelected(visibleConversations),
                    hasVisibleItems = visibleConversations.isNotEmpty(),
                    busy = batchBusy,
                    onToggleSelectAll = { batchSelection = batchSelection.toggleSelectAll(visibleConversations) },
                    onExit = { batchSelection = batchSelection.exit() },
                )
            }

            // Same paged data, date/pinned sections, saved scroll and conversation callbacks.
            ConversationList(
                current = current,
                conversations = conversations,
                conversationJobs = conversationJobs.keys,
                listState = conversationListState,
                modifier = Modifier.fillMaxWidth().weight(1f),
                onClick = { navigateToChatPage(navController, it.id) },
                onRegenerateTitle = { vm.generateTitle(it, true) },
                onDelete = {
                    scope.launch {
                        vm.deleteConversation(it).join()
                        conversations.refresh()
                        if (it.id == current.id) navigateToChatPage(navController)
                    }
                },
                onPin = { vm.updatePinnedStatus(it) },
                onMoveToAssistant = {
                    batchMoveAssistantTargets = emptyList()
                    conversationToMove = it
                    showMoveToAssistantSheet = true
                },
                onMoveToFolder = {
                    batchMoveFolderTargets = emptyList()
                    conversationToMoveFolder = it
                    showMoveToFolderSheet = true
                },
                onMergeWith = beginMergeFromSingle,
                selectionMode = batchSelection.active,
                selectedIds = batchSelection.selectedIds,
                onToggleSelect = { batchSelection = batchSelection.toggle(it) },
                onEnterSelectionMode = { batchSelection = batchSelection.enter(it) },
            )
            if (batchSelection.active) {
                ConversationBatchActionBar(
                    selected = batchSelection.selectedList,
                    busy = batchBusy,
                    onMoveToFolder = openBatchMoveToFolder,
                    onMoveToAssistant = openBatchMoveToAssistant,
                    onPinAction = triggerBatchPin,
                    onRegenerateTitles = triggerBatchRegenerateTitles,
                    onDelete = openBatchDeleteConfirm,
                    onMergeSelected = openBatchMerge,
                )
            }
            }

            if (!BuildConfig.ORBIS_ENABLED) Surface(
                color = colors.sand,
                contentColor = colors.onSand,
                shape = RoundedCornerShape(22.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(Modifier.fillMaxWidth().padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    DrawerAction(
                        icon = HugeIcons.Sun01,
                        label = "外观",
                        compact = compactLayout,
                        modifier = Modifier.weight(1f),
                        onClick = {
                            navController.navigate(Screen.SettingPreferencesTheme)
                        },
                    )
                    DrawerAction(
                        icon = HugeIcons.Bookshelf01,
                        label = "请求日志",
                        compact = compactLayout,
                        modifier = Modifier.weight(1f),
                        onClick = { navController.navigate(Screen.Log) },
                    )
                    DrawerAction(
                        icon = HugeIcons.Settings03,
                        label = stringResource(R.string.settings),
                        compact = compactLayout,
                        modifier = Modifier.weight(1f),
                        onClick = { navController.navigate(Screen.Setting) },
                    )
                }
            }
        }
        } }
    }

    conversationToRename?.let { target ->
        AlertDialog(onDismissRequest = { if (!renaming) conversationToRename = null }, title = { Text("重命名窗口") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(renameText, { renameText = it; renameError = null }, singleLine = true,
                    label = { Text("窗口名称 · 1–60 个字符") }, isError = renameError != null,
                    enabled = !renaming, modifier = Modifier.fillMaxWidth())
                renameError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Text("只改名称，不改聊天内容、身份或附件。", style = MaterialTheme.typography.bodySmall)
            } },
            confirmButton = { TextButton(enabled = !renaming, onClick = {
                val title = runCatching { normalizeConversationTitle(renameText) }.getOrElse {
                    renameError = "窗口名称需要 1–60 个可见字符"; return@TextButton
                }
                renaming = true
                scope.launch {
                    try {
                        if (drawerVm.renameConversation(target.id, title)) {
                            conversationToRename = null; conversations.refresh()
                            drawerVm.refreshSearch()
                        } else renameError = "此窗口尚未保存或已不存在，请先完成一条消息后重试。"
                    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled
                    } catch (_: Exception) { renameError = "名称未保存，请重试；聊天内容未改动。"
                    } finally { renaming = false }
                }
            }) { Text(if (renaming) "保存中…" else "保存") } },
            dismissButton = { TextButton(enabled = !renaming, onClick = { conversationToRename = null }) { Text("取消") } },
        )
    }

    // Secondary access only: no assistant/configuration is deleted, merged or silently selected.
    if (showSavedProfiles) {
        ModalBottomSheet(
            onDismissRequest = { showSavedProfiles = false },
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
            ),
            containerColor = colors.panel,
            contentColor = colors.ink,
        ) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("已有配置与备份", style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                Text("日常在当前配置下开启多个会话；已有配置与记录仍然保留。",
                    style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
            AssistantPicker(
                settings = settings,
                onUpdateSettings = {
                    val updateJob = vm.updateSettings(it)
                    scope.launch {
                        updateJob.join()
                        val id = if (context.readBooleanPreference("create_new_conversation_on_start", true)) {
                            Uuid.random()
                        } else {
                            repo.getConversationsOfAssistant(it.assistantId)
                                .first()
                                .firstOrNull()
                                ?.id ?: Uuid.random()
                        }
                        navigateToChatPage(navigator = navController, chatId = id)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                onClickSetting = {
                    val currentAssistantId = settings.assistantId
                    navController.navigate(Screen.AssistantDetail(id = currentAssistantId.toString()))
                }
            )

                TextButton(
                    onClick = { showSavedProfiles = false; navController.navigate(Screen.Assistant) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("管理已有配置") }
                TextButton(
                    onClick = { showSavedProfiles = false; navController.navigate(Screen.Backup) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("备份、恢复与导入") }
                BackupReminderCard(
                    settings = settings,
                    onClick = { showSavedProfiles = false; navController.navigate(Screen.Backup) },
                )
            }
        }
    }

    // 昵称编辑对话框
    nicknameEditState.EditStateContent { nickname, onUpdate ->
        AlertDialog(
            onDismissRequest = {
                nicknameEditState.dismiss()
            },
            title = {
                Text(stringResource(R.string.chat_page_edit_nickname))
            },
            text = {
                OutlinedTextField(
                    value = nickname,
                    onValueChange = onUpdate,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.chat_page_nickname_placeholder)) }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        nicknameEditState.confirm()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        nicknameEditState.dismiss()
                    }
                ) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }

    // 移动到文件夹 Bottom Sheet（同时支持单条与批量）
    if (showMoveToFolderSheet) {
        val isBatchMove = batchMoveFolderTargets.isNotEmpty()
        val doMove: (Uuid?, String?) -> Unit = { folderId, folderName ->
            if (isBatchMove) {
                val targets = batchMoveFolderTargets
                if (!batchBusy) {
                    batchBusy = true
                    scope.launch {
                        try {
                            val result = drawerVm.moveConversationsToFolderBatch(targets.map { it.id }, folderId)
                            folderSheetState.hide()
                            showMoveToFolderSheet = false
                            batchMoveFolderTargets = emptyList()
                            conversations.refresh()
                            drawerVm.refreshSearch()
                            if (result.failedIds.isEmpty()) {
                                batchSelection = batchSelection.exit()
                                val destLabel = folderName?.let { "「$it」" } ?: "未归类"
                                toaster.show("已将 ${result.movedIds.size} 个会话移动到$destLabel", type = ToastType.Success)
                            } else {
                                batchSelection = batchSelection.retainOnly(result.failedIds.toSet())
                                toaster.show(
                                    "已移动 ${result.movedIds.size} 个，${result.failedIds.size} 个未移动：${result.lastError ?: "请重试"}",
                                    type = ToastType.Warning,
                                )
                            }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } finally {
                            batchBusy = false
                        }
                    }
                }
            } else {
                conversationToMoveFolder?.let { conversation ->
                    drawerVm.moveConversationToFolder(conversation.id, folderId)
                    scope.launch {
                        folderSheetState.hide()
                        showMoveToFolderSheet = false
                        conversationToMoveFolder = null
                        conversations.refresh()
                        drawerVm.refreshSearch()
                    }
                }
            }
        }
        ModalBottomSheet(
            onDismissRequest = {
                showMoveToFolderSheet = false
                conversationToMoveFolder = null
                batchMoveFolderTargets = emptyList()
            },
            sheetState = folderSheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (isBatchMove) "将 ${batchMoveFolderTargets.size} 个会话移动到文件夹"
                            else stringResource(R.string.chat_page_move_to_folder),
                        style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { showCreateFolderDialog = true }) {
                        Text("+ 新建文件夹")
                    }
                }

                // 移出文件夹（未归类）
                Surface(
                    onClick = { doMove(null, null) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                    color = if (!isBatchMove && conversationToMoveFolder?.folderId == null) {
                        MaterialTheme.colorScheme.surfaceVariant
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Icon(HugeIcons.Folder01, null)
                        Text(
                            text = stringResource(R.string.chat_page_remove_from_folder),
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(folders) { folder ->
                        val isCurrent = !isBatchMove && folder.id == conversationToMoveFolder?.folderId
                        Surface(
                            onClick = { doMove(folder.id, folder.name) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.medium,
                            color = if (isCurrent) {
                                MaterialTheme.colorScheme.surfaceVariant
                            } else {
                                MaterialTheme.colorScheme.surface
                            },
                            tonalElevation = if (isCurrent) 2.dp else 0.dp
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(HugeIcons.Folder01, null)
                                Text(
                                    text = folder.name,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // 新建文件夹对话框
    if (showCreateFolderDialog) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreateFolderDialog = false },
            title = { Text(stringResource(R.string.chat_page_create_folder)) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.chat_page_folder_name)) }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        drawerVm.createFolder(name)
                        showCreateFolderDialog = false
                    },
                    enabled = name.isNotBlank()
                ) { Text(stringResource(R.string.chat_page_save)) }
            },
            dismissButton = {
                TextButton(onClick = { showCreateFolderDialog = false }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }

    // 重命名文件夹对话框
    folderToRename?.let { folder ->
        var name by remember(folder.id) { mutableStateOf(folder.name) }
        AlertDialog(
            onDismissRequest = { folderToRename = null },
            title = { Text(stringResource(R.string.chat_page_rename_folder)) },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        drawerVm.renameFolder(folder.id, name)
                        folderToRename = null
                    },
                    enabled = name.isNotBlank()
                ) { Text(stringResource(R.string.chat_page_save)) }
            },
            dismissButton = {
                TextButton(onClick = { folderToRename = null }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }

    // 删除文件夹确认
    folderToDelete?.let { folder ->
        AlertDialog(
            onDismissRequest = { folderToDelete = null },
            title = { Text(stringResource(R.string.chat_page_delete_folder)) },
            text = { Text(stringResource(R.string.chat_page_delete_folder_confirm, folder.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (drawerVm.deleteFolder(folder.id)) {
                            folderToDelete = null
                            conversations.refresh()
                        } else {
                            toaster.show(context.getString(R.string.chat_page_delete_folder_generating), type = ToastType.Warning)
                        }
                    }
                ) { Text(stringResource(R.string.chat_page_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { folderToDelete = null }) {
                    Text(stringResource(R.string.chat_page_cancel))
                }
            }
        )
    }

    // 移动到助手 Bottom Sheet（同时支持单条与批量）
    if (showMoveToAssistantSheet) {
        val isBatchMove = batchMoveAssistantTargets.isNotEmpty()
        ModalBottomSheet(
            onDismissRequest = {
                showMoveToAssistantSheet = false
                conversationToMove = null
                batchMoveAssistantTargets = emptyList()
            },
            sheetState = bottomSheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 400.dp)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = if (isBatchMove) "将 ${batchMoveAssistantTargets.size} 个会话移至助手"
                        else stringResource(R.string.chat_page_move_to_assistant),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(bottom = 8.dp)
                )

                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(settings.assistants) { assistant ->
                        AssistantItem(
                            assistant = assistant,
                            isCurrentAssistant = !isBatchMove && assistant.id == conversationToMove?.assistantId,
                            onClick = {
                                if (isBatchMove) {
                                    val targets = batchMoveAssistantTargets
                                    if (!batchBusy) {
                                        batchBusy = true
                                        scope.launch {
                                            try {
                                                val result = vm.moveConversationsToAssistantBatch(
                                                    conversations = targets,
                                                    targetAssistantId = assistant.id,
                                                    currentConversationId = current.id,
                                                )
                                                bottomSheetState.hide()
                                                showMoveToAssistantSheet = false
                                                batchMoveAssistantTargets = emptyList()
                                                conversations.refresh()
                                                drawerVm.refreshSearch()
                                                val name = assistant.name.ifBlank { "所选助手" }
                                                if (result.failedIds.isEmpty()) {
                                                    batchSelection = batchSelection.exit()
                                                    toaster.show("已将 ${result.movedIds.size} 个会话移至「$name」", type = ToastType.Success)
                                                } else {
                                                    batchSelection = batchSelection.retainOnly(result.failedIds.toSet())
                                                    toaster.show(
                                                        "已移动 ${result.movedIds.size} 个，${result.failedIds.size} 个未移动：${result.lastError ?: "请稍后重试"}",
                                                        type = ToastType.Warning,
                                                    )
                                                }
                                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                                throw cancelled
                                            } finally {
                                                batchBusy = false
                                            }
                                        }
                                    }
                                } else {
                                    conversationToMove?.let { conversation ->
                                        vm.moveConversationToAssistant(conversation, assistant.id)
                                        scope.launch {
                                            bottomSheetState.hide()
                                            showMoveToAssistantSheet = false
                                            conversationToMove = null
                                        }
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    // 批量删除确认对话框
    if (batchDeleteConfirmTargets.isNotEmpty()) {
        val plan = planBatchDelete(batchDeleteConfirmTargets, conversationJobs.keys)
        AlertDialog(
            onDismissRequest = { if (!batchBusy) batchDeleteConfirmTargets = emptyList() },
            title = { Text("删除已选的 ${batchDeleteConfirmTargets.size} 个会话？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (plan.deletable.isNotEmpty()) {
                        Text("将永久删除 ${plan.deletable.size} 个会话及其本机消息记录，操作无法撤销。")
                    } else {
                        Text("所选会话均正在生成回复，请待生成完成后再删除。")
                    }
                    if (plan.skippedGenerating.isNotEmpty()) {
                        Text(
                            "其中 ${plan.skippedGenerating.size} 个会话正在生成中，已自动跳过，不会被删除。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !batchBusy && plan.deletable.isNotEmpty(),
                    onClick = {
                        val targets = batchDeleteConfirmTargets
                        batchBusy = true
                        scope.launch {
                            try {
                                val result = vm.deleteConversationsBatch(targets, conversationJobs.keys, current.id)
                                batchDeleteConfirmTargets = emptyList()
                                conversations.refresh()
                                drawerVm.refreshSearch()
                                val remaining = (result.failedIds + result.skippedGeneratingIds).toSet()
                                batchSelection = if (remaining.isEmpty()) batchSelection.exit()
                                    else batchSelection.retainOnly(remaining)
                                if (result.deletedCurrentConversation) {
                                    navigateToChatPage(navController)
                                }
                                val msg = buildString {
                                    append("已删除 ${result.deletedIds.size} 个会话")
                                    if (result.skippedGeneratingIds.isNotEmpty()) append("，跳过 ${result.skippedGeneratingIds.size} 个生成中会话")
                                    if (result.failedIds.isNotEmpty()) append("，${result.failedIds.size} 个删除失败")
                                }
                                toaster.show(
                                    msg,
                                    type = if (result.failedIds.isEmpty()) ToastType.Success else ToastType.Warning,
                                )
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } finally {
                                batchBusy = false
                            }
                        }
                    },
                ) {
                    Text(
                        text = if (batchBusy) "删除中…" else "确认删除",
                        color = if (!batchBusy && plan.deletable.isNotEmpty()) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !batchBusy,
                    onClick = { batchDeleteConfirmTargets = emptyList() },
                ) { Text(stringResource(R.string.chat_page_cancel)) }
            },
        )
    }

    // 窗口合并 Step 1：长按单窗时选择第二个目标窗口
    mergeAnchorForPicker?.let { anchor ->
        OrbisMergeTargetPickerDialog(
            anchor = anchor,
            candidates = mergePickerCandidates,
            loading = mergePickerLoading,
            onSelect = { chosen ->
                mergeAnchorForPicker = null
                mergeError = null
                mergePair = anchor to chosen
            },
            onDismiss = { mergeAnchorForPicker = null },
        )
    }

    // 窗口合并 Step 2：确认主窗 / 被合并窗、哨兵停用与可选主窗纯记录备份
    mergePair?.let { (initialPrimary, initialSecondary) ->
        OrbisConversationMergeDialog(
            initialPrimary = initialPrimary,
            initialSecondary = initialSecondary,
            inspectWindow = vm::inspectConversationForMerge,
            inspectSharedPrefixCount = vm::inspectSharedForkPrefixCount,
            merging = mergeBusy,
            errorMessage = mergeError,
            onClearError = { mergeError = null },
            onConfirmMerge = { primary, secondary, stopSentinels, backupPrimary, onlyNewBranch ->
                if (mergeBusy) return@OrbisConversationMergeDialog
                mergeBusy = true
                mergeError = null
                scope.launch {
                    try {
                        val result = vm.mergeConversations(
                            primaryId = primary.id,
                            secondaryId = secondary.id,
                            assistantId = primary.assistantId,
                            stopSecondarySentinels = stopSentinels,
                            backupPrimaryHistoryOnly = backupPrimary,
                            onlyNewBranchMessages = onlyNewBranch,
                        ).getOrThrow()
                        mergePair = null
                        batchSelection = batchSelection.exit()
                        conversations.refresh()
                        drawerVm.refreshSearch()
                        onClose?.invoke()
                        if (current.id != result.primaryConversation.id) {
                            navigateToChatPage(navController, result.primaryConversation.id)
                        }
                        val toastText = buildString {
                            append("已合并 ${result.addedNodeCount} 条记录到主窗")
                            if (result.skippedSharedPrefixCount > 0) {
                                append("（已跳过 ${result.skippedSharedPrefixCount} 条分支共同前文）")
                            }
                            if (result.insertedBeforePrimarySummaryCount > 0) {
                                append("（其中 ${result.insertedBeforePrimarySummaryCount} 条早于摘要并入摘要前）")
                            }
                            if (result.stoppedSentinelCount > 0) {
                                append("，已停用原窗 ${result.stoppedSentinelCount} 条哨兵")
                            }
                            if (result.backupConversationId != null) {
                                append("，已留主窗纯记录备份")
                            }
                        }
                        toaster.show(toastText, type = ToastType.Success)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        mergeError = error.message ?: "窗口合并失败，请稍后重试。"
                    } finally {
                        mergeBusy = false
                    }
                }
            },
            onDismiss = {
                if (!mergeBusy) {
                    mergePair = null
                    mergeError = null
                }
            },
        )
    }
}


@Composable
private fun DrawerActions(navController: Navigator, compact: Boolean) {
    val colors = OrbisTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!compact) {
            Surface(
                onClick = { navController.navigate(Screen.MessageSearch) },
                shape = RoundedCornerShape(18.dp),
                color = colors.raisedPanel,
                contentColor = colors.mutedInk,
                border = BorderStroke(1.dp, colors.border),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(HugeIcons.Search01, null, modifier = Modifier.size(20.dp))
                    Text("搜索聊天标题、正文关键词", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (compact) {
                IconButton(
                    onClick = { navController.navigate(Screen.MessageSearch) },
                    modifier = Modifier.size(48.dp),
                ) { Icon(HugeIcons.Search01, "搜索聊天标题、正文关键词") }
            }
            Button(
                onClick = { navigateToChatPage(navController) },
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = colors.accent, contentColor = colors.onAccent),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
            ) {
                Icon(HugeIcons.Add01, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("新建会话", style = MaterialTheme.typography.labelLarge)
            }
            if (compact) {
                IconButton(onClick = { navController.navigate(Screen.History) }, modifier = Modifier.size(48.dp)) {
                    Icon(HugeIcons.TransactionHistory, "聊天历史")
                }
            } else {
                TextButton(onClick = { navController.navigate(Screen.History) },
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(HugeIcons.TransactionHistory, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("历史")
                }
            }
        }
    }
}

@Composable
private fun DrawerAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val colors = OrbisTheme.colors
    Surface(
        onClick = onClick,
        modifier = modifier.heightIn(min = if (compact) 48.dp else 64.dp)
            .semantics { if (compact) contentDescription = label },
        color = Color.Transparent,
        contentColor = colors.onSand,
        shape = RoundedCornerShape(18.dp),
    ) {
        Tooltip(tooltip = { Text(label) }) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(icon, null, modifier = Modifier.size(22.dp))
                if (!compact) Text(label, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun OrbisFolderMenu(
    folders: List<Folder>,
    selectedFolderId: Uuid?,
    onSelect: (Uuid?) -> Unit,
    onCreate: () -> Unit,
    onRename: (Folder) -> Unit,
    onDelete: (Folder) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = folders.firstOrNull { it.id == selectedFolderId }
    Box {
        TextButton(onClick = { expanded = true }, modifier = Modifier.heightIn(min = 48.dp).widthIn(max = 180.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)) {
            Text("分组：${selected?.name ?: "未归类"} ⌄", fontSize = 10.sp, lineHeight = 14.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text("未归类", fontSize = 12.sp) }, onClick = {
                expanded = false; onSelect(null)
            })
            folders.forEach { folder ->
                DropdownMenuItem(text = { Text(folder.name, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Icon(HugeIcons.Folder01, null, Modifier.size(18.dp)) }, onClick = {
                        expanded = false; onSelect(folder.id)
                    })
            }
            HorizontalDivider(color = OrbisTheme.colors.border)
            DropdownMenuItem(text = { Text("新建分组", fontSize = 12.sp) },
                leadingIcon = { Icon(HugeIcons.FolderAdd, null, Modifier.size(18.dp)) }, onClick = {
                    expanded = false; onCreate()
                })
            if (selected != null) {
                DropdownMenuItem(text = { Text("重命名当前分组", fontSize = 12.sp) }, onClick = {
                    expanded = false; onRename(selected)
                })
                DropdownMenuItem(text = { Text("删除当前分组", fontSize = 12.sp) }, onClick = {
                    expanded = false; onDelete(selected)
                })
            }
        }
    }
}

@Composable
private fun FolderBar(
    folders: List<Folder>,
    selectedFolderId: Uuid?,
    onSelect: (Uuid?) -> Unit,
    onCreate: () -> Unit,
    onRename: (Folder) -> Unit,
    onDelete: (Folder) -> Unit,
) {
    LazyRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        item {
            FolderChip(
                label = stringResource(R.string.chat_page_folder_default),
                selected = selectedFolderId == null,
                onClick = { onSelect(null) },
                onLongClick = {},
            )
        }
        items(folders) { folder ->
            var menuExpanded by remember { mutableStateOf(false) }
            Box {
                FolderChip(
                    label = folder.name,
                    icon = HugeIcons.Folder01,
                    selected = selectedFolderId == folder.id,
                    onClick = { onSelect(folder.id) },
                    onLongClick = { menuExpanded = true },
                )
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_page_rename)) },
                        leadingIcon = { Icon(HugeIcons.PencilEdit01, null) },
                        onClick = {
                            onRename(folder)
                            menuExpanded = false
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_page_delete)) },
                        leadingIcon = { Icon(HugeIcons.Delete01, null) },
                        onClick = {
                            onDelete(folder)
                            menuExpanded = false
                        }
                    )
                }
            }
        }
        item {
            FolderChip(
                label = stringResource(R.string.chat_page_folder_add),
                icon = HugeIcons.FolderAdd,
                selected = false,
                onClick = onCreate,
                onLongClick = {},
            )
        }
    }
}

@Composable
private fun FolderChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    icon: ImageVector? = null,
) {
    Surface(
        shape = CircleShape,
        color = if (selected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (icon != null) {
                Icon(icon, null, modifier = Modifier.size(14.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AssistantItem(
    assistant: Assistant,
    isCurrentAssistant: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = if (isCurrentAssistant) {
            MaterialTheme.colorScheme.surfaceVariant
        } else {
            MaterialTheme.colorScheme.surface
        },
        tonalElevation = if (isCurrentAssistant) 2.dp else 0.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            UIAvatar(
                name = assistant.name,
                value = assistant.avatar,
                onUpdate = {},
                modifier = Modifier.size(40.dp),
            )
            Column(
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = assistant.name.ifBlank { stringResource(R.string.assistant_page_default_assistant) },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (isCurrentAssistant) {
                    Text(
                        text = stringResource(R.string.assistant_page_current_assistant),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
