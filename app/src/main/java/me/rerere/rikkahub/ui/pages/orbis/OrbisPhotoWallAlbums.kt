package me.rerere.rikkahub.ui.pages.orbis

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.orbis.OrbisSticker
import me.rerere.rikkahub.data.orbis.OrbisStickers
import me.rerere.rikkahub.data.orbis.spaces.*
import java.io.File
import kotlin.math.max

internal data class AlbumTonePalette(
    val key: String,
    val label: String,
    val coverTop: Color,
    val coverBottom: Color,
    val spine: Color,
    val accent: Color,
)

internal val photoWallAlbumTones = listOf(
    AlbumTonePalette("linen", "暖亚麻", Color(0xFFE7DFD1), Color(0xFFD6C9B5), Color(0xFFBDAE98), Color(0xFF7B6B58)),
    AlbumTonePalette("sage", "鼠尾草", Color(0xFFD5DDD4), Color(0xFFBDC9BC), Color(0xFF9AA999), Color(0xFF536654)),
    AlbumTonePalette("rose", "雾玫瑰", Color(0xFFE9D8DA), Color(0xFFD8BFC3), Color(0xFFBC9CA2), Color(0xFF7E5A61)),
    AlbumTonePalette("slate", "暮蓝灰", Color(0xFFD4DCE4), Color(0xFFBAC6D3), Color(0xFF96A5B6), Color(0xFF4F6072)),
    AlbumTonePalette("sand", "浅燕麦", Color(0xFFECE2CE), Color(0xFFDACAAE), Color(0xFFC1AE8E), Color(0xFF7A6648)),
    AlbumTonePalette("charcoal", "暗夜墨", Color(0xFF393B42), Color(0xFF26282E), Color(0xFF1A1C21), Color(0xFFD8C9AE)),
)

internal fun albumToneFor(key: String): AlbumTonePalette =
    photoWallAlbumTones.firstOrNull { it.key == key } ?: photoWallAlbumTones.first()

private object PhotoAmbientColorCache {
    private val cache = LruCache<String, Int>(128)

    fun get(mediaId: String): Int? = cache.get(mediaId)

    fun extract(mediaId: String, file: File?): Int? {
        cache.get(mediaId)?.let { return it }
        if (file == null || !file.isFile) return null
        val computed = runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return@runCatching null
            val sample = max(1, max(opts.outWidth, opts.outHeight) / 28)
            val bmp = BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: return@runCatching null
            try {
                var rSum = 0L
                var gSum = 0L
                var bSum = 0L
                var count = 0L
                val stepX = max(1, bmp.width / 8)
                val stepY = max(1, bmp.height / 8)
                var y = 0
                while (y < bmp.height) {
                    var x = 0
                    while (x < bmp.width) {
                        val px = bmp.getPixel(x, y)
                        rSum += (px shr 16) and 0xFF
                        gSum += (px shr 8) and 0xFF
                        bSum += px and 0xFF
                        count++
                        x += stepX
                    }
                    y += stepY
                }
                if (count <= 0L) null
                else android.graphics.Color.rgb(
                    (rSum / count).toInt().coerceIn(0, 255),
                    (gSum / count).toInt().coerceIn(0, 255),
                    (bSum / count).toInt().coerceIn(0, 255),
                )
            } finally {
                bmp.recycle()
            }
        }.getOrNull()
        if (computed != null) cache.put(mediaId, computed)
        return computed
    }
}

@Composable
internal fun rememberPhotoAmbientColor(
    mediaId: String?,
    store: OrbisCompanionSpacesStore,
    fallback: Color,
): Color {
    var argb by remember(mediaId) { mutableStateOf(mediaId?.let { PhotoAmbientColorCache.get(it) }) }
    LaunchedEffect(mediaId, store) {
        if (mediaId == null) {
            argb = null
            return@LaunchedEffect
        }
        val cached = PhotoAmbientColorCache.get(mediaId)
        if (cached != null) {
            argb = cached
            return@LaunchedEffect
        }
        argb = withContext(Dispatchers.IO) {
            val file = runCatching { store.mediaFile(mediaId) }.getOrNull()
            PhotoAmbientColorCache.extract(mediaId, file)
        }
    }
    return argb?.let { Color(it) } ?: fallback
}

/**
 * Editorial hardcover album showcase inspired by modern Android gallery design (ReFra / Afilmory),
 * tailored to Orbis's warm paper & cloth-bound journal aesthetic.
 */
@Composable
internal fun OrbisPhotoWallAlbumShelf(
    state: CompanionSpaceSnapshot,
    store: OrbisCompanionSpacesStore,
    busy: Boolean,
    onOpenDefaultAlbum: () -> Unit,
    onOpenAlbum: (SpaceAlbum) -> Unit,
    onCreateAlbum: () -> Unit,
    onEditAlbum: (SpaceAlbum) -> Unit,
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.22f
    val canvasBg = if (dark) Color(0xFF181A1D) else Color(0xFFF5F1E9)
    val defaultPhotos = remember(state.photos) { state.photos.filter { it.albumId == null } }
    val albums = remember(state.albums) { state.albums.sortedWith(spaceAlbumOrder) }
    val photosByAlbum = remember(state.photos) { state.photos.groupBy { it.albumId } }

    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = Modifier
            .fillMaxSize()
            .background(canvasBg)
            .testTag("space-photo-album-shelf"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // Default uncategorized / main album card
        item(key = "album-default") {
            val coverId = defaultPhotos.lastOrNull()?.mediaId ?: state.photos.lastOrNull()?.mediaId
            AlbumBookCard(
                title = "日常主相册",
                subtitle = if (defaultPhotos.isEmpty()) "未归类照片留在这里" else "默认收纳",
                count = defaultPhotos.size,
                coverMediaId = coverId,
                tone = albumToneFor("linen"),
                pinned = false,
                dark = dark,
                store = store,
                onClick = onOpenDefaultAlbum,
                onMore = null,
            )
        }

        // User & AI created albums
        items(albums, key = { it.id }) { album ->
            val albumPhotos = photosByAlbum[album.id].orEmpty()
            val coverId = album.coverMediaId ?: albumPhotos.lastOrNull()?.mediaId
            AlbumBookCard(
                title = album.name,
                subtitle = album.description.ifBlank {
                    album.wallStyle?.let { styleLabel(it) + "风格" } ?: "专属分类"
                },
                count = albumPhotos.size,
                coverMediaId = coverId,
                tone = albumToneFor(album.tone),
                pinned = album.pinned,
                dark = dark,
                store = store,
                onClick = { onOpenAlbum(album) },
                onMore = { if (!busy) onEditAlbum(album) },
            )
        }

        // Refined editorial "New Album" card (no jarring blue FAB)
        item(key = "album-create") {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.84f)
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (dark) Color(0xFF22252A) else Color(0xFFFAF7F1))
                    .border(
                        width = 1.2.dp,
                        color = if (dark) Color.White.copy(alpha = 0.14f) else Color(0xFFB8A996).copy(alpha = 0.45f),
                        shape = RoundedCornerShape(16.dp),
                    )
                    .clickable(enabled = !busy, onClick = onCreateAlbum)
                    .testTag("space-photo-album-create"),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(16.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(if (dark) Color.White.copy(alpha = 0.08f) else Color(0xFFEDE5D8)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = "＋",
                            fontSize = 22.sp,
                            color = if (dark) Color(0xFFE7DFD1) else Color(0xFF6B5D4D),
                        )
                    }
                    Text(
                        text = "新建相册",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        color = if (dark) Color(0xFFE7DFD1) else Color(0xFF4A403A),
                    )
                    Text(
                        text = "分开放日常、头像图库\n或抽象素材",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (dark) Color.White.copy(alpha = 0.55f) else Color(0xFF8C7E71),
                        textAlign = TextAlign.Center,
                        lineHeight = 16.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun AlbumBookCard(
    title: String,
    subtitle: String,
    count: Int,
    coverMediaId: String?,
    tone: AlbumTonePalette,
    pinned: Boolean,
    dark: Boolean,
    store: OrbisCompanionSpacesStore,
    onClick: () -> Unit,
    onMore: (() -> Unit)?,
) {
    val coverFile = remember(store, coverMediaId) {
        coverMediaId?.let { runCatching { store.mediaFile(it) }.getOrNull() }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(0.84f)
            .padding(top = 4.dp, end = 3.dp),
    ) {
        // Subtle tactile paper stack layer behind the album cover
        Box(
            modifier = Modifier
                .matchParentSize()
                .offset(x = 3.dp, y = (-3).dp)
                .rotate(1.6f)
                .clip(RoundedCornerShape(16.dp))
                .background(if (dark) Color(0xFF2B2E34) else Color(0xFFE5DDD0)),
        )
        Surface(
            onClick = onClick,
            shape = RoundedCornerShape(16.dp),
            shadowElevation = 6.dp,
            color = tone.coverTop,
            modifier = Modifier
                .fillMaxSize()
                .shadow(
                    elevation = 8.dp,
                    shape = RoundedCornerShape(16.dp),
                    ambientColor = Color.Black.copy(alpha = 0.22f),
                    spotColor = Color.Black.copy(alpha = 0.28f),
                ),
        ) {
            Box(Modifier.fillMaxSize()) {
                if (coverFile != null) {
                    AsyncImage(
                        model = coverFile,
                        contentDescription = "$title 封面",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    // Smooth editorial bottom scrim for legibility
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    0.0f to Color.Black.copy(alpha = 0.08f),
                                    0.45f to Color.Transparent,
                                    0.72f to Color(0xFF1A1614).copy(alpha = 0.45f),
                                    1.0f to Color(0xFF14110F).copy(alpha = 0.84f),
                                )
                            ),
                    )
                } else {
                    // Cloth-bound empty hardcover look
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Brush.linearGradient(listOf(tone.coverTop, tone.coverBottom))),
                    )
                    Canvas(Modifier.fillMaxSize()) {
                        val step = 12.dp.toPx()
                        var y = 0f
                        while (y < size.height) {
                            drawLine(
                                color = Color.White.copy(alpha = 0.14f),
                                start = Offset(0f, y),
                                end = Offset(size.width, y),
                                strokeWidth = 0.7f,
                            )
                            y += step
                        }
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .offset(y = (-14).dp)
                            .size(54.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .border(1.dp, tone.accent.copy(alpha = 0.35f), RoundedCornerShape(12.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("✦", fontSize = 22.sp, color = tone.accent.copy(alpha = 0.75f))
                    }
                }

                // Refined bookbinding spine groove on left edge
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .width(10.dp)
                        .background(
                            Brush.horizontalGradient(
                                listOf(
                                    Color.Black.copy(alpha = 0.16f),
                                    Color.White.copy(alpha = 0.10f),
                                    Color.Transparent,
                                )
                            )
                        ),
                )

                // Top badges (pinned + count + edit button)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 9.dp)
                        .align(Alignment.TopCenter),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Color.Black.copy(alpha = if (coverFile != null) 0.42f else 0.16f),
                    ) {
                        Text(
                            text = if (pinned) "★ $count 张" else "$count 张",
                            color = Color.White.copy(alpha = 0.94f),
                            fontSize = 10.sp,
                            lineHeight = 13.sp,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                    if (onMore != null) {
                        Surface(
                            onClick = onMore,
                            shape = CircleShape,
                            color = Color.Black.copy(alpha = if (coverFile != null) 0.42f else 0.16f),
                        ) {
                            Text(
                                text = "⋯",
                                color = Color.White,
                                fontSize = 13.sp,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                    }
                }

                // Bottom title & subtle subtitle
                val textColor = if (coverFile != null || tone.key == "charcoal") Color(0xFFFFFBF4) else Color(0xFF3A312C)
                val subColor = if (coverFile != null || tone.key == "charcoal") Color(0xFFEADFD0).copy(alpha = 0.85f) else Color(0xFF706257)
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 12.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        color = textColor,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = subtitle,
                        color = subColor,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

private fun styleLabel(style: String): String = when (style) {
    "polaroid" -> "拍立得"
    "album" -> "画册"
    "hanging" -> "悬展"
    "collage" -> "瀑布流"
    else -> "默认"
}

@Composable
internal fun SpaceAlbumEditorDialog(
    initial: SpaceAlbum?,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (name: String, description: String, tone: String, wallStyle: String?, pinned: Boolean) -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    var name by remember(initial) { mutableStateOf(initial?.name.orEmpty()) }
    var description by remember(initial) { mutableStateOf(initial?.description.orEmpty()) }
    var tone by remember(initial) { mutableStateOf(initial?.tone ?: "linen") }
    var wallStyle by remember(initial) { mutableStateOf(initial?.wallStyle) }
    var pinned by remember(initial) { mutableStateOf(initial?.pinned ?: false) }
    var confirmDelete by remember(initial) { mutableStateOf(false) }

    if (confirmDelete && onDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除相册「${initial?.name.orEmpty()}」？") },
            text = { Text("只会删除这个相册分类，里面的照片会自动移回「日常主相册」，不会丢失任何照片。") },
            confirmButton = {
                TextButton(enabled = !busy, onClick = { confirmDelete = false; onDelete() }) {
                    Text("确认删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("取消") }
            },
        )
        return
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (initial == null) "新建相册" else "管理相册") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { if (it.length <= 60) name = it },
                    label = { Text("相册名称") },
                    placeholder = { Text("例如：头像图库 / 甜蜜日常 / 抽象素材") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { if (it.length <= 300) description = it },
                    label = { Text("简短备注（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("封面书布色调", style = MaterialTheme.typography.labelMedium)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        photoWallAlbumTones.forEach { palette ->
                            val selected = tone == palette.key
                            Surface(
                                onClick = { tone = palette.key },
                                shape = RoundedCornerShape(999.dp),
                                color = palette.coverTop,
                                border = BorderStroke(
                                    width = if (selected) 2.dp else 1.dp,
                                    color = if (selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.14f),
                                ),
                            ) {
                                Text(
                                    text = palette.label,
                                    fontSize = 11.sp,
                                    color = if (palette.key == "charcoal") Color.White else Color(0xFF3E3530),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        }
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("默认展示风格", style = MaterialTheme.typography.labelMedium)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val options = listOf(null to "跟随默认", "polaroid" to "拍立得", "collage" to "拼贴", "album" to "相册", "hanging" to "悬挂")
                        options.forEach { (key, label) ->
                            FilterChip(
                                selected = wallStyle == key,
                                onClick = { wallStyle = key },
                                label = { Text(label, fontSize = 11.sp) },
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("置顶此相册", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = pinned, onCheckedChange = { pinned = it })
                }
                if (initial != null && onDelete != null) {
                    TextButton(
                        enabled = !busy,
                        onClick = { confirmDelete = true },
                        contentPadding = PaddingValues(0.dp),
                    ) {
                        Text("删除此相册（照片保留回主相册）", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && name.isNotBlank(),
                onClick = { onSave(name.trim(), description.trim(), tone, wallStyle, pinned) },
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
internal fun MovePhotoToAlbumDialog(
    photo: SpacePhoto,
    albums: List<SpaceAlbum>,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSelect: (albumId: String?) -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("移至相册") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val sorted = albums.sortedWith(spaceAlbumOrder)
                AlbumPickerRow(
                    label = "日常主相册（默认）",
                    selected = photo.albumId == null,
                    onClick = { onSelect(null) },
                )
                sorted.forEach { album ->
                    AlbumPickerRow(
                        label = album.name,
                        selected = photo.albumId == album.id,
                        onClick = { onSelect(album.id) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
private fun AlbumPickerRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f) else MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            if (selected) Text("当前", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
internal fun ImportStickerToPhotoWallDialog(
    targetAlbumName: String,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSelectSticker: (OrbisSticker) -> Unit,
) {
    val context = LocalContext.current
    var stickers by remember { mutableStateOf<List<OrbisSticker>>(emptyList()) }
    var stickerFiles by remember { mutableStateOf<Map<String, File>>(emptyMap()) }
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val storage = OrbisStickers.open(context.applicationContext)
            val list = storage.readSnapshot().stickers
            stickers = list
            stickerFiles = list.mapNotNull { s -> storage.fileForId(s.id)?.let { s.id to it } }.toMap()
        }
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("从表情包库导入到「$targetAlbumName」") },
        text = {
            if (stickers.isEmpty()) {
                Text("本机表情包库还是空的，可以先去表情面板或市场收藏几张表情包。", style = MaterialTheme.typography.bodySmall)
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(stickers, key = { it.id }) { sticker ->
                        val file = stickerFiles[sticker.id]
                        Surface(
                            onClick = { if (!busy) onSelectSticker(sticker) },
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.aspectRatio(1f),
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                AsyncImage(
                                    model = file,
                                    contentDescription = sticker.tags.joinToString(" "),
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                                if (sticker.tags.isNotEmpty()) {
                                    Text(
                                        text = sticker.tags.first(),
                                        color = Color.White,
                                        fontSize = 9.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier
                                            .align(Alignment.BottomCenter)
                                            .fillMaxWidth()
                                            .background(Color.Black.copy(alpha = 0.45f))
                                            .padding(horizontal = 4.dp, vertical = 2.dp),
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text("关闭") }
        },
    )
}
