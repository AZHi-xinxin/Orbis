package me.rerere.rikkahub.data.orbis.voice

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class VoiceArchiveContentStatusTest {
    private val old = OrbisVoiceCallRecord("old-call", "chat", "ai", 1000,
        connectedAtMs = 1000, endedAtMs = 48000, durationMs = 47000,
        status = OrbisVoiceCallStatus.ENDED, archiveStatus = OrbisVoiceArchiveStatus.PENDING,
        openingStatus = OrbisVoiceOpeningStatus.CANCELLED, openingRequestId = "opening",
        endReason = "USER_END", sourceNodesJson = "[]")
    private class MemoryStorage : OrbisVoiceCallStorage {
        override val lockKey = Uuid.random().toString()
        val values = mutableMapOf<String, String>()
        override fun ids() = values.keys.toList()
        override fun read(id: String) = values[id]
        override fun write(id: String, value: String) { values[id] = value }
    }
    @Test fun legacyPendingEmptyRecordIsCompleteOnReadWithoutRewritingOrRequesting() = runTest {
        val storage = MemoryStorage()
        val encoded = Json.encodeToString(old)
        storage.values[old.id] = encoded
        val repo = OrbisVoiceCallRepository(storage)
        val read = repo.get(old.id)!!
        assertEquals(OrbisVoiceArchiveStatus.NOT_NEEDED, read.archiveStatus)
        assertEquals(old, read.copy(archiveStatus = old.archiveStatus))
        assertEquals(encoded, storage.values[old.id])
        assertEquals(OrbisVoiceArchiveStatus.NOT_NEEDED, repo.list().single().archiveStatus)
        val submit = repo.submitAssistantArchive(old.id, "ai", voiceArchiveSourceDigest(read), "receipt", OrbisVoiceModelArchive("", ""))
        assertEquals(OrbisVoiceArchiveStatus.NOT_NEEDED, submit.archiveStatus)
        assertNull(submit.summary)
        assertEquals(encoded, storage.values[old.id])
        assertEquals(OrbisVoiceReturnPhase.COMPLETE, orbisVoiceReturnPhase(read, false, null, false, true))
    }
    @Test fun laterCapturedSpeechCanStillBeSummarized() = runTest {
        val repo = OrbisVoiceCallRepository(MemoryStorage())
        assertEquals(OrbisVoiceArchiveStatus.NOT_NEEDED, repo.create(old).archiveStatus)
        val updated = repo.update(old.id) { it.copy(transcript = listOf(OrbisVoiceTranscriptEntry("late", "USER", "晚到的转写", 1500))) }
        assertEquals(OrbisVoiceArchiveStatus.PENDING, updated.archiveStatus)
        assertEquals("晚到的转写", updated.transcript.single().content)
        assertEquals(old.endedAtMs, updated.endedAtMs)
    }
    @Test fun corruptSourceIsNotSilenceAndExistingSummaryIsNotChanged() {
        assertEquals(OrbisVoiceArchiveStatus.PENDING, old.copy(sourceNodesJson = "broken").withArchiveContentStatus().archiveStatus)
        val ready = old.copy(archiveStatus = OrbisVoiceArchiveStatus.READY, summary = "旧摘要", modelTranscript = "旧记录")
        assertEquals(ready, ready.withArchiveContentStatus())
        val active = old.copy(status = OrbisVoiceCallStatus.ACTIVE, endedAtMs = null, durationMs = null)
        assertEquals(active, active.withArchiveContentStatus())
    }
    @Test fun savedAssistantSourceIsCapturedBeforeDecidingNoSummaryNeeded() = runTest {
        val owner = Uuid.random(); val chat = Uuid.random()
        val source = old.copy(assistantId = owner.toString(), conversationId = chat.toString())
        val repo = OrbisVoiceCallRepository(MemoryStorage()); repo.create(source)
        val message = me.rerere.ai.ui.UIMessage.assistant("已保存在聊天中的语音回复").copy(orbisVoiceCallId = source.id, orbisVoiceCallKind = "turn")
        val saved = me.rerere.rikkahub.data.model.Conversation(id = chat, assistantId = owner,
            messageNodes = listOf(me.rerere.rikkahub.data.model.MessageNode.of(message)))
        val captured = repo.update(source.id) { captureVoiceCallSource(it, saved, true, 49000) }
        assertEquals(OrbisVoiceArchiveStatus.PENDING, captured.archiveStatus)
        assertTrue(voiceCallTranscriptView(captured).entries.any { it.content.contains("已保存在聊天") })
    }

}
