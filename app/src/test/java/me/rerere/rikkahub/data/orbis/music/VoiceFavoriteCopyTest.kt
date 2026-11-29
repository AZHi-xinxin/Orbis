package me.rerere.rikkahub.data.orbis.music

import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest

class VoiceFavoriteCopyTest {
    @get:Rule val temp = TemporaryFolder()
    private fun key(n: Int = 1) = n.toString(16).padStart(64, '0')
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun source(root: File, name: String = "note.wav", bytes: ByteArray = "original audio bytes".toByteArray()) =
        File(root, name).also { it.writeBytes(bytes) }
    private fun save(copy: VoiceFavoriteCopy, source: File, sourceKey: String = key(), title: String = "语音条") =
        copy.save(source.toURI().toString(), sourceKey, title, inspectDuration = { 1200L })

    @Test fun independentCopySurvivesOriginalAndCacheDeletionAndRepositoryReopen() {
        val uploads = temp.newFolder("upload"); val cache = temp.newFolder("cache")
        val audio = source(uploads); val bytes = audio.readBytes()
        val store = MusicRepository(temp.newFolder("music")); val copy = VoiceFavoriteCopy(uploads, store)
        val result = save(copy, audio)
        assertTrue(result.added); assertEquals(MusicKind.VOICE, result.track.kind)
        assertEquals(digest(bytes), result.track.contentSha256)
        assertNotEquals(audio.canonicalPath, store.audio(result.track).canonicalPath)
        source(cache, "temporary.wav"); assertTrue(cache.deleteRecursively()); assertTrue(audio.delete())
        val reopened = MusicRepository(store.root)
        assertEquals(result.track, reopened.track(result.track.id))
        assertArrayEquals(bytes, reopened.audio(result.track).readBytes())
    }
    @Test fun repeatedFavoriteKeepsRenameAndPlaylistEvenWhenOriginalWasDeleted() {
        val uploads = temp.newFolder(); val audio = source(uploads); val store = MusicRepository(temp.newFolder())
        val copy = VoiceFavoriteCopy(uploads, store); val first = save(copy, audio)
        val renamed = store.renameVoice(first.track.id, "晚安", first.track.revision)
        val playlist = store.voicePlaylist("想听的声音")
        val moved = store.moveVoice(first.track.id, playlist.id, renamed.revision)
        assertTrue(audio.delete())
        val again = save(copy, audio, title = "不要覆盖这个名称")
        assertFalse(again.added); assertEquals(moved, again.track)
        assertEquals(listOf(first.track.id), store.state.value.playlists.single().tracks)
        assertEquals(1, store.state.value.tracks.size)
    }
    @Test fun identicalBytesInOrdinaryMusicAndDifferentVoiceSourcesStayIndependent() {
        val uploads = temp.newFolder(); val audio = source(uploads); val store = MusicRepository(temp.newFolder())
        val ordinary = MusicTrack(digest(audio.readBytes()), "普通音乐", extension = "wav")
        store.audio(ordinary).also { it.parentFile!!.mkdirs(); it.writeBytes(audio.readBytes()) }; store.add(ordinary)
        val copy = VoiceFavoriteCopy(uploads, store); val a = save(copy, audio); val b = save(copy, audio, key(2))
        assertEquals(3, store.state.value.tracks.size)
        assertNotEquals(a.track.id, b.track.id); assertNotEquals(ordinary.id, a.track.id)
        val exported = temp.newFile("downloaded.mp3").also { it.writeText("independent exported download") }
        assertTrue(store.deleteTrack(a.track.id, a.track.revision))
        assertTrue(audio.isFile); assertTrue(store.audio(b.track).isFile); assertTrue(store.audio(ordinary).isFile)
        assertEquals("independent exported download", exported.readText())
    }
    @Test fun remoteContentAndUnrelatedFileUrlsAreRejectedWithoutAnyCopy() {
        val uploads = temp.newFolder(); val outside = source(temp.newFolder()); val store = MusicRepository(temp.newFolder())
        val copy = VoiceFavoriteCopy(uploads, store)
        for(url in listOf("https://example.com/audio.wav", "content://media/audio/1", outside.toURI().toString(),
            "file://localhost${outside.path}", source(uploads).toURI().toString()+"?ignored=true")) {
            assertThrows(Exception::class.java) { copy.save(url, key(), "语音", { error("must not inspect") }) }
        }
        assertTrue(store.state.value.tracks.isEmpty()); assertFalse(File(store.root, "audio").exists())
    }
    @Test fun traversalAndSymlinkSourcesAreRejectedIncludingLinksInsideUploads() {
        val uploads = temp.newFolder(); val outside = source(temp.newFolder()); val inside = source(uploads)
        val externalLink = File(uploads, "linked.wav"); Files.createSymbolicLink(externalLink.toPath(), outside.toPath())
        val internalLink = File(uploads, "internal.wav"); Files.createSymbolicLink(internalLink.toPath(), inside.toPath())
        for(file in listOf(externalLink, internalLink, File(uploads, "../"+outside.name))) {
            assertThrows(Exception::class.java) { ownedVoiceSource(uploads, file.toURI().toString()) }
        }
    }
    @Test fun sourceSizeAndAudioValidationFailureLeaveNoFavoriteOrOwnedAudio() {
        val uploads = temp.newFolder(); val store = MusicRepository(temp.newFolder()); val copy = VoiceFavoriteCopy(uploads, store)
        val large = source(uploads)
        RandomAccessFile(large, "rw").use { it.setLength(VOICE_FAVORITE_MAX_BYTES + 1) }
        assertThrows(Exception::class.java) { save(copy, large) }
        large.writeBytes(byteArrayOf(1, 2, 3))
        assertThrows(Exception::class.java) { copy.save(large.toURI().toString(), key(), "语音", { 0L }) }
        assertTrue(store.state.value.tracks.isEmpty())
        assertTrue(File(store.root, "audio").listFiles().orEmpty().isEmpty())
        assertArrayEquals(byteArrayOf(1, 2, 3), large.readBytes())
    }
    @Test fun cancellationDuringCopyPropagatesAndRemovesOnlyItsTemporaryFile() {
        val uploads = temp.newFolder(); val audio = source(uploads, bytes = ByteArray(200_000) { 9 })
        val store = MusicRepository(temp.newFolder()); var checks = 0
        assertThrows(CancellationException::class.java) {
            VoiceFavoriteCopy(uploads, store).save(audio.toURI().toString(), key(), "语音", { 2000L }) {
                if(++checks == 3) throw CancellationException("synthetic cancellation")
            }
        }
        assertEquals(200_000L, audio.length()); assertTrue(store.state.value.tracks.isEmpty())
        assertTrue(File(store.root, "audio").listFiles().orEmpty().isEmpty())
    }
    @Test fun failedIndexCommitPreservesOriginalAndRemovesUncommittedCopy() {
        val uploads = temp.newFolder(); val audio = source(uploads); val store = MusicRepository(temp.newFolder())
        val blocked = File(store.root, "library.json").also { it.mkdir() }; File(blocked, "keep").writeText("block replacement")
        assertThrows(Exception::class.java) { save(VoiceFavoriteCopy(uploads, store), audio) }
        assertTrue(audio.isFile); assertTrue(store.state.value.tracks.isEmpty())
        assertTrue(File(store.root, "audio").listFiles().orEmpty().isEmpty())
        assertEquals("block replacement", File(blocked, "keep").readText())
    }
    @Test fun exactOrphanCopyCanBeCommittedButUnrelatedExistingBytesAreNeverOverwritten() {
        val uploads = temp.newFolder(); val audio = source(uploads); val store = MusicRepository(temp.newFolder())
        val orphan = File(store.root, "audio/${voiceFavoriteId(key())}.wav").also { it.parentFile!!.mkdirs(); it.writeBytes(audio.readBytes()) }
        assertTrue(save(VoiceFavoriteCopy(uploads, store), audio).added)
        assertArrayEquals(audio.readBytes(), orphan.readBytes())
        val unknown = File(store.root, "audio/${voiceFavoriteId(key(2))}.wav").also { it.writeText("unrelated") }
        assertThrows(Exception::class.java) { save(VoiceFavoriteCopy(uploads, store), audio, key(2)) }
        assertEquals("unrelated", unknown.readText()); assertEquals(1, store.state.value.tracks.size)
    }
    @Test fun symlinkedDestinationDirectoryCannotWriteOutsideTheLibrary() {
        val uploads = temp.newFolder(); val audio = source(uploads); val store = MusicRepository(temp.newFolder())
        val outside = temp.newFolder(); Files.createSymbolicLink(File(store.root, "audio").toPath(), outside.toPath())
        assertThrows(Exception::class.java) { save(VoiceFavoriteCopy(uploads, store), audio) }
        assertTrue(outside.listFiles().orEmpty().isEmpty()); assertTrue(audio.isFile)
    }
    @Test fun failedCopyAfterCancellationDoesNotReplaceExistingFavorites() {
        val uploads = temp.newFolder(); val audio = source(uploads); val store = MusicRepository(temp.newFolder())
        val copy = VoiceFavoriteCopy(uploads, store); val first = save(copy, audio)
        val before = File(store.root, "library.json").readBytes()
        assertThrows(CancellationException::class.java) { copy.save(audio.toURI().toString(), key(2), "新语音", { 1000L }) { throw CancellationException() } }
        assertArrayEquals(before, File(store.root, "library.json").readBytes()); assertTrue(store.audio(first.track).isFile)
    }
    @Test fun trustedRootParentAliasAndCanonicalPathBothWorkButUnlistedAliasesDoNot() {
        val real = temp.newFolder("real-app"); val uploads = File(real, "files/upload").also { it.mkdirs() }
        val alias = File(temp.root, "trusted-app-alias"); Files.createSymbolicLink(alias.toPath(), real.toPath())
        val trustedUpload = File(alias, "files/upload"); val audio = source(uploads)
        assertEquals(audio.canonicalFile, ownedVoiceSource(trustedUpload, audio.toURI().toString()))
        assertEquals(audio.canonicalFile, ownedVoiceSource(trustedUpload, File(trustedUpload, audio.name).toURI().toString()))
        val unrelatedAlias = File(temp.root, "unlisted-alias"); Files.createSymbolicLink(unrelatedAlias.toPath(), real.toPath())
        assertThrows(Exception::class.java) {
            ownedVoiceSource(trustedUpload, File(unrelatedAlias, "files/upload/${audio.name}").toURI().toString())
        }
    }
    @Test fun onlyExactAndroidUserZeroUploadRootHasThePlatformAlias() {
        assertEquals("/data/data/org.example/files/upload", androidVoiceUploadAlias("/data/user/0/org.example/files/upload"))
        assertEquals("/data/user/0/org.example/files/upload", androidVoiceUploadAlias("/data/data/org.example/files/upload"))
        assertNull(androidVoiceUploadAlias("/data/user/10/org.example/files/upload"))
        assertNull(androidVoiceUploadAlias("/data/user/0/org.example/files/upload/subdir"))
        assertNull(androidVoiceUploadAlias("/tmp/org.example/files/upload"))
    }

}
