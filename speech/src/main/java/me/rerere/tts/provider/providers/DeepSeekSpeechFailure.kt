package me.rerere.tts.provider.providers

import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Closed diagnostics only: no upstream body, URL, credential or private exception text. */
enum class DeepSeekSpeechError(val wireCode: String, val explanation: String) {
    HTTP("http_error", "流式连接未被服务端接受"),
    DNS("dns_failed", "无法解析服务地址"),
    TLS("tls_failed", "安全连接握手失败"),
    TIMEOUT("network_timeout", "流式连接等待超时"),
    RESET("connection_reset", "流式连接被重置"),
    CONNECT("connection_failed", "无法建立流式连接"),
    INTERRUPTED("connection_interrupted", "流式连接中断"),
}

class DeepSeekSpeechFailure(val kind: DeepSeekSpeechError, val httpStatus: Int? = null) :
    Exception("DeepSeek ${kind.explanation}" + (httpStatus?.let { "（HTTP $it）" } ?: "（${kind.wireCode}）") +
        "。未自动重试。" + when (httpStatus) {
            401, 403 -> "服务端拒绝了授权，请核对该语音配置保存的官方 Key 与权限。"
            429 -> "服务端限制了请求频率或并发，请稍后再试。"
            in 500..599 -> "服务端暂时无法完成请求。"
            else -> if (httpStatus != null) "这是流式连接的返回状态。" else "请检查当前网络或代理是否允许流式连接。"
        }) {
    init { require(httpStatus == null || httpStatus in 100..599) }
}

internal fun deepSeekSpeechFailure(error: Throwable, status: Int?): DeepSeekSpeechFailure {
    if (status != null && status in 100..599 && status != 101)
        return DeepSeekSpeechFailure(DeepSeekSpeechError.HTTP, status)
    val causes = generateSequence(error) { it.cause }.take(12).toList()
    val kind = when {
        causes.any { it is UnknownHostException } -> DeepSeekSpeechError.DNS
        causes.any { it is SSLException } -> DeepSeekSpeechError.TLS
        causes.any { it is SocketTimeoutException } -> DeepSeekSpeechError.TIMEOUT
        causes.any { it is SocketException && it.message?.contains("reset", ignoreCase=true) == true } -> DeepSeekSpeechError.RESET
        causes.any { it is ConnectException } -> DeepSeekSpeechError.CONNECT
        causes.any { it is IOException } -> DeepSeekSpeechError.INTERRUPTED
        else -> DeepSeekSpeechError.CONNECT
    }
    return DeepSeekSpeechFailure(kind)
}
