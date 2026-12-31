package me.rerere.rikkahub.ui.components.ai

import me.rerere.rikkahub.data.orbis.OrbisStickerLimits
import org.junit.Assert.*
import org.junit.Test

class OrbisStickerPanelLogicTest {
    @Test fun commaAndNewlineNormalizeWithoutReordering() {
        assertEquals(listOf("抱抱", "安慰", "想你时"), parseStickerEditorTags(" 抱抱，安慰\r\n想你时,抱抱 "))
    }

    @Test fun semicolonAndInternalSpacesRemainPartOfAUserTag() {
        assertEquals(listOf("happy when tired; gentle"), parseStickerEditorTags("happy when tired; gentle"))
    }

    @Test fun emptyTagsCannotBeSaved() {
        assertNotNull(stickerEditorError(parseStickerEditorTags(" ,，\r\n ")))
    }

    @Test fun validTagsHaveNoError() {
        assertNull(stickerEditorError(parseStickerEditorTags("抱抱，安慰，想你时")))
    }

    @Test fun tooManyTagsAreRejectedNotTruncated() {
        val tags = (1..OrbisStickerLimits.MAX_TAGS + 1).map { "标签$it" }
        val parsed = parseStickerEditorTags(tags.joinToString(","))
        assertEquals(tags, parsed)
        assertNotNull(stickerEditorError(parsed))
    }

    @Test fun overlongTagIsRejectedNotTruncated() {
        val raw = "长".repeat(OrbisStickerLimits.MAX_TAG_LENGTH + 1)
        assertEquals(listOf(raw), parseStickerEditorTags(raw))
        assertNotNull(stickerEditorError(parseStickerEditorTags(raw)))
    }

    @Test fun totalLengthLimitIsEnforced() {
        val tags = List(7) { "长".repeat(OrbisStickerLimits.MAX_TAG_LENGTH - 1) + it }
        assertTrue(tags.size <= OrbisStickerLimits.MAX_TAGS)
        assertTrue(tags.sumOf(String::length) > OrbisStickerLimits.MAX_TAG_TOTAL_LENGTH)
        assertNotNull(stickerEditorError(tags))
    }

    @Test fun exactBoundariesAreAccepted() {
        val tags = List(6) { "长".repeat(OrbisStickerLimits.MAX_TAG_LENGTH - 1) + it }
        assertEquals(OrbisStickerLimits.MAX_TAG_TOTAL_LENGTH, tags.sumOf(String::length))
        assertNull(stickerEditorError(tags))
    }

    @Test fun serviceRejectionIsPreservedWithoutInventingAnotherCause() {
        val reason = "当前工具操作尚未结束，请处理完成后重新点选表情。"
        assertEquals(listOf(reason), stickerPanelFeedback(reason, false, false, true, true, null))
    }

    @Test fun currentGeneratingBlockDoesNotErasePreviousOutcome() {
        val outcome = "图片已发送，原草稿保持不变。"
        val reason = "当前回复尚未结束，请完成或停止本轮后再发送表情。"
        assertEquals(listOf(outcome, reason), stickerPanelFeedback(outcome, false, false, true, false, reason))
    }

    @Test fun busyAndWriteBlockedHaveVisibleFeedbackEvenWithoutCallbackResult() {
        assertTrue(stickerPanelFeedback(null, true, false, true, true, null).single().contains("正在处理"))
        assertTrue(stickerPanelFeedback(null, false, true, true, true, null).single().contains("重新核验"))
        assertTrue(stickerPanelFeedback(null, false, false, false, false, null).isEmpty())
    }

    @Test fun identicalRejectionIsNotAnnouncedTwice() {
        val reason = "正在编辑消息，请完成或取消编辑后再发送表情。"
        assertEquals(listOf(reason), stickerPanelFeedback(reason, false, false, true, false, reason))
    }

    @Test fun stickerTileDoesNotDimDuringTransientScrollLoad() {
        assertFalse(
            shouldDimStickerTile(
                busy = false,
                writeBlocked = false,
                managing = false,
                hasSendCallback = true,
                sendEnabled = true,
                fileResolved = false,
                fileLoading = true,
            )
        )
        assertTrue(
            shouldDimStickerTile(
                busy = false,
                writeBlocked = false,
                managing = false,
                hasSendCallback = true,
                sendEnabled = true,
                fileResolved = false,
                fileLoading = false,
            )
        )
        assertFalse(
            shouldDimStickerTile(
                busy = false,
                writeBlocked = false,
                managing = false,
                hasSendCallback = true,
                sendEnabled = true,
                fileResolved = true,
                fileLoading = false,
            )
        )
        assertTrue(
            shouldDimStickerTile(
                busy = true,
                writeBlocked = false,
                managing = false,
                hasSendCallback = true,
                sendEnabled = true,
                fileResolved = true,
                fileLoading = false,
            )
        )
        assertTrue(
            shouldDimStickerTile(
                busy = false,
                writeBlocked = false,
                managing = false,
                hasSendCallback = true,
                sendEnabled = false,
                fileResolved = true,
                fileLoading = false,
            )
        )
        assertFalse(
            shouldDimStickerTile(
                busy = false,
                writeBlocked = false,
                managing = true,
                hasSendCallback = true,
                sendEnabled = false,
                fileResolved = true,
                fileLoading = false,
            )
        )
    }
}
