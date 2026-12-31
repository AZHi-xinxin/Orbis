package me.rerere.rikkahub.ui.pages.orbis.market

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.data.orbis.theme.ThemeAvatarFrame
import me.rerere.rikkahub.ui.components.message.OrbisAvatarWithFrame
import me.rerere.rikkahub.ui.floating.OrbisPopupSkinPreviewCard
import me.rerere.rikkahub.ui.floating.resolveOrbisFloatingCardStyle
import me.rerere.rikkahub.ui.pages.orbis.ThemePackageManager
import me.rerere.rikkahub.ui.pages.orbis.plugins.PluginLibraryPage
import me.rerere.rikkahub.ui.widget.OrbisCharacterWidget
import org.koin.core.context.GlobalContext

/** Device-local library, deliberately usable without a market account or network request. */
@Composable internal fun CreationDownloadsPage(owner: String, close: () -> Unit) {
    val context = LocalContext.current
    val library = remember(owner) { CreationLocalLibrary(context, owner) }
    val management = remember(library) { CreationLocalManagement(library) }
    val scope = rememberCoroutineScope()
    var packages by remember(owner) { mutableStateOf(emptyList<CreationLocalDownload>()) }
    var saved by remember(owner) { mutableStateOf(emptyList<CreationLocalInstallation>()) }
    var archiveTab by remember(owner) { mutableStateOf(false) }
    var count by remember(owner, archiveTab) { mutableIntStateOf(40) }
    var tick by remember(owner) { mutableIntStateOf(0) }
    var loading by remember(owner) { mutableStateOf(true) }
    var busy by remember(owner) { mutableStateOf(false) }
    var error by remember(owner) { mutableStateOf("") }
    var notice by remember(owner) { mutableStateOf("") }
    var selected by remember(owner) { mutableStateOf<CreationPreparedPackage?>(null) }
    var deletePackage by remember(owner) { mutableStateOf<CreationLocalDownload?>(null) }
    var deleteItem by remember(owner) { mutableStateOf<CreationLocalInstallation?>(null) }
    var plugins by remember(owner) { mutableStateOf(false) }
    var themes by remember(owner) { mutableStateOf(false) }
    fun run(block: suspend () -> Unit) {
        if (busy) return
        busy = true; error = ""
        scope.launch {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = localCreationError(failure) }
            finally { busy = false }
        }
    }
    LaunchedEffect(owner, tick) {
        loading = true
        try {
            val result = withContext(Dispatchers.IO) { management.downloads() to management.installed() }
            packages = result.first; saved = result.second
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = localCreationError(failure) }
        finally { loading = false }
    }
    // Subscribe in the owning composition as well as supplying the Dialog's separate
    // composition, so an IO result arriving during its first composition is not lost.
    val visiblePackages = packages
    val visibleSaved = saved
    val isLoading = loading
    CreationDialog("我下载的", close) {
        Text("保存在这台手机上，归当前 AI 使用。退出市场账号或断网后仍可查看。")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(!archiveTab, { archiveTab = false }, label = { Text("素材与插件") })
            FilterChip(archiveTab, { archiveTab = true }, label = { Text("下载包") })
            TextButton(enabled = !busy, onClick = { tick++ }) { Text("刷新") }
        }
        if (busy || isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (isLoading) Text("正在读取本机作品…", Modifier.testTag("creation-local-loading"))
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        if (notice.isNotBlank()) Text(notice)
        val pending = visiblePackages.filter { !it.completed }
        if (!archiveTab && pending.isNotEmpty()) {
            Text("待安装或保存", fontWeight = FontWeight.Bold)
            pending.take(count).forEach { row ->
                CreationLocalPackageRow(row, busy, open = { run { selected = withContext(Dispatchers.IO) { management.openDownload(row.id, row.expectedSnapshot) } } },
                    remove = { deletePackage = row })
            }
        }
        if (archiveTab) {
            Text("删除下载包只清理这份文件；已经保存到素材库或安装的插件仍保留。")
            if (!isLoading && visiblePackages.isEmpty()) Text("还没有本机下载包。")
            visiblePackages.take(count).forEach { row ->
                CreationLocalPackageRow(row, busy, open = { run { selected = withContext(Dispatchers.IO) { management.openDownload(row.id, row.expectedSnapshot) } } },
                    remove = { deletePackage = row })
            }
        } else {
            Text("已保存到本机", fontWeight = FontWeight.Bold)
            if (!isLoading && visibleSaved.isEmpty()) Text("还没有保存的素材或安装的插件。")
            visibleSaved.take(count).forEach { row ->
                val item = row.installation
                LetterSheet(modifier = Modifier.testTag("creation-local-item-${item.id}")) {
                    Text(item.metadata.title, fontWeight = FontWeight.Bold)
                    Text("${when(item.kind) { "image" -> "图片素材"; "vector" -> "矢量贴纸"; "avatar_frame" -> "头像框"; "popup_skin" -> "弹窗美化"; "character_pet" -> "桌宠形象包"; "font" -> "自定义字体"; else -> creationKindLabel(item.kind) }} · ${item.itemId} · ${item.metadata.license}")
                    item.source?.let { Text("${it.displayNumber ?: "市场作品"} · v${it.version}") }
                    if (item.kind == "image" && row.present) AsyncImage(library.themes.asset(item.localId), "本机素材预览",
                        Modifier.fillMaxWidth().heightIn(min = 80.dp, max = 180.dp), contentScale = ContentScale.Fit)
                    if (item.kind == "avatar_frame" && row.present) {
                        val parsedFrame = remember(item.localId, row.expectedSnapshot) {
                            runCatching { management.avatarFrameDefinition(item.id, row.expectedSnapshot) }.getOrNull()
                        }
                        if (parsedFrame != null) {
                            val assetMap = remember(parsedFrame.asset, owner) {
                                parsedFrame.asset?.let { name ->
                                    library.themes.asset(name).takeIf { it.isFile }?.let { mapOf(name to it.toURI().toString()) }
                                }.orEmpty()
                            }
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                Box(Modifier.size(84.dp), contentAlignment = Alignment.Center) {
                                    OrbisAvatarWithFrame(
                                        avatarSize = 44.dp,
                                        frame = parsedFrame,
                                        assets = assetMap,
                                    ) { clipMod ->
                                        Box(
                                            modifier = clipMod.background(Color(0xFFD9CFC2)),
                                            contentAlignment = Alignment.Center,
                                        ) { Text("✦", fontWeight = FontWeight.Bold, color = Color(0xFF4A3D31)) }
                                    }
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(if (parsedFrame.hasMotion()) "动态头像框 · 可随时佩戴或交给 AI 使用" else "静态头像框 · 可随时佩戴或交给 AI 使用",
                                        style = MaterialTheme.typography.bodySmall)
                                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        listOf("assistant" to "给 AI 戴", "user" to "给我戴", "both" to "双方同款").forEach { (role, label) ->
                                            OutlinedButton(
                                                enabled = !busy,
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                onClick = {
                                                    run {
                                                        withContext(Dispatchers.IO) { library.themes.setStandaloneAvatarFrame(role, parsedFrame) }
                                                        notice = "已佩戴「${item.metadata.title}」（$label）"
                                                    }
                                                },
                                            ) { Text(label) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (item.kind == "font" && row.present) {
                        val previewFamily = remember(item.localId, row.expectedSnapshot) {
                            runCatching {
                                me.rerere.rikkahub.ui.theme.loadCustomFontFamilyWithFallback(library.themes.fontAsset(item.localId))
                            }.getOrNull()
                        }
                        if (previewFamily != null) {
                            Text(
                                "春风吹过窗台 · 星星 · 啊啊啊啊啊 · Aa 0123",
                                fontFamily = previewFamily,
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                    }
                    if (item.kind == "popup_skin" && row.present) {
                        val loadedSkin = remember(item.localId, row.expectedSnapshot) {
                            runCatching { management.popupSkinDefinition(item.id, row.expectedSnapshot) }.getOrNull()
                        }
                        if (loadedSkin != null) {
                            val resolved = remember(loadedSkin) {
                                resolveOrbisFloatingCardStyle(presetKey = loadedSkin.definition.base, activeSkin = loadedSkin)
                            }
                            val settingsStore = remember { runCatching { GlobalContext.getOrNull()?.getOrNull<SettingsStore>() }.getOrNull() }
                            OrbisPopupSkinPreviewCard(
                                style = resolved,
                                modifier = Modifier.padding(vertical = 6.dp),
                            )
                            if (settingsStore != null) {
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = {
                                        run {
                                            settingsStore.update { cur ->
                                                cur.copy(
                                                    displaySetting = cur.displaySetting.copy(
                                                        floatingChatSkinId = loadedSkin.id,
                                                        floatingChatOpacity = null,
                                                        floatingChatTextColor = null,
                                                    )
                                                )
                                            }
                                            notice = "已启用弹窗美化「${loadedSkin.definition.name}」"
                                        }
                                    },
                                ) { Text("设为当前后台悬浮窗") }
                            }
                        }
                    }
                    if (item.kind == "character_pet" && row.present) {
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                run {
                                    val batch = withContext(Dispatchers.IO) {
                                        val bytes = management.characterPetBytes(item.id, row.expectedSnapshot)
                                        equipMarketCharacterPet(context, owner, bytes, item.metadata.title)
                                    }
                                    OrbisCharacterWidget.refresh(context)
                                    val savedNote = if (batch.autoSavedOriginal) "（原形象已自动存入衣柜）" else ""
                                    notice = "已将「${batch.activatedName ?: item.metadata.title}」存入形象衣柜并换装$savedNote。"
                                }
                            },
                        ) { Text("存入衣柜并换装") }
                    }
                    if (!row.present) Text("本机原件已移除，可清理此记录。")
                    else if (item.kind in setOf("image", "vector")) Text("当前 AI 可查看此素材，并在制作主题时使用。")
                    else if (item.kind == "avatar_frame") Text("当前 AI 可查看此头像框，并在设计或装扮时使用。")
                    else if (item.kind == "popup_skin") Text("仅用于后台展开后的悬浮回复窗，不改动侧边圆形头像与聊天主题。")
                    else if (item.kind == "character_pet") Text("官方桌宠与小部件形象包；点上方按钮即可一键存入衣柜并换装，保留立绘、台词与卡片背景。")
                    else if (item.kind == "font") Text("已保存到当前 AI 字体库；想切换（仅 AI 回复或全局）或恢复默认时告诉你的 AI 即可。")
                    if (row.localChanged) Text("本机副本已有修改。")
                    if (row.sharedRecordCount > 0) Text("另有下载来源共用这份素材，移除此记录会保留共用文件。")
                    else if (row.references.isNotEmpty()) Text(if (item.kind == "font") "该字体正被当前 AI 使用，请先恢复默认字体或切换其他字体后再删除。" else "仍被主题草稿或保留版本使用，移除引用后才可删除素材。")
                    when (row.deleteAction) {
                        "manage_plugin" -> TextButton(onClick = { plugins = true }) { Text("管理插件 · 授权、启用或卸载") }
                        "manage_theme" -> TextButton(onClick = { themes = true }) { Text("管理主题 · 编辑或删除") }
                        else -> TextButton(enabled = !busy && row.canDelete, onClick = { deleteItem = row }) { Text(when { row.sharedRecordCount > 0 -> "移除此来源记录"; row.present -> "删除素材"; else -> "清理已移除记录" }) }
                    }
                }
            }
        }
        if ((if (archiveTab) visiblePackages.size else maxOf(visibleSaved.size, pending.size)) > count) TextButton(onClick = { count += 40 }) { Text("显示更多") }
    }
    selected?.let { CreationImportDialog(owner, null, it, close = { selected = null; tick++ }) }
    deletePackage?.let { row -> AlertDialog(onDismissRequest = { deletePackage = null }, title = { Text("删除本机下载包？") },
        text = { Text("删除“${row.title}”的下载文件。已保存的素材、主题和插件仍保留；市场上的公开作品不变。") },
        confirmButton = { TextButton(enabled = !busy, onClick = { run {
            withContext(Dispatchers.IO) { management.deleteDownload(row.id, row.expectedSnapshot) }
            deletePackage = null; notice = "本机下载包已删除。"; tick++
        } }) { Text("删除下载包") } }, dismissButton = { TextButton({ deletePackage = null }) { Text("保留") } }) }
    deleteItem?.let { row -> AlertDialog(onDismissRequest = { deleteItem = null }, title = { Text(if (row.present) "删除这项本机素材？" else "清理已移除记录？") },
        text = { Text(if (row.present) "删除这条素材记录；其他来源或主题仍在使用的文件会保留。市场原件和下载包保持。" else "只清理这条下载来源记录。") },
        confirmButton = { TextButton(enabled = !busy, onClick = { run {
            val result = withContext(Dispatchers.IO) { management.deleteInstallation(row.installation.id, row.expectedSnapshot) }
            if (row.installation.kind == "popup_skin" && result.importedContentDeleted) {
                val settingsStore = runCatching { GlobalContext.getOrNull()?.getOrNull<SettingsStore>() }.getOrNull()
                if (settingsStore != null) {
                    settingsStore.update { cur ->
                        if (cur.displaySetting.floatingChatSkinId == row.installation.localId) {
                            cur.copy(displaySetting = cur.displaySetting.copy(floatingChatSkinId = null))
                        } else cur
                    }
                }
            }
            deleteItem = null; notice = if (row.installation.kind == "popup_skin" && result.importedContentDeleted) "弹窗皮肤已删除，若正在使用已自动回落默认款式。" else "本机素材记录已更新。"; tick++
        } }) { Text("确认删除") } }, dismissButton = { TextButton({ deleteItem = null }) { Text("保留") } }) }
    if (plugins) PluginLibraryPage(owner, "当前 AI", null, close = { plugins = false; tick++ })
    if (themes) CreationDialog("管理本机主题", close = { themes = false; tick++ }) { ThemePackageManager(owner) }
}

@Composable internal fun CreationLocalPackageRow(row: CreationLocalDownload, busy: Boolean, open: () -> Unit, remove: () -> Unit) {
    LetterSheet(modifier = Modifier.testTag("creation-local-download-${row.id}")) {
        Text(row.title, fontWeight = FontWeight.Bold)
        Text("${creationKindLabel(row.kind)} · ${row.itemCount} 项 · ${"%.1f".format(row.bytes / 1048576.0)} MB")
        Text(if (!row.available) "下载文件暂时不可用，可删除后重新下载。" else if (row.completed) "已保存到本机库" else if (row.kind == "plugin") "已下载 · 待安装到 Orbis" else "已下载 · 待保存到素材库")
        TextButton(enabled = !busy && row.available, onClick = open) { Text(if (row.kind == "plugin") "查看并安装插件" else "查看并保存") }
        TextButton(enabled = !busy, onClick = remove) { Text("删除下载包") }
    }
}

private fun localCreationError(failure: Exception): String = when (failure.message) {
    "theme_asset_in_use" -> "这项素材仍在使用中，请先移除主题草稿和保留版本中的引用。"
    "theme_font_in_use" -> "这款字体正被当前 AI 使用，请先恢复默认字体或切换其他字体后再删除。"
    "creation_local_changed" -> "本机内容刚刚发生变化，请刷新后再操作。"
    "creation_import_pending" -> "有一项导入尚未完成，请先完成或核对原来的导入。"
    else -> "本机作品暂时未能处理，请刷新后重试；原记录已保留。"
}
