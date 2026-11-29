package me.rerere.rikkahub.data.orbis.music

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal val musicJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
@Serializable internal enum class MusicKind { @SerialName("music") MUSIC, @SerialName("voice") VOICE }
@Serializable internal data class MusicTrack(
    val id: String, val title: String, val artist: String = "未知歌手", val album: String = "",
    val durationMs: Long = 0, val extension: String = "audio", val cover: Boolean = false,
    val lyrics: String = "", val favorite: Boolean = false,
    val kind: MusicKind = MusicKind.MUSIC, val revision: Int = 1,
    val voiceSourceKey: String? = null, val contentSha256: String? = null,
)
@Serializable internal data class MusicPlaylist(
    val id: String = UUID.randomUUID().toString(), val name: String,
    val creatorId: String = "human", val creatorName: String = "我", val category: String = "未分类",
    val tracks: List<String> = emptyList(), val revision: Int = 1,
    val description: String = "", val categories: List<String> = listOf(category), val cover: Boolean = false,
    val kind: MusicKind = MusicKind.MUSIC,
)
@Serializable internal data class MusicAppearance(
    val mode: String = "hidden", val opacity: Float = .92f, val lyricOpacity: Float = .65f,
    val lyricSize: Float = 20f, val locked: Boolean = false, val style: String = "galaxy", val x: Float = .5f, val y: Float = .05f,
)
@Serializable internal data class MusicLibrary(
    val schema: Int = 1, val tracks: List<MusicTrack> = emptyList(),
    val playlists: List<MusicPlaylist> = emptyList(), val categories: List<String> = emptyList(),
    val appearance: MusicAppearance = MusicAppearance(),
    val queue: List<String> = emptyList(), val current: Int = 0, val position: Long = 0,
    val repeat: String = "all", val selectedBy: String = "我", val selectedById: String = "human",
)

/** One app-wide library, shared by the native controls and opt-in assistant tools. */
internal class MusicRepository(val root: File) {
    private val loaded = runCatching { read() }
    val loadError: String? = loaded.exceptionOrNull()?.let { "music_library_unreadable" }
    private val mutable = MutableStateFlow(loaded.getOrDefault(MusicLibrary()))
    val state = mutable.asStateFlow()
    private fun read(): MusicLibrary {
        val f = File(root, "library.json")
        if (!f.exists()) return MusicLibrary()
        check(f.length() <= 32L * 1024 * 1024) { "music_library_too_large" }
        return musicJson.decodeFromString<MusicLibrary>(f.readText()).also { s ->
            check(s.schema == 1 && s.tracks.size <= 10000 && s.playlists.size <= 500) { "music_library_invalid" }
            check(s.tracks.all { it.id.matches(Regex("[a-f0-9]{64}")) && it.extension.matches(Regex("[a-z0-9]{1,8}")) }) { "music_library_invalid" }
            check(s.tracks.map { it.id }.distinct().size == s.tracks.size) { "music_library_invalid" }
            check(s.playlists.all { it.id.matches(Regex("[a-f0-9-]{36}")) }) { "music_library_invalid" }
            check(s.tracks.all { it.revision > 0 && (it.kind != MusicKind.VOICE ||
                (it.voiceSourceKey?.matches(Regex("[a-f0-9]{64}")) == true &&
                    it.contentSha256?.matches(Regex("[a-f0-9]{64}")) == true)) }) { "music_library_invalid" }
            check(s.playlists.filter { it.kind == MusicKind.VOICE }.all { p -> p.creatorId == "human" &&
                p.tracks.all { id -> s.tracks.any { it.id == id && it.kind == MusicKind.VOICE } } }) { "music_library_invalid" }
        }
    }
    @Synchronized private fun update(block: (MusicLibrary) -> MusicLibrary): MusicLibrary {
        check(loadError == null) { "music_library_unreadable" }
        val next = block(mutable.value)
        val bytes = musicJson.encodeToString(next).toByteArray()
        check(bytes.size <= 32L * 1024 * 1024) { "music_library_too_large" }
        check(root.isDirectory || root.mkdirs())
        val temp = File(root, "library.tmp")
        try {
            FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            Files.move(temp.toPath(), File(root, "library.json").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
        mutable.value = next
        return next
    }
    fun track(id: String) = state.value.tracks.firstOrNull { it.id == id } ?: error("music_track_missing")
    fun audio(track: MusicTrack): File {
        require(track.id.matches(Regex("[a-f0-9]{64}")) && track.extension.matches(Regex("[a-z0-9]{1,8}")))
        return File(root, "audio/${track.id}.${track.extension}")
    }
    fun cover(track: MusicTrack) = File(root, "art/${track.id}.jpg")
    fun add(track: MusicTrack): Boolean {
        require(track.id.matches(Regex("[a-f0-9]{64}")) && track.extension.matches(Regex("[a-z0-9]{1,8}")))
        require(track.revision > 0 && (track.kind != MusicKind.VOICE ||
            (track.voiceSourceKey?.matches(Regex("[a-f0-9]{64}")) == true &&
                track.contentSha256?.matches(Regex("[a-f0-9]{64}")) == true))) { "music_library_invalid" }
        var added = false
        update { if (it.tracks.any { t -> t.id == track.id }) it else {
            check(it.tracks.size < 10000) { "music_library_full" }; added = true; it.copy(tracks = it.tracks + track)
        } }
        return added
    }
    fun metadata(id: String, title: String, artist: String, album: String) = update { s ->
        check(track(id).kind == MusicKind.MUSIC) { "music_track_kind_mismatch" }
        s.copy(tracks = s.tracks.map { if(it.id == id) it.copy(title = label(title), artist = label(artist), album = album.take(300)) else it })
    }
    fun reorderCategories(names: List<String>) = update { s ->
        require(names.size == s.categories.size && names.toSet() == s.categories.toSet()); s.copy(categories = names)
    }
    fun playlistCover(id: String) = update { s ->
        check(s.playlists.any { it.id == id }); s.copy(playlists = s.playlists.map { if(it.id == id) it.copy(cover = true, revision = it.revision + 1) else it })
    }
    fun playlistCoverFile(id: String): File { require(id.matches(Regex("[a-f0-9-]{36}"))); return File(root, "art/playlist-$id.jpg") }
    fun selectedBy(name: String, actorId: String) = update { it.copy(selectedBy = name, selectedById = actorId) }
    fun favorite(id: String) = update {
        check(track(id).kind == MusicKind.MUSIC) { "music_track_kind_mismatch" }
        it.copy(tracks = it.tracks.map { t -> if(t.id == id) t.copy(favorite = !t.favorite) else t })
    }
    fun lyrics(id: String, text: String) = update {
        require(text.length <= 200000) { "music_lyrics_too_large" }
        check(track(id).kind == MusicKind.MUSIC) { "music_track_kind_mismatch" }
        it.copy(tracks = it.tracks.map { t -> if(t.id == id) t.copy(lyrics = text) else t })
    }
    fun category(name: String, replacement: String? = null) = update { s ->
        val value = label(name).also { require(',' !in it && '，' !in it) { "music_category_invalid" } }
        if (replacement == null) s.copy(categories = (s.categories + value).distinct()) else {
            val new = label(replacement)
            s.copy(categories = (s.categories.filterNot { it == value } + new).distinct(),
                playlists = s.playlists.map { if(it.kind == MusicKind.MUSIC && value in it.categories) it.copy(category = if(it.category == value) new else it.category, categories = it.categories.map { c -> if(c == value) new else c }.distinct(), revision = it.revision + 1) else it })
        }
    }
    fun playlist(name: String, category: String, creatorId: String, creatorName: String,
                 ids: List<String>, id: String? = null, expected: Int? = null, description: String? = null): MusicPlaylist {
        var result: MusicPlaylist? = null
        update { s ->
            require(ids.size <= 2000 && ids.all { key -> s.tracks.any { it.id == key && it.kind == MusicKind.MUSIC } }) { "music_track_missing" }
            val old = id?.let { key -> s.playlists.firstOrNull { it.id == key } ?: error("music_playlist_missing") }
            check(old == null || old.kind == MusicKind.MUSIC) { "music_playlist_kind_mismatch" }
            check(old == null || expected == old.revision) { "music_revision_conflict" }
            check(creatorId == "human" || old == null || old.creatorId == creatorId) { "music_playlist_owner_conflict" }
            check(old != null || s.playlists.size < 500) { "music_playlists_full" }
            val cats = category.split(',', '，').map { label(it) }.distinct().also { require(it.size <= 10) }
            val cat = cats.first()
            val p = (old ?: MusicPlaylist(name = label(name), creatorId = creatorId, creatorName = label(creatorName)))
                .copy(name = label(name), category = cat, categories = cats, description = (description ?: old?.description ?: "").also { require(it.length <= 2000) }, tracks = ids.distinct(), revision = (old?.revision ?: 0) + 1)
            result = p
            s.copy(playlists = s.playlists.filterNot { it.id == p.id } + p, categories = (s.categories + cats).distinct())
        }
        return result!!
    }
    fun deletePlaylist(id: String, actor: String, expected: Int) = update { s ->
        val p = s.playlists.firstOrNull { it.id == id } ?: error("music_playlist_missing")
        check(p.kind == MusicKind.MUSIC) { "music_playlist_kind_mismatch" }
        check(p.revision == expected) { "music_revision_conflict" }
        check(actor == "human" || actor == p.creatorId) { "music_playlist_owner_conflict" }
        s.copy(playlists = s.playlists.filterNot { it.id == id }) // Audio files remain in the library.
    }
    /** Human-only voice collections. They never add categories or entries to ordinary music playlists. */
    fun voicePlaylist(name: String, id: String? = null, expected: Int? = null): MusicPlaylist {
        var result: MusicPlaylist? = null
        update { s ->
            val old = id?.let { key -> s.playlists.firstOrNull { it.id == key } ?: error("music_playlist_missing") }
            check(old == null || (old.kind == MusicKind.VOICE && old.creatorId == "human")) { "music_playlist_kind_mismatch" }
            check(old == null || old.revision == expected) { "music_revision_conflict" }
            check(old != null || s.playlists.size < 500) { "music_playlists_full" }
            val next = (old ?: MusicPlaylist(name = label(name), kind = MusicKind.VOICE))
                .copy(name = label(name), revision = (old?.revision ?: 0) + 1)
            result = next
            s.copy(playlists = s.playlists.filterNot { it.id == next.id } + next)
        }
        return result!!
    }
    fun renameVoice(id: String, title: String, expected: Int): MusicTrack {
        var result: MusicTrack? = null
        update { s ->
            val old = track(id)
            check(old.kind == MusicKind.VOICE) { "music_track_kind_mismatch" }
            check(old.revision == expected) { "music_revision_conflict" }
            val next = old.copy(title = label(title), revision = old.revision + 1)
            result = next
            s.copy(tracks = s.tracks.map { if(it.id == id) next else it })
        }
        return result!!
    }
    /** Move to exactly one voice playlist (or none), preserving unrelated music and all audio files. */
    fun moveVoice(id: String, playlistId: String?, expected: Int): MusicTrack {
        var result: MusicTrack? = null
        update { s ->
            val old = track(id)
            check(old.kind == MusicKind.VOICE) { "music_track_kind_mismatch" }
            check(old.revision == expected) { "music_revision_conflict" }
            val target = playlistId?.let { key -> s.playlists.firstOrNull { it.id == key } ?: error("music_playlist_missing") }
            check(target == null || (target.kind == MusicKind.VOICE && target.creatorId == "human")) { "music_playlist_kind_mismatch" }
            check(target == null || id in target.tracks || target.tracks.size < 2000) { "music_playlist_full" }
            val playlists = s.playlists.map { p ->
                if(p.kind != MusicKind.VOICE) p else {
                    val ids = p.tracks.filterNot { it == id } + if(p.id == playlistId) listOf(id) else emptyList()
                    if(ids == p.tracks) p else p.copy(tracks = ids, revision = p.revision + 1)
                }
            }
            val next = if(playlists == s.playlists) old else old.copy(revision = old.revision + 1)
            result = next
            s.copy(tracks = s.tracks.map { if(it.id == id) next else it }, playlists = playlists)
        }
        return result!!
    }
    fun deleteVoicePlaylist(id: String, expected: Int) = update { s ->
        val p = s.playlists.firstOrNull { it.id == id } ?: error("music_playlist_missing")
        check(p.kind == MusicKind.VOICE && p.creatorId == "human") { "music_playlist_kind_mismatch" }
        check(p.revision == expected) { "music_revision_conflict" }
        s.copy(playlists = s.playlists.filterNot { it.id == id },
            tracks = s.tracks.map { if(it.id in p.tracks) it.copy(revision = it.revision + 1) else it })
    }
    /** Human UI only. Commit references first; delete only the app's imported copies. */
    @Synchronized fun deleteTrack(id: String, expected: Int? = null): Boolean {
        val track = track(id)
        check(expected == null || track.revision == expected) { "music_revision_conflict" }
        val audio = audio(track)
        val art = cover(track)
        update { s ->
            val next = s.copy(tracks = s.tracks.filterNot { it.id == id },
                playlists = s.playlists.map { p -> if(id in p.tracks)
                    p.copy(tracks = p.tracks.filterNot { it == id }, revision = p.revision + 1) else p })
            next.withValidQueue(s.queue, s.current, s.position)
        }
        // Import commits hold this same monitor, so a concurrent reimport cannot lose its new copy.
        return listOf(audio, art).map { !it.exists() || it.delete() }.all { it }
    }
    fun appearance(transform: (MusicAppearance) -> MusicAppearance) = update { s ->
        val a = transform(s.appearance)
        require(a.style in setOf("galaxy", "mist") && a.opacity.isFinite() && a.lyricOpacity.isFinite() && a.lyricSize.isFinite() && a.x.isFinite() && a.y.isFinite())
        require(a.mode in setOf("expanded", "mini", "lyrics", "hidden"))
        s.copy(appearance = a.copy(opacity = a.opacity.coerceIn(.15f, 1f), lyricOpacity = a.lyricOpacity.coerceIn(0f, 1f),
            lyricSize = a.lyricSize.coerceIn(14f, 32f), x = a.x.coerceIn(0f, 1f), y = a.y.coerceIn(0f, 1f)))
    }
    fun checkpoint(queue: List<String>, current: Int, position: Long, repeat: String, selectedBy: String) = update {
        // A queued service checkpoint may predate a deletion. Never restore a removed ID.
        it.withValidQueue(queue, current, position).copy(repeat = repeat, selectedBy = selectedBy)
    }
    companion object { fun label(value: String): String = value.trim().also { require(it.isNotEmpty() && it.length <= 120) { "music_label_invalid" } } }
}

private fun MusicLibrary.withValidQueue(ids: List<String>, index: Int, seek: Long): MusicLibrary {
    val available = tracks.map { it.id }.toSet()
    val kept = ids.withIndex().filter { it.value in available }
    val currentKept = kept.indexOfFirst { it.index == index }
    val nextIndex = if(currentKept >= 0) currentKept else kept.count { it.index < index }.coerceAtMost((kept.size - 1).coerceAtLeast(0))
    return copy(queue = kept.map { it.value }, current = nextIndex,
        position = if(currentKept >= 0) seek.coerceAtLeast(0) else 0)
}

internal data class LyricLine(val time: Long, val text: String)
internal fun parseLrc(text: String): List<LyricLine> {
    val stamp = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")
    val offset = Regex("\\[offset:([+-]?\\d+)]", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.toLongOrNull()?.coerceIn(-60000, 60000) ?: 0
    return text.lineSequence().flatMap { row ->
        val words = row.replace(stamp, "").trim()
        stamp.findAll(row).mapNotNull { m ->
            val seconds = m.groupValues[2].toLong()
            if (seconds >= 60) null else LyricLine((m.groupValues[1].toLong() * 60000 + seconds * 1000 +
                m.groupValues[3].padEnd(3, '0').toLong() + offset).coerceAtLeast(0), words)
        }
    }.sortedBy { it.time }.take(10000).toList()
}
