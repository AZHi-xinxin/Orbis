package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.data.orbis.theme.ThemePackage

/** Synthetic prose only. Authored scene text/noise stays in its canvas, never in this paragraph. */
internal fun themePreviewAssistantText(body: ThemePackage): String {
    val expression = body.expression ?: return "风和星光都在这里。"
    if (expression.textStyle == null && expression.textVariation == null && expression.textStyles.isEmpty())
        return "风和星光都在这里。"
    return buildString {
        append("风经过窗边，别急，看这里。")
        expression.textStyles.keys.forEachIndexed { index, key ->
            append("\n[fx=$key]样式 ${index + 1}：风经过窗边[/fx]")
        }
    }
}
