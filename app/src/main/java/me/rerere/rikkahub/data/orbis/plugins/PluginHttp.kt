package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.MultipartBody
import java.io.File

/** Host/DNS scope is enforced by the broker; scripts cannot override HTTP routing headers. */
internal fun pluginHttpRequest(url: HttpUrl, params: JsonObject, upload: File? = null): Request {
    val method=params["method"]?.jsonPrimitive?.content ?: "GET"
    require(method in setOf("GET","POST","PUT","PATCH","DELETE","HEAD")) { "plugin_network_method_invalid" }
    val body=params["body"]?.jsonPrimitive?.content.orEmpty()
    require(body.toByteArray().size<=64*1024) { "plugin_request_size" }
    require(params["headers"]==null || params["headers"] is JsonObject) { "plugin_network_headers_invalid" }
    val headers=params["headers"] as? JsonObject ?: JsonObject(emptyMap())
    require(headers.size<=20 && headers.toString().toByteArray().size<=8192 && headers.keys.none {
        it.lowercase() in setOf("host","connection","content-length","transfer-encoding","proxy-authorization")
    } && headers.values.all {it is JsonPrimitive && it.isString}) { "plugin_network_headers_invalid" }
    val builder=Request.Builder().url(url).header("User-Agent","Orbis-personal-plugin")
    headers.forEach { (key,value) -> builder.header(key,value.jsonPrimitive.content) }
    val contentType=headers.entries.firstOrNull { it.key.equals("content-type",true) }?.value?.jsonPrimitive?.content ?: "application/json; charset=utf-8"
    val requestBody=if(upload!=null) {
        require(method in setOf("POST","PUT","PATCH")) { "plugin_network_method_invalid" }
        val mime=params["mime"]?.jsonPrimitive?.content ?: "application/octet-stream"
        val fileBody=upload.asRequestBody(mime.toMediaType())
        if(params["multipart"]?.jsonPrimitive?.booleanOrNull==true) {
            val multipart=MultipartBody.Builder().setType(MultipartBody.FORM)
            val fields=params["fields"] as? JsonObject ?: JsonObject(emptyMap())
            require(fields.toString().toByteArray().size<=64*1024) { "plugin_request_size" }
            fields.forEach { (name,value) -> multipart.addFormDataPart(name,value.jsonPrimitive.content) }
            multipart.addFormDataPart(params["field"]?.jsonPrimitive?.content ?: "file",upload.name,fileBody)
            // OkHttp supplies the boundary matching this body.
            builder.removeHeader("Content-Type")
            multipart.build()
        } else {
            builder.header("Content-Type",mime)
            fileBody
        }
    } else if(method in setOf("POST","PUT","PATCH","DELETE")) body.toRequestBody(contentType.toMediaType()) else null
    return builder.method(method,requestBody).build()
}

/** Validates every redirect destination; credentials never cross origins. */
internal fun pluginRedirectRequest(request: Request, location: String, checkUrl: (HttpUrl)->Unit): Request {
    val next=request.url.resolve(location) ?: error("plugin_network_host_denied")
    checkUrl(next)
    val builder=request.newBuilder().url(next)
    if(next.host!=request.url.host || next.port!=request.url.port || next.scheme!=request.url.scheme) {
        // Custom headers often contain API keys too, not only Authorization.
        request.headers.names().forEach {builder.removeHeader(it)}
        builder.header("User-Agent","Orbis-personal-plugin")
    }
    return builder.build()
}
