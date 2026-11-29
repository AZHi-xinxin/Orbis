package me.rerere.rikkahub.ui.components.message

import kotlinx.datetime.LocalDateTime
import me.rerere.rikkahub.data.orbis.music.friendlyMusicError

/** Stable, short human-library name; never includes a transcript or tool input. */
internal fun voiceNoteFavoriteTitle(createdAt: LocalDateTime): String =
    "语音条 ${createdAt.date} ${createdAt.hour.toString().padStart(2, '0')}:${createdAt.minute.toString().padStart(2, '0')}"

/** Only known music codes reach the mapper; arbitrary file-system exception text stays private. */
internal fun voiceNoteFavoriteError(error: Exception): String = when (error.message) {
    "voice_favorite_source_invalid", "voice_favorite_source_missing", "voice_favorite_size_invalid",
    "voice_favorite_format_unsupported", "voice_favorite_audio_invalid", "voice_favorite_saved_missing",
    "voice_favorite_source_changed", "voice_favorite_identity_conflict", "voice_favorite_existing_conflict",
    "voice_favorite_save_failed", "music_library_too_large", "music_library_unreadable",
    "music_revision_conflict" -> friendlyMusicError(error)
    else -> "未能保存本机语音副本，请确认原语音文件仍在并稍后重试。"
}
