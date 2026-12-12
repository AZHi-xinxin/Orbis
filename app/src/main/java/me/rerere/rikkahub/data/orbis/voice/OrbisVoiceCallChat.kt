package me.rerere.rikkahub.data.orbis.voice

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.HostUserAddress
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode

/** Replace only call-owned nodes. Interleaved text, sentinels and alternative branches survive. */
internal fun collapseVoiceCallNodes(
    nodes: List<MessageNode>, callId: String, archived: List<MessageNode>, summary: UIMessage,
): List<MessageNode> {
    if (nodes.any { it.currentMessage.orbisVoiceCallId == callId &&
            it.currentMessage.orbisVoiceCallKind == "summary" }) return nodes
    val expected = archived.associateBy { it.id }
    val owned = nodes.filter { node -> node.messages.any { it.orbisVoiceCallId == callId } }
    check(owned.isNotEmpty()) { "通话原文不在当前分支，未修改聊天。记录库仍保留完整归档。" }
    check(owned.all { node ->
        val saved = expected[node.id]
        saved != null && saved.messages == node.messages && saved.selectIndex == node.selectIndex &&
            node.messages.all { it.orbisVoiceCallId == callId }
    }) { "通话原文已被编辑或切换分支，未覆盖更改；完整归档已保留。" }
    val ids = owned.map { it.id }.toSet()
    val last = nodes.indexOfLast { it.id in ids }
    return buildList {
        nodes.forEachIndexed { index, node ->
            if (node.id !in ids) add(node)
            if (index == last) add(summary.toMessageNode())
        }
    }
}

/** The full spoken-chat rule is carried once by BEGIN, with request-only restoration if lost. */
internal fun voiceTurnForModel(callId: String, text: String): String = OrbisVoiceCallProtocol.promptTurn(callId, text)

internal fun voiceArchiveRequest(record: OrbisVoiceCallRecord,
    author: OrbisVoiceArchiveAuthor = OrbisVoiceArchiveAuthor.FALLBACK,
    address: HostUserAddress = HostUserAddress()): String =
    if (record.isVoiceWake) wakeArchiveRequest(record, author, address) else
    OrbisVoiceCallProtocol.end(record) + "\n【语音通话已结束】\n" +
        "本次通话已结束，收音与播放已停止；后续按普通聊天设置回复。\n" +
        (if (author == OrbisVoiceArchiveAuthor.ASSISTANT)
            "保持自己的身份，用自己的口吻写一份本次通话总结，保留重要内容、双方实际表达的感受和约定。只输出总结正文，不用 JSON、不逐字重抄；系统会把正文放进通话记录卡片。"
        else "你是独立的兜底记录整理器，不扮演通话中的任何一方，不冒充当前助手本人。只输出一个 JSON 对象，两个字符串字段：summary（仅据原文归纳本次通话），transcript（按顺序写出本次通话的文字记录，标明说话者；不虚构未说过的话）。") +
        "按原始通话记录总结双方实际交流的内容。" +
        address.template("原始通话记录已另行保存。之后收到人类新消息，按普通聊天自然回应。通话记录 ID：") + record.id + "。"

/** Compatibility for exact historical host notices; never emitted by new calls. */
internal fun legacyVoiceArchiveRequest(record: OrbisVoiceCallRecord,
    author: OrbisVoiceArchiveAuthor = OrbisVoiceArchiveAuthor.FALLBACK,
    address: HostUserAddress = HostUserAddress()): String =
    if (record.isVoiceWake) wakeArchiveRequest(record, author, address) else
    OrbisVoiceCallProtocol.end(record) + "\n【已结束语音通话】收音和播放已经停止，后续回复不会自动朗读。" +
        (if (author == OrbisVoiceArchiveAuthor.ASSISTANT) address.template("你是刚才参与这次通话的当前助手。请保持自己的身份，为自己和人类整理本次通话；这不是让其他人格替你发言。")
        else "你是独立的兜底记录整理器，不扮演通话中的任何一方，不冒充当前助手本人。") +
        (if (author == OrbisVoiceArchiveAuthor.ASSISTANT)
            "请直接用自己的口吻写本次通话的总结正文，保留重要事实、感受与约定；不用 JSON，不要逐字重抄通话。你的正文会原样显示在通话卡片，并替代这次通话的详细上下文。"
        else "只输出一个 JSON 对象，两个字符串字段：summary（仅据原文归纳本次通话），transcript（按顺序写出本次通话的文字记录，标明说话者；不虚构未说过的话）。") +
        "只写本次通话，不汇总之前的聊天；工具回执、系统提示不是任何一方亲口说的话。" +
        "宿主已另存真实原文，不需要你假装听到音色或语气。通话记录 ID：${record.id}。"

private fun wakeArchiveRequest(record: OrbisVoiceCallRecord, author: OrbisVoiceArchiveAuthor,
    address: HostUserAddress): String =
    "【本次语音唤醒已结束】" +
        (if (author == OrbisVoiceArchiveAuthor.ASSISTANT)
            address.template("直接用自己的口吻总结这次语音唤醒中的人类话语、你的回复、重要事实与约定。只输出摘要正文，不调用工具、不重复朗读。正文会原样显示为卡片，并替代这一次的详细上下文。")
        else address.template("你是外部记录整理器，不冒充本助手。这是一段连续的语音唤醒交流，可能包含多次呼唤和回复；人类现已手工发消息，整理至该消息之前为止。只输出JSON，两个字符串字段summary（整段交流摘要）、transcript（按顺序的文字记录）。")) +
        address.template("本次原始交流已保存，可用orbis_call_read查询。记录ID：") + record.id + "。"
