package me.rerere.rikkahub.data.orbis.spaces

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.PhotoWallChatVideos
import me.rerere.rikkahub.data.ai.tools.chatVideoCode
import me.rerere.rikkahub.data.ai.tools.createOrbisCompanionSpaceTools
import me.rerere.rikkahub.data.model.ChatVideoAttachmentMeta
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.withChatVideoMeta
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid

class CompanionSpaceVideoTest {
    @get:Rule val temp = TemporaryFolder()
    private val owner = "1c66025d-e84f-4c0e-9f08-b2ca044be81a"

    private fun store(root: File = File(temp.root, "live")) =
        OrbisCompanionSpacesStore(File(root, "orbis-companion-spaces/$owner"))

    private fun fakeJpeg(tag: Int = 1): ByteArray =
        byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), tag.toByte(), 0xff.toByte(), 0xd9.toByte())

    private fun fakeMp4(tag: Int = 1): ByteArray =
        byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '2'.code.toByte(), tag.toByte(), 0x01, 0x02, 0x03)

    private fun fakeMov(tag: Int = 2): ByteArray =
        byteArrayOf(0x00, 0x00, 0x00, 0x14, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'q'.code.toByte(), 't'.code.toByte(), ' '.code.toByte(), ' '.code.toByte(), tag.toByte())

    private fun fakeWebm(tag: Int = 3): ByteArray =
        byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte(), 0x01, 0x02, tag.toByte(), 0x04)

    @Test fun videoMimeSniffingAndBoundsEnforcedStrictly() {
        assertEquals("video/mp4", spaceVideoMime(fakeMp4()))
        assertEquals("video/quicktime", spaceVideoMime(fakeMov()))
        assertEquals("video/webm", spaceVideoMime(fakeWebm()))
        assertNull(spaceVideoMime(fakeJpeg()))
        assertNull(spaceVideoMime("plain text".toByteArray()))

        val repo = store()
        assertThrows(IllegalArgumentException::class.java) {
            repo.addVideoPhoto(fakeJpeg(), fakeMp4(), "video/mp4", 90_001L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            repo.addVideoPhoto(fakeJpeg(), fakeMp4(), "video/mp4", 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            repo.addVideoPhoto(fakeJpeg(), fakeJpeg(), "video/mp4", 5_000L)
        }
        assertTrue(repo.snapshot().photos.isEmpty())
        assertTrue(repo.snapshot().media.isEmpty())
    }

    @Test fun humanVideoImportStoresPosterAndClipAndDeletePrunesBoth() {
        val repo = store()
        val photo = repo.addVideoPhoto(
            posterBytes = fakeJpeg(7),
            videoBytes = fakeMp4(7),
            videoMime = "video/mp4",
            durationMs = 15_000L,
            note = "海边落日",
        )
        assertTrue(photo.isVideo)
        assertEquals(15_000L, photo.videoDurationMs)
        assertNotNull(photo.videoMediaId)
        assertEquals("0:15", formatSpaceVideoDuration(photo.videoDurationMs))

        val posterFile = repo.mediaFile(photo.mediaId)
        val videoFile = repo.mediaFile(photo.videoMediaId!!)
        assertTrue(posterFile.name.endsWith(".image") && posterFile.isFile)
        assertTrue(videoFile.name.endsWith(".video") && videoFile.isFile)
        assertArrayEquals(fakeJpeg(7), repo.imageBytes(photo.mediaId).second)
        assertArrayEquals(fakeMp4(7), repo.videoBytes(photo.videoMediaId!!).second)

        // Album cover rejects .video IDs but accepts the poster .image ID.
        val album = repo.createAlbum("视频回忆")
        assertThrows(IllegalArgumentException::class.java) {
            repo.updateAlbum(album.id, coverMediaId = photo.videoMediaId)
        }
        assertEquals(photo.mediaId, repo.updateAlbum(album.id, coverMediaId = photo.mediaId).coverMediaId)

        // Deleting photo and clearing album cover prunes both .image and .video files.
        repo.updateAlbum(album.id, clearCover = true)
        repo.deletePhoto(photo.id)
        assertTrue(repo.snapshot().photos.isEmpty())
        assertTrue(repo.snapshot().media.isEmpty())
        assertFalse(posterFile.exists())
        assertFalse(videoFile.exists())
    }

    @Test fun aiVideoSaveIsBlockedByDefaultAndWorksWithDedupWhenOptedIn() = runBlocking {
        val repo = store()
        assertFalse(repo.snapshot().allowAiVideoSave)

        val ownerUuid = Uuid.parse(owner)
        val convId = Uuid.random()
        val msgId = Uuid.random()
        val videoUrl = "file:///data/user/0/org.orbis.agent/files/upload/clip.mp4"
        val conv = Conversation(
            id = convId,
            assistantId = ownerUuid,
            messageNodes = listOf(
                me.rerere.rikkahub.data.model.MessageNode(
                    messages = listOf(
                        UIMessage(
                            id = msgId,
                            role = MessageRole.USER,
                            parts = listOf(UIMessagePart.Video(url = videoUrl)),
                        )
                    )
                )
            ),
        )
        val code = chatVideoCode(ownerUuid, convId, msgId, videoUrl)
        val chatVideos = PhotoWallChatVideos.capture(
            current = conv,
            read = { conv },
            load = {
                SpaceImportedVideo(
                    posterJpegBytes = fakeJpeg(9),
                    videoBytes = fakeMp4(9),
                    mime = "video/mp4",
                    durationMs = 12_000L,
                )
            },
        )
        val tool = createOrbisCompanionSpaceTools(chatVideos = chatVideos) { repo }.single { it.name == "orbis_photo_wall" }

        // 1. chat_videos shows allow_ai_video_save=false
        val listRaw = (tool.execute(buildJsonObject { put("action", "chat_videos") }).first() as UIMessagePart.Text).text
        val listJson = Json.parseToJsonElement(listRaw).jsonObject
        assertTrue(listJson.getValue("ok").jsonPrimitive.boolean)
        assertFalse(listJson.getValue("allow_ai_video_save").jsonPrimitive.boolean)
        assertEquals(code, listJson.getValue("items").jsonArray.single().jsonObject.getValue("video_code").jsonPrimitive.content)

        // 2. save_video fails closed while disabled
        val deniedRaw = (tool.execute(buildJsonObject {
            put("action", "save_video")
            put("video_code", code)
            put("text", "晚风")
        }).first() as UIMessagePart.Text).text
        val deniedJson = Json.parseToJsonElement(deniedRaw).jsonObject
        assertFalse(deniedJson.getValue("ok").jsonPrimitive.boolean)
        assertTrue(deniedJson.getValue("message").jsonPrimitive.content.contains("允许 AI 存入短视频"))
        assertTrue(repo.snapshot().photos.isEmpty())

        // 3. Human opts in -> save_video succeeds and deduplicates repeat save
        repo.setAllowAiVideoSave(true)
        val savedRaw = (tool.execute(buildJsonObject {
            put("action", "save_video")
            put("video_code", code)
            put("text", "晚风")
        }).first() as UIMessagePart.Text).text
        val savedJson = Json.parseToJsonElement(savedRaw).jsonObject
        assertTrue(savedJson.getValue("ok").jsonPrimitive.boolean)
        assertFalse(savedJson.getValue("already_saved").jsonPrimitive.boolean)
        assertEquals("video", savedJson.getValue("media_type").jsonPrimitive.content)
        assertEquals(12_000L, savedJson.getValue("duration_ms").jsonPrimitive.long)

        val dupRaw = (tool.execute(buildJsonObject {
            put("action", "save_video")
            put("video_code", code)
            put("text", "不要覆盖")
        }).first() as UIMessagePart.Text).text
        val dupJson = Json.parseToJsonElement(dupRaw).jsonObject
        assertTrue(dupJson.getValue("already_saved").jsonPrimitive.boolean)
        assertEquals("晚风", dupJson.getValue("note").jsonPrimitive.content)
        assertEquals(1, repo.snapshot().photos.size)

        // 4. photo_wall list & read return video metadata + poster frame
        val wallRaw = (tool.execute(buildJsonObject { put("action", "list") }).first() as UIMessagePart.Text).text
        val wallJson = Json.parseToJsonElement(wallRaw).jsonObject
        assertEquals(1, wallJson.getValue("video_count").jsonPrimitive.int)
        assertTrue(wallJson.getValue("allow_ai_video_save").jsonPrimitive.boolean)
        val row = wallJson.getValue("photos").jsonArray.single().jsonObject
        assertEquals("video", row.getValue("media_type").jsonPrimitive.content)
        assertEquals(12_000L, row.getValue("duration_ms").jsonPrimitive.long)

        val readParts = tool.execute(buildJsonObject { put("action", "read"); put("id", row.getValue("id").jsonPrimitive.content) })
        val readJson = Json.parseToJsonElement((readParts[0] as UIMessagePart.Text).text).jsonObject
        assertEquals("video", readJson.getValue("media_type").jsonPrimitive.content)
        assertTrue(readParts[1] is UIMessagePart.Image)
    }

    @Test fun backupStagesMergesVideosAndNeverSilentlyEnablesAiVideoSave() {
        val live = File(temp.root, "live")
        val incoming = File(temp.root, "incoming")
        val payload = File(temp.root, "payload")

        val oldRepo = store(live)
        assertFalse(oldRepo.snapshot().allowAiVideoSave)
        val oldPhoto = oldRepo.addPhoto(oldRepo.addMedia(fakeJpeg(1), "image/jpeg").id, "旧照片")

        val incRepo = store(incoming)
        incRepo.setAllowAiVideoSave(true)
        val incVideo = incRepo.addVideoPhoto(fakeJpeg(2), fakeWebm(2), "video/webm", 25_000L, "新视频")

        val staged = CompanionSpacesBackup.stageSnapshot(incoming, File(payload, "files"))
        assertEquals(3, staged.size) // index.json + .image + .video
        CompanionSpacesBackup.validateStaged(payload)

        CompanionSpacesBackup.prepareBeforeJournal(payload, live)
        val merged = store(File(payload, "files")).snapshot()
        assertEquals(setOf(oldPhoto.id, incVideo.id), merged.photos.map { it.id }.toSet())
        assertEquals(3, merged.media.size) // old image + new poster + new video
        // Live opt-in flag stays false; backup cannot silently grant AI write permission.
        assertFalse(merged.allowAiVideoSave)
        CompanionSpacesBackup.validateStaged(payload)
    }

    @Test fun trimmedChatVideoIsFlaggedUnsaveableAndRejectedBeforeLoad() = runBlocking {
        val repo = store()
        repo.setAllowAiVideoSave(true)
        val ownerUuid = Uuid.parse(owner)
        val convId = Uuid.random()
        val msgId = Uuid.random()
        val videoUrl = "file:///data/user/0/org.orbis.agent/files/upload/trimmed.mp4"
        val trimmedPart = UIMessagePart.Video(url = videoUrl).withChatVideoMeta(
            ChatVideoAttachmentMeta(
                videoRef = "vid_trim_1",
                durationMs = 20_000L,
                startMs = 2_000L,
                endMs = 10_000L,
            )
        )
        val conv = Conversation(
            id = convId,
            assistantId = ownerUuid,
            messageNodes = listOf(
                me.rerere.rikkahub.data.model.MessageNode(
                    messages = listOf(UIMessage(id = msgId, role = MessageRole.USER, parts = listOf(trimmedPart)))
                )
            ),
        )
        val code = chatVideoCode(ownerUuid, convId, msgId, videoUrl)
        var loadCalled = false
        val chatVideos = PhotoWallChatVideos.capture(
            current = conv,
            read = { conv },
            load = {
                loadCalled = true
                SpaceImportedVideo(fakeJpeg(8), fakeMp4(8), "video/mp4", 20_000L)
            },
        )
        val tool = createOrbisCompanionSpaceTools(chatVideos = chatVideos) { repo }.single { it.name == "orbis_photo_wall" }

        val listed = Json.parseToJsonElement((tool.execute(buildJsonObject { put("action", "chat_videos") }).first() as UIMessagePart.Text).text).jsonObject
        val row = listed.getValue("items").jsonArray.single().jsonObject
        assertTrue(row.getValue("trimmed").jsonPrimitive.boolean)
        assertFalse(row.getValue("saveable").jsonPrimitive.boolean)

        val saveRes = Json.parseToJsonElement((tool.execute(buildJsonObject {
            put("action", "save_video")
            put("video_code", code)
            put("text", "裁剪片段")
        }).first() as UIMessagePart.Text).text).jsonObject
        assertFalse(saveRes.getValue("ok").jsonPrimitive.boolean)
        assertTrue(saveRes.getValue("message").jsonPrimitive.content.contains("区间裁剪"))
        assertFalse(loadCalled)
        assertTrue(repo.snapshot().photos.isEmpty())
    }

    @Test fun backupRestoreStripsAllowAiVideoSaveOnNewDeviceAndReplacementRestore() {
        val incoming = File(temp.root, "incoming_optin")
        val incRepo = store(incoming)
        incRepo.setAllowAiVideoSave(true)
        incRepo.addVideoPhoto(fakeJpeg(4), fakeMp4(4), "video/mp4", 8_000L, "optin")

        // 1. Merge restore onto a brand-new device (!live.exists()) must strip allowAiVideoSave -> false.
        val payloadMerge = File(temp.root, "payload_new_device")
        val emptyLive = File(temp.root, "empty_live")
        CompanionSpacesBackup.stageSnapshot(incoming, File(payloadMerge, "files"))
        CompanionSpacesBackup.prepareBeforeJournal(payloadMerge, emptyLive)
        assertFalse(store(File(payloadMerge, "files")).snapshot().allowAiVideoSave)
        CompanionSpacesBackup.validateStaged(payloadMerge)

        // 2. Replacement restore on a new device -> false; on an existing device with local false -> false; with local true -> preserved true.
        val payloadReplaceNew = File(temp.root, "payload_replace_new")
        CompanionSpacesBackup.stageSnapshot(incoming, File(payloadReplaceNew, "files"))
        CompanionSpacesBackup.stripRestoredPermissions(payloadReplaceNew, emptyLive)
        assertFalse(store(File(payloadReplaceNew, "files")).snapshot().allowAiVideoSave)

        val localFalseLive = File(temp.root, "local_false_live")
        store(localFalseLive).setAllowAiVideoSave(false)
        store(localFalseLive).addPhoto(store(localFalseLive).addMedia(fakeJpeg(5), "image/jpeg").id, "local")
        val payloadReplaceFalse = File(temp.root, "payload_replace_false")
        CompanionSpacesBackup.stageSnapshot(incoming, File(payloadReplaceFalse, "files"))
        CompanionSpacesBackup.stripRestoredPermissions(payloadReplaceFalse, localFalseLive)
        assertFalse(store(File(payloadReplaceFalse, "files")).snapshot().allowAiVideoSave)

        val localTrueLive = File(temp.root, "local_true_live")
        store(localTrueLive).setAllowAiVideoSave(true)
        val payloadReplaceTrue = File(temp.root, "payload_replace_true")
        CompanionSpacesBackup.stageSnapshot(incoming, File(payloadReplaceTrue, "files"))
        CompanionSpacesBackup.stripRestoredPermissions(payloadReplaceTrue, localTrueLive)
        assertTrue(store(File(payloadReplaceTrue, "files")).snapshot().allowAiVideoSave)
    }

    @Test fun videoImportCommitFailureRollsBackBothPosterAndVideoFiles() {
        val shelfDir = File(temp.root, "rollback/orbis-companion-spaces/$owner")
        var failNextCommit = false
        val repo = OrbisCompanionSpacesStore(shelfDir, beforeCommit = {
            if (failNextCommit) throw IllegalStateException("simulated_commit_failure")
        })
        // Establish baseline index.json with one normal photo.
        val baseline = repo.addPhoto(repo.addMedia(fakeJpeg(1), "image/jpeg").id, "ok")
        val filesBefore = shelfDir.listFiles().orEmpty().map { it.name }.toSet()

        failNextCommit = true
        assertThrows(IllegalStateException::class.java) {
            repo.addVideoPhoto(fakeJpeg(9), fakeMp4(9), "video/mp4", 10_000L, "must rollback")
        }
        val filesAfter = shelfDir.listFiles().orEmpty().map { it.name }.toSet()
        assertEquals(filesBefore, filesAfter)
        assertEquals(listOf(baseline.id), repo.snapshot().photos.map { it.id })
        assertEquals(1, repo.snapshot().media.size)
    }

    @Test fun emptyShelfBootstrapsIndexBeforeMediaAndFsyncFailureKeepsCommittedMedia() {
        // 1. Empty shelf: beforeCommit on the video-commit step MUST already see index.json on disk!
        val emptyShelf = File(temp.root, "empty_first_video/orbis-companion-spaces/$owner")
        val snapCopy = File(temp.root, "mid_write_snapshot/orbis-companion-spaces/$owner")
        var commitsSeen = 0
        val repo1 = OrbisCompanionSpacesStore(emptyShelf, beforeCommit = {
            commitsSeen++
            if (commitsSeen == 2) {
                snapCopy.mkdirs()
                emptyShelf.listFiles().orEmpty().forEach { f -> f.copyTo(File(snapCopy, f.name), overwrite = true) }
            }
        })
        repo1.addVideoPhoto(fakeJpeg(3), fakeMp4(3), "video/mp4", 6_000L, "首条视频")
        assertEquals(2, commitsSeen)
        assertTrue(File(snapCopy, "index.json").isFile)
        // Reopening the mid-write directory snapshot MUST NOT throw space_index_missing!
        assertTrue(OrbisCompanionSpacesStore(snapCopy).snapshot().photos.isEmpty())

        // 2. If directory fsync throws AFTER index.json was atomically moved, referenced media MUST NOT be deleted!
        val fsyncShelf = File(temp.root, "fsync_after_move/orbis-companion-spaces/$owner")
        var armIndexFsyncFailure = false
        var failNextRootFsync = false
        val repo2 = OrbisCompanionSpacesStore(
            fsyncShelf,
            beforeCommit = {
                if (armIndexFsyncFailure) failNextRootFsync = true
            },
            syncDir = { dir ->
                if (failNextRootFsync && dir.canonicalFile == fsyncShelf.canonicalFile) {
                    failNextRootFsync = false
                    throw java.io.IOException("simulated_dir_fsync_failure")
                }
            },
        )
        // Bootstrap empty index first cleanly, then fail ONLY the root dir fsync right after index.json move!
        repo2.addPhoto(repo2.addMedia(fakeJpeg(1), "image/jpeg").id, "existing")
        armIndexFsyncFailure = true
        assertThrows(java.io.IOException::class.java) {
            repo2.addVideoPhoto(fakeJpeg(6), fakeMp4(6), "video/mp4", 9_000L, "已原子落盘")
        }
        // Reopening the shelf must find the committed video AND both referenced files intact!
        val reopened = OrbisCompanionSpacesStore(fsyncShelf)
        val videoPhoto = reopened.snapshot().photos.single { it.isVideo }
        assertTrue(reopened.mediaFile(videoPhoto.mediaId).isFile)
        assertTrue(reopened.mediaFile(videoPhoto.videoMediaId!!).isFile)
        assertArrayEquals(fakeMp4(6), reopened.videoBytes(videoPhoto.videoMediaId!!).second)

        // 3. 1st and 2nd root dir fsync failures (after poster move / after video move, BEFORE index move)
        // MUST clean up all newly moved .image/.video blobs leaving ZERO orphans; same for addMedia/addVideoMedia!
        for (failAtSyncCall in listOf(1, 2)) {
            val sDir = File(temp.root, "fsync_media_$failAtSyncCall/orbis-companion-spaces/$owner")
            var syncCount = 0
            var armed = false
            val sRepo = OrbisCompanionSpacesStore(sDir, syncDir = { dir ->
                if (armed && dir.canonicalFile == sDir.canonicalFile) {
                    syncCount++
                    if (syncCount == failAtSyncCall) throw java.io.IOException("simulated_media_sync_fail_$failAtSyncCall")
                }
            })
            sRepo.addPhoto(sRepo.addMedia(fakeJpeg(1), "image/jpeg").id, "base")
            val filesBefore = sDir.listFiles().orEmpty().map { it.name }.toSet()
            armed = true
            assertThrows(java.io.IOException::class.java) {
                sRepo.addVideoPhoto(fakeJpeg(failAtSyncCall + 10), fakeMp4(failAtSyncCall + 10), "video/mp4", 7_000L, "clean")
            }
            assertEquals("Orphan left on sync fail #$failAtSyncCall", filesBefore, sDir.listFiles().orEmpty().map { it.name }.toSet())
        }

        // Single addMedia & addVideoMedia sync failure after blob move must also roll back the moved blob!
        val singleDir = File(temp.root, "fsync_single_media/orbis-companion-spaces/$owner")
        var failSingle = false
        val singleRepo = OrbisCompanionSpacesStore(singleDir, syncDir = { dir ->
            if (failSingle && dir.canonicalFile == singleDir.canonicalFile) {
                failSingle = false
                throw java.io.IOException("simulated_single_media_sync_fail")
            }
        })
        singleRepo.addPhoto(singleRepo.addMedia(fakeJpeg(1), "image/jpeg").id, "base")
        val beforeSingle = singleDir.listFiles().orEmpty().map { it.name }.toSet()
        failSingle = true
        assertThrows(java.io.IOException::class.java) { singleRepo.addMedia(fakeJpeg(44), "image/jpeg") }
        assertEquals(beforeSingle, singleDir.listFiles().orEmpty().map { it.name }.toSet())
        failSingle = true
        assertThrows(java.io.IOException::class.java) { singleRepo.addVideoMedia(fakeMp4(45), "video/mp4", 5_000L) }
        assertEquals(beforeSingle, singleDir.listFiles().orEmpty().map { it.name }.toSet())
    }
}
