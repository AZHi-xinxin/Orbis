package me.rerere.rikkahub.data.orbis.plugins

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import kotlinx.serialization.json.*
import java.io.File

internal fun pluginOpenFile(context: Context, file: File) {
    val uri=FileProvider.getUriForFile(context,"${context.packageName}.fileprovider",file)
    val mime=pluginFileInfo(file)["mime"]!!.jsonPrimitive.content
    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,mime)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** A portable result references its plugin's own files, never an arbitrary Android path. */
internal fun pluginResultFiles(result: JsonElement?): List<String> =
    ((result as? JsonObject)?.get("files") as? JsonArray).orEmpty().mapNotNull {
        when(it) {
            is JsonPrimitive -> it.contentOrNull
            is JsonObject -> (it["name"] as? JsonPrimitive)?.contentOrNull
            else -> null
        }
    }.distinct().take(20)
