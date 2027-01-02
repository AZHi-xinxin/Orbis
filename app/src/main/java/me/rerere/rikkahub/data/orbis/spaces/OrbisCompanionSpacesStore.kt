package me.rerere.rikkahub.data.orbis.spaces

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** One assistant owns one isolated shelf. No model-supplied path or owner is accepted. */
class OrbisCompanionSpacesStore internal constructor(
    root: File,
    private val beforeCommit: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val syncDir: (File) -> Unit = ::syncSpaceDirectory,
) {
    // Android may expose the trusted app/cache root through /data/data or /data/user/0.
    // Resolve only that host-owned base. The namespace, owner and files below it must not be links.
    private val root = resolveCompanionOwnerRoot(root)
    internal val ownerId: String get() = root.name
    private val lock = locks.computeIfAbsent(this.root.path) { Any() }
    private val changes = signals.computeIfAbsent(this.root.path) { MutableStateFlow(0L) }
    val revisions: StateFlow<Long> get() = changes
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    @Volatile private var mediaCache: Map<String, SpaceMedia> = emptyMap()
    @Volatile private var mediaCacheRevision: Long = -1

    init {
        require(CompanionSpaceLimits.id(root.name) && root.parentFile.name == "orbis-companion-spaces") { "space_owner_invalid" }
    }

    private fun file(name: String): File {
        require(name.matches(Regex("[A-Za-z0-9_.-]{1,100}"))) { "space_path_invalid" }
        val value = File(root, name)
        require(root.absoluteFile == root.canonicalFile && value.absoluteFile == value.canonicalFile) { "space_path_invalid" }
        return value
    }

    private fun read(): CompanionSpaceSnapshot {
        val index = file("index.json")
        if (!index.exists()) {
            require(!root.exists() || root.listFiles().orEmpty().all { it.name.endsWith(".new") }) { "space_index_missing" }
            return CompanionSpaceSnapshot()
        }
        val bytes = index.inputStream().use { it.spaceReadBounded(CompanionSpaceLimits.INDEX_BYTES) }
        val raw = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        return json.decodeFromString<CompanionSpaceSnapshot>(raw).also { value ->
            validate(value); mediaCache = value.media.associateBy { it.id }; mediaCacheRevision = value.revision
            if (changes.value != value.revision) changes.value = value.revision
        }
    }

    private fun validate(value: CompanionSpaceSnapshot) {
        require(value.version == 1 && value.revision >= 0) { "space_index_invalid" }
        require(value.stories.size <= CompanionSpaceLimits.ITEMS && value.posts.size <= CompanionSpaceLimits.ITEMS && value.photos.size <= CompanionSpaceLimits.ITEMS && value.media.size <= 5_000 && value.videoReceipts.size <= 50_000 && value.albums.size <= CompanionSpaceLimits.ALBUMS)
        require(value.wallStyle in CompanionSpaceLimits.walls)
        fun ids(ids: List<String>) { require(ids.distinct().size == ids.size && ids.all(CompanionSpaceLimits::id)) }
        ids(value.stories.map { it.id }); ids(value.posts.map { it.id }); ids(value.photos.map { it.id }); ids(value.media.map { it.id }); ids(value.albums.map { it.id })
        value.stories.forEach { require(it.revision > 0 && it.paper in CompanionSpaceLimits.papers); CompanionSpaceLimits.text(it.title, 120); CompanionSpaceLimits.text(it.prompt, CompanionSpaceLimits.STORY_CHARS); CompanionSpaceLimits.text(it.body, CompanionSpaceLimits.STORY_CHARS) }
        val mediaById = value.media.associateBy { it.id }
        val imageMediaIds = value.media.filterNot { it.isVideo }.map { it.id }.toSet()
        val videoMediaIds = value.media.filter { it.isVideo }.map { it.id }.toSet()
        val albumIds = value.albums.map { it.id }.toSet()
        require(value.coverMediaId == null || value.coverMediaId in imageMediaIds)
        require(value.media.sumOf { it.bytes.toLong() } <= CompanionSpaceLimits.TOTAL_MEDIA_BYTES)
        value.media.forEach { m ->
            require(m.sha256.matches(Regex("[0-9a-f]{64}")))
            if (m.mime in CompanionSpaceLimits.videoMimes) {
                require(m.filename == "${m.id}.video" && m.bytes in 1..CompanionSpaceLimits.VIDEO_BYTES &&
                    m.durationMs != null && m.durationMs in 1L..CompanionSpaceLimits.VIDEO_MAX_DURATION_MS)
            } else {
                require(m.filename == "${m.id}.image" && m.mime in CompanionSpaceLimits.imageMimes &&
                    m.bytes in 1..CompanionSpaceLimits.MEDIA_BYTES && m.durationMs == null)
            }
        }
        value.albums.forEach { album ->
            require(album.name.isNotBlank() && album.name.length <= 60 && album.name.none(Char::isISOControl))
            CompanionSpaceLimits.text(album.description, 300)
            require(album.coverMediaId == null || album.coverMediaId in imageMediaIds)
            require(album.wallStyle == null || album.wallStyle in CompanionSpaceLimits.walls)
            require(album.tone in CompanionSpaceLimits.albumTones)
        }
        require(value.photos.count { it.isVideo } <= CompanionSpaceLimits.VIDEO_MAX_COUNT)
        value.photos.forEach { photo ->
            require(photo.mediaId in imageMediaIds && photo.revision > 0 && (photo.albumId == null || photo.albumId in albumIds))
            if (photo.videoMediaId != null) {
                val vm = mediaById[photo.videoMediaId]
                require(photo.videoMediaId in videoMediaIds && vm != null &&
                    photo.videoDurationMs != null && photo.videoDurationMs in 1L..CompanionSpaceLimits.VIDEO_MAX_DURATION_MS)
            } else {
                require(photo.videoDurationMs == null && photo.sourceVideoCode == null)
            }
            CompanionSpaceLimits.text(photo.note, 10_000)
        }
        value.posts.forEach { post ->
            require(post.actor in ACTORS && post.likes.all { it in ACTORS } && post.imageIds.size <= 9 && post.imageIds.all { it in imageMediaIds })
            CompanionSpaceLimits.text(post.text, CompanionSpaceLimits.POST_CHARS)
            require(post.comments.size <= 1_000); ids(post.comments.map { it.id })
            post.comments.forEach { c -> require(c.actor in ACTORS && (c.replyTo == null || post.comments.any { it.id == c.replyTo })); CompanionSpaceLimits.text(c.text, 5_000) }
        }
        require(value.videoReceipts.map { it.callId to it.frameId }.distinct().size == value.videoReceipts.size)
        require(value.videoReceipts.all { it.callId.length in 1..100 && it.frameId.length in 1..100 && '\u0000' !in it.callId && '\u0000' !in it.frameId && CompanionSpaceLimits.id(it.photoId) })
        require(value.videoReceipts.groupBy { it.callId }.values.all { it.size <= 10 })
    }

    private fun durable(name: String, bytes: ByteArray, onMoved: () -> Unit = {}) {
        val existed = root.isDirectory
        require(root.isDirectory || root.mkdirs()) { "space_storage_unavailable" }
        if (!existed) { syncDir(root.parentFile); syncDir(root.parentFile.parentFile) }
        require(root.usableSpace > bytes.size * 2L + 4 * 1024 * 1024) { "space_storage_full" }
        val target = file(name); val temporary = file("$name.new")
        var moved = false
        try {
            FileOutputStream(temporary).use { it.write(bytes); it.fd.sync() }
            Files.move(temporary.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            moved = true
            onMoved()
            syncDir(root)
        } catch (failure: Exception) {
            if (!moved) temporary.delete()
            throw failure
        }
    }

    private fun commit(value: CompanionSpaceSnapshot, onIndexMoved: () -> Unit = {}) {
        val next = value.copy(revision = value.revision + 1)
        validate(next)
        val bytes = json.encodeToString(next).toByteArray()
        require(bytes.size <= CompanionSpaceLimits.INDEX_BYTES) { "space_catalog_full" }
        beforeCommit()
        durable("index.json", bytes, onMoved = {
            mediaCache = next.media.associateBy { it.id }
            mediaCacheRevision = next.revision
            changes.value = next.revision
            onIndexMoved()
        })
    }

    fun snapshot(): CompanionSpaceSnapshot = synchronized(lock) { read() }

    /** Human-confirmed market delivery: stable ID makes an interrupted preparation recoverable. */
    internal fun prepareMarketStory(id: String, title: String, prompt: String): SpaceStory = synchronized(lock) {
        require(CompanionSpaceLimits.id(id) && title.isNotBlank() && prompt.isNotBlank())
        val state = read()
        state.stories.firstOrNull { it.id == id }?.let {
            require(it.title == title && it.prompt == prompt) { "space_revision_changed" }; return@synchronized it
        }
        val item = SpaceStory(id, title, prompt, createdAt = now(), updatedAt = now())
        commit(state.copy(stories = state.stories + item)); item
    }

    /** Human owns the premise; an AI can only change the separate body. */
    fun saveHumanStory(title: String, prompt: String, paper: String, id: String? = null, expectedRevision: Int? = null): SpaceStory = synchronized(lock) {
        require(title.isNotBlank() && prompt.isNotBlank() && paper in CompanionSpaceLimits.papers) { "space_story_empty" }
        val state = read(); val old = id?.let { ownedStory(state, it, expectedRevision) }
        val item = SpaceStory(old?.id ?: uuid(), title.trim(), prompt, old?.body.orEmpty(), paper, (old?.revision ?: 0) + 1, old?.createdAt ?: now(), now(), pinned = old?.pinned ?: false)
        commit(state.copy(stories = state.stories.filterNot { it.id == item.id } + item)); item
    }

    fun writeStoryBody(id: String, body: String, expectedRevision: Int): SpaceStory = synchronized(lock) {
        val state = read(); val old = ownedStory(state, id, expectedRevision)
        val item = old.copy(body = body, revision = old.revision + 1, updatedAt = now())
        commit(state.copy(stories = state.stories.map { if (it.id == id) item else it })); item
    }

    fun deleteStory(id: String, expectedRevision: Int) = synchronized(lock) {
        val state = read(); ownedStory(state, id, expectedRevision)
        commit(state.copy(stories = state.stories.filterNot { it.id == id }))
    }

    /** Only the story body is eligible; the human premise is never searched or changed. */
    fun patchStoryBody(id: String, expectedRevision: Int, oldText: String, newText: String): SpaceStory = synchronized(lock) {
        val old = ownedStory(read(), id, expectedRevision)
        val body = me.rerere.rikkahub.data.orbis.text.replaceUniqueText(old.body, oldText, newText)
        writeStoryBody(id, body, expectedRevision)
    }

    /** Appends text verbatim to the end of the story body; the human premise is never changed. */
    fun appendStoryBody(id: String, expectedRevision: Int, text: String): SpaceStory = synchronized(lock) {
        require(text.isNotEmpty()) { "space_arguments_invalid" }
        val state = read()
        val old = ownedStory(state, id, expectedRevision)
        val combined = old.body + text
        CompanionSpaceLimits.text(combined, CompanionSpaceLimits.STORY_CHARS)
        val item = old.copy(body = combined, revision = old.revision + 1, updatedAt = now())
        commit(state.copy(stories = state.stories.map { if (it.id == id) item else it }))
        item
    }

    /** Human shelf preference; a concurrently open body editor keeps its content revision. */
    fun setStoryPinned(id: String, pinned: Boolean) = synchronized(lock) {
        val state = read()
        val current = state.stories.firstOrNull { it.id == id } ?: error("space_not_found")
        if (current.pinned != pinned) {
            commit(state.copy(stories = state.stories.map { if (it.id == id) it.copy(pinned = pinned) else it }))
        }
    }

    /** Atomically imports new stories as fresh entries without overwriting or removing existing stories. */
    fun importStories(candidates: List<SpaceStoryImportCandidate>): List<SpaceStory> = synchronized(lock) {
        if (candidates.isEmpty()) return@synchronized emptyList()
        val state = read()
        require(state.stories.size + candidates.size <= CompanionSpaceLimits.ITEMS) { "space_catalog_full" }
        val baseTime = now()
        val created = candidates.mapIndexed { idx, candidate ->
            val title = candidate.title.filterNot(Char::isISOControl).trim()
            val prompt = candidate.prompt.replace("\u0000", "").trim()
            val body = candidate.body.replace("\u0000", "")
            val paper = candidate.paper.takeIf { it in CompanionSpaceLimits.papers } ?: "letter"
            require(title.isNotBlank() && prompt.isNotBlank()) { "space_story_empty" }
            CompanionSpaceLimits.text(title, 120)
            CompanionSpaceLimits.text(prompt, CompanionSpaceLimits.STORY_CHARS)
            CompanionSpaceLimits.text(body, CompanionSpaceLimits.STORY_CHARS)
            val stamp = baseTime + idx
            SpaceStory(
                id = uuid(),
                title = title,
                prompt = prompt,
                body = body,
                paper = paper,
                revision = 1,
                createdAt = stamp,
                updatedAt = stamp,
                pinned = candidate.pinned,
            )
        }
        commit(state.copy(stories = state.stories + created))
        created
    }

    private fun ownedStory(state: CompanionSpaceSnapshot, id: String, revision: Int?): SpaceStory {
        val item = state.stories.firstOrNull { it.id == id } ?: error("space_not_found")
        require(revision == item.revision) { "space_revision_changed" }; return item
    }

    fun publishPost(actor: String, text: String, imageIds: List<String> = emptyList()): SpacePost = synchronized(lock) {
        val state = read(); require(actor in ACTORS && (text.isNotBlank() || imageIds.isNotEmpty())) { "space_post_empty" }
        require(imageIds.distinct().size == imageIds.size)
        val post = SpacePost(uuid(), actor, text, imageIds, createdAt = now())
        commit(state.copy(posts = state.posts + post)); post
    }

    fun likePost(id: String, actor: String, liked: Boolean): SpacePost = synchronized(lock) {
        val state = read(); require(actor in ACTORS)
        val old = post(state, id); val next = old.copy(likes = if (liked) old.likes + actor else old.likes - actor)
        commit(state.copy(posts = state.posts.map { if (it.id == id) next else it })); next
    }

    fun commentPost(id: String, actor: String, text: String, replyTo: String? = null): SpaceComment = synchronized(lock) {
        require(actor in ACTORS && text.isNotBlank()) { "space_comment_empty" }
        val state = read(); val old = post(state, id)
        require(replyTo == null || old.comments.any { it.id == replyTo }) { "space_reply_not_found" }
        val comment = SpaceComment(uuid(), actor, text, replyTo, now())
        commit(state.copy(posts = state.posts.map { if (it.id == id) it.copy(comments = it.comments + comment) else it })); comment
    }

    fun deletePost(id: String, actor: String) = synchronized(lock) {
        val state = read(); val old = post(state, id)
        require(actor == "human" || old.actor == actor) { "space_author_mismatch" }
        commit(state.copy(posts = state.posts.filterNot { it.id == id }))
        pruneUnusedMedia(old.imageIds)
    }

    private fun post(state: CompanionSpaceSnapshot, id: String) = state.posts.firstOrNull { it.id == id } ?: error("space_not_found")

    /** Only a host-selected image's bounded bytes are accepted, never a URI or arbitrary path from AI. */
    fun addMedia(bytes: ByteArray, mime: String): SpaceMedia = synchronized(lock) {
        require(bytes.size in 1..CompanionSpaceLimits.MEDIA_BYTES && spaceImageMime(bytes) == mime) { "space_image_invalid" }
        val state = read(); val hash = sha256(bytes)
        state.media.firstOrNull { it.sha256 == hash }?.let { return@synchronized it }
        require(state.media.sumOf { it.bytes.toLong() } + bytes.size <= CompanionSpaceLimits.TOTAL_MEDIA_BYTES) { "space_media_full" }
        if (!file("index.json").exists()) commit(state)
        val id = uuid(); val media = SpaceMedia(id, "$id.image", mime, bytes.size, hash)
        var mediaMoved = false
        var indexMoved = false
        try {
            durable(media.filename, bytes, onMoved = { mediaMoved = true })
            commit(read().copy(media = state.media + media)) { indexMoved = true }
        } catch (failure: Exception) {
            if (!indexMoved && mediaMoved) runCatching { file(media.filename).delete() }
            throw failure
        }
        media
    }

    fun addVideoMedia(bytes: ByteArray, mime: String, durationMs: Long): SpaceMedia = synchronized(lock) {
        require(bytes.size in 1..CompanionSpaceLimits.VIDEO_BYTES) { "space_video_too_large" }
        require(durationMs in 1L..CompanionSpaceLimits.VIDEO_MAX_DURATION_MS) { "space_video_too_long" }
        require(mime in CompanionSpaceLimits.videoMimes && spaceVideoMime(bytes) == mime) { "space_video_invalid" }
        val state = read(); val hash = sha256(bytes)
        state.media.firstOrNull { it.isVideo && it.sha256 == hash }?.let { return@synchronized it }
        require(state.media.sumOf { it.bytes.toLong() } + bytes.size <= CompanionSpaceLimits.TOTAL_MEDIA_BYTES) { "space_media_full" }
        if (!file("index.json").exists()) commit(state)
        val id = uuid()
        val media = SpaceMedia(id, "$id.video", mime, bytes.size, hash, durationMs = durationMs)
        var mediaMoved = false
        var indexMoved = false
        try {
            durable(media.filename, bytes, onMoved = { mediaMoved = true })
            commit(read().copy(media = read().media + media)) { indexMoved = true }
        } catch (failure: Exception) {
            if (!indexMoved && mediaMoved) runCatching { file(media.filename).delete() }
            throw failure
        }
        media
    }

    fun mediaMeta(id: String): SpaceMedia? = synchronized(lock) {
        if (mediaCacheRevision != changes.value) read()
        mediaCache[id]
    }

    fun mediaFile(id: String): File = synchronized(lock) {
        if (mediaCacheRevision != changes.value) read()
        val media = mediaCache[id] ?: error("space_not_found")
        file(media.filename).also { require(it.isFile && it.length() == media.bytes.toLong()) { "space_image_missing" } }
    }

    fun imageBytes(id: String): Pair<String, ByteArray> = synchronized(lock) {
        val media = read().media.firstOrNull { it.id == id && !it.isVideo } ?: error("space_not_found")
        val bytes = file(media.filename).inputStream().use { it.spaceReadBounded(CompanionSpaceLimits.MEDIA_BYTES) }
        require(sha256(bytes) == media.sha256 && spaceImageMime(bytes) == media.mime) { "space_image_invalid" }; media.mime to bytes
    }

    fun videoBytes(id: String): Pair<String, ByteArray> = synchronized(lock) {
        val media = read().media.firstOrNull { it.id == id && it.isVideo } ?: error("space_not_found")
        val bytes = file(media.filename).inputStream().use { it.spaceReadBounded(CompanionSpaceLimits.VIDEO_BYTES) }
        require(sha256(bytes) == media.sha256 && spaceVideoMime(bytes) == media.mime) { "space_video_invalid" }; media.mime to bytes
    }

    internal fun verifyMediaBytes(media: SpaceMedia) {
        if (media.isVideo) videoBytes(media.id) else imageBytes(media.id)
    }

    /** Backup takes a consistent copy under the same lock used by UI and tools. */
    internal fun <T> withExportFiles(checkCancelled: () -> Unit = {}, block: (CompanionSpaceSnapshot, List<File>) -> T): T = synchronized(lock) {
        val state = read()
        if (!file("index.json").exists()) return@synchronized block(state, emptyList())
        val files = listOf(file("index.json")) + state.media.map { media ->
            checkCancelled(); verifyMediaBytes(media); file(media.filename)
        }
        block(state, files)
    }

    internal fun validateSnapshot(value: CompanionSpaceSnapshot) = validate(value)

    /** Human-only toggle controlling whether the AI may save short videos to this assistant's photo wall. */
    fun setAllowAiVideoSave(enabled: Boolean) = synchronized(lock) {
        val state = read()
        if (state.allowAiVideoSave != enabled) {
            commit(state.copy(allowAiVideoSave = enabled))
        }
    }

    /** Atomically writes poster + video blobs and commits index.json once; rolls back newly written files on commit failure. */
    private fun commitVideoPhotoLocked(
        state: CompanionSpaceSnapshot,
        posterBytes: ByteArray,
        videoBytes: ByteArray,
        videoMime: String,
        durationMs: Long,
        note: String,
        albumId: String?,
        sourceVideoCode: String?,
    ): SpacePhoto {
        require(posterBytes.size in 1..CompanionSpaceLimits.MEDIA_BYTES) { "space_image_invalid" }
        val posterMime = spaceImageMime(posterBytes) ?: error("space_image_invalid")
        require(videoBytes.size in 1..CompanionSpaceLimits.VIDEO_BYTES) { "space_video_too_large" }
        require(durationMs in 1L..CompanionSpaceLimits.VIDEO_MAX_DURATION_MS) { "space_video_too_long" }
        require(videoMime in CompanionSpaceLimits.videoMimes && spaceVideoMime(videoBytes) == videoMime) { "space_video_invalid" }

        val posterHash = sha256(posterBytes)
        val existingPoster = state.media.firstOrNull { !it.isVideo && it.sha256 == posterHash }
        val videoHash = sha256(videoBytes)
        val existingVideo = state.media.firstOrNull { it.isVideo && it.sha256 == videoHash }

        val addedBytes = (if (existingPoster == null) posterBytes.size.toLong() else 0L) +
            (if (existingVideo == null) videoBytes.size.toLong() else 0L)
        require(state.media.sumOf { it.bytes.toLong() } + addedBytes <= CompanionSpaceLimits.TOTAL_MEDIA_BYTES) { "space_media_full" }

        // Ensure empty index.json exists BEFORE writing any media blobs so a crash or directory
        // snapshot mid-write can never leave media files without an index (space_index_missing).
        val baseState = if (!file("index.json").exists()) {
            commit(state)
            read()
        } else state

        val newFiles = mutableListOf<String>()
        val nextMedia = baseState.media.toMutableList()
        val poster = existingPoster ?: run {
            val id = uuid()
            val m = SpaceMedia(id, "$id.image", posterMime, posterBytes.size, posterHash)
            nextMedia += m
            m
        }
        val video = existingVideo ?: run {
            val id = uuid()
            val m = SpaceMedia(id, "$id.video", videoMime, videoBytes.size, videoHash, durationMs = durationMs)
            nextMedia += m
            m
        }
        val item = SpacePhoto(
            id = uuid(),
            mediaId = poster.id,
            note = note,
            createdAt = now(),
            albumId = albumId,
            videoMediaId = video.id,
            videoDurationMs = durationMs,
            sourceVideoCode = sourceVideoCode,
        )
        var indexCommittedOnDisk = false
        try {
            if (existingPoster == null) {
                durable(poster.filename, posterBytes, onMoved = { newFiles += poster.filename })
            }
            if (existingVideo == null) {
                durable(video.filename, videoBytes, onMoved = { newFiles += video.filename })
            }
            commit(baseState.copy(media = nextMedia, photos = baseState.photos + item)) {
                indexCommittedOnDisk = true
            }
            return item
        } catch (failure: Throwable) {
            if (!indexCommittedOnDisk) {
                newFiles.forEach { name -> runCatching { file(name).delete() } }
            }
            throw failure
        }
    }

    /** Human-initiated short video import into the photo wall (poster image + bounded video clip). */
    fun addVideoPhoto(
        posterBytes: ByteArray,
        videoBytes: ByteArray,
        videoMime: String,
        durationMs: Long,
        note: String = "",
        albumId: String? = null,
    ): SpacePhoto = synchronized(lock) {
        CompanionSpaceLimits.text(note, 10_000)
        val state = read()
        val resolvedAlbumId = albumId?.takeIf { it.isNotBlank() }
        require(resolvedAlbumId == null || state.albums.any { it.id == resolvedAlbumId }) { "space_album_not_found" }
        require(state.photos.size < CompanionSpaceLimits.ITEMS) { "space_media_full" }
        require(state.photos.count { it.isVideo } < CompanionSpaceLimits.VIDEO_MAX_COUNT) { "space_video_limit_reached" }
        commitVideoPhotoLocked(state, posterBytes, videoBytes, videoMime, durationMs, note, resolvedAlbumId, sourceVideoCode = null)
    }

    /** AI-initiated short video save from current chat: requires explicit human opt-in and deduplicates by videoCode. */
    internal fun importChatVideo(
        posterBytes: ByteArray,
        videoBytes: ByteArray,
        videoMime: String,
        durationMs: Long,
        videoCode: String,
        note: String = "",
        albumId: String? = null,
    ): Pair<SpacePhoto, Boolean> = synchronized(lock) {
        require(videoCode.matches(Regex("orbisvid_[0-9a-f]{64}"))) { "space_arguments_invalid" }
        CompanionSpaceLimits.text(note, 10_000)
        val state = read()
        require(state.allowAiVideoSave) { "space_ai_video_save_disabled" }
        val resolvedAlbumId = albumId?.takeIf { it.isNotBlank() }
        require(resolvedAlbumId == null || state.albums.any { it.id == resolvedAlbumId }) { "space_album_not_found" }
        state.photos.firstOrNull { it.sourceVideoCode == videoCode }?.let { return@synchronized it to true }
        require(state.photos.size < CompanionSpaceLimits.ITEMS) { "space_media_full" }
        require(state.photos.count { it.isVideo } < CompanionSpaceLimits.VIDEO_MAX_COUNT) { "space_video_limit_reached" }
        commitVideoPhotoLocked(state, posterBytes, videoBytes, videoMime, durationMs, note, resolvedAlbumId, sourceVideoCode = videoCode) to false
    }

    fun addPhoto(mediaId: String, note: String = "", albumId: String? = null): SpacePhoto = synchronized(lock) {
        val state = read(); require(state.media.any { it.id == mediaId }) { "space_not_found" }
        val resolvedAlbumId = albumId?.takeIf { it.isNotBlank() }
        require(resolvedAlbumId == null || state.albums.any { it.id == resolvedAlbumId }) { "space_album_not_found" }
        val photo = SpacePhoto(uuid(), mediaId, note, createdAt = now(), albumId = resolvedAlbumId)
        commit(state.copy(photos = state.photos + photo)); photo
    }

    /** Deduplicate the game’s JPEG bytes across imports, preserving the existing note and album. */
    internal fun importEncounterPhoto(
        bytes: ByteArray,
        note: String,
        albumId: String?,
        verifySeat: () -> Unit,
    ): Pair<SpacePhoto, Boolean> = synchronized(lock) {
        CompanionSpaceLimits.text(note, 10_000)
        val state = read()
        require(albumId == null || state.albums.any { it.id == albumId }) { "space_album_not_found" }
        verifySeat()
        val hash = sha256(bytes)
        val existing = state.media.firstOrNull { it.sha256 == hash }
        if (existing != null) {
            state.photos.firstOrNull { !it.isVideo && it.mediaId == existing.id }?.let { return@synchronized it to true }
        }
        require(state.photos.size < CompanionSpaceLimits.ITEMS) { "space_media_full" }
        val media = existing ?: addMedia(bytes, "image/jpeg")
        try {
            verifySeat()
            addPhoto(media.id, note, albumId) to false
        } catch (failure: Exception) {
            if (existing == null) runCatching { pruneUnusedMedia(listOf(media.id)) }
            throw failure
        }
    }

    /** Store an independent copy. Replaying the same selection never adds another photo or overwrites its note. */
    internal fun importChatPhoto(bytes: ByteArray, imageCode: String, note: String, albumId: String? = null): Pair<SpacePhoto, Boolean> = synchronized(lock) {
        require(imageCode.matches(Regex("orbisimg_[0-9a-f]{64}"))) { "space_arguments_invalid" }
        CompanionSpaceLimits.text(note, 10_000)
        val state = read()
        val resolvedAlbumId = albumId?.takeIf { it.isNotBlank() }
        require(resolvedAlbumId == null || state.albums.any { it.id == resolvedAlbumId }) { "space_album_not_found" }
        state.photos.firstOrNull { it.sourceImageCode == imageCode }?.let { return@synchronized it to true }
        require(state.photos.size < CompanionSpaceLimits.ITEMS) { "space_media_full" }
        val media = addMedia(bytes, spaceImageMime(bytes) ?: error("space_image_invalid"))
        val photo = SpacePhoto(uuid(), media.id, note, createdAt = now(), sourceImageCode = imageCode, albumId = resolvedAlbumId)
        val current = read()
        commit(current.copy(photos = current.photos + photo))
        photo to false
    }

    /** Import an image from the local Orbis sticker library into a photo wall album without duplicating. */
    internal fun importStickerPhoto(bytes: ByteArray, stickerId: String, note: String = "", albumId: String? = null): Pair<SpacePhoto, Boolean> = synchronized(lock) {
        require(stickerId.isNotBlank() && stickerId.length <= 120 && '\u0000' !in stickerId) { "space_arguments_invalid" }
        CompanionSpaceLimits.text(note, 10_000)
        val state = read()
        val resolvedAlbumId = albumId?.takeIf { it.isNotBlank() }
        require(resolvedAlbumId == null || state.albums.any { it.id == resolvedAlbumId }) { "space_album_not_found" }
        state.photos.firstOrNull { it.sourceStickerId == stickerId }?.let { return@synchronized it to true }
        require(state.photos.size < CompanionSpaceLimits.ITEMS) { "space_media_full" }
        val media = addMedia(bytes, spaceImageMime(bytes) ?: error("space_image_invalid"))
        val photo = SpacePhoto(uuid(), media.id, note, createdAt = now(), albumId = resolvedAlbumId, sourceStickerId = stickerId)
        val current = read()
        commit(current.copy(photos = current.photos + photo))
        photo to false
    }

    fun createAlbum(
        name: String,
        description: String = "",
        tone: String = "linen",
        wallStyle: String? = null,
        pinned: Boolean = false,
    ): SpaceAlbum = synchronized(lock) {
        val cleanName = name.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= 60 && cleanName.none(Char::isISOControl)) { "space_album_name_invalid" }
        val cleanDesc = description.trim()
        CompanionSpaceLimits.text(cleanDesc, 300)
        require(tone in CompanionSpaceLimits.albumTones) { "space_arguments_invalid" }
        require(wallStyle == null || wallStyle in CompanionSpaceLimits.walls) { "space_style_invalid" }
        val state = read()
        require(state.albums.size < CompanionSpaceLimits.ALBUMS) { "space_catalog_full" }
        val ts = now()
        val album = SpaceAlbum(
            id = uuid(),
            name = cleanName,
            description = cleanDesc,
            coverMediaId = null,
            wallStyle = wallStyle,
            tone = tone,
            pinned = pinned,
            createdAt = ts,
            updatedAt = ts,
        )
        commit(state.copy(albums = state.albums + album))
        album
    }

    fun updateAlbum(
        id: String,
        name: String? = null,
        description: String? = null,
        coverMediaId: String? = null,
        clearCover: Boolean = false,
        wallStyle: String? = null,
        clearWallStyle: Boolean = false,
        tone: String? = null,
        pinned: Boolean? = null,
    ): SpaceAlbum = synchronized(lock) {
        val state = read()
        val old = state.albums.firstOrNull { it.id == id } ?: error("space_album_not_found")
        val nextName = name?.trim()?.also {
            require(it.isNotEmpty() && it.length <= 60 && it.none(Char::isISOControl)) { "space_album_name_invalid" }
        } ?: old.name
        val nextDesc = description?.trim()?.also { CompanionSpaceLimits.text(it, 300) } ?: old.description
        val nextCover = when {
            clearCover -> null
            coverMediaId != null -> coverMediaId.also { cid -> require(state.media.any { it.id == cid && !it.isVideo }) { "space_not_found" } }
            else -> old.coverMediaId
        }
        val nextStyle = when {
            clearWallStyle -> null
            wallStyle != null -> wallStyle.also { require(it in CompanionSpaceLimits.walls) { "space_style_invalid" } }
            else -> old.wallStyle
        }
        val nextTone = tone?.also { require(it in CompanionSpaceLimits.albumTones) { "space_arguments_invalid" } } ?: old.tone
        val nextPinned = pinned ?: old.pinned
        val updated = old.copy(
            name = nextName,
            description = nextDesc,
            coverMediaId = nextCover,
            wallStyle = nextStyle,
            tone = nextTone,
            pinned = nextPinned,
            updatedAt = now(),
        )
        commit(state.copy(albums = state.albums.map { if (it.id == id) updated else it }))
        if (old.coverMediaId != null && old.coverMediaId != nextCover) {
            pruneUnusedMedia(listOf(old.coverMediaId))
        }
        updated
    }

    /** Deleting an album safely moves its photos back to the default album unless deletePhotos=true. */
    fun deleteAlbum(id: String, deletePhotos: Boolean = false) = synchronized(lock) {
        val state = read()
        val old = state.albums.firstOrNull { it.id == id } ?: error("space_album_not_found")
        val nextAlbums = state.albums.filterNot { it.id == id }
        val detachedMedia = mutableListOf<String>()
        old.coverMediaId?.let(detachedMedia::add)
        val nextPhotos = if (deletePhotos) {
            state.photos.filter { it.albumId == id }.forEach {
                detachedMedia += it.mediaId
                it.videoMediaId?.let(detachedMedia::add)
            }
            state.photos.filterNot { it.albumId == id }
        } else {
            state.photos.map { if (it.albumId == id) it.copy(albumId = null) else it }
        }
        commit(state.copy(albums = nextAlbums, photos = nextPhotos))
        if (detachedMedia.isNotEmpty()) pruneUnusedMedia(detachedMedia)
    }

    fun setPhotoAlbum(photoId: String, albumId: String?): SpacePhoto = synchronized(lock) {
        val state = read()
        val old = state.photos.firstOrNull { it.id == photoId } ?: error("space_not_found")
        val resolvedAlbumId = albumId?.takeIf { it.isNotBlank() }
        require(resolvedAlbumId == null || state.albums.any { it.id == resolvedAlbumId }) { "space_album_not_found" }
        val updated = old.copy(albumId = resolvedAlbumId)
        val nextAlbums = state.albums.map { album ->
            if (album.id == resolvedAlbumId || album.id == old.albumId) album.copy(updatedAt = now()) else album
        }
        commit(state.copy(photos = state.photos.map { if (it.id == photoId) updated else it }, albums = nextAlbums))
        updated
    }

    fun movePhotosToAlbum(photoIds: Collection<String>, albumId: String?): Int = synchronized(lock) {
        val targets = photoIds.toSet()
        if (targets.isEmpty()) return@synchronized 0
        val state = read()
        val resolvedAlbumId = albumId?.takeIf { it.isNotBlank() }
        require(resolvedAlbumId == null || state.albums.any { it.id == resolvedAlbumId }) { "space_album_not_found" }
        var moved = 0
        val nextPhotos = state.photos.map { photo ->
            if (photo.id in targets && photo.albumId != resolvedAlbumId) {
                moved++
                photo.copy(albumId = resolvedAlbumId)
            } else photo
        }
        if (moved > 0) {
            val nextAlbums = state.albums.map { album ->
                if (album.id == resolvedAlbumId) album.copy(updatedAt = now()) else album
            }
            commit(state.copy(photos = nextPhotos, albums = nextAlbums))
        }
        moved
    }

    fun setPhotoNote(id: String, note: String, expectedRevision: Int): SpacePhoto = synchronized(lock) {
        val state = read(); val old = state.photos.firstOrNull { it.id == id } ?: error("space_not_found")
        require(old.revision == expectedRevision) { "space_revision_changed" }
        val item = old.copy(note = note, revision = old.revision + 1)
        commit(state.copy(photos = state.photos.map { if (it.id == id) item else it })); item
    }

    fun movePhoto(id: String, position: Int) = synchronized(lock) {
        val state = read(); val item = state.photos.firstOrNull { it.id == id } ?: error("space_not_found")
        require(position in state.photos.indices) { "space_position_invalid" }
        val photos = state.photos.filterNot { it.id == id }.toMutableList().apply { add(position, item) }
        commit(state.copy(photos = photos))
    }

    fun deletePhoto(id: String) = synchronized(lock) {
        val state = read(); val old = state.photos.firstOrNull { it.id == id } ?: error("space_not_found")
        commit(state.copy(photos = state.photos.filterNot { it.id == id }))
        pruneUnusedMedia(listOfNotNull(old.mediaId, old.videoMediaId))
    }

    fun setCover(mediaId: String?) = synchronized(lock) {
        val state = read(); require(mediaId == null || state.media.any { it.id == mediaId && !it.isVideo }) { "space_not_found" }
        commit(state.copy(coverMediaId = mediaId))
        state.coverMediaId?.takeIf { it != mediaId }?.let { pruneUnusedMedia(listOf(it)) }
    }

    /** Remove only explicitly detached assets, after the catalogue no longer references them. */
    private fun pruneUnusedMedia(candidates: List<String>) {
        val state = read()
        val used = state.photos.map { it.mediaId }.toSet() +
            state.photos.mapNotNull { it.videoMediaId } +
            state.posts.flatMap { it.imageIds } +
            listOfNotNull(state.coverMediaId) +
            state.albums.mapNotNull { it.coverMediaId }
        val removed = state.media.filter { it.id in candidates && it.id !in used }
        if (removed.isEmpty()) return
        // Reclaiming media is best-effort. A cleanup failure never makes the completed deletion a failure.
        try {
            commit(state.copy(media = state.media.filterNot { m -> removed.any { it.id == m.id } }))
            removed.forEach { file(it.filename).delete() }
        } catch (_: Exception) { /* Preserve the original files if cleanup cannot commit. */ }
    }

    fun setWallStyle(style: String) = synchronized(lock) {
        require(style in CompanionSpaceLimits.walls) { "space_style_invalid" }; commit(read().copy(wallStyle = style))
    }

    /** Video host verifies ownership/TTL first. This second cap also survives a deletion and app restart. */
    suspend fun importVideoFrame(source: File, note: String, sourceCallId: String, sourceFrameId: String): SpacePhoto = withContext(Dispatchers.IO) {
        synchronized(lock) {
            require(sourceCallId.length in 1..100 && sourceFrameId.length in 1..100 && '\u0000' !in sourceCallId && '\u0000' !in sourceFrameId) { "space_video_id_invalid" }
            val state = read()
            val receipt = state.videoReceipts.firstOrNull { it.callId == sourceCallId && it.frameId == sourceFrameId }
            if (receipt != null) return@synchronized state.photos.firstOrNull { it.id == receipt.photoId } ?: error("space_video_photo_already_deleted")
            require(state.videoReceipts.count { it.callId == sourceCallId } < 10) { "space_video_ten_photo_limit" }
            val bytes = source.inputStream().use { it.spaceReadBounded(CompanionSpaceLimits.MEDIA_BYTES) }
            val media = addMedia(bytes, spaceImageMime(bytes) ?: error("space_image_invalid"))
            val current = read()
            val item = SpacePhoto(uuid(), media.id, note, createdAt = now(), sourceCallId = sourceCallId, sourceFrameId = sourceFrameId)
            commit(current.copy(photos = current.photos + item, videoReceipts = current.videoReceipts + SpaceVideoReceipt(sourceCallId, sourceFrameId, item.id)))
            item
        }
    }

    companion object {
        private val locks = ConcurrentHashMap<String, Any>()
        private val signals = ConcurrentHashMap<String, MutableStateFlow<Long>>()
        private val ACTORS = setOf("human", "ai")
        fun open(context: Context, assistantId: String): OrbisCompanionSpacesStore {
            require(CompanionSpaceLimits.id(assistantId)) { "space_owner_invalid" }
            return OrbisCompanionSpacesStore(File(context.applicationContext.filesDir.canonicalFile, "orbis-companion-spaces/$assistantId"))
        }
        private fun uuid() = UUID.randomUUID().toString()
        private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}

private fun resolveCompanionOwnerRoot(source: File): File {
    val absolute = source.absoluteFile
    val namespace = requireNotNull(absolute.parentFile) { "space_owner_invalid" }
    require(CompanionSpaceLimits.id(absolute.name) && namespace.name == "orbis-companion-spaces") { "space_owner_invalid" }
    val base = requireNotNull(namespace.parentFile) { "space_path_invalid" }
    require(absolute.toPath().normalize().toFile() == absolute) { "space_path_invalid" }
    val expected = File(base.canonicalFile, "orbis-companion-spaces/${absolute.name}")
    require(namespace.canonicalFile == expected.parentFile && absolute.canonicalFile == expected) { "space_path_invalid" }
    return expected
}

private fun syncSpaceDirectory(directory: File) {
    if (System.getProperty("java.vm.name").orEmpty().contains("Dalvik", ignoreCase = true)) {
        val descriptor = android.system.Os.open(directory.absolutePath, android.system.OsConstants.O_RDONLY, 0)
        try {
            require(android.system.OsConstants.S_ISDIR(android.system.Os.fstat(descriptor).st_mode)) { "space_path_invalid" }
            android.system.Os.fsync(descriptor)
        } finally { android.system.Os.close(descriptor) }
    }
}

internal fun InputStream.spaceReadBounded(limit: Int): ByteArray {
    val output = ByteArrayOutputStream(); val buffer = ByteArray(8192)
    while (true) { val count = read(buffer); if (count < 0) break; require(output.size() + count <= limit) { "space_image_too_large" }; output.write(buffer, 0, count) }
    return output.toByteArray()
}

internal fun spaceImageMime(bytes: ByteArray): String? = when {
    bytes.size > 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() -> "image/jpeg"
    bytes.size > 8 && bytes.take(8) == listOf(137, 80, 78, 71, 13, 10, 26, 10).map { it.toByte() } -> "image/png"
    bytes.size > 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
    else -> null
}

/** Sniffs short video container magic bytes; never trusts filename extension alone. */
internal fun spaceVideoMime(bytes: ByteArray): String? = when {
    bytes.size >= 12 &&
        bytes[4] == 'f'.code.toByte() &&
        bytes[5] == 't'.code.toByte() &&
        bytes[6] == 'y'.code.toByte() &&
        bytes[7] == 'p'.code.toByte() -> {
        val brand = String(bytes, 8, 4, Charsets.US_ASCII)
        if (brand == "qt  ") "video/quicktime" else "video/mp4"
    }
    bytes.size >= 4 &&
        bytes[0] == 0x1a.toByte() &&
        bytes[1] == 0x45.toByte() &&
        bytes[2] == 0xdf.toByte() &&
        bytes[3] == 0xa3.toByte() -> "video/webm"
    else -> null
}

/** Validate a staged backup before restoring it. Does not mutate or open another app's storage. */
fun validateCompanionSpaceBackup(root: File) {
    if (!root.exists()) return
    require(root.name == "orbis-companion-spaces" && root.isDirectory && root.canonicalFile == root.absoluteFile) { "space_backup_invalid" }
    root.listFiles().orEmpty().forEach { owner ->
        require(owner.isDirectory && CompanionSpaceLimits.id(owner.name) && owner.canonicalFile == owner.absoluteFile) { "space_backup_invalid" }
        val store = OrbisCompanionSpacesStore(owner); val state = store.snapshot()
        val allowed = state.media.map { it.filename }.toSet() + "index.json"
        require(owner.listFiles().orEmpty().all { it.isFile && it.canonicalFile == it.absoluteFile && it.name in allowed }) { "space_backup_invalid" }
        state.media.forEach { store.verifyMediaBytes(it) }
    }
}

fun companionSpaceError(failure: Exception): String = me.rerere.rikkahub.data.orbis.text.exactTextEditError(failure) ?: run {
    val msg = failure.message.orEmpty()
    if (msg.startsWith("space_arguments_invalid:")) {
        val parts = msg.removePrefix("space_arguments_invalid:").split("|", limit = 2)
        val unexpected = parts.getOrNull(0).orEmpty()
        val allowed = parts.getOrNull(1).orEmpty()
        return@run "不支持参数 [$unexpected]；当前操作可用参数：$allowed。"
    }
    when (failure.message) {
        "space_limit_invalid" -> "limit 须为 1–50 之间的整数。"
        "space_sort_invalid" -> "sort 仅支持 default、created_desc、created_asc、updated_desc、updated_asc。"
        "space_date_filter_invalid" -> "时间筛选格式无效，请使用 YYYY-MM-DD（如 2026-12-01）或 ISO-8601 时间。"
        else -> null
    }
} ?: when (failure.message) {
    "space_encounter_seat" -> "请从当前对话进入《相遇》蓝席后再选照片。"
    "space_encounter_source" -> "请刷新《相遇》页面后用 encounter_photos 重新选图。"
    "space_encounter_busy" -> "正在收藏一张《相遇》照片，请等这张完成后再选下一张。"
    "space_chat_unavailable" -> "当前没有可用的聊天图片来源，请在所属助手的普通对话里使用。"
    "space_chat_image_unknown" -> "这不是当前对话可收藏的图片码，请用 chat_images 重新选图；视频帧仍请用视频保留工具。"
    "space_chat_video_unknown" -> "这不是当前对话可收藏的视频码，请先用 chat_videos 重新查询当前对话的短视频。"
    "space_chat_video_trimmed_unsupported" -> "这段聊天视频经过区间裁剪，为避免保存未勾选片段，暂不支持由 AI 直接存入照片墙；可请人类在相册中直接导入所需片段。"
    "space_chat_video_local_required" -> "这段原视频未保存在本机或已经失效，暂时无法收藏；可请人类重新发送短视频。"
    "space_ai_video_save_disabled" -> "人类尚未开启「允许 AI 存入短视频」权限。请先在照片墙右上角「＋ 导入」菜单中开启后再试。"
    "space_video_invalid" -> "短视频格式不受支持或文件已损坏，仅支持 MP4 / MOV / WebM。"
    "space_video_too_large" -> "短视频文件超过 32 MB 上限，请剪短或压缩后再收藏。"
    "space_video_too_long" -> "短视频时长超过 90 秒上限，请剪短后再收藏到照片墙。"
    "space_video_limit_reached" -> "当前助手照片墙已达 120 段短视频上限，请先清理后再添加。"
    "chat_image_scope_changed", "chat_image_source_changed", "chat_image_code_unknown" -> "对话分支或原图已变化，请在当前对话重新用 chat_images 选图。"
    "space_chat_image_local_required" -> "这张原图未保存在本机或已经失效，暂时无法收藏；可请人类重新发送图片。"
    "space_revision_changed" -> "内容刚刚发生了更新，请重新打开后再保存；你的编辑没有覆盖新内容。"
    "space_not_found", "space_reply_not_found" -> "这条内容已不存在，或不属于当前助手。请刷新后重试。"
    "space_album_not_found" -> "目标相册不存在或已被移除，请刷新相册列表。"
    "space_album_name_invalid" -> "相册名称不能为空，且最多 60 个字符。"
    "space_sticker_not_found" -> "本机表情包库中找不到该编号，请先用 orbis_stickers 查询。"
    "space_video_ten_photo_limit" -> "本次通话已经保留 10 张照片，删除照片不会重置此额度。"
    "space_video_photo_already_deleted" -> "该抽帧曾经保存后被删除，不会重复导入。"
    "space_storage_full", "space_media_full", "space_catalog_full" -> "存储空间或当前空间容量不足，本次没有覆盖原内容。"
    "space_story_empty", "space_post_empty", "space_comment_empty" -> "请先填写内容；动态也可以只附图片。"
    "space_text_too_long" -> "内容超过长度限制，请分为多篇保存。"
    "space_arguments_invalid", "space_position_invalid" -> "参数不完整或不正确，请用 list 获取当前条目 ID、版本或顺序后再操作。"
    "space_image_invalid", "space_image_too_large" -> "图片无法读取或太大，请选择有效图片后重试。"
    "space_export_empty" -> "秘密基地里还没有可导出的番外。"
    "space_import_invalid" -> "无法读取这份番外文件，支持 .txt、.md、.json 或 .zip 压缩包。"
    "space_import_too_large" -> "导入的番外文件或压缩包超过大小限制，请拆分后再试。"
    "space_import_too_many" -> "压缩包内文件过多（最多 500 个），请拆分后再导入。"
    else -> "本次操作未完成，请检查文件、剩余空间或刷新后重试；原有内容不会被清空。"
}
