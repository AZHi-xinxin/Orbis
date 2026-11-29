package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShizukuCardDeviceTest {
    @get:Rule val compose=createShellComposeRule()
    @Test fun visibleStatusToggleAndRealIdentityTest() {
        var enabled=false
        compose.setContent { MaterialTheme {
            Column(Modifier.verticalScroll(rememberScrollState())) {ShizukuCard(false,true) {enabled=it}}
        } }
        compose.onNodeWithTag("shizuku-status").assertTextContains("已授权",substring=true)
        compose.onNodeWithTag("shizuku-toggle").performScrollTo().performClick()
        compose.runOnIdle {assertTrue(enabled)}
        compose.onNodeWithTag("shizuku-test").performScrollTo().performClick()
        compose.waitUntil(15000) {compose.onAllNodesWithText("直连测试成功",substring=true).fetchSemanticsNodes().isNotEmpty()}
        compose.onNodeWithTag("shizuku-result").performScrollTo().assertTextContains("uid=2000",substring=true)
    }
}
