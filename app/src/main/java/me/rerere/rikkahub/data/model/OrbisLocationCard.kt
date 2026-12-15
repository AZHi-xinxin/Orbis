package me.rerere.rikkahub.data.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import me.rerere.ai.ui.UIMessagePart
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

const val ORBIS_LOCATION_CARD_MARKER = "orbis_location_card_v1"

private val locationCardJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

@Serializable
data class OrbisLocationCardData(
    val title: String,
    val address: String = "",
    val latitude: Double,
    val longitude: Double,
    val note: String = "",
    val snapshotUrl: String? = null,
    val coordSystem: String = "wgs84",
) {
    val hasValidCoordinates: Boolean
        get() = latitude.isFinite() && longitude.isFinite() &&
            latitude in -85.05112878..85.05112878 &&
            longitude in -180.0..180.0
}

fun formatOrbisLatLng(latitude: Double, longitude: Double): String =
    String.format(Locale.US, "%.5f, %.5f", latitude, longitude)

fun formatOrbisLocationCardText(card: OrbisLocationCardData): String {
    val cleanTitle = card.title.trim().ifBlank { "位置分享" }
    val cleanAddress = card.address.trim()
    val cleanNote = card.note.trim()
    return buildString {
        append("[位置] ").append(cleanTitle)
        if (cleanAddress.isNotBlank() && cleanAddress != cleanTitle) {
            append("\n地址：").append(cleanAddress)
        }
        if (card.hasValidCoordinates) {
            append("\n坐标：").append(formatOrbisLatLng(card.latitude, card.longitude))
        }
        if (cleanNote.isNotBlank()) {
            append("\n备注：").append(cleanNote)
        }
    }
}

fun createOrbisLocationCardPart(card: OrbisLocationCardData): UIMessagePart.Text {
    val normalized = card.copy(
        title = card.title.trim().ifBlank { "位置分享" },
        address = card.address.trim(),
        note = card.note.trim(),
    )
    val metadata = buildJsonObject {
        put(ORBIS_LOCATION_CARD_MARKER, locationCardJson.encodeToJsonElement(normalized))
    }
    return UIMessagePart.Text(
        text = formatOrbisLocationCardText(normalized),
        metadata = metadata,
    )
}

fun UIMessagePart.isOrbisLocationCard(): Boolean =
    this is UIMessagePart.Text && metadata?.containsKey(ORBIS_LOCATION_CARD_MARKER) == true

fun UIMessagePart.Text.readOrbisLocationCard(): OrbisLocationCardData? {
    val raw = metadata?.get(ORBIS_LOCATION_CARD_MARKER) as? JsonObject ?: return null
    return runCatching {
        locationCardJson.decodeFromJsonElement<OrbisLocationCardData>(raw)
    }.getOrNull()
}

/** Rough mainland China bounding check for deciding WGS-84 -> GCJ-02 display conversion. */
fun isInChinaMapBounds(latitude: Double, longitude: Double): Boolean =
    latitude in 0.8293..55.8271 && longitude in 72.004..137.8347

/** Converts WGS-84 GPS coordinates to GCJ-02 for mainland China map tiles; identity elsewhere. */
fun wgs84ToGcj02(latitude: Double, longitude: Double): Pair<Double, Double> {
    if (!isInChinaMapBounds(latitude, longitude)) return latitude to longitude
    val a = 6378245.0
    val ee = 0.00669342162296594323
    var dLat = transformChinaLat(longitude - 105.0, latitude - 35.0)
    var dLon = transformChinaLon(longitude - 105.0, latitude - 35.0)
    val radLat = latitude / 180.0 * PI
    var magic = sin(radLat)
    magic = 1.0 - ee * magic * magic
    val sqrtMagic = sqrt(magic)
    dLat = (dLat * 180.0) / ((a * (1.0 - ee)) / (magic * sqrtMagic) * PI)
    dLon = (dLon * 180.0) / (a / sqrtMagic * cos(radLat) * PI)
    return (latitude + dLat) to (longitude + dLon)
}

private fun transformChinaLat(x: Double, y: Double): Double {
    var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
    ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
    ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
    ret += (160.0 * sin(y / 12.0 * PI) + 320.0 * sin(y * PI / 30.0)) * 2.0 / 3.0
    return ret
}

private fun transformChinaLon(x: Double, y: Double): Double {
    var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
    ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
    ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
    ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
    return ret
}

data class SlippyTileCoord(
    val tileX: Int,
    val tileY: Int,
    val pixelInTileX: Float,
    val pixelInTileY: Float,
)

/** Converts WGS-84/GCJ-02 lat/lng to Web Mercator slippy tile coordinates (256px tiles). */
fun latLngToSlippyTile(latitude: Double, longitude: Double, zoom: Int): SlippyTileCoord {
    val clampedZoom = zoom.coerceIn(1, 19)
    val clampedLat = latitude.coerceIn(-85.05112878, 85.05112878)
    val n = 2.0.pow(clampedZoom)
    val xFloat = ((longitude + 180.0) / 360.0) * n
    val latRad = Math.toRadians(clampedLat)
    val yFloat = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
    val maxTile = (1 shl clampedZoom) - 1
    val tx = kotlin.math.floor(xFloat).toInt().coerceIn(0, maxTile)
    val ty = kotlin.math.floor(yFloat).toInt().coerceIn(0, maxTile)
    val px = ((xFloat - tx) * 256.0).toFloat().coerceIn(0f, 255.99f)
    val py = ((yFloat - ty) * 256.0).toFloat().coerceIn(0f, 255.99f)
    return SlippyTileCoord(tileX = tx, tileY = ty, pixelInTileX = px, pixelInTileY = py)
}

/**
 * Computes the new center `(latitude, longitude)` after dragging the map canvas by `(dragDxPx, dragDyPx)`
 * at Web Mercator zoom [zoom] (in logical 256px-tile pixels).
 */
fun panLatLngByPixels(
    latitude: Double,
    longitude: Double,
    zoom: Int,
    dragDxPx: Double,
    dragDyPx: Double,
): Pair<Double, Double> {
    val clampedZoom = zoom.coerceIn(1, 19)
    val clampedLat = latitude.coerceIn(-85.05112878, 85.05112878)
    val worldPx = 256.0 * 2.0.pow(clampedZoom)
    val latRad = Math.toRadians(clampedLat)
    val mercY = (0.5 - ln(tan(PI / 4.0 + latRad / 2.0)) / (2.0 * PI)) * worldPx
    val newMercY = (mercY - dragDyPx).coerceIn(1.0, worldPx - 1.0)
    val mercN = PI * (1.0 - 2.0 * newMercY / worldPx)
    val newLat = Math.toDegrees(atan(sinh(mercN))).coerceIn(-85.05112878, 85.05112878)
    var newLng = longitude - (dragDxPx / worldPx) * 360.0
    while (newLng > 180.0) newLng -= 360.0
    while (newLng < -180.0) newLng += 360.0
    return newLat to newLng
}
