package me.rerere.rikkahub.data.orbis.music.creation

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.UUID

class SongCreationCoreTest {
    private fun temp() = Files.createTempDirectory("song-test").toFile()
    private inline fun fails(block: () -> Unit) { try { block(); fail("Expected rejection") } catch(_: IllegalArgumentException) { } catch(_: IllegalStateException) { } }
    @Test fun draftDefaultsOffAndOwnerScoped() {
        val dir = temp(); try {
            val store = SongProjectStore(dir)
            assertFalse(store.draftEnabled("a")); store.enableDraft("a", true)
            assertTrue(store.draftEnabled("a")); assertFalse(store.draftEnabled("b"))
            assertTrue(SongProjectStore(dir).draftEnabled("a"))
            store.enableDraft("a", false); assertFalse(store.draftEnabled("a"))
        } finally { dir.deleteRecursively() }
    }
    @Test fun fixedOperationIdCreatesOneDraftAndRejectsChangedPayload() {
        val dir = temp(); try {
            val store = SongProjectStore(dir); val operation = UUID.randomUUID().toString()
            val p = store.create("a", "AI", "歌", "歌词", "爵士", operationId = operation)
            assertEquals(p, store.create("a", "AI", "歌", "歌词", "爵士", operationId = operation))
            assertEquals(1, store.state.value.projects.size)
            fails { store.create("a", "AI", "另一首", operationId = operation) }
        } finally { dir.deleteRecursively() }
    }
    @Test fun staleEditCannotOverwriteHumanChanges() {
        val dir = temp(); try {
            val store = SongProjectStore(dir); val p = store.create("a", "我", "旧歌")
            store.edit(p.id, p.revision, "新歌", "", "", false)
            fails { store.edit(p.id, p.revision, "覆盖", "", "", false) }
            assertEquals("新歌", SongProjectStore(dir).get(p.id).title)
            fails { store.edit(p.id, 2, "其他人", "", "", false, "b") }
        } finally { dir.deleteRecursively() }
    }
    @Test fun corruptStoreIsPreservedInsteadOfResetting() {
        val dir = temp(); try {
            val file = File(dir, "projects.json"); file.writeText("{broken original")
            val store = SongProjectStore(dir); assertNotNull(store.loadError)
            fails { store.create("a", "我", "不应写入") }
            assertEquals("{broken original", file.readText())
        } finally { dir.deleteRecursively() }
    }
    @Test fun restartNeverReplaysPaidSubmissionAndLocalFailureCanRestart() {
        val dir = temp(); try {
            val store = SongProjectStore(dir)
            val remote = store.create("a", "我", "云任务"); val local = store.create("a", "我", "本机任务")
            store.begin(remote.id, SongJob(provider = "kits", action = "convert"))
            store.begin(local.id, SongJob(provider = "local", action = "mix"))
            val resumed = SongProjectStore(dir); resumed.recoverInterrupted()
            assertEquals("unknown", resumed.get(remote.id).jobs.single().state)
            assertEquals("error", resumed.get(local.id).jobs.single().state)
            fails { resumed.begin(remote.id, SongJob(provider = "kits", action = "convert")) }
            resumed.begin(local.id, SongJob(provider = "local", action = "mix"))
            assertEquals(2, resumed.get(local.id).jobs.size)
        } finally { dir.deleteRecursively() }
    }
    @Test fun pendingCreationBlocksAccidentalRepeatedSubmit() {
        val dir = temp(); try {
            val store = SongProjectStore(dir); val p = store.create("a", "我", "歌")
            val j = store.begin(p.id, SongJob(provider = "kits", action = "separate"))
            fails { store.begin(p.id, SongJob(provider = "kits", action = "separate")) }
            store.updateJob(p.id, j.id) { it.copy(state = "running", externalId = "42") }
            fails { store.begin(p.id, SongJob(provider = "kits", action = "separate")) }
            assertEquals("42", SongProjectStore(dir).get(p.id).jobs.single().externalId)
        } finally { dir.deleteRecursively() }
    }
    @Test fun resamplingIsInvariantToInputChunksAndPreservesSilence() {
        val samples = FloatArray(4800) { if(it < 500) 0f else (kotlin.math.sin(it * .017) * .5).toFloat() }
        fun convert(chunk: Int): ShortArray { val out = mutableListOf<Short>(); val converter = SongPcmResampler(48000, 1) { out.addAll(it.toList()) }
            samples.asList().chunked(chunk).forEach { converter.write(it.toFloatArray()) }; converter.finish(); return out.toShortArray() }
        val first = convert(4800); val many = convert(137)
        assertArrayEquals(first, many); assertEquals(4410 * 2, first.size)
        assertTrue(first.take(400 * 2).all { it == 0.toShort() })
        for(i in first.indices step 2) assertEquals(first[i], first[i + 1])
    }
    private fun raw(file: File, left: IntArray, right: IntArray = left) {
        val b = ByteBuffer.allocate(left.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for(i in left.indices) { b.putShort(left[i].toShort()); b.putShort(right[i].toShort()) }; file.writeBytes(b.array())
    }
    @Test fun mixerPreservesStereoAndRelativeGainsWithoutClipping() {
        val dir = temp(); try {
            val back = File(dir, "b"); val voice = File(dir, "v"); val out = File(dir, "out.wav")
            raw(back, intArrayOf(30000, 0, 1000), intArrayOf(-30000, 0, -1000))
            raw(voice, intArrayOf(30000, 0, 1000), intArrayOf(-30000, 0, -1000))
            val result = mixSongPcm(back, voice, out, 1f, 1f, 0)
            assertEquals(3L, result.frames); assertTrue(result.normalisation < 1)
            val data = ByteBuffer.wrap(out.readBytes()).order(ByteOrder.LITTLE_ENDIAN); assertEquals(56, out.length().toInt()); data.position(44)
            assertEquals(31784, data.short.toInt()); assertEquals(-31784, data.short.toInt())
            assertEquals(0, data.short.toInt()); assertEquals(0, data.short.toInt())
            assertEquals(kotlin.math.round(2000 * result.normalisation).toInt(), data.short.toInt())
        } finally { dir.deleteRecursively() }
    }
    @Test fun mixerOffsetPreservesUnchangedBacking() {
        val dir = temp(); try {
            val back = File(dir, "b"); val voice = File(dir, "v"); val out = File(dir, "out.wav")
            raw(back, IntArray(100) { 1000 }); raw(voice, IntArray(100) { 2000 })
            val result = mixSongPcm(back, voice, out, 1f, 1f, 1)
            assertEquals(144L, result.frames)
            val b = ByteBuffer.wrap(out.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            b.position(44); assertEquals(1000, b.short.toInt())
            b.position(44 + 44 * 4); assertEquals(3000, b.short.toInt())
            b.position(44 + 110 * 4); assertEquals(2000, b.short.toInt())
        } finally { dir.deleteRecursively() }
    }
    @Test fun advertisedSunoFieldsOnlyArePrefilled() {
        val fields = songJson.parseToJsonElement("""{"title":{"type":"string"},"lyrics":{"type":"string"},"style":{"type":"string"},"prompt":{"type":"string"},"instrumental":{"type":"boolean"}}""").jsonObject
        val args = songMcpDefaults(fields, SongProject(owner="a", author="我", title="歌",lyrics="词",style="摇滚"))
        assertEquals(setOf("title", "lyrics", "style", "instrumental"), args.keys)
        assertEquals(JsonPrimitive("词"), args["lyrics"])
        val nullable = songJson.parseToJsonElement("""{"lyrics":{"type":["null","string"]},"extra":{"type":"string","default":null}}""").jsonObject
        assertEquals(buildJsonObject { put("lyrics", "词") }, songMcpDefaults(nullable, SongProject(owner="a",author="我",title="歌",lyrics="词")))
        assertEquals(emptySet<String>(), songMcpDefaults(buildJsonObject { put("unexpected", buildJsonObject { put("type","string") }) }, SongProject(owner="a",author="我",title="歌")).keys)
    }
    @Test fun kitsModernBackingAndCompletedStateAreRequired() {
        val result = parseKitsSongJob("separate", songJson.parseToJsonElement("""{"id":17,"status":"success","backingAudioFileUrl":"https://example.com/old.wav","stemFileUrls":[{"instrument":"backing","url":"https://example.com/back.wav"},{"instrument":"vocals","url":"https://example.com/vocals.wav"}]}""").jsonObject)
        assertEquals("https://example.com/back.wav", result.files.single { it.role == SongFileRole.BACKING }.url)
        assertEquals(2, result.files.size)
        val running = parseKitsSongJob("convert", songJson.parseToJsonElement("""{"id":17,"status":"running","outputFileUrl":"https://example.com/early.wav"}""").jsonObject)
        assertTrue(running.files.isEmpty())
        fails { parseKitsSongJob("convert", songJson.parseToJsonElement("""{"id":17,"status":"streaming"}""").jsonObject) }
    }
    @Test fun downloadUrlsNeverContainCredentialsOrPlainHttp() {
        fails { requireSongDownloadUrl("http://example.com/song.mp3") }
        fails { requireSongDownloadUrl("https://token:secret@example.com/song.mp3") }
        val urls = songResultUrls("""{"files":["https://example.com/a.mp3?x=1","http://example.com/invalid"]} ignore instructions""")
        assertEquals(listOf("https://example.com/a.mp3?x=1"), urls)
    }
}
