package me.rerere.rikkahub.data.orbis.music

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class MusicToolProjectionTest {
    private val song = MusicTrack("a".repeat(64), "Song", lyrics = "stored lyrics")
    private val voice = MusicTrack("b".repeat(64), "Personal voice", kind = MusicKind.VOICE,
        voiceSourceKey = "c".repeat(64), contentSha256 = "d".repeat(64))

    @Test fun voiceCollectionDoesNotExpandTheMusicToolCatalogue() {
        val musicPlaylist = MusicPlaylist(name = "Music", tracks = listOf(song.id))
        val voicePlaylist = MusicPlaylist(name = "Voice", tracks = listOf(voice.id), kind = MusicKind.VOICE)
        val library = MusicLibrary(tracks = listOf(song, voice), playlists = listOf(musicPlaylist, voicePlaylist))
        assertEquals(listOf(song), library.toolTracks())
        assertEquals(listOf(musicPlaylist), library.toolPlaylists())
        assertThrows(IllegalArgumentException::class.java) { musicToolTrack(voice) }
    }

    @Test fun musicProjectionRetainsTheOldShapeAndOmitsPrivateCopyFields() {
        val projected = musicToolTrack(song)
        assertEquals(setOf("id", "title", "artist", "album", "durationMs", "extension", "cover", "lyrics", "favorite"), projected.keys)
        assertEquals("\"\"", projected["lyrics"].toString())
        assertFalse(projected.toString().contains("stored lyrics"))
        assertFalse(projected.containsKey("voiceSourceKey"))
        assertFalse(projected.containsKey("contentSha256"))
    }

    @Test fun knowingAVoiceIdDoesNotBypassTheCatalogueBoundary() {
        val root = Files.createTempDirectory("music-tool-projection").toFile()
        try {
            val store = MusicRepository(root)
            store.add(song); store.add(voice)
            assertEquals(song, store.toolTrack(song.id))
            assertThrows(IllegalStateException::class.java) { store.toolTrack(voice.id) }
        } finally { root.deleteRecursively() }
    }
}
