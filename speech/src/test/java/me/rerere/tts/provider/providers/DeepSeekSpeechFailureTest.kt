package me.rerere.tts.provider.providers

import java.io.IOException
import java.net.*
import javax.net.ssl.SSLException
import org.junit.Assert.*
import org.junit.Test

class DeepSeekSpeechFailureTest {
    private val secret = "PRIVATE_KEY_AND_PROVIDER_BODY"
    @Test fun httpStatusSurvivesWithoutPrivateBodyOrThrowable() {
        for (status in listOf(200, 401, 403, 429, 503)) {
            val failure = deepSeekSpeechFailure(IOException(secret), status)
            assertEquals(status, failure.httpStatus)
            assertEquals(DeepSeekSpeechError.HTTP, failure.kind)
            assertTrue(failure.message!!.contains("HTTP $status"))
            assertFalse(failure.toString().contains(secret)); assertNull(failure.cause)
        }
    }
    @Test fun networkFailuresRemainDistinctWithoutCopyingMessages() {
        val cases = listOf(UnknownHostException(secret) to DeepSeekSpeechError.DNS,
            SSLException(secret) to DeepSeekSpeechError.TLS, SocketTimeoutException(secret) to DeepSeekSpeechError.TIMEOUT,
            SocketException("Connection reset $secret") to DeepSeekSpeechError.RESET,
            ConnectException(secret) to DeepSeekSpeechError.CONNECT, IOException(secret) to DeepSeekSpeechError.INTERRUPTED)
        for ((cause, kind) in cases) {
            val failure = deepSeekSpeechFailure(IOException(secret, cause), null)
            assertEquals(kind, failure.kind); assertNull(failure.httpStatus)
            assertFalse(failure.toString().contains(secret)); assertNull(failure.cause)
        }
    }
    @Test fun lateResetAfterSuccessfulUpgradeDoesNotLookLikeHttpRejection() {
        val failure = deepSeekSpeechFailure(SocketException("reset $secret"), 101)
        assertEquals(DeepSeekSpeechError.RESET, failure.kind); assertNull(failure.httpStatus)
    }
}
