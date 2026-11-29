package me.rerere.rikkahub.data.orbis.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import kotlin.uuid.Uuid

class ManualVoiceArchiveTest {
    private val main = Model(modelId = "synthetic-archive",
        customHeaders = listOf(me.rerere.ai.provider.CustomHeader("X-Synthetic-Routing", "test")),
        customBodies = listOf(me.rerere.ai.provider.CustomBody("temperature", kotlinx.serialization.json.JsonPrimitive(0.3))))
    private val chat = Model(modelId = "synthetic-chat")
    private val assistant = Assistant(chatModelId = chat.id)
    private val settings = Settings(orbisVoiceArchiveModelId = main.id, chatModelId = chat.id,
        assistants = listOf(assistant), providers = listOf(ProviderSetting.OpenAI(models = listOf(main, chat))))
    private val source = OrbisVoiceCallRecord("call-1", Uuid.random().toString(), assistant.id.toString(), 1000,
        connectedAtMs = 1000, status = OrbisVoiceCallStatus.ACTIVE,
        wakePhrase = "哥哥", wakeEventId = Uuid.random().toString(), wakeUntilManualMessage = true,
        wakeAutoSummarize = false, archiveStatus = OrbisVoiceArchiveStatus.GENERATING,
        summaryWakeId = "old-queued-event", archiveRequestCount = 1,
        transcript = listOf(OrbisVoiceTranscriptEntry("human-1", "USER", "明天一起去公园。", 1200),
            OrbisVoiceTranscriptEntry("ai-1", "ASSISTANT", "好，下午三点见。", 1500)))
    private class MemoryStorage : OrbisVoiceCallStorage {
        override val lockKey = Uuid.random().toString()
        private val values = mutableMapOf<String, String>()
        override fun ids() = values.keys.toList()
        override fun read(id: String) = values[id]
        override fun write(id: String, value: String) { values[id] = value }
    }
    private suspend fun repository(record: OrbisVoiceCallRecord = source) =
        OrbisVoiceCallRepository(MemoryStorage()).also { it.create(record) }

    @Test fun `human click directly summarizes active wake with old pending event and auto summary off`() = runTest {
        val repo = repository()
        var requests = 0
        val result = restoreVoiceArchiveDirectly(repo, source.id, settings, 5000) {
            requests++
            assertEquals(main.id, it.params.model.id)
            assertEquals(2, it.messages.size)
            assertTrue(it.messages.last().toText().contains("下午三点见"))
            assertTrue(it.params.tools.isEmpty())
            assertNull(it.params.sessionId)
            assertEquals(main.customHeaders,it.params.customHeaders)
            assertEquals(main.customBodies,it.params.customBody)
            assertEquals(main.customHeaders,it.params.model.customHeaders)
            "约好明天下午三点去公园。"
        }
        assertEquals(1, requests)
        assertEquals(OrbisVoiceArchiveStatus.READY, result.archiveStatus)
        assertEquals(OrbisVoiceCallStatus.ENDED, result.status)
        assertEquals(5000L, result.endedAtMs)
        assertEquals(source.transcript, result.transcript)
        assertNull(result.summaryWakeId)
        assertNull(result.wakeBoundaryMessageId)
        assertFalse(result.awaitingManualWakeMessage)
        assertTrue(repo.openWakeBatches(source.conversationId, source.assistantId).isEmpty())
    }

    @Test fun `missing archive model uses assistant chat model and preserves a failed call's diagnostics`() = runTest {
        val call = source.copy(wakePhrase = null, wakeEventId = null, wakeUntilManualMessage = false,
            connectedAtMs = null, status = OrbisVoiceCallStatus.INTERRUPTED, endedAtMs = 2000,
            endReason = "STARTUP_FAILED", endError = "CALL_STARTUP_FAILED")
        val repo = repository(call)
        val result = restoreVoiceArchiveDirectly(repo, call.id, settings.copy(orbisVoiceArchiveModelId = null), 5000) {
            assertEquals(chat.id, it.params.model.id)
            "保留的交流摘要。"
        }
        assertEquals(OrbisVoiceArchiveStatus.READY, result.archiveStatus)
        assertEquals(call.endError, result.endError)
        assertEquals(call.transcript, result.transcript)
        assertNull(result.connectedAtMs)
    }

    @Test fun `failed request keeps raw source and next click immediately succeeds`() = runTest {
        val repo = repository()
        var requests = 0
        try {
            restoreVoiceArchiveDirectly(repo, source.id, settings, 5000) { requests++; throw IOException("PRIVATE_SERVER_BODY") }
            fail()
        } catch (_: IOException) { }
        val failed = repo.get(source.id)!!
        assertEquals(OrbisVoiceArchiveStatus.FAILED, failed.archiveStatus)
        assertFalse(failed.archiveError!!.contains("PRIVATE_SERVER_BODY"))
        assertEquals(source.transcript, failed.transcript)
        val ready = restoreVoiceArchiveDirectly(repo, source.id, settings, 6000) { requests++; "成功摘要。" }
        assertEquals(2, requests)
        assertEquals("成功摘要。", ready.summary)
    }

    @Test fun `new click does not wait for stuck request and late old result cannot overwrite it`() = runTest {
        val repo = repository()
        val entered = CompletableDeferred<Unit>()
        val releaseOld = CompletableDeferred<Unit>()
        val old = async { restoreVoiceArchiveDirectly(repo, source.id, settings, 5000) {
            entered.complete(Unit); releaseOld.await(); "过期的摘要。"
        } }
        entered.await()
        val current = restoreVoiceArchiveDirectly(repo, source.id, settings, 6000) { "本次摘要。" }
        assertEquals("本次摘要。", current.summary)
        releaseOld.complete(Unit)
        old.await()
        assertEquals("本次摘要。", repo.get(source.id)!!.summary)
    }

    @Test fun `new saved transcript while requesting never blocks summary or deletes raw text`() = runTest {
        val repo = repository()
        val late = OrbisVoiceTranscriptEntry("late-ai", "ASSISTANT", "另外记得带水。", 6000)
        val result = restoreVoiceArchiveDirectly(repo, source.id, settings, 5000) {
            repo.update(source.id) { it.copy(transcript = it.transcript + late) }
            "约好去公园。"
        }
        assertEquals(OrbisVoiceArchiveStatus.READY, result.archiveStatus)
        assertEquals(source.transcript + late, result.transcript)
        assertNotEquals(voiceArchiveSourceDigest(result), result.archiveAttemptSourceDigest)
    }

    @Test fun `readable captured text can be summarized even if old source node cannot be decoded`() = runTest {
        val broken = source.copy(sourceNodesJson = "[{\"old_node\":true}]")
        val repo = repository(broken)
        val result = restoreVoiceArchiveDirectly(repo, source.id, settings, 5000) {
            assertTrue(it.messages.last().toText().contains("明天一起去公园"))
            "能读取的交流摘要。"
        }
        assertEquals(OrbisVoiceArchiveStatus.READY, result.archiveStatus)
        assertEquals(broken.sourceNodesJson, result.sourceNodesJson)
        assertEquals(broken.transcript, result.transcript)
    }

    @Test fun `empty source finishes without requesting or configuring a model`() = runTest {
        val repo = repository(source.copy(transcript = emptyList()))
        val result = restoreVoiceArchiveDirectly(repo, source.id, Settings(), 5000) { error("must not request") }
        assertEquals(OrbisVoiceArchiveStatus.NOT_NEEDED, result.archiveStatus)
        assertNull(result.summary)
        assertNull(result.archiveError)
        assertEquals(OrbisVoiceCallStatus.ENDED, result.status)
    }
}
