package me.rerere.rikkahub.ui.components.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.data.model.isInChinaMapBounds
import me.rerere.rikkahub.data.model.latLngToSlippyTile
import me.rerere.rikkahub.data.model.wgs84ToGcj02
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.floor

internal object OrbisLocationTileFetcher {
    private const val TILE_SIZE = 256
    private const val MAX_SNAPSHOT_FILES = 200
    private val tileMemoryCache = object : LruCache<String, Bitmap>(48) {}

    private val tileHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3_500L, TimeUnit.MILLISECONDS)
            .readTimeout(4_000L, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Fetches a 3×2 Web Mercator tile mosaic centered accurately on `(latitude, longitude)` and
     * crops a crisp `600×300` preview bitmap. Returns `null` cleanly if offline or blocked.
     */
    suspend fun fetchCenteredMapBitmap(
        latitude: Double,
        longitude: Double,
        zoom: Int = 16,
        outputWidth: Int = 600,
        outputHeight: Int = 300,
    ): Bitmap? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(5_500L) {
            val inChina = isInChinaMapBounds(latitude, longitude)
            val primaryBitmap = if (inChina) {
                val (gcjLat, gcjLng) = wgs84ToGcj02(latitude, longitude)
                fetchMosaic(gcjLat, gcjLng, zoom, outputWidth, outputHeight, useAmap = true)
                    ?: fetchMosaic(latitude, longitude, zoom, outputWidth, outputHeight, useAmap = false)
            } else {
                fetchMosaic(latitude, longitude, zoom, outputWidth, outputHeight, useAmap = false)
            }
            primaryBitmap
        }
    }

    private suspend fun fetchMosaic(
        latitude: Double,
        longitude: Double,
        zoom: Int,
        outputWidth: Int,
        outputHeight: Int,
        useAmap: Boolean,
    ): Bitmap? = coroutineScope {
        val clampedZoom = zoom.coerceIn(10, 18)
        val center = latLngToSlippyTile(latitude, longitude, clampedZoom)
        val maxTile = (1 shl clampedZoom) - 1
        val offsets = listOf(
            -1 to -1, 0 to -1, 1 to -1,
            -1 to 0, 0 to 0, 1 to 0,
            -1 to 1, 0 to 1, 1 to 1,
        )
        val fetched = offsets.map { (dx, dy) ->
            async(Dispatchers.IO) {
                val tx = (center.tileX + dx).coerceIn(0, maxTile)
                val ty = (center.tileY + dy).coerceIn(0, maxTile)
                Triple(dx, dy, fetchSingleTile(tx, ty, clampedZoom, useAmap))
            }
        }.awaitAll()

        val centerTile = fetched.firstOrNull { it.first == 0 && it.second == 0 }?.third
        if (centerTile == null && fetched.count { it.third != null } < 2) {
            return@coroutineScope null
        }

        val mosaicW = TILE_SIZE * 3
        val mosaicH = TILE_SIZE * 3
        val mosaic = Bitmap.createBitmap(mosaicW, mosaicH, Bitmap.Config.ARGB_8888)
        val canvas = AndroidCanvas(mosaic)
        canvas.drawColor(0xFFF3EFE6.toInt())
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        for ((dx, dy, tile) in fetched) {
            if (tile != null && !tile.isRecycled) {
                canvas.drawBitmap(
                    tile,
                    ((dx + 1) * TILE_SIZE).toFloat(),
                    ((dy + 1) * TILE_SIZE).toFloat(),
                    paint,
                )
            }
        }

        val centerX = TILE_SIZE + center.pixelInTileX
        val centerY = TILE_SIZE + center.pixelInTileY
        val cropLeft = (centerX - outputWidth / 2f).toInt().coerceIn(0, (mosaicW - outputWidth).coerceAtLeast(0))
        val cropTop = (centerY - outputHeight / 2f).toInt().coerceIn(0, (mosaicH - outputHeight).coerceAtLeast(0))
        val cropW = outputWidth.coerceAtMost(mosaicW - cropLeft)
        val cropH = outputHeight.coerceAtMost(mosaicH - cropTop)
        val cropped = Bitmap.createBitmap(mosaic, cropLeft, cropTop, cropW, cropH)
        mosaic.recycle()
        cropped
    }

    private fun fetchSingleTile(tx: Int, ty: Int, zoom: Int, useAmap: Boolean): Bitmap? {
        val cacheKey = "${if (useAmap) "amap" else "osm"}_${zoom}_${tx}_${ty}"
        tileMemoryCache.get(cacheKey)?.takeUnless { it.isRecycled }?.let { return it }

        val url = if (useAmap) {
            val hostIdx = ((tx + ty) and 3) + 1
            "https://webrd0$hostIdx.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x=$tx&y=$ty&z=$zoom"
        } else {
            "https://tile.openstreetmap.org/$zoom/$tx/$ty.png"
        }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Orbis/3.0 (Android Location Card)")
            .build()
        return runCatching {
            tileHttpClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val bytes = resp.body.bytes()
                if (bytes.isEmpty()) return@use null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { bmp ->
                    tileMemoryCache.put(cacheKey, bmp)
                }
            }
        }.getOrNull()
    }

    fun snapshotDirectory(context: Context): File =
        File(context.applicationContext.filesDir, "orbis_location_snapshots").apply { mkdirs() }

    suspend fun saveSnapshotBitmap(
        context: Context,
        bitmap: Bitmap,
        latitude: Double,
        longitude: Double,
        zoom: Int,
    ): String? = withContext(Dispatchers.IO) {
        runCatching {
            val dir = snapshotDirectory(context)
            val key = String.format(Locale.US, "%.5f_%.5f_%d", latitude, longitude, zoom)
            val hash = MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(20)
            val outFile = File(dir, "loc_$hash.jpg")
            FileOutputStream(outFile).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 84, fos)
            }
            pruneOldSnapshots(dir)
            outFile.toUri().toString()
        }.getOrNull()
    }

    private fun pruneOldSnapshots(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        if (files.size <= MAX_SNAPSHOT_FILES) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_SNAPSHOT_FILES)
            .forEach { runCatching { it.delete() } }
    }
}

/**
 * Clean stylized offline vector mini-map drawn deterministically from `(latitude, longitude)`.
 * Serves as an immediate zero-flicker backdrop while online tiles load AND as a crisp offline map.
 */
@Composable
internal fun OrbisVectorMiniMap(
    latitude: Double,
    longitude: Double,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        // Soft warm map parchment/road palette
        drawRect(color = Color(0xFFF3EFE6))

        // Deterministic sub-grid phase shifted cleanly with coordinates so panning visibly moves streets
        val phaseX = (((longitude * 1000.0) - floor(longitude * 1000.0)).toFloat()) * 42f
        val phaseY = (((latitude * 1000.0) - floor(latitude * 1000.0)).toFloat()) * 42f

        // Soft park & water accents
        drawRoundRect(
            color = Color(0xFFDCECD5),
            topLeft = Offset(((w * 0.08f + phaseX) % w) - 24f, ((h * 0.14f + phaseY) % h) - 18f),
            size = Size(w * 0.28f, h * 0.34f),
            cornerRadius = CornerRadius(14f, 14f),
        )
        drawRoundRect(
            color = Color(0xFFDCECD5),
            topLeft = Offset(((w * 0.68f - phaseX * 0.6f) % w), ((h * 0.56f + phaseY * 0.5f) % h)),
            size = Size(w * 0.24f, h * 0.30f),
            cornerRadius = CornerRadius(12f, 12f),
        )
        val riverPath = Path().apply {
            moveTo(-20f, h * 0.78f - phaseY * 0.25f)
            cubicTo(
                w * 0.32f, h * 0.62f + phaseY * 0.2f,
                w * 0.66f, h * 0.92f - phaseY * 0.2f,
                w + 20f, h * 0.68f + phaseY * 0.15f,
            )
        }
        drawPath(path = riverPath, color = Color(0xFFCDE2F3), style = Stroke(width = 16f))

        // Subtle secondary street grid
        val step = 44f
        var x = -(phaseX % step)
        while (x < w + step) {
            drawLine(
                color = Color(0xFFFFFFFF).copy(alpha = 0.72f),
                start = Offset(x, 0f),
                end = Offset(x + 12f, h),
                strokeWidth = 3f,
            )
            x += step
        }
        var y = -(phaseY % step)
        while (y < h + step) {
            drawLine(
                color = Color(0xFFFFFFFF).copy(alpha = 0.72f),
                start = Offset(0f, y),
                end = Offset(w, y - 8f),
                strokeWidth = 3f,
            )
            y += step
        }

        // Primary arterial cross-roads
        val mainX = ((w * 0.48f - phaseX * 0.45f) % w + w) % w
        val mainY = ((h * 0.46f + phaseY * 0.45f) % h + h) % h
        drawLine(
            color = Color(0xFFFBE7B2),
            start = Offset(0f, mainY),
            end = Offset(w, mainY - 14f),
            strokeWidth = 8f,
        )
        drawLine(
            color = Color(0xFFFFFFFF),
            start = Offset(mainX, 0f),
            end = Offset(mainX + 18f, h),
            strokeWidth = 7f,
        )
    }
}

/** Crisp WeChat-style coral-red map pin centered at the tip. */
@Composable
internal fun OrbisMapPinMarker(
    modifier: Modifier = Modifier,
    lifted: Boolean = false,
    pinSize: Dp = 30.dp,
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        // Ground shadow dot
        Canvas(modifier = Modifier.size(12.dp).offset(y = 2.dp)) {
            drawOval(
                color = Color.Black.copy(alpha = if (lifted) 0.16f else 0.28f),
                topLeft = Offset(0f, size.height * 0.35f),
                size = Size(size.width, size.height * 0.48f),
            )
        }
        // Teardrop pin anchored so tip touches center
        Canvas(
            modifier = Modifier
                .size(pinSize)
                .offset(y = if (lifted) (-18).dp else (-12).dp),
        ) {
            val w = size.width
            val h = size.height
            val cx = w / 2f
            val r = w * 0.36f
            val cy = h * 0.38f
            val pinPath = Path().apply {
                moveTo(cx, h * 0.94f)
                cubicTo(cx - r * 1.15f, h * 0.62f, cx - r, cy - r * 0.1f, cx - r, cy)
                cubicTo(cx - r, cy - r * 1.05f, cx + r, cy - r * 1.05f, cx + r, cy)
                cubicTo(cx + r, cy - r * 0.1f, cx + r * 1.15f, h * 0.62f, cx, h * 0.94f)
                close()
            }
            drawPath(path = pinPath, color = Color(0xFFE54D42))
            drawPath(path = pinPath, color = Color.White, style = Stroke(width = 2.4f))
            drawCircle(color = Color.White, radius = r * 0.38f, center = Offset(cx, cy))
        }
    }
}
