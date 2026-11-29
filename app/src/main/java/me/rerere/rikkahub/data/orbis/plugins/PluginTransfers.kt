package me.rerere.rikkahub.data.orbis.plugins

import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File

internal fun pluginFileInfo(file: File): JsonObject = buildJsonObject {
    put("name",file.name); put("bytes",file.length())
    put("mime",java.net.URLConnection.guessContentTypeFromName(file.name) ?: "application/octet-stream")
}

internal fun pluginDownload(client: OkHttpClient, initial: Request, files: PluginFiles, name: String,
    maxBytes: Long, checkUrl: (HttpUrl)->Unit, current: ()->Unit): JsonObject {
    var request=initial
    repeat(6) { redirect ->
        current(); checkUrl(request.url)
        client.newCall(request).execute().use { response ->
            if(response.code in setOf(301,302,303,307,308)) {
                check(redirect<5 && request.method=="GET") { "plugin_download_redirect" }
                request=pluginRedirectRequest(request,response.header("Location") ?: error("plugin_download_redirect"),checkUrl)
            } else {
                if(!response.isSuccessful) return buildJsonObject {
                    put("ok",false); put("status",response.code)
                    put("body",response.peekBody(64*1024).string())
                }
                check(response.body.contentLength()<=maxBytes) { "plugin_file_size" }
                val file=response.body.byteStream().use {files.writeStream(name,it,maxBytes,current)}
                return buildJsonObject {
                    put("ok",true); put("status",response.code); put("file",pluginFileInfo(file))
                    response.header("Content-Type")?.let { put("content_type",it) }
                }
            }
        }
    }
    error("plugin_download_redirect")
}
