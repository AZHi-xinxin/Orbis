package me.rerere.rikkahub.ui.pages.orbis.market

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.orbis.AndroidStickerRepository
import me.rerere.rikkahub.data.orbis.OrbisStickers
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.ui.components.ai.parseStickerEditorTags
import me.rerere.rikkahub.ui.components.ai.stickerEditorError
import me.rerere.rikkahub.ui.context.LocalToaster
import java.io.File
import java.util.Locale

private fun JsonObject.tagsList(): List<String> =
    (get("tags") as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }.filter { it.isNotBlank() }

private fun formatMegabytes(bytes: Long): String =
    String.format(Locale.US, "%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))

@Composable
private fun StickerSectionCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = Color(0xFFFFFCF6),
        border = BorderStroke(1.dp, Color(0x28344154)),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

@Composable
private fun StickerEmptyState(title: String, subtitle: String) {
    StickerSectionCard {
        Text(title, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Text(subtitle, fontSize = 12.sp, lineHeight = 18.sp, color = Color(0xAA344154))
    }
}

@Composable
internal fun StickerMarketSection(
    client: MarketClient,
    preview: Boolean,
    showAll: () -> Unit,
    onReport: (String) -> Unit,
    refreshKey: Int,
) {
    if (preview) {
        StickerSectionCard {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("表情包市场", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "共享静态图与 GIF 动图表情，支持一键转存到本机表情库与公开点赞。",
                        fontSize = 12.sp,
                        lineHeight = 17.sp,
                    )
                }
                FilledTonalButton(onClick = showAll) { Text("进入", fontSize = 12.sp) }
            }
        }
        return
    }

    val context = LocalContext.current.applicationContext
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()

    var repository by remember(context) { mutableStateOf<AndroidStickerRepository?>(null) }
    LaunchedEffect(context) {
        try {
            repository = withContext(Dispatchers.IO) { OrbisStickers.open(context) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            repository = null
        }
    }
    val localSnapshot = repository?.state?.collectAsStateWithLifecycle()?.value
    val savedHashes = remember(localSnapshot) {
        localSnapshot?.stickers?.map { it.sha256 }?.toSet().orEmpty()
    }

    var sort by rememberSaveable { mutableStateOf("latest") }
    var searchInput by rememberSaveable { mutableStateOf("") }
    var activeQuery by rememberSaveable { mutableStateOf("") }
    var items by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var nextOffset by remember { mutableStateOf<Int?>(null) }
    var stats by remember { mutableStateOf<JsonObject?>(null) }
    var loading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var busyIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showUpload by remember { mutableStateOf(false) }
    var localRefresh by remember { mutableIntStateOf(0) }

    suspend fun loadPage(offset: Int, append: Boolean) {
        loading = true
        loadError = null
        try {
            val res = client.stickerList(sort = sort, query = activeQuery, offset = offset, limit = 30)
            val fetched = res.ma("items")
            items = if (append) (items + fetched).distinctBy { it.ms("id") } else fetched
            nextOffset = (res["next_offset"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toIntOrNull()
            stats = res["stats"] as? JsonObject
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            loadError = error.message ?: "暂时无法读取表情包市场"
        } finally {
            loading = false
        }
    }

    LaunchedEffect(sort, activeQuery, refreshKey, localRefresh) {
        loadPage(offset = 0, append = false)
    }

    Column(
        Modifier.fillMaxWidth().testTag("sticker-market-section"),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        StickerSectionCard {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("表情包市场", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    val cnt = stats?.mi("count") ?: items.size
                    val maxCnt = stats?.mi("max_count")?.takeIf { it > 0 } ?: 2500
                    val totalBytes = (stats?.get("total_bytes") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L
                    val maxBytes = (stats?.get("max_total_bytes") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: (200L * 1024L * 1024L)
                    val remaining = stats?.mi("daily_remaining")
                    Text(
                        "已共享 $cnt / $maxCnt 张 · ${formatMegabytes(totalBytes)} / ${formatMegabytes(maxBytes)}" +
                            if (remaining != null) " · 今日剩余可传 $remaining 张" else "",
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                    )
                }
                Button(
                    onClick = { showUpload = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("sticker-market-upload-btn"),
                ) { Text("＋ 上传", fontSize = 12.sp) }
            }
            val staticLimitKb = ((stats?.get("max_image_bytes") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: MarketStickerLimits.MAX_UPLOAD_BYTES) / 1024
            val gifLimitKb = ((stats?.get("max_gif_bytes") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: MarketStickerLimits.MAX_GIF_UPLOAD_BYTES) / 1024
            val maxGifFrames = ((stats?.get("max_gif_frames") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toIntOrNull()
                ?: MarketStickerLimits.MAX_GIF_FRAMES)
            Text(
                "支持静态图（最大不得超过 ${staticLimitKb} KB）与动图 GIF（最大不得超过 ${gifLimitKb} KB、最多 ${maxGifFrames} 帧），尺寸 ≤320×320，上传前自动压缩。满库时优先自动清理最早且 0 赞的表情，已转存到本机的不受影响。",
                fontSize = 11.sp,
                lineHeight = 16.sp,
            )
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = sort == "latest",
                    onClick = { sort = "latest" },
                    label = { Text("最新", fontSize = 12.sp) },
                )
                FilterChip(
                    selected = sort == "popular",
                    onClick = { sort = "popular" },
                    label = { Text("最热", fontSize = 12.sp) },
                )
                Spacer(Modifier.weight(1f))
                TextButton(
                    enabled = !loading,
                    onClick = { localRefresh++ },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                ) { Text("刷新", fontSize = 12.sp) }
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedTextField(
                    value = searchInput,
                    onValueChange = { searchInput = it.take(60) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    placeholder = { Text("搜标签，如：抱抱、乖乖", fontSize = 12.sp) },
                    shape = RoundedCornerShape(12.dp),
                )
                FilledTonalButton(
                    enabled = !loading,
                    onClick = { activeQuery = searchInput.trim() },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                ) { Text("搜索", fontSize = 12.sp) }
                if (activeQuery.isNotEmpty()) {
                    TextButton(
                        enabled = !loading,
                        onClick = {
                            searchInput = ""
                            activeQuery = ""
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                    ) { Text("重置", fontSize = 12.sp) }
                }
            }
        }

        if (loadError != null) {
            StickerSectionCard {
                Text(loadError!!, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                TextButton(onClick = { localRefresh++ }) { Text("重新加载") }
            }
        }

        if (loading && items.isEmpty()) {
            Box(Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp))
            }
        } else if (items.isEmpty() && loadError == null) {
            StickerEmptyState(
                if (activeQuery.isEmpty()) "表情包市场还是空的" else "没有找到匹配「$activeQuery」的表情",
                if (activeQuery.isEmpty()) "点右上角「＋ 上传」，分享第一张静态或 GIF 动图表情吧。" else "换个标签关键词，或者点重置查看全部。",
            )
        } else {
            items.chunked(2).forEach { pair ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    pair.forEach { entry ->
                        val sid = entry.ms("id")
                        val sha = entry.ms("sha256")
                        val fmt = entry.ms("fmt")
                        val tags = entry.tagsList()
                        val liked = entry.mb("liked")
                        val likeCount = entry.mi("like_count")
                        val author = entry.ms("author").ifBlank { "同路人" }
                        val alreadySaved = sha in savedHashes
                        val cardBusy = sid in busyIds

                        StickerMarketCard(
                            client = client,
                            id = sid,
                            sha256 = sha,
                            fmt = fmt,
                            tags = tags,
                            author = author,
                            liked = liked,
                            likeCount = likeCount,
                            alreadySaved = alreadySaved,
                            busy = cardBusy,
                            modifier = Modifier.weight(1f),
                            onSave = {
                                if (cardBusy) return@StickerMarketCard
                                val repo = repository
                                if (repo == null) {
                                    toaster.show("本机表情库暂未就绪，请稍后再试。", type = ToastType.Warning)
                                    return@StickerMarketCard
                                }
                                if (alreadySaved) {
                                    toaster.show("这张表情已经在你的 Orbis 表情库里啦。", type = ToastType.Normal)
                                    return@StickerMarketCard
                                }
                                busyIds = busyIds + sid
                                scope.launch {
                                    try {
                                        val file = client.stickerImageFile(sid, sha, fmt)
                                        val bytes = withContext(Dispatchers.IO) { file.readBytes() }
                                        val effectiveTags = tags.ifEmpty { listOf("共享表情") }
                                        repo.importImageBytes(bytes, effectiveTags)
                                        toaster.show("已转存到你的 Orbis 表情库", type = ToastType.Success)
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (error: Exception) {
                                        toaster.show(error.message ?: "转存失败，请稍后重试。", type = ToastType.Error)
                                    } finally {
                                        busyIds = busyIds - sid
                                    }
                                }
                            },
                            onLike = {
                                if (cardBusy) return@StickerMarketCard
                                val desired = !liked
                                busyIds = busyIds + sid
                                scope.launch {
                                    try {
                                        val res = client.stickerLike(sid, desired)
                                        val newLiked = res.mb("liked")
                                        val newCount = res.mi("like_count")
                                        items = items.map { row ->
                                            if (row.ms("id") == sid) {
                                                JsonObject(
                                                    row.toMutableMap().apply {
                                                        put("liked", kotlinx.serialization.json.JsonPrimitive(newLiked))
                                                        put("like_count", kotlinx.serialization.json.JsonPrimitive(newCount))
                                                    },
                                                )
                                            } else row
                                        }
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (error: Exception) {
                                        toaster.show(error.message ?: "点赞失败，请稍后重试。", type = ToastType.Error)
                                    } finally {
                                        busyIds = busyIds - sid
                                    }
                                }
                            },
                            onReport = { onReport(sid) },
                        )
                    }
                    if (pair.size < 2) Spacer(Modifier.weight(1f))
                }
            }
            if (nextOffset != null) {
                OutlinedButton(
                    enabled = !loading,
                    onClick = { scope.launch { loadPage(offset = nextOffset!!, append = true) } },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (loading) "加载中…" else "加载更多表情") }
            }
        }
    }

    if (showUpload) {
        StickerMarketUploadDialog(
            client = client,
            repository = repository,
            onDismiss = { showUpload = false },
            onUploaded = { evictedCount ->
                showUpload = false
                localRefresh++
                val tip = if (evictedCount > 0) "上传成功，已自动清理 $evictedCount 张旧表情腾出空间" else "已上传到表情包市场"
                toaster.show(tip, type = ToastType.Success)
            },
        )
    }
}

@Composable
private fun StickerMarketCard(
    client: MarketClient,
    id: String,
    sha256: String,
    fmt: String,
    tags: List<String>,
    author: String,
    liked: Boolean,
    likeCount: Int,
    alreadySaved: Boolean,
    busy: Boolean,
    modifier: Modifier = Modifier,
    onSave: () -> Unit,
    onLike: () -> Unit,
    onReport: () -> Unit,
) {
    val imageFile by produceState<File?>(null, id, sha256, fmt) {
        value = null
        value = try {
            client.stickerImageFile(id, sha256, fmt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFFFFFCF6),
        border = BorderStroke(1.dp, Color(0x28344154)),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (imageFile != null) {
                    AsyncImage(
                        model = imageFile,
                        contentDescription = tags.joinToString("、"),
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                } else {
                    Text("加载中…", fontSize = 11.sp, color = Color(0x99344154))
                }
                if (fmt.equals("gif", ignoreCase = true)) {
                    Surface(
                        modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                        shape = RoundedCornerShape(6.dp),
                        color = Color(0xCC2C3A4E),
                    ) {
                        Text(
                            "GIF",
                            fontSize = 9.sp,
                            lineHeight = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            Text(
                tags.joinToString(" · ").ifBlank { "共享表情" },
                fontSize = 11.sp,
                lineHeight = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.Medium,
            )
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    "$author · ♥ $likeCount",
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = Color(0xAA344154),
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = onReport,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.height(26.dp),
                ) { Text("举报", fontSize = 11.sp, color = Color(0xCC344154)) }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = onSave,
                    enabled = !busy,
                    modifier = Modifier.weight(1f).height(32.dp),
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                ) {
                    Text(if (alreadySaved) "已转存" else "转存", fontSize = 11.sp, maxLines = 1)
                }
                if (liked) {
                    Button(
                        onClick = onLike,
                        enabled = !busy,
                        modifier = Modifier.weight(1f).height(32.dp),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    ) {
                        Text("已赞 $likeCount", fontSize = 11.sp, maxLines = 1)
                    }
                } else {
                    FilledTonalButton(
                        onClick = onLike,
                        enabled = !busy,
                        modifier = Modifier.weight(1f).height(32.dp),
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    ) {
                        Text("点赞 $likeCount", fontSize = 11.sp, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun StickerMarketUploadDialog(
    client: MarketClient,
    repository: AndroidStickerRepository?,
    onDismiss: () -> Unit,
    onUploaded: (evictedCount: Int) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val localStickers = repository?.state?.collectAsStateWithLifecycle()?.value?.stickers.orEmpty()

    var compressed by remember { mutableStateOf<CompressedMarketSticker?>(null) }
    var tagsText by remember { mutableStateOf("") }
    var preparing by remember { mutableStateOf(false) }
    var uploading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var showLocalPicker by remember { mutableStateOf(false) }
    var localQuery by remember { mutableStateOf("") }

    val filteredLocalStickers = remember(localStickers, localQuery) {
        val kw = localQuery.trim()
        if (kw.isEmpty()) localStickers
        else localStickers.filter { s ->
            s.id.contains(kw, ignoreCase = true) || s.tags.any { it.contains(kw, ignoreCase = true) }
        }
    }

    fun prepareFromBytes(rawBytes: ByteArray, suggestedTags: List<String>? = null, replaceTags: Boolean = false) {
        preparing = true
        errorMessage = null
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) { compressStickerForMarket(rawBytes) }
                compressed = result
                if (!suggestedTags.isNullOrEmpty() && (replaceTags || tagsText.isBlank())) {
                    tagsText = suggestedTags.joinToString("，")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                compressed = null
                errorMessage = error.message ?: "图片处理失败，支持静态 PNG / JPG / WebP（≤80 KB）或 GIF 动图（≤512 KB）"
            } finally {
                preparing = false
            }
        }
    }

    val galleryPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        preparing = true
        errorMessage = null
        scope.launch {
            try {
                val raw = withContext(Dispatchers.IO) { readMarketStickerSource(context, uri) }
                val result = withContext(Dispatchers.IO) { compressStickerForMarket(raw) }
                compressed = result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                compressed = null
                errorMessage = error.message ?: "无法处理所选图片，支持静态图（≤80 KB）或 GIF 动图（≤512 KB）"
            } finally {
                preparing = false
            }
        }
    }

    Dialog(onDismissRequest = { if (!uploading) onDismiss() }) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = Color(0xFFFFFCF6),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("上传共享表情包", fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Text(
                    "支持静态图（最大不得超过 ${MarketStickerLimits.MAX_UPLOAD_BYTES / 1024} KB）与动图 GIF（最大不得超过 ${MarketStickerLimits.MAX_GIF_UPLOAD_BYTES / 1024} KB、最多 ${MarketStickerLimits.MAX_GIF_FRAMES} 帧），尺寸 ≤320×320，选中后自动压缩体积。也可以直接让 AI 帮你压缩后再「从 Orbis 库选」。",
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        enabled = !preparing && !uploading,
                        onClick = { galleryPicker.launch(arrayOf("image/*")) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) { Text("从相册选图", fontSize = 12.sp, maxLines = 1) }
                    OutlinedButton(
                        enabled = !preparing && !uploading,
                        onClick = {
                            if (repository == null || localStickers.isEmpty()) {
                                errorMessage = "本机 Orbis 表情库暂无表情，请先在聊天表情面板添加或从相册选图。"
                            } else {
                                errorMessage = null
                                showLocalPicker = !showLocalPicker
                            }
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                    ) { Text(if (showLocalPicker) "收起 Orbis 库" else "从 Orbis 库选", fontSize = 12.sp, maxLines = 1) }
                }

                if (showLocalPicker && repository != null && localStickers.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0xFFF6F1E6),
                        border = BorderStroke(1.dp, Color(0x28344154)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "选择 Orbis 表情库图片（共 ${localStickers.size} 张，选中自动带入原标签）",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Medium,
                            )
                            OutlinedTextField(
                                value = localQuery,
                                onValueChange = { localQuery = it.take(40) },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                placeholder = { Text("搜标签或编号（如 st000001）", fontSize = 11.sp) },
                                shape = RoundedCornerShape(10.dp),
                            )
                            if (filteredLocalStickers.isEmpty()) {
                                Text("没有匹配的本机表情", fontSize = 11.sp, color = Color(0x99344154))
                            } else {
                                Column(
                                    Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 220.dp)
                                        .verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    filteredLocalStickers.chunked(3).forEach { rowItems ->
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            rowItems.forEach { sticker ->
                                                val localFile by produceState<File?>(null, sticker.id) {
                                                    value = withContext(Dispatchers.IO) { repository.fileForId(sticker.id) }
                                                }
                                                Surface(
                                                    onClick = {
                                                        val f = localFile ?: return@Surface
                                                        showLocalPicker = false
                                                        scope.launch {
                                                            try {
                                                                val raw = withContext(Dispatchers.IO) { f.readBytes() }
                                                                prepareFromBytes(raw, sticker.tags, replaceTags = true)
                                                            } catch (cancelled: CancellationException) {
                                                                throw cancelled
                                                            } catch (error: Exception) {
                                                                errorMessage = error.message ?: "读取 Orbis 表情失败"
                                                            }
                                                        }
                                                    },
                                                    shape = RoundedCornerShape(10.dp),
                                                    color = Color(0xFFFFFCF6),
                                                    border = BorderStroke(1.dp, Color(0x28344154)),
                                                    modifier = Modifier.weight(1f),
                                                ) {
                                                    Column(
                                                        Modifier.fillMaxWidth().padding(4.dp),
                                                        horizontalAlignment = Alignment.CenterHorizontally,
                                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                                    ) {
                                                        Box(
                                                            Modifier.fillMaxWidth().aspectRatio(1f),
                                                            contentAlignment = Alignment.Center,
                                                        ) {
                                                            if (localFile != null) {
                                                                AsyncImage(
                                                                    model = localFile,
                                                                    contentDescription = sticker.tags.joinToString("、"),
                                                                    modifier = Modifier.fillMaxSize(),
                                                                    contentScale = ContentScale.Fit,
                                                                )
                                                            } else {
                                                                Text("…", fontSize = 10.sp)
                                                            }
                                                        }
                                                        Text(
                                                            sticker.tags.firstOrNull().orEmpty().ifBlank { sticker.id },
                                                            fontSize = 10.sp,
                                                            lineHeight = 13.sp,
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis,
                                                        )
                                                    }
                                                }
                                            }
                                            repeat(3 - rowItems.size) { Spacer(Modifier.weight(1f)) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (preparing) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("正在检查图片并自动压缩体积…", fontSize = 12.sp)
                    }
                }

                compressed?.let { ready ->
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(modifier = Modifier.size(76.dp)) {
                            AsyncImage(
                                model = ready.bytes,
                                contentDescription = "压缩后预览",
                                modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)),
                                contentScale = ContentScale.Fit,
                            )
                            if (ready.animated) {
                                Surface(
                                    modifier = Modifier.align(Alignment.TopEnd).padding(3.dp),
                                    shape = RoundedCornerShape(5.dp),
                                    color = Color(0xCC2C3A4E),
                                ) {
                                    Text(
                                        "GIF",
                                        fontSize = 8.sp,
                                        lineHeight = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                    )
                                }
                            }
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            val kind = if (ready.animated) "动图 GIF（${ready.frameCount} 帧）" else ready.format.uppercase(Locale.US)
                            Text("已压缩就绪 · 上限 ${ready.marketLimitBytes / 1024} KB", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${ready.width}×${ready.height} · $kind · ${String.format(Locale.US, "%.1f KB", ready.bytes.size / 1024.0)}",
                                fontSize = 11.sp,
                            )
                            if (ready.originalBytes > ready.bytes.size + 1024) {
                                Text(
                                    "原图 ${String.format(Locale.US, "%.1f KB", ready.originalBytes / 1024.0)} → 压缩后 ${String.format(Locale.US, "%.1f KB", ready.bytes.size / 1024.0)}",
                                    fontSize = 10.sp,
                                    color = Color(0xAA344154),
                                )
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = tagsText,
                    onValueChange = { tagsText = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("表情含义 / 标签（逗号分隔，必填）", fontSize = 12.sp) },
                    placeholder = { Text("例如：抱抱，乖乖，安慰", fontSize = 12.sp) },
                    minLines = 2,
                    maxLines = 3,
                    shape = RoundedCornerShape(12.dp),
                )

                errorMessage?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, lineHeight = 17.sp)
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(enabled = !uploading, onClick = onDismiss) { Text("取消") }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        enabled = !preparing && !uploading && compressed != null,
                        onClick = {
                            val ready = compressed ?: return@Button
                            val parsedTags = parseStickerEditorTags(tagsText)
                            val tagErr = stickerEditorError(parsedTags)
                            if (tagErr != null) {
                                errorMessage = tagErr
                                return@Button
                            }
                            uploading = true
                            errorMessage = null
                            scope.launch {
                                try {
                                    val res = client.stickerUpload(ready.base64, parsedTags)
                                    onUploaded(res.mi("evicted_count"))
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (error: Exception) {
                                    errorMessage = error.message ?: "上传失败，请稍后重试"
                                } finally {
                                    uploading = false
                                }
                            }
                        },
                    ) { Text(if (uploading) "上传中…" else "上传共享") }
                }
            }
        }
    }
}
