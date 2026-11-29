package me.rerere.rikkahub.data.orbis.integration

import kotlinx.serialization.json.*
import me.rerere.tts.provider.providers.*
import me.rerere.tts.provider.TTSProviderException
import org.junit.Assert.*
import org.junit.Test

class TtsCheckFailureTest {
    @Test fun nativeTtsReceiptRetainsSafeStatusAndNetworkCategory() {
        val http = AiConfigurationChecks.failure(DeepSeekSpeechFailure(DeepSeekSpeechError.HTTP, 403))
        assertEquals("http_error",http["reason"]!!.jsonPrimitive.content)
        assertEquals(403,http["http_status"]!!.jsonPrimitive.int)
        val reset = AiConfigurationChecks.failure(DeepSeekSpeechFailure(DeepSeekSpeechError.RESET))
        assertEquals("connection_reset",reset["reason"]!!.jsonPrimitive.content)
        assertFalse(reset.containsKey("http_status"))
    }
    @Test fun compatibleProviderStatusDoesNotExposeErrorBody() {
        val receipt = AiConfigurationChecks.failure(TTSProviderException("PRIVATE_SERVER_BODY",401))
        assertEquals(401,receipt["http_status"]!!.jsonPrimitive.int)
        assertFalse(receipt.toString().contains("PRIVATE_SERVER_BODY"))
    }
}
