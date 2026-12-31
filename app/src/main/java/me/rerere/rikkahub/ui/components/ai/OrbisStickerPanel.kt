package me.rerere.rikkahub.ui.components.ai

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.dokar.sonner.ToastType
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.model.OrbisStickerSendNotice
import me.rerere.rikkahub.data.orbis.AndroidStickerRepository
import me.rerere.rikkahub.data.orbis.OrbisSticker
import me.rerere.rikkahub.data.orbis.OrbisStickerLimits
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.orbis.OrbisStickers
import me.rerere.rikkahub.data.orbis.market.MarketClient
import me.rerere.rikkahub.data.orbis.market.compressStickerForMarket
import me.rerere.rikkahub.data.orbis.market.mi
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.orbis.OrbisInterfaceTheme
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme

/** In chat, an explicit tile tap sends one image; long-press opens preview to attach to draft or send. The management-only entry never sends. */
@Composable
internal fun OrbisStickerPanel(
    onSendImage: (suspend (String) -> Boolean)? = null,
    onAttachToDraft: (suspend (String) -> Boolean)? = null,
    onSendText: ((String) -> Boolean)? = null,
    sendEnabled: Boolean = true,
    onSendTextAsync: (suspend (String) -> Boolean)? = null,
    sendUnavailableReason: String? = null,
) {
    val context = LocalContext.current.applicationContext
    var repository by remember(context) { mutableStateOf<AndroidStickerRepository?>(null) }
    var loadFailed by remember { mutableStateOf(false) }
    var reloadAttempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(context, reloadAttempt) {
        loadFailed = false
        try {
            repository = withContext(Dispatchers.IO) { OrbisStickers.open(context) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            loadFailed = true
        }
    }
    repository?.let { StickerLibrary(it, onSendImage, onAttachToDraft, onSendText, sendEnabled, onSendTextAsync, sendUnavailableReason) } ?: Column(
        Modifier.fillMaxWidth().heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        StickerNote(if (loadFailed) "暂时无法读取本机表情库。请重试；本次没有发送内容。" else "正在读取本机表情库…")
        if (loadFailed) TextButton(onClick = { reloadAttempt++ }) { Text("重新读取") }
    }
}

@Composable
private fun StickerLibrary(repository: AndroidStickerRepository,
    onSendImage: (suspend (String) -> Boolean)?, onAttachToDraft: (suspend (String) -> Boolean)?,
    onSendText: ((String) -> Boolean)?, sendEnabled: Boolean,
    onSendTextAsync: (suspend (String) -> Boolean)?, sendUnavailableReason: String?) {
    val context = LocalContext.current.applicationContext
    val toaster = LocalToaster.current
    val haptic = LocalHapticFeedback.current
    val currentSettings = me.rerere.rikkahub.ui.context.LocalSettings.current
    val diagnosticOwner = currentSettings.getCurrentAssistant().id.toString()
    val sendTagsWithImage = currentSettings.displaySetting.orbisStickerSendTagsWithImage
    val settingsStore = remember {
        org.koin.core.context.GlobalContext.getOrNull()
            ?.getOrNull<me.rerere.rikkahub.data.datastore.SettingsStore>()
    }
    val snapshot by repository.state.collectAsStateWithLifecycle()
    val writeBlocked by repository.writeBlocked.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var textMode by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var managing by rememberSaveable { mutableStateOf(false) }
    var pendingUri by remember { mutableStateOf<Uri?>(null) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var removingId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var operationError by remember { mutableStateOf<String?>(null) }
    val marketClient = remember(context) { MarketClient(context) }

    fun shareStickerToMarket(sticker: OrbisSticker, file: File?, customTags: List<String>? = null) {
        if (busy) return
        if (file == null) {
            toaster.show("本机图片暂不可用，无法分享到市场。", type = ToastType.Warning)
            return
        }
        if (!marketClient.hasSession()) {
            val msg = "请先在「Orbis 市场」登录账号，再一键分享到表情包市场。"
            operationError = msg
            toaster.show(msg, type = ToastType.Warning)
            return
        }
        val shareTags = (customTags ?: sticker.tags).ifEmpty { listOf("共享表情") }
        val tagErr = stickerEditorError(shareTags)
        if (tagErr != null) {
            operationError = tagErr
            toaster.show(tagErr, type = ToastType.Warning)
            return
        }
        busy = true
        operationError = null
        scope.launch {
            try {
                val compressed = withContext(Dispatchers.IO) {
                    compressStickerForMarket(file.readBytes())
                }
                val res = marketClient.stickerUpload(compressed.base64, shareTags)
                val evicted = res.mi("evicted_count")
                val okMsg = if (evicted > 0) "已分享到表情包市场（自动清理了 $evicted 张旧表情）" else "已分享到表情包市场！"
                notice = okMsg
                toaster.show(okMsg, type = ToastType.Success)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val errMsg = error.message ?: "分享到表情包市场失败，请稍后重试。"
                operationError = errMsg
                toaster.show(errMsg, type = ToastType.Warning)
            } finally {
                busy = false
            }
        }
    }

    fun sendImage(id: String) {
        if (busy) {
            toaster.show("上一张表情正在处理，请稍后再点选。", type = ToastType.Warning)
            return
        }
        if (repository.writeBlocked.value) {
            val msg = "表情库需要重新核验，请先点“重新读取”。"
            notice = msg
            toaster.show(msg, type = ToastType.Warning)
            return
        }
        if (!sendEnabled) {
            val msg = sendUnavailableReason ?: "当前暂时不能发送表情，请稍后重试。"
            notice = msg
            toaster.show(msg, type = ToastType.Warning)
            return
        }
        if (onSendImage == null) return
        busy = true // Set before launching so a second tap cannot start another send.
        notice = null
        scope.launch {
            try {
                if (onSendImage(id)) {
                    notice = "表情已发送，原草稿保持不变。"
                } else {
                    val msg = "本次点选未被接收，请核对聊天记录后重新点选；不会自动补发。"
                    notice = msg
                    toaster.show(msg, type = ToastType.Warning)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: OrbisStickerSendNotice) {
                notice = error.userMessage
                toaster.show(error.userMessage, type = ToastType.Warning)
            }
            catch (_: Exception) {
                val msg = "表情暂未发送，请检查本机图片和模型设置后重试。草稿仍在。"
                notice = msg
                toaster.show(msg, type = ToastType.Error)
            }
            finally { busy = false }
        }
    }

    fun attachToDraft(id: String) {
        if (busy) {
            toaster.show("上一张表情正在处理，请稍后再点选。", type = ToastType.Warning)
            return
        }
        if (repository.writeBlocked.value) {
            val msg = "表情库需要重新核验，请先点“重新读取”。"
            notice = msg
            toaster.show(msg, type = ToastType.Warning)
            return
        }
        val attach = onAttachToDraft ?: return
        busy = true
        notice = null
        scope.launch {
            try {
                if (attach(id)) {
                    notice = "已加入输入框，可继续输入文字后一起发送。"
                    selectedId = null
                } else {
                    val msg = "本次未能加入输入框，请确认当前聊天模型后重试。"
                    notice = msg
                    toaster.show(msg, type = ToastType.Warning)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: OrbisStickerSendNotice) {
                notice = error.userMessage
                toaster.show(error.userMessage, type = ToastType.Warning)
            }
            catch (_: Exception) {
                val msg = "表情未能加入输入框，请检查本机图片和模型设置后重试。"
                notice = msg
                toaster.show(msg, type = ToastType.Error)
            }
            finally { busy = false }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            if (uri.scheme == "content") {
                // Keep only the granted URI for preview. Import happens on the separate Save action.
                pendingUri = uri
                editingId = null
                selectedId = null
                operationError = null
            } else notice = "无法使用这张图片，请通过系统图片选择器重新选择。"
        }
    }
    val visible = remember(snapshot.stickers, query) {
        val keyword = query.trim()
        snapshot.stickers.filter { item ->
            keyword.isEmpty() || item.id.contains(keyword, ignoreCase = true) ||
                item.tags.any { it.contains(keyword, ignoreCase = true) } ||
                item.aiNote.contains(keyword, ignoreCase = true)
        }
    }
    val selected = snapshot.stickers.firstOrNull { it.id == selectedId }
    val editing = snapshot.stickers.firstOrNull { it.id == editingId }

    Column {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OrbisComposerTab("图片表情", selected = !textMode) { textMode = false }
            OrbisComposerTab("颜文字", selected = textMode) { textMode = true }
        }
        if (textMode) {
            OrbisKaomojiPanel(enabled = sendEnabled && !busy,
                sendUnavailableReason = sendUnavailableReason ?: if (busy) "上一张表情正在处理，请稍后再点选。" else null,
                onSendText = onSendTextAsync ?: onSendText?.let { callback -> { text -> callback(text) } })
        } else {
    // One bounded lazy scroll surface: 1000 local stickers do not compose 1000 thumbnails at once.
    OrbisStickerGrid(stickerPanelFeedback(notice, busy, writeBlocked,
        onSendImage != null, sendEnabled, sendUnavailableReason)) {
            item(key = "privacy", span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    StickerNote(when {
                        onSendImage != null && onAttachToDraft != null ->
                            "点图片立即发送（原草稿保留）；长按表情可预览或「加入输入框一起发」。"
                        onSendImage != null ->
                            "点图片立即发送（视觉模型发原图，纯文本模型发代号）；草稿保留。"
                        else ->
                            "本机表情管理。导入与编辑不上传；回聊天点选图片才会发送。"
                    })
                    if (settingsStore != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "发图同时附带标签与备注给 AI",
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = OrbisTheme.colors.ink,
                                )
                                Text(
                                    if (sendTagsWithImage) "聊天仅显示干净图片，AI 可同时看到标签与形象备注。"
                                    else "仅对填了专属备注或勾选单独附带的表情补充文字给 AI。",
                                    fontSize = 10.sp,
                                    lineHeight = 14.sp,
                                    color = OrbisTheme.colors.mutedInk,
                                )
                            }
                            Switch(
                                checked = sendTagsWithImage,
                                onCheckedChange = { checked ->
                                    scope.launch {
                                        settingsStore.update { latest ->
                                            latest.copy(
                                                displaySetting = latest.displaySetting.copy(
                                                    orbisStickerSendTagsWithImage = checked,
                                                )
                                            )
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
            item(key = "search", span = { GridItemSpan(maxLineSpan) }) {
                OutlinedTextField(value = query, onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("搜索标签或编号", fontSize = 11.sp) },
                    textStyle = LocalTextStyle.current.copy(fontSize = 12.sp, lineHeight = 17.sp),
                    shape = RoundedCornerShape(12.dp))
            }
            item(key = "management", span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("${snapshot.stickers.size} 张 · ${when {
                        managing -> "点图片编辑标签或调序"
                        onSendImage != null && onAttachToDraft != null -> "点选直发 · 长按加入输入框"
                        onSendImage != null -> "点图片立即发送"
                        else -> "点图片预览"
                    }}",
                        modifier = Modifier.weight(1f), fontSize = 10.sp, lineHeight = 15.sp,
                        color = OrbisTheme.colors.mutedInk)
                    TextButton(onClick = { managing = !managing }, enabled = !busy && !writeBlocked) {
                        Text(if (managing) "完成管理" else "管理表情", fontSize = 11.sp)
                    }
                }
            }
            if (writeBlocked) {
                item(key = "blocked", span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        StickerNote("表情库需要重新核验，暂时不能新增、修改或选择；不会自动覆盖本地内容。")
                        TextButton(enabled = !busy, onClick = {
                            busy = true
                            scope.launch {
                                try {
                                    repository.reloadFromStorage()
                                    notice = if (repository.writeBlocked.value) "仍无法安全使用表情库，请保留现有数据后再检查。" else "已重新读取表情库。"
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) { notice = "重新读取失败，请保留现有数据后再检查。" }
                                finally { busy = false }
                            }
                        }) { Text(if (busy) "正在读取…" else "重新读取") }
                    }
                }
            }
            item(key = "add") {
                StickerTile(itemKey = "add", enabled = !busy && !writeBlocked, onClick = {
                    operationError = null
                    notice = null
                    try { picker.launch(arrayOf("image/*")) }
                    catch (_: Exception) { notice = "暂时无法打开系统图片选择器，请稍后重试。" }
                }) {
                    Text("＋", fontSize = 27.sp, lineHeight = 32.sp, color = OrbisTheme.colors.onSand)
                    Text("添加", fontSize = 11.sp, lineHeight = 15.sp)
                }
            }
            items(visible, key = { it.id }) { sticker ->
                val image = rememberStickerImage(repository, sticker, writeBlocked)
                val file = image.file
                val tileDimmed = shouldDimStickerTile(
                    busy = busy,
                    writeBlocked = writeBlocked,
                    managing = managing,
                    hasSendCallback = onSendImage != null,
                    sendEnabled = sendEnabled,
                    fileResolved = file != null,
                    fileLoading = image.loading,
                )
                StickerTile(
                    itemKey = sticker.id,
                    enabled = true,
                    dimmed = tileDimmed,
                    onClick = {
                        operationError = null
                        when {
                            writeBlocked -> {
                                val msg = "表情库需要重新核验，请先点“重新读取”。"
                                notice = msg
                                toaster.show(msg, type = ToastType.Warning)
                            }
                            busy -> toaster.show("上一张表情正在处理，请稍后再点选。", type = ToastType.Warning)
                            managing -> editingId = sticker.id
                            file == null -> {
                                val msg = if (image.loading) "表情图片正在读取中，请稍候再点。" else "本机图片缺失，请重新导入该表情。"
                                notice = msg
                                toaster.show(msg, type = ToastType.Warning)
                            }
                            onSendImage != null -> sendImage(sticker.id)
                            else -> selectedId = sticker.id
                        }
                    },
                    onLongClick = if (!managing && onSendImage != null) {
                        {
                            operationError = null
                            when {
                                writeBlocked -> {
                                    val msg = "表情库需要重新核验，请先点“重新读取”。"
                                    notice = msg
                                    toaster.show(msg, type = ToastType.Warning)
                                }
                                busy -> toaster.show("上一张表情正在处理，请稍后再点选。", type = ToastType.Warning)
                                file == null -> {
                                    val msg = if (image.loading) "表情图片正在读取中，请稍候再点。" else "本机图片缺失，请重新导入该表情。"
                                    notice = msg
                                    toaster.show(msg, type = ToastType.Warning)
                                }
                                else -> {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    selectedId = sticker.id
                                }
                            }
                        }
                    } else null,
                ) {
                    Box(Modifier.fillMaxWidth().aspectRatio(1f)) {
                        StickerImage(file, sticker.tags.joinToString("、"), Modifier.fillMaxSize(), loading = image.loading)
                        if (sticker.aiNote.isNotBlank() || sticker.sendNoteWithImage) {
                            Surface(
                                modifier = Modifier.align(Alignment.TopStart).padding(3.dp),
                                shape = RoundedCornerShape(5.dp),
                                color = OrbisTheme.colors.sand.copy(alpha = 0.92f),
                            ) {
                                Text(
                                    "备注",
                                    fontSize = 8.sp,
                                    lineHeight = 10.sp,
                                    color = OrbisTheme.colors.onSand,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                )
                            }
                        }
                        if (sticker.format.equals("gif", ignoreCase = true)) {
                            Surface(
                                modifier = Modifier.align(Alignment.TopEnd).padding(3.dp),
                                shape = RoundedCornerShape(5.dp),
                                color = OrbisTheme.colors.ink.copy(alpha = 0.72f),
                            ) {
                                Text(
                                    "GIF",
                                    fontSize = 8.sp,
                                    lineHeight = 10.sp,
                                    color = androidx.compose.ui.graphics.Color.White,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                )
                            }
                        }
                    }
                    Text(sticker.id, fontSize = 9.sp, lineHeight = 13.sp, maxLines = 1)
                    Text(sticker.tags.firstOrNull().orEmpty(), fontSize = 10.sp, lineHeight = 14.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (file == null && !writeBlocked) Text(
                        if (image.loading) "图片读取中…" else "图片暂不可用",
                        fontSize = 10.sp, lineHeight = 14.sp, color = OrbisTheme.colors.mutedInk)
                }
            }
            if (visible.isEmpty()) {
                item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                    StickerNote(if (query.isBlank()) "点 ＋ 选择第一张图片，填写含义与适用场合后保存。" else "没有匹配的表情，试试其他标签或编号。")
                }
            }
            item(key = "backup", span = { GridItemSpan(maxLineSpan) }) {
                StickerNote("原表情库与标签尚未纳入备份 ZIP，也未接通换机同步；请保留原图与标签，暂勿卸载或清数据。点发送后的独立聊天图片可随包含聊天附件的备份恢复，但不会还原完整表情库。")
            }
        }
    }
    }

    selected?.let { sticker ->
        val file = rememberStickerFile(repository, sticker, writeBlocked)
        StickerDialog(onDismiss = { selectedId = null }) {
            Text("表情预览 · ${sticker.id}", fontWeight = FontWeight.Bold, fontSize = 16.sp, lineHeight = 22.sp)
            StickerImage(file, sticker.tags.joinToString("、"), Modifier.fillMaxWidth().height(180.dp))
            Text("含义与适用场合", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
            Text(sticker.tags.joinToString("、"), fontSize = 13.sp, lineHeight = 19.sp)
            if (sticker.aiNote.isNotBlank()) {
                Text("给 AI 的形象/语境备注", fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                Text(sticker.aiNote, fontSize = 13.sp, lineHeight = 19.sp, color = OrbisTheme.colors.ink)
            }
            StickerNote(if (onAttachToDraft != null)
                "点「立即发送图片」会直接发出（草稿保持不变）；点「加入输入框一起发」会附到当前草稿里，与你打好的文字合并为同一条消息发送（视觉模型带图片，纯文本模型自动带表情代号）。"
            else
                "发送会将真实图片交给当前模型（附带的备注仅给 AI 看，聊天中保持干净图片），输入框里的文字与附件不会一起发出。")
            if (onSendImage != null) {
                Button(enabled = !busy && sendEnabled && !writeBlocked && file != null, modifier = Modifier.fillMaxWidth(), onClick = insert@ {
                    if (repository.writeBlocked.value) return@insert
                    sendImage(sticker.id)
                    selectedId = null
                }) { Text("立即发送图片") }
            }
            if (onAttachToDraft != null) {
                OutlinedButton(
                    enabled = !busy && !writeBlocked && file != null,
                    modifier = Modifier.fillMaxWidth().testTag("sticker-attach-to-draft"),
                    onClick = attach@ {
                        if (repository.writeBlocked.value) return@attach
                        attachToDraft(sticker.id)
                    },
                ) { Text("加入输入框一起发") }
            }
            if (onSendImage == null && onAttachToDraft == null) {
                StickerNote("这是管理入口；回聊天中点表情可发送，长按可加入输入框一起发。")
            }
            val currentIndex = snapshot.stickers.indexOfFirst { it.id == sticker.id }
            if (currentIndex >= 0 && snapshot.stickers.size > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(
                        enabled = !busy && !writeBlocked && currentIndex > 0,
                        modifier = Modifier.weight(1.3f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                        onClick = {
                            busy = true
                            scope.launch {
                                try {
                                    if (repository.moveToFront(sticker.id)) {
                                        notice = "已将 ${sticker.id} 移到最前面。"
                                        toaster.show("已移到最前面", type = ToastType.Success)
                                    }
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { operationError = "本次未能调整顺序，原排序保持不变。" }
                                finally { busy = false }
                            }
                        },
                    ) { Text("移到最前面", fontSize = 11.sp, maxLines = 1) }
                    OutlinedButton(
                        enabled = !busy && !writeBlocked && currentIndex > 0,
                        modifier = Modifier.weight(0.85f),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                        onClick = {
                            busy = true
                            scope.launch {
                                try {
                                    if (repository.moveBy(sticker.id, -1)) notice = "已向前移一位。"
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { operationError = "本次未能调整顺序，原排序保持不变。" }
                                finally { busy = false }
                            }
                        },
                    ) { Text("前移", fontSize = 11.sp, maxLines = 1) }
                    OutlinedButton(
                        enabled = !busy && !writeBlocked && currentIndex < snapshot.stickers.lastIndex,
                        modifier = Modifier.weight(0.85f),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                        onClick = {
                            busy = true
                            scope.launch {
                                try {
                                    if (repository.moveBy(sticker.id, 1)) notice = "已向后移一位。"
                                } catch (e: CancellationException) { throw e }
                                catch (_: Exception) { operationError = "本次未能调整顺序，原排序保持不变。" }
                                finally { busy = false }
                            }
                        },
                    ) { Text("后移", fontSize = 11.sp, maxLines = 1) }
                }
            }
            TextButton(modifier = Modifier.fillMaxWidth(), enabled = !busy && !writeBlocked && file != null, onClick = {
                shareStickerToMarket(sticker, file)
            }) { Text(if (busy) "正在上传到市场…" else "分享到表情包市场") }
            TextButton(modifier = Modifier.fillMaxWidth(), enabled = !writeBlocked, onClick = {
                selectedId = null
                editingId = sticker.id
                operationError = null
            }) { Text("编辑含义与标签") }
            TextButton(modifier = Modifier.fillMaxWidth(), onClick = { selectedId = null }) { Text("返回表情库") }
        }
    }
    if (pendingUri != null || editing != null) {
        val source = pendingUri
        val existing = editing
        val existingFile = existing?.let { rememberStickerFile(repository, it, writeBlocked) }
        var tagText by remember(source, existing?.id) { mutableStateOf(existing?.tags?.joinToString("，").orEmpty()) }
        var aiNoteText by remember(source, existing?.id) { mutableStateOf(existing?.aiNote.orEmpty()) }
        var sendNoteFlag by remember(source, existing?.id) { mutableStateOf(existing?.sendNoteWithImage ?: false) }
        val tags = remember(tagText) { parseStickerEditorTags(tagText) }
        val validation = stickerEditorError(tags)
        val aiNoteValidation = stickerAiNoteError(aiNoteText)
        val formError = validation ?: aiNoteValidation
        StickerDialog(onDismiss = { if (!busy) { pendingUri = null; editingId = null; operationError = null } }, dismissible = !busy) {
            Text(if (existing == null) "添加图片表情" else "编辑表情标签与备注", fontWeight = FontWeight.Bold,
                fontSize = 16.sp, lineHeight = 22.sp)
            StickerNote(existing?.let { "编号：${it.id} · 修改标签与备注不改变图片或编号" } ?: "编号在保存成功后自动生成，不会覆盖已有表情。")
            StickerNote("支持 PNG、JPEG、GIF、WebP；单张最多 ${OrbisStickerLimits.MAX_IMAGE_BYTES / (1024 * 1024)} MB。")
            StickerImage(source ?: existingFile, "所选表情图片", Modifier.fillMaxWidth().height(160.dp))
            OutlinedTextField(value = tagText, onValueChange = { tagText = it; operationError = null },
                modifier = Modifier.fillMaxWidth(), enabled = !busy && !writeBlocked,
                label = { Text("含义与适用场合（必填）", fontSize = 12.sp) },
                placeholder = { Text("例如：抱抱，安慰，想你时", fontSize = 12.sp) },
                minLines = 2, maxLines = 4, isError = tagText.isNotBlank() && validation != null,
                shape = RoundedCornerShape(12.dp))
            StickerNote("逗号或换行分隔，最多 ${OrbisStickerLimits.MAX_TAGS} 项；每项 ${OrbisStickerLimits.MAX_TAG_LENGTH} 字，合计 ${OrbisStickerLimits.MAX_TAG_TOTAL_LENGTH} 字。")
            OutlinedTextField(
                value = aiNoteText,
                onValueChange = {
                    aiNoteText = it
                    if (it.isNotBlank()) sendNoteFlag = true
                    operationError = null
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy && !writeBlocked,
                label = { Text("给 AI 的形象 / 语境备注（选填）", fontSize = 12.sp) },
                placeholder = { Text("例如：这是你自己的形象：某某；开心撒娇时用", fontSize = 12.sp) },
                minLines = 1,
                maxLines = 3,
                isError = aiNoteValidation != null,
                shape = RoundedCornerShape(12.dp),
            )
            StickerNote("最多 ${OrbisStickerLimits.MAX_AI_NOTE_LENGTH} 字。填了备注后发这张图会自动把形象说明一起告诉 AI，聊天界面只展示干净图片。")
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "发图时为此表情单独附带标签与备注",
                    modifier = Modifier.weight(1f),
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                    color = OrbisTheme.colors.ink,
                )
                Switch(
                    checked = sendNoteFlag || aiNoteText.isNotBlank(),
                    enabled = !busy && !writeBlocked && aiNoteText.isBlank(),
                    onCheckedChange = { sendNoteFlag = it },
                )
            }
            formError?.let { StickerNote(it) }
            operationError?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, lineHeight = 18.sp) }
            if (writeBlocked) StickerNote("表情库当前不可写，请取消后重新读取。")
            StickerNote("点击保存才导入本机私有目录；不上传、不发送。当前备份 ZIP 尚不包含本表情库。")
            Button(modifier = Modifier.fillMaxWidth(), enabled = !busy && !writeBlocked && formError == null,
                onClick = save@ {
                    if (busy || repository.writeBlocked.value) return@save
                    busy = true
                    operationError = null
                    scope.launch {
                        try {
                            val effectiveSendNote = sendNoteFlag || aiNoteText.isNotBlank()
                            val savedId = if (source != null) {
                                repository.importImage(
                                    uri = source,
                                    tags = tags,
                                    aiNote = aiNoteText,
                                    sendNoteWithImage = effectiveSendNote,
                                ).id
                            } else {
                                requireNotNull(existing)
                                repository.updateTags(
                                    id = existing.id,
                                    tags = tags,
                                    aiNote = aiNoteText,
                                    sendNoteWithImage = effectiveSendNote,
                                )
                                existing.id
                            }
                            pendingUri = null
                            editingId = null
                            selectedId = savedId
                            notice = "已保存在本机表情库，尚未发送。"
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) {
                            val code = (failure as? me.rerere.rikkahub.data.orbis.OrbisStickerException)?.code
                                ?.takeIf { it in me.rerere.rikkahub.data.orbis.diagnostics.diagnosticCodes } ?: "sticker_storage_error"
                            me.rerere.rikkahub.data.orbis.diagnostics.DiagnosticJournal.record(context, diagnosticOwner, "stickers", code)
                            operationError = me.rerere.rikkahub.data.orbis.diagnostics.diagnosticCodes.getValue(code) + "（$code）"
                        }
                        finally { busy = false }
                    }
                }) { Text(if (busy) "正在保存…" else "保存到本机表情库") }
            if (existing != null) {
                val editIndex = snapshot.stickers.indexOfFirst { it.id == existing.id }
                if (editIndex >= 0 && snapshot.stickers.size > 1) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            enabled = !busy && !writeBlocked && editIndex > 0,
                            modifier = Modifier.weight(1.3f),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                            onClick = {
                                busy = true
                                operationError = null
                                scope.launch {
                                    try {
                                        if (repository.moveToFront(existing.id)) {
                                            notice = "已将 ${existing.id} 移到最前面。"
                                            toaster.show("已移到最前面", type = ToastType.Success)
                                        }
                                    } catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { operationError = "本次未能调整顺序，原排序保持不变。" }
                                    finally { busy = false }
                                }
                            },
                        ) { Text("移到最前面", fontSize = 11.sp, maxLines = 1) }
                        OutlinedButton(
                            enabled = !busy && !writeBlocked && editIndex > 0,
                            modifier = Modifier.weight(0.85f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                            onClick = {
                                busy = true
                                operationError = null
                                scope.launch {
                                    try {
                                        if (repository.moveBy(existing.id, -1)) notice = "已向前移一位。"
                                    } catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { operationError = "本次未能调整顺序，原排序保持不变。" }
                                    finally { busy = false }
                                }
                            },
                        ) { Text("前移", fontSize = 11.sp, maxLines = 1) }
                        OutlinedButton(
                            enabled = !busy && !writeBlocked && editIndex < snapshot.stickers.lastIndex,
                            modifier = Modifier.weight(0.85f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                            onClick = {
                                busy = true
                                operationError = null
                                scope.launch {
                                    try {
                                        if (repository.moveBy(existing.id, 1)) notice = "已向后移一位。"
                                    } catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { operationError = "本次未能调整顺序，原排序保持不变。" }
                                    finally { busy = false }
                                }
                            },
                        ) { Text("后移", fontSize = 11.sp, maxLines = 1) }
                    }
                }
            }
            if (existing != null) OutlinedButton(
                enabled = !busy && !writeBlocked && existingFile != null && validation == null,
                modifier = Modifier.fillMaxWidth(),
                onClick = { shareStickerToMarket(existing, existingFile, tags) },
            ) { Text(if (busy) "正在上传到市场…" else "直接分享到表情包市场") }
            TextButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = {
                pendingUri = null; editingId = null; operationError = null
            }) { Text("取消") }
            if (existing != null) TextButton(enabled = !busy && !writeBlocked,
                onClick = { removingId = existing.id }) { Text("从表情库移除这张") }
        }
    }
    removingId?.let { id -> AlertDialog(onDismissRequest = { if(!busy) removingId = null },
        title = { Text("移除这张表情？") }, text = { Text("只从可选表情库移除，不删除已发送的聊天图片，也不清理可能被历史引用的原图。") },
        confirmButton = { TextButton(enabled = !busy, onClick = {
            busy = true; scope.launch {
                try { repository.removeFromLibrary(id); removingId = null; editingId = null; selectedId = null; notice = "已从表情库移除，聊天中的图片保留。" }
                catch(e: CancellationException) { throw e }
                catch(_: Exception) { operationError = "本次未能移除，原图保留。" }
                finally { busy = false }
            }
        }) { Text("确认移除") } }, dismissButton = { TextButton(enabled = !busy, onClick = { removingId = null }) { Text("取消") } }) }
}

@Composable
private fun rememberStickerFile(repository: AndroidStickerRepository, sticker: OrbisSticker, blocked: Boolean): File? =
    rememberStickerImage(repository, sticker, blocked).file

private data class StickerImageState(val file: File? = null, val loading: Boolean = true)

@Composable
private fun rememberStickerImage(repository: AndroidStickerRepository, sticker: OrbisSticker, blocked: Boolean): StickerImageState {
    val cached = remember(repository, sticker.id, blocked) {
        if (blocked) null else repository.cachedFileForId(sticker.id)
    }
    val initial = remember(cached, blocked) {
        when {
            blocked -> StickerImageState(file = null, loading = false)
            cached != null -> StickerImageState(file = cached, loading = false)
            else -> StickerImageState(file = null, loading = true)
        }
    }
    val image by produceState(initial, repository, sticker.id, blocked) {
        if (blocked) {
            value = StickerImageState(file = null, loading = false)
            return@produceState
        }
        val fast = cached ?: repository.cachedFileForId(sticker.id)
        if (fast != null) {
            value = StickerImageState(file = fast, loading = false)
            return@produceState
        }
        value = StickerImageState(file = null, loading = true)
        try {
            value = StickerImageState(withContext(Dispatchers.IO) { repository.fileForId(sticker.id) }, loading = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            value = StickerImageState(file = null, loading = false)
        }
    }
    return image
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StickerTile(
    itemKey: Any,
    enabled: Boolean = true,
    dimmed: Boolean = false,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val interactionSource = remember(itemKey) { MutableInteractionSource() }
    // Omit Material ripple indication inside LazyVerticalGrid: combinedClickable waits for long-press
    // slop, so drag-to-scroll gesture cancellation can otherwise strand a dark pressed overlay on the
    // touched tile. Tap sends immediately and long-press gives explicit haptic + preview dialog feedback.
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (dimmed) Modifier.alpha(0.58f) else Modifier)
            .clip(shape)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                enabled = enabled,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        shape = shape, color = OrbisTheme.colors.raisedPanel,
        border = BorderStroke(1.dp, OrbisTheme.colors.border.copy(alpha = .6f)),
    ) {
        Column(Modifier.fillMaxWidth().heightIn(min = 68.dp).padding(5.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically), content = content)
    }
}

@Composable
private fun StickerImage(model: Any?, description: String, modifier: Modifier, loading: Boolean = false) {
    var failed by remember(model) { mutableStateOf(false) }
    Box(modifier, contentAlignment = Alignment.Center) {
        if (model != null && !failed) AsyncImage(model = model, contentDescription = description,
            modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
            onError = { failed = true })
        else if (!loading) Text("图片不可用", fontSize = 10.sp, lineHeight = 14.sp, color = OrbisTheme.colors.mutedInk)
    }
}

@Composable
private fun StickerNote(text: String) {
    Text(text, fontSize = 10.sp, lineHeight = 15.sp, color = OrbisTheme.colors.mutedInk)
}

@Composable
private fun StickerDialog(onDismiss: () -> Unit, dismissible: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    OrbisInterfaceTheme {
        val maxHeight = (LocalConfiguration.current.screenHeightDp * .85f).dp
        Dialog(onDismissRequest = onDismiss, properties = DialogProperties(
            dismissOnBackPress = dismissible, dismissOnClickOutside = dismissible, usePlatformDefaultWidth = false,
        )) {
            me.rerere.rikkahub.ui.pages.orbis.OrbisInterfaceSurface(
                role = "composerPanel",
                modifier = Modifier.padding(16.dp).widthIn(max = 560.dp).fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                radius = 22,
                color = OrbisTheme.colors.panel,
                contentColor = OrbisTheme.colors.ink,
            ) {
                Column(Modifier.heightIn(max = maxHeight).verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
            }
        }
    }
}
