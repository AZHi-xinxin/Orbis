package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRCorrectionNotice
import me.rerere.asr.ASRCorrectionResult
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.rikkahub.data.model.OrbisVoicePcmBuffer
import me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.hooks.CustomAsrState
import me.rerere.rikkahub.ui.pages.orbis.OrbisVisualTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Pure UI tests for WeChat-style quick voice overlay and skip-confirm review dialog. Zero Koin/mic/network. */
@RunWith(AndroidJUnit4::class)
class OrbisQuickVoiceNoteUiTest {
    @get:Rule val compose = createShellComposeRule()

    private class FakeAsrState(available: Boolean = true) : CustomAsrState {
        override val state = MutableStateFlow(ASRState(status = ASRStatus.Idle, isAvailable = available))
        override val correctionReview = MutableStateFlow<ASRCorrectionResult?>(null)
        override val correctionNotice = MutableStateFlow(ASRCorrectionNotice())
        override fun dismissCorrectionNotice(eventId: Long) = Unit
        override fun start(onTranscriptChange: (String) -> Unit) = Unit
        override fun startVoiceNote(onTranscriptChange: (String) -> Unit, onPcm: (ByteArray, Int) -> Unit): Boolean = false
        override fun stop() = Unit
        override fun cleanup() = Unit
    }

    private fun syntheticPcmBuffer(): OrbisVoicePcmBuffer {
        val buf = OrbisVoicePcmBuffer()
        val pcm = ByteBuffer.allocate(16_000 * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(16_000) { putShort((kotlin.math.sin(2 * Math.PI * 440 * it / 16_000) * 8000).toInt().toShort()) }
        }.array()
        buf.append(pcm, 16_000)
        return buf
    }

    @Test fun quickVoiceOverlayMatchesWeChatLayoutAcrossAllThreeZones() {
        val zone = mutableStateOf(QuickVoiceZone.REVIEW)
        val directSending = mutableStateOf(false)
        compose.setContent {
            MaterialTheme {
                OrbisVisualTheme(darkTheme = false) {
                    OrbisQuickVoiceOverlay(
                        zone = zone.value,
                        elapsedSeconds = 5,
                        waveLevels = List(18) { 0.45f },
                        directSending = directSending.value,
                        directSendHint = "当前模型支持原声直传，松手即发",
                    )
                }
            }
        }

        // Default bottom center arc -> REVIEW
        compose.onNodeWithTag("orbis-quick-voice-overlay").assertIsDisplayed()
        compose.onNodeWithTag("orbis-quick-voice-bubble-review").assertIsDisplayed()
        compose.onNodeWithText("松手 核对文字").assertIsDisplayed()
        compose.onNodeWithText("取消").assertIsDisplayed()
        compose.onNodeWithText("无需核对 直接发送").assertIsDisplayed()
        compose.onNodeWithText("松手进入核对").assertIsDisplayed()

        // Left pill -> CANCEL
        compose.runOnIdle { zone.value = QuickVoiceZone.CANCEL }
        compose.onNodeWithTag("orbis-quick-voice-bubble-cancel").assertIsDisplayed()
        compose.onNodeWithText("松手 取消").assertIsDisplayed()

        // Right pill -> DIRECT_SEND
        compose.runOnIdle { zone.value = QuickVoiceZone.DIRECT_SEND }
        compose.onNodeWithTag("orbis-quick-voice-bubble-direct_send").assertIsDisplayed()
        compose.onNodeWithText("松手 直接发送").assertIsDisplayed()
        compose.onNodeWithText("当前模型支持原声直传，松手即发").assertIsDisplayed()

        // Direct-sending progress state
        compose.runOnIdle { directSending.value = true }
        compose.onNodeWithTag("orbis-quick-voice-sending").assertIsDisplayed()
        compose.onNodeWithText("正在完成语音处理并发送…").assertIsDisplayed()
    }

    @Test fun quickVoiceOverlayStaysFullScreenWhenAnchoredInsideBottomInputBar() {
        var rootWidthPx = 0
        var rootHeightPx = 0
        compose.setContent {
            val root = LocalView.current.rootView
            rootWidthPx = root.width
            rootHeightPx = root.height
            MaterialTheme {
                OrbisVisualTheme(darkTheme = false) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        // Reproduce ChatInput sitting at the very bottom of the viewport.
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(64.dp),
                        ) {
                            OrbisQuickVoiceOverlay(
                                zone = QuickVoiceZone.REVIEW,
                                elapsedSeconds = 3,
                                waveLevels = List(18) { 0.5f },
                                directSending = false,
                                directSendHint = "当前模型支持原声直传，松手即发",
                            )
                        }
                    }
                }
            }
        }

        val overlayNode = compose.onNodeWithTag("orbis-quick-voice-overlay").assertIsDisplayed().fetchSemanticsNode()
        val bubbleNode = compose.onNodeWithTag("orbis-quick-voice-bubble-review").assertIsDisplayed().fetchSemanticsNode()
        val cancelNode = compose.onNodeWithTag("orbis-quick-voice-pill-cancel").assertIsDisplayed().fetchSemanticsNode()
        val directSendNode = compose.onNodeWithTag("orbis-quick-voice-pill-direct-send").assertIsDisplayed().fetchSemanticsNode()
        val arcNode = compose.onNodeWithTag("orbis-quick-voice-bottom-arc").assertIsDisplayed().fetchSemanticsNode()

        // The overlay must start at physical screen top-left (0, 0) and cover the full root viewport,
        // never shifted halfway down the screen by the bottom ChatInput anchor.
        assertTrue("root viewport must be measured", rootWidthPx > 0 && rootHeightPx > 0)
        assertTrue(
            "overlay physical screen top (${overlayNode.positionOnScreen.y}) must start at top of screen",
            overlayNode.positionOnScreen.y <= 2f,
        )
        assertTrue(
            "overlay top (${overlayNode.boundsInWindow.top}) must anchor at top of window",
            overlayNode.boundsInWindow.top <= 2f,
        )
        assertTrue(
            "overlay height (${overlayNode.boundsInWindow.height}) must cover full root height ($rootHeightPx)",
            overlayNode.boundsInWindow.height >= rootHeightPx - 4f,
        )
        val cancelScreenBottom = cancelNode.positionOnScreen.y + cancelNode.size.height
        val directSendScreenBottom = directSendNode.positionOnScreen.y + directSendNode.size.height
        val arcScreenBottom = arcNode.positionOnScreen.y + arcNode.size.height
        assertTrue(
            "cancel pill must be inside physical screen (top=${cancelNode.positionOnScreen.y}, bottom=$cancelScreenBottom, h=$rootHeightPx)",
            cancelNode.positionOnScreen.y >= 0f && cancelScreenBottom <= rootHeightPx + 4f,
        )
        assertTrue(
            "direct-send pill must be inside physical screen (top=${directSendNode.positionOnScreen.y}, bottom=$directSendScreenBottom, h=$rootHeightPx)",
            directSendNode.positionOnScreen.y >= 0f && directSendScreenBottom <= rootHeightPx + 4f,
        )
        assertTrue(
            "bottom arc must be inside physical screen (top=${arcNode.positionOnScreen.y}, bottom=$arcScreenBottom, h=$rootHeightPx)",
            arcNode.positionOnScreen.y >= cancelNode.positionOnScreen.y && arcScreenBottom <= rootHeightPx + 4f,
        )
        assertTrue(
            "speech bubble must sit above the tilted capsules (${bubbleNode.boundsInWindow} vs ${cancelNode.boundsInWindow})",
            bubbleNode.boundsInWindow.bottom < cancelNode.boundsInWindow.top,
        )
    }

    @Test fun quickVoiceCapturedSkipsPreRecordConfirmationAndSendsDirectly() {
        val captured = QuickVoiceNoteCaptured(
            buffer = syntheticPcmBuffer(),
            initialTranscript = "晚上一起散步吧",
            originalTranscript = "晚上一起散步吧",
            elapsedSeconds = 2,
            usesAsr = true,
        )
        val sent = mutableListOf<UIMessagePart.Audio>()
        val drafted = mutableListOf<UIMessagePart.Audio>()
        var dismissed = false
        var savedTranscript = ""
        var savedDuration = 0L

        compose.setContent {
            MaterialTheme {
                OrbisVisualTheme(darkTheme = false) {
                    OrbisVoiceNoteRecorder(
                        asr = FakeAsrState(available = true),
                        onDismiss = { dismissed = true },
                        onDraft = { drafted += it },
                        initialCapture = captured,
                        allowEmptyTranscript = false,
                        onSendNow = { audio -> sent += audio; true },
                        saveVoiceNote = { wav, transcript, _, duration ->
                            assertTrue(wav.size > 44)
                            savedTranscript = transcript
                            savedDuration = duration
                            UIMessagePart.Audio(
                                url = "file:///synthetic/quick-voice.wav",
                                metadata = orbisVoiceNoteMetadata(transcript, durationMs = duration, noteId = "quick-test-1"),
                            )
                        },
                    )
                }
            }
        }

        // Pre-record confirmation button MUST be skipped.
        compose.onNodeWithText("开始录音").assertDoesNotExist()
        compose.onNodeWithTag("orbis-voice-note-transcript-field").assertIsDisplayed()
        compose.onNodeWithTag("orbis-voice-note-transcript-field").assertTextContains("晚上一起散步吧")
        compose.onNodeWithTag("orbis-voice-note-transcript-field").performTextReplacement("今晚一起散步吧")

        // Direct send saves and calls onSendNow without touching draft.
        compose.onNodeWithTag("orbis-voice-note-send-now").assertIsEnabled().performClick()
        compose.waitUntil(5000) { dismissed }
        compose.runOnIdle {
            assertEquals("今晚一起散步吧", savedTranscript)
            assertTrue(savedDuration >= 900L)
            assertEquals(1, sent.size)
            assertEquals(0, drafted.size)
        }
    }

    @Test fun allowEmptyTranscriptEnablesDirectSendForNativeAudioModelsOnly() {
        val allowEmpty = mutableStateOf(true)
        val captured = QuickVoiceNoteCaptured(
            buffer = syntheticPcmBuffer(),
            initialTranscript = "",
            originalTranscript = "",
            elapsedSeconds = 1,
            usesAsr = false,
        )
        compose.setContent {
            MaterialTheme {
                OrbisVisualTheme(darkTheme = false) {
                    OrbisVoiceNoteRecorder(
                        asr = FakeAsrState(available = false),
                        onDismiss = {},
                        onDraft = {},
                        initialCapture = captured,
                        allowEmptyTranscript = allowEmpty.value,
                        onSendNow = { true },
                        saveVoiceNote = { _, transcript, _, duration ->
                            UIMessagePart.Audio("file:///synthetic/empty.wav", orbisVoiceNoteMetadata(transcript, durationMs = duration, noteId = "empty-1"))
                        },
                    )
                }
            }
        }

        compose.onNodeWithTag("orbis-voice-note-send-now").assertIsEnabled()
        compose.onNodeWithTag("orbis-voice-note-add-draft").assertIsEnabled()

        compose.runOnIdle { allowEmpty.value = false }
        compose.onNodeWithTag("orbis-voice-note-send-now").assertIsNotEnabled()
        compose.onNodeWithTag("orbis-voice-note-add-draft").assertIsNotEnabled()
    }
}
