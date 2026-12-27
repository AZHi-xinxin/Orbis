package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.data.model.OrbisToolFoldingConfig
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Pure UI test for human tool-folding & compacting manager. Zero Koin, disk or network. */
@RunWith(AndroidJUnit4::class)
class OrbisToolFoldingUiTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun humanCanToggleCustomFoldingCompactModeAndPresetsWithLocalRemarksOnly() {
        var latestEnabled = true
        var latestConfig = OrbisToolFoldingConfig()
        val sampleNames = listOf(
            "orbis_sentinel_read",
            "orbis_gallery_list",
            "mcp__MDLmcp__coupon_list",
            "compact",
        )

        compose.setContent {
            MaterialTheme {
                OrbisVisualTheme(darkTheme = false) {
                    var enabled by remember { mutableStateOf(latestEnabled) }
                    var config by remember { mutableStateOf(latestConfig) }
                    OrbisToolFoldingManagerContent(
                        assistantName = "合成助手",
                        toolNames = sampleNames,
                        enabled = enabled,
                        config = config,
                        onSave = { nextEn, nextCfg ->
                            enabled = nextEn
                            config = nextCfg
                            latestEnabled = nextEn
                            latestConfig = nextCfg
                        },
                        onDismiss = {},
                    )
                }
            }
        }

        // Built-in local tools show accurate Chinese remarks; MCP shows raw name only.
        compose.onNodeWithTag("orbis-tool-folding-list").performScrollToNode(hasTestTag("orbis-folding-item-orbis_sentinel_read"))
        compose.onNodeWithText("读取单条哨兵规则详情").assertIsDisplayed()
        compose.onNodeWithTag("orbis-folding-check-orbis_sentinel_read").assertIsOff()

        // Checking orbis_sentinel_read folds it; unchecking orbis_gallery_list unfolds it.
        compose.onNodeWithTag("orbis-folding-check-orbis_sentinel_read").performClick()
        compose.runOnIdle { assertTrue("orbis_sentinel_read" in latestConfig.foldedTools) }
        compose.onNodeWithTag("orbis-tool-folding-list").performScrollToNode(hasTestTag("orbis-folding-item-orbis_gallery_list"))
        compose.onNodeWithTag("orbis-folding-check-orbis_gallery_list").assertIsOn().performClick()
        compose.runOnIdle { assertTrue("orbis_gallery_list" in latestConfig.pinnedDirectTools) }

        // External MCP tool renders raw name only.
        compose.onNodeWithTag("orbis-tool-folding-list").performScrollToNode(hasTestTag("orbis-folding-item-mcp__MDLmcp__coupon_list"))
        compose.onNodeWithText("mcp__MDLmcp__coupon_list").assertIsDisplayed()

        // Scroll back to top controls and toggle "全部精简" + "一键默认折叠".
        compose.onNodeWithTag("orbis-tool-folding-list").performScrollToNode(hasTestTag("orbis-folding-compact-switch"))
        compose.onNodeWithTag("orbis-folding-compact-switch").assertIsOff().performClick()
        compose.runOnIdle { assertTrue(latestConfig.compactDirectDescriptions) }
        compose.onNodeWithTag("orbis-folding-preset-default").performClick()
        compose.runOnIdle {
            assertTrue(latestEnabled)
            assertTrue(latestConfig.useDefaultPreset)
            assertTrue(latestConfig.foldedTools.isEmpty())
            assertTrue(latestConfig.pinnedDirectTools.isEmpty())
            assertTrue(latestConfig.compactDirectDescriptions)
        }
        compose.onNodeWithTag("orbis-folding-preset-direct").performClick()
        compose.runOnIdle { assertFalse(latestConfig.useDefaultPreset) }
    }
}
