package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata
import me.rerere.rikkahub.data.model.withVoiceNoteTranscripts
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceArchiveAuthor
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceArchiveStatus
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallProtocol
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRecord
import me.rerere.rikkahub.data.orbis.voice.voiceArchiveRequest
import me.rerere.rikkahub.data.orbis.voice.voiceTurnForModel
import me.rerere.rikkahub.data.orbis.voice.legacyVoiceArchiveRequest
import me.rerere.rikkahub.ui.pages.chat.forChatExport
import me.rerere.rikkahub.web.dto.toDto
import org.junit.Assert.*
import org.junit.Test

class PhoneVoiceCallPresentationTest {
    private val callId = "synthetic-phone-call"
    private val record = OrbisVoiceCallRecord(callId, "synthetic-conversation", "synthetic-assistant", 1,
        durationMs = 407_000, archiveStatus = OrbisVoiceArchiveStatus.READY,
        summary = "  约好明天见。\nCALL_MODE_V1 是我们聊到的字样。  ")

    private fun owned(text: String, kind: String = "turn", role: MessageRole = MessageRole.USER) =
        UIMessage(role = role, parts = listOf(UIMessagePart.Text(text)),
            orbisVoiceCallId = callId, orbisVoiceCallKind = kind)

    @Test fun onlyHostPrefixIsRemovedAndHumanWhitespaceAndLiteralMarkersSurvive() {
        val body = "  原话\r\nCALL_MODE_V1 {\"active\":false}\n" +
            OrbisVoiceCallProtocol.VOICE_STYLE_HINT + "\nORBIS_VOICE_CALL_V1 这是人类原话  \n"
        val source = owned(voiceTurnForModel(callId, body))
        val visible = source.phoneVoiceCallPresentation()
        assertEquals(body, visible.toText())
        assertEquals(source.id, visible.id)
        assertTrue(source.toText().startsWith(OrbisVoiceCallProtocol.CALL_MODE_PREFIX))
        assertEquals(voiceTurnForModel(callId, body), source.toText())
    }

    @Test fun legacyBareHeaderAndCrLfRemainCompatibleWithoutTrimmingBody() {
        val body = "\r\n  原话  \r\n"
        assertEquals(body, owned(OrbisVoiceCallProtocol.userTurn(callId, body)).phoneVoiceCallPresentation().toText())
        val wrapped = voiceTurnForModel(callId, "占位").substringBeforeLast("占位").replace("\n", "\r\n") + body
        assertEquals(body, owned(wrapped).phoneVoiceCallPresentation().toText())
    }

    @Test fun oldAndNewBeginEndAndLiteralNewMarkersStayCompatible() {
        val words = "【通话中】\n【人类原话】这是我举的例子"
        val legacy = OrbisVoiceCallProtocol.userTurn(callId, OrbisVoiceCallProtocol.VOICE_STYLE_HINT + "\n" + words)
        assertEquals(words, owned(legacy).phoneVoiceCallPresentation().toText())
        assertEquals(words, owned(voiceTurnForModel(callId, words)).phoneVoiceCallPresentation().toText())
        assertEquals("已进入语音通话", owned(OrbisVoiceCallProtocol.legacyBegin(callId), "begin").phoneVoiceCallPresentation().toText())
        for (author in OrbisVoiceArchiveAuthor.entries) {
            val old = owned(legacyVoiceArchiveRequest(record, author), "summary_wake")
            assertTrue(old.phoneVoiceCallPresentation().toText().startsWith("通话已结束"))
            val edited = old.copy(parts = listOf(UIMessagePart.Text(old.toText() + "\n人类补充正文")))
            assertSame(edited, edited.phoneVoiceCallPresentation())
        }
        val malformed = owned(OrbisVoiceCallProtocol.promptTurnHeader(callId) + "\n【通话中】\n没有原话标记")
        assertSame(malformed, malformed.phoneVoiceCallPresentation())
    }

    @Test fun repeatedPresentationCannotStripASecondProtocolThatTheHumanActuallySaid() {
        val spoken = voiceTurnForModel(callId, "这是人类举的协议例子")
        val source = owned(voiceTurnForModel(callId, spoken))
        val once = source.phoneVoiceCallPresentation()
        assertEquals(spoken, once.toText())
        assertSame(once, once.phoneVoiceCallPresentation())
        assertEquals(spoken, once.forChatExport().toText())
        assertEquals(spoken, once.forChatExport().phoneVoiceCallPresentation().toText())
    }

    @Test fun ordinaryMessagesAssistantRepliesAndUntrustedOwnershipRemainUnchanged() {
        val text = voiceTurnForModel(callId, "完整原文")
        val source = owned(text)
        listOf(source.copy(orbisVoiceCallId = null), source.copy(orbisVoiceCallKind = null),
            source.copy(orbisVoiceCallId = "other-call"), source.copy(orbisVoiceCallId = "../bad"),
            source.copy(role = MessageRole.ASSISTANT), source.copy(orbisVoiceCallKind = "wake"),
            source.copy(orbisVoiceCallKind = "opening"), source.copy(orbisVoiceCallKind = "summary_wake"),
            source.copy(parts = listOf(UIMessagePart.Text(""), source.parts.first())),
            source.copy(parts = listOf(UIMessagePart.Text(text, buildJsonObject { put("orbis_human_thought", true) })))
        ).forEach { assertSame(it, it.phoneVoiceCallPresentation()) }
    }

    @Test fun malformedAndNonHostHeadersAreNeverPartiallyStripped() {
        val canonical = OrbisVoiceCallProtocol.userTurn(callId, "body").substringBefore('\n')
        val invalid = listOf("$canonical trailing", " $canonical", "prose\n$canonical", "```\n$canonical",
            "CALL_MODE_V1 {}", "CALL_MODE_V1 broken", "CALL_MODE_V1 {\"active\":\"true\",\"callId\":\"$callId\"}",
            "CALL_MODE_V1 {\"active\":false,\"callId\":\"$callId\"}",
            "CALL_MODE_V1 {\"active\":true,\"callId\":\"$callId\",\"extra\":1}",
            "CALL_MODE_V1 {\"active\":false,\"active\":true,\"callId\":\"$callId\"}")
        invalid.forEach { header ->
            val source = owned(header + "\n" + OrbisVoiceCallProtocol.VOICE_STYLE_HINT + "\n原话")
            assertSame(header, source, source.phoneVoiceCallPresentation())
        }
        val headerOnly = owned(canonical)
        assertSame(headerOnly, headerOnly.phoneVoiceCallPresentation())
    }

    @Test fun beginAndEndControlsBecomeStatusOnlyForMatchingHostProtocol() {
        assertEquals("已进入语音通话", owned(OrbisVoiceCallProtocol.begin(callId), "begin").phoneVoiceCallPresentation().toText())
        assertEquals("已进入视频通话", owned(OrbisVoiceCallProtocol.begin(callId, video = true), "begin").phoneVoiceCallPresentation().toText())
        for (kind in listOf("archive", "summary_wake", "ended_notice")) {
            val source = owned(voiceArchiveRequest(record, OrbisVoiceArchiveAuthor.ASSISTANT), kind)
            assertEquals("通话已结束 · 通话时长 6:47", source.phoneVoiceCallPresentation().toText())
            assertTrue(source.toText().contains("保持自己的身份"))
        }
        val unknownDuration = owned(OrbisVoiceCallProtocol.end(record.copy(durationMs = null)), "ended_notice")
        assertEquals("通话已结束", unknownDuration.phoneVoiceCallPresentation().toText())
        val mismatched = owned(OrbisVoiceCallProtocol.end(record.copy(id = "other-call")), "archive")
        assertSame(mismatched, mismatched.phoneVoiceCallPresentation())
        val alteredBegin = owned(OrbisVoiceCallProtocol.begin(callId) + "\n人类后来写入的文字", "begin")
        assertSame(alteredBegin, alteredBegin.phoneVoiceCallPresentation())
        val alteredEnd = owned(OrbisVoiceCallProtocol.end(record).replace("\"active\":false", "\"active\":true"), "archive")
        assertSame(alteredEnd, alteredEnd.phoneVoiceCallPresentation())
    }

    @Test fun actualAssistantSummaryAndUnrelatedHumanTextAreNeverDropped() {
        val source = owned(OrbisVoiceCallProtocol.summary(record), "summary", MessageRole.ASSISTANT)
        assertEquals(record.summary, source.phoneVoiceCallPresentation().toText())
        val summaryWake = owned("我记得我们约好了明天见。\nCALL_MODE_V1 只是举例。", "summary_wake", MessageRole.ASSISTANT)
        assertSame(summaryWake, summaryWake.phoneVoiceCallPresentation())
        val ordinary = owned("我说【已结束语音通话】这几个字的意思。", "archive")
        assertSame(ordinary, ordinary.phoneVoiceCallPresentation())
    }

    @Test fun modifiedEndAndSummaryTextRemainVisibleInsteadOfDiscardingHumanEdits() {
        val ends = listOf(OrbisVoiceCallProtocol.end(record),
            voiceArchiveRequest(record, OrbisVoiceArchiveAuthor.ASSISTANT),
            voiceArchiveRequest(record, OrbisVoiceArchiveAuthor.FALLBACK))
        for (kind in listOf("archive", "summary_wake", "ended_notice")) {
            for (end in ends) {
                for (edited in listOf(end + "\n这是我后来追加的正文。", end + " ",
                    end.replace("通话时长", "人类改写了这行"))) {
                    val source = owned(edited, kind)
                    assertSame(source, source.phoneVoiceCallPresentation())
                    assertEquals(edited, source.forChatExport().toText())
                }
            }
        }
        val summary = OrbisVoiceCallProtocol.summary(record)
        for (edited in listOf(summary + "\n追加的正文必须保留。", summary + " ",
            summary.replace("通话时长", "人类改写了摘要末行"))) {
            val source = owned(edited, "summary", MessageRole.ASSISTANT)
            assertSame(source, source.phoneVoiceCallPresentation())
        }
        for (video in listOf(false, true)) {
            val source = owned(voiceArchiveRequest(record.copy(video = video), OrbisVoiceArchiveAuthor.FALLBACK), "archive")
            assertEquals("通话已结束 · 通话时长 6:47", source.phoneVoiceCallPresentation().toText())
        }
    }

    @Test fun partIndexesAttachmentsAndOtherTextMetadataAreRetained() {
        val first = UIMessagePart.Text(voiceTurnForModel(callId, "原话"), buildJsonObject { put("synthetic", "kept") })
        val image = UIMessagePart.Image("file:///synthetic.png")
        val otherText = UIMessagePart.Text(voiceTurnForModel(callId, "不能把第二块当新前缀"))
        val source = owned("").copy(parts = listOf(first, image, otherText))
        val visible = source.phoneVoiceCallPresentation()
        assertEquals(3, visible.parts.size)
        assertSame(image, visible.parts[1]); assertSame(otherText, visible.parts[2])
        assertEquals(JsonPrimitive("kept"), (visible.parts[0] as UIMessagePart.Text).metadata?.get("synthetic"))
        assertEquals(first, source.parts[0])
    }

    @Test fun onlyCompleteHostOwnedLegacyArchiveRepliesKeepTheirExistingFold() {
        val text = "{\"summary\":\"约好了明天见。\",\"transcript\":\"人类：明天见。\"}"
        val source = owned(text, "archive", MessageRole.ASSISTANT)
        assertTrue(source.isLegacyPhoneArchiveReply())
        assertFalse(source.copy(orbisVoiceCallId = null).isLegacyPhoneArchiveReply())
        assertFalse(source.copy(role = MessageRole.USER).isLegacyPhoneArchiveReply())
        assertFalse(owned(text + "\n后加的正文", "archive", MessageRole.ASSISTANT).isLegacyPhoneArchiveReply())
        assertFalse(owned("这是普通总结正文。", "archive", MessageRole.ASSISTANT).isLegacyPhoneArchiveReply())
        assertFalse(source.copy(parts = source.parts + UIMessagePart.Text("另一块原话")).isLegacyPhoneArchiveReply())
    }

    @Test fun controlCardsNeverSwallowExtraTextOrAttachmentsOrUnknownEdits() {
        val control = owned(voiceArchiveRequest(record, OrbisVoiceArchiveAuthor.ASSISTANT), "summary_wake")
        assertTrue(showPhoneVoiceCallControlCard(control, control.phoneVoiceCallPresentation()))
        for (extra in listOf(UIMessagePart.Text("后来补充的原话"), UIMessagePart.Image("file:///synthetic.png"))) {
            val source = control.copy(parts = control.parts + extra)
            val view = source.phoneVoiceCallPresentation()
            assertFalse(showPhoneVoiceCallControlCard(source, view))
            assertSame(extra, view.parts[1])
        }
        val edited = owned(control.toText() + "\n后来追加的原话", "summary_wake")
        assertFalse(showPhoneVoiceCallControlCard(edited, edited.phoneVoiceCallPresentation()))
    }

    @Test fun phoneRenderingAndShareLeaveStoredModelAndDiagnosticWebContentExactlyUnchanged() {
        val audio = UIMessagePart.Audio("file:///synthetic-call.wav", buildJsonObject {
            orbisVoiceNoteMetadata("原始 ASR", durationMs = 2000, noteId = "synthetic-observation")
                .forEach { (key, value) -> put(key, value) }
            put("orbis_audio_observation_only", true)
            put("orbis_audio_observation_v1", buildJsonObject {
                put("schema", 1); put("status", "completed"); put("observation", "合成声音观察")
            })
        })
        val source = owned(voiceTurnForModel(callId, "  我自己的原话  ")).let { it.copy(parts = it.parts + audio) }
        val stored = Json.encodeToString(UIMessage.serializer(), source)
        val model = source.withVoiceNoteTranscripts()
        val web = source.toDto()
        assertEquals("  我自己的原话  ", source.phoneVoiceCallPresentation().forChatExport().toText())
        assertEquals(1, source.forChatExport().parts.size)
        assertEquals(stored, Json.encodeToString(UIMessage.serializer(), source))
        assertEquals(model, source.withVoiceNoteTranscripts())
        assertTrue(model.toText().contains("CALL_MODE_V1"))
        assertTrue(model.toText().contains(OrbisVoiceCallProtocol.TURN_MARKER))
        assertTrue(model.toText().contains("合成声音观察"))
        assertEquals(web, source.toDto())
        assertEquals(source.parts, web.parts)
    }
}
