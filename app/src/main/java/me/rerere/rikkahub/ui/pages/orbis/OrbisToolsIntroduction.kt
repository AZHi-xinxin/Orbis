package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.data.orbis.theme.themeArgb

/** The provider carries displayBody, including the human's current assistant-ink override. */
@Composable
internal fun OrbisToolsIntroduction(description: String, modifier: Modifier = Modifier) {
    val colors = OrbisTheme.colors
    val assistantInk = LocalInterfaceTheme.current?.body?.takeIf { it.interfaceTheme != null }
        ?.bubbles?.assistant?.text?.let { Color(themeArgb(it)) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("WORKSPACE & PLAY", fontSize = 10.sp, lineHeight = 14.sp,
            letterSpacing = 1.5.sp, fontWeight = FontWeight.Bold, color = assistantInk ?: colors.onSand,
            modifier = Modifier.testTag("tools-introduction-eyebrow"))
        Text("需要的时候，就在这里", fontSize = 23.sp, lineHeight = 29.sp,
            fontWeight = FontWeight.Bold, color = assistantInk ?: colors.ink,
            modifier = Modifier.testTag("tools-introduction-title").semantics { heading() })
        Text("连接与朗读在系统设置；书籍与音乐留在原 Orbis。",
            fontSize = 12.sp, lineHeight = 18.sp, color = assistantInk ?: colors.mutedInk,
            modifier = Modifier.testTag("tools-introduction-help"))
        Text(description, fontSize = 12.sp, lineHeight = 18.sp, color = assistantInk ?: colors.mutedInk,
            modifier = Modifier.testTag("tools-introduction-owner"))
    }
}
