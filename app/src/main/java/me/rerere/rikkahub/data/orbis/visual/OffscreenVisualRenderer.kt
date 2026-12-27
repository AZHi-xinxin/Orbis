package me.rerere.rikkahub.data.orbis.visual

import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.*
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.*
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Renders only an app-owned, private display. Never mirrors/captures the phone or opens an activity. */
internal object OffscreenVisualRenderer {
    private val mutex = Mutex()
    suspend fun render(context: Context, widthDp: Int = 360, heightDp: Int = 760,
        content: @Composable (ready: () -> Unit, failed: () -> Unit) -> Unit): Bitmap = mutex.withLock {
        require(widthDp in 240..480 && heightDp in 180..800)
        withContext(Dispatchers.Main.immediate) {
            withTimeoutOrNull(15_000) {
                val width = widthDp * 3; val height = heightDp * 3
                val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
                val manager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                var display: android.hardware.display.VirtualDisplay? = null
                var presentation: Presentation? = null
                var compose: ComposeView? = null
                val owner = PreviewLifecycle()
                val ready = CompletableDeferred<Unit>(); val frame = CompletableDeferred<Bitmap>()
                var captureAfter = Long.MAX_VALUE
                var delivered = false
                try {
                    reader.setOnImageAvailableListener({ source ->
                        try { source.acquireLatestImage()?.use { image ->
                            if (System.nanoTime() >= captureAfter && !frame.isCompleted) {
                                val plane = image.planes[0]
                                val strideWidth = plane.rowStride / plane.pixelStride
                                val padded = Bitmap.createBitmap(strideWidth, height, Bitmap.Config.ARGB_8888)
                                try {
                                    padded.copyPixelsFromBuffer(plane.buffer)
                                    val bitmap = Bitmap.createBitmap(padded, 0, 0, width, height)
                                    if (bitmap === padded) frame.complete(padded.copy(Bitmap.Config.ARGB_8888, false))
                                    else frame.complete(bitmap)
                                } finally { padded.recycle() }
                            }
                        }
                        } catch(error: Exception) { frame.completeExceptionally(error) }
                    }, Handler(Looper.getMainLooper()))
                    display = checkNotNull(manager.createVirtualDisplay("Orbis-owned-artwork-preview", width, height, 480,
                        reader.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)) { "visual_display_unavailable" }
                    presentation = Presentation(context, display.display)
                    presentation.window?.apply {
                        setBackgroundDrawableResource(android.R.color.transparent)
                        addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
                        setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN)
                    }
                    compose = ComposeView(presentation.context).apply {
                        setViewTreeLifecycleOwner(owner)
                        setViewTreeSavedStateRegistryOwner(owner)
                        setViewTreeViewModelStoreOwner(owner)
                        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        setContent { content({ ready.complete(Unit) }, {
                            val error = IllegalStateException("visual_renderer_failed")
                            ready.completeExceptionally(error)
                            frame.completeExceptionally(error)
                        }) }
                    }
                    presentation.setContentView(compose, ViewGroup.LayoutParams(width, height))
                    presentation.show()
                    presentation.window?.setLayout(width, height)
                    owner.registry.currentState = Lifecycle.State.RESUMED
                    ready.await()
                    // The renderer has finished loading; request a later composed frame, not an onPageFinished placeholder.
                    delay(120)
                    captureAfter = System.nanoTime()
                    invalidateHierarchy(presentation.window?.decorView)
                    val captured = withTimeoutOrNull(2_000) { frame.await() }
                        ?: captureWindowFallback(presentation.window, width, height)
                    delivered = true
                    captured
                } finally {
                    withContext(NonCancellable) {
                        runCatching { reader.setOnImageAvailableListener(null, null) }
                        runCatching { compose?.disposeComposition() }
                        runCatching { presentation?.dismiss() }
                        runCatching { owner.registry.currentState = Lifecycle.State.DESTROYED }
                        runCatching { owner.viewModelStore.clear() }
                        runCatching { display?.release() }
                        runCatching { reader.close() }
                        if (frame.isCompleted && !delivered) runCatching { frame.getCompleted().recycle() }
                    }
                }
            } ?: run {
                Log.w("OrbisVisualRenderer", "render timeout after 15000ms (${widthDp}x${heightDp}dp)")
                throw IllegalStateException("visual_renderer_timeout")
            }
        }
    }

    /**
     * Keeps a single private VirtualDisplay / ComposeView alive while [content] captures one or more
     * sequential frames (e.g. scrolling a single WebView across full-page tiles without replaying actions).
     * Never leaks [TimeoutCancellationException] (which would cancel the caller's chat generation).
     */
    suspend fun <T> renderSession(
        context: Context,
        widthDp: Int = 360,
        heightDp: Int = 760,
        timeoutMs: Long = 25_000,
        content: @Composable (captureFrame: suspend () -> Bitmap, finish: (T) -> Unit, failed: (Throwable) -> Unit) -> Unit,
    ): T = mutex.withLock {
        require(widthDp in 240..480 && heightDp in 180..800)
        withContext(Dispatchers.Main.immediate) {
            withTimeoutOrNull(timeoutMs) {
                val width = widthDp * 3; val height = heightDp * 3
                val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
                val manager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                var display: android.hardware.display.VirtualDisplay? = null
                var presentation: Presentation? = null
                var compose: ComposeView? = null
                val owner = PreviewLifecycle()
                val result = CompletableDeferred<T>()
                var pendingFrame: CompletableDeferred<Bitmap>? = null
                var captureAfter = Long.MAX_VALUE
                try {
                    reader.setOnImageAvailableListener({ source ->
                        try {
                            // ALWAYS drain and close every incoming buffer so ImageReader's 3-slot BufferQueue never stalls!
                            source.acquireLatestImage()?.use { image ->
                                val active = pendingFrame
                                if (active != null && !active.isCompleted && System.nanoTime() >= captureAfter) {
                                    val plane = image.planes[0]
                                    val strideWidth = plane.rowStride / plane.pixelStride
                                    val padded = Bitmap.createBitmap(strideWidth, height, Bitmap.Config.ARGB_8888)
                                    try {
                                        padded.copyPixelsFromBuffer(plane.buffer)
                                        val bitmap = Bitmap.createBitmap(padded, 0, 0, width, height)
                                        if (bitmap === padded) active.complete(padded.copy(Bitmap.Config.ARGB_8888, false))
                                        else active.complete(bitmap)
                                    } finally { padded.recycle() }
                                }
                            }
                        } catch (error: Exception) {
                            pendingFrame?.completeExceptionally(error)
                        }
                    }, Handler(Looper.getMainLooper()))
                    display = checkNotNull(manager.createVirtualDisplay("Orbis-owned-artwork-preview", width, height, 480,
                        reader.surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)) { "visual_display_unavailable" }
                    presentation = Presentation(context, display.display)
                    presentation.window?.apply {
                        setBackgroundDrawableResource(android.R.color.transparent)
                        addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
                        setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN, WindowManager.LayoutParams.FLAG_FULLSCREEN)
                    }
                    val captureOne: suspend () -> Bitmap = {
                        withContext(Dispatchers.Main.immediate) {
                            val next = CompletableDeferred<Bitmap>()
                            pendingFrame = next
                            delay(80)
                            captureAfter = System.nanoTime()
                            invalidateHierarchy(presentation?.window?.decorView)
                            var deliveredFromReader = false
                            try {
                                val fromReader = withTimeoutOrNull(2_000) { next.await() }
                                if (fromReader != null) {
                                    deliveredFromReader = true
                                    fromReader
                                } else {
                                    // Static HWUI/Vulkan frame deduplication fallback: read composited window directly via PixelCopy.
                                    if (pendingFrame === next) pendingFrame = null
                                    captureAfter = Long.MAX_VALUE
                                    captureWindowFallback(presentation?.window, width, height)
                                }
                            } finally {
                                if (pendingFrame === next) pendingFrame = null
                                captureAfter = Long.MAX_VALUE
                                if (!deliveredFromReader && next.isCompleted && !next.isCancelled) {
                                    runCatching { next.getCompleted().recycle() }
                                }
                            }
                        }
                    }
                    compose = ComposeView(presentation.context).apply {
                        setViewTreeLifecycleOwner(owner)
                        setViewTreeSavedStateRegistryOwner(owner)
                        setViewTreeViewModelStoreOwner(owner)
                        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        setContent {
                            content(
                                captureOne,
                                { value -> result.complete(value) },
                                { error ->
                                    pendingFrame?.completeExceptionally(error)
                                    result.completeExceptionally(error)
                                },
                            )
                        }
                    }
                    presentation.setContentView(compose, ViewGroup.LayoutParams(width, height))
                    presentation.show()
                    presentation.window?.setLayout(width, height)
                    owner.registry.currentState = Lifecycle.State.RESUMED
                    result.await()
                } finally {
                    withContext(NonCancellable) {
                        runCatching { reader.setOnImageAvailableListener(null, null) }
                        runCatching {
                            val dangling = pendingFrame
                            pendingFrame = null
                            if (dangling != null && dangling.isCompleted && !dangling.isCancelled) {
                                runCatching { dangling.getCompleted().recycle() }
                            }
                        }
                        runCatching { compose?.disposeComposition() }
                        runCatching { presentation?.dismiss() }
                        runCatching { owner.registry.currentState = Lifecycle.State.DESTROYED }
                        runCatching { owner.viewModelStore.clear() }
                        runCatching { display?.release() }
                        runCatching { reader.close() }
                    }
                }
            } ?: run {
                Log.w("OrbisVisualRenderer", "renderSession timeout after ${timeoutMs}ms (${widthDp}x${heightDp}dp)")
                throw IllegalStateException("visual_renderer_timeout")
            }
        }
    }

    private fun invalidateHierarchy(view: View?) {
        if (view == null) return
        view.invalidate()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                invalidateHierarchy(view.getChildAt(i))
            }
        }
    }

    private suspend fun captureWindowFallback(window: Window?, width: Int, height: Int): Bitmap {
        val target = checkNotNull(window) { "visual_window_unavailable" }
        val dest = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        var succeeded = false
        try {
            val copyResult = withTimeoutOrNull(2_500) {
                suspendCancellableCoroutine<Int> { cont ->
                    try {
                        PixelCopy.request(
                            target,
                            dest,
                            { code -> if (cont.isActive) cont.resumeWith(Result.success(code)) },
                            Handler(Looper.getMainLooper()),
                        )
                    } catch (_: Exception) {
                        if (cont.isActive) cont.resumeWith(Result.success(PixelCopy.ERROR_UNKNOWN))
                    }
                }
            }
            if (copyResult == PixelCopy.SUCCESS) {
                succeeded = true
                return dest
            }
            Log.d("OrbisVisualRenderer", "PixelCopy fallback returned $copyResult, using decorView.draw")
            // Last-resort software draw of the app-owned offscreen Presentation decorView.
            val decor = target.decorView
            decor.draw(Canvas(dest))
            succeeded = true
            return dest
        } finally {
            if (!succeeded) dest.recycle()
        }
    }
    private class PreviewLifecycle : LifecycleOwner, SavedStateRegistryOwner, ViewModelStoreOwner {
        val registry = LifecycleRegistry(this)
        private val saved = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry
        override val viewModelStore = ViewModelStore()
        init { saved.performAttach(); saved.performRestore(null); registry.currentState = Lifecycle.State.CREATED }
    }
}
