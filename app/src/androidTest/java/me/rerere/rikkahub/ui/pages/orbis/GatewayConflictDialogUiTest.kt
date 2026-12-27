package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GatewayConflictDialogUiTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun independentRowsCancelReopenAndConfirmJustOnce() {
        val rows = listOf("旧连接", "旧连接", "旧版其余明细未保存")
        val submitted = mutableListOf<Set<Int>>()
        var open by mutableStateOf(true)
        var ready by mutableStateOf(true)
        compose.setContent { MaterialTheme {
            if (open) GatewayConflictDialog("合成会话", rows, ready, { submitted += it }, { open = false })
        } }
        fun row(index: Int) = compose.onNodeWithTag("sentinel-gateway-row-$index").performScrollTo()
        fun confirm() = compose.onNodeWithTag("sentinel-gateway-confirm")
        confirm().assertIsNotEnabled()
        row(0).assertIsOff().performClick().assertIsOn()
        row(1).assertIsOff().performClick()
        confirm().assertIsNotEnabled()
        compose.onNodeWithTag("sentinel-gateway-cancel").performClick()
        compose.runOnIdle { assertTrue(submitted.isEmpty()); open = true }
        row(0).assertIsOff()
        row(1).assertIsOff()
        rows.indices.forEach { row(it).performClick() }
        confirm().assertIsEnabled()
        compose.runOnIdle { ready = false }
        confirm().assertIsNotEnabled()
        compose.runOnIdle { ready = true }
        rows.indices.forEach { row(it).assertIsOff().performClick() }
        row(2).performClick()
        confirm().assertIsNotEnabled()
        row(2).performClick()
        confirm().assertIsEnabled().performClick().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf(setOf(0, 1, 2)), submitted) }
    }
}
