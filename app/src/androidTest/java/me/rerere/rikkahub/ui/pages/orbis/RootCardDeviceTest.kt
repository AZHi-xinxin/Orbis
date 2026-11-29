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
import com.topjohnwu.superuser.Shell
@RunWith(AndroidJUnit4::class)
class RootCardDeviceTest {
 @get:Rule val compose=createShellComposeRule()
 @Test fun visitingDoesNotAskForRootAndAssistantToggleWorks() {
  var enabled=false
  compose.setContent {MaterialTheme { Column(Modifier.verticalScroll(rememberScrollState())) {RootCard(false,true) {enabled=it}} }}
  compose.onNodeWithTag("root-card").assertExists()
  compose.onNodeWithTag("root-toggle").performScrollTo().performClick()
  compose.runOnIdle {assertTrue(enabled);assertNull(Shell.getCachedShell())}
 }
}
