package me.rerere.rikkahub.ui.theme

import android.graphics.Typeface
import android.graphics.fonts.Font as AndroidFont
import android.graphics.fonts.FontFamily as AndroidFontFamily
import android.os.Build
import androidx.compose.material3.Typography
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import me.rerere.rikkahub.data.orbis.theme.THEME_FONT_MAX_BYTES
import me.rerere.rikkahub.data.orbis.theme.ThemeCustomFont
import java.io.File

internal data class ActiveCustomFont(
    val font: ThemeCustomFont,
    val fontFamily: FontFamily,
)

internal val LocalOrbisCustomFont = staticCompositionLocalOf<ActiveCustomFont?> { null }

private data class CustomFontCacheKey(
    val canonicalPath: String,
    val length: Long,
    val lastModified: Long,
    val fallbackFamilyName: String,
)

private object OrbisCustomFontCache {
    private val cache = LinkedHashMap<CustomFontCacheKey, FontFamily>()

    @Synchronized
    fun get(key: CustomFontCacheKey): FontFamily? = cache[key]

    @Synchronized
    fun put(key: CustomFontCacheKey, value: FontFamily) {
        cache.remove(key)
        cache[key] = value
        while (cache.size > 8) {
            cache.remove(cache.keys.first())
        }
    }
}

/**
 * Loads a local .ttf/.otf font file with full system fallback on API 29+ (`Typeface.CustomFallbackBuilder`)
 * so partial custom fonts (e.g., 5–30 handcrafted CJK glyphs) never show tofu boxes for missing characters
 * while shaping covered glyphs (including OpenType `calt` contextual alternates) natively via HarfBuzz.
 */
internal fun loadCustomFontFamilyWithFallback(
    file: File,
    fallbackFamilyName: String = "sans-serif",
    maxBytes: Long? = THEME_FONT_MAX_BYTES.toLong(),
): FontFamily? {
    if (!file.isFile) return null
    val len = file.length()
    if (len <= 0L || (maxBytes != null && len > maxBytes)) return null
    val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return null
    val key = CustomFontCacheKey(canonical.path, len, canonical.lastModified(), fallbackFamilyName)
    OrbisCustomFontCache.get(key)?.let { return it }
    val loaded = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val font = AndroidFont.Builder(canonical).build()
            val family = AndroidFontFamily.Builder(font).build()
            val typeface = Typeface.CustomFallbackBuilder(family)
                .setSystemFallback(fallbackFamilyName)
                .build()
            FontFamily(typeface)
        } else {
            Typeface.createFromFile(canonical) ?: return@runCatching null
            FontFamily(Font(canonical))
        }
    }.getOrNull() ?: return null
    OrbisCustomFontCache.put(key, loaded)
    return loaded
}

internal fun Typography.withCustomFont(fontFamily: FontFamily): Typography = copy(
    displayLarge = displayLarge.copy(fontFamily = fontFamily),
    displayMedium = displayMedium.copy(fontFamily = fontFamily),
    displaySmall = displaySmall.copy(fontFamily = fontFamily),
    headlineLarge = headlineLarge.copy(fontFamily = fontFamily),
    headlineMedium = headlineMedium.copy(fontFamily = fontFamily),
    headlineSmall = headlineSmall.copy(fontFamily = fontFamily),
    titleLarge = titleLarge.copy(fontFamily = fontFamily),
    titleMedium = titleMedium.copy(fontFamily = fontFamily),
    titleSmall = titleSmall.copy(fontFamily = fontFamily),
    bodyLarge = bodyLarge.copy(fontFamily = fontFamily),
    bodyMedium = bodyMedium.copy(fontFamily = fontFamily),
    bodySmall = bodySmall.copy(fontFamily = fontFamily),
    labelLarge = labelLarge.copy(fontFamily = fontFamily),
    labelMedium = labelMedium.copy(fontFamily = fontFamily),
    labelSmall = labelSmall.copy(fontFamily = fontFamily),
)
