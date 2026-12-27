package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.modifier.shimmer

private val BLANK_DATA_IMAGE_REGEX = Regex("^data:image/[^;]*;base64,\\s*$")

internal fun isChatImageLoadingUrl(url: String): Boolean =
    url.isBlank() || BLANK_DATA_IMAGE_REGEX.matches(url)

internal fun isGroupableChatImagePart(part: UIMessagePart): Boolean =
    part is UIMessagePart.Image && !part.url.startsWith("orbis-video-frame://")

/**
 * Pure grid column policy for chat multi-image layout (#68):
 * - 1 image: single image display (1 col)
 * - 2 or 4 images: 2 columns (horizontal pair or compact 2x2 square)
 * - 3, 5, 6, 7, 8, 9+ images: 3 columns (compact horizontal / nine-grid style)
 */
internal fun computeChatImageGridColumns(count: Int): Int = when {
    count <= 1 -> 1
    count == 2 || count == 4 -> 2
    else -> 3
}

/**
 * Splits [count] items into uniform row index ranges according to [computeChatImageGridColumns].
 */
internal fun partitionChatImageRows(count: Int): List<IntRange> {
    if (count <= 0) return emptyList()
    val cols = computeChatImageGridColumns(count)
    val rows = mutableListOf<IntRange>()
    var start = 0
    while (start < count) {
        val endExclusive = minOf(start + cols, count)
        rows += start until endExclusive
        start = endExclusive
    }
    return rows
}

/**
 * Collects all non-video, non-loading image URLs in a message together with a map from
 * original part index to its 0-based index in the full-screen swipe viewer.
 */
internal data class ChatMessageImagePreviewIndex(
    val previewUrls: List<String>,
    val partIndexToPreviewPage: Map<Int, Int>,
)

internal fun buildChatMessageImagePreviewIndex(parts: List<UIMessagePart>): ChatMessageImagePreviewIndex {
    val urls = mutableListOf<String>()
    val indexMap = linkedMapOf<Int, Int>()
    parts.forEachIndexed { idx, part ->
        if (part is UIMessagePart.Image &&
            !part.url.startsWith("orbis-video-frame://") &&
            !isChatImageLoadingUrl(part.url)
        ) {
            indexMap[idx] = urls.size
            urls += part.url
        }
    }
    return ChatMessageImagePreviewIndex(
        previewUrls = urls,
        partIndexToPreviewPage = indexMap,
    )
}

data class ChatImageTileItem(
    val partIndex: Int,
    val image: UIMessagePart.Image,
)

@Composable
internal fun ChatMessageImageGrid(
    items: List<ChatImageTileItem>,
    previewIndex: ChatMessageImagePreviewIndex,
    onLongClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    if (items.isEmpty()) return
    val columns = computeChatImageGridColumns(items.size)
    val rows = partitionChatImageRows(items.size)
    val maxGridWidth = if (columns == 2) 236.dp else 276.dp
    val tileShape = RoundedCornerShape(10.dp)

    Column(
        modifier = modifier
            .widthIn(max = maxGridWidth)
            .fillMaxWidth()
            .testTag("chat-image-grid-${items.size}"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        rows.forEach { range ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (i in range) {
                    val item = items[i]
                    val loading = isChatImageLoadingUrl(item.image.url)
                    if (loading) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .aspectRatio(1f)
                                .clip(tileShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .shimmer(isLoading = true),
                        )
                    } else {
                        val pageIndex = previewIndex.partIndexToPreviewPage[item.partIndex] ?: 0
                        ZoomableAsyncImage(
                            model = item.image.url,
                            contentDescription = "图片 ${pageIndex + 1}",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .weight(1f)
                                .aspectRatio(1f)
                                .clip(tileShape)
                                .testTag("chat-image-tile-${item.partIndex}"),
                            onLongClick = onLongClick,
                            previewImages = previewIndex.previewUrls.takeIf { it.isNotEmpty() },
                            previewIndex = pageIndex,
                        )
                    }
                }
                val emptySlots = columns - (range.last - range.first + 1)
                repeat(emptySlots) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}
