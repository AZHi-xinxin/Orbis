package me.rerere.rikkahub.data.orbis.wake

import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRecord
import me.rerere.ai.ui.HostUserAddress

internal fun voiceWakePrompt(record: OrbisVoiceCallRecord, address: HostUserAddress = HostUserAddress()): String {
    require(record.wakePhrase != null && record.wakeEventId != null)
    val turn = record.wakeTurns.lastOrNull()
    val transcript = turn?.let { t -> record.transcript.first { it.id == t.transcriptId }.content }
        ?: record.transcript.last { it.role == "USER" }.content
    val phrase = turn?.phrase ?: record.wakePhrase
    return "【${if (turn?.locked ?: record.wakeLocked) "当前为锁屏状态下的" else "当前为"}${address.human}语音唤醒】" +
        address.template("请在这个窗口正常回应人类，并调用 text_to_speech，将要朗读的回复放入 text 参数。") +
        "本次收音已结束。本段交流由系统保存。" +
        "本机检测到的唤醒词：$phrase\n" + address.template("以下仅为本次人类语音的转写：\n") + transcript
}

/** Host provenance, not matching text, decides whether the human ended a wake exchange. */
internal fun isManualWakeBoundary(message: me.rerere.ai.ui.UIMessage): Boolean =
    message.role == me.rerere.ai.core.MessageRole.USER && !message.isSynthetic &&
        message.orbisEvent == null && message.orbisVoiceCallId == null && message.orbisVoiceCallKind == null
