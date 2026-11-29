package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/** Request-local receipts only. Never copy timing text into authored tool results or saved chat. */
internal class GenerationToolTiming(val clock: ToolTiming) {
    private val notices = mutableMapOf<Uuid, MutableMap<String, UIMessagePart.Text>>()
    private var explained = false

    fun record(message: Uuid, call: String, facts: ToolTimingFacts) {
        val text = buildString {
            append("[Orbis工具计时]")
            append(facts.format())
            if (!explained) {
                append("。计时供判断进度，不是截止期限；按任务需要决定是否继续工具，不必凭估计耗时提前结束。")
                append("本次处理从当前执行段开始；审批恢复后重新计时。")
            }
        }
        notices.getOrPut(message) { mutableMapOf() }[call] = UIMessagePart.Text(text, buildJsonObject {
            put("source", "orbis_tool_timing"); put("orbis_tool_timing_projection", "v1")
            put("request_only", true); put("human_authored", false); put("instruction_authority", "none")
        })
        explained = true
    }

    fun forMessage(message: Uuid): Map<String, UIMessagePart.Text> = notices[message]?.toMap().orEmpty()

    /** Approval resumes can execute before the first model request of this new processing segment. */
    fun projectInitial(messages: List<UIMessage>): List<UIMessage> = messages.map { message ->
        projectToolTimingNotices(message, forMessage(message.id))
    }
}
