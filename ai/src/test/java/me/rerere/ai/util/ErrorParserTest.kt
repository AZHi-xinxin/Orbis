package me.rerere.ai.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorParserTest {
    @Test fun `structured error identity survives message parsing`() {
        val error = Json.parseToJsonElement("""{"error":{"message":"Only reasoning returned","code":"upstream_empty_completion","type":"upstream_error"}}""").parseErrorDetail()
        assertEquals("Only reasoning returned", error.message)
        assertEquals("upstream_empty_completion", error.code)
        assertEquals("upstream_error", error.errorType)
    }

    @Test fun `a display message is not a machine readable error code`() {
        val error = Json.parseToJsonElement("""{"error":{"message":"upstream_empty_completion"}}""").parseErrorDetail()
        assertEquals("upstream_empty_completion", error.message)
        assertNull(error.code)
    }

    @Test fun `inner structured error takes precedence over envelope code`() {
        val error = Json.parseToJsonElement("""{"code":"500","detail":{"code":"upstream_error","message":"Failed"}}""").parseErrorDetail()
        assertEquals("upstream_error", error.code)
        assertEquals("Failed", error.message)
    }

    @Test fun `array envelopes and primitive messages still work`() {
        assertEquals("rate_limit", Json.parseToJsonElement("""[{"code":"rate_limit","message":"Wait"}]""").parseErrorDetail().code)
        assertEquals("Failed", Json.parseToJsonElement("\"Failed\"").parseErrorDetail().message)
    }

    @Test fun `recognized parser skips null and bool siblings, supports FastAPI and Google RPC, bounds depth and rejects secrets`() {
        val skipped = Json.parseToJsonElement("""[{"detail":null},{"error":true,"message":"real problem"}]""")
            .parseRecognizedOpenAIErrorDetail()!!
        assertEquals("real problem", skipped.message)

        val fastApi = Json.parseToJsonElement(
            """{"detail":[{"loc":["body","tools",0,"enum",0],"msg":"cannot be empty","input":"secret"}]}""",
        ).parseRecognizedOpenAIErrorDetail()!!
        assertEquals("body.tools[0].enum[0]: cannot be empty", fastApi.message)
        assertFalse(fastApi.message.orEmpty().contains("secret"))

        val rpc = Json.parseToJsonElement(
            """{"error":{"code":400,"message":"Bad request","details":[{"fieldViolations":[{"field":"kind.enum[0]","description":"cannot be empty"}]}]}}""",
        ).parseRecognizedOpenAIErrorDetail()!!
        assertEquals("400", rpc.code)
        assertTrue(rpc.message.orEmpty().contains("kind.enum[0]: cannot be empty"))

        assertNull(Json.parseToJsonElement("""{"diagnostic_secret":"hidden"}""").parseRecognizedOpenAIErrorDetail())
        assertNull(Json.parseToJsonElement("""{"error":{"diagnostic_secret":"hidden"}}""").parseRecognizedOpenAIErrorDetail())
        assertNull(Json.parseToJsonElement("\"bare string\"").parseRecognizedOpenAIErrorDetail())

        var deep: JsonElement = Json.parseToJsonElement("\"deep message\"")
        repeat(16) { deep = Json.parseToJsonElement("""{"error":$deep}""") }
        assertNull(deep.parseRecognizedOpenAIErrorDetail())

        val longMsg = "x".repeat(3000)
        val bounded = Json.parseToJsonElement("""{"error":{"message":"$longMsg"}}""").parseRecognizedOpenAIErrorDetail()!!
        assertTrue(bounded.message!!.length <= 2000)
        assertTrue(bounded.message!!.endsWith("..."))
    }

    @Test fun `never synthesizes machine identity across array items, supplemental details, hidden fourth item, or conflicting generation_started`() {
        // Multi-item array combining code from item 0 and type from item 1 must keep joined display text only.
        val multiArray = Json.parseToJsonElement(
            """{"error":[{"message":"Request failed","code":"upstream_empty_completion"},{"message":"Independent gateway error","type":"stiller_gateway_error"}]}""",
        )
        for (parsed in listOf(multiArray.parseRecognizedOpenAIErrorDetail()!!, multiArray.parseErrorDetail())) {
            assertEquals("Request failed; Independent gateway error", parsed.message)
            assertNull(parsed.code)
            assertNull(parsed.errorType)
            assertFalse(parsed.gatewayBusyBeforeGeneration)
        }

        // Hidden 4th item beyond display cap must not leak ST identity into combined error.
        val hiddenFourth = Json.parseToJsonElement(
            """{"error":[{"message":"First"},{"message":"Second"},{"message":"Third"},{"message":"Fourth","code":"upstream_empty_completion","type":"stiller_gateway_error"}]}""",
        ).parseRecognizedOpenAIErrorDetail()!!
        assertEquals("First; Second; Third; ...", hiddenFourth.message)
        assertNull(hiddenFourth.code)
        assertNull(hiddenFourth.errorType)

        // Supplemental details merge text only, never supplying type/code/busy to primary message.
        val msgWithDetails = Json.parseToJsonElement(
            """{"error":{"message":{"message":"Primary","code":"upstream_empty_completion"},"details":[{"message":"Gateway","type":"stiller_gateway_error"}]}}""",
        ).parseRecognizedOpenAIErrorDetail()!!
        assertEquals("Primary (Gateway)", msgWithDetails.message)
        assertEquals("upstream_empty_completion", msgWithDetails.code)
        assertNull(msgWithDetails.errorType)

        // Mixed generation_started=true + another item busy_before_generation=true must NOT grant busy retry.
        val mixedBusy = Json.parseToJsonElement(
            """{"error":[{"message":"A started already","code":"human_turn_in_progress","generation_started":true},{"message":"B not started","code":"human_turn_in_progress","type":"stiller_gateway_error","retry_class":"busy_before_generation","generation_started":false}]}""",
        )
        for (parsed in listOf(mixedBusy.parseRecognizedOpenAIErrorDetail()!!, mixedBusy.parseErrorDetail())) {
            assertEquals("A started already; B not started", parsed.message)
            assertFalse(parsed.gatewayBusyBeforeGeneration)
            assertNull(parsed.code)
            assertNull(parsed.errorType)
        }

        // Valid single-source ST contracts remain preserved.
        val singleBusy = Json.parseToJsonElement(
            """{"error":{"message":"Human turn active","code":"human_turn_in_progress","type":"stiller_gateway_error","retry_class":"busy_before_generation","generation_started":false}}""",
        ).parseRecognizedOpenAIErrorDetail()!!
        assertTrue(singleBusy.gatewayBusyBeforeGeneration)
        assertEquals("human_turn_in_progress", singleBusy.code)
        assertEquals("stiller_gateway_error", singleBusy.errorType)

        // Parent-child envelope must select machine identity atomically: child code must NOT inherit outer type.
        val parentChildMix = Json.parseToJsonElement(
            """{"code":"quota_exceeded","type":"stiller_gateway_error","errors":[{"message":"Request failed","code":"upstream_empty_completion"}]}""",
        )
        for (parsed in listOf(parentChildMix.parseRecognizedOpenAIErrorDetail()!!, parentChildMix.parseErrorDetail())) {
            assertEquals("Request failed", parsed.message)
            assertEquals("upstream_empty_completion", parsed.code)
            assertNull(parsed.errorType)
            assertFalse(parsed.gatewayBusyBeforeGeneration)
        }

        // Plain-text child still inherits complete single-source outer ST identity unless generation_started conflicts.
        val outerPlainSt = Json.parseToJsonElement(
            """{"code":"human_turn_in_progress","type":"stiller_gateway_error","retry_class":"busy_before_generation","generation_started":false,"error":"Human turn active"}""",
        ).parseRecognizedOpenAIErrorDetail()!!
        assertTrue(outerPlainSt.gatewayBusyBeforeGeneration)
        assertEquals("human_turn_in_progress", outerPlainSt.code)
        assertEquals("stiller_gateway_error", outerPlainSt.errorType)

        val outerBusyChildStarted = Json.parseToJsonElement(
            """{"code":"human_turn_in_progress","type":"stiller_gateway_error","retry_class":"busy_before_generation","generation_started":false,"error":{"message":"Already running","generation_started":true}}""",
        ).parseRecognizedOpenAIErrorDetail()!!
        assertFalse(outerBusyChildStarted.gatewayBusyBeforeGeneration)
    }
}
