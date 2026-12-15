package me.rerere.ai.ui

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Host-owned lightweight bidirectional pat event (14582/14586).
 * Rendered in chat as a centered neutral system line (never a chat bubble).
 * AI patting human is completely silent (no notification, no unread count, no sort bump).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class OrbisPatMetadata(
    val patId: String,
    /** "ai" or "human" */
    val actor: String,
    /** "human" or "ai" (actor == target means patting self) */
    val target: String,
    /** Optional note authored at pat time (<= 30 chars, single-line). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val note: String? = null,
    /** Frozen patted suffix of the target at pat time (e.g. "的头"). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val suffix: String? = null,
    /** Matched fullscreen effect id (e.g. "sparkles", "bomb"), or null. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val effectId: String? = null,
    /** Human-readable effect label passed to AI in text form (e.g. "烟花"). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val effectLabel: String? = null,
    val createdAtMs: Long,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val silent: Boolean = true,
)

/**
 * Formats the centered system-style line shown in the human chat timeline (14586 §1):
 * - 阿止拍了拍你 / 阿止拍了拍自己 / 你拍了拍阿止 / 你拍了拍自己
 * - Suffix precedes note when both exist: e.g. 阿止拍了拍你的头「别装睡」
 */
fun formatPatDisplayText(
    pat: OrbisPatMetadata,
    assistantName: String,
): String {
    val aiLabel = assistantName.trim().ifBlank { "AI" }
    val actorLabel = if (pat.actor == "human") "你" else aiLabel
    val targetLabel = when {
        pat.actor == pat.target -> "自己"
        pat.target == "human" -> "你"
        else -> aiLabel
    }
    return buildString {
        append(actorLabel)
        append("拍了拍")
        append(targetLabel)
        val suffix = pat.suffix?.trim().orEmpty()
        if (suffix.isNotEmpty()) {
            if (!suffix.startsWith("的") && !suffix.startsWith("，") && !suffix.startsWith(",")) {
                append(' ')
            }
            append(suffix)
        }
        val note = pat.note?.trim().orEmpty()
        if (note.isNotEmpty()) {
            append('「')
            append(note)
            append('」')
        }
    }
}

/**
 * Formats the pat entry injected into model conversation history (14586 §5 & §6):
 * - Human pat: [拍一拍 · 21:53] 昕昕拍了拍你「……」（带特效：烟花）（human_authored: true）
 * - AI pat:    [拍一拍 · 22:10] 你拍了拍她「……」
 */
fun formatPatModelContextLine(
    pat: OrbisPatMetadata,
    humanLabel: String,
    zone: ZoneId = ZoneId.systemDefault(),
): String {
    val timeText = DateTimeFormatter.ofPattern("HH:mm").withZone(zone).format(Instant.ofEpochMilli(pat.createdAtMs))
    val humanName = humanLabel.trim().ifBlank { "她" }
    val suffix = pat.suffix?.trim().orEmpty()
    val suffixPart = if (suffix.isEmpty()) "" else if (suffix.startsWith("的") || suffix.startsWith("，") || suffix.startsWith(",")) suffix else " $suffix"
    val note = pat.note?.trim().orEmpty()
    val notePart = if (note.isEmpty()) "" else "「$note」"
    val effectPart = if (pat.actor == "human" && !pat.effectLabel.isNullOrBlank()) "（带特效：${pat.effectLabel}）" else ""
    return if (pat.actor == "human") {
        val targetForAi = if (pat.target == "human") "自己" else "你"
        "[拍一拍 · $timeText] ${humanName}拍了拍${targetForAi}${suffixPart}${notePart}${effectPart}（human_authored: true）"
    } else {
        val targetForAi = if (pat.target == "ai") "自己" else humanName
        "[宿主拍一拍记录 · $timeText] 你拍了拍${targetForAi}${suffixPart}${notePart}（仅宿主记录，非回复正文）"
    }
}

private val LEAKED_PAT_CONTEXT_LINE_REGEX =
    Regex("""(?m)^[ \t]*\[(?:宿主拍一拍记录|拍一拍)\s*·\s*\d{2}:\d{2}\][^\n]*(?:\r?\n|$)""")

/**
 * Strips standalone host pat-record lines that a model previously mimicked into its own
 * assistant prose, preventing exponential self-echo loops on already-polluted histories.
 * Only strips standalone lines starting at line start; inline discussion of pat syntax is untouched.
 */
fun stripLeakedPatContextLines(text: String): String {
    if (!text.contains("拍一拍")) return text
    val stripped = LEAKED_PAT_CONTEXT_LINE_REGEX.replace(text, "")
    if (stripped == text) return text
    return stripped
        .replace(Regex("""\n{3,}"""), "\n\n")
        .trim()
}
