package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** The launcher keeps its explanation in one optional, scrollable surface. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbisToolsHelpDialog(ownerDescription: String, onDismiss: () -> Unit) {
    BasicAlertDialog(onDismissRequest = onDismiss) {
        val colors = OrbisTheme.colors
        OrbisInterfaceSurface(
            role = "card", modifier = Modifier.fillMaxWidth().testTag("tools-help-dialog"),
            shape = RoundedCornerShape(24.dp), color = colors.panel, contentColor = colors.ink,
        ) {
            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(
                    Modifier.weight(1f, fill = false).heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState()).testTag("tools-help-scroll"),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    OrbisToolsIntroduction(ownerDescription)
                    OrbisSettingsNote("打开入口不代表执行操作；设备权限仍在「后台与权限」管理。")
                }
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text("知道了") }
            }
        }
    }
}
