package me.rerere.rikkahub.ui.pages.orbis

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.ChatVideoAttachmentMeta
import me.rerere.rikkahub.data.orbis.spaces.*
import me.rerere.rikkahub.ui.components.ui.OrbisVideoPlayerDialog
import org.koin.compose.koinInject
import java.text.DateFormat
import java.util.Date

private val spacePapers = linkedMapOf("letter" to "星笺", "kraft" to "牛皮纸", "floral" to "花笺", "journal" to "手账", "midnight" to "夜航")
private val spaceWalls = linkedMapOf("polaroid" to "拍立得", "album" to "相册", "hanging" to "悬挂", "collage" to "拼贴")
internal data class StoryEditor(val story: SpaceStory?, val field: String)
private data class SpaceReply(val post: SpacePost, val comment: SpaceComment? = null)

/** A native page, scoped to one assistant; never sends a model request on open. */
@Composable
fun OrbisCompanionSpacesPage(assistantId: String, assistantName: String, section: CompanionSpaceSection, onClose: () -> Unit) {
    OrbisInterfaceTheme { CompanionSpacesContent(assistantId, assistantName, section, onClose) }
}

@Composable
private fun CompanionSpacesContent(assistantId: String, assistantName: String, section: CompanionSpaceSection, onClose: () -> Unit) {
    val context = LocalContext.current
    val store = remember(assistantId) { OrbisCompanionSpacesStore.open(context, assistantId) }
    val revision by store.revisions.collectAsStateWithLifecycle()
    val settingsStore = koinInject<SettingsStore>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val assistant = settings.assistants.firstOrNull { it.id.toString() == assistantId }
    val humanName = settings.displaySetting.userNickname.ifBlank { "我" }
    val humanAvatar = assistant?.effectiveUserAvatar(settings.displaySetting.userAvatar) ?: settings.displaySetting.userAvatar
    val aiName = assistant?.name?.ifBlank { assistantName } ?: assistantName
    val aiAvatar = assistant?.avatar ?: Avatar.Dummy
    val scope = rememberCoroutineScope()
    var snapshot by remember(assistantId) { mutableStateOf<CompanionSpaceSnapshot?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var storyEditor by remember { mutableStateOf<StoryEditor?>(null) }
    var deleteStory by remember { mutableStateOf<SpaceStory?>(null) }
    var deletePhoto by remember { mutableStateOf<SpacePhoto?>(null) }
    var deletePost by remember { mutableStateOf<SpacePost?>(null) }
    var composePost by remember { mutableStateOf(false) }
    var reply by remember { mutableStateOf<SpaceReply?>(null) }
    var imagePreview by remember { mutableStateOf<String?>(null) }
    var photoPreviewId by remember { mutableStateOf<String?>(null) }
    var manualRefresh by remember { mutableIntStateOf(0) }
    var selectedAlbumId by rememberSaveable(assistantId) { mutableStateOf<String?>(null) } // null = all/shelf, "default" = default album, uuid = custom album
    var albumViewMode by rememberSaveable(assistantId) { mutableStateOf<String?>(null) } // null = auto ("albums" if albums exist else "all")
    var creatingAlbum by remember { mutableStateOf(false) }
    var editingAlbum by remember { mutableStateOf<SpaceAlbum?>(null) }
    var movingPhoto by remember { mutableStateOf<SpacePhoto?>(null) }
    var importingSticker by remember { mutableStateOf(false) }
    var aiVideoPermDialog by remember { mutableStateOf(false) }
    var secretTransferMenuOpen by remember { mutableStateOf(false) }
    var exportSingleStory by remember { mutableStateOf<SpaceStory?>(null) }
    var singleExportFormat by remember { mutableStateOf(SecretBaseExportFormat.TXT) }
    var pendingSingleStoryExport by remember { mutableStateOf<Pair<SpaceStory, SecretBaseExportFormat>?>(null) }
    var batchStoryExportOpen by remember { mutableStateOf(false) }
    var batchStoryExportFormat by remember { mutableStateOf(SecretBaseBatchExportFormat.TXT) }
    var pendingBatchStoryExport by remember { mutableStateOf<SecretBaseBatchExportFormat?>(null) }

    fun task(work: suspend () -> Unit) {
        if (busy) return
        busy = true; notice = null
        scope.launch {
            try { withContext(Dispatchers.IO) { work() }; snapshot = withContext(Dispatchers.IO) { store.snapshot() }; error = null }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { notice = companionSpaceError(failure) }
            finally { busy = false }
        }
    }
    LaunchedEffect(store, revision, manualRefresh) {
        try { snapshot = withContext(Dispatchers.IO) { store.snapshot() }; error = null }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = companionSpaceError(failure) }
    }
    val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) task { store.setCover(importCompanionSpaceImage(context, store, uri).id) }
    }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) task {
            val targetAlbum = selectedAlbumId?.takeIf { it != "default" }
            var imported = 0; var failed = 0
            for (uri in uris.take(30)) {
                try { store.addPhoto(importCompanionSpaceImage(context, store, uri).id, albumId = targetAlbum); imported++ }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failed++ }
            }
            notice = "已保存 $imported 张照片，原图片未改动。" + (if (failed > 0) "$failed 张未导入，请检查图片格式、大小和剩余空间。" else "") + if (uris.size > 30) "每批最多30张，剩余照片可再导入。" else ""
        }
    }
    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) task {
            val targetAlbum = selectedAlbumId?.takeIf { it != "default" }
            var imported = 0; var failed = 0; var lastReason: String? = null
            for (uri in uris.take(10)) {
                try {
                    val clip = importCompanionSpaceVideo(context, uri)
                    store.addVideoPhoto(
                        posterBytes = clip.posterJpegBytes,
                        videoBytes = clip.videoBytes,
                        videoMime = clip.mime,
                        durationMs = clip.durationMs,
                        albumId = targetAlbum,
                    )
                    imported++
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (e: Exception) {
                    failed++
                    lastReason = companionSpaceError(e)
                }
            }
            notice = buildString {
                if (imported > 0) append("已保存 $imported 段短视频，原视频未改动。")
                if (failed > 0) {
                    if (isNotEmpty()) append(" ")
                    append("$failed 段未导入（${lastReason ?: "仅支持 ≤90 秒且 ≤32 MB 的 MP4/MOV/WebM"}）。")
                }
                if (uris.size > 10) append(" 每批最多 10 段，剩余可再导入。")
            }
        }
    }
    val storyImportMimeTypes = remember {
        arrayOf(
            "text/plain",
            "text/markdown",
            "application/json",
            "application/zip",
            "application/x-zip-compressed",
            "application/octet-stream",
        )
    }
    fun queryDisplayName(uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    val storyImportPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) task {
            val allCandidates = mutableListOf<SpaceStoryImportCandidate>()
            var failedFiles = 0
            for (uri in uris) {
                try {
                    val name = queryDisplayName(uri)
                    val maxBytes = if (name?.endsWith(".zip", ignoreCase = true) == true) 32 * 1024 * 1024 else 16 * 1024 * 1024
                    val bytes = (context.contentResolver.openInputStream(uri) ?: error("space_import_invalid")).use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        while (true) {
                            val count = input.read(buf)
                            if (count < 0) break
                            require(out.size() + count <= maxBytes) { "space_import_too_large" }
                            out.write(buf, 0, count)
                        }
                        out.toByteArray()
                    }
                    val parsed = parseSecretBaseImportFile(name, bytes)
                    if (parsed.isEmpty()) failedFiles++ else allCandidates += parsed
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { failedFiles++ }
            }
            if (allCandidates.isEmpty()) {
                notice = "未识别到可导入的番外，支持 .txt、.md、.json 或 .zip 压缩包；原有番外未改动。"
            } else {
                val added = store.importStories(allCandidates)
                notice = "已导入 ${added.size} 篇番外" + if (failedFiles > 0) "（另有 $failedFiles 个文件未能读取）" else "" + "，原有番外未改动。"
            }
        }
    }
    val singleStoryExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { activityResult ->
        val request = pendingSingleStoryExport
        pendingSingleStoryExport = null
        val uri = activityResult.data?.data
        if (activityResult.resultCode == Activity.RESULT_OK && uri != null && uri.scheme == "content" && request != null) {
            val (story, format) = request
            task {
                val bytes = exportSecretBaseSingleStoryBytes(story, aiName, format)
                (context.contentResolver.openOutputStream(uri, "w") ?: error("space_storage_unavailable")).use { out ->
                    out.write(bytes)
                    out.flush()
                }
                notice = "已导出番外《${story.title}》（${format.extension.uppercase()}），本机原番外未改动。"
            }
        }
    }
    val batchStoryExportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { activityResult ->
        val format = pendingBatchStoryExport
        pendingBatchStoryExport = null
        val uri = activityResult.data?.data
        if (activityResult.resultCode == Activity.RESULT_OK && uri != null && uri.scheme == "content" && format != null) {
            task {
                val latest = store.snapshot().stories
                val count = (context.contentResolver.openOutputStream(uri, "w") ?: error("space_storage_unavailable")).use { out ->
                    exportSecretBaseBatch(latest, aiName, format, out).also { out.flush() }
                }
                notice = "已一键导出全部 $count 篇番外（${format.extension.uppercase()}），本机原番外未改动。"
            }
        }
    }
    val effectiveAlbumMode = albumViewMode ?: if (snapshot?.albums.orEmpty().isNotEmpty()) "albums" else "all"
    BackHandler {
        if (section == CompanionSpaceSection.PHOTOS && selectedAlbumId != null) {
            selectedAlbumId = null
        } else {
            onClose()
        }
    }
    val colors = MaterialTheme.colorScheme
    var photoAddMenuOpen by remember { mutableStateOf(false) }
    val activePhotoAlbum = if (section == CompanionSpaceSection.PHOTOS) {
        selectedAlbumId?.takeIf { it != "default" }?.let { id -> snapshot?.albums?.firstOrNull { it.id == id } }
    } else null
    val visiblePhotoCount = if (section == CompanionSpaceSection.PHOTOS) {
        snapshot?.photos?.let { all ->
            when (selectedAlbumId) {
                null -> all.size
                "default" -> all.count { it.albumId == null }
                else -> all.count { it.albumId == selectedAlbumId }
            }
        } ?: 0
    } else 0
    Surface(Modifier.fillMaxSize(), color = colors.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            if (section == CompanionSpaceSection.PHOTOS) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = {
                            if (selectedAlbumId != null) selectedAlbumId = null else onClose()
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(if (selectedAlbumId != null) "‹ 相册集" else "返回", fontSize = 13.sp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = when (selectedAlbumId) {
                                null -> section.title
                                "default" -> "日常主相册"
                                else -> activePhotoAlbum?.name ?: section.title
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "$aiName · $visiblePhotoCount 张",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    Box {
                        TextButton(
                            enabled = !busy && snapshot != null && error == null,
                            onClick = { photoAddMenuOpen = true },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text("＋ 导入", fontSize = 13.sp)
                        }
                        DropdownMenu(
                            expanded = photoAddMenuOpen,
                            onDismissRequest = { photoAddMenuOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("从手机相册导入照片") },
                                onClick = {
                                    photoAddMenuOpen = false
                                    photoPicker.launch(arrayOf("image/*"))
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("从手机导入短视频（≤90秒）") },
                                onClick = {
                                    photoAddMenuOpen = false
                                    videoPicker.launch(arrayOf("video/mp4", "video/webm", "video/quicktime", "video/*"))
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("从本机表情包导入") },
                                onClick = {
                                    photoAddMenuOpen = false
                                    importingSticker = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("新建分类相册") },
                                onClick = {
                                    photoAddMenuOpen = false
                                    creatingAlbum = true
                                },
                            )
                            DropdownMenuItem(
                                text = {
                                    val allowed = snapshot?.allowAiVideoSave == true
                                    Text("AI 存入短视频：${if (allowed) "已开启" else "已关闭"}")
                                },
                                onClick = {
                                    photoAddMenuOpen = false
                                    aiVideoPermDialog = true
                                },
                            )
                            if (activePhotoAlbum != null) {
                                DropdownMenuItem(
                                    text = { Text("编辑当前相册") },
                                    onClick = {
                                        photoAddMenuOpen = false
                                        editingAlbum = activePhotoAlbum
                                    },
                                )
                            }
                        }
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onClose) { Text("返回") }
                    Column(Modifier.weight(1f)) {
                        Text(section.title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text("内容归属：$aiName · 只属于你们的空间", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                    if (section == CompanionSpaceSection.SECRET) {
                        val storyCount = snapshot?.stories?.size ?: 0
                        Box {
                            TextButton(
                                enabled = !busy && snapshot != null && error == null,
                                onClick = { secretTransferMenuOpen = true },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            ) { Text("导入导出") }
                            DropdownMenu(expanded = secretTransferMenuOpen, onDismissRequest = { secretTransferMenuOpen = false }) {
                                DropdownMenuItem(
                                    text = { Text("一键导出全部番外（$storyCount 篇）") },
                                    enabled = !busy && storyCount > 0,
                                    onClick = {
                                        secretTransferMenuOpen = false
                                        batchStoryExportFormat = SecretBaseBatchExportFormat.TXT
                                        batchStoryExportOpen = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("导入番外 (.txt/.md/.json/.zip)") },
                                    enabled = !busy,
                                    onClick = {
                                        secretTransferMenuOpen = false
                                        storyImportPicker.launch(storyImportMimeTypes)
                                    },
                                )
                            }
                        }
                    }
                    TextButton(enabled = !busy && snapshot != null && error == null, onClick = {
                        when (section) {
                            CompanionSpaceSection.SECRET -> storyEditor = StoryEditor(null, "prompt")
                            CompanionSpaceSection.SOCIAL -> composePost = true
                            CompanionSpaceSection.PHOTOS -> photoPicker.launch(arrayOf("image/*"))
                        }
                    }) { Text("＋ 新建") }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            notice?.let { Text(it, Modifier.padding(12.dp), color = colors.primary, style = MaterialTheme.typography.bodySmall) }
            if (error != null) {
                Text(error.orEmpty(), Modifier.padding(20.dp), color = colors.error)
                TextButton(onClick = { manualRefresh++ }) { Text("重试读取") }
            } else snapshot?.let { state ->
                when (section) {
                    CompanionSpaceSection.SECRET -> SecretBaseContent(
                        state = state,
                        busy = busy,
                        onEdit = { story, field -> storyEditor = StoryEditor(story, field) },
                        onDelete = { deleteStory = it },
                        onPin = { story -> task { store.setStoryPinned(story.id, !story.pinned) } },
                        onExport = { story ->
                            singleExportFormat = SecretBaseExportFormat.TXT
                            exportSingleStory = story
                        },
                    )
                    CompanionSpaceSection.SOCIAL -> SharedSpaceContent(state, store, humanName, humanAvatar, aiName, aiAvatar, busy,
                        onCover = { coverPicker.launch(arrayOf("image/*")) }, onLike = { post -> task { store.likePost(post.id, "human", "human" !in post.likes) } },
                        onComment = { post, comment -> reply = SpaceReply(post, comment) }, onDelete = { deletePost = it }, onImage = { imagePreview = it })
                    CompanionSpaceSection.PHOTOS -> PhotoWallContent(
                        state = state,
                        store = store,
                        busy = busy,
                        onStyle = { style ->
                            val curAlbum = selectedAlbumId?.takeIf { it != "default" }?.let { id -> state.albums.firstOrNull { it.id == id } }
                            if (curAlbum != null) task { store.updateAlbum(curAlbum.id, wallStyle = style) }
                            else task { store.setWallStyle(style) }
                        },
                        onAdd = { photoPicker.launch(arrayOf("image/*")) },
                        onNote = { photo, note -> task { store.setPhotoNote(photo.id, note, photo.revision) } },
                        onMove = { photo, target -> task { store.movePhoto(photo.id, target) } },
                        onDelete = { deletePhoto = it },
                        onImage = { imagePreview = it },
                        onPhotoPreview = { photoPreviewId = it.id },
                        albumMode = effectiveAlbumMode,
                        selectedAlbumId = selectedAlbumId,
                        onSwitchAlbumMode = { mode -> albumViewMode = mode; if (mode == "all") selectedAlbumId = null },
                        onSelectAlbum = { id -> selectedAlbumId = id },
                        onCreateAlbum = { creatingAlbum = true },
                        onEditAlbum = { editingAlbum = it },
                        onMovePhotoToAlbum = { movingPhoto = it },
                        onImportFromStickers = { importingSticker = true },
                    )
                }
            } ?: Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        }
    }
    storyEditor?.let { edit -> SpaceStoryEditor(
        edit = edit,
        busy = busy,
        onClose = { storyEditor = null },
        onExport = edit.story?.let { currentStory ->
            {
                singleExportFormat = SecretBaseExportFormat.TXT
                exportSingleStory = currentStory
            }
        },
        onSave = { title, prompt, body, paper ->
            task {
                if (edit.field == "body" && edit.story != null) store.writeStoryBody(edit.story.id, body, edit.story.revision)
                else store.saveHumanStory(title, prompt, paper, edit.story?.id, edit.story?.revision)
                storyEditor = null
            }
        },
    ) }
    exportSingleStory?.let { story ->
        SecretBaseSingleExportDialog(
            storyTitle = story.title,
            selected = singleExportFormat,
            onSelect = { singleExportFormat = it },
            onDismiss = { exportSingleStory = null },
            onConfirm = { chosen ->
                exportSingleStory = null
                pendingSingleStoryExport = story to chosen
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = chosen.mimeType
                    putExtra(Intent.EXTRA_TITLE, secretBaseSuggestedSingleFileName(story.title, chosen))
                }
                singleStoryExportLauncher.launch(intent)
            },
        )
    }
    if (batchStoryExportOpen) {
        SecretBaseBatchExportDialog(
            storyCount = snapshot?.stories?.size ?: 0,
            selected = batchStoryExportFormat,
            onSelect = { batchStoryExportFormat = it },
            onDismiss = { batchStoryExportOpen = false },
            onConfirm = { chosen ->
                batchStoryExportOpen = false
                pendingBatchStoryExport = chosen
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = chosen.mimeType
                    putExtra(Intent.EXTRA_TITLE, secretBaseSuggestedBatchFileName(aiName, chosen))
                }
                batchStoryExportLauncher.launch(intent)
            },
        )
    }
    deleteStory?.let { story -> SpaceDeleteDialog("删除番外《${story.title}》？", busy, { deleteStory = null }) { task { store.deleteStory(story.id, story.revision); deleteStory = null } } }
    deletePhoto?.let { photo -> SpaceDeleteDialog("从照片墙删除这张照片？", busy, { deletePhoto = null }) { task { store.deletePhoto(photo.id); deletePhoto = null } } }
    deletePost?.let { post -> SpaceDeleteDialog("删除这条动态及其点赞、评论？", busy, { deletePost = null }) { task { store.deletePost(post.id, "human"); deletePost = null } } }
    if (composePost) SpacePostComposer(store, busy, { composePost = false }) { text, ids -> task { store.publishPost("human", text, ids); composePost = false } }
    reply?.let { target ->
        var text by remember(target) { mutableStateOf("") }
        AlertDialog(onDismissRequest = { if (!busy) reply = null }, title = { Text(if (target.comment == null) "写评论" else "回复${if (target.comment.actor == "human") humanName else aiName}") },
            text = { OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), minLines = 3, maxLines = 8, placeholder = { Text("把想说的话留在这里……") }) },
            confirmButton = { TextButton(enabled = !busy && text.isNotBlank(), onClick = { task { store.commentPost(target.post.id, "human", text, target.comment?.id); reply = null } }) { Text("发送") } },
            dismissButton = { TextButton(enabled = !busy, onClick = { reply = null }) { Text("取消") } })
    }
    snapshot?.photos?.firstOrNull { it.id == photoPreviewId }?.let { previewPhoto ->
        val activeAlbum = selectedAlbumId?.takeIf { it != "default" }?.let { id -> snapshot?.albums?.firstOrNull { it.id == id } }
        PhotoWallPreviewDialog(
            photo = previewPhoto,
            store = store,
            aiName = aiName,
            busy = busy,
            onDismiss = { photoPreviewId = null },
            onSaveNote = { newNote -> task { store.setPhotoNote(previewPhoto.id, newNote, previewPhoto.revision) } },
            onMoveToAlbum = { movingPhoto = previewPhoto },
            onSetAsAlbumCover = activeAlbum?.let { album ->
                { task { store.updateAlbum(album.id, coverMediaId = previewPhoto.mediaId); notice = "已设为「${album.name}」封面。" } }
            },
        )
    }
    if (creatingAlbum || editingAlbum != null) {
        val target = editingAlbum
        SpaceAlbumEditorDialog(
            initial = target,
            busy = busy,
            onDismiss = { creatingAlbum = false; editingAlbum = null },
            onSave = { name, desc, tone, style, pinned ->
                task {
                    if (target == null) {
                        val created = store.createAlbum(name, desc, tone, style, pinned)
                        albumViewMode = "albums"
                        selectedAlbumId = created.id
                        notice = "已创建相册「${created.name}」。"
                    } else {
                        store.updateAlbum(
                            id = target.id,
                            name = name,
                            description = desc,
                            tone = tone,
                            wallStyle = style,
                            clearWallStyle = style == null,
                            pinned = pinned,
                        )
                        notice = "已更新相册「$name」。"
                    }
                    creatingAlbum = false
                    editingAlbum = null
                }
            },
            onDelete = target?.let { album ->
                {
                    task {
                        store.deleteAlbum(album.id, deletePhotos = false)
                        if (selectedAlbumId == album.id) selectedAlbumId = null
                        editingAlbum = null
                        notice = "已删除相册「${album.name}」，原有照片已安全移回主相册。"
                    }
                }
            },
        )
    }
    movingPhoto?.let { photo ->
        MovePhotoToAlbumDialog(
            photo = photo,
            albums = snapshot?.albums.orEmpty(),
            busy = busy,
            onDismiss = { movingPhoto = null },
            onSelect = { targetAlbumId ->
                task {
                    store.setPhotoAlbum(photo.id, targetAlbumId)
                    movingPhoto = null
                    notice = "已移动照片到所选相册。"
                }
            },
        )
    }
    if (importingSticker) {
        val curAlbum = selectedAlbumId?.takeIf { it != "default" }?.let { id -> snapshot?.albums?.firstOrNull { it.id == id } }
        ImportStickerToPhotoWallDialog(
            targetAlbumName = curAlbum?.name ?: "日常主相册",
            busy = busy,
            onDismiss = { importingSticker = false },
            onSelectSticker = { sticker ->
                task {
                    val repo = me.rerere.rikkahub.data.orbis.OrbisStickers.open(context.applicationContext)
                    val file = repo.fileForId(sticker.id) ?: error("space_sticker_not_found")
                    val normalized = normalizeCompanionSpaceImage(file.readBytes())
                    val (_, dup) = store.importStickerPhoto(
                        bytes = normalized,
                        stickerId = sticker.id,
                        note = sticker.tags.joinToString(" "),
                        albumId = curAlbum?.id,
                    )
                    importingSticker = false
                    notice = if (dup) "这张表情包已经在照片墙里啦，未重复添加。" else "已从表情包库导入到「${curAlbum?.name ?: "日常主相册"}」。"
                }
            },
        )
    }
    if (aiVideoPermDialog) {
        val currentlyAllowed = snapshot?.allowAiVideoSave == true
        AlertDialog(
            onDismissRequest = { aiVideoPermDialog = false },
            title = { Text("AI 存入短视频权限") },
            text = {
                Text(
                    if (currentlyAllowed) "当前已允许「$aiName」经审批把聊天中的短视频（≤90 秒、≤32 MB）存入照片墙。关闭后 AI 只能查看列表，无法写入短视频。"
                    else "默认关闭。开启后允许「$aiName」在经过你审批的前提下，把当前对话里的短视频（≤90 秒、≤32 MB，上限 120 段）收藏进照片墙。",
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        aiVideoPermDialog = false
                        val next = !currentlyAllowed
                        task {
                            store.setAllowAiVideoSave(next)
                            notice = if (next) "已允许「$aiName」经审批存入短视频到照片墙。" else "已关闭 AI 存入短视频权限。"
                        }
                    },
                ) { Text(if (currentlyAllowed) "关闭权限" else "开启权限") }
            },
            dismissButton = {
                TextButton(onClick = { aiVideoPermDialog = false }) { Text("取消") }
            },
        )
    }
    imagePreview?.let { id -> Dialog(onDismissRequest = { imagePreview = null }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        OrbisFullScreenDialogBars(lightSystemBars = false)
        Surface(Modifier.fillMaxSize(), color = Color.Black) {
            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                AsyncImage(model = runCatching { store.mediaFile(id) }.getOrNull(), contentDescription = "照片原图", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                TextButton(onClick = { imagePreview = null }, modifier = Modifier.align(Alignment.TopEnd)) { Text("关闭", color = Color.White) }
            }
        }
    } }
}

@Composable
internal fun PhotoWallPreviewDialog(
    photo: SpacePhoto,
    store: OrbisCompanionSpacesStore,
    aiName: String,
    busy: Boolean = false,
    onDismiss: () -> Unit,
    onSaveNote: ((String) -> Unit)? = null,
    onMoveToAlbum: (() -> Unit)? = null,
    onSetAsAlbumCover: (() -> Unit)? = null,
) {
    var showBack by remember(photo.id) { mutableStateOf(false) }
    var editingBackNote by remember(photo.id) { mutableStateOf(false) }
    var draftNote by remember(photo.id, photo.revision) { mutableStateOf(photo.note) }
    var zoomScale by remember(photo.id) { mutableFloatStateOf(1f) }
    var panOffset by remember(photo.id) { mutableStateOf(Offset.Zero) }
    var playingVideo by remember(photo.id) { mutableStateOf(false) }
    val angle by animateFloatAsState(
        targetValue = if (showBack) 180f else 0f,
        animationSpec = tween(durationMillis = 360),
        label = "photoPreviewFlip",
    )
    val isBack = angle >= 90f
    val file = remember(store, photo.mediaId) { runCatching { store.mediaFile(photo.mediaId) }.getOrNull() }
    val videoFile = remember(store, photo.videoMediaId) { photo.videoMediaId?.let { vid -> runCatching { store.mediaFile(vid) }.getOrNull() } }
    val videoMime = remember(store, photo.videoMediaId) { photo.videoMediaId?.let { vid -> runCatching { store.mediaMeta(vid)?.mime }.getOrNull() } }
    val ambient = rememberPhotoAmbientColor(photo.mediaId, store, Color(0xFF1A181B))
    val paperBg = Color(0xFFFFFCF4)
    val paperInk = Color(0xFF3F3637)
    val paperMuted = Color(0xFF8A7C75)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        OrbisFullScreenDialogBars(lightSystemBars = false)
        BackHandler(enabled = showBack || zoomScale > 1.01f) {
            if (showBack) {
                editingBackNote = false
                showBack = false
            } else {
                zoomScale = 1f
                panOffset = Offset.Zero
            }
        }
        if (playingVideo && videoFile != null) {
            OrbisVideoPlayerDialog(
                videoUrl = Uri.fromFile(videoFile).toString(),
                videoMeta = ChatVideoAttachmentMeta(
                    videoRef = photo.id,
                    durationMs = photo.videoDurationMs ?: 0L,
                    mimeType = videoMime ?: "video/mp4",
                ),
                onDismiss = { playingVideo = false },
            )
        }
        Surface(Modifier.fillMaxSize(), color = Color(0xFF0E0E10)) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.radialGradient(
                            colors = listOf(ambient.copy(alpha = 0.36f), Color(0xFF0E0E10)),
                            radius = 1100f,
                        )
                    ),
            ) {
                Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = when {
                                photo.isVideo && isBack -> "短视频背面"
                                photo.isVideo -> "短视频正面"
                                isBack -> "照片背面"
                                else -> "照片正面"
                            },
                            color = Color.White.copy(alpha = 0.88f),
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f).padding(start = 6.dp),
                        )
                        if (!isBack && onMoveToAlbum != null) {
                            Surface(
                                onClick = onMoveToAlbum,
                                shape = RoundedCornerShape(999.dp),
                                color = Color.White.copy(alpha = 0.12f),
                            ) {
                                Text(
                                    text = "归类",
                                    color = Color.White.copy(alpha = 0.92f),
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                )
                            }
                        }
                        if (!isBack && onSetAsAlbumCover != null) {
                            Surface(
                                onClick = onSetAsAlbumCover,
                                shape = RoundedCornerShape(999.dp),
                                color = Color.White.copy(alpha = 0.12f),
                            ) {
                                Text(
                                    text = "设封面",
                                    color = Color.White.copy(alpha = 0.92f),
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                )
                            }
                        }
                        Surface(
                            onClick = { showBack = !showBack; editingBackNote = false },
                            shape = RoundedCornerShape(999.dp),
                            color = if (isBack) Color(0xFFFFF4DC) else Color.White.copy(alpha = 0.16f),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.35f)),
                            modifier = Modifier.testTag("space-photo-preview-flip"),
                        ) {
                            Text(
                                text = if (isBack) "看正面" else "看背面",
                                color = if (isBack) paperInk else Color.White,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 6.dp),
                            )
                        }
                        TextButton(
                            onClick = onDismiss,
                            modifier = Modifier.testTag("space-photo-preview-close"),
                        ) {
                            Text("关闭", color = Color.White)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .graphicsLayer {
                                rotationY = angle
                                cameraDistance = 18 * density
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (!isBack) {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .pointerInput(photo.id) {
                                            detectTapGestures(
                                                onDoubleTap = {
                                                    if (zoomScale > 1.05f) {
                                                        zoomScale = 1f
                                                        panOffset = Offset.Zero
                                                    } else {
                                                        zoomScale = 2.4f
                                                    }
                                                },
                                            )
                                        }
                                        .pointerInput(photo.id) {
                                            detectTransformGestures { _, pan, zoom, _ ->
                                                val nextScale = (zoomScale * zoom).coerceIn(1f, 4f)
                                                zoomScale = nextScale
                                                panOffset = if (nextScale <= 1.01f) {
                                                    Offset.Zero
                                                } else {
                                                    val maxX = size.width * (nextScale - 1f) / 2f
                                                    val maxY = size.height * (nextScale - 1f) / 2f
                                                    Offset(
                                                        (panOffset.x + pan.x).coerceIn(-maxX, maxX),
                                                        (panOffset.y + pan.y).coerceIn(-maxY, maxY),
                                                    )
                                                }
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    AsyncImage(
                                        model = file,
                                        contentDescription = if (photo.isVideo) "短视频封面" else "照片原图",
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .graphicsLayer {
                                                scaleX = zoomScale
                                                scaleY = zoomScale
                                                translationX = panOffset.x
                                                translationY = panOffset.y
                                            },
                                    )
                                    if (photo.isVideo) {
                                        Surface(
                                            onClick = { if (videoFile != null) playingVideo = true },
                                            enabled = videoFile != null,
                                            shape = RoundedCornerShape(999.dp),
                                            color = Color.Black.copy(alpha = 0.68f),
                                            border = BorderStroke(1.2.dp, Color.White.copy(alpha = 0.75f)),
                                            modifier = Modifier
                                                .align(Alignment.Center)
                                                .testTag("space-photo-preview-play-video"),
                                        ) {
                                            Text(
                                                text = if (videoFile != null) "▶ 播放短视频（${formatSpaceVideoDuration(photo.videoDurationMs)}）" else "短视频文件缺失",
                                                color = Color.White,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.Medium,
                                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 11.dp),
                                            )
                                        }
                                    }
                                }
                                if (photo.note.isNotBlank()) {
                                    Surface(
                                        onClick = { showBack = true },
                                        shape = RoundedCornerShape(14.dp),
                                        color = Color.White.copy(alpha = 0.12f),
                                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f)),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 12.dp, bottom = 4.dp)
                                            .testTag("space-photo-preview-note-hint"),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Text(
                                                text = photo.note.replace('\n', ' '),
                                                color = Color.White.copy(alpha = 0.9f),
                                                style = MaterialTheme.typography.bodySmall,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Text(
                                                text = "看背面 ›",
                                                color = Color(0xFFFFE5B4),
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.Medium,
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            Surface(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 6.dp, vertical = 8.dp)
                                    .graphicsLayer { rotationY = 180f }
                                    .testTag("space-photo-preview-back"),
                                shape = RoundedCornerShape(16.dp),
                                color = paperBg,
                                contentColor = paperInk,
                                border = BorderStroke(1.dp, Color(0xFFE3D7C6)),
                                shadowElevation = 10.dp,
                            ) {
                                Column(Modifier.fillMaxSize().padding(22.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Column {
                                            Text(
                                                text = "照片背面",
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = paperInk,
                                            )
                                            Text(
                                                text = "${aiName.ifBlank { "伙伴" }}与你的留念备注",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = paperMuted,
                                            )
                                        }
                                        if (onSaveNote != null && !editingBackNote) {
                                            TextButton(onClick = { draftNote = photo.note; editingBackNote = true }) {
                                                Text("写备注", color = paperInk)
                                            }
                                        } else {
                                            Text("✦", fontSize = 18.sp, color = paperMuted.copy(alpha = 0.7f))
                                        }
                                    }
                                    HorizontalDivider(
                                        modifier = Modifier.padding(vertical = 14.dp),
                                        color = paperMuted.copy(alpha = 0.22f),
                                    )
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth()
                                            .verticalScroll(rememberScrollState()),
                                    ) {
                                        if (editingBackNote && onSaveNote != null) {
                                            OutlinedTextField(
                                                value = draftNote,
                                                onValueChange = { draftNote = it },
                                                modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp),
                                                placeholder = { Text("把这一刻的心情写在照片背面……") },
                                                colors = OutlinedTextFieldDefaults.colors(
                                                    focusedTextColor = paperInk,
                                                    unfocusedTextColor = paperInk,
                                                ),
                                            )
                                        } else if (photo.note.isNotBlank()) {
                                            SelectionContainer {
                                                Text(
                                                    text = photo.note,
                                                    color = paperInk,
                                                    fontSize = 16.sp,
                                                    lineHeight = 26.sp,
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .testTag("space-photo-preview-back-note"),
                                                )
                                            }
                                        } else {
                                            Text(
                                                text = "照片背面还是空白的。\n点击右上角「写备注」即可留下这一刻的话。",
                                                color = paperMuted,
                                                style = MaterialTheme.typography.bodyMedium,
                                                lineHeight = 24.sp,
                                                modifier = Modifier.padding(top = 12.dp),
                                            )
                                        }
                                    }
                                    Spacer(Modifier.height(12.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.End,
                                    ) {
                                        if (editingBackNote && onSaveNote != null) {
                                            TextButton(onClick = { editingBackNote = false }) { Text("取消", color = paperMuted) }
                                            TextButton(
                                                enabled = !busy && draftNote != photo.note,
                                                onClick = {
                                                    onSaveNote(draftNote)
                                                    editingBackNote = false
                                                },
                                            ) { Text("保存备注", color = paperInk, fontWeight = FontWeight.SemiBold) }
                                        } else {
                                            TextButton(onClick = { showBack = false }) {
                                                Text("↩ 翻回照片正面", color = paperMuted)
                                            }
                                        }
                                    }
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
internal fun SecretBaseContent(
    state: CompanionSpaceSnapshot,
    busy: Boolean,
    onEdit: (SpaceStory?, String) -> Unit,
    onDelete: (SpaceStory) -> Unit,
    onPin: (SpaceStory) -> Unit,
    onExport: (SpaceStory) -> Unit = {},
) {
    LazyVerticalGrid(columns = GridCells.Adaptive(150.dp), modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        items(state.stories.sortedWith(spaceStoryOrder), key = { it.id }) { story ->
            var revealed by remember(story.id) { mutableStateOf(false) }
            var drag by remember(story.id) { mutableFloatStateOf(0f) }
            Box(Modifier.pointerInput(story.id) { detectHorizontalDragGestures(onDragStart = { drag = 0f }, onHorizontalDrag = { change, amount ->
                change.consume(); drag += amount; if (drag < -70) revealed = true; if (drag > 70) revealed = false
            }) }) {
                SpacePaper(story.paper, Modifier.fillMaxWidth().heightIn(min = 244.dp).testTag("story-${story.id}")) {
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("✦", fontSize = 24.sp); Spacer(Modifier.width(6.dp)); Text(story.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(enabled = !busy, onClick = { onPin(story) }, modifier = Modifier.testTag("story-pin-${story.id}"), contentPadding = PaddingValues(horizontal = 0.dp), colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)) {
                                Text(if (story.pinned) "已置顶 · 取消" else "置顶", color = LocalContentColor.current)
                            }
                            TextButton(enabled = !busy, onClick = { onExport(story) }, contentPadding = PaddingValues(horizontal = 4.dp), colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)) {
                                Text("导出", color = LocalContentColor.current.copy(alpha = .85f), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        StoryCollapsedField("原番外指令", story.prompt) { onEdit(story, "prompt") }
                        HorizontalDivider(Modifier.padding(vertical = 12.dp), color = LocalContentColor.current.copy(alpha = .15f))
                        StoryCollapsedField("番外正文", story.body.ifBlank { "等待故事落笔……" }) { onEdit(story, "body") }
                        Spacer(Modifier.height(12.dp))
                        if (revealed) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { revealed = false }) { Text("收起") }
                            TextButton(enabled = !busy, onClick = { onDelete(story) }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                        } else Text("向左滑动可删除", style = MaterialTheme.typography.labelSmall, modifier = Modifier.clickable { revealed = true }, color = LocalContentColor.current.copy(alpha = .55f))
                    }
                }
            }
        }
        item { Surface(onClick = { onEdit(null, "prompt") }, modifier = Modifier.height(244.dp), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = .55f)) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.Center) { Text("✧", fontSize = 36.sp); Spacer(Modifier.height(14.dp)); Text("写一封番外邀请", fontWeight = FontWeight.SemiBold); Spacer(Modifier.height(8.dp)); Text("主线之外，给想象留一页空白。", style = MaterialTheme.typography.bodySmall) }
        } }
    }
}

@Composable
private fun StoryCollapsedField(title: String, content: String, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp)) {
        Text(title, style = MaterialTheme.typography.labelSmall, color = LocalContentColor.current.copy(alpha = .7f))
        Spacer(Modifier.height(5.dp))
        Text(content.substringBefore('\n').substringBefore('。').let { if (it.length < content.length) "$it…" else it }, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SpacePaper(paper: String, modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val background = when (paper) { "kraft" -> Color(0xFFE8D6B6); "floral" -> Color(0xFFF9F0F2); "journal" -> Color(0xFFF0F2E8); "midnight" -> Color(0xFF252A43); else -> Color(0xFFFBF7EE) }
    val ink = if (paper == "midnight") Color(0xFFF5EBD9) else Color(0xFF493F43)
    Surface(modifier, shape = RoundedCornerShape(18.dp), color = background, contentColor = ink, shadowElevation = 2.dp) {
        Box {
            Canvas(Modifier.matchParentSize()) {
                when (paper) {
                    "letter" -> { var y = 52.dp.toPx(); while (y < size.height) { drawLine(ink.copy(alpha = .06f), Offset(0f, y), Offset(size.width, y), 1f); y += 26.dp.toPx() } }
                    "journal" -> { var x = 0f; while (x < size.width) { var y = 0f; while (y < size.height) { drawCircle(ink.copy(alpha = .10f), 1f, Offset(x, y)); y += 16.dp.toPx() }; x += 16.dp.toPx() } }
                    "floral" -> { for (i in 0..5) drawCircle(Color(0xFFD1A0AD).copy(alpha = .14f), 16.dp.toPx(), Offset(size.width - 18.dp.toPx() + (i % 2) * 15.dp.toPx(), (i * 43).dp.toPx())) }
                    "midnight" -> { for (i in 0..18) drawCircle(Color(0xFFEBD5A7).copy(alpha = .18f), (1 + i % 2).toFloat(), Offset(size.width * ((i * 37 % 97) / 97f), size.height * ((i * 23 % 89) / 89f))) }
                    else -> { drawLine(ink.copy(alpha = .13f), Offset(14.dp.toPx(), 0f), Offset(14.dp.toPx(), size.height), 1f) }
                }
            }
            content()
        }
    }
}

@Composable
internal fun SpaceStoryEditor(
    edit: StoryEditor,
    busy: Boolean,
    onClose: () -> Unit,
    onSave: (String, String, String, String) -> Unit,
    onExport: (() -> Unit)? = null,
) {
    var title by remember(edit) { mutableStateOf(edit.story?.title.orEmpty()) }
    var prompt by remember(edit) { mutableStateOf(edit.story?.prompt.orEmpty()) }
    var body by remember(edit) { mutableStateOf(edit.story?.body.orEmpty()) }
    var paper by remember(edit) { mutableStateOf(edit.story?.paper ?: "letter") }
    val isBody = edit.field == "body"
    Dialog(onDismissRequest = { if (!busy) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        OrbisFullScreenDialogBars()
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !busy, onClick = onClose) { Text("返回") }
                    Text(if (isBody) "番外正文" else "原番外指令", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    if (onExport != null) {
                        TextButton(enabled = !busy, onClick = onExport) { Text("导出") }
                    }
                    TextButton(enabled = !busy && (isBody || title.isNotBlank() && prompt.isNotBlank()), onClick = { onSave(title, prompt, body, paper) }) { Text("保存") }
                }
                if (!isBody) {
                    OutlinedTextField(title, { title = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("space-story-title"), label = { Text("番外标题") }, singleLine = true)
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        spacePapers.forEach { (key, name) -> FilterChip(selected = key == paper, onClick = { paper = key }, label = { Text(name) }) }
                    }
                }
                SpacePaper(paper, Modifier.weight(1f).fillMaxWidth().padding(12.dp)) {
                    OutlinedTextField(value = if (isBody) body else prompt, onValueChange = { if (isBody) body = it else prompt = it },
                        modifier = Modifier.fillMaxSize().testTag("space-story-text"), placeholder = { Text(if (isBody) "AI 的番外故事会写在这里，你也可以编辑。" else "写下人物、世界与情节的起点……\n这部分只由你编辑，AI 可以阅读但不能改写。") },
                        colors = OutlinedTextFieldDefaults.colors(focusedTextColor = LocalContentColor.current, unfocusedTextColor = LocalContentColor.current, focusedBorderColor = Color.Transparent, unfocusedBorderColor = Color.Transparent))
                }
            }
        }
        OrbisGlobalDialogFloatingChatOverlay()
    }
}

@Composable
internal fun SharedSpaceContent(state: CompanionSpaceSnapshot, store: OrbisCompanionSpacesStore,
    humanName: String, humanAvatar: Avatar, aiName: String, aiAvatar: Avatar, busy: Boolean,
    onCover: () -> Unit, onLike: (SpacePost) -> Unit, onComment: (SpacePost, SpaceComment?) -> Unit, onDelete: (SpacePost) -> Unit, onImage: (String) -> Unit) {
    val accent = MaterialTheme.colorScheme.primary
    fun name(actor: String) = if (actor == "human") humanName else aiName
    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Box(Modifier.fillMaxWidth().height(270.dp)) {
                Box(Modifier.fillMaxWidth().height(232.dp).background(Brush.linearGradient(listOf(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.tertiaryContainer))).clickable(enabled = !busy, onClick = onCover)) {
                    state.coverMediaId?.let { AsyncImage(model = runCatching { store.mediaFile(it) }.getOrNull(), contentDescription = "共同空间封面，点击更换", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                        ?: Column(Modifier.align(Alignment.Center)) { Text("✦  OUR LITTLE UNIVERSE  ✦", letterSpacing = 2.sp, style = MaterialTheme.typography.labelMedium); Spacer(Modifier.height(10.dp)); Text("把平凡的日子，留在一起。", style = MaterialTheme.typography.titleMedium) }
                    Text("轻触更换封面", Modifier.align(Alignment.TopEnd).padding(12.dp).background(MaterialTheme.colorScheme.surface.copy(alpha = .8f), RoundedCornerShape(12.dp)).padding(8.dp), style = MaterialTheme.typography.labelSmall)
                }
                Row(Modifier.align(Alignment.BottomEnd).padding(end = 22.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(humanName, fontWeight = FontWeight.Bold, modifier = Modifier.background(MaterialTheme.colorScheme.surface.copy(alpha = .9f), RoundedCornerShape(10.dp)).padding(10.dp))
                    Spacer(Modifier.width(12.dp)); SpaceAvatar(humanName, humanAvatar, Modifier.size(76.dp).clip(RoundedCornerShape(16.dp)).border(3.dp, MaterialTheme.colorScheme.surface, RoundedCornerShape(16.dp)))
                }
            }
        }
        if (state.posts.isEmpty()) item { Text("还没有动态。发布第一条，或邀请 $aiName 留下一段日常。", Modifier.padding(28.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        items(state.posts.sortedByDescending { it.createdAt }, key = { it.id }) { post ->
            var expanded by remember(post.id) { mutableStateOf(false) }
            Row(Modifier.padding(horizontal = 18.dp, vertical = 16.dp)) {
                SpaceAvatar(name(post.actor), if (post.actor == "human") humanAvatar else aiAvatar, Modifier.size(42.dp).clip(RoundedCornerShape(9.dp)))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(name(post.actor), color = accent, fontWeight = FontWeight.SemiBold)
                    if (post.text.isNotEmpty()) SelectionContainer { Text(post.text, Modifier.padding(vertical = 7.dp).clickable { expanded = !expanded }, maxLines = if (expanded) Int.MAX_VALUE else 6, overflow = TextOverflow.Ellipsis) }
                    if (post.text.length > 200) TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(0.dp)) { Text(if (expanded) "收起" else "全文") }
                    SpacePostImages(post.imageIds, store, onImage)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(post.createdAt)), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(enabled = !busy, onClick = { onLike(post) }, contentPadding = PaddingValues(5.dp)) { Text(if ("human" in post.likes) "♥" else "♡", fontSize = 23.sp) }
                        TextButton(enabled = !busy, onClick = { onComment(post, null) }, contentPadding = PaddingValues(5.dp)) { Text("评论") }
                        TextButton(enabled = !busy, onClick = { onDelete(post) }, contentPadding = PaddingValues(5.dp)) { Text("删除", style = MaterialTheme.typography.labelSmall) }
                    }
                    if (post.likes.isNotEmpty() || post.comments.isNotEmpty()) Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(8.dp)) {
                        Column(Modifier.fillMaxWidth().padding(10.dp)) {
                            if (post.likes.isNotEmpty()) Text("♡  " + post.likes.joinToString("、", transform = ::name), color = accent, style = MaterialTheme.typography.bodySmall)
                            if (post.likes.isNotEmpty() && post.comments.isNotEmpty()) HorizontalDivider(Modifier.padding(vertical = 8.dp))
                            post.comments.forEach { comment ->
                                val target = comment.replyTo?.let { id -> post.comments.firstOrNull { it.id == id } }
                                Text("${name(comment.actor)}${target?.let { " 回复 ${name(it.actor)}" }.orEmpty()}：${comment.text}", Modifier.fillMaxWidth().clickable(enabled = !busy) { onComment(post, comment) }.padding(vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
            HorizontalDivider(Modifier.padding(start = 72.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
        }
        item { Spacer(Modifier.height(36.dp)) }
    }
}

@Composable
private fun SpacePostImages(ids: List<String>, store: OrbisCompanionSpacesStore, onImage: (String) -> Unit) {
    if (ids.size == 1) AsyncImage(model = runCatching { store.mediaFile(ids.first()) }.getOrNull(), contentDescription = "动态配图，点击放大", contentScale = ContentScale.Crop,
        modifier = Modifier.widthIn(max = 250.dp).heightIn(max = 310.dp).aspectRatio(.9f).clip(RoundedCornerShape(5.dp)).clickable { onImage(ids.first()) })
    else ids.chunked(3).forEach { row ->
        Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            row.forEach { id -> AsyncImage(model = runCatching { store.mediaFile(id) }.getOrNull(), contentDescription = "动态配图，点击放大", contentScale = ContentScale.Crop, modifier = Modifier.weight(1f).aspectRatio(1f).clip(RoundedCornerShape(4.dp)).clickable { onImage(id) }) }
            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun SpacePostComposer(store: OrbisCompanionSpacesStore, busy: Boolean, onClose: () -> Unit, onSave: (String, List<String>) -> Unit) {
    val context = LocalContext.current; val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }; var ids by remember { mutableStateOf<List<String>>(emptyList()) }; var importing by remember { mutableStateOf(false) }; var notice by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) { importing = true; scope.launch {
            try {
                val result = mutableListOf<String>(); var failed = 0
                for (uri in uris.take(9 - ids.size)) {
                    try { result += importCompanionSpaceImage(context, store, uri).id }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { failed++ }
                }
                ids = (ids + result).distinct()
                if (failed > 0) notice = "$failed 张图片未加入，请检查格式、大小和剩余空间。已加入的图片保留。"
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { notice = companionSpaceError(failure) }
            finally { importing = false }
        } }
    }
    Dialog(onDismissRequest = { if (!busy && !importing) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        OrbisFullScreenDialogBars()
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !busy && !importing, onClick = onClose) { Text("取消") }; Text("新动态", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    Button(enabled = !busy && !importing && (text.isNotBlank() || ids.isNotEmpty()), onClick = { onSave(text, ids) }) { Text("发表") }
                }
                OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth().padding(vertical = 18.dp), minLines = 6, placeholder = { Text("这一刻，想和 TA 分享什么？") })
                if (importing) LinearProgressIndicator(Modifier.fillMaxWidth())
                notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                ids.chunked(3).forEach { row -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { id -> Box(Modifier.weight(1f).aspectRatio(1f)) {
                        AsyncImage(model = runCatching { store.mediaFile(id) }.getOrNull(), contentDescription = "待发表配图", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp)))
                        TextButton(enabled = !busy, onClick = { ids = ids - id }, modifier = Modifier.align(Alignment.TopEnd)) { Text("移除", color = Color.White, modifier = Modifier.background(Color.Black.copy(alpha = .5f))) }
                    } }; repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }; Spacer(Modifier.height(8.dp)) }
                OutlinedButton(enabled = !busy && !importing && ids.size < 9, onClick = { picker.launch(arrayOf("image/*")) }) { Text("＋ 添加图片（${ids.size}/9）") }
                Text("仅保存在当前助手的共同空间，双方可见。不发布到外部社交平台。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 20.dp))
            }
        }
    }
}

@Composable
internal fun PhotoWallContent(
    state: CompanionSpaceSnapshot,
    store: OrbisCompanionSpacesStore,
    busy: Boolean,
    onStyle: (String) -> Unit,
    onAdd: () -> Unit,
    onNote: (SpacePhoto, String) -> Unit,
    onMove: (SpacePhoto, Int) -> Unit,
    onDelete: (SpacePhoto) -> Unit,
    onImage: (String) -> Unit,
    onPhotoPreview: ((SpacePhoto) -> Unit)? = null,
    albumMode: String = "all",
    selectedAlbumId: String? = null,
    onSwitchAlbumMode: ((String) -> Unit)? = null,
    onSelectAlbum: ((String?) -> Unit)? = null,
    onCreateAlbum: (() -> Unit)? = null,
    onEditAlbum: ((SpaceAlbum) -> Unit)? = null,
    onMovePhotoToAlbum: ((SpacePhoto) -> Unit)? = null,
    onImportFromStickers: (() -> Unit)? = null,
) {
    var editing by rememberSaveable(store) { mutableStateOf(false) }
    BackHandler(enabled = editing) { if (!busy) editing = false }
    val activeAlbum = selectedAlbumId?.takeIf { it != "default" }?.let { id -> state.albums.firstOrNull { it.id == id } }
    val showingShelf = albumMode == "albums" && selectedAlbumId == null && !editing
    val visiblePhotos = remember(state.photos, selectedAlbumId) {
        when (selectedAlbumId) {
            null -> state.photos
            "default" -> state.photos.filter { it.albumId == null }
            else -> state.photos.filter { it.albumId == selectedAlbumId }
        }
    }
    val activeStyle = activeAlbum?.wallStyle ?: state.wallStyle

    Column(Modifier.fillMaxSize()) {
        if (showingShelf) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (onSwitchAlbumMode != null) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.7f),
                    ) {
                        Row(Modifier.padding(2.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            listOf("albums" to "相册集", "all" to "全部").forEach { (mode, title) ->
                                val selected = albumMode == mode
                                Surface(
                                    onClick = { if (!busy) onSwitchAlbumMode(mode) },
                                    shape = RoundedCornerShape(999.dp),
                                    color = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
                                    shadowElevation = if (selected) 1.dp else 0.dp,
                                ) {
                                    Text(
                                        text = title,
                                        fontSize = 11.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                if (onCreateAlbum != null) {
                    Surface(
                        onClick = { if (!busy) onCreateAlbum() },
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                    ) {
                        Text(
                            text = "＋ 新建相册",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }
            OrbisPhotoWallAlbumShelf(
                state = state,
                store = store,
                busy = busy,
                onOpenDefaultAlbum = { onSelectAlbum?.invoke("default") },
                onOpenAlbum = { album -> onSelectAlbum?.invoke(album.id) },
                onCreateAlbum = { onCreateAlbum?.invoke() },
                onEditAlbum = { album -> onEditAlbum?.invoke(album) },
            )
            return@Column
        }

        // Single ultra-slim editorial control strip (maximizes vertical canvas for the photos)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (onSwitchAlbumMode != null && selectedAlbumId == null) {
                    Surface(
                        onClick = { if (!busy) onSwitchAlbumMode("albums") },
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.72f),
                    ) {
                        Text(
                            text = "相册集",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .height(14.dp)
                            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
                    )
                }
                spaceWalls.forEach { (key, title) ->
                    val selected = activeStyle == key
                    Surface(
                        onClick = { if (!busy) onStyle(key) },
                        shape = RoundedCornerShape(999.dp),
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                        border = BorderStroke(
                            width = 0.75.dp,
                            color = if (selected) Color.Transparent else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        ),
                    ) {
                        Text(
                            text = title,
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                }
            }
            Surface(
                onClick = { if (!busy) editing = !editing },
                shape = RoundedCornerShape(999.dp),
                color = if (editing) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.65f),
                modifier = Modifier.testTag("space-photo-edit-toggle"),
            ) {
                Text(
                    text = if (editing) "完成" else "编辑",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (editing) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }

        if (!editing) {
            OrbisPhotoWallDisplay(visiblePhotos, activeStyle, store, !busy, onAdd, onImage, onPhoto = onPhotoPreview)
            return@Column
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items(visiblePhotos, key = { it.id }) { photo ->
                val globalIndex = state.photos.indexOf(photo)
                var flipped by remember(photo.id) { mutableStateOf(false) }
                var note by remember(photo.id, photo.revision) { mutableStateOf(photo.note) }
                val angle by animateFloatAsState(if (flipped) 180f else 0f, label = "photoFlip")
                val isBack = angle >= 90f
                Column {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 230.dp)
                            .graphicsLayer { rotationY = angle; cameraDistance = 16 * density },
                        shape = RoundedCornerShape(10.dp),
                        shadowElevation = 4.dp,
                        color = Color(0xFFFFFCF5),
                        contentColor = Color(0xFF493F43),
                    ) {
                        Column(Modifier.graphicsLayer { rotationY = if (isBack) 180f else 0f }.padding(9.dp)) {
                            if (isBack) {
                                TextButton(onClick = { flipped = false }, contentPadding = PaddingValues(0.dp)) { Text("↩ 照片正面") }
                                OutlinedTextField(
                                    note, { note = it },
                                    Modifier.fillMaxWidth().heightIn(min = 132.dp).testTag("space-photo-note-${photo.id}"),
                                    placeholder = { Text("把这一刻写在背面……") },
                                    minLines = 3,
                                    maxLines = 6,
                                    colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color(0xFF493F43), unfocusedTextColor = Color(0xFF493F43)),
                                )
                                TextButton(enabled = !busy && note != photo.note, onClick = { onNote(photo, note) }) { Text("保存备注") }
                            } else {
                                PhotoWallImage(photo, store, Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).clickable { flipped = true }, "照片，点击翻到背面")
                                Text(
                                    photo.note.ifBlank { "轻触翻到背面写备注" },
                                    Modifier.fillMaxWidth().clickable { flipped = true }.padding(top = 8.dp, bottom = 2.dp),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth()) {
                        TextButton(enabled = !busy && globalIndex > 0, onClick = { onMove(photo, globalIndex - 1) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(2.dp)) { Text("← 前移", style = MaterialTheme.typography.labelSmall) }
                        TextButton(enabled = !busy && globalIndex in 0 until state.photos.lastIndex, onClick = { onMove(photo, globalIndex + 1) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(2.dp)) { Text("后移 →", style = MaterialTheme.typography.labelSmall) }
                    }
                    Row(Modifier.fillMaxWidth()) {
                        if (onMovePhotoToAlbum != null) {
                            TextButton(enabled = !busy, onClick = { onMovePhotoToAlbum(photo) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(2.dp)) { Text("移相册", style = MaterialTheme.typography.labelSmall) }
                        } else {
                            TextButton(onClick = { onPhotoPreview?.invoke(photo) ?: onImage(photo.mediaId) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(2.dp)) { Text("放大", style = MaterialTheme.typography.labelSmall) }
                        }
                        TextButton(enabled = !busy, onClick = { onDelete(photo) }, modifier = Modifier.weight(1f), contentPadding = PaddingValues(2.dp)) { Text("删除", style = MaterialTheme.typography.labelSmall) }
                    }
                }
            }
            item {
                Surface(onClick = onAdd, modifier = Modifier.fillMaxWidth().height(210.dp), color = MaterialTheme.colorScheme.surface.copy(alpha = .7f), shape = RoundedCornerShape(12.dp)) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("＋", fontSize = 32.sp)
                        Text("添加照片", style = MaterialTheme.typography.titleSmall)
                        Text("从手机相册选择", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun SpaceDeleteDialog(title: String, busy: Boolean, onClose: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(onDismissRequest = { if (!busy) onClose() }, title = { Text(title) }, text = { Text("仅影响当前助手的这个空间，不删除手机原图或聊天。请确认后再继续。") },
        confirmButton = { TextButton(enabled = !busy, onClick = onConfirm) { Text("删除", color = MaterialTheme.colorScheme.error) } }, dismissButton = { TextButton(enabled = !busy, onClick = onClose) { Text("取消") } })
}

/** Read-only inherited avatars need neither the avatar editor nor its file-manager injection. */
@Composable
private fun SpaceAvatar(name: String, avatar: Avatar, modifier: Modifier = Modifier) {
    Box(modifier.background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
        when (avatar) {
            is Avatar.Image -> AsyncImage(model = avatar.url, contentDescription = "$name 的头像", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            is Avatar.Emoji -> Text(avatar.content, fontSize = 24.sp)
            Avatar.Dummy -> Text(name.take(1).ifBlank { "✦" }, fontSize = 22.sp, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SecretBaseSingleExportDialog(
    storyTitle: String,
    selected: SecretBaseExportFormat,
    onSelect: (SecretBaseExportFormat) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (SecretBaseExportFormat) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导出番外《$storyTitle》") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "默认导出纯文本 .txt（包含标题、原番外指令与正文，手机电脑直接可读且可再导回）；也可切换 Markdown、带信纸配色的离线 HTML 书页或原样 JSON。",
                    style = MaterialTheme.typography.bodySmall,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SecretBaseExportFormat.entries.forEach { format ->
                        FilterChip(
                            selected = selected == format,
                            onClick = { onSelect(format) },
                            label = { Text(format.label) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selected) }) { Text("选择保存位置") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SecretBaseBatchExportDialog(
    storyCount: Int,
    selected: SecretBaseBatchExportFormat,
    onSelect: (SecretBaseBatchExportFormat) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (SecretBaseBatchExportFormat) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("一键导出全部番外（共 $storyCount 篇）") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "默认合并为一份纯文本 .txt 合集（便于连续阅读，也可直接从「导入番外」拆回多篇）；也可选合集 Markdown、带目录的离线 HTML 书页、无损 JSON 或每篇独立的 ZIP 压缩包。",
                    style = MaterialTheme.typography.bodySmall,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SecretBaseBatchExportFormat.entries.forEach { format ->
                        FilterChip(
                            selected = selected == format,
                            onClick = { onSelect(format) },
                            label = { Text(format.label) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selected) }) { Text("选择保存位置") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
