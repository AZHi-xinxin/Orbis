package me.rerere.rikkahub.data.orbis.sentinel

import me.rerere.ai.ui.HostUserAddress

/** Fixed host prose is addressed before the authored reminder is inserted. */
internal fun proactiveDecisionPrompt(reminder: String, bodyDrive: Boolean,
    address: HostUserAddress = HostUserAddress()): String = if (bodyDrive) {
    address.template("""[Orbis 身体驱动的私人提醒]""".trimIndent()) + "\n<reminder_data>" + reminder + "</reminder_data>\n" + address.template("""结合本窗口已有上下文、记忆及与人类的约定，自行决定此刻是否继续行动。
仅输出 NO_ACTION（保持安静）或 CONTINUE（继续行动）。
CONTINUE 后回到原窗口的正常工具权限；自行决定做什么。""".trimIndent())
} else {
    address.template("""[Orbis 本机主动联系判断]
沿用你与人类现有的角色、约定、记忆和历史。当前有一项已由人类启用的提醒到期：""".trimIndent()) + "\n<reminder_data>" + reminder + "</reminder_data>\n" + address.template("""只判断此刻是否值得主动联系。
这轮禁止调用工具、修改任何记忆、创建任务、说出要发送的正文。
仅输出一个英文标记：值得联系输出 SHOULD_SPEAK；否则输出 NO_ACTION。不要解释，不要代码块。
如果决定联系，Orbis 会随后在原对话发起正常回复，届时才可按原权限使用工具。""".trimIndent())
}
