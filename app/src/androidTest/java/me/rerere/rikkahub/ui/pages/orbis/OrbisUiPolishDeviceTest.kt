package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.orbis.integration.OrbisIntegration
import me.rerere.rikkahub.testutil.createShellComposeRule
import me.rerere.rikkahub.ui.components.ai.OrbisNavigationVisibilityPill
import me.rerere.rikkahub.ui.context.LocalSettings
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Synthetic local UI only: no services, stored credentials, current chat, or network. */
@RunWith(AndroidJUnit4::class)
class OrbisUiPolishDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Composable private fun Frame(content: @Composable () -> Unit) {
        val density = LocalDensity.current
        CompositionLocalProvider(LocalSettings provides Settings(), LocalDensity provides Density(density.density, 1.8f)) {
            MaterialTheme { OrbisVisualTheme(darkTheme = false) { OrbisInterfaceTheme(content = content) } }
        }
    }

    @Test fun collapsedConnectionsKeepDistinctEditorsAndUnavailableCardOnSmallScreen() {
        val opened = mutableListOf<OrbisIntegration>()
        compose.setContent { Frame {
            Box(Modifier.size(320.dp, 420.dp)) {
                OrbisConnectionsContent(OrbisConnectionStatus("已启用", true), OrbisConnectionStatus("未启用"),
                    OrbisConnectionStatus("暂未开放"), false, onOpen = { opened += it })
            }
        } }
        compose.onNodeWithText("1 项已启用").assertIsDisplayed()
        compose.onNodeWithText("ST 星盘").performClick()
        compose.onNodeWithTag("connections-list").performScrollToNode(hasTestTag("connection-hub"))
        compose.onNodeWithText("TechHub").performClick()
        compose.onNodeWithTag("connections-list").performScrollToNode(hasTestTag("connection-consultation"))
        compose.onNodeWithText("暂未开放").assertIsDisplayed()
        compose.onNodeWithTag("connection-consultation").assertHasNoClickAction()
        compose.runOnIdle { assertEquals(listOf(OrbisIntegration.ST_ATLAS, OrbisIntegration.TECH_HUB), opened) }
    }

    @Test fun navigationVisibilityControlRemainsAvailableForBothStatesAtLargeFont() {
        compose.setContent { Frame {
            var hidden by remember { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                OrbisNavigationVisibilityPill(hidden) { hidden = it }
            }
        } }
        compose.onNodeWithText("隐藏导航栏").assertIsDisplayed().performClick()
        compose.onNodeWithText("显示导航栏").assertIsDisplayed().performClick()
        compose.onNodeWithText("隐藏导航栏").assertIsDisplayed()
    }

    @Test fun toolsHelpCanScrollAndDismissWithoutLosingAnyOriginalExplanation() {
        compose.setContent { Frame {
            var open by remember { mutableStateOf(true) }
            if (open) OrbisToolsHelpDialog("这是通用工具入口，内容归属上方显示的全局助手。") { open = false }
        } }
        compose.onNodeWithTag("tools-help-dialog").assertIsDisplayed()
        compose.onNodeWithText("打开入口不代表执行操作；设备权限仍在「后台与权限」管理。").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("tools-introduction-title").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("知道了").assertIsDisplayed().performClick()
        compose.onNodeWithTag("tools-help-dialog").assertDoesNotExist()
    }
}
