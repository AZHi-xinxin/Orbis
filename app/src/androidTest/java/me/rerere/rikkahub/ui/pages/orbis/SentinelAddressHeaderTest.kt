package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.data.orbis.sentinel.SentinelAddressSettings
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SentinelAddressHeaderTest {
    @get:Rule val compose = createShellComposeRule()

    private fun capture(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, name).outputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun narrowLargeTextEditorSavesAndRestoresWithoutChangingBeforeSave() {
        var saved by mutableStateOf(SentinelAddressSettings())
        var writes = 0
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, 1.6f)) {
                MaterialTheme { Column(Modifier.width(300.dp).verticalScroll(rememberScrollState())) {
                    SentinelAddressHeader(saved, false, null) { enabled, name -> saved = SentinelAddressSettings(enabled, name); writes++ }
                } }
            }
        }
        compose.onNodeWithTag("sentinel-address-input").assertDoesNotExist()
        compose.onNodeWithTag("sentinel-address-open").performClick()
        compose.onNodeWithTag("sentinel-address-save").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("sentinel-address-input").performScrollTo().performTextInput("昕昕")
        compose.runOnIdle { assertEquals(0, writes); assertFalse(saved.enabled) }
        compose.onNodeWithTag("sentinel-address-save").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(SentinelAddressSettings(true, "昕昕"), saved); assertEquals(1, writes) }
        capture("sentinel-address-large.png")
        compose.onNodeWithTag("sentinel-address-default").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(SentinelAddressSettings(false, "昕昕"), saved); assertEquals(2, writes) }
    }

    @Test fun disabledSaveAndBusyStateCannotPublishOrHideAnUnconfirmedWrite() {
        var saving by mutableStateOf(false)
        var notice by mutableStateOf<String?>(null)
        compose.setContent { MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            SentinelAddressHeader(SentinelAddressSettings(), saving, notice) { _, _ -> saving = true }
        } } }
        compose.onNodeWithTag("sentinel-address-open").performClick()
        compose.onNodeWithTag("sentinel-address-input").performTextInput("字".repeat(41))
        compose.onNodeWithTag("sentinel-address-save").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("sentinel-address-input").performTextReplacement("小猫")
        compose.onNodeWithTag("sentinel-address-save").performScrollTo().performClick()
        compose.onNodeWithTag("sentinel-address-save").assertIsNotEnabled()
        compose.onNodeWithTag("sentinel-address-open").assertIsNotEnabled()
        compose.runOnIdle { saving = false; notice = "保存未确认，请重新打开核对；未重置规则。" }
        compose.onNodeWithTag("sentinel-address-notice").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("全局称呼：小猫").assertDoesNotExist()
    }
}
