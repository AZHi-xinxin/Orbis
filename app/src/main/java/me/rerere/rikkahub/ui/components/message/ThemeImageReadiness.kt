package me.rerere.rikkahub.ui.components.message

import androidx.compose.runtime.*

/** Preview-only observer. Normal screens do not wait for this registry or change their image loading. */
internal val LocalThemeImageReadiness = staticCompositionLocalOf<MutableMap<Any, State<Boolean>>?> { null }

@Composable internal fun rememberThemeImageReady(model: Any): () -> Unit {
    val registry = LocalThemeImageReadiness.current
    val key = remember(model) { Any() }
    val loaded = remember(model) { mutableStateOf(false) }
    DisposableEffect(registry, key) {
        registry?.put(key, loaded)
        onDispose { registry?.remove(key) }
    }
    return { loaded.value = true }
}
