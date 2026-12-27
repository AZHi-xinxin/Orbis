package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.orbis.spaces.OrbisCompanionSpacesStore
import me.rerere.rikkahub.data.orbis.spaces.SpacePhoto
import me.rerere.rikkahub.data.orbis.spaces.formatSpaceVideoDuration
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

private val ArchivalPaperLight = Color(0xFFFFFDF8)
private val ArchivalPaperDark = Color(0xFF232529)
private val GalleryCanvasLight = Color(0xFFF5F1E9)
private val GalleryCanvasDark = Color(0xFF16181B)
private val ArchivalInkLight = Color(0xFF3E3633)
private val ArchivalInkDark = Color(0xFFF0E9DF)
private val ArchivalMutedLight = Color(0xFF8C7E73)
private val ArchivalMutedDark = Color(0xFF9E9489)

private fun formatPhotoDate(timestampMs: Long): String = runCatching {
    SimpleDateFormat("MM月dd日", Locale.getDefault()).format(Date(timestampMs))
}.getOrDefault("")

/**
 * Editorial gallery presentation layer (inspired by Afilmory / PicImpact / ReFra):
 * keeps store order, ids and notes intact; all destructive actions stay in edit.
 */
@Composable
internal fun OrbisPhotoWallDisplay(
    photos: List<SpacePhoto>,
    style: String,
    store: OrbisCompanionSpacesStore,
    enabled: Boolean,
    onAdd: () -> Unit,
    onImage: (String) -> Unit,
    onPhoto: ((SpacePhoto) -> Unit)? = null,
) {
    val openPhoto: (SpacePhoto) -> Unit = { photo -> onPhoto?.invoke(photo) ?: onImage(photo.mediaId) }
    when (style) {
        "album" -> PhotoAlbum(photos, store, enabled, onAdd, openPhoto)
        "hanging" -> HangingPhotos(photos, store, enabled, onAdd, openPhoto)
        "collage" -> GalleryWaterfallWall(photos, store, enabled, onAdd, openPhoto)
        else -> PolaroidDeckPhotos(photos, store, enabled, onAdd, openPhoto)
    }
}

/** Preserves complete image without cropping; fills its exact natural aspect ratio cleanly. */
@Composable
internal fun PhotoWallImage(
    photo: SpacePhoto,
    store: OrbisCompanionSpacesStore,
    modifier: Modifier = Modifier,
    description: String = "查看照片原图",
    frameRatio: Float? = null,
    contentScale: ContentScale = ContentScale.Fit,
) {
    var ratio by remember(photo.mediaId) { mutableFloatStateOf(.8f) }
    var failed by remember(photo.mediaId) { mutableStateOf(false) }
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.22f
    val file = remember(store, photo.mediaId) { runCatching { store.mediaFile(photo.mediaId) }.getOrNull() }
    Box(
        modifier
            .aspectRatio(frameRatio ?: ratio)
            .background(if (dark) Color(0xFF1F2126) else Color(0xFFF2ECE2)),
        contentAlignment = Alignment.Center,
    ) {
        AsyncImage(
            model = file,
            contentDescription = description,
            contentScale = contentScale,
            modifier = Modifier
                .fillMaxSize()
                .testTag("space-photo-image-${photo.id}"),
            onSuccess = { result ->
                ratio = photoWallFrameAspectRatio(result.result.image.width, result.result.image.height)
                failed = false
            },
            onError = { failed = true },
        )
        if (photo.isVideo && !failed && file != null) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.48f))
                    .border(1.2.dp, Color.White.copy(alpha = 0.85f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text("▶", color = Color.White, fontSize = 15.sp)
            }
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp),
                shape = RoundedCornerShape(999.dp),
                color = Color.Black.copy(alpha = 0.62f),
            ) {
                Text(
                    text = "▶ ${formatSpaceVideoDuration(photo.videoDurationMs)}",
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                )
            }
        }
        if (failed || file == null) {
            Text(
                "照片暂时无法读取",
                color = if (dark) ArchivalMutedDark else ArchivalMutedLight,
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.labelSmall,
            )
        }
    }
}

@Composable
private fun ArchivalPrintCard(
    photo: SpacePhoto,
    store: OrbisCompanionSpacesStore,
    onPhoto: (SpacePhoto) -> Unit,
    modifier: Modifier = Modifier,
    frameRatio: Float? = null,
    contentScale: ContentScale = ContentScale.Fit,
    number: Int? = null,
    compactFooter: Boolean = false,
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.22f
    val paper = if (dark) ArchivalPaperDark else ArchivalPaperLight
    val ink = if (dark) ArchivalInkDark else ArchivalInkLight
    val muted = if (dark) ArchivalMutedDark else ArchivalMutedLight
    val hasNote = photo.note.isNotBlank()

    Surface(
        modifier = modifier.shadow(
            elevation = if (dark) 8.dp else 10.dp,
            shape = RoundedCornerShape(6.dp),
            ambientColor = Color.Black.copy(alpha = if (dark) 0.45f else 0.14f),
            spotColor = Color.Black.copy(alpha = if (dark) 0.55f else 0.18f),
        ),
        color = paper,
        contentColor = ink,
        shape = RoundedCornerShape(6.dp),
        border = BorderStroke(0.6.dp, if (dark) Color.White.copy(alpha = 0.08f) else Color(0xFFE5DBCC)),
    ) {
        Column(Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = if (compactFooter && !hasNote) 7.dp else 10.dp)) {
            PhotoWallImage(
                photo = photo,
                store = store,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(3.dp))
                    .clickable { onPhoto(photo) },
                frameRatio = frameRatio,
                contentScale = contentScale,
            )
            if (hasNote) {
                Text(
                    text = photo.note,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPhoto(photo) }
                        .padding(top = 9.dp, bottom = 3.dp, start = 2.dp, end = 2.dp),
                    style = MaterialTheme.typography.bodySmall,
                    lineHeight = 18.sp,
                    maxLines = if (compactFooter) 2 else 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!compactFooter || number != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = if (hasNote) 3.dp else 7.dp, start = 2.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (!hasNote) formatPhotoDate(photo.createdAt) else "",
                        color = muted.copy(alpha = 0.72f),
                        fontSize = 10.sp,
                        letterSpacing = 0.4.sp,
                    )
                    number?.let {
                        Text(
                            text = it.toString().padStart(2, '0'),
                            color = muted.copy(alpha = 0.78f),
                            fontSize = 10.sp,
                            fontStyle = FontStyle.Italic,
                            letterSpacing = 0.8.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AddPhotoPlace(enabled: Boolean, onAdd: () -> Unit, modifier: Modifier = Modifier) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.22f
    val ink = if (dark) ArchivalInkDark else ArchivalInkLight
    val muted = if (dark) ArchivalMutedDark else ArchivalMutedLight
    Column(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onAdd)
            .border(1.dp, muted.copy(alpha = .28f), RoundedCornerShape(10.dp))
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(muted.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Text("＋", fontSize = 22.sp, color = muted)
        }
        Spacer(Modifier.height(10.dp))
        Text("留一张新照片", color = ink, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(4.dp))
        Text("点击挑选相册图片", color = muted, style = MaterialTheme.typography.labelSmall, textAlign = TextAlign.Center)
    }
}

@Composable
private fun PagingControls(state: PagerState, photoCount: Int, album: Boolean) {
    val scope = rememberCoroutineScope()
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.22f
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (dark) Color.White.copy(alpha = 0.08f) else Color(0xFFFFFCF6).copy(alpha = 0.88f),
        border = BorderStroke(0.8.dp, if (dark) Color.White.copy(alpha = 0.12f) else Color(0xFFE0D6C6)),
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                enabled = state.currentPage > 0,
                onClick = { scope.launch { state.animateScrollToPage(state.currentPage - 1) } },
            ) {
                Text(if (album) "‹ 上一页" else "‹ 上一张", fontSize = 12.sp)
            }
            Text(
                text = if (album) "${state.currentPage + 1} / ${state.pageCount} 页"
                else if (state.currentPage < photoCount) "${state.currentPage + 1} / $photoCount" else "留白页",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                letterSpacing = 0.6.sp,
            )
            TextButton(
                enabled = state.currentPage < state.pageCount - 1,
                onClick = { scope.launch { state.animateScrollToPage(state.currentPage + 1) } },
            ) {
                Text(if (album) "下一页 ›" else "下一张 ›", fontSize = 12.sp)
            }
        }
    }
}

/**
 * 1. Polaroid Editorial Deck (no cartoon camera):
 *    Dynamic ambient color glow extracted from the active photo + depth-interpolated stacked cards.
 */
@Composable
private fun PolaroidDeckPhotos(
    photos: List<SpacePhoto>,
    store: OrbisCompanionSpacesStore,
    enabled: Boolean,
    onAdd: () -> Unit,
    onPhoto: (SpacePhoto) -> Unit,
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.22f
    val pager = rememberPagerState { photos.size + 1 }
    val currentPhoto = photos.getOrNull(pager.currentPage)
    val baseCanvas = if (dark) GalleryCanvasDark else GalleryCanvasLight
    val ambient = rememberPhotoAmbientColor(currentPhoto?.mediaId, store, baseCanvas)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag("space-photo-display-polaroid")
            .background(baseCanvas)
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        ambient.copy(alpha = if (dark) 0.34f else 0.22f),
                        ambient.copy(alpha = if (dark) 0.12f else 0.08f),
                        Color.Transparent,
                    ),
                    radius = 950f,
                )
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(top = 8.dp, bottom = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            HorizontalPager(
                state = pager,
                key = { photos.getOrNull(it)?.id ?: "add-photo" },
                contentPadding = PaddingValues(horizontal = 26.dp),
                pageSpacing = 12.dp,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("space-photo-pager"),
            ) { index ->
                val pageOffset = ((pager.currentPage - index) + pager.currentPageOffsetFraction).coerceIn(-1f, 1f)
                val absOffset = abs(pageOffset)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 18.dp)
                        .graphicsLayer {
                            val scale = 1f - absOffset * 0.08f
                            scaleX = scale
                            scaleY = scale
                            alpha = 1f - absOffset * 0.28f
                            rotationZ = pageOffset * -2.2f
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    // Delicate archival matte sheet peeking gently behind the centered card
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .padding(horizontal = 4.dp, vertical = 4.dp)
                            .rotate(if (index % 2 == 0) -1.8f else 1.8f)
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (dark) Color(0xFF2B2D33) else Color(0xFFEAE2D4)),
                    )
                    val photo = photos.getOrNull(index)
                    if (photo == null) {
                        Surface(
                            color = if (dark) ArchivalPaperDark else ArchivalPaperLight,
                            shape = RoundedCornerShape(6.dp),
                            shadowElevation = 8.dp,
                        ) {
                            AddPhotoPlace(enabled, onAdd, Modifier.fillMaxWidth().height(340.dp).padding(20.dp))
                        }
                    } else {
                        ArchivalPrintCard(
                            photo = photo,
                            store = store,
                            onPhoto = onPhoto,
                            modifier = Modifier.fillMaxWidth(),
                            number = index + 1,
                        )
                    }
                }
            }
            PagingControls(pager, photos.size, false)
        }
    }
}

/**
 * 2. Hardcover Editorial Photobook (luxury cloth-bound spread with realistic center gutter shadow).
 */
@Composable
private fun PhotoAlbum(
    photos: List<SpacePhoto>,
    store: OrbisCompanionSpacesStore,
    enabled: Boolean,
    onAdd: () -> Unit,
    onPhoto: (SpacePhoto) -> Unit,
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.22f
    val spreads = remember(photos.map { it.id }) { photoWallAlbumSpreads(photos.map { it.id }) }
    val byId = remember(photos) { photos.associateBy { it.id } }
    val pager = rememberPagerState { spreads.size }
    val pagePaper = if (dark) Color(0xFF26282D) else Color(0xFFFFFCF5)
    val gutterDark = if (dark) Color(0xFF121316) else Color(0xFFD8CEBE)
    val bindingColor = if (dark) Color(0xFF3A3530) else Color(0xFF7B7369)
    val ink = if (dark) ArchivalInkDark else ArchivalInkLight
    val muted = if (dark) ArchivalMutedDark else ArchivalMutedLight

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(if (dark) GalleryCanvasDark else GalleryCanvasLight)
            .testTag("space-photo-display-album")
            .verticalScroll(rememberScrollState())
            .padding(top = 12.dp, bottom = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        HorizontalPager(
            state = pager,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("space-photo-pager"),
        ) { spreadIndex ->
            val offset = ((pager.currentPage - spreadIndex) + pager.currentPageOffsetFraction).coerceIn(-1f, 1f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp)
                    .graphicsLayer {
                        rotationY = offset * 10f
                        cameraDistance = 26 * density
                    },
            ) {
                // Hardcover binding board + stacked page thickness edge
                Surface(
                    color = bindingColor,
                    shape = RoundedCornerShape(10.dp),
                    shadowElevation = 10.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(0.dp),
                    ) {
                        spreads[spreadIndex].forEachIndexed { side, id ->
                            val pageBrush = if (side == 0) {
                                Brush.horizontalGradient(
                                    0.0f to gutterDark.copy(alpha = 0.25f),
                                    0.05f to pagePaper,
                                    0.86f to pagePaper,
                                    0.95f to gutterDark.copy(alpha = 0.45f),
                                    1.0f to gutterDark.copy(alpha = 0.85f),
                                )
                            } else {
                                Brush.horizontalGradient(
                                    0.0f to gutterDark.copy(alpha = 0.85f),
                                    0.05f to gutterDark.copy(alpha = 0.42f),
                                    0.14f to pagePaper,
                                    0.95f to pagePaper,
                                    1.0f to gutterDark.copy(alpha = 0.25f),
                                )
                            }
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(
                                        RoundedCornerShape(
                                            topStart = if (side == 0) 5.dp else 0.dp,
                                            bottomStart = if (side == 0) 5.dp else 0.dp,
                                            topEnd = if (side == 1) 5.dp else 0.dp,
                                            bottomEnd = if (side == 1) 5.dp else 0.dp,
                                        )
                                    )
                                    .background(pageBrush)
                                    .padding(horizontal = 10.dp, vertical = 18.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                val photo = id?.let(byId::get)
                                if (photo != null) {
                                    PhotoWallImage(
                                        photo = photo,
                                        store = store,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(3.dp))
                                            .clickable { onPhoto(photo) },
                                        frameRatio = .72f,
                                        contentScale = ContentScale.Crop,
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 56.dp)
                                            .clickable { onPhoto(photo) }
                                            .padding(top = 10.dp),
                                        contentAlignment = Alignment.TopStart,
                                    ) {
                                        if (photo.note.isNotBlank()) {
                                            Text(
                                                text = photo.note,
                                                color = ink,
                                                style = MaterialTheme.typography.bodySmall,
                                                lineHeight = 17.sp,
                                                maxLines = 3,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        } else {
                                            Text(
                                                text = formatPhotoDate(photo.createdAt),
                                                color = muted.copy(alpha = 0.65f),
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                        }
                                    }
                                } else {
                                    AddPhotoPlace(enabled, onAdd, Modifier.fillMaxWidth().aspectRatio(.72f))
                                    Spacer(Modifier.height(56.dp))
                                }
                                Text(
                                    text = "— ${(spreadIndex * 2 + side + 1).toString().padStart(2, '0')} —",
                                    color = muted.copy(alpha = 0.72f),
                                    fontSize = 10.sp,
                                    fontStyle = FontStyle.Italic,
                                    letterSpacing = 1.sp,
                                )
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        PagingControls(pager, photos.size, true)
    }
}

/**
 * 3. Minimalist Champagne-Brass Exhibition Wall (no clunky brown rod or chunky pegs):
 *    2-column spacious fine-art frames on phone (3-col on tablet) suspended cleanly below slender brass wire.
 */
@Composable
private fun HangingPhotos(
    photos: List<SpacePhoto>,
    store: OrbisCompanionSpacesStore,
    enabled: Boolean,
    onAdd: () -> Unit,
    onPhoto: (SpacePhoto) -> Unit,
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.22f
    val wireColor = if (dark) Color(0xFFB59D78).copy(alpha = 0.55f) else Color(0xFFAE9671).copy(alpha = 0.65f)
    val clipMetal = if (dark) Color(0xFFD5BF98) else Color(0xFF9C8461)

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .testTag("space-photo-display-hanging")
            .background(if (dark) GalleryCanvasDark else GalleryCanvasLight),
    ) {
        val columns = if (maxWidth >= 520.dp) 3 else 2
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 12.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            items(photos.chunked(columns), key = { row -> row.joinToString { it.id } }) { row ->
                Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
                    Canvas(Modifier.matchParentSize()) {
                        val rope = Path().apply {
                            moveTo(0f, 10.dp.toPx())
                            quadraticTo(size.width / 2f, 34.dp.toPx(), size.width, 10.dp.toPx())
                        }
                        drawPath(rope, wireColor, style = Stroke(width = 1.1.dp.toPx(), cap = StrokeCap.Round))
                        row.indices.forEach { column ->
                            val x = size.width * (column + .5f) / columns
                            val y = (photoWallRopeY(column, columns) * 0.55f).dp.toPx()
                            drawLine(wireColor, Offset(x, y), Offset(x, y + 14.dp.toPx()), 1.dp.toPx())
                            // Tiny minimal brass ring clip ABOVE the card — never overlaps the photo
                            drawRoundRect(
                                color = clipMetal,
                                topLeft = Offset(x - 3.dp.toPx(), y + 11.dp.toPx()),
                                size = Size(6.dp.toPx(), 10.dp.toPx()),
                                cornerRadius = CornerRadius(2.dp.toPx()),
                            )
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        row.forEachIndexed { index, photo ->
                            val drop = (photoWallRopeY(index, columns) * 0.55f + 18f).dp
                            Box(Modifier.weight(1f).padding(top = drop)) {
                                ArchivalPrintCard(
                                    photo = photo,
                                    store = store,
                                    onPhoto = onPhoto,
                                    modifier = Modifier.fillMaxWidth(),
                                    frameRatio = .76f,
                                    contentScale = ContentScale.Crop,
                                    compactFooter = true,
                                )
                            }
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
            item {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                    color = if (dark) ArchivalPaperDark else ArchivalPaperLight,
                    shape = RoundedCornerShape(10.dp),
                    shadowElevation = 2.dp,
                ) {
                    AddPhotoPlace(enabled, onAdd, Modifier.fillMaxWidth().height(132.dp))
                }
            }
        }
    }
}

/**
 * 4. Curated Waterfall Gallery (Afilmory / PicImpact inspired):
 *    True-aspect-ratio uncropped masonry with museum breathing room, delicate paper grain, and subtle corner accent.
 */
@Composable
private fun GalleryWaterfallWall(
    photos: List<SpacePhoto>,
    store: OrbisCompanionSpacesStore,
    enabled: Boolean,
    onAdd: () -> Unit,
    onPhoto: (SpacePhoto) -> Unit,
) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.22f
    val wallBg = if (dark) GalleryCanvasDark else GalleryCanvasLight
    val grainColor = if (dark) Color.White.copy(alpha = 0.03f) else Color(0xFF9F8F7D).copy(alpha = 0.06f)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag("space-photo-display-collage")
            .background(wallBg)
            .drawWithCache {
                val dots = Path()
                val step = 14.dp.toPx()
                var y = 0f
                var row = 0
                while (y < size.height) {
                    var x = if (row % 2 == 0) 0f else step / 2f
                    while (x < size.width) {
                        dots.moveTo(x, y)
                        dots.lineTo(x + 1.2.dp.toPx(), y + 0.8.dp.toPx())
                        x += step
                    }
                    y += step
                    row++
                }
                onDrawBehind { drawPath(dots, grainColor, style = Stroke(0.7.dp.toPx())) }
            },
    ) {
        LazyVerticalStaggeredGrid(
            columns = StaggeredGridCells.Fixed(2),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalItemSpacing = 14.dp,
        ) {
            itemsIndexed(photos, key = { _, photo -> photo.id }) { index, photo ->
                val gentleTilt = photoWallCollageTilt(index) * 0.45f
                Box(
                    modifier = Modifier
                        .padding(top = if (index == 1) 14.dp else 2.dp)
                        .rotate(gentleTilt),
                ) {
                    ArchivalPrintCard(
                        photo = photo,
                        store = store,
                        onPhoto = onPhoto,
                        modifier = Modifier.fillMaxWidth(),
                        number = index + 1,
                        compactFooter = true,
                    )
                }
            }
            item {
                Surface(
                    color = if (dark) ArchivalPaperDark else ArchivalPaperLight,
                    shape = RoundedCornerShape(10.dp),
                    shadowElevation = 3.dp,
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    AddPhotoPlace(enabled, onAdd, Modifier.fillMaxWidth().height(176.dp).padding(6.dp))
                }
            }
        }
    }
}
