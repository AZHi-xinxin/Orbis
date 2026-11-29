package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class PluginExpansionTest {
    @get:Rule val temp=TemporaryFolder()
    private fun body()=PluginManifest("test","测试","测试说明","测试原文","return 42;")
    @Test fun oldManifestKeepsExactHashAndNewFieldsNeedExplicitOptIn() {
        val legacy="""{"name":"test","title":"测试","summary":"测试说明","introduction":"测试原文","code":"return 42;","parameters":{"type":"object","properties":{}},"icon":"moon","palette":"lavender","permissions":[],"networkHosts":[]}"""
        assertEquals(legacy,pluginJson.encodeToString(body()))
        assertEquals(MessageDigest.getInstance("SHA-256").digest(legacy.toByteArray()).joinToString("") {"%02x".format(it)},body().hash())
        assertEquals(body(),pluginJson.decodeFromString<PluginManifest>(legacy))
        body().copy(runtimeSeconds=6).validate()
        body().copy(runtimeSeconds=120,permissions=listOf("runtime.long")).validate()
        assertThrows(IllegalArgumentException::class.java) {body().copy(runtimeSeconds=3601,permissions=listOf("runtime.long")).validate()}
    }
    @Test fun packageRoundTripDoesNotCarryLiveGrantsOrData() {
        val b=pluginJson.decodeFromString<PluginManifest>(PLUGIN_PAGE_EXAMPLE)
        b.validate()
        val packageText=encodePluginPackage(b)
        assertEquals(b,decodePluginPackage(packageText.toByteArray()))
        assertEquals(setOf("format","version","manifest"),pluginJson.parseToJsonElement(packageText).jsonObject.keys)
        val changed=packageText.replace("\"version\":1","\"version\":2")
        assertThrows(IllegalArgumentException::class.java) {decodePluginPackage(changed.toByteArray())}
    }
    @Test fun actionArgumentsOverrideFormAndSchemaRejectsMalformedNumbers() {
        val b=pluginJson.decodeFromString<PluginManifest>(PLUGIN_PAGE_EXAMPLE)
        val args=pluginPageArguments(b.parameters,mapOf("text" to "你好","mode" to "read"),b.page!!.actions.first())
        assertEquals("save",args["mode"]!!.jsonPrimitive.content)
        assertEquals("你好",args["text"]!!.jsonPrimitive.content)
        assertThrows(IllegalArgumentException::class.java) { b.copy(page=b.page.copy(fields=listOf("nonexistent"))).validate() }
    }
    @Test fun longRunningJournalIsNotMistakenForInterruptedAfterThirtySeconds() {
        val repo=PluginRepository(File(temp.root,"orbis-plugins/long"))
        val d=repo.propose(body().copy(runtimeSeconds=120,permissions=listOf("runtime.long")),null,0)
        val e=repo.activate(d.id,d.revision,1);repo.begin(e.id,e.active()!!.hash,1000)
        repo.recoverInterrupted(40000);assertEquals("running",repo.snapshot().entries.single().runs.single().status)
        repo.recoverInterrupted(150000);assertEquals("interrupted",repo.snapshot().entries.single().runs.single().status)
    }
    @Test fun largerNotesAppendDeleteAndBackupUseSameLimits() {
        val root=temp.newFolder("notes");val files=PluginFiles(root)
        files.write("large.txt","a".repeat(100000)) {};files.append("large.txt","尾") {}
        assertEquals(100001,files.read("large.txt")!!.length)
        assertEquals(PLUGIN_BINARY_BYTES,PluginBackup.maxBytes("orbis-plugins/owner/data/plugin/large.txt"))
        assertThrows(IllegalStateException::class.java) {files.remove("large.txt") {error("revoked")}}
        assertTrue(files.remove("large.txt") {});assertNull(files.read("large.txt"))
    }
    @Test fun musicWritesCannotUseReadPermission() {
        assertEquals("music.read",pluginMusicPermission(buildJsonObject {put("action","search")}))
        assertEquals("music.control",pluginMusicPermission(buildJsonObject {put("action","play")}))
        assertEquals("phone.control",pluginNativePermission("phone.request"))
        assertNull(pluginNativePermission("arbitrary.tool"))
    }
}
