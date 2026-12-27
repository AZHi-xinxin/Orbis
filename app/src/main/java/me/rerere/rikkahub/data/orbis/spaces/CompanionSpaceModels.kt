package me.rerere.rikkahub.data.orbis.spaces

import kotlinx.serialization.Serializable

enum class CompanionSpaceSection(val title: String) { SECRET("秘密基地"), SOCIAL("共同空间"), PHOTOS("照片墙") }

@Serializable
data class SpaceStory(
    val id: String, val title: String, val prompt: String, val body: String = "",
    val paper: String = "letter", val revision: Int = 1, val createdAt: Long, val updatedAt: Long,
    val pinned: Boolean = false,
)

/** Keep native cards and AI pagination in the same order. */
internal val spaceStoryOrder = compareByDescending<SpaceStory> { it.pinned }
    .thenByDescending { it.updatedAt }.thenBy { it.id }

@Serializable
data class SpaceComment(
    val id: String, val actor: String, val text: String, val replyTo: String? = null, val createdAt: Long,
)

@Serializable
data class SpacePost(
    val id: String, val actor: String, val text: String, val imageIds: List<String> = emptyList(),
    val likes: Set<String> = emptySet(), val comments: List<SpaceComment> = emptyList(), val createdAt: Long,
)

@Serializable
data class SpaceMedia(
    val id: String,
    val filename: String,
    val mime: String,
    val bytes: Int,
    val sha256: String,
    val durationMs: Long? = null,
) {
    val isVideo: Boolean get() = mime.startsWith("video/")
}

@Serializable
data class SpaceAlbum(
    val id: String,
    val name: String,
    val description: String = "",
    val coverMediaId: String? = null,
    val wallStyle: String? = null,
    val tone: String = "linen",
    val pinned: Boolean = false,
    val createdAt: Long,
    val updatedAt: Long,
)

internal val spaceAlbumOrder = compareByDescending<SpaceAlbum> { it.pinned }
    .thenByDescending { it.updatedAt }.thenBy { it.id }

@Serializable
data class SpacePhoto(
    val id: String, val mediaId: String, val note: String = "", val revision: Int = 1,
    val createdAt: Long, val sourceCallId: String? = null, val sourceFrameId: String? = null,
    val sourceImageCode: String? = null,
    val albumId: String? = null,
    val sourceStickerId: String? = null,
    val videoMediaId: String? = null,
    val videoDurationMs: Long? = null,
    val sourceVideoCode: String? = null,
) {
    val isVideo: Boolean get() = videoMediaId != null
}

/** Retention receipts outlive deleting a photo: deleting must not reset the per-call allowance. */
@Serializable
data class SpaceVideoReceipt(val callId: String, val frameId: String, val photoId: String)

@Serializable
data class CompanionSpaceSnapshot(
    val version: Int = 1, val revision: Long = 0,
    val stories: List<SpaceStory> = emptyList(), val posts: List<SpacePost> = emptyList(),
    val photos: List<SpacePhoto> = emptyList(), val media: List<SpaceMedia> = emptyList(),
    val coverMediaId: String? = null, val wallStyle: String = "polaroid",
    val videoReceipts: List<SpaceVideoReceipt> = emptyList(),
    val albums: List<SpaceAlbum> = emptyList(),
    val allowAiVideoSave: Boolean = false,
)

internal object CompanionSpaceLimits {
    const val INDEX_BYTES = 12 * 1024 * 1024
    const val MEDIA_BYTES = 12 * 1024 * 1024
    const val VIDEO_BYTES = 32 * 1024 * 1024
    const val VIDEO_MAX_DURATION_MS = 90_000L
    const val VIDEO_MAX_COUNT = 120
    const val TOTAL_MEDIA_BYTES = 1024L * 1024 * 1024
    const val STORY_CHARS = 150_000
    const val POST_CHARS = 20_000
    const val ITEMS = 1_000
    const val ALBUMS = 100
    val imageMimes = setOf("image/jpeg", "image/png", "image/webp")
    val videoMimes = setOf("video/mp4", "video/webm", "video/quicktime")
    val papers = setOf("letter", "kraft", "floral", "journal", "midnight")
    val walls = setOf("polaroid", "album", "hanging", "collage")
    val albumTones = setOf("linen", "sage", "rose", "slate", "sand", "charcoal")
    fun id(value: String) = value.matches(Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"))
    fun text(value: String, maximum: Int) {
        require(value.codePointCount(0, value.length) <= maximum && '\u0000' !in value) { "space_text_too_long" }
    }
}
