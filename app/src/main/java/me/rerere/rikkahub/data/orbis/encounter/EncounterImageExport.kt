package me.rerere.rikkahub.data.orbis.encounter

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal const val ENCOUNTER_IMAGE_SAVE_MESSAGE_OBJECT = "OrbisEncounterImageBridge"
internal const val ENCOUNTER_GALLERY_RELATIVE_PATH = "Pictures/Orbis相遇"
internal const val ENCOUNTER_MAX_PNG_BYTES = 16 * 1024 * 1024
internal const val ENCOUNTER_MAX_PNG_BASE64_CHARS = 22 * 1024 * 1024
internal const val ENCOUNTER_MAX_PNG_SIDE = 8_192

internal enum class EncounterDownloadKind {
    DATA_PNG,
    SAME_ORIGIN_BLOB,
    UNSUPPORTED,
}

internal data class ValidatedEncounterPng(
    val bytes: ByteArray,
    val width: Int,
    val height: Int,
)

internal sealed interface EncounterImageSaveRequest {
    data class DirectSave(
        val reqId: String,
        val fileName: String?,
        val dataUrl: String,
    ) : EncounterImageSaveRequest

    data class BlobDownload(
        val token: String,
        val fileName: String?,
        val dataUrl: String?,
        val error: String? = null,
    ) : EncounterImageSaveRequest
}

internal enum class EncounterPngSaveStatus {
    SAVED,
    PERMISSION_REQUESTED,
    FAILED,
}

internal data class EncounterPngSaveResult(
    val status: EncounterPngSaveStatus,
    val fileName: String? = null,
    val message: String,
)

internal class EncounterBlobDownloadTokenStore(
    private val ttlMs: Long = 15_000L,
) {
    private data class Entry(val fileName: String?, val createdAtMs: Long)
    private val entries = ConcurrentHashMap<String, Entry>()

    fun issue(fileName: String?, nowMs: Long = System.currentTimeMillis()): String {
        prune(nowMs)
        val token = UUID.randomUUID().toString()
        entries[token] = Entry(fileName, nowMs)
        return token
    }

    /** Consumes the one-time token if still valid; returns `Pair(true, suggestedFileName)` on match. */
    fun consume(token: String, nowMs: Long = System.currentTimeMillis()): Pair<Boolean, String?> {
        prune(nowMs)
        val entry = entries.remove(token) ?: return false to null
        if (nowMs - entry.createdAtMs > ttlMs) return false to null
        return true to entry.fileName
    }

    fun clear() {
        entries.clear()
    }

    private fun prune(nowMs: Long) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value.createdAtMs > ttlMs) {
                it.remove()
            }
        }
    }
}

internal object EncounterImageExport {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )
    private val DATA_PNG_PREFIX = Regex("^data:image/png(?:;[^;,]*)*;base64,", RegexOption.IGNORE_CASE)
    private val FILENAME_STAR_REGEX = Regex("filename\\*\\s*=\\s*(?:UTF-8''|utf-8'')([^;\\r\\n]+)")
    private val FILENAME_QUOTED_REGEX = Regex("filename\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE)
    private val FILENAME_PLAIN_REGEX = Regex("filename\\s*=\\s*([^;\\r\\n\"']+)", RegexOption.IGNORE_CASE)
    private val SAFE_REQ_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")

    /**
     * Classifies a WebView download URL strictly:
     * - Allows `data:image/png;base64,...`
     * - Allows same-origin `blob:https://consult.azhi-xinxin.cn/...`
     * - Rejects all external/network/file/javascript/foreign-blob/non-PNG URLs.
     */
    fun classifyDownloadUrl(url: String?, mimeType: String? = null): EncounterDownloadKind {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return EncounterDownloadKind.UNSUPPORTED
        if (DATA_PNG_PREFIX.containsMatchIn(trimmed)) {
            return EncounterDownloadKind.DATA_PNG
        }
        val expectedBlobPrefix = "blob:$ENCOUNTER_ALLOWED_ORIGIN/"
        if (trimmed.startsWith(expectedBlobPrefix)) {
            val lowerMime = mimeType?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (lowerMime.isEmpty() || lowerMime == "image/png" || lowerMime == "application/octet-stream") {
                return EncounterDownloadKind.SAME_ORIGIN_BLOB
            }
        }
        return EncounterDownloadKind.UNSUPPORTED
    }

    /**
     * Decodes a `data:image/png;base64,...` string and strictly validates:
     * - bounded encoded length and decoded byte length (<= 16 MiB)
     * - exact 8-byte PNG signature
     * - valid PNG IHDR chunk with width/height in 1..8192
     */
    fun decodeAndValidatePngDataUrl(dataUrl: String?): ValidatedEncounterPng? {
        val trimmed = dataUrl?.trim() ?: return null
        if (trimmed.length > ENCOUNTER_MAX_PNG_BASE64_CHARS) return null
        val match = DATA_PNG_PREFIX.find(trimmed) ?: return null
        val base64Body = trimmed.substring(match.range.last + 1).replace(Regex("\\s+"), "")
        if (base64Body.isEmpty()) return null
        val estimatedBytes = (base64Body.length.toLong() * 3L) / 4L
        if (estimatedBytes <= 0L || estimatedBytes > ENCOUNTER_MAX_PNG_BYTES.toLong() + 3L) return null
        val bytes = runCatching { Base64.getDecoder().decode(base64Body) }.getOrNull() ?: return null
        return validatePngBytes(bytes)
    }

    fun validatePngBytes(bytes: ByteArray?): ValidatedEncounterPng? {
        if (bytes == null || bytes.size < 24 || bytes.size > ENCOUNTER_MAX_PNG_BYTES) return null
        for (i in PNG_SIGNATURE.indices) {
            if (bytes[i] != PNG_SIGNATURE[i]) return null
        }
        // Bytes 8..11 = IHDR length (must be 13), bytes 12..15 = "IHDR", 16..19 = width, 20..23 = height
        val ihdrLen = readIntBE(bytes, 8)
        if (ihdrLen != 13) return null
        if (bytes[12] != 'I'.code.toByte() || bytes[13] != 'H'.code.toByte() ||
            bytes[14] != 'D'.code.toByte() || bytes[15] != 'R'.code.toByte()
        ) return null
        val width = readIntBE(bytes, 16)
        val height = readIntBE(bytes, 20)
        if (width !in 1..ENCOUNTER_MAX_PNG_SIDE || height !in 1..ENCOUNTER_MAX_PNG_SIDE) return null
        return ValidatedEncounterPng(bytes = bytes, width = width, height = height)
    }

    private fun readIntBE(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    fun extractFileNameFromContentDisposition(contentDisposition: String?): String? {
        val raw = contentDisposition?.trim().orEmpty()
        if (raw.isEmpty()) return null
        FILENAME_STAR_REGEX.find(raw)?.groupValues?.getOrNull(1)?.trim()?.let { encoded ->
            val decoded = runCatching { URLDecoder.decode(encoded, StandardCharsets.UTF_8.name()) }.getOrNull()
            if (!decoded.isNullOrBlank()) return decoded
        }
        FILENAME_QUOTED_REGEX.find(raw)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
            return it
        }
        FILENAME_PLAIN_REGEX.find(raw)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let {
            return it
        }
        return null
    }

    fun sanitizePngFileName(rawName: String?, fallbackTimestamp: String? = null): String {
        val stamp = fallbackTimestamp?.takeIf { it.isNotBlank() }
            ?: SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val defaultName = "相遇纪念_$stamp.png"
        val candidate = rawName
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.replace('\u0000', ' ')
            ?.trim()
            .orEmpty()
        if (candidate.isEmpty()) return defaultName
        val strippedBase = candidate
            .replace(Regex("\\.[A-Za-z0-9]{1,8}$"), "")
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), "_")
            .replace("..", "_")
            .trim('.', '_', ' ')
            .take(72)
        if (strippedBase.isEmpty()) return defaultName
        return "$strippedBase.png"
    }

    fun parseBridgeMessage(rawData: String?): EncounterImageSaveRequest? {
        if (rawData.isNullOrBlank() || rawData.length > ENCOUNTER_MAX_PNG_BASE64_CHARS + 4_096) return null
        val obj = runCatching { json.parseToJsonElement(rawData) as? JsonObject }.getOrNull() ?: return null
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull?.trim() ?: return null
        return when (type) {
            "save_png" -> {
                val reqId = (obj["reqId"] as? JsonPrimitive)?.contentOrNull?.trim() ?: return null
                if (!SAFE_REQ_ID_REGEX.matches(reqId)) return null
                val dataUrl = (obj["dataUrl"] as? JsonPrimitive)?.contentOrNull ?: return null
                val fileName = (obj["fileName"] as? JsonPrimitive)?.contentOrNull
                EncounterImageSaveRequest.DirectSave(reqId = reqId, fileName = fileName, dataUrl = dataUrl)
            }
            "blob_png" -> {
                val token = (obj["token"] as? JsonPrimitive)?.contentOrNull?.trim() ?: return null
                if (!SAFE_REQ_ID_REGEX.matches(token)) return null
                val dataUrl = (obj["dataUrl"] as? JsonPrimitive)?.contentOrNull
                val fileName = (obj["fileName"] as? JsonPrimitive)?.contentOrNull
                val error = (obj["error"] as? JsonPrimitive)?.contentOrNull
                EncounterImageSaveRequest.BlobDownload(
                    token = token,
                    fileName = fileName,
                    dataUrl = dataUrl,
                    error = error,
                )
            }
            else -> null
        }
    }

    fun buildBlobFetchJs(blobUrl: String, token: String, suggestedFileName: String?): String {
        val urlJson = json.encodeToString(blobUrl)
        val tokenJson = json.encodeToString(token)
        val nameJson = json.encodeToString(suggestedFileName ?: "")
        return """
            (function(){
              var bridge = window.$ENCOUNTER_IMAGE_SAVE_MESSAGE_OBJECT;
              if (!bridge || typeof bridge.postMessage !== 'function') return;
              var token = $tokenJson;
              var fileName = $nameJson;
              fetch($urlJson).then(function(resp){
                if (!resp || !resp.ok) throw new Error('blob_fetch_failed');
                return resp.blob();
              }).then(function(blob){
                if (!blob || blob.size <= 0 || blob.size > $ENCOUNTER_MAX_PNG_BYTES) {
                  throw new Error('png_size_invalid');
                }
                return new Promise(function(resolve, reject){
                  var reader = new FileReader();
                  reader.onloadend = function(){ resolve(typeof reader.result === 'string' ? reader.result : ''); };
                  reader.onerror = function(){ reject(new Error('blob_read_failed')); };
                  reader.readAsDataURL(blob);
                });
              }).then(function(dataUrl){
                bridge.postMessage(JSON.stringify({
                  type: 'blob_png',
                  token: token,
                  fileName: fileName,
                  dataUrl: dataUrl
                }));
              }).catch(function(err){
                bridge.postMessage(JSON.stringify({
                  type: 'blob_png',
                  token: token,
                  fileName: fileName,
                  error: String(err && err.message || err || 'blob_failed')
                }));
              });
            })();
        """.trimIndent()
    }

    fun buildSaveResultCallbackJs(
        reqId: String?,
        ok: Boolean,
        fileName: String?,
        message: String,
    ): String {
        val payload = buildJsonObject {
            put("ok", ok)
            if (fileName != null) put("fileName", fileName)
            put("message", message)
        }.toString()
        val reqIdJson = if (reqId != null) json.encodeToString(reqId) else "null"
        return """
            (function(){
              var res = $payload;
              var reqId = $reqIdJson;
              try {
                if (reqId && window.__orbisEncounterImageResolve) {
                  window.__orbisEncounterImageResolve(reqId, res);
                }
              } catch (_) {}
              try {
                window.dispatchEvent(new CustomEvent('orbis-encounter-image-saved', { detail: res }));
              } catch (_) {}
            })();
        """.trimIndent()
    }

    /**
     * Top-frame document-start bootstrap exposing `window.OrbisEncounterImageSaver.savePng(dataUrl, fileName?)`
     * so Encounter's webpage can save locally generated PNGs natively in Orbis (both fullscreen and floating
     * mini-window) with an exact Promise result, while standard `<a download>` links also work via DownloadListener.
     */
    val TOP_FRAME_IMAGE_SAVER_BOOTSTRAP_JS: String = """
        (function(){
          if (window !== window.top) return;
          if (window.OrbisEncounterImageSaver && window.__orbisEncounterImageResolve) return;
          var pending = Object.create(null);
          var seq = 0;
          window.__orbisEncounterImageResolve = function(reqId, result) {
            var entry = pending[reqId];
            if (!entry) return;
            delete pending[reqId];
            clearTimeout(entry.timer);
            entry.resolve(result || { ok: false, message: '保存失败' });
          };
          window.OrbisEncounterImageSaver = Object.freeze({
            version: 1,
            savePng: function(dataUrl, fileName) {
              return new Promise(function(resolve) {
                var bridge = window.$ENCOUNTER_IMAGE_SAVE_MESSAGE_OBJECT;
                if (!bridge || typeof bridge.postMessage !== 'function') {
                  resolve({ ok: false, message: '当前容器未启用原生原图保存通道' });
                  return;
                }
                if (typeof dataUrl !== 'string' || !dataUrl.length) {
                  resolve({ ok: false, message: '无效的图片数据' });
                  return;
                }
                var reqId = 'img_' + Date.now() + '_' + (++seq);
                var timer = setTimeout(function(){
                  if (!pending[reqId]) return;
                  delete pending[reqId];
                  resolve({ ok: false, message: '保存原图超时，请稍后重试' });
                }, 15000);
                pending[reqId] = { resolve: resolve, timer: timer };
                try {
                  bridge.postMessage(JSON.stringify({
                    type: 'save_png',
                    reqId: reqId,
                    fileName: typeof fileName === 'string' ? fileName : '',
                    dataUrl: dataUrl
                  }));
                } catch (err) {
                  delete pending[reqId];
                  clearTimeout(timer);
                  resolve({ ok: false, message: '无法发送到原生相册保存通道' });
                }
              });
            }
          });
        })();
    """.trimIndent()
}

/**
 * Writes raw validated PNG bytes losslessly into the system gallery (`Pictures/Orbis相遇`)
 * without re-encoding through Bitmap. Works identically in fullscreen Dialog and floating mini-window.
 */
internal fun exportEncounterPngBytesToGallery(
    context: Context,
    activity: Activity?,
    validated: ValidatedEncounterPng,
    rawFileName: String?,
): EncounterPngSaveResult {
    // Double-check with Android BitmapFactory bounds decoder before touching MediaStore.
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(validated.bytes, 0, validated.bytes.size, opts)
    if (opts.outMimeType != "image/png" || opts.outWidth != validated.width || opts.outHeight != validated.height) {
        return EncounterPngSaveResult(
            status = EncounterPngSaveStatus.FAILED,
            message = "图片校验未通过，仅支持保存本地生成的 PNG 原图",
        )
    }

    val safeName = EncounterImageExport.sanitizePngFileName(rawFileName)
    val appCtx = context.applicationContext

    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            if (activity != null) {
                ActivityCompat.requestPermissions(
                    activity,
                    arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    1,
                )
                return EncounterPngSaveResult(
                    status = EncounterPngSaveStatus.PERMISSION_REQUESTED,
                    fileName = safeName,
                    message = "请先授予存储权限后再点保存原图",
                )
            }
            return EncounterPngSaveResult(
                status = EncounterPngSaveStatus.FAILED,
                fileName = safeName,
                message = "缺少存储权限，请在系统设置中授权后再保存",
            )
        }
    }

    var insertedUri: Uri? = null
    return try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, ENCOUNTER_GALLERY_RELATIVE_PATH)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = appCtx.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return EncounterPngSaveResult(EncounterPngSaveStatus.FAILED, safeName, "保存原图失败，请稍后重试")
            insertedUri = uri
            val out = resolver.openOutputStream(uri) ?: run {
                runCatching { resolver.delete(uri, null, null) }
                return EncounterPngSaveResult(EncounterPngSaveStatus.FAILED, safeName, "无法写入相册，请稍后重试")
            }
            out.use { stream ->
                stream.write(validated.bytes)
                stream.flush()
            }
            val updated = resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                null,
                null,
            )
            if (updated < 1) {
                runCatching { resolver.delete(uri, null, null) }
                return EncounterPngSaveResult(EncounterPngSaveStatus.FAILED, safeName, "保存原图确认失败，请稍后重试")
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Orbis相遇")
            if (!dir.exists()) dir.mkdirs()
            val outFile = File(dir, safeName)
            FileOutputStream(outFile).use { stream ->
                stream.write(validated.bytes)
                stream.flush()
            }
            @Suppress("DEPRECATION")
            appCtx.sendBroadcast(Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE, Uri.fromFile(outFile)))
        }
        EncounterPngSaveResult(
            status = EncounterPngSaveStatus.SAVED,
            fileName = safeName,
            message = "已保存原图到相册（$ENCOUNTER_GALLERY_RELATIVE_PATH）",
        )
    } catch (_: Exception) {
        insertedUri?.let { uri -> runCatching { appCtx.contentResolver.delete(uri, null, null) } }
        EncounterPngSaveResult(
            status = EncounterPngSaveStatus.FAILED,
            fileName = safeName,
            message = "保存原图失败，请稍后重试",
        )
    }
}
