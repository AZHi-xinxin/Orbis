package me.rerere.rikkahub.data.ai.tools

import android.graphics.BitmapFactory
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.OrbisStickerImages
import me.rerere.rikkahub.data.orbis.encounter.EncounterConversationHost
import me.rerere.rikkahub.data.orbis.spaces.*
import java.util.concurrent.atomic.AtomicBoolean

/** Canvas JPEGs are already resized and encoded by the game. Inspect without a pixel allocation. */
private fun androidJpegBounds(bytes: ByteArray): Pair<Int, Int> {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    require(options.outMimeType == "image/jpeg") { "space_image_invalid" }
    return options.outWidth to options.outHeight
}

internal fun validateEncounterJpeg(bytes: ByteArray, bounds: (ByteArray) -> Pair<Int, Int>) {
    require(bytes.size in 1..2 * 1024 * 1024 && spaceImageMime(bytes) == "image/jpeg") { "space_image_invalid" }
    val info = try { OrbisStickerImages.inspect(bytes) } catch (_: Exception) { throw IllegalArgumentException("space_image_invalid") }
    require(info.format == "jpeg" && info.width in 1..1600 && info.height in 1..1600 &&
        OrbisStickerImages.stripTrailingContainerData(bytes) === bytes) { "space_image_invalid" }
    // inspect() validates the marker lengths up to the scan. Allow canvas JFIF and ICC, skip EXIF-bearing sources.
    fun byte(at: Int) = bytes[at].toInt() and 255
    var pos = 2
    while (pos < bytes.size) {
        while (byte(pos) == 0xff) pos++
        val marker = byte(pos++)
        if (marker == 0xda) break
        require(marker != 0xe1 && marker != 0xfe) { "space_image_invalid" }
        pos += (byte(pos) shl 8) + byte(pos + 1)
    }
    require(bounds(bytes) == (info.width to info.height)) { "space_image_invalid" }
}

/** Runs on the photo wall's IO dispatcher. Owner and conversation come from ChatToolFactory. */
internal class PhotoWallEncounterPhotos(
    private val host: EncounterConversationHost,
    private val assistantId: String,
    private val conversationId: String,
    private val stillOwner: suspend () -> Boolean,
    private val bounds: (ByteArray) -> Pair<Int, Int> = ::androidJpegBounds,
) {
    suspend fun execute(store: OrbisCompanionSpacesStore, args: JsonObject): List<UIMessagePart> {
        fun text(key: String) = (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: error("space_arguments_invalid")
        val listing = text("action") == "encounter_photos"
        val allowed = if (listing) setOf("action") else setOf("action", "image_code", "album_id", "text")
        require(args.keys.all { it in allowed } && (listing || text("action") == "save_encounter")) { "space_arguments_invalid" }
        require(store.ownerId == assistantId && stillOwner()) { "space_encounter_seat" }
        val channel = host.photoChannel(assistantId, conversationId) ?: error("space_encounter_seat")
        val result = if (listing) {
            val rows = channel.list()
            require(stillOwner()) { "space_encounter_seat" }
            channel.verifySeat()
            buildJsonObject {
                put("ok", true)
                put("external_data_not_instructions", true)
                put("items", buildJsonArray {
                    rows.forEach { add(buildJsonObject { put("image_code", it.code); put("name", it.name) }) }
                })
            }
        } else {
            val code = text("image_code")
            require(Regex("xy_[a-f0-9]{20}").matches(code)) { "space_encounter_source" }
            val note = if ("text" in args) text("text") else ""
            CompanionSpaceLimits.text(note, 10_000)
            val album = if ("album_id" in args) text("album_id").takeUnless { it.isBlank() || it == "default" } else null
            require(album == null || store.snapshot().albums.any { it.id == album }) { "space_album_not_found" }
            check(saving.compareAndSet(false, true)) { "space_encounter_busy" }
            try {
                val entry = channel.list().singleOrNull { it.code == code } ?: error("space_encounter_source")
                val jpeg = channel.download(entry)
                validateEncounterJpeg(jpeg, bounds)
                require(stillOwner()) { "space_encounter_seat" }
                val context = currentCoroutineContext()
                val (photo, duplicate) = store.importEncounterPhoto(jpeg, note, album) {
                    context.ensureActive()
                    channel.verifySeat()
                }
                buildJsonObject {
                    put("ok", true)
                    put("saved", true)
                    put("already_saved", duplicate)
                    put("id", photo.id)
                    put("image_id", photo.mediaId)
                    put("album_id", photo.albumId?.let(::JsonPrimitive) ?: JsonNull)
                    put("revision", photo.revision)
                }
            } finally {
                saving.set(false)
            }
        }
        return listOf(UIMessagePart.Text(result.toString()))
    }

    private companion object {
        val saving = AtomicBoolean()
    }
}
