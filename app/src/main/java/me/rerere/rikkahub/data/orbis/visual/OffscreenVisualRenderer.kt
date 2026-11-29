package me.rerere.rikkahub.data.orbis.visual

import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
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
            withTimeout(15_000) {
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
                    compose.invalidate()
                    presentation.window?.decorView?.invalidate()
                    frame.await().also { delivered = true }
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
            }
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
