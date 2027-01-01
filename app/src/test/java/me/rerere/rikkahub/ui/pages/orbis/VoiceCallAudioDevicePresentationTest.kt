package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.asr.ASRAudioCaptureSource
import me.rerere.asr.ASRInputDeviceInfo
import me.rerere.asr.ASRInputDeviceKind
import me.rerere.rikkahub.service.VoiceCallAudioDevice
import me.rerere.rikkahub.service.VoiceCallAudioDeviceKind
import me.rerere.rikkahub.service.VoiceCallAudioDeviceRole
import me.rerere.rikkahub.service.VoiceCallAudioRouteSnapshot
import me.rerere.rikkahub.ui.pages.chat.VoicePhase
import me.rerere.rikkahub.ui.pages.chat.VoiceSessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCallAudioDevicePresentationTest {
    @Test
    fun outputDeviceLabelsShowProductNameForExternalAndStayCleanForBuiltIn() {
        val bt = VoiceCallAudioDevice(1, VoiceCallAudioDeviceKind.EXTERNAL, VoiceCallAudioDeviceRole.BLUETOOTH, "AirPods Pro")
        val wired = VoiceCallAudioDevice(2, VoiceCallAudioDeviceKind.EXTERNAL, VoiceCallAudioDeviceRole.WIRED, "")
        val usb = VoiceCallAudioDevice(3, VoiceCallAudioDeviceKind.EXTERNAL, VoiceCallAudioDeviceRole.USB, "DAC-1")
        val spk = VoiceCallAudioDevice(4, VoiceCallAudioDeviceKind.SPEAKER, VoiceCallAudioDeviceRole.SPEAKER, "2509FPN0BC")
        val ear = VoiceCallAudioDevice(5, VoiceCallAudioDeviceKind.OTHER, VoiceCallAudioDeviceRole.EARPIECE, "2509FPN0BC")

        assertEquals("蓝牙耳机（AirPods Pro）", formatCallOutputDeviceLabel(bt))
        assertEquals("有线耳机", formatCallOutputDeviceLabel(wired))
        assertEquals("USB 耳机（DAC-1）", formatCallOutputDeviceLabel(usb))
        assertEquals("扬声器", formatCallOutputDeviceLabel(spk))
        assertEquals("听筒", formatCallOutputDeviceLabel(ear))
    }

    @Test
    fun outputSummaryCoversSwitchingConfirmedPendingUnknownAndLegacy() {
        val bt = VoiceCallAudioDevice(1, VoiceCallAudioDeviceKind.EXTERNAL, VoiceCallAudioDeviceRole.BLUETOOTH, "XM5")
        val confirmedAuto = VoiceCallAudioRouteSnapshot(
            activeOutput = bt,
            availableOutputs = listOf(bt),
            manualSelection = false,
            confirmed = true,
            modernRouting = true,
        )
        assertEquals("正在切换…", formatCallOutputSummary(confirmedAuto, switching = true))
        assertEquals("蓝牙耳机（XM5）（自动）", formatCallOutputSummary(confirmedAuto))
        assertEquals("蓝牙耳机（XM5）（手动）", formatCallOutputSummary(confirmedAuto.copy(manualSelection = true)))
        assertEquals("蓝牙耳机（XM5）（待确认）", formatCallOutputSummary(confirmedAuto.copy(confirmed = false)))
        assertEquals("未知（等待确认）", formatCallOutputSummary(VoiceCallAudioRouteSnapshot(modernRouting = true)))

        val legacySpeaker = VoiceCallAudioRouteSnapshot(
            modernRouting = false,
            confirmed = true,
            legacySpeakerOn = true,
            manualSelection = true,
        )
        assertEquals("扬声器（手动）", formatCallOutputSummary(legacySpeaker))

        val legacyUnconfirmedBt = VoiceCallAudioRouteSnapshot(
            modernRouting = false,
            confirmed = false,
            legacyUnconfirmedBluetooth = true,
            legacyHeadsetConnected = false,
        )
        assertEquals("未知（蓝牙通话未就绪）", formatCallOutputSummary(legacyUnconfirmedBt))
    }

    @Test
    fun micSummaryIsStrictlyHonestAndNeverInfersFromOutputDevice() {
        // Active listening but AudioRecord.routedDevice returned null -> MUST show unknown!
        val activeUnreported = VoiceSessionState(
            phase = VoicePhase.Listening,
            microphoneEnabled = true,
            routedInputDevice = null,
        )
        val unknownText = formatCallInputMicSummary(activeUnreported)
        assertTrue(unknownText.contains("未知"))
        assertFalse(unknownText.contains("蓝牙"))
        assertFalse(unknownText.contains("手机"))

        // Active with real routed phone mic even if output might be Bluetooth A2DP
        val phoneMic = activeUnreported.copy(
            routedInputDevice = ASRInputDeviceInfo(1, ASRInputDeviceKind.BUILTIN_MIC, "PhoneModel"),
        )
        assertEquals("手机麦克风", formatCallInputMicSummary(phoneMic))

        // Active with real routed Bluetooth SCO mic
        val btMic = activeUnreported.copy(
            routedInputDevice = ASRInputDeviceInfo(8, ASRInputDeviceKind.BLUETOOTH_SCO, "AirPods"),
        )
        assertEquals("蓝牙麦克风（AirPods）", formatCallInputMicSummary(btMic))

        // Active with real wired / USB mic
        assertEquals(
            "有线耳机麦克风",
            formatCallInputMicSummary(activeUnreported.copy(routedInputDevice = ASRInputDeviceInfo(9, ASRInputDeviceKind.WIRED_HEADSET))),
        )
        assertEquals(
            "USB 麦克风（TypeC）",
            formatCallInputMicSummary(activeUnreported.copy(routedInputDevice = ASRInputDeviceInfo(10, ASRInputDeviceKind.USB_HEADSET, "TypeC"))),
        )

        // Muted / suspended / blocked / off
        assertEquals("已关麦", formatCallInputMicSummary(btMic.copy(microphoneEnabled = false)))
        assertEquals("已暂停", formatCallInputMicSummary(btMic.copy(audioFocusSuspended = true)))
        assertEquals("已暂停", formatCallInputMicSummary(btMic.copy(replyBlocked = true)))
        assertEquals("未录音", formatCallInputMicSummary(VoiceSessionState(phase = VoicePhase.Off, microphoneEnabled = true)))
    }

    @Test
    fun recoveryNoticesStripRawCodesShortenCopyAndAutoHideTransientRestores() {
        val resumed = formatVoiceRecoveryNoticeForUi("音频已恢复；没有重发旧录音、消息或被打断的朗读。[AUDIO_FOCUS_RESUMED]")!!
        assertEquals("通话音频已恢复", resumed.text)
        assertEquals(3_000L, resumed.autoHideMillis)
        assertFalse(resumed.text.contains("["))

        val resumedBlocked = formatVoiceRecoveryNoticeForUi("系统音频已归还；回复仍暂停，请先核对聊天。[AUDIO_FOCUS_RESUMED]")!!
        assertEquals("音频已恢复，请先回聊天核对回复", resumedBlocked.text)
        assertEquals(null, resumedBlocked.autoHideMillis)

        val paused = formatVoiceRecoveryNoticeForUi("音频已暂停；本句未发送的识别和被打断的朗读不会自动重放。[AUDIO_FOCUS_PAUSED]")!!
        assertEquals("通话音频已暂停", paused.text)
        assertEquals(null, paused.autoHideMillis)

        val reconnected = formatVoiceRecoveryNoticeForUi("识别连接已恢复；旧录音没有重发。[ASR_RECONNECTED]")!!
        assertEquals("语音识别已恢复", reconnected.text)
        assertEquals(3_000L, reconnected.autoHideMillis)

        val reconnecting = formatVoiceRecoveryNoticeForUi("识别连接暂断，正在恢复（本轮 2/3）；不会重发旧录音或消息。[ASR_IDLE_RECONNECT]")!!
        assertEquals("识别连接暂断，正在恢复（本轮 2/3）", reconnecting.text)
        assertEquals(null, reconnecting.autoHideMillis)

        val ttsError = formatVoiceRecoveryNoticeForUi("语音播报暂时失败，已保留文字。[TTS_SYNTHESIS_FAILED]")!!
        assertEquals("语音播报暂时失败，已保留文字。", ttsError.text)
        assertEquals(null, ttsError.autoHideMillis)

        assertEquals(
            "通话音频暂未恢复，收音与朗读已暂停。请点“恢复通话音频”重试。",
            formatCallAudioInterruptionForUi("通话音频暂未恢复，收音与朗读已暂停。请点“恢复通话音频”重试。[AUDIO_ROUTE_UNAVAILABLE]"),
        )
        assertEquals(null, formatVoiceRecoveryNoticeForUi("   "))
        assertEquals(null, formatCallAudioInterruptionForUi(null))
    }

    @Test
    fun videoCallNoticesBeautifyTransientSkipsAndRawErrorsWhileKeepingPersistentAlerts() {
        val skipped = formatVideoCallNoticeForUi("本次画面已跳过，下一周期继续；语音通话仍在进行。")!!
        assertEquals("这一帧先跳过了，语音照常继续", skipped.text)
        assertEquals(3_500L, skipped.autoHideMillis)

        val noReply = formatVideoCallNoticeForUi("本次画面未获得回复，已跳过；语音通话继续。")!!
        assertEquals("这一帧先跳过了，语音照常继续", noReply.text)
        assertEquals(3_500L, noReply.autoHideMillis)

        val busy = formatVideoCallNoticeForUi("上一张画面仍在处理，请稍后再看。")!!
        assertEquals("上一张画面还在看，稍等一下", busy.text)
        assertEquals(3_000L, busy.autoHideMillis)

        val throttled = formatVideoCallNoticeForUi("抽帧过于频繁，请至少间隔 3 秒。")!!
        assertEquals("看画面太快啦，稍等几秒再看", throttled.text)
        assertEquals(3_000L, throttled.autoHideMillis)

        val rawTech = formatVideoCallNoticeForUi("androidx.camera.core.ImageCaptureException: Camera is closed")!!
        assertEquals("这一帧没发出去，语音照常继续", rawTech.text)
        assertEquals(3_500L, rawTech.autoHideMillis)

        // Persistent permission / hardware / storage / queue notices stay visible (no autoHide)
        val perm = formatVideoCallNoticeForUi("未获得相机权限")!!
        assertEquals("还没有相机权限，语音照常继续", perm.text)
        assertEquals(null, perm.autoHideMillis)

        val limit = formatVideoCallNoticeForUi("本次通话临时画面已达 360 张，已停止新抽帧，原画面仍保留。")!!
        assertEquals("本通临时画面已达上限（360 张），已停止新增", limit.text)
        assertEquals(null, limit.autoHideMillis)

        val space = formatVideoCallNoticeForUi("手机可用空间不足，已暂停抽帧。")!!
        assertEquals("手机存储空间不足，已暂停发送画面", space.text)
        assertEquals(null, space.autoHideMillis)

        val queue = formatVideoCallNoticeForUi("聊天队列已暂停，通话原文仍保留；恢复队列后可重试。")!!
        assertEquals("消息队列已暂停，可回聊天恢复", queue.text)
        assertEquals(null, queue.autoHideMillis)

        assertEquals(null, formatVideoCallNoticeForUi("  "))
        assertEquals(null, formatVideoCallNoticeForUi(null))
    }

    @Test
    fun inputLevelMeterAndAudioSourceLabelsReflectLiveSignalAndOptions() {
        val muted = VoiceSessionState(phase = VoicePhase.Listening, microphoneEnabled = false, inputLevel = 0.8f)
        assertFalse(isCallInputMeterActive(muted))
        assertEquals("已关麦", formatCallInputSignalSummary(muted))

        val silent = VoiceSessionState(
            phase = VoicePhase.Listening,
            microphoneEnabled = true,
            inputLevel = 0.005f,
            recentInputLevels = listOf(0.0f, 0.01f, 0.005f),
        )
        assertTrue(isCallInputMeterActive(silent))
        assertEquals("未检测到声音", formatCallInputSignalSummary(silent))

        val weak = silent.copy(inputLevel = 0.08f, recentInputLevels = listOf(0.05f, 0.08f))
        assertEquals("音量偏弱", formatCallInputSignalSummary(weak))

        val active = silent.copy(inputLevel = 0.45f, recentInputLevels = listOf(0.12f, 0.45f))
        assertEquals("收音正常", formatCallInputSignalSummary(active))

        assertEquals("自动", formatCallAudioCaptureSourceShortLabel(ASRAudioCaptureSource.AUTO))
        assertEquals("MIC", formatCallAudioCaptureSourceShortLabel(ASRAudioCaptureSource.MIC))
        assertEquals("VOICE_RECOGNITION", formatCallAudioCaptureSourceShortLabel(ASRAudioCaptureSource.VOICE_RECOGNITION))
        assertTrue(formatCallAudioCaptureSourceLabel(ASRAudioCaptureSource.AUTO).contains("自动"))
        assertTrue(formatCallAudioCaptureSourceDescription(ASRAudioCaptureSource.AUTO).contains("VOICE_COMMUNICATION"))
    }
}
