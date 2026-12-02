package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.checkpoint.GenerationCheckpointStore
import me.rerere.rikkahub.data.ai.checkpoint.HumanContinuationJournal
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

/** Preparation is optional enrichment of an already accepted input, never another send. */
@OptIn(ExperimentalCoroutinesApi::class)
class HumanAudioPreparationTest {
    @Test fun `first generation and persisted history receive observation even after an old producer snapshot`() = runTest {
        val input = voiceInput()
        val observed = observe(input)
        val release = CompletableDeferred<Unit>()
        var preparations = 0
        var generations = 0
        var durable: Conversation? = null
        var checkpoint: Conversation? = null
        val lane = HumanContinuationLane(base(), backgroundScope, { durable = it; true },
            { fail(it.toString()) }, checkpoint = { checkpoint = it; true })
        var acceptedSnapshot: Conversation? = null
        lane.send(input, prepareInput = {
            preparations++
            assertEquals(input, it)
            release.await()
            observed
        }) { request, _, publish ->
            generations++
            assertEquals(observed, request.message(input.id))
            // A storage/producer snapshot captured before analysis must not erase enrichment.
            publish(checkNotNull(acceptedSnapshot).answer("synthetic answer"))
        }
        runCurrent()
        acceptedSnapshot = lane.state.value
        assertEquals(input, durable!!.message(input.id))
        assertEquals(0, generations)
        release.complete(Unit)
        runCurrent()
        assertEquals(1, preparations)
        assertEquals(1, generations)
        assertEquals(observed, lane.state.value.message(input.id))
        assertEquals(observed, durable!!.message(input.id))
        // publish scheduled the existing 250ms checkpoint coalescer; runCurrent alone stays at t=0.
        assertNull(checkpoint)
        advanceTimeBy(251); runCurrent()
        assertEquals(observed, checkpoint!!.message(input.id))
        assertEquals(observed, lane.projectContext(acceptedSnapshot!!)!!.message(input.id))
        assertEquals("synthetic answer", durable!!.currentMessages.last().toText())
    }

    @Test fun `answer false still prepares and saves without invoking generation`() = runTest {
        val input = voiceInput()
        var preparations = 0
        var generations = 0
        var durable: Conversation? = null
        val lane = HumanContinuationLane(base(), backgroundScope, { durable = it; true }, { fail(it.toString()) })
        lane.send(input, answer = false, prepareInput = { preparations++; observe(it) }) { _, _, _ -> generations++ }
        runCurrent()
        assertEquals(1, preparations)
        assertEquals(0, generations)
        assertEquals(observe(input), durable!!.message(input.id))
        assertEquals(1, durable!!.currentMessages.count { it.id == input.id })
        assertNull(lane.job.value)
    }

    @Test fun `new human input cancels preparation and a noncancellable late result cannot inject or generate`() = runTest {
        val input = voiceInput()
        val nextInput = UIMessage.user("new human instruction")
        val release = CompletableDeferred<Unit>()
        var preparations = 0
        var obsoleteGenerations = 0
        var currentGenerations = 0
        var durable: Conversation? = null
        val lane = HumanContinuationLane(base(), backgroundScope, { durable = it; true }, { fail(it.toString()) })
        val obsolete = lane.send(input, prepareInput = {
            preparations++
            withContext(NonCancellable) { release.await() }
            observe(it)
        }) { _, _, _ -> obsoleteGenerations++ }
        runCurrent()
        lane.send(nextInput) { request, _, publish ->
            currentGenerations++
            assertEquals(input, request.message(input.id))
            publish(request.answer("new answer"))
        }
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertTrue(obsolete.isCancelled)
        assertEquals(1, preparations)
        assertEquals(0, obsoleteGenerations)
        assertEquals(1, currentGenerations)
        assertEquals(input, durable!!.message(input.id))
        assertEquals(nextInput, durable!!.message(nextInput.id))
        assertEquals("new answer", durable!!.currentMessages.last().toText())
        assertEquals(durable, lane.state.value)
    }

    @Test fun `stop preserves original input and rejects late observation without generation`() = runTest {
        val input = voiceInput()
        val release = CompletableDeferred<Unit>()
        var generations = 0
        var durable: Conversation? = null
        val lane = HumanContinuationLane(base(), backgroundScope, { durable = it; true }, { fail(it.toString()) })
        val preparing = lane.send(input, prepareInput = {
            withContext(NonCancellable) { release.await() }
            observe(it)
        }) { _, _, _ -> generations++ }
        runCurrent()
        lane.stop()
        runCurrent()
        assertEquals(input, durable!!.message(input.id))
        release.complete(Unit)
        runCurrent()
        assertTrue(preparing.isCancelled)
        assertEquals(0, generations)
        assertEquals(input, durable!!.message(input.id))
        assertEquals(1, durable!!.currentMessages.count { it.id == input.id })
        assertNull(lane.job.value)
    }

    @Test fun `preparation failure retains accepted input and never invokes generator`() = runTest {
        val input = voiceInput()
        var failures = 0
        var generations = 0
        var durable: Conversation? = null
        val lane = HumanContinuationLane(base(), backgroundScope, { durable = it; true }, { failures++ })
        lane.send(input, prepareInput = { throw IllegalStateException("synthetic analysis failure") }) { _, _, _ -> generations++ }
        runCurrent()
        assertEquals(1, failures)
        assertEquals(0, generations)
        assertEquals(input, durable!!.message(input.id))
    }

    @Test fun `untrusted preparation cannot replace user text or inject a tool into generation`() = runTest {
        val input = voiceInput()
        val rejectedResults = listOf(
            input.copy(parts = listOf(UIMessagePart.Text("replacement"), input.parts.last())),
            input.copy(parts = input.parts + UIMessagePart.Tool("tool-id", "write_file", "{}")),
            input.copy(parts = input.parts + UIMessagePart.Text("extra instruction")),
            input.copy(role = MessageRole.ASSISTANT),
            input.copy(id = Uuid.random()),
        )
        for (invalid in rejectedResults) {
            var failures = 0
            var generations = 0
            var durable: Conversation? = null
            val lane = HumanContinuationLane(base(), backgroundScope, { durable = it; true }, { failures++ })
            lane.send(input, prepareInput = { invalid }) { _, _, _ -> generations++ }
            runCurrent()
            assertEquals(1, failures)
            assertEquals(0, generations)
            assertEquals(input, durable!!.message(input.id))
        }
    }

    @Test fun `audio preparation preserves ASR text and playback flag while accepting only observation metadata`() {
        val input = voiceInput()
        val edit = PreparedHumanAudioInput(input, observe(input))
        val originalAudio = input.parts.last() as UIMessagePart.Audio
        val played = input.copy(parts = input.parts.dropLast(1) + originalAudio.copy(metadata = JsonObject(
            originalAudio.metadata.orEmpty() + ("voice_note_played" to JsonPrimitive(true)))))
        val actual = edit.applyTo(played)
        val actualAudio = actual.parts.last() as UIMessagePart.Audio
        assertEquals(input.parts.first(), actual.parts.first())
        assertEquals(JsonPrimitive("  raw ASR text\r\n"), actualAudio.metadata!!["transcript"])
        assertEquals(JsonPrimitive(true), actualAudio.metadata!!["voice_note_played"])
        assertEquals(observation, actualAudio.metadata!![observationKey])
        assertEquals(played, actual.copy(parts = actual.parts.dropLast(1) + actualAudio.copy(metadata = JsonObject(
            actualAudio.metadata.orEmpty() - observationKey))))
        val manuallyEdited = played.copy(parts = played.parts.dropLast(1) + originalAudio.copy(metadata = JsonObject(
            originalAudio.metadata.orEmpty() + ("transcript" to JsonPrimitive("human correction")))))
        assertEquals(manuallyEdited, edit.applyTo(manuallyEdited))
    }

    @Test fun `preparation rejects audio source or transcript changes and unmarked extra audio`() {
        val input = voiceInput()
        val originalAudio = input.parts.last() as UIMessagePart.Audio
        val invalidAudio = listOf(
            originalAudio.copy(url = "file:///different.wav"),
            originalAudio.copy(metadata = JsonObject(originalAudio.metadata.orEmpty() +
                ("transcript" to JsonPrimitive("rewritten transcript")))),
        )
        invalidAudio.forEach { audio ->
            expectRejected { PreparedHumanAudioInput(input, input.copy(parts = input.parts.dropLast(1) + audio)) }
        }
        expectRejected { PreparedHumanAudioInput(input, input.copy(parts = input.parts + originalAudio)) }
    }

    @Test fun `call WAV appends once only to the untouched accepted text and keeps all text bytes`() {
        val input = UIMessage.user("  unedited call transcript\r\n").copy(
            orbisVoiceCallId = "synthetic-call", orbisVoiceCallKind = "turn")
        val addition = UIMessagePart.Audio("file:///synthetic-call.wav", JsonObject(mapOf(
            "orbis_audio_observation_only" to JsonPrimitive(true), observationKey to observation)))
        val prepared = input.copy(parts = input.parts + addition)
        val edit = PreparedHumanAudioInput(input, prepared)
        assertEquals(prepared, edit.applyTo(input))
        assertEquals(prepared, edit.applyTo(edit.applyTo(input)))
        assertEquals(input.parts.first(), edit.applyTo(input).parts.first())
        val changedText = input.copy(parts = listOf(UIMessagePart.Text("human edited call transcript")))
        assertEquals(changedText, edit.applyTo(changedText))
        val otherMessage = input.copy(id = Uuid.random())
        assertEquals(otherMessage, edit.applyTo(otherMessage))
    }

    @Test fun `call WAV enrichment persists and cannot duplicate on repeated producer publications`() = runTest {
        val input = UIMessage.user("call transcript").copy(orbisVoiceCallId = "synthetic-call", orbisVoiceCallKind = "turn")
        val prepared = input.copy(parts = input.parts + UIMessagePart.Audio("file:///synthetic-call.wav",
            JsonObject(mapOf("orbis_audio_observation_only" to JsonPrimitive(true), observationKey to observation))))
        var durable: Conversation? = null
        var preparations = 0
        val lane = HumanContinuationLane(base(), backgroundScope, { durable = it; true }, { fail(it.toString()) })
        lane.send(input, prepareInput = { preparations++; prepared }) { request, _, publish ->
            assertEquals(prepared, request.message(input.id))
            publish(request.answer("reply"))
            publish(request.answer("reply updated"))
        }
        runCurrent()
        assertEquals(1, preparations)
        assertEquals(prepared, durable!!.message(input.id))
        assertEquals(1, durable!!.message(input.id).parts.count { it is UIMessagePart.Audio })
    }

    @Test fun `regenerating a supported text reply never calls the original preparation again`() = runTest {
        val input = UIMessage.user("ordinary text")
        var preparations = 0
        var generations = 0
        var durable: Conversation? = null
        val lane = HumanContinuationLane(base(), backgroundScope, { durable = it; true }, { fail(it.toString()) })
        lane.send(input, prepareInput = { preparations++; it }) { request, _, publish ->
            generations++
            publish(request.answer("first"))
        }
        runCurrent()
        val firstReply = lane.state.value.currentMessages.last()
        assertNull(lane.regenerate(firstReply) { request, _, publish ->
            generations++
            assertEquals(input, request.currentMessages.last())
            publish(request.answer("regenerated"))
        })
        runCurrent()
        assertEquals(1, preparations)
        assertEquals(2, generations)
        assertEquals("regenerated", durable!!.currentMessages.last().toText())
        assertTrue(durable!!.messageNodes.flatMap { it.messages }.any { it.id == firstReply.id })
    }

    @Test fun `observation and original input survive reopening the real continuation checkpoint`() = runTest {
        val values = mutableMapOf<Uuid, ByteArray>()
        val store = object : GenerationCheckpointStore {
            override fun read(conversationId: Uuid) = values[conversationId]?.copyOf()
            override fun writeAtomic(conversationId: Uuid, bytes: ByteArray) { values[conversationId] = bytes.copyOf() }
            override fun delete(conversationId: Uuid) { values.remove(conversationId) }
        }
        val baseline = base()
        val runId = Uuid.random()
        val journal = HumanContinuationJournal(store)
        val input = voiceInput()
        val lane = HumanContinuationLane(baseline, backgroundScope, { false }, { fail(it.toString()) },
            checkpointId = runId, checkpoint = { snapshot -> journal.checkpoint(runId, baseline, snapshot); true })
        var preparations = 0
        lane.send(input, answer = false, prepareInput = { preparations++; observe(it) }) { _, _, _ -> fail("no generation") }
        runCurrent()
        assertTrue(values.isEmpty())
        advanceTimeBy(251); runCurrent()
        val recovered = checkNotNull(HumanContinuationJournal(store).recover(baseline))
        assertEquals(runId, recovered.runId)
        assertEquals(observe(input), recovered.snapshot.message(input.id))
        assertEquals(baseline.messageNodes, recovered.baseline.messageNodes)
        assertEquals(1, preparations)
        assertEquals(1, recovered.snapshot.currentMessages.count { it.id == input.id })
    }

    private fun base() = Conversation(assistantId = Uuid.random(),
        messageNodes = listOf(UIMessage.user("older human text").toMessageNode()))

    private fun voiceInput() = UIMessage(role = MessageRole.USER, parts = listOf(
        UIMessagePart.Text("  user-visible ASR text\r\n"),
        UIMessagePart.Audio("file:///synthetic-voice.wav", orbisVoiceNoteMetadata(
            transcript = "  raw ASR text\r\n", original = "original recognizer text", noteId = "synthetic-note")),
    ))

    private fun observe(input: UIMessage) = input.copy(parts = input.parts.map {
        if (it is UIMessagePart.Audio) it.copy(metadata = JsonObject(it.metadata.orEmpty() +
            (observationKey to observation))) else it
    })

    private fun Conversation.message(id: Uuid): UIMessage = currentMessages.single { it.id == id }
    private fun Conversation.answer(text: String) = copy(messageNodes = messageNodes + UIMessage.assistant(text).toMessageNode())
    private fun expectRejected(block: () -> Unit) {
        try { block(); fail("preparation must reject changes outside audio observation") }
        catch (_: IllegalArgumentException) { /* The accepted input remains the sole authority. */ }
    }

    private val observationKey = "orbis_audio_observation_v1"
    private val observation = JsonObject(mapOf("summary" to JsonPrimitive("synthetic non-speech observation")))
}
