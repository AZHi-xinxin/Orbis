package me.rerere.rikkahub.ui.floating

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import me.rerere.rikkahub.data.orbis.market.creationSha
import me.rerere.rikkahub.data.orbis.market.readBounded
import me.rerere.rikkahub.data.sync.importer.DeepSeekStrictJson
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal val POPUP_SKIN_BASES = setOf(
    "frosted_glass",
    "frosted_light",
    "deepseek",
    "relief",
    "cyber",
    "paper",
    "retro",
    "pixel",
)

internal val POPUP_SKIN_CONTROLS = setOf(
    "glass",
    "plain",
    "relief",
    "neon",
    "jelly",
    "tape",
    "sketch",
    "wash",
    "retro",
    "pixel",
    "enamel",
)

internal const val POPUP_SKIN_JSON_MAX_BYTES = 32 * 1024
internal const val POPUP_SKIN_PNG_MAX_BYTES = 10 * 1024 * 1024
private val HEX_COLOR_REGEX = Regex("^#[0-9a-fA-F]{6}$")
private val FRAME_PNG_REGEX = Regex("^[a-f0-9]{64}\\.png$")

internal val popupSkinJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = false
    explicitNulls = false
}

/**
 * Strict schema for standalone `orbis-creation v1` `manifest.kind = "popup_skin"` (`popup_skin.json`).
 * Independent of assistant themes; never authored by AI or DIY editors.
 */
@Serializable
internal data class PopupSkinDefinition(
    val schemaVersion: Int = 1,
    val name: String,
    val base: String,
    val surface: String,
    val surfaceEnd: String,
    val text: String,
    val muted: String,
    val accent: String,
    val onAccent: String,
    val field: String,
    val opacity: Float,
    val blurDp: Int,
    val radiusDp: Int,
    val fieldRadiusDp: Int,
    val frame: String? = null,
    val capDp: Int? = null,
    val control: String? = null,
    val fieldEnd: String? = null,
    val fieldInk: String? = null,
) {
    fun validate() {
        require(schemaVersion == 1) { "popup_skin_schema_invalid" }
        val trimmedName = name.trim()
        require(
            trimmedName.isNotEmpty() &&
                trimmedName.codePointCount(0, trimmedName.length) <= 40 &&
                name.none { it == '\u0000' || it.isISOControl() }
        ) { "popup_skin_name_invalid" }
        require(base in POPUP_SKIN_BASES) { "popup_skin_base_invalid" }
        listOf(surface, surfaceEnd, text, muted, accent, onAccent, field).forEach { hex ->
            require(HEX_COLOR_REGEX.matches(hex)) { "popup_skin_color_invalid" }
        }
        require(opacity.isFinite() && opacity in 0.2f..1.0f) { "popup_skin_opacity_invalid" }
        require(blurDp in 0..32) { "popup_skin_blur_invalid" }
        require(radiusDp in 0..32) { "popup_skin_radius_invalid" }
        require(fieldRadiusDp in 0..24) { "popup_skin_field_radius_invalid" }

        val hasFrame = frame != null
        val hasCap = capDp != null
        require(hasFrame == hasCap) { "popup_skin_frame_pair_invalid" }
        if (hasFrame) {
            require(FRAME_PNG_REGEX.matches(frame!!)) { "popup_skin_frame_invalid" }
            require(capDp!! in 8..80) { "popup_skin_cap_invalid" }
        }

        val controlPresent = listOf(control != null, fieldEnd != null, fieldInk != null)
        require(controlPresent.all { it } || controlPresent.none { it }) { "popup_skin_control_group_invalid" }
        if (control != null) {
            require(control in POPUP_SKIN_CONTROLS) { "popup_skin_control_invalid" }
            require(HEX_COLOR_REGEX.matches(fieldEnd!!)) { "popup_skin_field_color_invalid" }
            require(HEX_COLOR_REGEX.matches(fieldInk!!)) { "popup_skin_field_color_invalid" }
        }
    }
}

private val POPUP_SKIN_REQUIRED_KEYS = setOf(
    "schemaVersion",
    "name",
    "base",
    "surface",
    "surfaceEnd",
    "text",
    "muted",
    "accent",
    "onAccent",
    "field",
    "opacity",
    "blurDp",
    "radiusDp",
    "fieldRadiusDp",
)

private val POPUP_SKIN_ALLOWED_KEYS = POPUP_SKIN_REQUIRED_KEYS + setOf(
    "frame",
    "capDp",
    "control",
    "fieldEnd",
    "fieldInk",
)

internal fun parsePopupSkin(raw: String): PopupSkinDefinition {
    require(raw.toByteArray(Charsets.UTF_8).size in 1..POPUP_SKIN_JSON_MAX_BYTES) { "popup_skin_size_invalid" }
    val obj = DeepSeekStrictJson.parse(raw) as? JsonObject ?: error("popup_skin_json_invalid")
    require(obj.keys.containsAll(POPUP_SKIN_REQUIRED_KEYS) && obj.keys.all { it in POPUP_SKIN_ALLOWED_KEYS }) {
        "popup_skin_keys_invalid"
    }

    fun reqString(key: String): String {
        val el = obj[key] as? JsonPrimitive ?: error("popup_skin_type_invalid")
        require(el.isString) { "popup_skin_type_invalid" }
        return el.content
    }

    fun optString(key: String): String? {
        if (key !in obj) return null
        val el = obj[key] as? JsonPrimitive ?: error("popup_skin_type_invalid")
        require(el.isString) { "popup_skin_type_invalid" }
        return el.content
    }

    fun reqInt(key: String): Int {
        val el = obj[key] as? JsonPrimitive ?: error("popup_skin_type_invalid")
        require(!el.isString) { "popup_skin_type_invalid" }
        val text = el.content
        require(text.matches(Regex("^-?[0-9]+$"))) { "popup_skin_int_invalid" }
        return el.intOrNull ?: error("popup_skin_int_invalid")
    }

    fun optInt(key: String): Int? {
        if (key !in obj) return null
        return reqInt(key)
    }

    fun reqFloat(key: String): Float {
        val el = obj[key] as? JsonPrimitive ?: error("popup_skin_type_invalid")
        require(!el.isString) { "popup_skin_type_invalid" }
        val d = el.doubleOrNull ?: error("popup_skin_number_invalid")
        require(d.isFinite()) { "popup_skin_number_invalid" }
        return d.toFloat()
    }

    return PopupSkinDefinition(
        schemaVersion = reqInt("schemaVersion"),
        name = reqString("name"),
        base = reqString("base"),
        surface = reqString("surface"),
        surfaceEnd = reqString("surfaceEnd"),
        text = reqString("text"),
        muted = reqString("muted"),
        accent = reqString("accent"),
        onAccent = reqString("onAccent"),
        field = reqString("field"),
        opacity = reqFloat("opacity"),
        blurDp = reqInt("blurDp"),
        radiusDp = reqInt("radiusDp"),
        fieldRadiusDp = reqInt("fieldRadiusDp"),
        frame = optString("frame"),
        capDp = optInt("capDp"),
        control = optString("control"),
        fieldEnd = optString("fieldEnd"),
        fieldInk = optString("fieldInk"),
    ).also { it.validate() }
}

/**
 * Validates that a `@3x` nine-patch decorative PNG has a strictly positive center stretch area
 * after fixing `capDp` on all four sides (`width >= capDp * 6 + 1 && height >= capDp * 6 + 1`).
 */
internal fun validatePopupSkinFrameDimensions(skin: PopupSkinDefinition, width: Int, height: Int) {
    val cap = skin.capDp ?: return
    val minDimension = cap * 6 + 1
    require(width >= minDimension && height >= minDimension) { "popup_skin_frame_too_small_for_cap" }
}

@Serializable
internal data class InstalledPopupSkinRecord(
    val id: String,
    val name: String,
    val base: String,
    val jsonFile: String,
    val frameAsset: String? = null,
    val sourceLabel: String? = null,
    val installedAtEpochMs: Long = 0L,
    val owners: List<String> = emptyList(),
)

@Serializable
internal data class PopupSkinStoreIndex(
    val schema: Int = 1,
    val skins: List<InstalledPopupSkinRecord> = emptyList(),
)

internal data class LoadedPopupSkin(
    val id: String,
    val definition: PopupSkinDefinition,
    val frameFile: File? = null,
    val sourceLabel: String? = null,
)

/**
 * Device-global store for downloaded official Market `popup_skin` packages (`files/orbis-popup-skins/`).
 * Completely decoupled from per-assistant themes so switching assistants never breaks the floating popup skin.
 */
internal class PopupSkinStore(internal val root: File) {
    constructor(context: Context) : this(File(context.filesDir.canonicalFile, "orbis-popup-skins"))

    private val lock = locks.getOrPut(root.absolutePath) { Any() }
    private val changesFlow = changeFlows.getOrPut(root.absolutePath) { MutableStateFlow(0L) }
    val changes: StateFlow<Long> = changesFlow.asStateFlow()

    private fun <T> locked(block: () -> T): T = synchronized(lock, block)

    private fun safeFile(name: String): File {
        require(name.matches(Regex("[A-Za-z0-9_.-]{1,100}"))) { "popup_skin_path_invalid" }
        return File(root, name).also {
            check(root.canonicalFile == root.absoluteFile && it.canonicalFile == it.absoluteFile) {
                "popup_skin_path_changed"
            }
        }
    }

    private fun assetFile(name: String): File {
        require(FRAME_PNG_REGEX.matches(name)) { "popup_skin_frame_invalid" }
        val assetsDir = File(root, "assets")
        return File(assetsDir, name).also {
            check(root.canonicalFile == root.absoluteFile && it.canonicalFile.parentFile == assetsDir.canonicalFile) {
                "popup_skin_path_changed"
            }
        }
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: error("popup_skin_storage_unavailable")
        check(parent.isDirectory || parent.mkdirs()) { "popup_skin_storage_unavailable" }
        val temp = File(parent, "pending-${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun readIndex(): PopupSkinStoreIndex {
        val indexFile = safeFile("index.json")
        if (!indexFile.exists()) return PopupSkinStoreIndex()
        val raw = indexFile.readBounded(2 * 1024 * 1024).toString(Charsets.UTF_8)
        return runCatching { popupSkinJson.decodeFromString<PopupSkinStoreIndex>(raw) }
            .getOrDefault(PopupSkinStoreIndex())
    }

    private fun writeIndex(index: PopupSkinStoreIndex) {
        val bytes = popupSkinJson.encodeToString(index).toByteArray(Charsets.UTF_8)
        atomicWrite(safeFile("index.json"), bytes)
        changesFlow.value = changesFlow.value + 1L
    }

    fun install(
        jsonBytes: ByteArray,
        framePngBytes: ByteArray? = null,
        sourceLabel: String? = null,
        ownerId: String? = null,
    ): InstalledPopupSkinRecord = locked {
        val skin = parsePopupSkin(jsonBytes.toString(Charsets.UTF_8))
        val id = creationSha(jsonBytes)
        val jsonName = "$id.popup_skin.json"
        if (skin.frame != null) {
            val png = framePngBytes ?: error("popup_skin_frame_missing")
            require(png.size in 1..POPUP_SKIN_PNG_MAX_BYTES) { "popup_skin_frame_size_invalid" }
            require("${creationSha(png)}.png" == skin.frame) { "popup_skin_frame_hash_mismatch" }
            atomicWrite(assetFile(skin.frame), png)
        }
        atomicWrite(safeFile(jsonName), jsonBytes)
        val existing = readIndex()
        val prev = existing.skins.firstOrNull { it.id == id }
        val normalizedOwner = ownerId?.trim()?.takeIf { it.isNotEmpty() }
        val mergedOwners = (prev?.owners.orEmpty() + listOfNotNull(normalizedOwner)).distinct().sorted()
        val record = InstalledPopupSkinRecord(
            id = id,
            name = skin.name.trim(),
            base = skin.base,
            jsonFile = jsonName,
            frameAsset = skin.frame,
            sourceLabel = sourceLabel?.trim()?.takeIf { it.isNotEmpty() } ?: prev?.sourceLabel,
            installedAtEpochMs = prev?.installedAtEpochMs?.takeIf { it > 0L } ?: System.currentTimeMillis(),
            owners = mergedOwners,
        )
        val next = existing.copy(skins = existing.skins.filterNot { it.id == id } + record)
        writeIndex(next)
        record
    }

    fun otherOwners(id: String, excludingOwner: String): List<String> = locked {
        val rec = readIndex().skins.firstOrNull { it.id == id } ?: return@locked emptyList()
        rec.owners.filterNot { it == excludingOwner }
    }

    fun list(): List<LoadedPopupSkin> = locked {
        readIndex().skins.mapNotNull { loadRecord(it) }
    }

    fun find(id: String?): LoadedPopupSkin? = locked {
        val key = id?.trim()?.takeIf { it.matches(Regex("[a-f0-9]{64}")) } ?: return@locked null
        val rec = readIndex().skins.firstOrNull { it.id == key } ?: return@locked null
        loadRecord(rec)
    }

    fun remove(id: String): Boolean = removeForOwner(id, ownerId = null)

    /**
     * Detaches `ownerId` from a device-shared popup skin. Only physically deletes the JSON and
     * unreferenced nine-patch PNG once NO assistant owners remain (returning true iff physically deleted).
     */
    fun removeForOwner(id: String, ownerId: String?): Boolean = locked {
        val index = readIndex()
        val target = index.skins.firstOrNull { it.id == id } ?: return@locked false
        val remainingOwners = if (ownerId.isNullOrBlank()) {
            emptyList()
        } else {
            target.owners.filterNot { it == ownerId }
        }
        if (remainingOwners.isNotEmpty()) {
            val updated = target.copy(owners = remainingOwners)
            writeIndex(index.copy(skins = index.skins.map { if (it.id == id) updated else it }))
            return@locked false
        }
        val remaining = index.skins.filterNot { it.id == id }
        val jsonFile = safeFile(target.jsonFile)
        if (jsonFile.exists()) jsonFile.delete()
        target.frameAsset?.let { asset ->
            if (remaining.none { it.frameAsset == asset }) {
                val f = assetFile(asset)
                if (f.exists()) f.delete()
            }
        }
        writeIndex(index.copy(skins = remaining))
        true
    }

    private fun loadRecord(rec: InstalledPopupSkinRecord): LoadedPopupSkin? {
        val jf = runCatching { safeFile(rec.jsonFile) }.getOrNull()?.takeIf { it.isFile } ?: return null
        val def = runCatching { parsePopupSkin(jf.readBounded(POPUP_SKIN_JSON_MAX_BYTES).toString(Charsets.UTF_8)) }
            .getOrNull() ?: return null
        val frame = def.frame?.let { assetName ->
            runCatching { assetFile(assetName) }.getOrNull()?.takeIf { it.isFile }
        }
        if (def.frame != null && frame == null) return null
        return LoadedPopupSkin(
            id = rec.id,
            definition = def,
            frameFile = frame,
            sourceLabel = rec.sourceLabel,
        )
    }

    companion object {
        private val locks = ConcurrentHashMap<String, Any>()
        private val changeFlows = ConcurrentHashMap<String, MutableStateFlow<Long>>()

        fun decodeFrameBitmap(file: File): Bitmap? = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth !in 1..4096 || bounds.outHeight !in 1..4096) return null
            BitmapFactory.decodeFile(file.absolutePath)
        }.getOrNull()
    }
}
