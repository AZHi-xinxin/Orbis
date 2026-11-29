package me.rerere.rikkahub.data.orbis.music

import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal data class VoiceFavoriteResult(val track: MusicTrack, val added: Boolean)
internal const val VOICE_FAVORITE_MAX_BYTES = 32L * 1024 * 1024
private val voiceExtensions = setOf("wav", "mp3", "ogg", "aac", "opus", "m4a")

internal fun voiceFavoriteId(sourceKey: String): String {
    require(sourceKey.matches(Regex("[a-f0-9]{64}"))) { "voice_favorite_source_invalid" }
    return sha256("orbis-voice-favorite-v1:$sourceKey".toByteArray())
}

private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    .joinToString("") { "%02x".format(it.toInt() and 255) }

/** Android's user-0 app-data alias only; no arbitrary caller-supplied aliases. */
internal fun androidVoiceUploadAlias(path: String): String? = when {
    Regex("/data/user/0/[^/]+/files/upload").matches(path) -> path.replaceFirst("/data/user/0/", "/data/data/")
    Regex("/data/data/[^/]+/files/upload").matches(path) -> path.replaceFirst("/data/data/", "/data/user/0/")
    else -> null
}

/** Only app-managed upload files are eligible. No URL fetching, exported downloads or arbitrary files. */
internal fun ownedVoiceSource(uploadRoot: File, url: String): File {
    val uri = try { URI(url) } catch(_: Exception) { error("voice_favorite_source_invalid") }
    require(uri.scheme == "file" && uri.rawAuthority.isNullOrEmpty() && uri.rawQuery == null &&
        uri.rawFragment == null && uri.path?.startsWith('/') == true) { "voice_favorite_source_invalid" }
    val root = uploadRoot.canonicalFile.toPath()
    val path = try { File(uri).absoluteFile.toPath().normalize() } catch(_: Exception) { error("voice_favorite_source_invalid") }
    // Resolve Android's trusted filesDir alias, but reject links within the upload tree.
    val canonical = path.toFile().canonicalFile.toPath()
    require(canonical.startsWith(root) && canonical != root) { "voice_favorite_source_invalid" }
    val absolute = uploadRoot.absoluteFile.toPath().normalize()
    val androidAlias = androidVoiceUploadAlias(absolute.toString())?.let(::File)
        ?.takeIf { it.canonicalFile.toPath() == root }?.toPath()
    val absoluteRoot = listOfNotNull(absolute, root, androidAlias)
        .firstOrNull { path.startsWith(it) } ?: error("voice_favorite_source_invalid")
    var current = absoluteRoot
    require(!Files.isSymbolicLink(current)) { "voice_favorite_source_invalid" }
    absoluteRoot.relativize(path).forEach { part ->
        current = current.resolve(part)
        require(!Files.isSymbolicLink(current)) { "voice_favorite_source_invalid" }
    }
    require(canonical.fileName.toString().substringAfterLast('.', "").lowercase() in voiceExtensions) {
        "voice_favorite_format_unsupported"
    }
    return canonical.toFile()
}

/** Copy first, then atomically commit the index. A stable source key never overwrites a human rename.
 * All paths are app-owned; the exported copy is neither read nor retained as a deletion target.
 */
internal class VoiceFavoriteCopy(private val uploads: File, private val store: MusicRepository) {
    fun save(url: String, sourceKey: String, title: String,
             inspectDuration: (File) -> Long, checkActive: () -> Unit = {}): VoiceFavoriteResult = synchronized(store) {
        check(store.loadError == null) { "music_library_unreadable" }
        checkActive()
        val id = voiceFavoriteId(sourceKey)
        val source = ownedVoiceSource(uploads, url)
        val audioDirectory = File(store.root, "audio")
        check(!Files.isSymbolicLink(audioDirectory.toPath()) &&
            audioDirectory.canonicalFile.parentFile == store.root.canonicalFile) { "voice_favorite_save_failed" }
        store.state.value.tracks.firstOrNull { it.id == id }?.let { old ->
            check(old.kind == MusicKind.VOICE && old.voiceSourceKey == sourceKey) { "voice_favorite_identity_conflict" }
            val saved = store.audio(old)
            check(saved.isFile && saved.length() > 0 && !Files.isSymbolicLink(saved.toPath())) { "voice_favorite_saved_missing" }
            return@synchronized VoiceFavoriteResult(old, false)
        }
        require(source.isFile && !Files.isSymbolicLink(source.toPath())) { "voice_favorite_source_missing" }
        val before = Files.readAttributes(source.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        require(before.isRegularFile && before.size() in 1..VOICE_FAVORITE_MAX_BYTES) { "voice_favorite_size_invalid" }
        check(audioDirectory.isDirectory || audioDirectory.mkdirs()) {
            "voice_favorite_save_failed"
        }
        check(audioDirectory.canonicalFile.parentFile == store.root.canonicalFile) { "voice_favorite_save_failed" }
        val temp = File.createTempFile("voice-copy-", ".part", audioDirectory)
        var ownedDestination: File? = null
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            Files.newInputStream(source.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(65536)
                    while(true) {
                        checkActive()
                        val size = input.read(buffer)
                        if(size < 0) break
                        count += size
                        check(count <= VOICE_FAVORITE_MAX_BYTES) { "voice_favorite_size_invalid" }
                        digest.update(buffer, 0, size); output.write(buffer, 0, size)
                    }
                    output.fd.sync()
                }
            }
            val after = Files.readAttributes(source.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            check(count == before.size() && before.size() == after.size() && before.fileKey() == after.fileKey() &&
                before.lastModifiedTime() == after.lastModifiedTime() && ownedVoiceSource(uploads, url) == source) {
                "voice_favorite_source_changed"
            }
            checkActive()
            val duration = inspectDuration(temp)
            check(duration in 1..86_400_000L) { "voice_favorite_audio_invalid" }
            val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            val track = MusicTrack(id = id, title = MusicRepository.label(title), artist = "语音条", durationMs = duration,
                extension = source.extension.lowercase(), kind = MusicKind.VOICE,
                voiceSourceKey = sourceKey, contentSha256 = hash)
            val destination = store.audio(track)
            checkActive()
            check(!Files.isSymbolicLink(destination.toPath())) { "voice_favorite_existing_conflict" }
            if(destination.exists()) {
                // A crash before index commit may have left this exact stable copy; never overwrite unknown bytes.
                check(!Files.isSymbolicLink(destination.toPath()) && destination.isFile && destination.length() == count &&
                    destination.inputStream().use { input ->
                        val h = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(65536)
                        while(true) { checkActive(); val n = input.read(buffer); if(n < 0) break; h.update(buffer, 0, n) }
                        h.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
                    } == hash) { "voice_favorite_existing_conflict" }
            } else {
                Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
                ownedDestination = destination
            }
            checkActive()
            check(store.add(track)) { "voice_favorite_identity_conflict" }
            ownedDestination = null // The persisted library now owns its independent copy.
            VoiceFavoriteResult(track, true)
        } finally {
            temp.delete()
            ownedDestination?.delete()
        }
    }
}
