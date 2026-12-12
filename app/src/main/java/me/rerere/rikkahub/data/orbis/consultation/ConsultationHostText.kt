package me.rerere.rikkahub.data.orbis.consultation

import me.rerere.ai.ui.HostUserAddress

/** Local-owner labels only. Relay rules, peer bodies, manuals and notices are appended untouched. */
internal fun consultationDispatchHeader(normal: Boolean, address: HostUserAddress = HostUserAddress()): String =
    address.template(if (normal) "[Orbis 咨询室本地调度]"
        else "[Orbis 咨询室调度]")

internal fun consultationPeerBody(body: String, includeDataLabel: Boolean,
    address: HostUserAddress = HostUserAddress()): String =
    address.template(if (includeDataLabel) "[咨询室另一位AI的已提交正文]\n"
        else "[咨询室另一位AI的已提交正文]\n") + body

internal fun legacyConsultationPhasePrompt(phase: String, address: HostUserAddress = HostUserAddress()): String =
    if (phase == "ACTIVE") "现在轮到你发言。" else
        address.template("对方已结束咨询。请整理己方去敏感记录，最终正文作为给己方人类和主窗的咨询记录。不要重新联系对方。")
