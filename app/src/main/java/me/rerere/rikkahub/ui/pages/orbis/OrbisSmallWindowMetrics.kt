package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.material3.adaptive.currentWindowDpSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration

/**
 * Proportional compaction metrics for chat input, bottom dock, and top title bar
 * when Orbis runs in a shrunk Android system freeform/split window or inside the
 * resizable Orbis in-app floating chat window.
 *
 * Full-size phone viewports (>= 340 dp wide and >= 580 dp tall, not embedded in a
 * floating window) resolve to [Normal] with scale = 1.0f, preserving exact default geometry.
 */
@Immutable
data class OrbisSmallWindowMetrics(
    val scale: Float,
    // ChatInput chrome
    val composerOuterHorizontalPaddingDp: Float,
    val composerOuterBottomPaddingDp: Float,
    val composerColumnSpacingDp: Float,
    val composerCornerRadiusDp: Float,
    val composerInnerHorizontalPaddingDp: Float,
    val composerInnerVerticalPaddingDp: Float,
    val expandButtonWidthDp: Float,
    val expandButtonHeightDp: Float,
    val expandIconSizeDp: Float,
    val auxIconButtonSizeDp: Float,
    val auxIconSizeDp: Float,
    val holdToTalkHeightDp: Float,
    val inputHorizontalPaddingDp: Float,
    val inputVerticalPaddingDp: Float,
    val inputFontSizeSp: Float,
    val inputLineHeightSp: Float,
    val inputMaxLines: Int,
    val sendButtonOuterSizeDp: Float,
    val sendButtonInnerSizeDp: Float,
    val sendButtonOuterRadiusDp: Float,
    val sendButtonInnerRadiusDp: Float,
    val sendIconSizeDp: Float,
    // OrbisBottomDock chrome
    val dockOuterHorizontalPaddingDp: Float,
    val dockOuterBottomPaddingDp: Float,
    val dockTotalHeightDp: Float,
    val dockBarHeightDp: Float,
    val dockBarRadiusDp: Float,
    val dockRowHorizontalPaddingDp: Float,
    val dockLabelFontSizeSp: Float,
    val dockLabelLineHeightSp: Float,
    val dockLabelVerticalPaddingDp: Float,
    val dockCenterSpacerWidthDp: Float,
    val dockStarSizeDp: Float,
    val dockStarBorderDp: Float,
    val dockStarIconSizeDp: Float,
    val dockNavButtonWidthDp: Float,
    val dockNavButtonHeightDp: Float,
    val dockConstellationWidthDp: Float,
    val dockConstellationHeightDp: Float,
    // Chat TopBar title chip & action row
    val topBarTitleMinHeightDp: Float,
    val topBarTitleHorizontalPaddingDp: Float,
    val topBarTitleVerticalPaddingDp: Float,
    val topBarTitleFontSizeSp: Float,
    val topBarTitleLineHeightSp: Float,
    val topBarRowMinHeightDp: Float = 52f,
    val topBarActionMaxScale: Float = 1f,
    // Chat list & message bubbles
    val chatListHorizontalPaddingDp: Float = 12f,
    val chatListVerticalSpacingDp: Float = 8f,
    val chatAvatarScale: Float = 1f,
    val chatAvatarBubbleGapDp: Float = 9f,
    val chatMessageFontScale: Float = 1f,
) {
    val isCompact: Boolean
        get() = scale < 0.999f

    companion object {
        internal const val MIN_SCALE = 0.62f
        internal const val NORMAL_MIN_HEIGHT_DP = 580f
        internal const val NORMAL_MIN_WIDTH_DP = 340f
        internal const val FLOATING_MAX_SCALE = 0.86f

        val Normal = OrbisSmallWindowMetrics(
            scale = 1f,
            composerOuterHorizontalPaddingDp = 12f,
            composerOuterBottomPaddingDp = 2f,
            composerColumnSpacingDp = 8f,
            composerCornerRadiusDp = 23f,
            composerInnerHorizontalPaddingDp = 8f,
            composerInnerVerticalPaddingDp = 4f,
            expandButtonWidthDp = 42f,
            expandButtonHeightDp = 46f,
            expandIconSizeDp = 19f,
            auxIconButtonSizeDp = 36f,
            auxIconSizeDp = 18f,
            holdToTalkHeightDp = 40f,
            inputHorizontalPaddingDp = 6f,
            inputVerticalPaddingDp = 12f,
            inputFontSizeSp = 14f,
            inputLineHeightSp = 21f,
            inputMaxLines = 5,
            sendButtonOuterSizeDp = 48f,
            sendButtonInnerSizeDp = 40f,
            sendButtonOuterRadiusDp = 16f,
            sendButtonInnerRadiusDp = 14f,
            sendIconSizeDp = 18f,
            dockOuterHorizontalPaddingDp = 14f,
            dockOuterBottomPaddingDp = 10f,
            dockTotalHeightDp = 72f,
            dockBarHeightDp = 58f,
            dockBarRadiusDp = 22f,
            dockRowHorizontalPaddingDp = 8f,
            dockLabelFontSizeSp = 10f,
            dockLabelLineHeightSp = 14f,
            dockLabelVerticalPaddingDp = 12f,
            dockCenterSpacerWidthDp = 80f,
            dockStarSizeDp = 66f,
            dockStarBorderDp = 5f,
            dockStarIconSizeDp = 36f,
            dockNavButtonWidthDp = 68f,
            dockNavButtonHeightDp = 48f,
            dockConstellationWidthDp = 62f,
            dockConstellationHeightDp = 42f,
            topBarTitleMinHeightDp = 48f,
            topBarTitleHorizontalPaddingDp = 10f,
            topBarTitleVerticalPaddingDp = 5f,
            topBarTitleFontSizeSp = 14f,
            topBarTitleLineHeightSp = 20f,
        )
    }
}

val LocalOrbisSmallWindowMetrics = compositionLocalOf<OrbisSmallWindowMetrics?> { null }

private fun lerpMetric(minValue: Float, normalValue: Float, t: Float): Float =
    minValue + (normalValue - minValue) * t

internal fun computeOrbisSmallWindowMetrics(
    viewportWidthDp: Float,
    viewportHeightDp: Float,
    embeddedInFloatingWindow: Boolean = false,
): OrbisSmallWindowMetrics {
    if (!viewportWidthDp.isFinite() || !viewportHeightDp.isFinite() || viewportWidthDp <= 0f || viewportHeightDp <= 0f) {
        return OrbisSmallWindowMetrics.Normal
    }

    val heightScale = (viewportHeightDp / OrbisSmallWindowMetrics.NORMAL_MIN_HEIGHT_DP)
        .coerceIn(OrbisSmallWindowMetrics.MIN_SCALE, 1f)
    val widthScale = (viewportWidthDp / OrbisSmallWindowMetrics.NORMAL_MIN_WIDTH_DP)
        .coerceIn(0.68f, 1f)
    var scale = minOf(heightScale, widthScale)
    if (embeddedInFloatingWindow) {
        scale = minOf(scale, OrbisSmallWindowMetrics.FLOATING_MAX_SCALE)
    }
    if (scale >= 0.999f) {
        return OrbisSmallWindowMetrics.Normal
    }

    val t = ((scale - OrbisSmallWindowMetrics.MIN_SCALE) / (1f - OrbisSmallWindowMetrics.MIN_SCALE))
        .coerceIn(0f, 1f)
    val n = OrbisSmallWindowMetrics.Normal

    return OrbisSmallWindowMetrics(
        scale = scale,
        composerOuterHorizontalPaddingDp = lerpMetric(6f, n.composerOuterHorizontalPaddingDp, t),
        composerOuterBottomPaddingDp = lerpMetric(1f, n.composerOuterBottomPaddingDp, t),
        composerColumnSpacingDp = lerpMetric(4f, n.composerColumnSpacingDp, t),
        composerCornerRadiusDp = lerpMetric(16f, n.composerCornerRadiusDp, t),
        composerInnerHorizontalPaddingDp = lerpMetric(5f, n.composerInnerHorizontalPaddingDp, t),
        composerInnerVerticalPaddingDp = lerpMetric(2f, n.composerInnerVerticalPaddingDp, t),
        expandButtonWidthDp = lerpMetric(30f, n.expandButtonWidthDp, t),
        expandButtonHeightDp = lerpMetric(32f, n.expandButtonHeightDp, t),
        expandIconSizeDp = lerpMetric(15f, n.expandIconSizeDp, t),
        auxIconButtonSizeDp = lerpMetric(28f, n.auxIconButtonSizeDp, t),
        auxIconSizeDp = lerpMetric(14f, n.auxIconSizeDp, t),
        holdToTalkHeightDp = lerpMetric(30f, n.holdToTalkHeightDp, t),
        inputHorizontalPaddingDp = lerpMetric(4f, n.inputHorizontalPaddingDp, t),
        inputVerticalPaddingDp = lerpMetric(5f, n.inputVerticalPaddingDp, t),
        inputFontSizeSp = lerpMetric(12f, n.inputFontSizeSp, t),
        inputLineHeightSp = lerpMetric(16.5f, n.inputLineHeightSp, t),
        inputMaxLines = when {
            scale <= 0.72f -> 2
            scale <= 0.88f -> 3
            else -> 5
        },
        sendButtonOuterSizeDp = lerpMetric(34f, n.sendButtonOuterSizeDp, t),
        sendButtonInnerSizeDp = lerpMetric(28f, n.sendButtonInnerSizeDp, t),
        sendButtonOuterRadiusDp = lerpMetric(12f, n.sendButtonOuterRadiusDp, t),
        sendButtonInnerRadiusDp = lerpMetric(10f, n.sendButtonInnerRadiusDp, t),
        sendIconSizeDp = lerpMetric(14f, n.sendIconSizeDp, t),
        dockOuterHorizontalPaddingDp = lerpMetric(8f, n.dockOuterHorizontalPaddingDp, t),
        dockOuterBottomPaddingDp = lerpMetric(3f, n.dockOuterBottomPaddingDp, t),
        dockTotalHeightDp = lerpMetric(44f, n.dockTotalHeightDp, t),
        dockBarHeightDp = lerpMetric(36f, n.dockBarHeightDp, t),
        dockBarRadiusDp = lerpMetric(14f, n.dockBarRadiusDp, t),
        dockRowHorizontalPaddingDp = lerpMetric(5f, n.dockRowHorizontalPaddingDp, t),
        dockLabelFontSizeSp = lerpMetric(8.5f, n.dockLabelFontSizeSp, t),
        dockLabelLineHeightSp = lerpMetric(12f, n.dockLabelLineHeightSp, t),
        dockLabelVerticalPaddingDp = lerpMetric(4f, n.dockLabelVerticalPaddingDp, t),
        dockCenterSpacerWidthDp = lerpMetric(48f, n.dockCenterSpacerWidthDp, t),
        dockStarSizeDp = lerpMetric(40f, n.dockStarSizeDp, t),
        dockStarBorderDp = lerpMetric(3f, n.dockStarBorderDp, t),
        dockStarIconSizeDp = lerpMetric(22f, n.dockStarIconSizeDp, t),
        dockNavButtonWidthDp = lerpMetric(48f, n.dockNavButtonWidthDp, t),
        dockNavButtonHeightDp = lerpMetric(34f, n.dockNavButtonHeightDp, t),
        dockConstellationWidthDp = lerpMetric(40f, n.dockConstellationWidthDp, t),
        dockConstellationHeightDp = lerpMetric(27f, n.dockConstellationHeightDp, t),
        topBarTitleMinHeightDp = lerpMetric(34f, n.topBarTitleMinHeightDp, t),
        topBarTitleHorizontalPaddingDp = lerpMetric(8f, n.topBarTitleHorizontalPaddingDp, t),
        topBarTitleVerticalPaddingDp = lerpMetric(3f, n.topBarTitleVerticalPaddingDp, t),
        topBarTitleFontSizeSp = lerpMetric(12.5f, n.topBarTitleFontSizeSp, t),
        topBarTitleLineHeightSp = lerpMetric(17f, n.topBarTitleLineHeightSp, t),
        topBarRowMinHeightDp = lerpMetric(38f, n.topBarRowMinHeightDp, t),
        topBarActionMaxScale = lerpMetric(0.74f, n.topBarActionMaxScale, t),
        chatListHorizontalPaddingDp = lerpMetric(6f, n.chatListHorizontalPaddingDp, t),
        chatListVerticalSpacingDp = lerpMetric(5f, n.chatListVerticalSpacingDp, t),
        chatAvatarScale = lerpMetric(0.76f, n.chatAvatarScale, t),
        chatAvatarBubbleGapDp = lerpMetric(5f, n.chatAvatarBubbleGapDp, t),
        chatMessageFontScale = lerpMetric(0.86f, n.chatMessageFontScale, t),
    )
}

@Composable
fun rememberOrbisSmallWindowMetrics(
    embeddedInFloatingWindow: Boolean = false,
): OrbisSmallWindowMetrics {
    LocalOrbisSmallWindowMetrics.current?.let { return it }
    val windowSize = currentWindowDpSize()
    val config = LocalConfiguration.current
    val widthDp = windowSize.width.value.takeIf { it > 0f } ?: config.screenWidthDp.toFloat()
    val heightDp = windowSize.height.value.takeIf { it > 0f } ?: config.screenHeightDp.toFloat()
    return remember(widthDp, heightDp, embeddedInFloatingWindow) {
        computeOrbisSmallWindowMetrics(
            viewportWidthDp = widthDp,
            viewportHeightDp = heightDp,
            embeddedInFloatingWindow = embeddedInFloatingWindow,
        )
    }
}
