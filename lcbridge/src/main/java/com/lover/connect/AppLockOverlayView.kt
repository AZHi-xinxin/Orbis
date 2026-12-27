package com.lover.connect

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class DoubleTapUnlockOutcome {
    ARMED,
    CONFIRMED,
}

internal class DoubleTapUnlockGate(
    private val windowMs: Long = 5_000L,
) {
    private var armedAtMs: Long? = null

    fun onTap(nowMs: Long): DoubleTapUnlockOutcome {
        val previous = armedAtMs
        if (previous != null && nowMs >= previous && nowMs - previous <= windowMs) {
            armedAtMs = null
            return DoubleTapUnlockOutcome.CONFIRMED
        }
        armedAtMs = nowMs
        return DoubleTapUnlockOutcome.ARMED
    }

    fun reset() {
        armedAtMs = null
    }

    fun isArmedAt(nowMs: Long): Boolean {
        val previous = armedAtMs ?: return false
        return nowMs >= previous && nowMs - previous <= windowMs
    }
}

private val LOCK_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

internal fun formatLockUnlockCountdown(
    unlockAtMs: Long,
    nowMs: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    if (unlockAtMs <= 0L) return "手动解锁后恢复使用"
    val remainingMs = unlockAtMs - nowMs
    val clock = Instant.ofEpochMilli(unlockAtMs).atZone(zoneId).format(LOCK_TIME_FMT)
    if (remainingMs <= 0L) return "预计 $clock 自动解锁 · 即将恢复"
    val totalMinutes = ((remainingMs + 59_999L) / 60_000L).coerceAtLeast(1L)
    if (remainingMs < 60_000L) return "预计 $clock 自动解锁 · 不到 1 分钟"
    val hours = totalMinutes / 60L
    val mins = totalMinutes % 60L
    val remainLabel = when {
        hours > 0L && mins > 0L -> "${hours} 小时 ${mins} 分钟"
        hours > 0L -> "${hours} 小时"
        else -> "${mins} 分钟"
    }
    return "预计 $clock 自动解锁 · 还剩 $remainLabel"
}

fun resolveLockedAppDisplayLabel(context: Context, packageName: String): String {
    val clean = packageName.trim()
    if (clean.isEmpty()) return "该应用"
    return runCatching {
        val pm = context.packageManager
        val info = pm.getApplicationInfo(clean, 0)
        pm.getApplicationLabel(info).toString().trim().takeIf { it.isNotEmpty() }
    }.getOrNull() ?: clean
}

internal data class AppLockOverlayHandle(
    val rootView: View,
    val cleanup: () -> Unit,
)

private class StarryLockBackdropView(context: Context) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stars = arrayOf(
        floatArrayOf(0.14f, 0.12f, 2.2f, 0.55f),
        floatArrayOf(0.82f, 0.16f, 2.8f, 0.70f),
        floatArrayOf(0.28f, 0.24f, 1.6f, 0.42f),
        floatArrayOf(0.71f, 0.27f, 1.8f, 0.48f),
        floatArrayOf(0.90f, 0.34f, 2.1f, 0.40f),
        floatArrayOf(0.10f, 0.42f, 1.7f, 0.36f),
        floatArrayOf(0.22f, 0.76f, 2.4f, 0.52f),
        floatArrayOf(0.84f, 0.78f, 2.0f, 0.48f),
        floatArrayOf(0.62f, 0.86f, 2.6f, 0.62f),
        floatArrayOf(0.36f, 0.90f, 1.7f, 0.38f),
        floatArrayOf(0.48f, 0.15f, 1.5f, 0.35f),
        floatArrayOf(0.16f, 0.64f, 1.5f, 0.32f),
    )

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        bgPaint.shader = LinearGradient(
            0f, 0f, w * 0.25f, h.toFloat(),
            intArrayOf(
                Color.parseColor("#0D0C1D"),
                Color.parseColor("#1B1633"),
                Color.parseColor("#131325"),
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP,
        )
        glowPaint.shader = RadialGradient(
            w * 0.5f, h * 0.38f, (maxOf(w, h) * 0.55f).coerceAtLeast(1f),
            intArrayOf(
                Color.argb(66, 168, 134, 245),
                Color.argb(26, 232, 165, 196),
                Color.TRANSPARENT,
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        canvas.drawRect(0f, 0f, w, h, glowPaint)
        val density = resources.displayMetrics.density
        for (star in stars) {
            starPaint.color = Color.argb((star[3] * 255).toInt().coerceIn(0, 255), 245, 238, 255)
            canvas.drawCircle(w * star[0], h * star[1], star[2] * density, starPaint)
        }
    }
}

private fun decodeCircularAvatarBitmap(path: String?, sizePx: Int): Bitmap? {
    if (path.isNullOrBlank() || sizePx <= 0) return null
    val file = File(path)
    if (!file.isFile || !file.canRead() || file.length() > 16L * 1024L * 1024L) return null
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= sizePx && bounds.outHeight / (sample * 2) >= sizePx) {
            sample *= 2
        }
        val raw = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        try {
            val side = minOf(raw.width, raw.height)
            val x = (raw.width - side) / 2
            val y = (raw.height - side) / 2
            val square = Bitmap.createBitmap(raw, x, y, side, side)
            try {
                val scaled = Bitmap.createScaledBitmap(square, sizePx, sizePx, true)
                try {
                    val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(out)
                    val pathClip = Path().apply {
                        addOval(RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), Path.Direction.CW)
                    }
                    canvas.clipPath(pathClip)
                    canvas.drawBitmap(scaled, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
                    out
                } finally {
                    if (scaled !== square) scaled.recycle()
                }
            } finally {
                if (square !== raw) square.recycle()
            }
        } finally {
            raw.recycle()
        }
    }.getOrNull()
}

internal fun buildAppLockOverlayView(
    context: Context,
    packageName: String,
    lockMessage: String,
    unlockAtMs: Long,
    lockerName: String?,
    lockerAvatarPath: String?,
    onReturnToOrbis: () -> Unit,
    onBackToHome: () -> Unit,
    onEmergencyUnlockConfirmed: () -> Unit,
): AppLockOverlayHandle {
    val density = context.resources.displayMetrics.density
    fun dp(v: Int): Int = (v * density).toInt()
    fun dpf(v: Float): Float = v * density

    val mainHandler = Handler(Looper.getMainLooper())
    val doubleTapGate = DoubleTapUnlockGate(windowMs = 5_000L)
    val avatarSizePx = dp(68)
    val avatarBitmap = decodeCircularAvatarBitmap(lockerAvatarPath, avatarSizePx)

    val root = FrameLayout(context).apply {
        isClickable = true
        isFocusable = true
    }
    root.addView(
        StarryLockBackdropView(context),
        FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
    )

    val scroll = ScrollView(context).apply {
        isFillViewport = true
        overScrollMode = View.OVER_SCROLL_NEVER
    }
    val outer = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(24), dp(56), dp(24), dp(40))
    }

    val card = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(24), dp(28), dp(24), dp(24))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpf(28f)
            setColor(Color.argb(214, 30, 26, 52))
            setStroke(dp(1), Color.argb(85, 226, 212, 255))
        }
    }

    // Top identity: circular AI avatar (with soft luminous ring) or warm star badge
    val avatarRing = FrameLayout(context).apply {
        setPadding(dp(3), dp(3), dp(3), dp(3))
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(54, 216, 185, 255))
            setStroke(dp(1), Color.argb(145, 240, 214, 255))
        }
    }
    if (avatarBitmap != null) {
        val img = ImageView(context).apply {
            setImageBitmap(avatarBitmap)
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        avatarRing.addView(img, FrameLayout.LayoutParams(avatarSizePx, avatarSizePx, Gravity.CENTER))
    } else {
        val badgeText = TextView(context).apply {
            text = lockerName?.firstOrNull()?.toString() ?: "✦"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (lockerName != null) 26f else 28f)
            setTextColor(Color.parseColor("#F9F2FF"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#6B52AE"), Color.parseColor("#A772B8")),
            ).apply {
                shape = GradientDrawable.OVAL
            }
        }
        avatarRing.addView(badgeText, FrameLayout.LayoutParams(avatarSizePx, avatarSizePx, Gravity.CENTER))
    }
    card.addView(
        avatarRing,
        LinearLayout.LayoutParams(avatarSizePx + dp(6), avatarSizePx + dp(6)).apply {
            bottomMargin = dp(12)
        },
    )

    val whoText = TextView(context).apply {
        text = if (!lockerName.isNullOrBlank()) "$lockerName 帮你暂锁了这个应用" else "应用已暂时锁定"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(Color.parseColor("#E3D8FF"))
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    card.addView(
        whoText,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        },
    )

    val appLabel = resolveLockedAppDisplayLabel(context, packageName)
    val appChip = TextView(context).apply {
        text = "已暂停 · $appLabel"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(Color.parseColor("#CFC6EC"))
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(5), dp(12), dp(5))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpf(999f)
            setColor(Color.argb(45, 255, 255, 255))
            setStroke(dp(1), Color.argb(48, 224, 210, 255))
        }
    }
    card.addView(
        appChip,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(20)
        },
    )

    val divider = View(context).apply {
        setBackgroundColor(Color.argb(46, 226, 212, 255))
    }
    card.addView(
        divider,
        LinearLayout.LayoutParams(dp(56), dp(1)).apply {
            bottomMargin = dp(18)
        },
    )

    val messageView = TextView(context).apply {
        text = lockMessage.trim().ifEmpty { "先休息一会儿，稍后再看吧" }
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        setTextColor(Color.parseColor("#FFFDFB"))
        setLineSpacing(dpf(6f), 1.12f)
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    card.addView(
        messageView,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(16)
        },
    )

    val countdownView = TextView(context).apply {
        text = formatLockUnlockCountdown(unlockAtMs, System.currentTimeMillis())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        setTextColor(Color.parseColor("#F5D8E8"))
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(6), dp(14), dp(6))
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpf(999f)
            setColor(Color.argb(38, 244, 178, 212))
        }
    }
    card.addView(
        countdownView,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(26)
        },
    )

    // Primary button: Back to Orbis
    val returnOrbisBtn = TextView(context).apply {
        text = if (!lockerName.isNullOrBlank()) "回到 Orbis 找 $lockerName" else "回到 Orbis"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
        setTextColor(Color.parseColor("#1A132B"))
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(14), dp(20), dp(14))
        isClickable = true
        isFocusable = true
        background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.parseColor("#F6D6E8"), Color.parseColor("#D6C6FF")),
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpf(999f)
        }
        setOnClickListener { onReturnToOrbis() }
    }
    card.addView(
        returnOrbisBtn,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(12)
        },
    )

    // Secondary button: Back to Home
    val backHomeBtn = TextView(context).apply {
        text = "返回桌面"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        setTextColor(Color.parseColor("#EFEAFF"))
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        setPadding(dp(20), dp(13), dp(20), dp(13))
        isClickable = true
        isFocusable = true
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpf(999f)
            setColor(Color.argb(36, 255, 255, 255))
            setStroke(dp(1), Color.argb(72, 224, 212, 255))
        }
        setOnClickListener { onBackToHome() }
    }
    card.addView(
        backHomeBtn,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(18)
        },
    )

    // Restrained double-tap emergency unlock
    fun styleEmergencyButton(view: TextView, armed: Boolean) {
        if (armed) {
            view.text = "再点一次确认解除全部锁定"
            view.setTextColor(Color.parseColor("#FFD2DC"))
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(999f)
                setColor(Color.argb(58, 228, 96, 128))
                setStroke(dp(1), Color.argb(140, 255, 168, 190))
            }
        } else {
            view.text = "紧急解除全部锁定（双击）"
            view.setTextColor(Color.argb(185, 210, 200, 232))
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(999f)
                setColor(Color.TRANSPARENT)
            }
        }
    }

    lateinit var emergencyBtn: TextView
    val resetEmergencyRunnable = Runnable {
        doubleTapGate.reset()
        styleEmergencyButton(emergencyBtn, armed = false)
    }
    emergencyBtn = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(9), dp(16), dp(9))
        isClickable = true
        isFocusable = true
        styleEmergencyButton(this, armed = false)
        setOnClickListener {
            when (doubleTapGate.onTap(System.currentTimeMillis())) {
                DoubleTapUnlockOutcome.ARMED -> {
                    mainHandler.removeCallbacks(resetEmergencyRunnable)
                    styleEmergencyButton(this, armed = true)
                    mainHandler.postDelayed(resetEmergencyRunnable, 5_000L)
                }
                DoubleTapUnlockOutcome.CONFIRMED -> {
                    mainHandler.removeCallbacks(resetEmergencyRunnable)
                    onEmergencyUnlockConfirmed()
                }
            }
        }
    }
    card.addView(
        emergencyBtn,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
    )

    outer.addView(
        card,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
    )
    scroll.addView(
        outer,
        FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
    )
    root.addView(
        scroll,
        FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
    )

    val countdownTicker = object : Runnable {
        override fun run() {
            countdownView.text = formatLockUnlockCountdown(unlockAtMs, System.currentTimeMillis())
            if (unlockAtMs > 0L && System.currentTimeMillis() < unlockAtMs) {
                mainHandler.postDelayed(this, 15_000L)
            }
        }
    }
    if (unlockAtMs > 0L) {
        mainHandler.postDelayed(countdownTicker, 15_000L)
    }

    return AppLockOverlayHandle(
        rootView = root,
        cleanup = {
            mainHandler.removeCallbacks(resetEmergencyRunnable)
            mainHandler.removeCallbacks(countdownTicker)
            doubleTapGate.reset()
            if (avatarBitmap != null && !avatarBitmap.isRecycled) {
                avatarBitmap.recycle()
            }
        },
    )
}
