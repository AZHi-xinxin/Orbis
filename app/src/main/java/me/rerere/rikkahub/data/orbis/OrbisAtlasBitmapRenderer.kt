package me.rerere.rikkahub.data.orbis

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import me.rerere.rikkahub.data.orbis.OrbisAtlasGalaxy as Galaxy
import me.rerere.rikkahub.data.orbis.OrbisAtlasMilkyWay as MilkyWay
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas

/**
 * Pure Android Canvas/Bitmap offscreen renderer for Orbis Memory Atlas (`GALAXY` & `LIGHTWEIGHT`),
 * plus JPEG pixel sanity validation (rejecting empty/corrupt or completely black dead frames).
 */
internal object OrbisAtlasBitmapRenderer {
    private val milkyWayDustArgb = intArrayOf(
        0x775C6997, 0xAA9B89BF.toInt(), 0x99C7BDDF.toInt(), 0x5596A8CF,
        0xAAE8DDF2.toInt(), 0x88CE96BC.toInt(), 0x776D8CA4, 0xDDEAF4FF.toInt(),
    )

    private fun localStateArgb(state: String): Int = when (state) {
        "pinned" -> 0xFFFFBF69.toInt()
        "conditional" -> 0xFF52D6C7.toInt()
        "static" -> 0xFFB6D4EF.toInt()
        else -> 0xFF9296A5.toInt()
    }

    private fun stTypeArgb(type: String): Int {
        val t = Galaxy.tintForType(type)
        return Color.rgb(
            (t.red * 255.0).roundToInt().coerceIn(0, 255),
            (t.green * 255.0).roundToInt().coerceIn(0, 255),
            (t.blue * 255.0).roundToInt().coerceIn(0, 255),
        )
    }

    private fun withAlpha(argb: Int, alphaFraction: Float): Int {
        val a = (alphaFraction.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
        return (argb and 0x00FFFFFF) or (a shl 24)
    }

    fun render(
        graph: Atlas.Graph,
        displayMode: OrbisAtlasDisplayMode,
        widthPx: Int,
        heightPx: Int,
        camera: Atlas.Camera = Atlas.Camera(),
        isLocalStates: Boolean = graph is OrbisLocalMemoryAtlas,
    ): AtlasCapturedJpeg {
        val wPx = widthPx.coerceIn(256, 1280)
        val hPx = heightPx.coerceIn(256, 1280)
        val bitmap = Bitmap.createBitmap(wPx, hPx, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            // Keep dp-like logical scale (~2x density) so star/halo proportions match phone UI
            val scale = 2.0f
            val w = wPx / scale.toDouble()
            val h = hPx / scale.toDouble()
            val view = Atlas.normalized(camera)
            val starColors = graph.stars.map { star ->
                if (isLocalStates) localStateArgb(star.type) else stTypeArgb(star.type)
            }
            canvas.save()
            canvas.scale(scale, scale)
            if (displayMode == OrbisAtlasDisplayMode.GALAXY) {
                drawMilkyWayOnCanvas(canvas, graph, view, w, h, starColors)
            } else {
                drawLightweightOnCanvas(canvas, graph, view, w, h, starColors, isLocalStates)
            }
            canvas.restore()

            val out = ByteArrayOutputStream()
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, out)) { "bitmap_jpeg_encode_failed" }
            val bytes = out.toByteArray()
            return AtlasCapturedJpeg(bytes, wPx, hPx)
        } finally {
            bitmap.recycle()
        }
    }

    private fun drawMilkyWayOnCanvas(
        canvas: Canvas,
        graph: Atlas.Graph,
        view: Atlas.Camera,
        w: Double,
        h: Double,
        starColors: List<Int>,
    ) {
        val layout = MilkyWay.layout(graph)
        val unit = minOf(w * 0.44, h * 0.29) * view.zoom
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        canvas.drawColor(0xFF070A13.toInt())

        // Background sky stars
        paint.style = Paint.Style.FILL
        paint.color = 0x55818BAA
        repeat(220) { i ->
            val sx = (Atlas.rand(i * 3 + 1, 715) * w).toFloat()
            val sy = (Atlas.rand(i * 3 + 2, 715) * h).toFloat()
            canvas.drawCircle(sx, sy, 0.55f, paint)
        }

        // Nebula haze
        layout.haze.forEach { pos ->
            MilkyWay.project(pos, view, w, h)?.let { p ->
                val radius = (unit * 0.25).toFloat().coerceAtLeast(1f)
                paint.shader = RadialGradient(
                    p.x.toFloat(), p.y.toFloat(), radius,
                    intArrayOf(0x157D679C, Color.TRANSPARENT),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), radius, paint)
            }
        }
        paint.shader = null

        // Galactic core glow
        if (layout.memories.isNotEmpty()) {
            val cx = (w * 0.5).toFloat()
            val cy = (h * 0.55).toFloat()
            val radius = (unit * 0.48).toFloat().coerceAtLeast(1f)
            paint.shader = RadialGradient(
                cx, cy, radius,
                intArrayOf(
                    0xE5FFF4DB.toInt(),
                    0xAEDDC2C9.toInt(),
                    0x66CD91B1,
                    0x33635488,
                    Color.TRANSPARENT,
                ),
                floatArrayOf(0f, 0.04f, 0.19f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(cx, cy, radius, paint)
            paint.shader = null
        }

        // Spiral dust particles
        val dustCoords = Array(8) { ArrayList<Float>() }
        layout.dust.forEach { dot ->
            MilkyWay.project(dot.position, view, w, h)?.let { p ->
                val bucket = dustCoords[dot.group]
                bucket.add(p.x.toFloat())
                bucket.add(p.y.toFloat())
            }
        }
        paint.strokeCap = Paint.Cap.ROUND
        dustCoords.forEachIndexed { idx, coords ->
            if (coords.isEmpty()) return@forEachIndexed
            paint.color = milkyWayDustArgb[idx]
            paint.strokeWidth = if (idx == 7) 1.05f else 0.7f
            val arr = FloatArray(coords.size) { coords[it] }
            canvas.drawPoints(arr, paint)
        }

        // Memory stars
        val projected = MilkyWay.projectMemories(layout, view, w, h)
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.45f
        }
        projected.forEach { p ->
            val cx = p.x.toFloat()
            val cy = p.y.toFloat()
            val color = starColors[p.index]
            val radius = 1.4f
            paint.style = Paint.Style.FILL
            paint.color = withAlpha(color, 0.14f)
            canvas.drawCircle(cx, cy, radius * 3.5f, paint)
            paint.color = withAlpha(color, 0.32f)
            canvas.drawCircle(cx, cy, radius * 1.9f, paint)
            paint.color = 0xFFF1EDF6.toInt()
            canvas.drawCircle(cx, cy, radius, paint)
            if (p.index % 5 == 0) {
                linePaint.color = withAlpha(color, 0.55f)
                canvas.drawLine(cx - 3.6f, cy, cx + 3.6f, cy, linePaint)
                canvas.drawLine(cx, cy - 3.6f, cx, cy + 3.6f, linePaint)
            }
        }
    }

    private fun drawLightweightOnCanvas(
        canvas: Canvas,
        graph: Atlas.Graph,
        view: Atlas.Camera,
        w: Double,
        h: Double,
        starColors: List<Int>,
        isLocalStates: Boolean,
    ) {
        val galaxy = Galaxy.layout(graph)
        val tintArgb = if (!isLocalStates || starColors.isEmpty()) {
            val t = galaxy.profile.tint
            Color.rgb(
                (t.red * 255.0).roundToInt().coerceIn(0, 255),
                (t.green * 255.0).roundToInt().coerceIn(0, 255),
                (t.blue * 255.0).roundToInt().coerceIn(0, 255),
            )
        } else {
            val r = starColors.sumOf { Color.red(it) } / starColors.size
            val g = starColors.sumOf { Color.green(it) } / starColors.size
            val b = starColors.sumOf { Color.blue(it) } / starColors.size
            Color.rgb(r, g, b)
        }
        val accentArgb = 0xFFD4B77C.toInt()
        val unit = min(w * 0.38, h * 0.26) * view.zoom
        fun project(pos: Atlas.Vec3) = Atlas.project(Atlas.rotate(pos, view.yaw, view.pitch), w, h, view.zoom)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        canvas.drawColor(0xFF050912.toInt())

        // Ambient radial wash
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(
            (w * 0.5).toFloat(), (h * 0.49).toFloat(), (h * 0.58).toFloat().coerceAtLeast(1f),
            intArrayOf(withAlpha(tintArgb, 0.14f), 0x6B101323, Color.TRANSPARENT),
            floatArrayOf(0f, 0.6f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        paint.shader = null

        // Background dots
        repeat(Atlas.BACKGROUND_COUNT) { i ->
            Atlas.backgroundPoint(i, w, h, 0)?.let { p ->
                val base = if (i % 7 == 0) tintArgb else 0xFFCAD8EE.toInt()
                paint.color = withAlpha(base, (p.alpha * 0.82).toFloat())
                canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), p.radius.toFloat(), paint)
            }
        }

        // Astrolabe rings
        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.55f
        }
        listOf(0.57, 0.94, 1.34).forEachIndexed { ringIdx, radius ->
            val path = Path()
            var started = false
            repeat(121) { tick ->
                val angle = tick / 120.0 * PI * 2
                project(Atlas.Vec3(cos(angle) * radius, -0.05, sin(angle) * radius))?.let { p ->
                    if (!started) {
                        path.moveTo(p.x.toFloat(), p.y.toFloat())
                        started = true
                    } else {
                        path.lineTo(p.x.toFloat(), p.y.toFloat())
                    }
                }
            }
            ringPaint.color = withAlpha(accentArgb, if (ringIdx == 2) 0.22f else 0.11f)
            canvas.drawPath(path, ringPaint)
            if (ringIdx == 2) {
                repeat(72) { tick ->
                    val angle = tick / 72.0 * PI * 2
                    val major = tick % 6 == 0
                    val p = project(Atlas.Vec3(cos(angle) * radius, -0.05, sin(angle) * radius))
                    val outer = radius + if (major) 0.033 else 0.014
                    val q = project(Atlas.Vec3(cos(angle) * outer, -0.05, sin(angle) * outer))
                    if (p != null && q != null) {
                        ringPaint.color = withAlpha(accentArgb, if (major) 0.45f else 0.22f)
                        canvas.drawLine(p.x.toFloat(), p.y.toFloat(), q.x.toFloat(), q.y.toFloat(), ringPaint)
                    }
                }
            }
        }

        // Clouds
        galaxy.clouds.forEach { cloud ->
            project(cloud.position)?.let { p ->
                val radius = (cloud.radius * unit * p.scale).toFloat().coerceAtLeast(1f)
                paint.shader = RadialGradient(
                    p.x.toFloat(), p.y.toFloat(), radius,
                    intArrayOf(withAlpha(tintArgb, cloud.alpha.toFloat()), withAlpha(tintArgb, 0f)),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), radius, paint)
            }
        }
        paint.shader = null

        // Core
        if (galaxy.profile.hasMemories) {
            project(Atlas.Vec3(0.0, 0.0, 0.0))?.let { core ->
                val radius = (unit * 0.4).toFloat().coerceAtLeast(1f)
                paint.shader = RadialGradient(
                    core.x.toFloat(), core.y.toFloat(), radius,
                    intArrayOf(
                        withAlpha(0xFFFFF0D7.toInt(), 0.38f),
                        withAlpha(tintArgb, 0.25f),
                        withAlpha(tintArgb, 0f),
                    ),
                    floatArrayOf(0f, 0.18f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(core.x.toFloat(), core.y.toFloat(), radius, paint)
                paint.shader = null
            }
        }

        // Orbit dust
        galaxy.dust.forEachIndexed { i, dust ->
            project(dust.position)?.let { p ->
                val base = if (i % 4 == 0) 0xFFE9E1F0.toInt() else tintArgb
                paint.color = withAlpha(base, dust.alpha.toFloat())
                canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), (dust.radius * p.scale).toFloat(), paint)
            }
        }

        // Memory stars
        val points = Galaxy.projectStars(galaxy, view, w, h).sortedBy { it.depth }
        val stride = ((points.size + 69) / 70).coerceAtLeast(1)
        val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 0.55f
            color = withAlpha(0xFFF7EEDD.toInt(), 0.72f)
        }
        points.forEach { p ->
            val color = starColors[p.index]
            val radius = ((if (points.size > 500) 1.65 else 2.35) * p.scale).toFloat()
            val halo = p.index % stride == 0
            if (halo) {
                val hr = (radius + 8f).coerceAtLeast(1f)
                paint.shader = RadialGradient(
                    p.x.toFloat(), p.y.toFloat(), hr,
                    intArrayOf(withAlpha(color, 0.34f), withAlpha(color, 0f)),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
                canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), hr, paint)
                paint.shader = null
            }
            paint.color = withAlpha(color, 0.94f)
            canvas.drawCircle(p.x.toFloat(), p.y.toFloat(), radius, paint)
            if (halo) {
                val reach = radius * 2.4f
                canvas.drawLine(p.x.toFloat() - reach, p.y.toFloat(), p.x.toFloat() + reach, p.y.toFloat(), crossPaint)
                canvas.drawLine(p.x.toFloat(), p.y.toFloat() - reach, p.x.toFloat(), p.y.toFloat() + reach, crossPaint)
            }
        }
    }

    /**
     * Verifies a captured JPEG is decodable, matches minimum bounds, and is NOT a completely blank/black WebGL frame.
     * Space scenes are naturally dark, so we sample a dense 24x24 grid across the image and require real star/nebula light.
     */
    fun validateCapturedJpeg(
        bytes: ByteArray,
        minWidth: Int = 128,
        minHeight: Int = 128,
    ): Pair<Int, Int>? {
        if (bytes.size < 512) return null
        if ((bytes[0].toInt() and 0xFF) != 0xFF || (bytes[1].toInt() and 0xFF) != 0xD8) return null
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return try {
            if (bmp.width < minWidth || bmp.height < minHeight) return null
            val stepX = (bmp.width / 24).coerceAtLeast(1)
            val stepY = (bmp.height / 24).coerceAtLeast(1)
            var minLuma = 255
            var maxLuma = 0
            var litSamples = 0
            var y = stepY / 2
            while (y < bmp.height) {
                var x = stepX / 2
                while (x < bmp.width) {
                    val px = bmp.getPixel(x, y)
                    val luma = (Color.red(px) * 30 + Color.green(px) * 59 + Color.blue(px) * 11) / 100
                    if (luma < minLuma) minLuma = luma
                    if (luma > maxLuma) maxLuma = luma
                    if (luma >= 18) litSamples++
                    x += stepX
                }
                y += stepY
            }
            if (maxLuma < 22 || (maxLuma - minLuma) < 12 || litSamples < 2) {
                null
            } else {
                bmp.width to bmp.height
            }
        } finally {
            bmp.recycle()
        }
    }
}
