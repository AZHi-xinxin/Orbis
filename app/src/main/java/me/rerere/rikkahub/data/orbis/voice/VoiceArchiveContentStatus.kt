package me.rerere.rikkahub.data.orbis.voice

const val VOICE_ARCHIVE_EMPTY_MESSAGE = "无可整理内容 · 无需总结"

/** Covers old ended/cancelled calls too. A missing or unreadable source is not proof of
 * silence. Later captured speech reopens only the summary state, preserving the record. */
internal fun OrbisVoiceCallRecord.withArchiveContentStatus(): OrbisVoiceCallRecord {
    if (archiveStatus == OrbisVoiceArchiveStatus.READY || !summary.isNullOrBlank()) return this
    val source = voiceCallTranscriptView(this)
    val empty = status in setOf(OrbisVoiceCallStatus.ENDED, OrbisVoiceCallStatus.INTERRUPTED) &&
        !source.sourceUnavailable && source.entries.none {
            it.role.uppercase() in setOf("USER", "ASSISTANT") && it.content.isNotBlank()
        }
    return when {
        empty -> copy(archiveStatus = OrbisVoiceArchiveStatus.NOT_NEEDED,
            archiveError = null, archiveFailureCode = null)
        archiveStatus == OrbisVoiceArchiveStatus.NOT_NEEDED -> copy(archiveStatus = OrbisVoiceArchiveStatus.PENDING)
        else -> this
    }
}
