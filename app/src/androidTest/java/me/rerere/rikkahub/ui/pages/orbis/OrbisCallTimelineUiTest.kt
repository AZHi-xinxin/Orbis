package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceArchiveStatus
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRecord
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallStatus
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceTranscriptEntry
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.pages.chat.OrbisCallFile
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OrbisCallTimelineUiTest {
    @get:Rule val compose = createShellComposeRule()
    private val record = OrbisVoiceCallRecord("synthetic-call", "synthetic-chat", "synthetic-ai", 1000,
        connectedAtMs = 1000, endedAtMs = 566000, durationMs = 565000,
        status = OrbisVoiceCallStatus.INTERRUPTED, archiveStatus = OrbisVoiceArchiveStatus.FAILED,
        transcript = listOf(OrbisVoiceTranscriptEntry("entry-1", "user", "合成通话原文", 2000)))

    @Test fun wakeCardIsNarrowAndAllDetailsRequireExpansion() {
        compose.setContent { MaterialTheme {
            OrbisCallTimelineCardContent(record.copy(wakePhrase="阿止",wakeEventId="event",summary="合成唤醒摘要"),
                onSourceDetails = {})
        } }
        compose.onNodeWithText("语音唤醒 ·", substring=true).assertExists()
        compose.onNodeWithText("合成唤醒摘要").assertDoesNotExist()
        compose.onNodeWithText("查看完整记录").assertDoesNotExist()
        compose.onNodeWithTag("orbis-call-source-details").assertDoesNotExist()
        compose.onNodeWithTag("orbis-call-timeline-toggle").performClick()
        compose.onNodeWithText("合成唤醒摘要").assertExists()
        compose.onNodeWithText("查看完整记录").assertExists()
        compose.onNodeWithTag("orbis-call-source-details").assertExists()
        compose.onNodeWithTag("orbis-call-timeline-toggle").performClick()
        compose.onNodeWithText("合成唤醒摘要").assertDoesNotExist()
    }

    @Test fun interruptedRecordIsFoldedByDefaultAndRetryNeedsExplicitAction() {
        var retries = 0
        compose.setContent { MaterialTheme {
            OrbisCallTimelineCardContent(record, onRetry = { retries++ })
        } }
        compose.onNodeWithText("◌  通话时长 9分25秒（异常终止）").assertExists()
        compose.onNodeWithText("未归档 · 原文保留 · 可重试").assertExists()
        compose.onNodeWithText("我：合成通话原文").assertDoesNotExist()
        compose.onNodeWithTag("orbis-call-timeline-toggle").performClick()
        compose.onNodeWithText("我：合成通话原文").assertExists()
        compose.runOnIdle { assertEquals(0, retries) }
        compose.onNodeWithText("手动恢复总结").performClick()
        compose.runOnIdle { assertEquals(1, retries) }
    }

    @Test fun pendingWakeWithAutomaticSummaryOffCanBeSummarizedWithOneClick() {
        var requests = 0
        compose.setContent { MaterialTheme {
            OrbisCallTimelineCardContent(record.copy(wakePhrase = "哥哥", wakeEventId = "event",
                wakeUntilManualMessage = true, wakeAutoSummarize = false,
                status = OrbisVoiceCallStatus.ACTIVE, endedAtMs = null, durationMs = null,
                archiveStatus = OrbisVoiceArchiveStatus.PENDING), onRetry = { requests++ })
        } }
        compose.onNodeWithText("手动恢复总结").assertDoesNotExist()
        compose.onNodeWithTag("orbis-call-timeline-toggle").performClick()
        compose.onNodeWithText("手动恢复总结").performClick()
        compose.runOnIdle { assertEquals(1, requests) }
        compose.onNodeWithText("确认").assertDoesNotExist()
    }

    @Test fun stuckGeneratingWakeOffersImmediateNewRequest() {
        var requests = 0
        compose.setContent { MaterialTheme {
            OrbisCallTimelineCardContent(record.copy(wakePhrase = "哥哥", wakeEventId = "event",
                archiveStatus = OrbisVoiceArchiveStatus.GENERATING), onRetry = { requests++ })
        } }
        compose.onNodeWithTag("orbis-call-timeline-toggle").performClick()
        compose.onNodeWithText("重新请求总结").performClick()
        compose.runOnIdle { assertEquals(1, requests) }
        compose.onNodeWithText("确认").assertDoesNotExist()
    }

    @Test fun activeCallHasOneQuietCardAndDoesNotOfferArchive() {
        compose.setContent { MaterialTheme {
            OrbisCallTimelineCardContent(record.copy(status = OrbisVoiceCallStatus.ACTIVE,
                archiveStatus = OrbisVoiceArchiveStatus.PENDING, endedAtMs = null, durationMs = null))
        } }
        compose.onNodeWithText("◌  正在通话中").assertExists()
        compose.onNodeWithText("我：合成通话原文").assertDoesNotExist()
        compose.onNodeWithText("手动恢复总结").assertDoesNotExist()
        compose.onNodeWithText("CALL_MODE_V1", substring = true).assertDoesNotExist()
    }

    @Test fun missingArchiveShowsSourceFallbackAndKeepsSourceActionsWithoutModelCalls() {
        var sourceActions = 0
        var retries = 0
        compose.setContent { MaterialTheme {
            OrbisCallTimelineCardContent(null, readFailed = true, onRetry = { retries++ },
                sourceFallback = {
                    Text("合成导入通话逐句原文")
                    TextButton(onClick = { sourceActions++ }) { Text("合成原消息操作") }
                })
        } }
        compose.onNodeWithTag("orbis-call-timeline-source-fallback").assertExists()
        compose.onNodeWithText("合成导入通话逐句原文").assertExists()
        compose.onNodeWithText("手动恢复总结").assertDoesNotExist()
        compose.onNodeWithText("合成原消息操作").performClick()
        compose.runOnIdle {
            assertEquals(1, sourceActions)
            assertEquals(0, retries)
        }
    }

    @Test fun archiveLoadingAndReadableArchiveDoNotRenderSourceFallback() {
        compose.setContent { MaterialTheme {
            OrbisCallTimelineCardContent(record, sourceFallback = { Text("不应显示的重复原文") })
            OrbisCallTimelineCardContent(null, readFailed = false,
                sourceFallback = { Text("不应显示的读取中原文") })
        } }
        compose.onNodeWithText("不应显示的重复原文").assertDoesNotExist()
        compose.onNodeWithText("不应显示的读取中原文").assertDoesNotExist()
        compose.onNodeWithText("◌  正在读取通话记录…").assertExists()
    }

    @Test fun fileEntryStaysVisibleWhenCallBodyIsCollapsedAndDoesNotOpenAutomatically() {
        var opens = 0
        val file = OrbisCallFile.Workspace("/workspace/需求单.md", 100, 2000,
            "synthetic-message", "synthetic-tool", "synthetic-workspace")
        compose.setContent { MaterialTheme { Column {
            OrbisCallTimelineCardContent(record)
            OrbisCallFileAttachmentsContent(listOf(file)) { opens++ }
        } } }
        compose.onNodeWithText("我：合成通话原文").assertDoesNotExist()
        compose.onNodeWithText("文件 · 需求单.md").assertExists()
        compose.runOnIdle { assertEquals(0, opens) }
        compose.onNodeWithTag("orbis-call-timeline-toggle").performClick()
        compose.onNodeWithTag("orbis-call-timeline-toggle").performClick()
        compose.onNodeWithText("文件 · 需求单.md").performClick()
        compose.runOnIdle { assertEquals(1, opens) }
    }

    @Test fun rawToolHistoryRequiresExplicitHumanAction() {
        var opens = 0
        compose.setContent { MaterialTheme {
            OrbisCallTimelineCardContent(record, onSourceDetails = { opens++ })
        } }
        compose.onNodeWithTag("orbis-call-source-details").assertExists()
        compose.runOnIdle { assertEquals(0, opens) }
        compose.onNodeWithTag("orbis-call-source-details").performClick()
        compose.runOnIdle { assertEquals(1, opens) }
    }
    @Test fun emptyEndedRecordShowsNoSummaryNeededAndKeepsRecordDetails() {
        val empty = record.copy(transcript = emptyList(), archiveStatus = OrbisVoiceArchiveStatus.NOT_NEEDED)
        compose.setContent { MaterialTheme { OrbisCallTimelineCardContent(empty) } }
        compose.onNodeWithText("无可整理内容 · 无需总结").assertExists()
        compose.onNodeWithText("手动恢复总结").assertDoesNotExist()
        compose.onNodeWithText("查看完整记录").assertExists()
        compose.onNodeWithTag("orbis-call-timeline-toggle").performClick()
        compose.onNodeWithText("本次没有语音文字，通话时间和结束信息已保留。").assertExists()
    }

    @Test fun historySheetReadsLegacyEmptyPendingRecordAsNoSummaryNeeded() {
        val storage = object : me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallStorage {
            override val lockKey = java.util.UUID.randomUUID().toString()
            val empty = record.copy(transcript = emptyList(), archiveStatus = OrbisVoiceArchiveStatus.PENDING)
            override fun ids() = listOf(empty.id)
            override fun read(id: String) = me.rerere.rikkahub.utils.JsonInstant.encodeToString(empty)
            override fun write(id: String, value: String) { error("browsing must not rewrite") }
        }
        val repository = me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRepository(storage)
        compose.setContent { MaterialTheme {
            OrbisVoiceCallHistorySheet(repository, initialCallId = record.id, onRetry = { error("empty record needs no model") }, onDismiss = {})
        } }
        compose.waitForIdle()
        compose.onNodeWithText("无可整理内容 · 无需总结").assertExists()
        compose.onNodeWithText("等待 AI 整理").assertDoesNotExist()
        compose.onNodeWithText("手动恢复总结").assertDoesNotExist()
    }

}
