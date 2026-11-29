package me.rerere.rikkahub.data.orbis.music

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The opt-in music tool keeps its existing music catalogue; voice collections are human UI data. */
internal fun MusicLibrary.toolTracks(): List<MusicTrack> = tracks.filter { it.kind == MusicKind.MUSIC }
internal fun MusicLibrary.toolPlaylists(): List<MusicPlaylist> = playlists.filter { it.kind == MusicKind.MUSIC }
internal fun MusicRepository.toolTrack(id: String): MusicTrack = track(id).also {
    check(it.kind == MusicKind.MUSIC) { "music_track_missing" }
}

/** Keep the established wire shape; internal copy identities and hashes never enter model context. */
internal fun musicToolTrack(track: MusicTrack): JsonObject {
    require(track.kind == MusicKind.MUSIC) { "music_track_missing" }
    return buildJsonObject {
        put("id", track.id); put("title", track.title); put("artist", track.artist); put("album", track.album)
        put("durationMs", track.durationMs); put("extension", track.extension); put("cover", track.cover)
        put("lyrics", ""); put("favorite", track.favorite)
    }
}
