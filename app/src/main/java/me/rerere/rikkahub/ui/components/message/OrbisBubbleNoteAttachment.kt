package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import me.rerere.rikkahub.data.orbis.theme.ThemeBubbleNote
import me.rerere.rikkahub.data.orbis.theme.themeArgb
import me.rerere.rikkahub.ui.theme.LocalOrbisCustomFont
import java.io.File

internal data class ResolvedBubbleNote(
    val spec: ThemeBubbleNote,
    val imagePath: String? = null,
    val fontFamily: FontFamily? = null,
)

private data class NotePaperPalette(
    val bg: Color,
    val ink: Color,
    val border: Color,
    val ruleLine: Color?,
    val tapeColor: Color?,
)

private fun paletteForPaper(spec: ThemeBubbleNote): NotePaperPalette {
    val default = when (spec.paper) {
        "kraft" -> NotePaperPalette(
            bg = Color(0xFFEEDDC2),
            ink = Color(0xFF3D2E1E),
            border = Color(0xFFCBB28E),
            ruleLine = null,
            tapeColor = null,
        )
        "letter" -> NotePaperPalette(
            bg = Color(0xFFFAF6EE),
            ink = Color(0xFF2C384E),
            border = Color(0xFFD9CFC0),
            ruleLine = Color(0xFFD9CFC0).copy(alpha = 0.55f),
            tapeColor = null,
        )
        "sticky" -> NotePaperPalette(
            bg = Color(0xFFFFF6B8),
            ink = Color(0xFF3B3322),
            border = Color(0xFFE6D98B),
            ruleLine = null,
            tapeColor = Color(0xFFE9DFC9).copy(alpha = 0.72f),
        )
        "plain" -> NotePaperPalette(
            bg = Color(0xFFFFFEFB),
            ink = Color(0xFF2B3445),
            border = Color(0xFFDCE1E8),
            ruleLine = null,
            tapeColor = null,
        )
        else -> NotePaperPalette( // torn
            bg = Color(0xFFFFFDF7),
            ink = Color(0xFF2D3648),
            border = Color(0xFFDAD1C2),
            ruleLine = null,
            tapeColor = Color(0xFFE8DFCE).copy(alpha = 0.65f),
        )
    }
    val resolvedBg = spec.bg?.let { runCatching { Color(themeArgb(it)) }.getOrNull() } ?: default.bg
    val resolvedInk = spec.ink?.let { runCatching { Color(themeArgb(it)) }.getOrNull() } ?: default.ink
    return default.copy(bg = resolvedBg, ink = resolvedInk)
}

/** Deterministic hand-torn top/bottom paper slip outline keyed by message seed. */
private class TornPaperSlipShape(private val seed: Int) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val step = with(density) { 8.dp.toPx() }.coerceAtLeast(4f)
        val amp = with(density) { 2.6.dp.toPx() }
        val sideAmp = with(density) { 1.1.dp.toPx() }
        val path = Path().apply {
            var hash = seed * 1103515245 + 12345
            fun jitter(scale: Float): Float {
                hash = hash * 1664525 + 1013904223
                val frac = ((hash ushr 16) and 0xFF) / 255f
                return frac * scale
            }
            moveTo(sideAmp, amp)
            var x = step
            while (x < size.width - step * 0.5f) {
                lineTo(x, jitter(amp * 1.4f))
                x += step
            }
            lineTo(size.width - sideAmp, amp * 0.8f)
            var y = step
            while (y < size.height - step * 0.5f) {
                lineTo(size.width - jitter(sideAmp * 1.3f), y)
                y += step * 1.6f
            }
            lineTo(size.width - sideAmp, size.height - amp)
            x = size.width - step
            while (x > step * 0.5f) {
                lineTo(x, size.height - jitter(amp * 1.5f))
                x -= step
            }
            lineTo(sideAmp, size.height - amp * 0.8f)
            y = size.height - step
            while (y > step * 0.5f) {
                lineTo(jitter(sideAmp * 1.3f), y)
                y -= step * 1.6f
            }
            close()
        }
        return Outline.Generic(path)
    }
}

@Composable
internal fun OrbisMessageBubbleNoteAttachment(
    messageId: String,
    note: ResolvedBubbleNote,
    modifier: Modifier = Modifier,
) {
    val spec = note.spec
    var expanded by remember(messageId, spec) { mutableStateOf(false) }
    val alignment = when (spec.align) {
        "center" -> Alignment.Center
        "end" -> Alignment.CenterEnd
        else -> Alignment.CenterStart
    }
    val topTuck = if (spec.type == "native") (-4).dp else (-2).dp
    Box(
        modifier = modifier
            .fillMaxWidth()
            .offset(y = topTuck)
            .padding(top = 2.dp, bottom = 4.dp)
            .testTag("orbis-bubble-note-$messageId"),
        contentAlignment = alignment,
    ) {
        when (spec.type) {
            "image" -> {
                val imageFile = note.imagePath?.let(::File)?.takeIf { it.isFile }
                if (imageFile != null) {
                    Box(
                        modifier = Modifier
                            .graphicsLayer { rotationZ = spec.rotation }
                            .widthIn(min = 72.dp, max = spec.widthDp.dp)
                            .heightIn(min = 48.dp, max = 260.dp)
                            .clickable { expanded = true }
                            .testTag("orbis-bubble-note-image"),
                    ) {
                        AsyncImage(
                            model = imageFile,
                            contentDescription = spec.caption ?: "手绘小纸条",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .widthIn(max = spec.widthDp.dp)
                                .heightIn(max = 260.dp),
                        )
                    }
                }
            }
            "native" -> {
                NativeHandwrittenNoteCard(
                    seed = messageId.hashCode(),
                    note = note,
                    enlarged = false,
                    modifier = Modifier
                        .graphicsLayer { rotationZ = spec.rotation }
                        .widthIn(min = 112.dp, max = spec.widthDp.dp)
                        .clickable { expanded = true }
                        .testTag("orbis-bubble-note-native"),
                )
            }
        }
    }

    if (expanded) {
        val clipboard = LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = { expanded = false },
            title = { Text(if (spec.type == "image") (spec.caption ?: "小纸条") else "小纸条") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (spec.type == "image") {
                        val imageFile = note.imagePath?.let(::File)?.takeIf { it.isFile }
                        if (imageFile != null) {
                            AsyncImage(
                                model = imageFile,
                                contentDescription = spec.caption ?: "手绘小纸条",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 420.dp),
                            )
                        }
                    } else {
                        NativeHandwrittenNoteCard(
                            seed = messageId.hashCode(),
                            note = note,
                            enlarged = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (spec.type == "native" && !spec.text.isNullOrBlank()) {
                        TextButton(onClick = {
                            clipboard.setText(AnnotatedString(spec.text))
                            expanded = false
                        }) { Text("复制字条") }
                    }
                    TextButton(onClick = { expanded = false }) { Text("收起") }
                }
            },
        )
    }
}

@Composable
private fun NativeHandwrittenNoteCard(
    seed: Int,
    note: ResolvedBubbleNote,
    enlarged: Boolean,
    modifier: Modifier = Modifier,
) {
    val spec = note.spec
    val palette = remember(spec.paper, spec.bg, spec.ink) { paletteForPaper(spec) }
    val shape: Shape = remember(spec.paper, seed) {
        when (spec.paper) {
            "torn" -> TornPaperSlipShape(seed)
            "sticky" -> RoundedCornerShape(4.dp)
            "plain" -> RoundedCornerShape(12.dp)
            else -> RoundedCornerShape(8.dp)
        }
    }
    val effectiveFamily = note.fontFamily
        ?: LocalOrbisCustomFont.current?.fontFamily
        ?: FontFamily.Serif
    val fontSize = (spec.fontSizeSp * if (enlarged) 1.2f else 1f).coerceIn(12f, 34f)
    val lineHeight = (fontSize * 1.55f).sp

    Box(modifier = modifier) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = shape,
            color = palette.bg,
            shadowElevation = if (enlarged) 1.dp else 3.dp,
            border = BorderStroke(0.8.dp, palette.border),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .drawBehind {
                        // Subtle deterministic paper grain
                        repeat(48) { i ->
                            val px = (((seed xor (i * 197)) and 0x3FF) / 1023f) * size.width
                            val py = (((seed xor (i * 331)) and 0x3FF) / 1023f) * size.height
                            drawCircle(
                                color = Color(0xFF8C735B).copy(alpha = 0.055f),
                                radius = 0.7.dp.toPx(),
                                center = Offset(px, py),
                            )
                        }
                        // Ruled horizontal stationery lines for "letter" style
                        palette.ruleLine?.let { lineColor ->
                            val step = lineHeight.toPx().coerceAtLeast(24f)
                            var y = step * 1.15f
                            val pad = 12.dp.toPx()
                            while (y < size.height - 10.dp.toPx()) {
                                drawLine(
                                    color = lineColor,
                                    start = Offset(pad, y),
                                    end = Offset(size.width - pad, y),
                                    strokeWidth = 0.8.dp.toPx(),
                                )
                                y += step
                            }
                        }
                    }
                    .padding(
                        horizontal = if (enlarged) 18.dp else 14.dp,
                        vertical = if (enlarged) 16.dp else 11.dp,
                    ),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (palette.tapeColor != null && !enlarged) {
                    Spacer(Modifier.height(2.dp))
                }
                Text(
                    text = spec.text.orEmpty(),
                    color = palette.ink,
                    fontFamily = effectiveFamily,
                    fontSize = fontSize.sp,
                    lineHeight = lineHeight,
                )
                spec.signature?.takeIf { it.isNotBlank() }?.let { sig ->
                    Text(
                        text = sig,
                        color = palette.ink.copy(alpha = 0.72f),
                        fontFamily = effectiveFamily,
                        fontSize = (fontSize * 0.78f).coerceAtLeast(11f).sp,
                        fontStyle = FontStyle.Italic,
                        textAlign = TextAlign.End,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        // Subtle semi-translucent tape accent on top center for torn / sticky slips
        palette.tapeColor?.takeIf { !enlarged }?.let { tape ->
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .offset(y = (-4).dp)
                    .width(42.dp)
                    .height(10.dp)
                    .background(tape, RoundedCornerShape(2.dp)),
            )
        }
    }
}
