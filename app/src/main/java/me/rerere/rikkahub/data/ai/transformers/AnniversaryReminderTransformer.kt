package me.rerere.rikkahub.data.ai.transformers

import com.lover.connect.DueAnniversaryReminder
import com.lover.connect.readDueAnniversaryReminders
import com.lover.connect.sanitizeAnniversaryDisplayName
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.boundary.BoundaryHost
import me.rerere.rikkahub.data.sync.importer.deepSeekTimeUnknown
import java.time.LocalDate
import java.time.ZoneId
import kotlin.time.toJavaInstant

/**
 * Assistant-level permission gate for local anniversary reminder injection (#43):
 * aligns with [me.rerere.rikkahub.data.ai.tools.local.selectedCompanionToolNames] and [BoundaryHost]
 * so an assistant with companion device tools or `companion_get_anniversary` disabled never sees
 * another assistant's local anniversaries.
 */
internal fun assistantPermitsAnniversaryReminders(
    assistant: Assistant,
    boundaryPermitsAnniversaryTool: Boolean,
): Boolean = LocalToolOption.CompanionDevice in assistant.localTools &&
    "companion" !in assistant.stoppedToolGroups &&
    boundaryPermitsAnniversaryTool

/**
 * Injects opted-in local anniversary countdown reminders once on the first human turn of [today].
 * Anchoring to today's first human message keeps the prompt prefix stable across subsequent turns
 * of the same day (zero KV-cache thrashing and zero extra API calls).
 */
object AnniversaryReminderTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        if (!BuildConfig.ORBIS_ENABLED) return messages
        val permitsTool = runCatching {
            BoundaryHost.get(ctx.context).permits(ctx.assistant.id.toString(), "tool", "companion_get_anniversary")
        }.getOrDefault(false)
        if (!assistantPermitsAnniversaryReminders(ctx.assistant, permitsTool)) return messages
        val today = LocalDate.now()
        val due = runCatching { readDueAnniversaryReminders(ctx.context, today) }.getOrDefault(emptyList())
        if (due.isEmpty()) return messages
        return applyAnniversaryReminder(messages, due, today)
    }
}

internal fun formatAnniversaryReminderBlock(
    reminders: List<DueAnniversaryReminder>,
    today: LocalDate,
): String {
    val lines = reminders.map { r ->
        val countdown = if (r.daysRemaining == 0) "就是今天" else "还有 ${r.daysRemaining} 天"
        val milestone = r.yearsMilestone?.let { "（满 ${it} 周年）" }.orEmpty()
        "- ${sanitizeAnniversaryDisplayName(r.name)}${milestone}（${r.occurrence}）：$countdown"
    }
    return buildString {
        appendLine("<anniversary_reminder>")
        appendLine("[本地纪念日倒计时提醒 · 仅作参考，请自然陪伴或悄悄准备，勿机械复述标签]")
        appendLine("今天（$today）：")
        lines.forEach { appendLine(it) }
        append("</anniversary_reminder>")
    }
}

internal fun applyAnniversaryReminder(
    messages: List<UIMessage>,
    reminders: List<DueAnniversaryReminder>,
    today: LocalDate,
    zoneId: ZoneId = ZoneId.systemDefault(),
): List<UIMessage> {
    if (reminders.isEmpty() || messages.isEmpty()) return messages
    val tz = TimeZone.of(zoneId.id)
    val firstTodayUserIndex = messages.indexOfFirst { msg ->
        msg.role == MessageRole.USER &&
            !msg.isSynthetic &&
            msg.orbisEvent == null &&
            msg.orbisVoiceCallKind in setOf(null, "turn") &&
            msg.getTools().isEmpty() &&
            !msg.deepSeekTimeUnknown() &&
            msg.createdAt.toInstant(tz).toJavaInstant().atZone(zoneId).toLocalDate() == today
    }
    if (firstTodayUserIndex < 0) return messages
    val safeIndex = findSafeInsertIndex(messages, firstTodayUserIndex)
    val reminderMessage = UIMessage.user(formatAnniversaryReminderBlock(reminders, today)).copy(isSynthetic = true)
    return messages.take(safeIndex) + reminderMessage + messages.drop(safeIndex)
}
