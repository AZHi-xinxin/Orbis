package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme

/** Feedback is a sibling of the lazy list, so scrolling to a sticker cannot hide its result. */
@Composable
internal fun OrbisStickerGrid(feedback: List<String>, content: LazyGridScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
        if (feedback.isNotEmpty()) Column(
            Modifier.fillMaxWidth().heightIn(max = 104.dp).verticalScroll(rememberScrollState())
                .testTag("orbis-sticker-feedback").semantics { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            feedback.forEach { message ->
                Text(message, fontSize = 11.sp, lineHeight = 16.sp, color = OrbisTheme.colors.mutedInk)
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(4),
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).testTag("orbis-sticker-grid"),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(bottom = 8.dp),
            content = content,
        )
    }
}
