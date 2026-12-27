package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException

class GooglePartInteropTest {
    private val provider = GoogleProvider(OkHttpClient())
    private val sig = """{"thoughtSignature":"sig-A"}"""
    private val other = """{"text":"","thoughtSignature":"sig-B"}"""
    private val text = """{"text":"visible"}"""
    private val thought = """{"text":"test","thought":true}"""
    private val unknown = """{"extension":"private-data"}"""

    private fun event(parts: String) =
        SseEvent(data = """{"candidates":[{"content":{"parts":[$parts]}}]}""")

    private fun stream(vararg frames: String): List<UIMessagePart> {
        val decoder = GoogleStreamDecoder("id", "gemini-4")
        val handler = StreamChunkHandler()
        val chunks = frames.flatMap { decoder.accept(event(it)).chunks } + decoder.onClosed()
        val initial = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
        return chunks.fold(initial, handler::handle).single().parts
    }

    @Suppress("UNCHECKED_CAST")
    private fun batch(parts: String): List<UIMessagePart> {
        val method = GoogleProvider::class.java.getDeclaredMethod("parseMessageParts", JsonArray::class.java)
        method.isAccessible = true
        return method.invoke(provider, Json.parseToJsonElement("[$parts]")) as List<UIMessagePart>
    }

    private fun replay(parts: List<UIMessagePart>): JsonArray {
        val method = GoogleProvider::class.java.getDeclaredMethod("buildContents", List::class.java)
        method.isAccessible = true
        val msg = UIMessage(role = MessageRole.ASSISTANT, parts = parts)
        val wire = method.invoke(provider, listOf(UIMessage.user("test"), msg)) as JsonArray
        return wire.last().jsonObject.getValue("parts").jsonArray
    }

    @Test fun standaloneSignatureSurvivesBothModesAndNextRequest() {
        listOf(sig, other).forEach { marker ->
            val expected = Json.parseToJsonElement(marker).jsonObject["thoughtSignature"]
            for (parts in listOf(batch("$text,$marker"), stream("$text,$marker"), stream(text, marker))) {
                assertEquals("visible", (parts.single() as UIMessagePart.Text).text)
                assertEquals(expected, replay(parts).single().jsonObject["thoughtSignature"])
            }
        }
    }

    @Test fun signatureAfterThoughtIsKeptSeparateFromAnswer() {
        for (parts in listOf(batch("$thought,$sig,$text"), stream(thought, sig, text))) {
            assertTrue(parts.first() is UIMessagePart.Reasoning)
            val wire = replay(parts)
            assertEquals(2, wire.size)
            assertEquals("sig-A", wire.first().jsonObject.getValue("thoughtSignature").jsonPrimitive.content)
            assertFalse("thoughtSignature" in wire.last().jsonObject)
        }
    }

    @Test fun detachedSignaturesDoNotReplaceOneAnother() {
        for (parts in listOf(batch("$text,$sig,$other"), stream(text, sig, other))) {
            assertEquals(listOf("sig-A", "sig-B"),
                replay(parts).map { it.jsonObject.getValue("thoughtSignature").jsonPrimitive.content })
        }
    }

    @Test fun mixedUnknownPartsDoNotDiscardRecognizedDataOrEscape() {
        for (parts in listOf(batch("$unknown,$text"), stream(unknown, text), stream("$text,$unknown"))) {
            assertEquals("visible", (parts.single() as UIMessagePart.Text).text)
            assertFalse(replay(parts).toString().contains("private-data"))
        }
    }

    @Test fun unknownOnlyIsDiagnosedWithoutEchoingRawData() {
        val err = assertThrows(IllegalStateException::class.java) { stream(unknown) }
        val batchErr = assertThrows(InvocationTargetException::class.java) { batch(unknown) }.cause!!
        for (ex in listOf(err, batchErr)) {
            assertTrue(ex.message!!.contains("暂不支持"))
            assertFalse(ex.message!!.contains("private-data"))
        }
    }

    @Test fun explicitPartErrorsAreNeverSkipped() {
        val failure = """{"error":{"message":"private-data"}}"""
        val err = assertThrows(IllegalStateException::class.java) { stream(text, failure) }
        val batchErr = assertThrows(InvocationTargetException::class.java) { batch("$failure,$text") }.cause!!
        for (ex in listOf(err, batchErr)) assertFalse(ex.message!!.contains("private-data"))
    }

    @Test fun editedReasoningWithStrippedSignatureIsOmittedFromGoogleWireWhileUneditedSurvives() {
        val editedUnsigned = UIMessagePart.Reasoning(
            reasoning = "跨模型整理后的自然心声",
            metadata = buildJsonObject { put("orbis_reasoning_edited", true) },
        )
        val uneditedSigned = UIMessagePart.Reasoning(
            reasoning = "原思考",
            metadata = buildJsonObject { put("thoughtSignature", "sig-valid") },
        )
        val visibleText = UIMessagePart.Text("回复正文")

        val editedWire = replay(listOf(editedUnsigned, visibleText))
        assertEquals(1, editedWire.size)
        assertEquals("回复正文", editedWire.single().jsonObject.getValue("text").jsonPrimitive.content)

        val uneditedWire = replay(listOf(uneditedSigned, visibleText))
        assertEquals(2, uneditedWire.size)
        assertEquals("sig-valid", uneditedWire.first().jsonObject.getValue("thoughtSignature").jsonPrimitive.content)
    }
}
