package me.rerere.rikkahub.data.model

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.ai.HostToolFailure
import me.rerere.rikkahub.data.ai.tools.createOrbisVoiceNoteTool
import me.rerere.rikkahub.data.ai.withHostToolFailure
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceNotes
import me.rerere.rikkahub.ui.components.message.MessagePartBlock
import me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteDisplayItem
import me.rerere.rikkahub.ui.components.message.groupMessageParts
import me.rerere.rikkahub.ui.components.message.orbisVoiceNoteDisplay
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

/** Synthetic only; no microphone, TTS provider, real files or conversations. */
class OrbisVoiceNoteTest {
    @Test fun sharedAcousticsAndObservationEnvelopePreserveMeasurementsSpeakerAndTranscript() {
        val measurement = OrbisVoiceAcoustics(1000, 16000, -20.0, -10.0, 10.0, 0, 0, emptyList())
        val audio = voice("人类用户均为原话").withSharedAcoustics(measurement).copy(metadata = buildJsonObject {
            voice("人类用户均为原话").withSharedAcoustics(measurement).metadata!!.forEach { (key, value) -> put(key, value) }
            put("orbis_audio_observation_v1", buildJsonObject {
                put("schema", 1); put("status", "completed"); put("origin", "model")
                put("speaker_label", "说话者"); put("observation", "说话者语速平稳，人类是其原话。")
                put("transcript", "用户是原始独立转写")
            })
        })
        val source = UIMessage(role = MessageRole.USER, parts = listOf(audio))
        val text = source.withVoiceNoteTranscripts(me.rerere.ai.ui.HostUserAddress("昕昕")).toText()
        assertTrue(text.contains("[本机声学测量]"))
        assertTrue(text.contains("[原声模型独立转写]"))
        assertTrue(text.contains("说话者语速平稳，人类是其原话。"))
        assertTrue(text.contains("人类用户均为原话")); assertTrue(text.contains("用户是原始独立转写"))
        assertSame(audio, source.parts.single())
        assertTrue(source.withVoiceNoteTranscripts().toText().contains("[本机声学测量]"))
    }
    // Time-based constructor defaults must not change snapshot field omission between calls.
    private val snapshots = Json { encodeDefaults = true }
    private fun voice(text: String = "合成转写") = UIMessagePart.Audio(
        "file:///synthetic/upload/test.wav", orbisVoiceNoteMetadata(text, "原始合成转写", 1234))
    private fun tool(vararg output: UIMessagePart, name: String = "orbis_voice_note") =
        UIMessagePart.Tool("synthetic-call", name, "{}", output.toList())

    @Test fun voiceFlagRequiresTypedTrueAndNeverThrowsForMalformedValues() {
        listOf(JsonNull, JsonPrimitive(false), JsonPrimitive("true"), JsonPrimitive(1),
            JsonObject(emptyMap()), JsonArray(emptyList())).forEach { malformed ->
            assertFalse(voice().copy(metadata = buildJsonObject { put("orbis_voice_note", malformed) }).isOrbisVoiceNote())
        }
        assertFalse(UIMessagePart.Audio("ordinary").isOrbisVoiceNote())
        assertTrue(voice().isOrbisVoiceNote())
    }

    @Test fun transcriptRequiresStringAndDurationRequiresBoundedNumber() {
        listOf(JsonNull, JsonPrimitive(true), JsonPrimitive(123), JsonObject(emptyMap()), JsonArray(emptyList())).forEach {
            assertEquals("", voice().copy(metadata = buildJsonObject { put("transcript", it) }).voiceNoteTranscript())
        }
        listOf(JsonNull, JsonPrimitive(-1), JsonPrimitive("1234"), JsonPrimitive(Long.MAX_VALUE),
            JsonObject(emptyMap()), JsonArray(emptyList())).forEach {
            assertEquals(0L, voice().copy(metadata = buildJsonObject { put("duration_ms", it) }).voiceNoteDurationMs())
        }
        assertEquals(1234L, voice().voiceNoteDurationMs())
        assertEquals(32_000, voice("a".repeat(40_000)).voiceNoteTranscript().length)
    }

    @Test fun requestProjectionRecursesThroughToolsAndLeavesStoredHistoryUntouched() {
        val audio = voice()
        val source = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool(tool(audio))))
        val request = source.withVoiceNoteTranscripts()
        val outer = request.parts.single() as UIMessagePart.Tool
        val projected = (outer.output.single() as UIMessagePart.Tool).output.single() as UIMessagePart.Text
        assertEquals("[语音条转写] 合成转写", projected.text)
        assertNull(projected.metadata)
        assertSame(audio, ((source.parts.single() as UIMessagePart.Tool).output.single() as UIMessagePart.Tool).output.single())
        assertEquals(source.id, request.id)
        assertEquals(source.createdAt, request.createdAt)
    }

    @Test fun requestProjectionDoesNotPretendEmptyTranscriptHasContent() {
        val request = UIMessage(role = MessageRole.USER, parts = listOf(voice("  "))).withVoiceNoteTranscripts()
        assertEquals("[语音条：未取得转写文字。]", (request.parts.single() as UIMessagePart.Text).text)
    }

    @Test fun ordinaryAudioAndOtherPartsKeepTheirProviderMeaning() {
        val ordinary = UIMessagePart.Audio("https://example.invalid/audio.mp3")
        val text = UIMessagePart.Text("未改动")
        val source = UIMessage(role = MessageRole.USER, parts = listOf(ordinary, text))
        assertEquals(source, source.withVoiceNoteTranscripts())
    }

    @Test fun successfulVoiceToolExposesOneNativeBubbleInOrderWithoutDiscardingToolRecord() {
        val audio = voice()
        val blocks = listOf(UIMessagePart.Text("前"), tool(audio), UIMessagePart.Text("后")).groupMessageParts()
        assertEquals(3, blocks.size)
        assertTrue(blocks.none { it is MessagePartBlock.ThinkingBlock })
        assertEquals(audio, (blocks[1] as MessagePartBlock.ContentBlock).part)
        assertEquals(1, (blocks[1] as MessagePartBlock.ContentBlock).index)
    }

    @Test fun pendingFailedOrUnrelatedToolsDoNotInventPlayableVoice() {
        listOf(tool(), tool(UIMessagePart.Text("失败")),
            tool(UIMessagePart.Audio("file:///ordinary.wav")), tool(voice(), name = "other_tool")).forEach { item ->
            assertTrue(listOf(item).groupMessageParts().none { it is MessagePartBlock.ContentBlock })
        }
    }

    @Test fun voiceAttachmentReferencesInsideNestedToolsRemainDiscoverableForBackupAndCleanup() {
        val audio = voice()
        assertEquals(setOf(audio.url), listOf(tool(tool(audio))).localFileUrls())
        assertEquals(audio.metadata, ((tool(audio).copy(output = listOf(audio.copy(url = "file:///copied.wav"))))
            .output.single() as UIMessagePart.Audio).metadata)
    }

    @Test fun voiceOnlyProjectionHasOneBubbleNoEmptyProseOrToolCardAndPreservesOriginalDetails() {
        val reasoning = UIMessagePart.Reasoning("synthetic reasoning")
        val originalTool = tool(voice())
        val source = listOf(reasoning, UIMessagePart.Text("  \n"), originalTool, UIMessagePart.Text(""))
        val before = snapshots.encodeToString(source)
        val rows = source.orbisVoiceNoteDisplay()!!
        assertEquals(1, rows.size)
        val row = rows.single() as OrbisVoiceNoteDisplayItem.Voice
        assertEquals(listOf(reasoning, originalTool), row.details)
        assertEquals(2, row.partIndex)
        assertEquals(0, row.outputIndex)
        assertSame(originalTool.output.single(), row.audio)
        assertEquals(before, snapshots.encodeToString(source))
    }

    @Test fun mixedReplyKeepsOtherActionsReasoningAndTextInOrderAroundIndependentVoices() {
        val reasoning = UIMessagePart.Reasoning("keep reasoning with normal work")
        val other = tool(UIMessagePart.Text("other result"), name = "other_tool")
        val before = UIMessagePart.Text("before")
        val after = UIMessagePart.Text("after")
        val rows = listOf(reasoning, other, before, tool(voice()), after).orbisVoiceNoteDisplay()!!
        assertEquals(3, rows.size)
        assertEquals(listOf(reasoning, other, before), (rows[0] as OrbisVoiceNoteDisplayItem.Content).parts)
        assertEquals(1, (rows[1] as OrbisVoiceNoteDisplayItem.Voice).details.size)
        assertEquals(listOf(after), (rows[2] as OrbisVoiceNoteDisplayItem.Content).parts)
    }

    @Test fun failureDenialPendingMixedOutputAndOtherToolsNeverBecomeHiddenSuccess() {
        val variants = listOf(tool(), tool(UIMessagePart.Text("failed")),
            tool(voice(), UIMessagePart.Text("partial failure")),
            tool(voice()).copy(approvalState = ToolApprovalState.Denied("denied")),
            tool(voice()).copy(approvalState = ToolApprovalState.Pending),
            tool().withHostToolFailure(HostToolFailure.INTERRUPTED),
            tool(voice(), name = "other_tool"))
        variants.forEach { item ->
            assertTrue(item.successfulOrbisVoiceNotes().isEmpty())
            assertNull(listOf(item).orbisVoiceNoteDisplay())
            val rows = listOf(tool(voice()), item).orbisVoiceNoteDisplay()!!
            assertEquals(listOf(item), (rows.last() as OrbisVoiceNoteDisplayItem.Content).parts)
        }
    }

    @Test fun multipleVoicesHaveIndependentStableIdentitiesAndNoProviderMessageDuplication() {
        val a = voice("first")
        val b = voice("second")
        val source = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool(a, b)))
        val rows = source.parts.orbisVoiceNoteDisplay()!!.filterIsInstance<OrbisVoiceNoteDisplayItem.Voice>()
        assertEquals(2, rows.size)
        assertNotEquals(a.voiceNoteId(), b.voiceNoteId())
        assertNotEquals(a.voiceNotePlaybackKey(source.id.toString(), rows[0].occurrenceKey),
            b.voiceNotePlaybackKey(source.id.toString(), rows[1].occurrenceKey))
        val request = source.withVoiceNoteTranscripts()
        assertEquals(1, request.parts.size)
        assertEquals(2, (request.parts.single() as UIMessagePart.Tool).output.size)
        assertEquals(source.id, request.id)
    }

    @Test fun persistedIdentityAndPlayedStateSurviveSerializationAndBackupUrlRelocation() {
        val audio = voice()
        val source = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool(audio)))
        val key = audio.voiceNotePlaybackKey(source.id.toString(), "0:0")
        val played = source.withVoiceNotePlayed(0, 0, key)
        val restored = Json.decodeFromString<UIMessage>(Json.encodeToString(played))
        val savedAudio = (restored.parts.single() as UIMessagePart.Tool).output.single() as UIMessagePart.Audio
        val relocated = savedAudio.copy(url = "file:///different-device/upload/restored.wav")
        assertTrue(relocated.voiceNotePlayed())
        assertEquals(audio.voiceNoteId(), relocated.voiceNoteId())
        assertEquals(key, relocated.voiceNotePlaybackKey(restored.id.toString(), "0:0"))
        assertFalse(audio.voiceNotePlayed())
        assertEquals(source.withVoiceNoteTranscripts(), played.withVoiceNoteTranscripts())
    }

    @Test fun narrowPlayedEditPreservesLatestTextAndRejectsStaleOrWrongTargets() {
        val audio = voice()
        val source = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool(audio)))
        val node = MessageNode.of(source)
        val edit = OrbisVoiceNotePlayedEdit(node.id, source.id, 0, 0, audio.voiceNotePlaybackKey(source.id.toString(), "0:0"))
        val latest = source.copy(parts = source.parts + UIMessagePart.Text("new streaming text"))
        val saved = edit.applyTo(latest)
        assertEquals(latest.parts.last(), saved.parts.last())
        assertTrue(((saved.parts.first() as UIMessagePart.Tool).output.single() as UIMessagePart.Audio).voiceNotePlayed())
        assertSame(saved, edit.applyTo(saved))
        assertSame(latest, edit.copy(expectedPlaybackKey = "wrong").applyTo(latest))
        assertSame(latest, edit.copy(partIndex = 99).applyTo(latest))
        val other = UIMessage(role = MessageRole.ASSISTANT, parts = source.parts)
        assertSame(other, edit.applyTo(other))
        val replaced = source.copy(parts = listOf(tool(voice("replacement"))))
        assertSame(replaced, edit.applyTo(replaced))
    }

    @Test fun legacyAudioUsesStableSlotAndMalformedIdentityCannotThrowOrImpersonatePlayedState() {
        val legacy = UIMessagePart.Audio("file:///old.wav", buildJsonObject {
            put("orbis_voice_note", true); put("transcript", "legacy")
            put("voice_note_id", JsonObject(emptyMap())); put("voice_note_played", "true")
        })
        assertNull(legacy.voiceNoteId())
        assertFalse(legacy.voiceNotePlayed())
        assertEquals(legacy.voiceNotePlaybackKey("msg", "2:0"), legacy.copy(url = "file:///new.wav").voiceNotePlaybackKey("msg", "2:0"))
        assertNotEquals(legacy.voiceNotePlaybackKey("msg", "2:0"), legacy.voiceNotePlaybackKey("msg", "2:1"))
        val direct = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(legacy))
        val changed = direct.withVoiceNotePlayed(0, null, legacy.voiceNotePlaybackKey(direct.id.toString(), "0:direct"))
        assertTrue((changed.parts.single() as UIMessagePart.Audio).voiceNotePlayed())
    }

    @Test fun committedHeardStateSurvivesStaleStreamingSnapshotWithoutCopyingOtherCurrentChanges() {
        val audio = voice()
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(tool(audio)))
        val node = MessageNode.of(message)
        val snapshot = Conversation(assistantId = kotlin.uuid.Uuid.random(), messageNodes = listOf(node))
        val playedMessage = message.withVoiceNotePlayed(0, 0, audio.voiceNotePlaybackKey(message.id.toString(), "0:0"))
        val current = snapshot.copy(title = "current title must not replace snapshot", messageNodes = listOf(node.copy(messages = listOf(playedMessage))))
        val streaming = snapshot.copy(messageNodes = listOf(node.copy(messages = listOf(message.copy(parts = message.parts + UIMessagePart.Text("new stream"))))))
        val merged = withCommittedVoiceNotePlayed(streaming, current)
        assertEquals(streaming.title, merged.title)
        assertEquals(streaming.currentMessages.single().parts.last(), merged.currentMessages.single().parts.last())
        assertTrue(((merged.currentMessages.single().parts.first() as UIMessagePart.Tool).output.single() as UIMessagePart.Audio).voiceNotePlayed())
        assertSame(merged, withCommittedVoiceNotePlayed(merged, current))
        assertSame(streaming, withCommittedVoiceNotePlayed(streaming, current.copy(id = kotlin.uuid.Uuid.random())))
        val replacement = streaming.copy(messageNodes = listOf(node.copy(messages = listOf(message.copy(parts = listOf(tool(voice("new note"))))))))
        assertSame(replacement, withCommittedVoiceNotePlayed(replacement, current))
    }

    @Test fun committedPlaybackMergeCoversDirectAndNestedNotesButNeverInventsRemovedAudio() {
        val a = voice("a")
        val b = voice("b")
        fun played(audio: UIMessagePart.Audio) = audio.copy(metadata = JsonObject(audio.metadata!! + ("voice_note_played" to JsonPrimitive(true))))
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(a, tool(tool(b))))
        val node = MessageNode.of(message)
        val snapshot = Conversation(assistantId = kotlin.uuid.Uuid.random(), messageNodes = listOf(node))
        val current = snapshot.copy(messageNodes = listOf(node.copy(messages = listOf(message.copy(parts = listOf(played(a), tool(tool(played(b)))))))))
        val merged = withCommittedVoiceNotePlayed(snapshot, current).currentMessages.single()
        assertTrue((merged.parts[0] as UIMessagePart.Audio).voiceNotePlayed())
        assertTrue((((merged.parts[1] as UIMessagePart.Tool).output.single() as UIMessagePart.Tool).output.single() as UIMessagePart.Audio).voiceNotePlayed())
        val removed = snapshot.copy(messageNodes = listOf(node.copy(messages = listOf(message.copy(parts = listOf(UIMessagePart.Text("removed")))))))
        assertSame(removed, withCommittedVoiceNotePlayed(removed, current))
    }

    @Test fun finishTurnVoiceNoteGatingAndSubsequentTurnProtocolClosureStaySafe() {
        val finishAudio = UIMessagePart.Audio(
            "file:///synthetic/upload/finish.wav",
            orbisVoiceNoteMetadata("晚安，早点睡", "晚安，早点睡", 2100, finishTurn = true),
        )
        val normalAudio = voice("普通语音条")
        val finishTool = tool(finishAudio)
        val normalTool = tool(normalAudio)
        val failedTool = tool(UIMessagePart.Text("语音条生成失败"))
        val deniedTool = tool(finishAudio).copy(approvalState = ToolApprovalState.Denied("拒绝"))
        val pendingTool = tool(finishAudio).copy(approvalState = ToolApprovalState.Pending)
        val otherTool = tool(UIMessagePart.Text("ok"), name = "orbis_memory")

        // 1. Single successful finish_turn=true voice note -> ends turn cleanly
        val finishMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("哄她睡觉"), finishTool),
            orbisVoiceNoteTurnFinished = true,
        )
        assertTrue(shouldFinishTurnAfterVoiceNoteTools(listOf(finishTool), finishMsg, hasPendingCompaction = false, emitTerminalEvidence = false))

        // 2. Two voice notes in one batch where the second requests finish_turn=true -> ends turn cleanly
        val pairMsg = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(normalTool, finishTool), orbisVoiceNoteTurnFinished = true)
        assertTrue(shouldFinishTurnAfterVoiceNoteTools(listOf(normalTool, finishTool), pairMsg, hasPendingCompaction = false, emitTerminalEvidence = false))

        // 2b. Deferred folded tool `orbis_tool_call` forwarding orbis_voice_note -> recognized by both host name & persisted proxy metadata!
        val foldedVoiceTool = UIMessagePart.Tool(
            toolCallId = "call_folded_1",
            toolName = "orbis_tool_call",
            input = """{"name":"orbis_voice_note","arguments":{"text":"晚安，早点睡","finish_turn":true}}""",
            output = listOf(finishAudio),
        )
        val foldedMsg = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(foldedVoiceTool), orbisVoiceNoteTurnFinished = true)
        assertTrue(shouldFinishTurnAfterVoiceNoteTools(listOf(foldedVoiceTool), foldedMsg, false, false))
        assertTrue(
            shouldFinishTurnAfterVoiceNoteTools(
                executedTools = listOf(foldedVoiceTool),
                currentAssistantMessage = foldedMsg,
                hasPendingCompaction = false,
                emitTerminalEvidence = false,
                resolvedToolNamesByCallId = mapOf("call_folded_1" to "orbis_voice_note"),
            )
        )
        // UI display also recognizes folded voice note natively
        assertEquals(1, foldedMsg.parts.orbisVoiceNoteDisplay()!!.size)

        // 3. Normal finish_turn=false -> continues normally so AI can write text
        val normalMsg = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(normalTool))
        assertFalse(shouldFinishTurnAfterVoiceNoteTools(listOf(normalTool), normalMsg, hasPendingCompaction = false, emitTerminalEvidence = false))

        // 4. Failures, denials, pending approvals, mixed non-voice batches, approval resume with earlier failed peer,
        //    compaction, ST route gate, or terminal-evidence runners NEVER finish early
        assertFalse(shouldFinishTurnAfterVoiceNoteTools(listOf(failedTool), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(failedTool)), false, false))
        assertFalse(shouldFinishTurnAfterVoiceNoteTools(listOf(deniedTool), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(deniedTool)), false, false))
        assertFalse(shouldFinishTurnAfterVoiceNoteTools(listOf(pendingTool), UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pendingTool)), false, false))
        val mixedMsg = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(otherTool, finishTool))
        assertFalse(shouldFinishTurnAfterVoiceNoteTools(listOf(otherTool, finishTool), mixedMsg, false, false))
        // Approval resume: only `finishTool` ran on resume, while `otherTool` already failed earlier in the same trailing batch -> MUST return false!
        assertFalse(shouldFinishTurnAfterVoiceNoteTools(listOf(finishTool), mixedMsg, false, false))
        // ST route gate (`allowEarlyFinishForRoute = false`): keeps normal tool continuation!
        assertFalse(shouldFinishTurnAfterVoiceNoteTools(listOf(finishTool), finishMsg, false, false, allowEarlyFinishForRoute = false))
        assertFalse(shouldFinishTurnAfterVoiceNoteTools(listOf(finishTool), finishMsg, hasPendingCompaction = true, emitTerminalEvidence = false))
        assertFalse(shouldFinishTurnAfterVoiceNoteTools(listOf(finishTool), finishMsg, hasPendingCompaction = false, emitTerminalEvidence = true))

        // 5. UI display keeps ONLY the clean native bubble (zero extra prose!)
        val displayRows = finishMsg.parts.orbisVoiceNoteDisplay()!!
        assertEquals(1, displayRows.size)
        assertTrue(displayRows.single() is OrbisVoiceNoteDisplayItem.Voice)

        // 6. Request-list projection:
        //    - In-progress last message stays open (NO closing text appended)
        val inProgress = listOf(UIMessage.user("晚安"), finishMsg).withVoiceNoteTranscripts()
        assertEquals(2, inProgress[1].parts.size)
        assertTrue(inProgress[1].parts.last() is UIMessagePart.Tool)

        //    - Non-early-finished mixed batch (`orbisVoiceNoteTurnFinished = false`) NEVER gets falsely closed!
        val mixedHistory = listOf(UIMessage.user("晚安"), mixedMsg, UIMessage.user("明天见")).withVoiceNoteTranscripts()
        assertEquals(2, mixedHistory[1].parts.size)
        assertTrue(mixedHistory[1].parts.last() is UIMessagePart.Tool)

        //    - Actually early-finished historical turn (`orbisVoiceNoteTurnFinished = true`) followed by a next user turn
        //      appends faithful closing text on request copy ONLY
        val nextTurn = listOf(UIMessage.user("晚安"), finishMsg, UIMessage.user("明天见")).withVoiceNoteTranscripts()
        val closedParts = nextTurn[1].parts
        assertEquals(3, closedParts.size)
        assertEquals("[语音条回复] 晚安，早点睡", (closedParts.last() as UIMessagePart.Text).text)
        // Stored original message remains untouched (still 2 parts with original Audio!)
        assertEquals(2, finishMsg.parts.size)
        assertSame(finishAudio, (finishMsg.parts[1] as UIMessagePart.Tool).output.single())
        // Idempotent when projected twice
        assertEquals(nextTurn, nextTurn.withVoiceNoteTranscripts())

        //    - If AI already wrote prose after the voice note, never append duplicate closing text
        val withProse = finishMsg.copy(parts = finishMsg.parts + UIMessagePart.Text("快盖好被子"))
        val nextWithProse = listOf(UIMessage.user("晚安"), withProse, UIMessage.user("好")).withVoiceNoteTranscripts()
        assertEquals(3, nextWithProse[1].parts.size)
        assertEquals("快盖好被子", (nextWithProse[1].parts.last() as UIMessagePart.Text).text)

        //    - Empty-transcript send_audio uses neutral fallback without inventing words
        val silentFinishAudio = UIMessagePart.Audio(
            "file:///synthetic/upload/clip.wav",
            orbisVoiceNoteMetadata("", "", 1500, finishTurn = true),
        )
        val silentTool = tool(silentFinishAudio, name = "orbis_send_audio")
        val silentTurn = listOf(
            UIMessage.user("发这段音频"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(silentTool), orbisVoiceNoteTurnFinished = true),
            UIMessage.user("收到"),
        ).withVoiceNoteTranscripts()
        assertEquals("[已发送语音条]", (silentTurn[1].parts.last() as UIMessagePart.Text).text)

        //    - Playing the voice note never changes projected request bytes (prefix-cache stability)
        val key = finishAudio.voiceNotePlaybackKey(finishMsg.id.toString(), "1:0")
        val playedMsg = finishMsg.withVoiceNotePlayed(1, 0, key)
        assertEquals(
            listOf(UIMessage.user("晚安"), finishMsg, UIMessage.user("明天见")).withVoiceNoteTranscripts()[1].parts,
            listOf(UIMessage.user("晚安"), playedMsg, UIMessage.user("明天见")).withVoiceNoteTranscripts()[1].parts,
        )
    }

    @Test fun finishTurnVoiceNoteClosedHistorySerializesLegallyAcrossOpenAiClaudeAndGoogle() {
        val finishAudio = UIMessagePart.Audio(
            "file:///synthetic/upload/finish.wav",
            orbisVoiceNoteMetadata("晚安，明天见", "晚安，明天见", 1800, finishTurn = true),
        )
        val finishTool = UIMessagePart.Tool(
            toolCallId = "call_vn_1",
            toolName = "orbis_voice_note",
            input = """{"text":"晚安，明天见","finish_turn":true}""",
            output = listOf(finishAudio),
        )
        val history = listOf(
            UIMessage.user("我要睡啦"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(finishTool), orbisVoiceNoteTurnFinished = true),
            UIMessage.user("早安！"),
        ).withVoiceNoteTranscripts()

        // 1. OpenAI / DeepSeek Chat Completions: [user, assistant(tool_calls), tool, assistant("[语音条回复] ..."), user]
        val openAiApi = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val openAiBuild = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val openAiBody = openAiBuild.invoke(
            openAiApi,
            history,
            TextGenerationParams(model = Model(modelId = "gpt-test")),
            ProviderSetting.OpenAI(baseUrl = "http://127.0.0.1:1/v1"),
            false,
        ) as JsonObject
        val openAiRoles = openAiBody["messages"]!!.jsonArray.map { it.jsonObject["role"]!!.jsonPrimitive.content }
        assertEquals(listOf("user", "assistant", "tool", "assistant", "user"), openAiRoles)
        assertTrue(openAiBody["messages"]!!.jsonArray[3].jsonObject["content"]!!.jsonPrimitive.content.contains("晚安，明天见"))

        // 2. Claude Messages API: strict user/assistant alternation (no consecutive user messages!)
        val claudeProvider = ClaudeProvider(OkHttpClient())
        val claudeBuild = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessages",
            List::class.java,
            Boolean::class.javaPrimitiveType,
            me.rerere.ai.provider.ClaudePromptCacheTtl::class.java,
        ).apply { isAccessible = true }
        val claudeMsgs = claudeBuild.invoke(
            claudeProvider,
            history,
            false,
            me.rerere.ai.provider.ClaudePromptCacheTtl.FIVE_MINUTES,
        ) as JsonArray
        val claudeRoles = claudeMsgs.map { it.jsonObject["role"]!!.jsonPrimitive.content }
        assertEquals(listOf("user", "assistant", "user", "assistant", "user"), claudeRoles)

        // 3. Google Gemini API: strict user/model alternation (no consecutive user turns!)
        val googleProvider = GoogleProvider(OkHttpClient())
        val googleBuild = GoogleProvider::class.java.getDeclaredMethod(
            "buildContents",
            List::class.java,
        ).apply { isAccessible = true }
        val googleContents = googleBuild.invoke(googleProvider, history) as JsonArray
        val googleRoles = googleContents.map { it.jsonObject["role"]!!.jsonPrimitive.content }
        assertEquals(listOf("user", "model", "user", "model", "user"), googleRoles)
    }

    @Test fun voiceNoteToolRejectsMalformedFinishTurnAndKeepsApprovalRevision() = runTest {
        val dummyNotes = OrbisVoiceNotes::class.java.getDeclaredConstructor(
            android.content.Context::class.java,
            me.rerere.rikkahub.data.files.FilesManager::class.java,
        )
        // Only check parameter validation before TTS synthesis runs (no Android Context/FilesManager invoked)
        val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
        val notes = unsafe.allocateInstance(OrbisVoiceNotes::class.java) as OrbisVoiceNotes
        val tool = createOrbisVoiceNoteTool(notes) { Settings() }

        assertEquals("voice-note-v1", tool.hostApproval?.revision)
        val schema = tool.parameters() as me.rerere.ai.core.InputSchema.Obj
        assertTrue("finish_turn" in schema.properties)

        // String "true" or integer 1 must be rejected cleanly without calling TTS
        for (bad in listOf(JsonPrimitive("true"), JsonPrimitive(1), JsonArray(emptyList()))) {
            val out = tool.execute(buildJsonObject {
                put("text", "你好")
                put("finish_turn", bad)
            })
            val msg = (out.single() as UIMessagePart.Text).text
            assertTrue("Expected finish_turn validation error, got: $msg", msg.contains("finish_turn"))
        }
    }

    @Test fun voiceNoteFinishGatewayReleaseUsesStopNotAbnormalFinish() = runTest {
        val stopped = mutableListOf<String>()
        val resultSt = me.rerere.rikkahub.service.finishTerminatedGatewayRequests(
            requests = listOf("req_step1_old", "req_step2_voice"),
            advertised = { true },
            sameScope = { _, _ -> true },
            probe = { req ->
                if (req == "req_step1_old") me.rerere.rikkahub.service.GatewayStopProbe.NOT_CURRENT
                else me.rerere.rikkahub.service.GatewayStopProbe.CAN_STOP
            },
            finish = { req, _ ->
                stopped += req
                true
            },
        )
        assertTrue(resultSt.attempted)
        assertEquals(2, resultSt.checked)
        assertEquals(1, resultSt.retired)
        assertFalse(resultSt.mustKeepPaused)
        assertEquals(listOf("req_step2_voice"), stopped)

        var directCalls = 0
        val resultDirect = me.rerere.rikkahub.service.finishTerminatedGatewayRequests(
            requests = listOf("direct_req"),
            advertised = { false },
            sameScope = { _, _ -> true },
            probe = { directCalls++; me.rerere.rikkahub.service.GatewayStopProbe.CAN_STOP },
            finish = { _, _ -> directCalls++; true },
        )
        assertFalse(resultDirect.attempted)
        assertFalse(resultDirect.mustKeepPaused)
        assertEquals(0, directCalls)
    }

    @Test fun voiceMatrixTwelveShapesLongTranscriptCostCapAndStRouteGate() {
        fun voicePart(id: String, text: String, finish: Boolean): UIMessagePart.Tool {
            val audio = UIMessagePart.Audio("file:///synthetic/$id.wav", orbisVoiceNoteMetadata(text, text, 1200L, id, finish))
            val name = if (text.isEmpty()) "orbis_send_audio" else "orbis_voice_note"
            val input = if (text.isEmpty()) """{"path":"/workspace/s.wav","finish_turn":$finish}"""
            else """{"text":"$text","finish_turn":$finish}"""
            return UIMessagePart.Tool(id, name, input, listOf(audio))
        }
        val a = voicePart("call_a", "Avoice", true)
        val b = voicePart("call_b", "Bvoice", false)
        val d = voicePart("call_d", "", true)
        val e = voicePart("call_e", "", false)
        val prose = UIMessagePart.Text("realprose")
        val blank = UIMessagePart.Text("  ")
        val other = UIMessagePart.Tool("call_x", "orbis_memory", "{}", listOf(UIMessagePart.Text("memory")))
        val reason = UIMessagePart.Reasoning("synth")

        val expectedGate = mapOf(
            // Single-step executedTools=mid.getTools() (same call shape as VoiceMatrix.java):
            // pairLast has [b, reason, a]; if both b and a claim to be one batch split by reasoning, gate fails closed (false).
            // Real 2-step runtime (step 1 ran b, step 2 runs only [a]) is verified explicitly below -> true!
            "pairLast" to (listOf(b, reason, a) to false),
            "postblank" to (listOf(a, blank) to true),
            "single" to (listOf(a) to true),
            "pair" to (listOf(a, b) to true),
            "pretext" to (listOf(prose, a) to true),
            "posttext" to (listOf(a, prose) to false),
            "silent" to (listOf(d) to true),
            "mixedSilent" to (listOf(a, e) to true),
            "mixedTool" to (listOf(other, a) to false),
            "splitReasoning" to (listOf(a, reason, b) to false),
            "splitProse" to (listOf(a, prose, b) to false),
            "splitBlank" to (listOf(a, blank, b) to true),
        )

        val claudeProvider = ClaudeProvider(OkHttpClient())
        val claudeBuild = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessages", List::class.java, Boolean::class.javaPrimitiveType,
            me.rerere.ai.provider.ClaudePromptCacheTtl::class.java,
        ).apply { isAccessible = true }
        val googleProvider = GoogleProvider(OkHttpClient())
        val googleBuild = GoogleProvider::class.java.getDeclaredMethod("buildContents", List::class.java).apply { isAccessible = true }

        fun assertLegalAlternation(caseName: String, projected: List<UIMessage>) {
            assertTrue("Case $caseName must append closing text", projected[1].parts.last() is UIMessagePart.Text)
            val claudeRoles = (claudeBuild.invoke(claudeProvider, projected, false, me.rerere.ai.provider.ClaudePromptCacheTtl.FIVE_MINUTES) as JsonArray)
                .map { it.jsonObject["role"]!!.jsonPrimitive.content }
            for (i in 1 until claudeRoles.size) {
                assertFalse("Case $caseName has consecutive user roles on Claude: $claudeRoles", claudeRoles[i - 1] == "user" && claudeRoles[i] == "user")
            }
            val googleRoles = (googleBuild.invoke(googleProvider, projected) as JsonArray)
                .map { it.jsonObject["role"]!!.jsonPrimitive.content }
            for (i in 1 until googleRoles.size) {
                assertFalse("Case $caseName has consecutive user roles on Google: $googleRoles", googleRoles[i - 1] == "user" && googleRoles[i] == "user")
            }
        }

        for ((name, spec) in expectedGate) {
            val (parts, wantGate) = spec
            val rawMid = UIMessage(role = MessageRole.ASSISTANT, parts = parts)
            val gate = shouldFinishTurnAfterVoiceNoteTools(rawMid.getTools(), rawMid, false, false)
            assertEquals("Case $name gate mismatch", wantGate, gate)

            // Only actually early-finished turns get orbisVoiceNoteTurnFinished = true
            val persisted = rawMid.copy(orbisVoiceNoteTurnFinished = gate)
            val projected = listOf(UIMessage.user("start"), persisted, UIMessage.user("next")).withVoiceNoteTranscripts()
            if (gate) {
                assertLegalAlternation(name, projected)
            } else {
                // Non-early-finished turns MUST NOT synthesize a bogus [语音条回复]
                assertFalse("Case $name must NOT synthesize closing text", projected[1].parts.filterIsInstance<UIMessagePart.Text>().any { it.text.startsWith("[语音条回复]") })
            }
        }

        // Real 2-step runtime: step 1 ran b (finish=false), step 2 emits reason + a (finish=true) with originalBatchToolCallIds={call_a}
        val twoStepPairLast = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(b, reason, a))
        assertTrue(
            shouldFinishTurnAfterVoiceNoteTools(
                executedTools = listOf(a),
                currentAssistantMessage = twoStepPairLast,
                hasPendingCompaction = false,
                emitTerminalEvidence = false,
                originalBatchToolCallIds = setOf("call_a"),
            )
        )
        val twoStepProjected = listOf(
            UIMessage.user("start"),
            twoStepPairLast.copy(orbisVoiceNoteTurnFinished = true),
            UIMessage.user("next"),
        ).withVoiceNoteTranscripts()
        assertEquals("[语音条回复] Avoice", (twoStepProjected[1].parts.last() as UIMessagePart.Text).text)
        assertLegalAlternation("twoStepPairLast", twoStepProjected)

        // Real 2-step splitReasoning / splitProse: step 2 runs only b (finish=false) -> MUST NOT early-finish!
        assertFalse(
            shouldFinishTurnAfterVoiceNoteTools(
                executedTools = listOf(b),
                currentAssistantMessage = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(a, reason, b)),
                hasPendingCompaction = false,
                emitTerminalEvidence = false,
                originalBatchToolCallIds = setOf("call_b"),
            )
        )
        assertFalse(
            shouldFinishTurnAfterVoiceNoteTools(
                executedTools = listOf(b),
                currentAssistantMessage = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(a, prose, b)),
                hasPendingCompaction = false,
                emitTerminalEvidence = false,
                originalBatchToolCallIds = setOf("call_b"),
            )
        )

        // 32k transcript preview cap: closing text stays bounded and does NOT copy 32,000 chars a 3rd time
        val longBody = "语".repeat(32_000)
        val longAudio = UIMessagePart.Audio("file:///synthetic/clip.wav", orbisVoiceNoteMetadata(longBody, longBody, 1200L, "call_32k", true))
        val longTool = UIMessagePart.Tool("call_32k", "orbis_send_audio", """{"path":"/workspace/c.wav","transcript":"$longBody","finish_turn":true}""", listOf(longAudio))
        val longProjected = listOf(
            UIMessage.user("start"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(longTool), orbisVoiceNoteTurnFinished = true),
            UIMessage.user("next"),
        ).withVoiceNoteTranscripts()
        val closing = (longProjected[1].parts.last() as UIMessagePart.Text).text
        assertTrue("Closing preview must be concise, got len=${closing.length}", closing.length < 260)
        assertTrue(closing.contains("完整转写见上方工具结果"))

        // ST & unverified custom route gate:
        // - Official direct providers (api.openai.com / api.deepseek.com / native Claude / Google) allow early finish
        // - Cold-start unknown custom / loopback / reverse-proxy hosts (even with ALL X-ST-* headers stripped!) FAIL CLOSED
        // - Reserved X-ST-Thread-ID on an official direct host does NOT falsely count as ST evidence
        val assistant = Assistant(name = "Test")
        val model = Model(modelId = "stiller-rikka")
        val directProvider = ProviderSetting.OpenAI(apiKey = "sk-direct", baseUrl = "https://api.openai.com/v1")
        assertFalse(
            me.rerere.rikkahub.data.ai.isStGatewayRouteForVoiceNoteEarlyFinish(
                provider = directProvider,
                assistant = assistant,
                model = model,
                observedGatewayRequests = emptyList(),
                gatewayImageTurn = me.rerere.ai.util.GatewayImageTurn(),
                attachmentMaterialTurn = me.rerere.ai.util.AttachmentMaterialTurn(),
            )
        )
        assertFalse(
            me.rerere.rikkahub.data.ai.isStGatewayRouteForVoiceNoteEarlyFinish(
                provider = ProviderSetting.Claude(apiKey = "sk-ant"),
                assistant = assistant,
                model = model,
                observedGatewayRequests = emptyList(),
                gatewayImageTurn = me.rerere.ai.util.GatewayImageTurn(),
                attachmentMaterialTurn = me.rerere.ai.util.AttachmentMaterialTurn(),
            )
        )
        assertFalse(
            me.rerere.rikkahub.data.ai.isStGatewayRouteForVoiceNoteEarlyFinish(
                provider = ProviderSetting.Google(apiKey = "sk-g"),
                assistant = assistant,
                model = model,
                observedGatewayRequests = emptyList(),
                gatewayImageTurn = me.rerere.ai.util.GatewayImageTurn(),
                attachmentMaterialTurn = me.rerere.ai.util.AttachmentMaterialTurn(),
            )
        )
        // Reserved X-ST-Thread-ID header is stripped/rebuilt by OrbisSourceHeaders and not ST auth evidence on direct OpenAI
        assertFalse(
            me.rerere.rikkahub.data.ai.isStGatewayRouteForVoiceNoteEarlyFinish(
                provider = directProvider,
                assistant = assistant.copy(customHeaders = listOf(me.rerere.ai.provider.CustomHeader("X-ST-Thread-ID", "orbis:1"))),
                model = model,
                observedGatewayRequests = emptyList(),
                gatewayImageTurn = me.rerere.ai.util.GatewayImageTurn(),
                attachmentMaterialTurn = me.rerere.ai.util.AttachmentMaterialTurn(),
            )
        )
        // Explicit X-ST-Source-Kind disables early finish even on direct host
        assertTrue(
            me.rerere.rikkahub.data.ai.isStGatewayRouteForVoiceNoteEarlyFinish(
                provider = directProvider,
                assistant = assistant.copy(customHeaders = listOf(me.rerere.ai.provider.CustomHeader("X-ST-Source-Kind", "human"))),
                model = model,
                observedGatewayRequests = emptyList(),
                gatewayImageTurn = me.rerere.ai.util.GatewayImageTurn(),
                attachmentMaterialTurn = me.rerere.ai.util.AttachmentMaterialTurn(),
            )
        )
        // Cold-start custom / loopback / reverse-proxy endpoint with ZERO X-ST-* headers MUST fail closed!
        val strippedProxySt = ProviderSetting.OpenAI(apiKey = "sk-stripped-proxy", baseUrl = "http://127.0.0.1:18905/v1")
        assertTrue(
            me.rerere.rikkahub.data.ai.isStGatewayRouteForVoiceNoteEarlyFinish(
                provider = strippedProxySt,
                assistant = assistant,
                model = model,
                observedGatewayRequests = emptyList(),
                gatewayImageTurn = me.rerere.ai.util.GatewayImageTurn(),
                attachmentMaterialTurn = me.rerere.ai.util.AttachmentMaterialTurn(),
            )
        )
        val unknownRelay = ProviderSetting.OpenAI(apiKey = "sk-relay", baseUrl = "https://my-custom-proxy.example.com/v1")
        assertTrue(
            me.rerere.rikkahub.data.ai.isStGatewayRouteForVoiceNoteEarlyFinish(
                provider = unknownRelay,
                assistant = assistant,
                model = model,
                observedGatewayRequests = emptyList(),
                gatewayImageTurn = me.rerere.ai.util.GatewayImageTurn(),
                attachmentMaterialTurn = me.rerere.ai.util.AttachmentMaterialTurn(),
            )
        )

        // Multi-step same-bubble batch ID persistence (seq=14605 Finding ①):
        // 1. Step 1 = orbis_memory, Step 2 = orbis_voice_note(finish=true) merged in same bubble with NO text between them!
        val memThenVoice = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(other, a),
            orbisVoiceNoteTurnFinished = true,
            orbisVoiceNoteFinishedToolCallIds = listOf("call_a"),
        )
        // Verify persisted fields survive JSON roundtrip!
        val roundtripJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; encodeDefaults = false }
        val encoded = roundtripJson.encodeToString(UIMessage.serializer(), memThenVoice)
        val decoded = roundtripJson.decodeFromString(UIMessage.serializer(), encoded)
        assertEquals(listOf("call_a"), decoded.orbisVoiceNoteFinishedToolCallIds)
        val memThenVoiceProj = listOf(UIMessage.user("start"), decoded, UIMessage.user("next")).withVoiceNoteTranscripts()
        assertEquals("[语音条回复] Avoice", (memThenVoiceProj[1].parts.last() as UIMessagePart.Text).text)
        assertLegalAlternation("memThenVoice", memThenVoiceProj)

        // 2. Step 1 = voice B (finish=false), Step 2 = voice A (finish=true) merged with NO text between them:
        //    Closing text includes ONLY Step 2 (Avoice), NEVER Step 1 (Bvoice); deleting A cancels closure!
        val voiceThenVoice = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(b, a),
            orbisVoiceNoteTurnFinished = true,
            orbisVoiceNoteFinishedToolCallIds = listOf("call_a"),
        )
        val vtvProj = listOf(UIMessage.user("start"), voiceThenVoice, UIMessage.user("next")).withVoiceNoteTranscripts()
        assertEquals("[语音条回复] Avoice", (vtvProj[1].parts.last() as UIMessagePart.Text).text)
        assertFalse((vtvProj[1].parts.last() as UIMessagePart.Text).text.contains("Bvoice"))
        val afterDeletingA = voiceThenVoice.copy(parts = listOf(b))
        val deletedProj = listOf(UIMessage.user("start"), afterDeletingA, UIMessage.user("next")).withVoiceNoteTranscripts()
        assertFalse(deletedProj[1].parts.last() is UIMessagePart.Text)

        // 2b. Same-batch pair [b(finish=false), a(finish=true)] with finishedIds=[call_b, call_a]:
        //     Deleting ONLY prior b keeps surviving finishing a closed cleanly (ZERO consecutive user/user on Claude & Google)!
        val sameBatchPair = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(b, a),
            orbisVoiceNoteTurnFinished = true,
            orbisVoiceNoteFinishedToolCallIds = listOf("call_b", "call_a"),
        )
        val afterDeletingPriorB = sameBatchPair.copy(parts = listOf(a))
        val delPriorProj = listOf(UIMessage.user("start"), afterDeletingPriorB, UIMessage.user("next")).withVoiceNoteTranscripts()
        assertEquals("[语音条回复] Avoice", (delPriorProj[1].parts.last() as UIMessagePart.Text).text)
        assertLegalAlternation("sameBatchPairDelPrior", delPriorProj)
        // Deleting finishing a leaves non-finishing b -> does NOT fabricate closure for b
        val afterDeletingEndA = sameBatchPair.copy(parts = listOf(b))
        val delEndProj = listOf(UIMessage.user("start"), afterDeletingEndA, UIMessage.user("next")).withVoiceNoteTranscripts()
        assertFalse(delEndProj[1].parts.last() is UIMessagePart.Text)

        // 3. Approval resume with failed non-voice peer separated by reasoning/prose:
        //    Persisted originalBatchToolCallIds = {call_x, call_a} catches the earlier failed peer -> gate = false!
        val separatedMixed = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(other, reason, a),
            orbisPendingApprovalBatchToolCallIds = listOf("call_x", "call_a"),
        )
        val decSep = roundtripJson.decodeFromString(
            UIMessage.serializer(),
            roundtripJson.encodeToString(UIMessage.serializer(), separatedMixed),
        )
        assertEquals(listOf("call_x", "call_a"), decSep.orbisPendingApprovalBatchToolCallIds)
        assertFalse(
            shouldFinishTurnAfterVoiceNoteTools(
                executedTools = listOf(a),
                currentAssistantMessage = decSep,
                hasPendingCompaction = false,
                emitTerminalEvidence = false,
                originalBatchToolCallIds = decSep.orbisPendingApprovalBatchToolCallIds!!.toSet(),
            )
        )
        // Legacy approval resume with empty persisted batch IDs fails closed!
        assertFalse(
            shouldFinishTurnAfterVoiceNoteTools(
                executedTools = listOf(a),
                currentAssistantMessage = separatedMixed,
                hasPendingCompaction = false,
                emitTerminalEvidence = false,
                originalBatchToolCallIds = emptySet(),
            )
        )
    }

    @Test fun userDirectVoiceNotesExtractStandaloneRowsAndIgnoreHiddenAudioObservations() {
        val userVoice = voice("我到学校门口了")
        val hiddenObservation = UIMessagePart.Audio(
            "file:///synthetic/upload/obs.wav",
            buildJsonObject { put("orbis_audio_observation_only", true) },
        )
        // Pure user voice note (with hidden observation attached) -> single standalone Voice row
        val pureRows = listOf(userVoice, hiddenObservation).orbisVoiceNoteDisplay()!!
        assertEquals(1, pureRows.size)
        val singleVoice = pureRows.single() as OrbisVoiceNoteDisplayItem.Voice
        assertSame(userVoice, singleVoice.audio)
        assertEquals(0, singleVoice.partIndex)
        assertNull(singleVoice.outputIndex)

        // User voice note + text -> standalone Voice row followed by prose Content row
        val mixedRows = listOf(userVoice, UIMessagePart.Text("马上进去了")).orbisVoiceNoteDisplay()!!
        assertEquals(2, mixedRows.size)
        assertTrue(mixedRows[0] is OrbisVoiceNoteDisplayItem.Voice)
        assertEquals(listOf(UIMessagePart.Text("马上进去了")), (mixedRows[1] as OrbisVoiceNoteDisplayItem.Content).parts)

        // Hidden observation alone never becomes a voice row
        assertNull(listOf(hiddenObservation).orbisVoiceNoteDisplay())
    }

    @Test fun mixedAssistantVoiceAndProseLiftsReasoningIntoCompactHeadersWithoutDuplicateProcessRows() {
        val r1 = UIMessagePart.Reasoning("先回一条语音")
        val v = tool(voice("听见了"))
        val r2 = UIMessagePart.Reasoning("再补两句文字")
        val prose = UIMessagePart.Text("你现在在学校门口吗？")

        val rawRows = listOf(r1, v, r2, prose).orbisVoiceNoteDisplay()!!
        assertEquals(3, rawRows.size)

        val rendered = me.rerere.rikkahub.ui.components.message.buildOrbisVoiceRenderedRows(
            rows = rawRows,
            liftProcessHeaders = true,
        )
        assertEquals(2, rendered.size)
        val voiceRow = rendered[0] as me.rerere.rikkahub.ui.components.message.OrbisVoiceRenderedRow.Voice
        assertEquals(1, voiceRow.leadingSteps.size)
        val proseRow = rendered[1] as me.rerere.rikkahub.ui.components.message.OrbisVoiceRenderedRow.Content
        assertEquals(1, proseRow.leadingSteps.size)
        assertEquals(listOf(prose), proseRow.bodyParts)
    }
}
