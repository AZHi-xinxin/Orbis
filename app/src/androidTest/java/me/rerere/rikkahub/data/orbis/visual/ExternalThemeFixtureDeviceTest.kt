package me.rerere.rikkahub.data.orbis.visual

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.ui.components.message.*
import me.rerere.rikkahub.ui.pages.orbis.ThemeChatPreview
import me.rerere.rikkahub.ui.pages.orbis.OrbisVisualTheme
import me.rerere.rikkahub.ui.theme.*
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest

/** Opt-in local fixture. Private artwork is supplied on the isolated device, never in source. */
@RunWith(AndroidJUnit4::class)
class ExternalThemeFixtureDeviceTest {
    @Test fun localPackageRendersAtTwoAnimationTimes() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val relative = InstrumentationRegistry.getArguments().getString("theme_fixture")
        assumeTrue("No local fixture requested", relative != null)
        require(relative!!.matches(Regex("[A-Za-z0-9_-]+")))
        val fixture = File(context.cacheDir, relative)
        val body = parseTheme(File(fixture, "theme.json").readText())
        val assets = body.assets.associateWith { name ->
            val file = File(fixture, "assets/$name")
            assertTrue(file.isFile)
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            assertEquals(name.substringBefore('.'), digest)
            file.absolutePath
        }
        val store = ThemeRepository(File(context.cacheDir, "orbis-themes/external-fixture").canonicalFile)
        body.assets.forEach { name -> assertEquals(name, store.importAsset(File(assets.getValue(name)).readBytes(), name.substringAfterLast('.'))) }
        val entry = store.write(File(fixture, "theme.json").readText())
        val published = store.publish(entry.id, entry.revision)
        val ref = ThemeRef(entry.id, published.revision)
        store.confirm(ref)
        assertEquals(body, store.snapshot().resolve())
        val settings = Settings()
        val fingerprints = mutableListOf<String>()
        for (time in listOf(5000L, 18000L)) {
            val bitmap = OffscreenVisualRenderer.render(context, heightDp = 800) { ready, failed ->
                CompositionLocalProvider(LocalSettings provides settings, LocalThemePreviewTime provides time) {
                    RikkahubTheme(settingsOverride = settings) { OrbisVisualTheme {
                        val images = remember { mutableStateMapOf<Any, State<Boolean>>() }
                        CompositionLocalProvider(LocalThemeImageReadiness provides images) {
                            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(8.dp)) {
                                ThemeChatPreview(body, assets[body.background.asset], assets = assets,
                                    followHumanFont = false, onImageError = failed)
                            }
                        }
                        LaunchedEffect(Unit) {
                            withFrameNanos { }
                            snapshotFlow { images.values.all { it.value } }.first { it }
                            withFrameNanos { }
                            ready()
                        }
                    } }
                }
            }
            try {
                val output = File(context.cacheDir, "external-theme-$time.png")
                output.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                fingerprints += MessageDigest.getInstance("SHA-256").digest(output.readBytes()).joinToString("") { "%02x".format(it) }
                assertEquals(1080, bitmap.width)
            } finally { bitmap.recycle() }
        }
        if (body.hasMotion()) assertNotEquals(fingerprints[0], fingerprints[1])
    }
}
