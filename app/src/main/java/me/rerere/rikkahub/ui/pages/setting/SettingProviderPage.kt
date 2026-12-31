package me.rerere.rikkahub.ui.pages.setting

import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowDownDouble
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.ArrowUpDouble
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.DragDropHorizontal
import me.rerere.hugeicons.stroke.Image02
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Search01
import me.rerere.hugeicons.stroke.Sorting01
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import me.rerere.rikkahub.ui.pages.setting.OrbisSettingsTopBar as LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import me.rerere.rikkahub.ui.pages.setting.OrbisSettingsScaffold as Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import io.github.g00fy2.quickie.QRResult
import io.github.g00fy2.quickie.ScanQRCode
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.AutoAIIcon
import me.rerere.rikkahub.ui.components.ui.Tag
import me.rerere.rikkahub.ui.components.ui.TagType
import me.rerere.rikkahub.ui.components.ui.decodeProviderSetting
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.setting.components.AddProviderButton
import me.rerere.rikkahub.ui.pages.setting.components.ModelConnectionSortOrder
import me.rerere.rikkahub.ui.pages.setting.components.filterVisibleModelConnections
import me.rerere.rikkahub.ui.pages.setting.components.moveVisibleModelConnectionBy
import me.rerere.rikkahub.ui.pages.setting.components.moveVisibleModelConnectionToBottom
import me.rerere.rikkahub.ui.pages.setting.components.moveVisibleModelConnectionToTop
import me.rerere.rikkahub.ui.pages.setting.components.orbisVisibleModelConnections
import me.rerere.rikkahub.ui.pages.setting.components.reorderVisibleModelConnections
import me.rerere.rikkahub.ui.pages.setting.components.sortVisibleModelConnections
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.ImageUtils
import org.koin.androidx.compose.koinViewModel
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlin.uuid.Uuid
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

@Composable
fun SettingProviderPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val navController = LocalNavController.current
    val toaster = LocalToaster.current
    val haptic = LocalHapticFeedback.current
    val store = org.koin.compose.koinInject<me.rerere.rikkahub.data.datastore.SettingsStore>()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val visibleProviders = remember(settings.providers) {
        orbisVisibleModelConnections(settings.providers)
    }

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var reorderMode by rememberSaveable { mutableStateOf(false) }
    var showSortMenu by remember { mutableStateOf(false) }
    var showDiagnosticsDialog by remember { mutableStateOf(false) }
    var dragOrder by remember { mutableStateOf<List<ProviderSetting>>(emptyList()) }
    var isDraggingList by remember { mutableStateOf(false) }

    LaunchedEffect(visibleProviders.size) {
        if (visibleProviders.size < 2 && reorderMode) {
            reorderMode = false
        }
    }
    LaunchedEffect(visibleProviders, isDraggingList) {
        if (!isDraggingList) {
            dragOrder = visibleProviders
        }
    }

    val effectiveVisible = if (isDraggingList && dragOrder.isNotEmpty()) dragOrder else visibleProviders
    val displayedProviders = remember(effectiveVisible, searchQuery, reorderMode) {
        if (reorderMode) effectiveVisible else filterVisibleModelConnections(effectiveVisible, searchQuery)
    }
    val globalIndexById = remember(effectiveVisible) {
        effectiveVisible.mapIndexed { index, provider -> provider.id to index }.toMap()
    }

    val lazyListState = rememberLazyListState()
    val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
        if (!reorderMode) return@rememberReorderableLazyListState
        val fromId = from.key as? Uuid ?: return@rememberReorderableLazyListState
        val toId = to.key as? Uuid ?: return@rememberReorderableLazyListState
        val current = if (dragOrder.isNotEmpty()) dragOrder else visibleProviders
        val fromIdx = current.indexOfFirst { it.id == fromId }
        val toIdx = current.indexOfFirst { it.id == toId }
        if (fromIdx >= 0 && toIdx >= 0 && fromIdx != toIdx) {
            dragOrder = current.toMutableList().apply {
                add(toIdx, removeAt(fromIdx))
            }
        }
    }

    fun persistOrder(
        toastMessage: String? = null,
        scrollToTop: Boolean = false,
        onFinished: () -> Unit = {},
        transform: (Settings) -> Settings,
    ) {
        scope.launch {
            try {
                withContext(NonCancellable) {
                    store.update { current ->
                        check(!current.init)
                        transform(current)
                    }
                }
                if (scrollToTop) {
                    lazyListState.animateScrollToItem(0)
                }
                if (!toastMessage.isNullOrBlank()) {
                    toaster.show(toastMessage, type = ToastType.Success)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                toaster.show("未能保存连接顺序，请重试。", type = ToastType.Error)
            } finally {
                onFinished()
            }
        }
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text("模型连接") },
                subtitle = { Text("已有连接与自定义接口") },
                navigationIcon = { BackButton() },
                actions = {
                    TextButton(onClick = { showDiagnosticsDialog = true }) {
                        Text("诊断")
                    }
                    // Import remains explicit; hidden presets are never removed from storage.
                    ImportProviderButton { imported ->
                        scope.launch {
                            try {
                                withContext(NonCancellable) {
                                    store.update { current ->
                                        check(!current.init)
                                        current.copy(providers = listOf(imported.copyProvider(Uuid.random())) + current.providers)
                                    }
                                }
                                toaster.show("连接已导入；尚未测试接口。", type = ToastType.Success)
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                toaster.show("未能确认导入连接已保存，请检查后重试。", type = ToastType.Error)
                            }
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            state = lazyListState,
            modifier = Modifier.fillMaxSize().padding(innerPadding)
                .consumeWindowInsets(innerPadding).imePadding().testTag("orbis-model-connections"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(if (reorderMode) 8.dp else 12.dp),
        ) {
            if (!reorderMode) {
                item("add") {
                    AddProviderButton(Modifier.fillMaxWidth())
                }
            }
            if (!reorderMode && (visibleProviders.size >= 2 || searchQuery.isNotEmpty())) {
                item("search") {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("orbis-model-connections-search"),
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        placeholder = { Text("搜索连接名称、模型或地址…") },
                        leadingIcon = {
                            Icon(
                                imageVector = HugeIcons.Search01,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(
                                        imageVector = HugeIcons.Cancel01,
                                        contentDescription = "清除搜索",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        },
                    )
                }
            }
            item("heading") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val headingText = if (!reorderMode && searchQuery.isNotBlank()) {
                            "匹配 ${displayedProviders.size} / ${visibleProviders.size}"
                        } else {
                            "已有连接 · ${visibleProviders.size}"
                        }
                        Text(
                            text = headingText,
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (visibleProviders.size >= 2) {
                            Box {
                                OutlinedButton(
                                    onClick = { showSortMenu = true },
                                    modifier = Modifier
                                        .height(34.dp)
                                        .testTag("orbis-model-connections-sort-menu"),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    shape = RoundedCornerShape(999.dp),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.Sorting01,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("排序", style = MaterialTheme.typography.labelMedium)
                                }
                                DropdownMenu(
                                    expanded = showSortMenu,
                                    onDismissRequest = { showSortMenu = false },
                                ) {
                                    ModelConnectionSortOrder.entries.forEach { order ->
                                        DropdownMenuItem(
                                            text = { Text(order.label) },
                                            onClick = {
                                                showSortMenu = false
                                                persistOrder(
                                                    toastMessage = "已按「${order.label}」排序",
                                                    scrollToTop = true,
                                                ) { current ->
                                                    current.sortVisibleModelConnections(order)
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                            if (reorderMode) {
                                Button(
                                    onClick = { reorderMode = false },
                                    modifier = Modifier
                                        .height(34.dp)
                                        .testTag("orbis-model-connections-reorder-toggle"),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                    shape = RoundedCornerShape(999.dp),
                                ) {
                                    Text("完成", style = MaterialTheme.typography.labelMedium)
                                }
                            } else {
                                OutlinedButton(
                                    onClick = {
                                        searchQuery = ""
                                        dragOrder = visibleProviders
                                        reorderMode = true
                                    },
                                    modifier = Modifier
                                        .height(34.dp)
                                        .testTag("orbis-model-connections-reorder-toggle"),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                    shape = RoundedCornerShape(999.dp),
                                ) {
                                    Text("手动排序", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    }
                    if (reorderMode) {
                        Text(
                            "拖动右侧手柄调整顺序，或点置顶/置底快速移动；聊天选模型也会同步此顺序。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            "只显示你添加或调整过的连接。未配置的品牌预置已收起，原有数据没有删除。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "保存连接后，再获取或手动添加模型；启用开关不表示接口已经验证可用。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (visibleProviders.isEmpty()) item("empty") {
                Text("还没有自定义连接。点上方按钮，填写自己的服务地址和 API Key。")
            } else if (displayedProviders.isEmpty()) item("empty-search") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "没有找到匹配「${searchQuery.trim()}」的连接。",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = { searchQuery = "" }) {
                        Text("清除搜索")
                    }
                }
            }
            itemsIndexed(displayedProviders, key = { _, provider -> provider.id }) { _, provider ->
                val globalIndex = globalIndexById[provider.id] ?: -1
                val canMoveUp = globalIndex > 0
                val canMoveDown = globalIndex in 0 until (effectiveVisible.size - 1)
                if (reorderMode) {
                    ReorderableItem(
                        state = reorderableState,
                        key = provider.id,
                    ) { isDragging ->
                        ProviderItem(
                            provider = provider,
                            modifier = Modifier
                                .fillMaxWidth()
                                .scale(if (isDragging) 0.97f else 1f),
                            compact = true,
                            orderNumber = if (globalIndex >= 0) globalIndex + 1 else null,
                            dragHandle = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(
                                        onClick = {
                                            persistOrder(toastMessage = "已将「${provider.name}」置顶") { current ->
                                                current.moveVisibleModelConnectionToTop(provider.id)
                                            }
                                        },
                                        enabled = canMoveUp,
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.ArrowUpDouble,
                                            contentDescription = "置顶到最前",
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                    IconButton(
                                        onClick = {
                                            persistOrder(toastMessage = "已将「${provider.name}」移到最后") { current ->
                                                current.moveVisibleModelConnectionToBottom(provider.id)
                                            }
                                        },
                                        enabled = canMoveDown,
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.ArrowDownDouble,
                                            contentDescription = "移到最后",
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                    IconButton(
                                        onClick = {},
                                        modifier = Modifier
                                            .size(36.dp)
                                            .draggableHandle(
                                                onDragStarted = {
                                                    dragOrder = visibleProviders
                                                    isDraggingList = true
                                                    haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                                },
                                                onDragStopped = {
                                                    haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                                    val orderedIds = dragOrder.map { it.id }
                                                    persistOrder(
                                                        onFinished = { isDraggingList = false },
                                                    ) { current ->
                                                        current.reorderVisibleModelConnections(orderedIds)
                                                    }
                                                },
                                            ),
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.DragDropHorizontal,
                                            contentDescription = "拖动排序",
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            },
                            onClick = {},
                        )
                    }
                } else {
                    var itemMenuExpanded by remember(provider.id) { mutableStateOf(false) }
                    ProviderItem(
                        provider = provider,
                        modifier = Modifier.fillMaxWidth(),
                        dragHandle = {
                            if (visibleProviders.size >= 2) {
                                Box {
                                    IconButton(
                                        onClick = { itemMenuExpanded = true },
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            imageVector = HugeIcons.MoreVertical,
                                            contentDescription = "调整顺序",
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = itemMenuExpanded,
                                        onDismissRequest = { itemMenuExpanded = false },
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("置顶到最前") },
                                            leadingIcon = {
                                                Icon(HugeIcons.ArrowUpDouble, null, Modifier.size(18.dp))
                                            },
                                            enabled = canMoveUp,
                                            onClick = {
                                                itemMenuExpanded = false
                                                persistOrder(toastMessage = "已将「${provider.name}」置顶") { current ->
                                                    current.moveVisibleModelConnectionToTop(provider.id)
                                                }
                                            },
                                        )
                                        if (searchQuery.isBlank()) {
                                            DropdownMenuItem(
                                                text = { Text("上移一位") },
                                                leadingIcon = {
                                                    Icon(HugeIcons.ArrowUp01, null, Modifier.size(18.dp))
                                                },
                                                enabled = canMoveUp,
                                                onClick = {
                                                    itemMenuExpanded = false
                                                    persistOrder { current ->
                                                        current.moveVisibleModelConnectionBy(provider.id, -1)
                                                    }
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text("下移一位") },
                                                leadingIcon = {
                                                    Icon(HugeIcons.ArrowDown01, null, Modifier.size(18.dp))
                                                },
                                                enabled = canMoveDown,
                                                onClick = {
                                                    itemMenuExpanded = false
                                                    persistOrder { current ->
                                                        current.moveVisibleModelConnectionBy(provider.id, 1)
                                                    }
                                                },
                                            )
                                        }
                                        DropdownMenuItem(
                                            text = { Text("移到最后") },
                                            leadingIcon = {
                                                Icon(HugeIcons.ArrowDownDouble, null, Modifier.size(18.dp))
                                            },
                                            enabled = canMoveDown,
                                            onClick = {
                                                itemMenuExpanded = false
                                                persistOrder(toastMessage = "已将「${provider.name}」移到最后") { current ->
                                                    current.moveVisibleModelConnectionToBottom(provider.id)
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        },
                        onClick = { navController.navigate(Screen.SettingProviderDetail(provider.id.toString())) },
                    )
                }
            }
        }
    }
    if (showDiagnosticsDialog) {
        OrbisSettingsDiagnosticsDialog(
            store = store,
            onDismiss = { showDiagnosticsDialog = false },
        )
    }
}

@Composable
private fun OrbisSettingsDiagnosticsDialog(
    store: me.rerere.rikkahub.data.datastore.SettingsStore,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val toaster = LocalToaster.current
    var reportText by remember { mutableStateOf(store.buildDiagnosticsReport()) }
    val defaultFileName = remember {
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC)
            .format(Instant.now())
        "Orbis-settings-diag-$stamp.txt"
    }
    val saveTxtLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(reportText.toByteArray(Charsets.UTF_8))
                out.flush()
            } ?: error("无法打开目标文件")
        }.onSuccess {
            toaster.show("已保存诊断 TXT（不含密钥和聊天内容）", type = ToastType.Success)
        }.onFailure {
            toaster.show("系统选择器保存失败，可点「直接保存到下载」或「复制诊断」", type = ToastType.Error)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("模型与设置写入诊断") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "纯文本零隐私诊断：仅含读写状态、错误代码、数量与字节规模，绝不含 API Key、接口地址或聊天内容。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(260.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                ) {
                    SelectionContainer {
                        Text(
                            text = reportText,
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(10.dp),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                        )
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        onClick = { reportText = store.buildDiagnosticsReport() },
                    ) { Text("刷新") }
                    OutlinedButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(reportText))
                            toaster.show("已复制诊断文本", type = ToastType.Success)
                        },
                    ) { Text("复制诊断") }
                    Button(
                        onClick = { saveTxtLauncher.launch(defaultFileName) },
                    ) { Text("保存诊断 TXT") }
                    TextButton(
                        onClick = {
                            val savedPath = saveDiagnosticsTxtToDownloads(context, defaultFileName, reportText)
                            if (savedPath != null) {
                                toaster.show("已保存到下载目录：$savedPath", type = ToastType.Success)
                            } else {
                                toaster.show("直接保存到下载失败，请使用「复制诊断」", type = ToastType.Error)
                            }
                        },
                    ) { Text("直接保存到下载") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

private fun saveDiagnosticsTxtToDownloads(
    context: android.content.Context,
    fileName: String,
    content: String,
): String? = runCatching {
    val bytes = content.toByteArray(Charsets.UTF_8)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return null
        context.contentResolver.openOutputStream(uri)?.use { out ->
            out.write(bytes)
            out.flush()
        } ?: return null
        fileName
    } else {
        @Suppress("DEPRECATION")
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        dir.mkdirs()
        val outFile = File(dir, fileName)
        outFile.writeBytes(bytes)
        outFile.name
    }
}.getOrNull()

@Composable
private fun ImportProviderButton(
    onAdd: (ProviderSetting) -> Unit
) {
    val toaster = LocalToaster.current
    val context = LocalContext.current
    var showImportDialog by remember { mutableStateOf(false) }

    val scanQrCodeLauncher = rememberLauncherForActivityResult(ScanQRCode()) { result ->
        handleQRResult(result, onAdd, toaster, context)
    }

    val pickImageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        uri?.let {
            handleImageQRCode(it, onAdd, toaster, context)
        }
    }

    IconButton(
        onClick = {
            showImportDialog = true
        }
    ) {
        Icon(HugeIcons.FileImport, null)
    }

    if (showImportDialog) {
        AlertDialog(
            onDismissRequest = { showImportDialog = false },
            title = {
                Text(
                    text = stringResource(R.string.setting_provider_page_import_dialog_title),
                    style = MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(24.dp)
                ) {
                    Text(
                        text = stringResource(R.string.setting_provider_page_import_dialog_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        // 主要操作：扫描二维码
                        Button(
                            onClick = {
                                showImportDialog = false
                                scanQrCodeLauncher.launch(null)
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(56.dp),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Camera01,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    text = stringResource(R.string.setting_provider_page_scan_qr_code),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }

                        // 次要操作：从相册选择
                        OutlinedButton(
                            onClick = {
                                showImportDialog = false
                                pickImageLauncher.launch(
                                    androidx.activity.result.PickVisualMediaRequest(
                                        ActivityResultContracts.PickVisualMedia.ImageOnly
                                    )
                                )
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(56.dp),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Image02,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Text(
                                    text = stringResource(R.string.setting_provider_page_select_from_gallery),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = { showImportDialog = false },
                    shape = MaterialTheme.shapes.large
                ) {
                    Text(
                        text = stringResource(R.string.cancel),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        )
    }
}

private fun handleQRResult(
    result: QRResult,
    onAdd: (ProviderSetting) -> Unit,
    toaster: com.dokar.sonner.ToasterState,
    context: android.content.Context
) {
    runCatching {
        when (result) {
            is QRResult.QRError -> {
                toaster.show(
                    context.getString(
                        R.string.setting_provider_page_scan_error,
                        result
                    ), type = ToastType.Error
                )
            }

            QRResult.QRMissingPermission -> {
                toaster.show(
                    context.getString(R.string.setting_provider_page_no_permission),
                    type = ToastType.Error
                )
            }

            is QRResult.QRSuccess -> {
                val setting = decodeProviderSetting(result.content.rawValue ?: "")
                onAdd(setting)
            }

            QRResult.QRUserCanceled -> {}
        }
    }.onFailure { error ->
        toaster.show(
            context.getString(R.string.setting_provider_page_qr_decode_failed, error.message ?: ""),
            type = ToastType.Error
        )
    }
}

private fun handleImageQRCode(
    uri: Uri,
    onAdd: (ProviderSetting) -> Unit,
    toaster: com.dokar.sonner.ToasterState,
    context: android.content.Context
) {
    runCatching {
        // 使用ImageUtils解析二维码
        val qrContent = ImageUtils.decodeQRCodeFromUri(context, uri)

        if (qrContent.isNullOrEmpty()) {
            toaster.show(
                context.getString(R.string.setting_provider_page_no_qr_found),
                type = ToastType.Error
            )
            return
        }

        val setting = decodeProviderSetting(qrContent)
        onAdd(setting)
    }.onFailure { error ->
        toaster.show(
            context.getString(R.string.setting_provider_page_image_qr_decode_failed, error.message ?: ""),
            type = ToastType.Error
        )
    }
}


@Composable
private fun ProviderItem(
    provider: ProviderSetting,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    orderNumber: Int? = null,
    dragHandle: @Composable () -> Unit,
    onClick: () -> Unit
) {
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier.padding(
                horizontal = if (compact) 12.dp else 16.dp,
                vertical = if (compact) 8.dp else 12.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (orderNumber != null) {
                Text(
                    text = "#$orderNumber",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AutoAIIcon(
                name = provider.name,
                modifier = Modifier.size(if (compact) 32.dp else 40.dp)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 4.dp),
            ) {
                Text(
                    text = provider.name,
                    style = if (compact) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (compact) {
                    val statusLabel = stringResource(
                        if (provider.enabled) R.string.setting_provider_page_enabled
                        else R.string.setting_provider_page_disabled
                    )
                    val countLabel = stringResource(
                        R.string.setting_provider_page_model_count,
                        provider.models.size
                    )
                    Text(
                        text = "$statusLabel · $countLabel",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Text(
                        "${provider::class.simpleName} 接口",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Tag(type = if (provider.enabled) TagType.SUCCESS else TagType.WARNING) {
                            Text(stringResource(if (provider.enabled) R.string.setting_provider_page_enabled else R.string.setting_provider_page_disabled))
                        }
                        Tag(type = TagType.INFO) {
                            Text(
                                stringResource(
                                    R.string.setting_provider_page_model_count,
                                    provider.models.size
                                )
                            )
                        }
                    }
                }
            }
            dragHandle()
        }
    }
    if (compact) {
        Card(
            modifier = modifier,
            colors = CardDefaults.cardColors(
                containerColor = CustomColors.listItemColors.containerColor,
            ),
        ) {
            content()
        }
    } else {
        Card(
            modifier = modifier,
            colors = CardDefaults.cardColors(
                containerColor = CustomColors.listItemColors.containerColor,
            ),
            onClick = onClick,
        ) {
            content()
        }
    }
}
