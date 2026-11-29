package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginFlexibilityTest {
    @get:Rule val temp=TemporaryFolder()

    @Test fun nativePagePreservesFreeAndNullableValues() {
        val schema=pluginJson.parseToJsonElement("""{"type":"object","properties":{"free":true,"maybe":{"type":["string","null"]},"object":{"enum":[{"x":1}]}}}""").jsonObject
        val args=pluginPageArguments(schema,mapOf("free" to "[1,2]","maybe" to "null","object" to "{\"x\":1}","extra" to "true"),PluginPageAction())
        assertTrue(args["free"] is JsonArray)
        assertEquals(JsonNull,args["maybe"])
        assertEquals(buildJsonObject {put("x",1)},args["object"])
        assertEquals(JsonPrimitive(true),args["extra"])
        val page=PluginPage(title="长".repeat(90),actions=List(20) {PluginPageAction(id="run_$it")})
        page.validate(schema)
        assertEquals(Long.MAX_VALUE,pluginJobNextAt(100000,Long.MAX_VALUE/60000))
    }

    @Test fun pluginCountsAndCallHistoryDoNotBlockExecution() {
        val repo=PluginRepository(File(temp.root,"orbis-plugins/owner"))
        repeat(31) { index -> repo.propose(PluginManifest("test_$index","测试","说明".repeat(200),
            "作者自定长说明", "return true;",runtimeSeconds=600),null,0) }
        assertEquals(31,repo.snapshot().entries.size)
        val draft=repo.snapshot().entries.first()
        val entry=repo.activate(draft.id,draft.revision,1)
        val run=repo.begin(entry.id,entry.active()!!.hash)
        repeat(140) { index ->
            repo.recordCall(entry.id,run.id,index+1,"files.read")
            repo.recordCall(entry.id,run.id,index+1,"files.read","returned")
        }
        val calls=repo.snapshot().entries.first {it.id==entry.id}.runs.single().calls
        assertEquals(128,calls.size)
        assertEquals(140,calls.last().index)
        assertTrue(repo.finish(entry.id,run.id,"succeeded",1000))
    }

    @Test fun moreThanTenSchedulesAndSlightlyPastDueAreAccepted() {
        val store=PluginJobStore(File(temp.root,"jobs.json"))
        repeat(12) { index ->
            val stored=store.add(PluginJob(pluginId="test",hash="hash",conversationId="chat",
                arguments=JsonObject(emptyMap()),nextAt=99),100)
            assertEquals(100L,stored.nextAt)
        }
        assertEquals(12,store.list().size)
        store.add(PluginJob(pluginId="test",hash="hash",conversationId="chat",
            arguments=JsonObject(emptyMap()),nextAt=100,intervalMinutes=60L*24*60),100)
        // This minimum belongs to Android WorkManager, not an Orbis policy.
        assertThrows(IllegalArgumentException::class.java) {
            store.add(PluginJob(pluginId="test",hash="hash",conversationId="chat",
                arguments=JsonObject(emptyMap()),nextAt=100,intervalMinutes=1),100)
        }
    }
}
