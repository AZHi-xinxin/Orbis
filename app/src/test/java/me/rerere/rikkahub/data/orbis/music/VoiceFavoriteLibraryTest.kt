package me.rerere.rikkahub.data.orbis.music

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VoiceFavoriteLibraryTest {
    @get:Rule val temp = TemporaryFolder()
    private fun key(n: Int) = n.toString(16).padStart(64, '0')
    private fun voice(n: Int = 1) = MusicTrack(voiceFavoriteId(key(n)), "语音 $n", extension = "wav",
        kind = MusicKind.VOICE, voiceSourceKey = key(n), contentSha256 = key(99))
    private fun repository() = MusicRepository(temp.newFolder())

    @Test fun oldSchemaWithoutKindStillLoadsAsOrdinaryMusic() {
        val root = temp.newFolder()
        File(root, "library.json").writeText("""{"schema":1,"tracks":[{"id":"${key(1)}","title":"旧音乐"}],"playlists":[{"id":"00000000-0000-0000-0000-000000000001","name":"旧歌单","tracks":["${key(1)}"]}]}""")
        val state = MusicRepository(root).state.value
        assertEquals(MusicKind.MUSIC, state.tracks.single().kind)
        assertEquals(MusicKind.MUSIC, state.playlists.single().kind)
        assertEquals(1, state.tracks.single().revision)
    }
    @Test fun voicePlaylistsMoveAtomicallyAndNeverMixWithOrdinaryMusic() {
        val r = repository(); val t = voice(); r.add(t)
        val music = MusicTrack(key(7), "音乐"); r.add(music)
        val normal = r.playlist("音乐歌单", "音乐分类", "human", "我", listOf(music.id))
        val a = r.voicePlaylist("A"); val b = r.voicePlaylist("B")
        val first = r.moveVoice(t.id, a.id, t.revision)
        val second = r.moveVoice(t.id, b.id, first.revision)
        assertTrue(r.state.value.playlists.first { it.id == a.id }.tracks.isEmpty())
        assertEquals(listOf(t.id), r.state.value.playlists.first { it.id == b.id }.tracks)
        assertEquals(normal, r.state.value.playlists.first { it.id == normal.id })
        assertEquals(listOf("音乐分类"), r.state.value.categories)
        assertThrows(IllegalStateException::class.java) { r.moveVoice(t.id, normal.id, second.revision) }
        assertThrows(IllegalArgumentException::class.java) { r.playlist("不得混入", "音乐", "human", "我", listOf(t.id)) }
        assertThrows(IllegalStateException::class.java) { r.moveVoice(music.id, a.id, music.revision) }
        val ungrouped = r.moveVoice(t.id, null, second.revision)
        assertTrue(r.state.value.playlists.filter { it.kind == MusicKind.VOICE }.all { it.tracks.isEmpty() })
        assertEquals(ungrouped, MusicRepository(r.root).track(t.id))
    }
    @Test fun staleRenameMoveAndDeleteCannotOverwriteNewerVoiceChanges() {
        val r = repository(); val t = voice(); r.add(t)
        val renamed = r.renameVoice(t.id, "新名字", t.revision)
        assertThrows(IllegalStateException::class.java) { r.renameVoice(t.id, "旧操作", t.revision) }
        assertThrows(IllegalStateException::class.java) { r.moveVoice(t.id, null, t.revision) }
        assertThrows(IllegalStateException::class.java) { r.deleteTrack(t.id, t.revision) }
        assertEquals(renamed, r.track(t.id))
    }
    @Test fun deletingVoicePlaylistKeepsAllCopiesAndReturnsItemsToUngrouped() {
        val r = repository(); val t = voice(); r.add(t)
        r.audio(t).also { it.parentFile!!.mkdirs(); it.writeText("independent audio") }
        val p = r.voicePlaylist("收藏歌单"); r.moveVoice(t.id, p.id, t.revision)
        val current = r.state.value.playlists.single()
        val renamed = r.voicePlaylist("重命名歌单", current.id, current.revision)
        assertThrows(IllegalStateException::class.java) { r.deleteVoicePlaylist(p.id, current.revision) }
        r.deleteVoicePlaylist(p.id, renamed.revision)
        assertEquals("independent audio", r.audio(t).readText()); assertTrue(r.state.value.playlists.isEmpty())
        assertEquals(1, MusicRepository(r.root).state.value.tracks.size)
    }
    @Test fun voiceDeletionRemovesOnlyOwnedCopyAndAllPlaylistAndQueueReferences() {
        val r = repository(); val first = voice(1); val second = voice(2); r.add(first); r.add(second)
        for(t in listOf(first, second)) r.audio(t).also { it.parentFile!!.mkdirs(); it.writeText(t.id) }
        val p = r.voicePlaylist("语音"); val moved = r.moveVoice(first.id, p.id, first.revision)
        r.checkpoint(listOf(first.id, second.id), 0, 900, "all", "我")
        assertTrue(r.deleteTrack(first.id, moved.revision))
        assertFalse(r.audio(first).exists()); assertTrue(r.audio(second).exists())
        assertTrue(r.state.value.playlists.single().tracks.isEmpty())
        assertEquals(listOf(second.id), r.state.value.queue); assertEquals(0L, r.state.value.position)
        r.checkpoint(listOf(first.id, second.id), 0, 900, "all", "我")
        assertEquals(listOf(second.id), MusicRepository(r.root).state.value.queue)
    }
    @Test fun ordinaryPlaylistMethodsCannotReadjustVoiceCollectionsOrMetadata() {
        val r = repository(); val t = voice(); r.add(t); val p = r.voicePlaylist("语音")
        assertThrows(IllegalStateException::class.java) { r.playlist("错误分类", "普通", "human", "我", emptyList(), p.id, p.revision) }
        assertThrows(IllegalStateException::class.java) { r.deletePlaylist(p.id, "human", p.revision) }
        assertThrows(IllegalStateException::class.java) { r.favorite(t.id) }
        assertThrows(IllegalStateException::class.java) { r.metadata(t.id, "覆盖", "歌手", "专辑") }
        assertThrows(IllegalStateException::class.java) { r.lyrics(t.id, "转写不能写入歌曲歌词") }
        assertEquals(t, r.track(t.id)); assertEquals(p, r.state.value.playlists.single())
    }
    @Test fun failedRenameCommitKeepsLiveAndSavedVoiceRecord() {
        val r = repository(); val t = voice(); r.add(t)
        val file = File(r.root, "library.json"); assertTrue(file.delete()); assertTrue(file.mkdir())
        File(file, "block").writeText("keep")
        assertThrows(Exception::class.java) { r.renameVoice(t.id, "不能保存", t.revision) }
        assertEquals(t, r.track(t.id)); assertEquals("keep", File(file, "block").readText())
    }
}
