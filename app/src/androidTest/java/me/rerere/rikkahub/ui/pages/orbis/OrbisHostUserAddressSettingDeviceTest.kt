package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.withValidatedHostUserAddress
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic settings only. No model, network, real profile or request is started. */
@RunWith(AndroidJUnit4::class)
class OrbisHostUserAddressSettingDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun saveCancelAndClearOnlyChangeAddress() {
        val original = DisplaySetting(userNickname = "显示昵称", orbisChatDockHidden = true)
        val state = mutableStateOf(original)
        var saves = 0
        compose.setContent {
            MaterialTheme { OrbisVisualTheme(darkTheme = false) {
                OrbisHostUserAddressSetting(state.value.hostUserAddress) {
                    saves++; state.value = state.value.withValidatedHostUserAddress(it)
                }
            } }
        }
        compose.onNodeWithText("提示预览：（人类已读）").assertExists()
        compose.onNodeWithTag("orbis-host-user-address").performTextReplacement("临时草稿")
        compose.runOnIdle { assertEquals(original, state.value); assertEquals(0, saves) }
        compose.onNodeWithTag("orbis-host-user-address-cancel").performClick()
        compose.onNodeWithTag("orbis-host-user-address-save").assertIsNotEnabled()
        compose.onNodeWithTag("orbis-host-user-address").performTextReplacement(" 昕昕 ")
        compose.onNodeWithText("提示预览：（昕昕已读）").assertExists()
        compose.onNodeWithTag("orbis-host-user-address-save").performClick()
        compose.runOnIdle { assertEquals(original.copy(hostUserAddress = "昕昕"), state.value); assertEquals(1, saves) }
        compose.onNodeWithTag("orbis-host-user-address").performTextReplacement("")
        compose.runOnIdle { assertEquals("昕昕", state.value.hostUserAddress) }
        compose.onNodeWithTag("orbis-host-user-address-save").performClick()
        compose.onNodeWithText("提示预览：（人类已读）").assertExists()
        compose.runOnIdle { assertEquals(original, state.value); assertEquals(2, saves) }
    }

    @Test fun oversizedPasteIsRejectedThenSupplementaryCharactersCanBeSavedWhole() {
        val saved = mutableListOf<String>()
        compose.setContent {
            MaterialTheme { OrbisVisualTheme(darkTheme = false) {
                OrbisHostUserAddressSetting("原称呼", saved::add)
            } }
        }
        compose.onNodeWithTag("orbis-host-user-address").performTextReplacement("x".repeat(100_000))
        compose.onNodeWithTag("orbis-host-user-address").assertTextContains("原称呼")
        compose.onNodeWithTag("orbis-host-user-address-save").assertIsNotEnabled()
        compose.runOnIdle { assertTrue(saved.isEmpty()) }
        compose.onNodeWithTag("orbis-host-user-address-cancel").performClick()
        compose.onNodeWithTag("orbis-host-user-address").performTextReplacement("😀".repeat(80))
        compose.onNodeWithTag("orbis-host-user-address-save").performClick()
        compose.runOnIdle { assertEquals(listOf("😀".repeat(80)), saved) }
    }
}
