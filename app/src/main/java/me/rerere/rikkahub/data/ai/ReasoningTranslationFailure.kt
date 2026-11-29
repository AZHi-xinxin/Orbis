package me.rerere.rikkahub.data.ai

import me.rerere.ai.util.HttpException
import me.rerere.ai.util.safeRejectedParameter
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal class EmptyReasoningTranslationException : IllegalStateException("translation_empty_response")

/** Provider errors can echo the source text or credentials. Display only finite diagnostics. */
internal fun reasoningTranslationFailureMessage(error: Throwable): String {
    val causes = mutableListOf<Throwable>()
    var next: Throwable? = error
    while (next != null && causes.size < 8 && causes.none { it === next }) {
        causes += next
        next = next.cause
    }
    val http = causes.filterIsInstance<HttpException>().firstOrNull()
    val status = http?.httpStatus?.takeIf { it in 100..599 }
    val parameter = safeRejectedParameter(http?.rejectedParameter)
    val detail = when {
        http != null -> {
            val identity = buildList {
                status?.let { add("HTTP $it") }
                parameter?.let { add("参数：$it") }
            }.joinToString("，").let { if (it.isBlank()) "" else "（$it）" }
            when (status) {
                400, 422 -> "翻译服务拒绝了请求$identity。请核对翻译模型的接口类型与参数。"
                401 -> "翻译服务认证失败$identity。请检查翻译模型对应的密钥。"
                402 -> "翻译服务要求检查计费状态$identity。请到该服务查看账户状态。"
                403 -> "翻译服务拒绝访问$identity。请核对该模型的访问权限。"
                404 -> "翻译接口或模型未找到$identity。请核对翻译模型的地址和型号。"
                408, 504 -> "翻译服务响应超时$identity，可稍后重试。"
                429 -> "翻译服务限制了请求$identity。请查看该服务的限流或额度状态。"
                in 500..599 -> "翻译服务暂时出错$identity，可稍后重试。"
                else -> "翻译服务返回错误$identity。请核对翻译模型的连接设置。"
            }
        }
        causes.any { it is EmptyReasoningTranslationException } ->
            "翻译请求已结束，但服务没有返回可显示的译文。可重试或更换翻译模型。"
        causes.any { it is SocketTimeoutException } -> "翻译连接超时，可稍后重试。"
        causes.any { it is UnknownHostException } -> "无法解析翻译服务的地址，请检查地址和网络。"
        causes.any { it is ConnectException } -> "未能连接到翻译服务，请检查网络和线路。"
        causes.any { it is SSLException } -> "翻译服务的安全连接未建立，请检查地址和证书。"
        else -> "翻译未完成，尚未取得可识别的错误信息。可重试或核对翻译模型设置。"
    }
    return "$detail 原文已保留。"
}
