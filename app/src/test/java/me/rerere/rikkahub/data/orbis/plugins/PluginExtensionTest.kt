package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream

class PluginExtensionTest {
    @get:Rule val temp=TemporaryFolder()
    private fun body()=PluginManifest("extension","外置功能","合成测试","作者自定义功能","return args;")
    @Test fun packageCanDefineToolsHtmlAndEventsWithoutChangingLegacyDefaults() {
        val b=body().copy(permissions=listOf("all"),runtimeSeconds=120,
            tools=listOf(PluginToolDefinition("state","读取插件状态","return 42;")),
            events=listOf(PluginEventHandler("message.human","orbis.files.write('last.txt',args.text);")),
            pageHtml="<button onclick=\"orbis.call('state',{}).then(alert)\">状态</button>")
        b.validate();assertEquals(b,decodePluginPackage(encodePluginPackage(b).toByteArray()))
        assertTrue(pluginPermissionGranted("tools.call",b.permissions,setOf("all")))
        assertFalse(pluginPermissionGranted("tools.call",b.permissions,emptySet()))
        assertFalse(pluginPermissionGranted("music.control",listOf("music.read"),setOf("music.read")))
    }
    @Test fun duplicateToolsAndMalformedEventsHaveUsefulErrors() {
        val t=PluginToolDefinition("state","状态","return 1;")
        assertThrows(IllegalArgumentException::class.java) {body().copy(tools=listOf(t,t)).validate()}
        assertThrows(IllegalArgumentException::class.java) {body().copy(events=listOf(PluginEventHandler("timer","return 1;"))).validate()}
        body().copy(permissions=listOf("events"),events=listOf(PluginEventHandler("timer","return 1;",5))).validate()
    }
    @Test fun bundledExtensionExampleIsARealPortablePackage() {
        val example=pluginJson.decodeFromString<PluginManifest>(PLUGIN_EXTENSION_EXAMPLE)
        example.validate()
        assertEquals(example,decodePluginPackage(encodePluginPackage(example).toByteArray()))
        assertTrue(example.events.any {it.event=="timer"})
        val e=PluginEntry("test",versions=listOf(PluginVersion(1,example,example.hash(),0)),updatedAt=0)
        val a=PluginToolDefinition("same_prefix_long_toolname_aaa","one","return 1;")
        val b=a.copy(name="same_prefix_long_toolname_bbb")
        assertNotEquals(pluginToolName(e,a),pluginToolName(e,b))
    }
    @Test fun binaryApiNamesAreAcceptedByTheRealCallJournal() {
        val repo=PluginRepository(File(temp.newFolder(),"orbis-plugins/owner"))
        val draft=repo.propose(body(),null,0);val e=repo.activate(draft.id,draft.revision,1)
        val run=repo.begin(e.id,e.active()!!.hash)
        repo.recordCall(e.id,run.id,1,"files.writeBase64")
        repo.recordCall(e.id,run.id,1,"files.writeBase64","returned")
        assertEquals("returned",repo.snapshot().entries.single().runs.single().calls.single().outcome)
    }
    @Test fun binaryTransferIsAtomicAndSupportsFilesLargerThanTextLimit() {
        val files=PluginFiles(temp.newFolder());val bytes=ByteArray(3*1024*1024) {(it%251).toByte()}
        files.writeStream("song.wav",bytes.inputStream()) {}
        assertArrayEquals(bytes,files.binary("song.wav").readBytes())
        assertThrows(IllegalStateException::class.java) {files.read("song.wav")}
        val (encoded,next)=files.readBase64("song.wav",1024,2048)
        assertEquals(3072L,next);assertArrayEquals(bytes.copyOfRange(1024,3072),java.util.Base64.getDecoder().decode(encoded))
        assertThrows(IOException::class.java) {files.writeStream("song.wav",object:InputStream() {override fun read():Int=throw IOException("cut off")}) {}}
        assertArrayEquals(bytes,files.binary("song.wav").readBytes())
        assertEquals(listOf("song.wav"),files.list())
    }
    @Test fun cancelledTransferAndTraversalCannotReplaceOriginalFile() {
        val files=PluginFiles(temp.newFolder());files.write("old.txt","before") {}
        assertThrows(IllegalStateException::class.java) {files.writeStream("old.txt","after".byteInputStream()) {error("revoked")}}
        assertEquals("before",files.read("old.txt"))
        assertThrows(IllegalArgumentException::class.java) {files.writeStream("../escape.wav",byteArrayOf(1).inputStream()) {}}
    }
    @Test fun uploadSupportsRawAndMultipartWithoutEmbeddingAudioInJson() {
        val file=temp.newFile("audio.wav").apply {writeBytes(byteArrayOf(0,1,2,3))}
        val url="https://example.com/upload".toHttpUrl()
        val raw=pluginHttpRequest(url,buildJsonObject {put("method","PUT");put("mime","audio/wav")},file)
        assertEquals("audio/wav",raw.header("Content-Type"));assertEquals(4L,raw.body!!.contentLength())
        val multipart=pluginHttpRequest(url,buildJsonObject {put("method","POST");put("multipart",true);put("field","reference");put("fields",buildJsonObject {put("lyrics","合成歌词")})},file)
        val buffer=Buffer();multipart.body!!.writeTo(buffer);val output=buffer.readUtf8()
        assertTrue(output.contains("name=\"reference\"; filename=\"audio.wav\""));assertTrue(output.contains("合成歌词"))
    }
    @Test fun redirectChecksNewHostAndDropsAllCredentialsAcrossOrigins() {
        val original=pluginHttpRequest("https://api.example.com/file".toHttpUrl(),buildJsonObject {put("headers",buildJsonObject {put("Authorization","Bearer sample");put("X-Api-Key","sample");put("Cookie","test=1")})})
        val checked=mutableListOf<String>()
        val next=pluginRedirectRequest(original,"https://cdn.example.com/song.wav") {checked+=it.host}
        assertEquals(listOf("cdn.example.com"),checked)
        assertNull(next.header("Authorization"));assertNull(next.header("X-Api-Key"));assertNull(next.header("Cookie"))
        assertThrows(IllegalStateException::class.java) {pluginRedirectRequest(original,"https://denied.example/file") {error("denied")}}
        assertNotNull(pluginRedirectRequest(original,"/second") {}.header("Authorization"))
    }
    @Test fun binaryFilesSurviveBackupAndMergeWithoutGrantingExecution() {
        val root=temp.newFolder();val repo=PluginRepository(File(root,"orbis-plugins/owner"));val draft=repo.propose(body(),null,0)
        val e=repo.activate(draft.id,draft.revision,1);val files=PluginFiles(File(repo.root,"data/${e.id}"))
        val bytes=ByteArray(3*1024*1024) {7};files.writeStream("song.wav",bytes.inputStream()) {}
        val payload=temp.newFolder();PluginBackup.stageSnapshot(root,File(payload,"files"));PluginBackup.validateStaged(payload)
        assertFalse(PluginRepository(File(payload,"files/orbis-plugins/owner")).snapshot().entries.single().enabled)
        PluginBackup.prepareBeforeJournal(payload,root)
        val restored=PluginRepository(File(payload,"files/orbis-plugins/owner")).snapshot().entries.single()
        assertTrue(restored.enabled) // Preserve the locally installed version; the archive itself never grants execution.
        assertArrayEquals(bytes,File(payload,"files/orbis-plugins/owner/data/${e.id}/song.wav").readBytes())
    }
}
