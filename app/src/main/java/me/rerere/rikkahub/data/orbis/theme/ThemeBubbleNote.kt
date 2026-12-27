package me.rerere.rikkahub.data.orbis.theme

import kotlinx.serialization.Serializable
import java.util.UUID

internal const val THEME_BUBBLE_NOTE_MAX_ENTRIES = 256
internal const val THEME_BUBBLE_NOTE_MAX_TEXT_CODEPOINTS = 320
internal const val THEME_BUBBLE_NOTE_MAX_SIGNATURE_CODEPOINTS = 40
internal const val THEME_BUBBLE_NOTE_MAX_CAPTION_CODEPOINTS = 80

internal val themeBubbleNoteTypes = setOf("image", "native")
internal val themeBubbleNotePapers = setOf("torn", "kraft", "letter", "sticky", "plain")
internal val themeBubbleNoteAligns = setOf("start", "center", "end")
private val themeBubbleNoteImageAssetRegex = Regex("[a-f0-9]{64}\\.(png|jpg|webp)")

@Serializable
internal data class ThemeBubbleNote(
    val type: String,
    val asset: String? = null,
    val text: String? = null,
    val fontAsset: String? = null,
    val paper: String = "torn",
    val bg: String? = null,
    val ink: String? = null,
    val rotation: Float = -2.0f,
    val align: String = "start",
    val widthDp: Int = 216,
    val fontSizeSp: Float = 16f,
    val signature: String? = null,
    val caption: String? = null,
    val createdAtMs: Long = 0L,
) {
    fun validate() {
        require(type in themeBubbleNoteTypes) { "theme_note_invalid" }
        require(paper in themeBubbleNotePapers) { "theme_note_invalid" }
        require(align in themeBubbleNoteAligns) { "theme_note_invalid" }
        require(rotation.isFinite() && rotation in -12f..12f) { "theme_note_invalid" }
        require(widthDp in 96..280) { "theme_note_invalid" }
        require(fontSizeSp.isFinite() && fontSizeSp in 12f..28f) { "theme_note_invalid" }
        require(createdAtMs >= 0L) { "theme_note_invalid" }
        bg?.let(::themeArgb)
        ink?.let(::themeArgb)
        signature?.let { sig ->
            require(
                sig.codePointCount(0, sig.length) <= THEME_BUBBLE_NOTE_MAX_SIGNATURE_CODEPOINTS &&
                    sig.none { it == '\u0000' || it.isISOControl() },
            ) { "theme_note_invalid" }
        }
        caption?.let { cap ->
            require(
                cap.codePointCount(0, cap.length) <= THEME_BUBBLE_NOTE_MAX_CAPTION_CODEPOINTS &&
                    cap.none { it == '\u0000' || it.isISOControl() },
            ) { "theme_note_invalid" }
        }
        when (type) {
            "image" -> {
                require(asset != null && asset.matches(themeBubbleNoteImageAssetRegex)) { "theme_note_invalid" }
                require(text == null && fontAsset == null && signature == null) { "theme_note_invalid" }
            }
            "native" -> {
                require(asset == null && caption == null) { "theme_note_invalid" }
                val body = text ?: error("theme_note_invalid")
                require(
                    body.isNotBlank() &&
                        body.codePointCount(0, body.length) <= THEME_BUBBLE_NOTE_MAX_TEXT_CODEPOINTS &&
                        body.none { it == '\u0000' || (it.isISOControl() && it !in "\n\r\t") },
                ) { "theme_note_invalid" }
                fontAsset?.let { require(it.matches(themeFontAssetRegex)) { "theme_font_invalid" } }
            }
        }
    }
}

internal fun isCanonicalBubbleNoteMessageId(value: String): Boolean =
    runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

internal fun Map<String, ThemeBubbleNote>.pruneToBubbleNoteLimit(
    limit: Int = THEME_BUBBLE_NOTE_MAX_ENTRIES,
): Map<String, ThemeBubbleNote> {
    if (size <= limit) return this
    val keep = entries
        .sortedWith(compareBy<Map.Entry<String, ThemeBubbleNote>> { it.value.createdAtMs }.thenBy { it.key })
        .takeLast(limit)
    return LinkedHashMap<String, ThemeBubbleNote>(keep.size).apply {
        keep.forEach { (k, v) -> put(k, v) }
    }
}

internal suspend fun pruneOrphanedBubbleNotes(
    context: android.content.Context,
    assistantId: String,
    candidateMessageIds: Collection<String>?,
    isStillReferenced: suspend (String) -> Boolean,
): Int {
    if ((candidateMessageIds != null && candidateMessageIds.isEmpty()) ||
        !assistantId.matches(Regex("[A-Za-z0-9_-]{1,80}"))
    ) return 0
    val ownerDir = java.io.File(java.io.File(context.filesDir, "orbis-themes"), assistantId)
    if (!java.io.File(ownerDir, "themes.json").isFile) return 0
    val store = ThemeRepository(ownerDir)
    val existingNoteIds = runCatching { store.snapshot().messageNotes.keys }.getOrNull().orEmpty()
    if (existingNoteIds.isEmpty()) return 0
    val matching = if (candidateMessageIds == null) existingNoteIds.toList()
    else candidateMessageIds.filter { it in existingNoteIds }.distinct()
    if (matching.isEmpty()) return 0
    val orphaned = mutableListOf<String>()
    for (msgId in matching) {
        val stillUsed = runCatching { isStillReferenced(msgId) }.getOrDefault(true)
        if (!stillUsed) orphaned += msgId
    }
    if (orphaned.isEmpty()) return 0
    return runCatching { store.removeMessageNotes(orphaned) }.getOrDefault(0)
}
