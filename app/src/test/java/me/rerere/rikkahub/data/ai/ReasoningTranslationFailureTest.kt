package me.rerere.rikkahub.data.ai

import me.rerere.ai.util.HttpException
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ReasoningTranslationFailureTest {
    @Test fun `rejected parameter is actionable without echoing upstream text`() {
        val text = reasoningTranslationFailureMessage(HttpException(
            "private source with secret-key and https://private.invalid", code = "secret-key",
            httpStatus = 400, rejectedParameter = "reasoning_effort"))
        assertTrue(text.contains("HTTP 400"))
        assertTrue(text.contains("reasoning_effort"))
        assertTrue(text.contains("接口类型与参数"))
        assertFalse(text.contains("secret-key"))
        assertFalse(text.contains("private"))
        assertFalse(text.contains("额度"))
    }

    @Test fun `untrusted field names and business codes cannot become transport diagnoses`() {
        val text = reasoningTranslationFailureMessage(HttpException("HTTP 401", code = "401",
            errorType = "secret-type", rejectedParameter = "messages.private-source"))
        assertFalse(text.contains("HTTP 401"))
        assertFalse(text.contains("认证失败"))
        assertFalse(text.contains("private-source"))
        assertFalse(text.contains("secret-type"))
    }

    @Test fun `transport status survives wrappers and leads to distinct guidance`() {
        mapOf(401 to "认证失败", 403 to "拒绝访问", 404 to "未找到", 429 to "限制了请求",
            502 to "暂时出错", 504 to "响应超时").forEach { (status, hint) ->
            val text = reasoningTranslationFailureMessage(IllegalStateException("private wrapper",
                HttpException("private response", httpStatus = status)))
            assertTrue(text.contains("HTTP $status"))
            assertTrue(text.contains(hint))
            assertTrue(text.contains("原文已保留"))
            assertFalse(text.contains("private"))
        }
    }

    @Test fun `timeouts dns and empty output are different failures`() {
        assertTrue(reasoningTranslationFailureMessage(SocketTimeoutException("secret-host")).contains("连接超时"))
        assertTrue(reasoningTranslationFailureMessage(UnknownHostException("secret-host")).contains("无法解析"))
        val empty = reasoningTranslationFailureMessage(EmptyReasoningTranslationException())
        assertTrue(empty.contains("没有返回可显示的译文"))
        assertFalse(empty.contains("额度"))
    }

    @Test fun `unknown failures do not guess from private prose`() {
        val text = reasoningTranslationFailureMessage(IllegalStateException("HTTP 400 secret-source token=123"))
        assertTrue(text.contains("尚未取得可识别的错误信息"))
        assertFalse(text.contains("HTTP 400"))
        assertFalse(text.contains("secret-source"))
        assertFalse(text.contains("123"))
    }
}
