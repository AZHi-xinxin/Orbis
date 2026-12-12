package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A top-level destination has the same themed card backing as expandable settings. */
@Composable
internal fun OrbisSettingsCardLink(
    title: String, description: String, icon: ImageVector,
    modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    val colors = OrbisTheme.colors
    OrbisInterfaceSurface(
        role = "card", modifier = modifier.fillMaxWidth(), color = colors.panel, contentColor = colors.ink,
        shape = RoundedCornerShape(23.dp), border = BorderStroke(1.dp, colors.border.copy(alpha = .65f)),
    ) {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "打开$title", onClick = onClick)
                .heightIn(min = 64.dp).padding(horizontal = 13.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(Modifier.size(35.dp), color = colors.tintedPanel, shape = RoundedCornerShape(12.dp)) {
                Box(contentAlignment = Alignment.Center) { Icon(icon, null, Modifier.size(20.dp), tint = colors.indigo) }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = colors.ink)
                Text(description, fontSize = 10.sp, lineHeight = 15.sp, color = colors.mutedInk)
            }
            Text("›", fontSize = 18.sp, color = colors.mutedInk)
        }
    }
}
