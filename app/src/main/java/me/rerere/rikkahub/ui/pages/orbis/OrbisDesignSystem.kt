package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.data.orbis.theme.surfaceFor
import me.rerere.rikkahub.ui.components.message.ThemeChromeSurface
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.ui.theme.CustomTheme
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.presets.deepSeekColorScheme
import kotlin.math.cos
import kotlin.math.sin

/** Visual tokens only: these components neither fetch nor invent application state. */
@Immutable
data class OrbisColors(
    val page: Color,
    val pageTop: Color,
    val panel: Color,
    val raisedPanel: Color,
    val tintedPanel: Color,
    val ink: Color,
    val mutedInk: Color,
    val border: Color,
    val accent: Color,
    val onAccent: Color,
    val sand: Color,
    val onSand: Color,
    val indigo: Color,
    val onIndigo: Color,
    val dock: Color,
    val onDock: Color,
    val homeButton: Color,
    val star: Color,
)

object OrbisPalette {
    val Light = OrbisColors(
        page = Color(0xFFFBF6ED),
        pageTop = Color(0xFFF5E8D3),
        panel = Color(0xFFFFFBF4),
        raisedPanel = Color(0xFFFFFFFF),
        tintedPanel = Color(0xFFF0EFF5),
        ink = Color(0xFF24283B),
        mutedInk = Color(0xFF686276),
        border = Color(0xFFDDD6CD),
        accent = Color(0xFF65506D),
        onAccent = Color(0xFFFFFFFF),
        sand = Color(0xFFF4E2C2),
        onSand = Color(0xFF805438),
        indigo = Color(0xFF485D91),
        onIndigo = Color(0xFFFFFFFF),
        dock = Color(0xFF303448),
        onDock = Color(0xFFF4EBD8),
        homeButton = Color(0xFF485D91),
        star = Color(0xFFF9DFAA),
    )

    val Dark = OrbisColors(
        page = Color(0xFF171827),
        pageTop = Color(0xFF252337),
        panel = Color(0xFF242638),
        raisedPanel = Color(0xFF303248),
        tintedPanel = Color(0xFF292D40),
        ink = Color(0xFFF4EBDD),
        mutedInk = Color(0xFFC1BACD),
        border = Color(0xFF545165),
        accent = Color(0xFFD4BCD9),
        onAccent = Color(0xFF302137),
        sand = Color(0xFF4A3B2B),
        onSand = Color(0xFFEDCE9A),
        indigo = Color(0xFFBCCAFF),
        onIndigo = Color(0xFF202D51),
        dock = Color(0xFF25283D),
        onDock = Color(0xFFF2E7D0),
        homeButton = Color(0xFF3C4B73),
        star = Color(0xFFFFE5AD),
    )

    val DeepSeekLight = OrbisColors(
        page = Color.White,
        pageTop = Color.White,
        panel = Color.White,
        raisedPanel = Color(0xFFF7F7F8),
        tintedPanel = Color(0xFFEDF2FF),
        ink = Color(0xFF171717),
        mutedInk = Color(0xFF686B73),
        border = Color(0xFFE1E3E8),
        accent = Color(0xFF3B63D9),
        onAccent = Color.White,
        sand = Color(0xFFF0F1F3),
        onSand = Color(0xFF565B64),
        indigo = Color(0xFF3B63D9),
        onIndigo = Color.White,
        dock = Color(0xFFF5F6F8),
        onDock = Color(0xFF565B64),
        homeButton = Color(0xFFEDF2FF),
        star = Color(0xFF3B63D9),
    )

    val DeepSeekDark = OrbisColors(
        page = Color(0xFF1A1A1A),
        pageTop = Color(0xFF1A1A1A),
        panel = Color(0xFF232323),
        raisedPanel = Color(0xFF2B2B2B),
        tintedPanel = Color(0xFF2B344B),
        ink = Color(0xFFF0F0F0),
        mutedInk = Color(0xFFB0B0B0),
        border = Color(0xFF414141),
        accent = Color(0xFF89A7FF),
        onAccent = Color(0xFF102552),
        sand = Color(0xFF303030),
        onSand = Color(0xFFD0D0D0),
        indigo = Color(0xFF89A7FF),
        onIndigo = Color(0xFF102552),
        dock = Color(0xFF262626),
        onDock = Color(0xFFD2D2D2),
        homeButton = Color(0xFF2B344B),
        star = Color(0xFF89A7FF),
    )
}

private val LocalOrbisColors = staticCompositionLocalOf<OrbisColors?> { null }
/** Set once by the actual selected preset; nested native pages inherit it unchanged. */
val LocalOrbisDeepSeekStyle = staticCompositionLocalOf { false }
/** Active user/AI-created CustomTheme palette when selected over built-in Orbis/DeepSeek/Season presets. */
val LocalOrbisCustomTheme = staticCompositionLocalOf<CustomTheme?> { null }

internal fun orbisColorsFromColorScheme(scheme: ColorScheme, dark: Boolean): OrbisColors = OrbisColors(
    page = scheme.background,
    pageTop = if (dark) scheme.surfaceContainer else scheme.surfaceContainerHigh,
    panel = scheme.surfaceContainerLow,
    raisedPanel = if (dark) scheme.surfaceContainerHigh else scheme.surfaceContainerLowest,
    tintedPanel = scheme.primaryContainer,
    ink = scheme.onSurface,
    mutedInk = scheme.onSurfaceVariant,
    border = scheme.outlineVariant,
    accent = scheme.primary,
    onAccent = scheme.onPrimary,
    sand = scheme.secondaryContainer,
    onSand = scheme.onSecondaryContainer,
    indigo = scheme.tertiary,
    onIndigo = scheme.onTertiary,
    dock = if (dark) scheme.surfaceContainerHigh else scheme.surfaceContainer,
    onDock = scheme.onSurface,
    homeButton = scheme.primaryContainer,
    star = scheme.primary,
)

internal fun resolveOrbisVisualColors(
    darkTheme: Boolean,
    deepSeekStyle: Boolean,
    inherited: OrbisColors? = null,
    inheritedDarkTheme: Boolean = darkTheme,
    season: OrbisSeason = OrbisSeason.NONE,
    customTheme: CustomTheme? = null,
): OrbisColors = inherited?.takeIf { inheritedDarkTheme == darkTheme } ?: when {
    deepSeekStyle && darkTheme -> OrbisPalette.DeepSeekDark
    deepSeekStyle -> OrbisPalette.DeepSeekLight
    customTheme != null -> orbisColorsFromColorScheme(customTheme.generateColorScheme(darkTheme), darkTheme)
    season != OrbisSeason.NONE -> orbisSeasonColors(season, darkTheme)
    darkTheme -> OrbisPalette.Dark
    else -> OrbisPalette.Light
}

object OrbisTheme {
    val colors: OrbisColors
        @Composable
        @ReadOnlyComposable
        get() = resolveOrbisVisualColors(LocalDarkMode.current, LocalOrbisDeepSeekStyle.current,
            inherited = LocalOrbisColors.current, season = LocalOrbisSeason.current,
            customTheme = LocalOrbisCustomTheme.current).let { original ->
                LocalChatTheme.current?.body?.colors?.let { c ->
                    fun color(hex: String) = Color(me.rerere.rikkahub.data.orbis.theme.themeArgb(hex))
                    val chrome = LocalChatTheme.current!!.body.chrome
                    original.copy(dock = color(chrome.dock ?: c.surface), onDock = color(chrome.onDock ?: c.text),
                        star = if (LocalChatTheme.current!!.followHumanAccent) original.star else color(chrome.star ?: c.primary), homeButton = color(c.surface),
                        page = color(c.background), pageTop = color(c.background), panel = color(c.surface),
                        raisedPanel = color(chrome.composer ?: c.surface), tintedPanel = color(c.surface), ink = color(c.text), mutedInk = color(c.textSecondary),
                        onSand = color(chrome.headerIcon ?: c.primary), indigo = color(c.primary), onIndigo = color(c.onPrimary),
                        accent = if (LocalChatTheme.current!!.followHumanAccent) original.accent else color(c.primary),
                        onAccent = if (LocalChatTheme.current!!.followHumanAccent) original.onAccent else color(c.onPrimary),
                        border = color(c.textSecondary).copy(alpha = .3f))
                } ?: original
            }
}

/**
 * Scoped native theme, not a preference write or a replacement for the original Orbis HTML.
 * The host decides when this preset applies; set [useOrbisMaterialColors] to false to retain
 * its current Material color scheme. Existing typography, font scaling and shapes survive.
 */
@Composable
internal fun OrbisInterfaceTheme(content: @Composable () -> Unit) {
    // Settings and navigation are interface chrome. A chat material may have a pale
    // fixed surface with night-adapted ink; that pair must not paint these panels.
    val authored = LocalChatTheme.current?.takeIf { it.body.interfaceTheme != null } ?: LocalInterfaceTheme.current
    val original = resolveOrbisVisualColors(LocalDarkMode.current, LocalOrbisDeepSeekStyle.current,
        inherited = if (LocalChatTheme.current != null) null else LocalOrbisColors.current,
        season = LocalOrbisSeason.current,
        customTheme = LocalOrbisCustomTheme.current)
    CompositionLocalProvider(LocalChatTheme provides null, LocalInterfaceTheme provides authored) {
        OrbisVisualTheme(colors = authored?.interfaceColors(original) ?: original, content = content)
    }
}

@Composable
fun OrbisVisualTheme(
    darkTheme: Boolean = LocalDarkMode.current,
    colors: OrbisColors = if (LocalChatTheme.current != null && darkTheme == LocalDarkMode.current) OrbisTheme.colors
        else resolveOrbisVisualColors(darkTheme, LocalOrbisDeepSeekStyle.current,
        inherited = LocalOrbisColors.current, inheritedDarkTheme = LocalDarkMode.current,
        season = LocalOrbisSeason.current, customTheme = LocalOrbisCustomTheme.current),
    useOrbisMaterialColors: Boolean = true,
    content: @Composable () -> Unit,
) {
    val inheritedScheme = MaterialTheme.colorScheme
    val scheme = if (!useOrbisMaterialColors) inheritedScheme
    else if (LocalOrbisDeepSeekStyle.current) deepSeekColorScheme(inheritedScheme, colors, darkTheme)
    else inheritedScheme.copy(
        primary = colors.accent,
        onPrimary = colors.onAccent,
        primaryContainer = colors.tintedPanel,
        onPrimaryContainer = colors.ink,
        secondary = colors.onSand,
        onSecondary = colors.sand,
        secondaryContainer = colors.sand,
        onSecondaryContainer = colors.onSand,
        tertiary = colors.indigo,
        onTertiary = colors.onIndigo,
        tertiaryContainer = colors.tintedPanel,
        onTertiaryContainer = colors.ink,
        background = colors.page,
        onBackground = colors.ink,
        surface = colors.panel,
        onSurface = colors.ink,
        surfaceVariant = colors.tintedPanel,
        onSurfaceVariant = colors.mutedInk,
        surfaceTint = Color.Transparent,
        surfaceBright = colors.raisedPanel,
        surfaceDim = colors.page,
        surfaceContainerLowest = colors.page,
        surfaceContainerLow = colors.panel,
        surfaceContainer = colors.panel,
        surfaceContainerHigh = colors.raisedPanel,
        surfaceContainerHighest = colors.tintedPanel,
        outline = colors.accent.copy(alpha = 0.55f),
        outlineVariant = colors.border,
    )
    CompositionLocalProvider(LocalOrbisColors provides colors, LocalDarkMode provides darkTheme) {
        MaterialTheme(
            colorScheme = scheme,
            typography = MaterialTheme.typography,
            shapes = MaterialTheme.shapes,
            content = content,
        )
    }
}

/** In a Scaffold, pass its padding separately and leave this inset argument at zero. */
@Composable
fun OrbisPageSurface(
    modifier: Modifier = Modifier,
    windowInsets: WindowInsets = WindowInsets(0, 0, 0, 0),
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = OrbisTheme.colors
    if (LocalInterfaceTheme.current != null) {
        OrbisInterfaceCanvas(modifier.fillMaxSize().windowInsetsPadding(windowInsets), content)
        return
    }
    Box(
        modifier = modifier.fillMaxSize()
            .background(Brush.verticalGradient(listOf(colors.pageTop, colors.page, colors.page)))
            .windowInsetsPadding(windowInsets),
        content = content,
    )
}

/**
 * A bounded page/sheet viewport. Do not nest it inside another vertical scroll container.
 * A ModalBottomSheet/Scaffold already handling insets should pass WindowInsets(0, 0, 0, 0).
 * No fixed content height or hidden overflow: large text can reach every action by scrolling.
 */
@Composable
fun OrbisScrollablePanel(
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    windowInsets: WindowInsets = WindowInsets.safeDrawing,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth().windowInsetsPadding(windowInsets)
            .verticalScroll(scrollState).padding(contentPadding),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        content = content,
    )
}

/** Compact real title/avatar slots; no demonstration user, provider or status is supplied. */
@Composable
fun OrbisPageHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    avatar: (@Composable () -> Unit)? = null,
    navigationIcon: (@Composable () -> Unit)? = null,
    compact: Boolean = false,
    titleAccessory: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val colors = OrbisTheme.colors
    val deepSeekStyle = LocalOrbisDeepSeekStyle.current
    OrbisInterfaceSurface(role = "header", modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(0.dp),
        radius = 0, color = colors.page.copy(alpha = if (deepSeekStyle) 1f else .86f)) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Match the prototype's mobile media rule without shrinking touch targets.
        val narrow = maxWidth <= 540.dp
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 76.dp)
                .drawBehind {
                    val stroke = 1.dp.toPx()
                    drawLine(colors.border.copy(alpha = .65f),
                        Offset(0f, size.height - stroke / 2),
                        Offset(size.width, size.height - stroke / 2), strokeWidth = stroke)
                }
                .padding(start = if (narrow) 12.dp else 16.dp,
                    end = if (narrow) 10.dp else 16.dp, top = 12.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (narrow) 7.dp else 11.dp),
        ) {
            navigationIcon?.invoke()
            if (avatar != null) {
                Surface(shape = RoundedCornerShape(15.dp), color = Color.Transparent,
                    contentColor = if (LocalInterfaceTheme.current != null || deepSeekStyle) colors.accent else Color.White,
                    shadowElevation = if (deepSeekStyle) 0.dp else 7.dp,
                    modifier = Modifier.size(42.dp)) {
                    Box(Modifier.background(Brush.linearGradient(
                        if (LocalInterfaceTheme.current != null || deepSeekStyle) listOf(colors.tintedPanel, colors.tintedPanel)
                        else listOf(Color(0xFF23335B), Color(0xFF5B78B6)))),
                        contentAlignment = Alignment.Center) { avatar() }
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, color = colors.ink, fontWeight = FontWeight(790),
                        maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 17.sp, lineHeight = 22.sp, letterSpacing = .17.sp),
                        modifier = Modifier.weight(1f, fill = false).semantics { heading() })
                    titleAccessory?.invoke()
                }
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, color = colors.mutedInk,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 15.sp),
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            actions()
        }
    }
}

}

/** One explicit tint for the chat toolbar, including hand-drawn and text icons. */
@Composable internal fun orbisHeaderIconColor(): Color =
    LocalChatTheme.current?.body?.chrome?.headerIcon?.let { Color(me.rerere.rikkahub.data.orbis.theme.themeArgb(it)) }
        ?: OrbisTheme.colors.accent

/** A 39 dp visual control inside an explicit 48 dp accessible hit area. */
@Composable
fun OrbisHeaderIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    backgroundOpacity: Float = .75f,
    content: @Composable () -> Unit,
) {
    IconButton(onClick = onClick, modifier = modifier.size(48.dp)) {
        OrbisHeaderControlSurface(backgroundOpacity, modifier = Modifier.size(39.dp),
            shape = RoundedCornerShape(13.dp)) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) { content() }
            }
        }
    }
}

/** Fade only the backdrop; preserve the selected theme, outline and content contrast. */
@Composable
internal fun OrbisHeaderControlSurface(
    backgroundOpacity: Float,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(12.dp),
    content: @Composable () -> Unit,
) {
    val colors = OrbisTheme.colors
    val opacity = backgroundOpacity.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: .75f
    ThemeChromeSurface(role = "header", radius = 12, modifier = modifier, shape = shape,
        color = colors.raisedPanel.copy(alpha = opacity), contentColor = orbisHeaderIconColor(),
        border = BorderStroke(1.dp, colors.border.copy(alpha = .65f))) {
        content()
    }
}

/**
 * Concise single-line human summary with an optional expandable detail disclosure,
 * keeping pages airy while preserving full technical boundaries one tap away.
 */
@Composable
fun OrbisCollapsibleHint(
    summary: String,
    detail: String,
    modifier: Modifier = Modifier,
    defaultExpanded: Boolean = false,
    expandLabel: String = "说明",
    collapseLabel: String = "收起",
) {
    val colors = OrbisTheme.colors
    var expanded by rememberSaveable(summary) { mutableStateOf(defaultExpanded) }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = summary,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 16.sp),
                color = colors.mutedInk,
            )
            Surface(
                onClick = { expanded = !expanded },
                shape = RoundedCornerShape(999.dp),
                color = colors.tintedPanel.copy(alpha = 0.72f),
                contentColor = colors.mutedInk,
                border = BorderStroke(0.8.dp, colors.border.copy(alpha = 0.65f)),
            ) {
                Text(
                    text = if (expanded) "$collapseLabel ▴" else "$expandLabel ▾",
                    fontSize = 10.sp,
                    lineHeight = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
        AnimatedVisibility(visible = expanded) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                color = colors.tintedPanel.copy(alpha = 0.55f),
                border = BorderStroke(0.8.dp, colors.border.copy(alpha = 0.55f)),
            ) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp, lineHeight = 17.sp),
                    color = colors.mutedInk,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                )
            }
        }
    }
}

/** Reusable cream/night panel for real controls, not a clickable imitation of a setting. */
@Composable
fun OrbisPanelCard(
    modifier: Modifier = Modifier,
    title: String? = null,
    supportingText: String? = null,
    headerAction: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = OrbisTheme.colors
    OrbisInterfaceSurface(role = "card",
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = colors.panel,
        contentColor = colors.ink,
        border = BorderStroke(1.dp, colors.border.copy(alpha = .7f)),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (title != null || supportingText != null || headerAction != null) {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (title != null) Text(title, style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { heading() })
                        if (supportingText != null) Text(supportingText,
                            style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                    }
                    headerAction?.invoke()
                }
            }
            content()
        }
    }
}

/** The host supplies genuine routing/availability; there is deliberately no default list. */
@Immutable
data class OrbisNavigationItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    val unavailableReason: String? = null,
)

/**
 * Approved layout: first (chat) entry spans the row, followed by two columns.
 * Falls back to one column on narrow screens/large font scales; parent owns scrolling.
 */
@Composable
fun OrbisNavigationGrid(
    items: List<OrbisNavigationItem>,
    modifier: Modifier = Modifier,
    prominentFirst: Boolean = true,
) {
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val columns = if (maxWidth >= 320.dp && fontScale <= 1.3f) 2 else 1
        val first = if (prominentFirst) items.firstOrNull() else null
        val remaining = if (first != null) items.drop(1) else items
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (first != null) OrbisNavigationCard(first, Modifier.fillMaxWidth())
            remaining.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { item ->
                        OrbisNavigationCard(item, Modifier.weight(1f).fillMaxHeight())
                    }
                    if (row.size < columns) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
fun OrbisNavigationCard(item: OrbisNavigationItem, modifier: Modifier = Modifier) {
    val colors = OrbisTheme.colors
    val cardSurface = LocalInterfaceTheme.current?.body?.interfaceTheme?.surfaceFor("card")
    val radius = cardSurface?.radius ?: 20
    val shape = RoundedCornerShape(radius.dp)
    val usesImageFrame = cardSurface?.imageFrame != null
    val cardBorder = if (usesImageFrame) null else BorderStroke(1.dp, colors.border.copy(alpha = .65f))
    val baseModifier = modifier
        .heightIn(min = 92.dp)
        .let { if (usesImageFrame) it else it.clip(shape) }
        .semantics(mergeDescendants = true) {
            if (!item.enabled) stateDescription = item.unavailableReason ?: "暂不可用"
        }
    OrbisInterfaceSurface(
        role = "card",
        modifier = baseModifier,
        shape = shape,
        radius = radius,
        color = if (item.enabled) colors.raisedPanel else colors.panel,
        contentColor = if (item.enabled) colors.ink else colors.mutedInk,
        border = cardBorder,
        onClick = item.onClick,
        enabled = item.enabled,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(shape = RoundedCornerShape(12.dp),
                color = if (item.enabled) colors.accent else colors.tintedPanel,
                contentColor = if (item.enabled) colors.onAccent else colors.mutedInk,
                modifier = Modifier.size(36.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(item.icon, contentDescription = null, modifier = Modifier.size(20.dp))
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(item.title, style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold)
                if (item.subtitle.isNotBlank()) Text(item.subtitle,
                    style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                if (!item.enabled && !item.unavailableReason.isNullOrBlank()
                    && item.unavailableReason != item.subtitle) {
                    Text(item.unavailableReason, style = MaterialTheme.typography.labelSmall,
                        color = colors.mutedInk)
                }
            }
        }
    }
}

/** Insets stay outside the rounded dock; every action has at least a 48 dp touch target. */
@Composable
fun OrbisBottomDock(
    currentLabel: String,
    onHome: () -> Unit,
    onOpenNavigation: () -> Unit,
    modifier: Modifier = Modifier,
    windowInsets: WindowInsets = WindowInsets.navigationBars,
    homeDescription: String = "返回 Orbis 主页",
    navigationDescription: String = "打开北斗导航",
) {
    val colors = OrbisTheme.colors
    val deepSeekStyle = LocalOrbisDeepSeekStyle.current
    val themedDock = LocalChatTheme.current != null || LocalInterfaceTheme.current != null ||
        deepSeekStyle || LocalOrbisSeason.current != OrbisSeason.NONE || LocalOrbisCustomTheme.current != null
    val starTheme = LocalChatTheme.current ?: LocalInterfaceTheme.current
    val starSurface = if (LocalChatTheme.current != null) starTheme?.body?.chrome?.surfaceFor("star")
        else starTheme?.body?.interfaceTheme?.let { it.star ?: starTheme.body.chrome.surfaceFor("star") ?: it.surface }
    val starColor = if (themedDock) colors.star else Color(0xFFFFE3A7)
    val smallWindow = rememberOrbisSmallWindowMetrics()
    Box(modifier.fillMaxWidth().windowInsetsPadding(windowInsets)
        .padding(
            start = smallWindow.dockOuterHorizontalPaddingDp.dp,
            end = smallWindow.dockOuterHorizontalPaddingDp.dp,
            bottom = smallWindow.dockOuterBottomPaddingDp.dp,
        )) {
        // Reserve the protruding star inside layout bounds, so the whole star remains tappable.
        Box(Modifier.fillMaxWidth().height(smallWindow.dockTotalHeightDp.dp)) {
            val barRadius = smallWindow.dockBarRadiusDp
            ThemeChromeSurface(
                role = "dock",
                radius = barRadius.toInt(),
                modifier = Modifier.fillMaxWidth().height(smallWindow.dockBarHeightDp.dp).align(Alignment.BottomCenter),
                shape = RoundedCornerShape(barRadius.dp),
                color = if (themedDock || LocalDarkMode.current) colors.dock else Color(0xE81F283D),
                contentColor = if (themedDock) colors.onDock else Color.White.copy(alpha = .76f),
                shadowElevation = if (deepSeekStyle) 0.dp else 10.dp,
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = smallWindow.dockRowHorizontalPaddingDp.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Text(
                            currentLabel,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = smallWindow.dockLabelFontSizeSp.sp,
                                lineHeight = smallWindow.dockLabelLineHeightSp.sp,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(vertical = smallWindow.dockLabelVerticalPaddingDp.dp),
                        )
                    }
                    Spacer(Modifier.width(smallWindow.dockCenterSpacerWidthDp.dp))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        IconButton(
                            onClick = onOpenNavigation,
                            modifier = Modifier.size(
                                smallWindow.dockNavButtonWidthDp.dp,
                                smallWindow.dockNavButtonHeightDp.dp,
                            ).semantics { contentDescription = navigationDescription },
                        ) {
                            OrbisConstellation(
                                Modifier.size(
                                    smallWindow.dockConstellationWidthDp.dp,
                                    smallWindow.dockConstellationHeightDp.dp,
                                ),
                                color = if (themedDock) colors.star else Color(0xFFFFE0A0),
                            )
                        }
                    }
                }
            }
            val starSize = smallWindow.dockStarSizeDp
            val starIconSize = smallWindow.dockStarIconSizeDp
            Surface(
                onClick = onHome,
                shape = CircleShape,
                color = Color.Transparent,
                contentColor = starColor,
                border = if (starSurface == null) BorderStroke(smallWindow.dockStarBorderDp.dp, colors.page)
                    else BorderStroke(1.dp, colors.star.copy(alpha = .35f)),
                shadowElevation = if (deepSeekStyle) 0.dp else 10.dp,
                modifier = Modifier.align(Alignment.TopCenter).size(starSize.dp)
                    .semantics { contentDescription = homeDescription },
            ) {
                if (starSurface != null) ThemeChromeSurface(
                    role = "star",
                    modifier = Modifier.fillMaxSize(),
                    shape = CircleShape,
                    radius = (starSize / 2f).toInt(),
                    color = colors.homeButton,
                    contentColor = starColor,
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        OrbisStar(Modifier.size(starIconSize.dp), color = starColor, faceted = starSurface.imageFrame != null)
                    }
                } else Box(
                    Modifier.fillMaxSize().background(Brush.linearGradient(
                        if (themedDock) listOf(colors.homeButton, colors.homeButton)
                        else listOf(Color(0xFF6982BA), Color(0xFF344B7C)))),
                    contentAlignment = Alignment.Center,
                ) {
                    OrbisStar(Modifier.size(starIconSize.dp), color = starColor)
                }
            }
        }
    }
}

/** Decorative when description is null; the enclosing button owns the accessible label. */
@Composable
fun OrbisConstellation(
    modifier: Modifier = Modifier,
    color: Color = OrbisTheme.colors.star,
    description: String? = null,
) {
    val deepSeekStyle = LocalOrbisDeepSeekStyle.current
    val semantics = if (description == null) Modifier else Modifier.semantics {
        contentDescription = description
    }
    Canvas(modifier.then(semantics)) {
        // Exact geometry of index.html's 72 x 44 constellation SVG, preserving its aspect ratio.
        val scale = minOf(size.width / 72f, size.height / 44f)
        val origin = Offset((size.width - 72f * scale) / 2, (size.height - 44f * scale) / 2)
        val points = listOf(8f to 13f, 25f to 11f, 31f to 27f, 14f to 31f,
            41f to 18f, 54f to 13f, 66f to 21f)
            .map { Offset(origin.x + it.first * scale, origin.y + it.second * scale) }
        val radii = listOf(2.7f, 3.1f, 2.5f, 2.8f, 2.6f, 3f, 2.7f)
        listOf(0 to 1, 1 to 2, 2 to 3, 3 to 0, 1 to 4, 4 to 5, 5 to 6).forEach { (a, b) ->
            drawLine(color.copy(alpha = .55f), points[a], points[b],
                strokeWidth = 1.8f * scale, cap = StrokeCap.Round)
        }
        points.forEachIndexed { index, point ->
            val radius = radii[index] * scale
            if (!deepSeekStyle) drawCircle(color.copy(alpha = .12f), radius * 2.1f, point)
            drawCircle(color, radius, point)
            drawCircle(if (deepSeekStyle) color else Color.White.copy(alpha = .72f), radius, point,
                style = Stroke(width = scale))
        }
    }
}

@Composable
fun OrbisStar(
    modifier: Modifier = Modifier,
    color: Color = OrbisTheme.colors.star,
    description: String? = null,
    faceted: Boolean = false,
) {
    val deepSeekStyle = LocalOrbisDeepSeekStyle.current
    val semantics = if (description == null) Modifier else Modifier.semantics {
        contentDescription = description
    }
    Canvas(modifier.then(semantics)) {
        val star = Path()
        val outer = size.minDimension * .45f
        repeat(10) { i ->
            val angle = -Math.PI / 2 + i * Math.PI / 5
            val radius = if (i % 2 == 0) outer else outer * .44f
            val x = center.x + cos(angle).toFloat() * radius
            val y = center.y + sin(angle).toFloat() * radius
            if (i == 0) star.moveTo(x, y) else star.lineTo(x, y)
        }
        star.close()
        if (!deepSeekStyle) drawCircle(color.copy(alpha = .09f), outer, center)
        drawPath(star, color)
        if (faceted) {
            val vertices = (0 until 10).map { i ->
                val angle = -Math.PI / 2 + i * Math.PI / 5
                val radius = if (i % 2 == 0) outer else outer * .44f
                Offset(center.x + cos(angle).toFloat() * radius, center.y + sin(angle).toFloat() * radius)
            }
            vertices.forEachIndexed { i, point ->
                val next = vertices[(i + 1) % vertices.size]
                drawPath(Path().apply { moveTo(center.x, center.y); lineTo(point.x, point.y); lineTo(next.x, next.y); close() },
                    androidx.compose.ui.graphics.lerp(color, if (i % 2 == 0) Color.White else Color.Black,
                        if (i % 2 == 0) .30f else .24f))
            }
        }
    }
}
