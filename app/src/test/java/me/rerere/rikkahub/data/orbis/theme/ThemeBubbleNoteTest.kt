package me.rerere.rikkahub.data.orbis.theme

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.cloudtools.CloudToolInvocationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class ThemeBubbleNoteTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun openRepo(owner: String = "assistant-note"): ThemeRepository {
        val dir = File(File(temp.root, "orbis-themes"), owner).apply { mkdirs() }
        return ThemeRepository(dir) { 512L * 1024 * 1024 }
    }

    private fun parseToolResult(parts: List<UIMessagePart>) =
        Json.parseToJsonElement((parts.first() as UIMessagePart.Text).text).jsonObject

    @Test
    fun repositoryStoresProtectsEvictsAndBacksUpBubbleNotes() {
        val filesRoot = temp.newFolder("files-notes")
        val ownerDir = File(File(filesRoot, "orbis-themes"), "assistant-n").apply { mkdirs() }
        val repo = ThemeRepository(ownerDir) { 512L * 1024 * 1024 }
        val ttf = buildSyntheticSfnt(isOtf = false, familyName = "字条体")
        val fontAsset = repo.importFont(ttf, "ttf")
        val imgBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val imgAsset = repo.importAsset(imgBytes, "png")

        val msg1 = UUID.randomUUID().toString()
        val msg2 = UUID.randomUUID().toString()
        val nativeNote = ThemeBubbleNote(
            type = "native",
            text = "今晚月色很温柔，早点睡。",
            fontAsset = fontAsset,
            paper = "torn",
            bg = "#FFFDF7",
            ink = "#2D3648",
            rotation = -2.5f,
            align = "end",
            signature = "— 星星",
            createdAtMs = 1000L,
        )
        val imageNote = ThemeBubbleNote(
            type = "image",
            asset = imgAsset,
            rotation = 3f,
            align = "start",
            widthDp = 180,
            caption = "手绘纸片",
            createdAtMs = 2000L,
        )
        repo.setMessageNote(msg1, nativeNote)
        repo.setMessageNote(msg2, imageNote)
        assertEquals(nativeNote, repo.snapshot().messageNotes[msg1])
        assertEquals(imageNote, repo.snapshot().messageNotes[msg2])

        // Assets and fonts referenced by bubble notes cannot be deleted
        assertEquals("theme_font_in_use", runCatching { repo.deleteFont(fontAsset) }.exceptionOrNull()?.message)
        assertEquals("theme_asset_in_use", runCatching { repo.deleteAsset(imgAsset) }.exceptionOrNull()?.message)

        // Backup stage + validate + prepareBeforeJournal preserves notes & referenced files
        val stageRoot = temp.newFolder("stage-notes")
        val stageFiles = File(stageRoot, "files").apply { mkdirs() }
        ThemeBackup.stageSnapshot(filesRoot, stageFiles)
        ThemeBackup.validateStaged(stageRoot)
        val liveRestore = temp.newFolder("live-restore")
        ThemeBackup.prepareBeforeJournal(stageRoot, liveRestore)
        val restored = ThemeRepository(File(File(stageFiles, "orbis-themes"), "assistant-n"))
        assertEquals(2, restored.snapshot().messageNotes.size)
        assertEquals(nativeNote, restored.snapshot().messageNotes[msg1])
        assertEquals(imageNote, restored.snapshot().messageNotes[msg2])

        // Clearing notes unlocks asset & font deletion
        repo.setMessageNote(msg1, null)
        repo.setMessageNote(msg2, null)
        assertTrue(repo.snapshot().messageNotes.isEmpty())
        assertTrue(repo.deleteFont(fontAsset))
        assertTrue(repo.deleteAsset(imgAsset))
    }

    @Test
    fun pruneToBubbleNoteLimitEvictsOldestEntriesDeterministically() {
        val map = linkedMapOf<String, ThemeBubbleNote>()
        val oldest = UUID.randomUUID().toString()
        map[oldest] = ThemeBubbleNote(type = "native", text = "oldest", createdAtMs = 1L)
        repeat(THEME_BUBBLE_NOTE_MAX_ENTRIES) { idx ->
            map[UUID.randomUUID().toString()] = ThemeBubbleNote(
                type = "native",
                text = "note-$idx",
                createdAtMs = 100L + idx,
            )
        }
        val pruned = map.pruneToBubbleNoteLimit()
        assertEquals(THEME_BUBBLE_NOTE_MAX_ENTRIES, pruned.size)
        assertFalse(oldest in pruned)
    }

    @Test
    fun themeToolAttachesNativeAndImageNotesStrictlyForHostMessageAndRejectsInvalidCombinations() = runBlocking {
        val repo = openRepo("assistant-note-tool")
        val ttf = buildSyntheticSfnt(isOtf = false, familyName = "纸条手写体")
        val imgAsset = repo.importAsset(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4), "png")
        val msgId = UUID.randomUUID().toString()

        val tool = themeTool(
            open = { repo },
            enabled = { true },
            verifyFontFile = { true },
        ) { path ->
            when (path) {
                "/workspace/note-font.ttf" -> ttf
                else -> error("workspace_missing")
            }
        }

        // Requires approval
        assertTrue(tool.needsApproval(buildJsonObject { put("action", "bubble_note"); put("text", "hi") }))
        assertTrue(tool.needsApproval(buildJsonObject { put("action", "bubble_note_clear") }))

        // Fail-closed without host CloudToolInvocationContext
        val noHost = parseToolResult(tool.execute(buildJsonObject {
            put("action", "bubble_note")
            put("text", "没有宿主上下文")
        }))
        assertFalse(noHost["ok"]!!.jsonPrimitive.boolean)
        assertEquals("theme_note_host_required", noHost["code"]!!.jsonPrimitive.content)

        // Native handwritten note importing font directly from /workspace
        val ctx = CloudToolInvocationContext(toolCallId = "tc-1", messageId = msgId)
        val nativeRes = withContext(ctx) {
            parseToolResult(tool.execute(buildJsonObject {
                put("action", "bubble_note")
                put("text", "星星 · 啊啊啊啊啊\n给你留了一张小纸条。")
                put("font_path", "/workspace/note-font.ttf")
                put("paper", "torn")
                put("rotation", -3.0)
                put("align", "end")
                put("signature", "— 留念")
            }))
        }
        assertTrue(nativeRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals("bubble_note_attached", nativeRes["status"]!!.jsonPrimitive.content)
        val savedNative = repo.snapshot().messageNotes[msgId]
        assertNotNull(savedNative)
        assertEquals("native", savedNative!!.type)
        assertEquals("torn", savedNative.paper)
        assertNotNull(savedNative.fontAsset)
        assertTrue(repo.fontAsset(savedNative.fontAsset!!).isFile)

        // Mixing image + native fields is rejected
        val mixedRes = withContext(ctx) {
            parseToolResult(tool.execute(buildJsonObject {
                put("action", "bubble_note")
                put("asset", imgAsset)
                put("text", "不可混传")
            }))
        }
        assertFalse(mixedRes["ok"]!!.jsonPrimitive.boolean)

        // Image note via existing asset replaces current message note cleanly
        val imageRes = withContext(ctx) {
            parseToolResult(tool.execute(buildJsonObject {
                put("action", "bubble_note")
                put("asset", imgAsset)
                put("width_dp", 190)
                put("align", "start")
                put("caption", "撕边手绘")
            }))
        }
        assertTrue(imageRes["ok"]!!.jsonPrimitive.boolean)
        val savedImg = repo.snapshot().messageNotes[msgId]
        assertEquals("image", savedImg?.type)
        assertEquals(imgAsset, savedImg?.asset)

        // Clear removes only current host message note
        val clearRes = withContext(ctx) {
            parseToolResult(tool.execute(buildJsonObject { put("action", "bubble_note_clear") }))
        }
        assertTrue(clearRes["ok"]!!.jsonPrimitive.boolean)
        assertNull(repo.snapshot().messageNotes[msgId])
    }

    @Test
    fun backupMergeRejectsOver2MiBFinalStoreBeforeJournalingAndPreservesLocal() {
        val root = temp.newFolder("backup-2mib")
        val liveFiles = File(root, "live").apply { mkdirs() }
        val payload = File(root, "payload")
        val stagedFiles = File(payload, "files").apply { mkdirs() }
        val ownerId = "assistant-big"
        val liveDir = File(File(liveFiles, "orbis-themes"), ownerId).apply { mkdirs() }
        val stagedDir = File(File(stagedFiles, "orbis-themes"), ownerId).apply { mkdirs() }

        // Build a valid backup themes.json right under 2 MiB (~2.05 MiB) + 150 local notes -> merged exceeds 2 MiB.
        val longName = "主题名" + "甲".repeat(20)
        val denseLayers = List(6) { idx ->
            ThemeVectorLayer(
                path = "M0 $idx " + List(30) { p -> "L${p * 3} ${(p * 2 + idx) % 100}" }.joinToString(" "),
                stroke = "#334455",
                fill = "#112233",
            )
        }
        val fillerBody = ThemePackage(
            name = longName,
            bubbles = ThemeBubbles(
                assistant = ThemeBubble(drawing = ThemeDrawing(layers = denseLayers)),
                user = ThemeBubble(bg = "#DFEBEF", drawing = ThemeDrawing(layers = denseLayers)),
            ),
        )
        val entries = mutableListOf<ThemeEntry>()
        var sourceState = ThemeState(active = null, followHumanFont = false, allowAiApply = true)
        var sourceBytes = ByteArray(0)
        for (i in 1..28) {
            val candidateEntries = entries + ThemeEntry(
                id = "theme-$i",
                authorRole = "ai",
                revision = 20,
                versions = (1..20).map { r -> ThemeVersion(revision = r, body = fillerBody.copy(name = "$longName-$i-$r")) },
            )
            val candidateState = ThemeState(
                entries = candidateEntries,
                active = ThemeRef("theme-1", 20),
                followHumanFont = false,
                allowAiApply = true,
            )
            val candidateBytes = themeJson.encodeToString(candidateState).toByteArray(Charsets.UTF_8)
            if (candidateBytes.size > 2_070_000) break
            entries.add(candidateEntries.last())
            sourceState = candidateState
            sourceBytes = candidateBytes
        }
        // Top off final partial entry so sourceBytes lands cleanly near 2.05 MiB (< 2 MiB limit).
        val remainingBudget = 2_070_000 - sourceBytes.size
        if (remainingBudget > 10_000 && entries.size < 28) {
            val nextId = "theme-${entries.size + 1}"
            val extraVersions = mutableListOf<ThemeVersion>()
            for (r in 1..20) {
                val testVersions = extraVersions + ThemeVersion(revision = r, body = fillerBody.copy(name = "$longName-top-$r"))
                val candidateState = sourceState.copy(
                    entries = entries + ThemeEntry(id = nextId, authorRole = "ai", revision = r, versions = testVersions),
                )
                val candidateBytes = themeJson.encodeToString(candidateState).toByteArray(Charsets.UTF_8)
                if (candidateBytes.size > 2_075_000) break
                extraVersions.add(testVersions.last())
                sourceState = candidateState
                sourceBytes = candidateBytes
            }
        }
        assertTrue("Source state should be near 2 MiB (${sourceBytes.size} B)", sourceBytes.size in 2_020_000..2_097_152)
        File(stagedDir, "themes.json").writeBytes(sourceBytes)

        val liveRepo = ThemeRepository(liveDir)
        repeat(180) { i ->
            liveRepo.setMessageNote(
                UUID.randomUUID().toString(),
                ThemeBubbleNote(
                    type = "native",
                    text = "本地手写小纸条第 $i 条，" + "星光落满窗台。".repeat(30),
                    paper = "torn",
                    createdAtMs = 1_700_000_000_000L + i,
                ),
            )
        }
        val liveBefore = liveRepo.snapshot()
        assertEquals(180, liveBefore.messageNotes.size)

        ThemeBackup.validateStaged(payload)
        val failed = runCatching { ThemeBackup.prepareBeforeJournal(payload, liveFiles) }
        assertTrue("Merged >2MiB store must fail before journal", failed.isFailure)
        assertEquals("theme_backup_conflict", failed.exceptionOrNull()?.message)
        // Live store remains completely untouched and readable.
        assertEquals(180, liveRepo.snapshot().messageNotes.size)
    }

    @Test
    fun backupMergeWithLocalNotesOnlyPreservesBackupActiveThemeAndFollowHumanFont() {
        val root = temp.newFolder("backup-active-preserve")
        val liveFiles = File(root, "live").apply { mkdirs() }
        val payload = File(root, "payload")
        val stagedFiles = File(payload, "files").apply { mkdirs() }
        val ownerId = "assistant-merge"
        val liveDir = File(File(liveFiles, "orbis-themes"), ownerId).apply { mkdirs() }
        val stagedDir = File(File(stagedFiles, "orbis-themes"), ownerId).apply { mkdirs() }

        // Incoming backup has 1 active theme, followHumanFont=false, 1 note, and permissions that must be stripped.
        val incomingNoteId = UUID.randomUUID().toString()
        val sourceState = ThemeState(
            entries = listOf(
                ThemeEntry(
                    id = "theme-starlight",
                    authorRole = "ai",
                    revision = 1,
                    versions = listOf(ThemeVersion(1, ThemePackage(name = "星光主题"))),
                ),
            ),
            active = ThemeRef("theme-starlight", 1),
            followHumanFont = false,
            allowAiApply = true,
            allowMoodEffects = true,
            autoApply = setOf("theme-starlight"),
            messageNotes = mapOf(
                incomingNoteId to ThemeBubbleNote(type = "native", text = "备份里的纸条", createdAtMs = 1_000L),
            ),
        )
        File(stagedDir, "themes.json").writeText(themeJson.encodeToString(sourceState))

        // Live store has NO themes, ONLY 1 local bubble note.
        val liveRepo = ThemeRepository(liveDir)
        val localNoteId = UUID.randomUUID().toString()
        liveRepo.setMessageNote(
            localNoteId,
            ThemeBubbleNote(type = "native", text = "本地刚写的纸条", createdAtMs = 2_000L),
        )

        ThemeBackup.prepareBeforeJournal(payload, liveFiles)
        val merged = ThemeRepository(stagedDir).snapshot()
        assertEquals(ThemeRef("theme-starlight", 1), merged.active)
        assertFalse("followHumanFont=false from backup must not be lost", merged.followHumanFont)
        assertFalse(merged.allowAiApply)
        assertFalse(merged.allowMoodEffects)
        assertTrue(merged.autoApply.isEmpty())
        assertEquals(2, merged.messageNotes.size)
        assertTrue(incomingNoteId in merged.messageNotes)
        assertTrue(localNoteId in merged.messageNotes)

        // Full-replace stripRestoredPermissions also keeps active + followHumanFont while stripping permissions.
        val replacePayload = File(root, "replace-payload")
        val replaceDir = File(File(replacePayload, "files/orbis-themes"), ownerId).apply { mkdirs() }
        File(replaceDir, "themes.json").writeText(themeJson.encodeToString(sourceState))
        ThemeBackup.stripRestoredPermissions(replacePayload)
        val replaced = ThemeRepository(replaceDir).snapshot()
        assertEquals(ThemeRef("theme-starlight", 1), replaced.active)
        assertFalse(replaced.followHumanFont)
        assertFalse(replaced.allowAiApply)
        assertTrue(replaced.autoApply.isEmpty())
    }

    @Test
    fun removeMessageNotesUnblocksAssetAndFontDeletion() {
        val repo = openRepo("orphan-gc")
        val imgAsset = repo.importAsset(byteArrayOf(1, 2, 3, 4), "png")
        val fontAsset = repo.importFont(buildSyntheticSfnt(isOtf = false, familyName = "回收测试体"), "ttf")
        val msg1 = UUID.randomUUID().toString()
        val msg2 = UUID.randomUUID().toString()
        repo.setMessageNote(msg1, ThemeBubbleNote(type = "image", asset = imgAsset))
        repo.setMessageNote(msg2, ThemeBubbleNote(type = "native", text = "留着", fontAsset = fontAsset))

        // While referenced, deletion is blocked.
        assertTrue(runCatching { repo.deleteAsset(imgAsset) }.isFailure)
        assertTrue(runCatching { repo.deleteFont(fontAsset) }.isFailure)

        // Removing msg1 frees imgAsset while msg2 still protects fontAsset.
        assertEquals(1, repo.removeMessageNotes(listOf(msg1, UUID.randomUUID().toString())))
        assertTrue(repo.deleteAsset(imgAsset))
        assertTrue(runCatching { repo.deleteFont(fontAsset) }.isFailure)

        // Removing msg2 frees fontAsset.
        assertEquals(1, repo.removeMessageNotes(listOf(msg2)))
        assertTrue(repo.deleteFont(fontAsset))
    }

    @Test
    fun voiceMixedMessageBubbleNoteAnchorsToLastActualBubbleSkippingTrailingProcessOnlyRow() {
        val voicePart = UIMessagePart.Audio(url = "file:///tmp/v.wav")
        val toolPart = UIMessagePart.Tool(
            toolCallId = "tc-note",
            toolName = "orbis_theme",
            input = "{\"action\":\"bubble_note\"}",
            output = listOf(UIMessagePart.Text("{\"ok\":true}")),
        )
        // Compact voice followed by trailing bubble_note tool row: last row is processOnly, so anchor must land on row 0 (Voice).
        val voiceThenTool = me.rerere.rikkahub.ui.components.message.buildOrbisVoiceRenderedRows(
            rows = listOf(
                me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteDisplayItem.Voice(voicePart, 0, null, emptyList()),
                me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteDisplayItem.Content(listOf(toolPart), 1),
            ),
            liftProcessHeaders = true,
        )
        assertEquals(2, voiceThenTool.size)
        assertEquals(0, me.rerere.rikkahub.ui.components.message.resolveOrbisVoiceBubbleNoteRowIndex(voiceThenTool))

        // Text + Voice + Text: anchor lands on the final text row (index 2) once.
        val textVoiceText = me.rerere.rikkahub.ui.components.message.buildOrbisVoiceRenderedRows(
            rows = listOf(
                me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteDisplayItem.Content(listOf(UIMessagePart.Text("前半句")), 0),
                me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteDisplayItem.Voice(voicePart, 1, null, emptyList()),
                me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteDisplayItem.Content(listOf(UIMessagePart.Text("后半句")), 2),
            ),
            liftProcessHeaders = true,
        )
        assertEquals(3, textVoiceText.size)
        assertEquals(2, me.rerere.rikkahub.ui.components.message.resolveOrbisVoiceBubbleNoteRowIndex(textVoiceText))

        // Pure voice: anchor lands on index 0.
        val pureVoice = me.rerere.rikkahub.ui.components.message.buildOrbisVoiceRenderedRows(
            rows = listOf(
                me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteDisplayItem.Voice(voicePart, 0, null, emptyList()),
            ),
            liftProcessHeaders = true,
        )
        assertEquals(1, pureVoice.size)
        assertEquals(0, me.rerere.rikkahub.ui.components.message.resolveOrbisVoiceBubbleNoteRowIndex(pureVoice))
    }
}
