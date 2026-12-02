package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.rerere.rikkahub.testutil.createShellComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneAppSelectionDialogDeviceTest {
    @get:Rule val compose = createShellComposeRule()

    @Test fun searchAndBulkActionsUseOnlyVisibleResultsAndKeepHiddenGrants() {
        val music = (0 until 120).map { "com.example.music$it" to "音乐 $it" }
        val other = "com.example.calendar"
        val hidden = "org.example.no_launcher"
        val apps = mutableStateOf(music + (other to "日历"))
        val allowed = mutableStateOf(setOf(other, hidden))
        val requests = mutableListOf<Pair<Set<String>, Boolean>>()
        var closed = false
        compose.setContent { MaterialTheme {
            PhoneAppSelectionDialog(apps.value, allowed.value, false, null,
                select = { packages, selected ->
                    requests += packages to selected
                    allowed.value = if (selected) allowed.value + packages else allowed.value - packages
                }, close = { closed = true })
        } }
        compose.onNodeWithTag("phone-app-search").performTextReplacement("音乐")
        compose.onNodeWithTag("phone-app-selection-count").assertTextContains("当前结果 120 个", substring = true)
        compose.onNodeWithTag("phone-app-select-results").performClick()
        compose.runOnIdle {
            assertEquals(music.map { it.first }.toSet() to true, requests.single())
            assertEquals(122, allowed.value.size)
            assertTrue(allowed.value.containsAll(setOf(other, hidden)))
        }
        compose.onNodeWithTag("phone-app-selection-count").assertTextContains("已选 122 个应用", substring = true)
        compose.onNodeWithTag("phone-app-search").performTextReplacement("COM.EXAMPLE.MUSIC1")
        compose.onNodeWithTag("phone-app-clear-results").performClick()
        compose.runOnIdle {
            val expected = music.filter { it.first.startsWith("com.example.music1") }.map { it.first }.toSet()
            assertEquals(expected to false, requests.last())
            assertTrue(allowed.value.containsAll(setOf(other, hidden, "com.example.music0")))
            assertTrue(expected.none { it in allowed.value })
            apps.value = apps.value + ("com.example.future" to "未来新应用")
        }
        compose.waitForIdle()
        compose.onNodeWithText("完成").performClick()
        compose.runOnIdle {
            assertTrue(closed)
            assertEquals(2, requests.size)
            assertFalse("Refreshing the app list must not grant a newly installed app", "com.example.future" in allowed.value)
        }
    }

    @Test fun finishingWithoutChangesDoesNotWriteGrants() {
        val existing = setOf("org.example.existing")
        var requests = 0
        var closed = false
        compose.setContent { MaterialTheme {
            PhoneAppSelectionDialog(listOf("com.example.new" to "新应用"), existing, false, null,
                select = { _, _ -> requests++ }, close = { closed = true })
        } }
        compose.onNodeWithTag("phone-app-search").performTextReplacement("无匹配")
        compose.onNodeWithTag("phone-app-select-results").assertIsNotEnabled()
        compose.onNodeWithTag("phone-app-clear-results").assertIsNotEnabled()
        compose.onNodeWithText("完成").performClick()
        compose.runOnIdle { assertTrue(closed); assertEquals(0, requests) }
    }
}
