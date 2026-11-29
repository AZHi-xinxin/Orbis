package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.orbis.voice.*
import me.rerere.rikkahub.data.orbis.wake.closeSavedVoiceWakeBatches
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceWakeArchiveBoundaryTest {
    private class Storage : OrbisVoiceCallStorage {
        override val lockKey = UUID.randomUUID().toString()
        val data = mutableMapOf<String, String>()
        override fun ids() = data.keys.toList()
        override fun read(id: String) = data[id]
        override fun write(id: String, value: String) { data[id] = value }
    }
    private val conversation = Conversation(assistantId = kotlin.uuid.Uuid.random(), messageNodes = emptyList())
    private fun wake(id: String = "wake") = OrbisVoiceCallRecord(id, conversation.id.toString(),
        conversation.assistantId.toString(), 1000, connectedAtMs = 1000,
        status = OrbisVoiceCallStatus.ACTIVE, wakePhrase = "哥哥", wakeEventId = UUID.randomUUID().toString(),
        wakeUntilManualMessage = true,
        transcript = listOf(OrbisVoiceTranscriptEntry("speech-$id", "USER", "在吗", 1000)))
    private fun source(id: String = "wake") = UIMessage.user("唤醒原文").copy(orbisVoiceCallId = id, orbisVoiceCallKind = "wake")
    private fun page(vararg messages: UIMessage) = conversation.copy(messageNodes = messages.map { it.toMessageNode() })

    @Test fun `continuation closes wake after real save even while the model is waiting`() = runTest {
        val repo = OrbisVoiceCallRepository(Storage()); val original = repo.create(wake())
        val room = CompletableDeferred<Boolean>(); val model = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<List<OrbisVoiceCallRecord>>(); var callbacks = 0
        val manual = UIMessage.user("手工消息")
        val lane = HumanContinuationLane(page(source()), backgroundScope, { room.await() }, { fail(it.toString()) },
            checkpoint = { true }, onInputSaved = { saved, input ->
                callbacks++
                backgroundScope.launch { closed.complete(closeSavedVoiceWakeBatches(repo, saved, input, true, 5000)) }
            })
        lane.send(manual) { _, _, _ -> model.await() }; runCurrent()
        assertEquals(original, repo.get(original.id)); assertFalse(closed.isCompleted)
        room.complete(true); runCurrent()
        assertEquals(manual.id.toString(), closed.await().single().wakeBoundaryMessageId)
        assertFalse(model.isCompleted)
        assertEquals(original.transcript, repo.get(original.id)!!.transcript)
        model.complete(Unit); runCurrent(); lane.requestSave(); runCurrent()
        assertEquals(1, callbacks)
    }

    @Test fun `failed continuation save does not close until a later successful save`() = runTest {
        val repo = OrbisVoiceCallRepository(Storage()); val original = repo.create(wake())
        var maySave = false; var failures = 0; var callbacks = 0
        val closed = CompletableDeferred<Unit>()
        val lane = HumanContinuationLane(page(source()), backgroundScope,
            { if (!maySave) error("synthetic disk failure") else true }, { failures++ },
            onInputSaved = { saved, input ->
                callbacks++
                backgroundScope.launch { closeSavedVoiceWakeBatches(repo, saved, input, true, 5000); closed.complete(Unit) }
            })
        lane.send(UIMessage.user("手工消息"), answer = false) { _, _, _ -> fail("No model") }; runCurrent()
        assertTrue(failures > 0); assertEquals(0, callbacks); assertEquals(original, repo.get(original.id))
        maySave = true; lane.requestSave(); runCurrent(); closed.await()
        assertNotNull(repo.get(original.id)!!.wakeBoundaryMessageId); assertEquals(1, callbacks)
    }

    @Test fun `call utterances and synthetic events do not end the wake batch`() = runTest {
        val repo = OrbisVoiceCallRepository(Storage()); val original = repo.create(wake())
        val inputs = listOf(UIMessage.user("通话文字").copy(orbisVoiceCallId = "call", orbisVoiceCallKind = "turn"),
            UIMessage.user("系统事件").copy(isSynthetic = true))
        for (input in inputs) assertTrue(closeSavedVoiceWakeBatches(repo, page(source(), input), input, true, 5000).isEmpty())
        assertEquals(original, repo.get(original.id))
    }

    @Test fun `delayed receipt closes only preceding wake and repeated receipt is a no op`() = runTest {
        val repo = OrbisVoiceCallRepository(Storage()); repo.create(wake()); val later = repo.create(wake("later"))
        val manual = UIMessage.user("分界消息"); val saved = page(source(), manual, source("later"))
        assertEquals(listOf("wake"), closeSavedVoiceWakeBatches(repo, saved, manual, true, 5000).map { it.id })
        assertTrue(closeSavedVoiceWakeBatches(repo, saved, manual, true, 5000).isEmpty())
        assertEquals(later, repo.get(later.id))
    }

    @Test fun `restart retained wake closes on manual message and respects summary opt out`() = runTest {
        val storage = Storage(); val repo = OrbisVoiceCallRepository(storage); repo.create(wake())
        val restarted = OrbisVoiceCallRepository(storage); restarted.recoverInterrupted()
        val manual = UIMessage.user("重开后的文字")
        val ended = closeSavedVoiceWakeBatches(restarted, page(source(), manual), manual, false, 5000).single()
        assertEquals(OrbisVoiceCallStatus.INTERRUPTED, ended.status)
        assertFalse(ended.wakeAutoSummarize); assertEquals(manual.id.toString(), ended.wakeBoundaryMessageId)
        assertEquals(0, ended.archiveRequestCount); assertNull(ended.summary)
    }

    @Test fun `open or failed wake does not prevent another call archive from completing`() = runTest {
        val repo = OrbisVoiceCallRepository(Storage()); val original = repo.create(wake())
        suspend fun archiveCall(id: String) {
            val call = repo.create(OrbisVoiceCallRecord(id, conversation.id.toString(), conversation.assistantId.toString(),
                2000, connectedAtMs = 2000, endedAtMs = 4000, durationMs = 2000, status = OrbisVoiceCallStatus.INTERRUPTED,
                transcript = listOf(OrbisVoiceTranscriptEntry("text", "USER", "普通通话", 2000))))
            val digest = voiceArchiveSourceDigest(call)
            assertNotNull(repo.claimArchiveAttempt(id, call.assistantId, digest, "attempt-$id", OrbisVoiceArchiveAuthor.ASSISTANT, "model"))
            assertNotNull(repo.completeArchiveAttempt(id, call.assistantId, digest, "attempt-$id", OrbisVoiceModelArchive("通话已整理。", "")))
            assertEquals(OrbisVoiceArchiveStatus.READY, repo.get(id)!!.archiveStatus)
        }
        archiveCall("first"); assertEquals(original, repo.get("wake"))
        repo.update("wake") { it.copy(archiveStatus = OrbisVoiceArchiveStatus.FAILED, archiveFailureCode = "request_failed") }
        archiveCall("second"); assertEquals(original.transcript, repo.get("wake")!!.transcript)
    }

    @Test fun `archived raw source can close after human removed the visible wake messages`() = runTest {
        val repo = OrbisVoiceCallRepository(Storage()); val original = repo.create(wake())
        val later = repo.create(wake("later").copy(startedAtMs = 6000, connectedAtMs = 6000))
        val manual = UIMessage.user("继续聊").copy(orbisUserMessageTime = me.rerere.ai.ui.OrbisUserMessageTime(5000, "UTC", 0))
        val closed = closeSavedVoiceWakeBatches(repo, page(manual), manual, true, 7000)
        assertEquals(listOf(original.id), closed.map { it.id })
        assertEquals(original.transcript, closed.single().transcript); assertEquals(later, repo.get(later.id))
    }
}
