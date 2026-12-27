package me.rerere.rikkahub.ui.components.message

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatImageGridPolicyTest {

    @Test
    fun gridColumnsFollowCompactMultiImageRules() {
        assertEquals(1, computeChatImageGridColumns(0))
        assertEquals(1, computeChatImageGridColumns(1))
        assertEquals(2, computeChatImageGridColumns(2))
        assertEquals(3, computeChatImageGridColumns(3))
        assertEquals(2, computeChatImageGridColumns(4))
        assertEquals(3, computeChatImageGridColumns(5))
        assertEquals(3, computeChatImageGridColumns(6))
        assertEquals(3, computeChatImageGridColumns(9))
    }

    @Test
    fun partitionRowsSplitsEvenAndIncompleteTailRowsCleanly() {
        assertEquals(emptyList<IntRange>(), partitionChatImageRows(0))
        assertEquals(listOf(0..1), partitionChatImageRows(2))
        assertEquals(listOf(0..2), partitionChatImageRows(3))
        assertEquals(listOf(0..1, 2..3), partitionChatImageRows(4))
        assertEquals(listOf(0..2, 3..4), partitionChatImageRows(5))
        assertEquals(listOf(0..2, 3..5, 6..8), partitionChatImageRows(9))
    }

    @Test
    fun groupMessagePartsGroupsConsecutiveNormalImagesOnlyAndKeepsSingleOrVideoSeparate() {
        val parts = listOf(
            UIMessagePart.Text("看这三张图"),
            UIMessagePart.Image("file:///a.jpg"),
            UIMessagePart.Image("file:///b.jpg"),
            UIMessagePart.Image("file:///c.jpg"),
            UIMessagePart.Text("中间文字"),
            UIMessagePart.Image("file:///single.jpg"),
            UIMessagePart.Image("orbis-video-frame://call1/f1"),
            UIMessagePart.Image("file:///d.jpg"),
            UIMessagePart.Image("file:///e.jpg"),
        )
        val blocks = parts.groupMessageParts()
        assertEquals(6, blocks.size)
        assertTrue(blocks[0] is MessagePartBlock.ContentBlock)
        val firstGrid = blocks[1] as MessagePartBlock.ImageGroupBlock
        assertEquals(3, firstGrid.items.size)
        assertEquals(listOf(1, 2, 3), firstGrid.items.map { it.partIndex })
        assertTrue(blocks[2] is MessagePartBlock.ContentBlock)
        val singleBlock = blocks[3] as MessagePartBlock.ContentBlock
        assertEquals("file:///single.jpg", (singleBlock.part as UIMessagePart.Image).url)
        val videoFrameBlock = blocks[4] as MessagePartBlock.ContentBlock
        assertEquals("orbis-video-frame://call1/f1", (videoFrameBlock.part as UIMessagePart.Image).url)
        val secondGrid = blocks[5] as MessagePartBlock.ImageGroupBlock
        assertEquals(2, secondGrid.items.size)
        assertEquals(listOf(7, 8), secondGrid.items.map { it.partIndex })
    }

    @Test
    fun previewIndexSpansAllPreviewableImagesAcrossTextAndSkipsLoadingOrVideoFrames() {
        val parts = listOf(
            UIMessagePart.Image("file:///1.png"),
            UIMessagePart.Image(""),
            UIMessagePart.Image("data:image/png;base64,   "),
            UIMessagePart.Image("file:///2.png"),
            UIMessagePart.Text("分隔"),
            UIMessagePart.Image("orbis-video-frame://call/1"),
            UIMessagePart.Image("file:///1.png"), // duplicate URL gets its own distinct page
        )
        assertTrue(isChatImageLoadingUrl(""))
        assertTrue(isChatImageLoadingUrl("data:image/jpeg;base64, "))
        assertFalse(isChatImageLoadingUrl("file:///1.png"))

        val preview = buildChatMessageImagePreviewIndex(parts)
        assertEquals(listOf("file:///1.png", "file:///2.png", "file:///1.png"), preview.previewUrls)
        assertEquals(0, preview.partIndexToPreviewPage[0])
        assertEquals(null, preview.partIndexToPreviewPage[1])
        assertEquals(null, preview.partIndexToPreviewPage[2])
        assertEquals(1, preview.partIndexToPreviewPage[3])
        assertEquals(null, preview.partIndexToPreviewPage[5])
        assertEquals(2, preview.partIndexToPreviewPage[6])
    }

    @Test
    fun imageExportOutcomeMapsOnlySavedToSuccessAndNeverMasksPermissionOrFailure() {
        val saved = me.rerere.rikkahub.ui.components.ui.imageExportOutcomeFeedback(
            me.rerere.rikkahub.utils.ImageExportOutcome.SAVED,
        )
        assertEquals(com.dokar.sonner.ToastType.Success, saved.second)
        assertTrue(saved.first.contains("已保存"))

        val perm = me.rerere.rikkahub.ui.components.ui.imageExportOutcomeFeedback(
            me.rerere.rikkahub.utils.ImageExportOutcome.PERMISSION_REQUESTED,
        )
        assertEquals(com.dokar.sonner.ToastType.Warning, perm.second)
        assertFalse(perm.first.contains("已保存"))

        val failed = me.rerere.rikkahub.ui.components.ui.imageExportOutcomeFeedback(
            me.rerere.rikkahub.utils.ImageExportOutcome.FAILED,
        )
        assertEquals(com.dokar.sonner.ToastType.Error, failed.second)
        assertFalse(failed.first.contains("已保存"))
    }
}
