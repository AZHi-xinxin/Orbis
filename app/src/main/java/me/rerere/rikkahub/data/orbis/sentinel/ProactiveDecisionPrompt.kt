package me.rerere.rikkahub.data.orbis.sentinel

import me.rerere.ai.ui.HostUserAddress

/** Fixed host prose is addressed before the authored reminder is inserted. */
internal fun proactiveDecisionPrompt(
    reminder: String,
    bodyDrive: Boolean,
    address: HostUserAddress = HostUserAddress(),
): String = if (bodyDrive) {
    address.template("""[Orbis 身体驱动的私人提醒]""".trimIndent()) + "\n<reminder_data>" + reminder + "</reminder_data>\n" + address.template("""结合本窗口已有上下文、记忆及与人类的约定，自行决定此刻是否继续行动。
仅输出以下三个英文标记之一（不要解释，不要代码块）：
- CONTINUE：正常行动（回到原窗口正常工具权限，自行决定说话或做事）
- PAT：只拍一拍（静默在对话框拍她或拍自己，不推送、不打扰，她回来才看得到；不生成聊天消息）
- NO_ACTION：保持安静""".trimIndent())
} else {
    address.template("""[Orbis 本机主动联系判断]
沿用你与人类现有的角色、约定、记忆和历史。当前有一项已由人类启用的提醒到期：""".trimIndent()) + "\n<reminder_data>" + reminder + "</reminder_data>\n" + address.template("""只判断此刻是否值得主动联系。
这轮禁止调用工具、修改任何记忆、创建任务、说出要发送的正文。
仅输出一个英文标记：值得联系输出 SHOULD_SPEAK；否则输出 NO_ACTION。不要解释，不要代码块。
如果决定联系，Orbis 会随后在原对话发起正常回复，届时才可按原权限使用工具。""".trimIndent())
}

/**
 * Rich hidden-judgment prompt with objective host facts & 2-way or 3-way choices
 * (14581 §1, 14586 §3, 14588 §2).
 */
internal fun wakeupHiddenJudgmentPrompt(
    reminder: String,
    facts: HiddenJudgmentFacts,
    address: HostUserAddress = HostUserAddress(),
): String {
    val header = when (facts.sourceKind) {
        "body_drive" -> "[Orbis 身体驱动的私人提醒]"
        "screen_unlock" -> "[Orbis 刚解锁唤醒 · 隐藏判断]"
        "screen_observation" -> "[Orbis 屏幕观察 · 隐藏判断]"
        "human_pat" -> "[Orbis 她拍了拍你 · 隐藏判断]"
        else -> "[Orbis 约定唤醒 · 隐藏判断]"
    }
    val optionsBlock = buildString {
        appendLine("本轮禁止调用工具或输出聊天正文，仅输出以下允许的英文标记之一（不要解释，不要代码块）：")
        if (HiddenWakeupChoice.CONTINUE in facts.allowedChoices) {
            appendLine("- CONTINUE：正常行动（回到原窗口按原有权限说话或使用工具）")
        }
        if (HiddenWakeupChoice.PAT in facts.allowedChoices) {
            appendLine("- PAT：只拍一拍（静默拍她或拍自己，不会推送、不会打扰她，她回到对话框才看得到；不发聊天消息）")
        }
        if (HiddenWakeupChoice.NO_ACTION in facts.allowedChoices) {
            appendLine("- NO_ACTION：保持安静（不发消息、不拍一拍，仅写入你的私人经历）")
        }
    }.trimEnd()
    return address.template(header) + "\n" +
        formatHiddenJudgmentFactsBlock(facts) + "\n" +
        "<reminder_data>" + reminder + "</reminder_data>\n" +
        address.template(
            "结合以上客观事实、本窗口已有上下文、记忆及与人类的约定，自主决定此刻的回应方式。\n$optionsBlock",
        )
}

internal fun lightweightPatStagePrompt(
    reminder: String,
    facts: HiddenJudgmentFacts,
    address: HostUserAddress = HostUserAddress(),
): String = address.template(
    """【静默拍一拍阶段】
你刚才在隐藏判断中选择了 PAT（只拍一拍）。
请直接调用 orbis_pat(action="pat", target="human" 或 "self", note=可选 30 字内附言) 完成这次静默拍一拍。
不要生成普通聊天正文；拍一拍完全静默、不推送，她回到对话框时才会看到。
若不想带附言可省略 note；附言须是你此刻真想说的，不要退化成固定打卡。""".trimIndent(),
) + "\n" + formatHiddenJudgmentFactsBlock(facts) + "\n<reminder_data>$reminder</reminder_data>"
