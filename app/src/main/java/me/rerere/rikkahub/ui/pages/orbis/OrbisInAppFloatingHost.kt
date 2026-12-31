package me.rerere.rikkahub.ui.pages.orbis

import android.annotation.SuppressLint
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.orbis.encounter.EncounterConversationHost
import me.rerere.rikkahub.data.orbis.tabletop.TabletopConversationHost
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.ui.pages.chat.ChatPage
import org.koin.compose.koinInject
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private class FloatingChatViewModelStoreOwner : ViewModelStoreOwner {
    override val viewModelStore: ViewModelStore = ViewModelStore()
    fun clear() {
        viewModelStore.clear()
    }
}

/**
 * Isolated full-featured Chat + Beidou Navigation host mounted inside an in-app floating window.
 * Owns its own ViewModelStore and mini NavDisplay backStack so settings, models, assistants,
 * tools, MCP, lorebooks, etc. open right inside the floating window without leaving the game.
 */
@Composable
internal fun OrbisFloatingEmbeddedChat(
    conversationId: String,
    backSignal: Int = 0,
    onBackDepthChange: (Int) -> Unit = {},
    onMinimizeForHome: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val parsed = remember(conversationId) { runCatching { Uuid.parse(conversationId) }.getOrNull() }
    if (parsed == null) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("无法打开该聊天窗口", style = MaterialTheme.typography.bodySmall)
        }
        return
    }
    val storeOwner = remember(conversationId) { FloatingChatViewModelStoreOwner() }
    DisposableEffect(storeOwner) {
        onDispose { storeOwner.clear() }
    }
    Box(modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalViewModelStoreOwner provides storeOwner) {
            me.rerere.rikkahub.OrbisFloatingNavHost(
                conversationId = parsed.toString(),
                backSignal = backSignal,
                onBackDepthChange = onBackDepthChange,
                onMinimizeForHome = onMinimizeForHome,
            )
        }
    }
}

/**
 * Right-edge pull tab replacing the legacy quick-chat button at the exact same position.
 * Supports vertical drag along the right edge so it never blocks controls on Settings/Market pages.
 */
@SuppressLint("UnusedBoxWithConstraintsScope")
@Composable
internal fun BoxScope.OrbisFloatingEdgeHandle(
    contentDescriptionText: String,
    hasActiveIndicator: Boolean = false,
    yFraction: Float = 0.5f,
    onYFractionChange: ((Float) -> Unit)? = null,
    onClick: () -> Unit,
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .zIndex(18f),
    ) {
        val density = LocalDensity.current
        val handleHeightPx = with(density) { 48.dp.toPx() }
        val containerHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(handleHeightPx + 1f)
        val minY = (containerHeightPx * 0.10f).coerceAtLeast(8f)
        val maxY = (containerHeightPx - handleHeightPx - 16f).coerceAtLeast(minY)
        val clampedFraction = yFraction.coerceIn(0.10f, 0.90f)
        val currentFraction by rememberUpdatedState(clampedFraction)
        val currentOnFractionChange by rememberUpdatedState(onYFractionChange)
        val yPx = (minY + (maxY - minY) * ((clampedFraction - 0.10f) / 0.80f)).roundToInt()

        Surface(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset { IntOffset(0, yPx) }
                .then(
                    if (onYFractionChange != null) {
                        Modifier.pointerInput(containerHeightPx) {
                            detectVerticalDragGestures { change, dragAmount ->
                                change.consume()
                                val span = (maxY - minY).coerceAtLeast(1f)
                                val deltaFraction = (dragAmount / span) * 0.80f
                                val next = (currentFraction + deltaFraction).coerceIn(0.10f, 0.90f)
                                currentOnFractionChange?.invoke(next)
                            }
                        }
                    } else Modifier
                ),
            shape = RoundedCornerShape(topStart = 14.dp, bottomStart = 14.dp),
            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 3.dp,
        ) {
            Box(
                modifier = Modifier
                    .width(28.dp)
                    .height(48.dp)
                    .testTag("garden-quick-chat-handle")
                    .semantics { contentDescription = contentDescriptionText }
                    .clickable(role = Role.Button, onClick = onClick),
                contentAlignment = Alignment.Center,
            ) {
                Text("‹", fontSize = 26.sp, color = MaterialTheme.colorScheme.onSurface)
                if (hasActiveIndicator) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 6.dp, end = 5.dp)
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primary)
                    )
                }
            }
        }
    }
}

internal enum class OrbisHostedContainerMode {
    FULLSCREEN,
    FLOATING,
    BACKGROUND,
}

/**
 * Keeps [content] at one single stable slot in the composition tree across
 * FULLSCREEN <-> FLOATING <-> BACKGROUND transitions so AndroidView/WebView
 * instances never detach, recreate, or reload mid-game.
 */
@SuppressLint("UnusedBoxWithConstraintsScope")
@Composable
internal fun OrbisTransformableWindowContainer(
    mode: OrbisHostedContainerMode,
    title: String,
    geometry: OrbisFloatingWindowGeometry?,
    onGeometryChange: (OrbisFloatingWindowGeometry) -> Unit,
    onMinimize: () -> Unit,
    onClose: () -> Unit,
    onNavigateBack: (() -> Unit)? = null,
    onSwitch: (() -> Unit)? = null,
    onExpandFullscreen: (() -> Unit)? = null,
    keepWebViewTimersAlive: Boolean = false,
    content: @Composable (floatingMode: Boolean, visible: Boolean) -> Unit,
) {
    val density = LocalDensity.current
    val isFloating = mode == OrbisHostedContainerMode.FLOATING
    // Only subscribe to IME / safeDrawing WindowInsets when actually in FLOATING mode;
    // reading WindowInsets.ime while BACKGROUND or FULLSCREEN recomposes the hidden WebView
    // container on every frame of the keyboard show/hide animation.
    val safeTopDp: Float
    val safeBottomDp: Float
    val imeBottomDp: Float
    if (isFloating) {
        val safePadding = WindowInsets.safeDrawing.asPaddingValues()
        val imePadding = WindowInsets.ime.asPaddingValues()
        safeTopDp = safePadding.calculateTopPadding().value
        safeBottomDp = safePadding.calculateBottomPadding().value
        imeBottomDp = imePadding.calculateBottomPadding().value
    } else {
        safeTopDp = 0f
        safeBottomDp = 0f
        imeBottomDp = 0f
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(
                when (mode) {
                    OrbisHostedContainerMode.FLOATING -> 22f
                    OrbisHostedContainerMode.FULLSCREEN -> 10f
                    OrbisHostedContainerMode.BACKGROUND -> -5f
                }
            )
    ) {
        val screenW = maxWidth.value
        val screenH = maxHeight.value
        val activeGeom = clampFloatingWindowGeometry(
            geometry = geometry ?: defaultFloatingWindowGeometry(screenW, screenH, safeTopDp, safeBottomDp),
            screenWidthDp = screenW,
            screenHeightDp = screenH,
            safeTopDp = safeTopDp,
            safeBottomDp = safeBottomDp,
            imeBottomDp = imeBottomDp,
        )
        val latestGeom by rememberUpdatedState(activeGeom)
        val latestOnGeom by rememberUpdatedState(onGeometryChange)

        val keepAliveInBackgroundViewport = mode == OrbisHostedContainerMode.BACKGROUND && keepWebViewTimersAlive
        val containerModifier = when {
            mode == OrbisHostedContainerMode.FULLSCREEN -> Modifier.fillMaxSize()
            mode == OrbisHostedContainerMode.FLOATING -> Modifier
                .offset {
                    IntOffset(
                        with(density) { activeGeom.xDp.dp.roundToPx() },
                        with(density) { activeGeom.yDp.dp.roundToPx() },
                    )
                }
                .size(activeGeom.widthDp.dp, activeGeom.heightDp.dp)
            keepAliveInBackgroundViewport -> Modifier
                // Keep a 1dp on-screen clipped viewport at non-zero alpha (0.01f) while laying out
                // the inner WebView at a compact 64x64dp surface so Android never skips onDraw() and
                // Chromium keeps JS setTimeout / WebSocket alive WITHOUT rasterizing a full 1080x1920
                // canvas at 60fps in Chrome_InProcGpu while hidden behind the chat page.
                // Touch/focus interception is disabled inside the hosted WebView when visible == false.
                .size(1.dp, 1.dp)
                .clipToBounds()
                .alpha(0.01f)
                .wrapContentSize(align = Alignment.TopStart, unbounded = true)
                .requiredSize(64.dp, 64.dp)
            else -> Modifier
                .offset(x = (-10000).dp, y = (-10000).dp)
                .size(360.dp, 640.dp)
                .alpha(0f)
        }

        val shape = if (mode == OrbisHostedContainerMode.FLOATING) RoundedCornerShape(20.dp) else RoundedCornerShape(0.dp)
        val border = if (mode == OrbisHostedContainerMode.FLOATING) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.78f))
        } else null
        val elevation = if (mode == OrbisHostedContainerMode.FLOATING) 14.dp else 0.dp

        Surface(
            modifier = containerModifier.then(
                if (mode == OrbisHostedContainerMode.FLOATING) Modifier.testTag("orbis-floating-window-card")
                else Modifier
            ),
            shape = shape,
            shadowElevation = elevation,
            border = border,
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(Modifier.fillMaxSize()) {
                if (mode == OrbisHostedContainerMode.FLOATING) {
                    OrbisFloatingTitleBar(
                        title = title,
                        onDrag = { dxPx, dyPx ->
                            val dxDp = with(density) { dxPx.toDp().value }
                            val dyDp = with(density) { dyPx.toDp().value }
                            latestOnGeom(
                                clampFloatingWindowGeometry(
                                    geometry = latestGeom.copy(
                                        xDp = latestGeom.xDp + dxDp,
                                        yDp = latestGeom.yDp + dyDp,
                                    ),
                                    screenWidthDp = screenW,
                                    screenHeightDp = screenH,
                                    safeTopDp = safeTopDp,
                                    safeBottomDp = safeBottomDp,
                                    imeBottomDp = imeBottomDp,
                                )
                            )
                        },
                        onNavigateBack = onNavigateBack,
                        onSwitch = onSwitch,
                        onMinimize = onMinimize,
                        onExpandFullscreen = onExpandFullscreen,
                        onClose = onClose,
                    )
                    HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                }

                val floatingInsetsModifier = if (mode != OrbisHostedContainerMode.FULLSCREEN) {
                    Modifier.consumeWindowInsets(WindowInsets.safeDrawing.union(WindowInsets.ime))
                } else {
                    Modifier
                }
                Box(Modifier.weight(1f).fillMaxWidth().then(floatingInsetsModifier)) {
                    val floatingContentMetrics = if (mode == OrbisHostedContainerMode.FLOATING) {
                        computeOrbisSmallWindowMetrics(
                            viewportWidthDp = activeGeom.widthDp,
                            viewportHeightDp = (activeGeom.heightDp - 60f).coerceAtLeast(160f),
                            embeddedInFloatingWindow = true,
                        )
                    } else null
                    CompositionLocalProvider(
                        LocalOrbisSmallWindowMetrics provides floatingContentMetrics,
                    ) {
                        content(
                            mode == OrbisHostedContainerMode.FLOATING,
                            mode != OrbisHostedContainerMode.BACKGROUND,
                        )
                    }
                }

                if (mode == OrbisHostedContainerMode.FLOATING) {
                    OrbisFloatingBottomResizeBar(
                        onResizeLeft = { dxPx, dyPx ->
                            val dxDp = with(density) { dxPx.toDp().value }
                            val dyDp = with(density) { dyPx.toDp().value }
                            latestOnGeom(
                                resizeFloatingWindowGeometry(
                                    geometry = latestGeom,
                                    deltaWidthDp = dxDp,
                                    deltaHeightDp = dyDp,
                                    fromLeftEdge = true,
                                    screenWidthDp = screenW,
                                    screenHeightDp = screenH,
                                    safeTopDp = safeTopDp,
                                    safeBottomDp = safeBottomDp,
                                    imeBottomDp = imeBottomDp,
                                )
                            )
                        },
                        onDragMove = { dxPx, dyPx ->
                            val dxDp = with(density) { dxPx.toDp().value }
                            val dyDp = with(density) { dyPx.toDp().value }
                            latestOnGeom(
                                clampFloatingWindowGeometry(
                                    geometry = latestGeom.copy(
                                        xDp = latestGeom.xDp + dxDp,
                                        yDp = latestGeom.yDp + dyDp,
                                    ),
                                    screenWidthDp = screenW,
                                    screenHeightDp = screenH,
                                    safeTopDp = safeTopDp,
                                    safeBottomDp = safeBottomDp,
                                    imeBottomDp = imeBottomDp,
                                )
                            )
                        },
                        onResizeRight = { dxPx, dyPx ->
                            val dxDp = with(density) { dxPx.toDp().value }
                            val dyDp = with(density) { dyPx.toDp().value }
                            latestOnGeom(
                                resizeFloatingWindowGeometry(
                                    geometry = latestGeom,
                                    deltaWidthDp = dxDp,
                                    deltaHeightDp = dyDp,
                                    fromLeftEdge = false,
                                    screenWidthDp = screenW,
                                    screenHeightDp = screenH,
                                    safeTopDp = safeTopDp,
                                    safeBottomDp = safeBottomDp,
                                    imeBottomDp = imeBottomDp,
                                )
                            )
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun OrbisFloatingTitleBar(
    title: String,
    onDrag: (Float, Float) -> Unit,
    onNavigateBack: (() -> Unit)?,
    onSwitch: (() -> Unit)?,
    onMinimize: () -> Unit,
    onExpandFullscreen: (() -> Unit)?,
    onClose: () -> Unit,
) {
    val currentDrag by rememberUpdatedState(onDrag)
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp)
                .pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        currentDrag(dragAmount.x, dragAmount.y)
                    }
                }
                .padding(start = 8.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (onNavigateBack != null) {
                FloatingBarAction("‹ 返回", onNavigateBack, accent = MaterialTheme.colorScheme.primary)
            } else {
                Box(
                    Modifier
                        .width(22.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f))
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 4.dp),
            )
            if (onSwitch != null) {
                FloatingBarAction("换窗", onSwitch)
            }
            FloatingBarAction("贴边", onMinimize)
            if (onExpandFullscreen != null) {
                FloatingBarAction("全屏", onExpandFullscreen)
            }
            FloatingBarAction("×", onClose, accent = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun FloatingBarAction(
    label: String,
    onClick: () -> Unit,
    accent: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = accent,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun OrbisFloatingBottomResizeBar(
    onResizeLeft: (Float, Float) -> Unit,
    onDragMove: (Float, Float) -> Unit,
    onResizeRight: (Float, Float) -> Unit,
) {
    val latestLeft by rememberUpdatedState(onResizeLeft)
    val latestMove by rememberUpdatedState(onDragMove)
    val latestRight by rememberUpdatedState(onResizeRight)
    val tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
        modifier = Modifier.fillMaxWidth().height(18.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Bottom-left resize corner
            Box(
                modifier = Modifier
                    .width(42.dp)
                    .fillMaxHeight()
                    .pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            latestLeft(dragAmount.x, dragAmount.y)
                        }
                    },
                contentAlignment = Alignment.CenterStart,
            ) {
                Canvas(Modifier.padding(start = 10.dp).size(10.dp)) {
                    drawLine(tint, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(tint, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                }
            }
            // Center drag pill
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            latestMove(dragAmount.x, dragAmount.y)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .width(42.dp)
                        .height(3.5.dp)
                        .clip(CircleShape)
                        .background(tint)
                )
            }
            // Bottom-right resize corner
            Box(
                modifier = Modifier
                    .width(42.dp)
                    .fillMaxHeight()
                    .pointerInput(Unit) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            latestRight(dragAmount.x, dragAmount.y)
                        }
                    },
                contentAlignment = Alignment.CenterEnd,
            ) {
                Canvas(Modifier.padding(end = 10.dp).size(10.dp)) {
                    drawLine(tint, Offset(size.width, 0f), Offset(size.width, size.height), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                    drawLine(tint, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
                }
            }
        }
    }
}

/**
 * Xiaomi-style minimized mini-window card docked to left/right edge.
 * Drag vertically or across screen; snaps to left/right edge on release; tap to restore.
 */
@SuppressLint("UnusedBoxWithConstraintsScope")
@Composable
internal fun OrbisMinimizedFloatingPill(
    badge: String,
    title: String,
    onRight: Boolean,
    yDp: Float,
    onPositionChange: (onRight: Boolean, yDp: Float) -> Unit,
    onRestore: () -> Unit,
    onClose: () -> Unit,
) {
    val density = LocalDensity.current
    val safePadding = WindowInsets.safeDrawing.asPaddingValues()
    val safeTopDp = safePadding.calculateTopPadding().value
    val safeBottomDp = safePadding.calculateBottomPadding().value
    val latestOnPos by rememberUpdatedState(onPositionChange)

    BoxWithConstraints(Modifier.fillMaxSize().zIndex(24f)) {
        val screenW = maxWidth.value
        val screenH = maxHeight.value
        val pillW = 112f
        val clampedY = clampMinimizedPillY(yDp, screenH, safeTopDp, safeBottomDp)
        var draggingX by remember { mutableStateOf<Float?>(null) }
        var draggingY by remember { mutableStateOf<Float?>(null) }
        val drawX = draggingX ?: if (onRight) (screenW - pillW - 6f).coerceAtLeast(6f) else 6f
        val drawY = draggingY ?: clampedY

        Surface(
            modifier = Modifier
                .offset {
                    IntOffset(
                        with(density) { drawX.dp.roundToPx() },
                        with(density) { drawY.dp.roundToPx() },
                    )
                }
                .width(pillW.dp)
                .pointerInput(screenW, screenH, safeTopDp, safeBottomDp, onRight, clampedY) {
                    detectDragGestures(
                        onDragStart = {
                            draggingX = if (onRight) (screenW - pillW - 6f).coerceAtLeast(6f) else 6f
                            draggingY = clampedY
                        },
                        onDragEnd = {
                            val finalX = draggingX ?: drawX
                            val finalY = clampMinimizedPillY(draggingY ?: clampedY, screenH, safeTopDp, safeBottomDp)
                            val snapRight = (finalX + pillW / 2f) >= (screenW / 2f)
                            draggingX = null
                            draggingY = null
                            latestOnPos(snapRight, finalY)
                        },
                        onDragCancel = {
                            draggingX = null
                            draggingY = null
                        },
                    ) { change, dragAmount ->
                        change.consume()
                        val dxDp = with(density) { dragAmount.x.toDp().value }
                        val dyDp = with(density) { dragAmount.y.toDp().value }
                        draggingX = ((draggingX ?: drawX) + dxDp).coerceIn(4f, (screenW - pillW - 4f).coerceAtLeast(4f))
                        draggingY = clampMinimizedPillY((draggingY ?: clampedY) + dyDp, screenH, safeTopDp, safeBottomDp)
                    }
                }
                .clickable(role = Role.Button, onClick = onRestore)
                .testTag("orbis-floating-minimized-pill"),
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.96f),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
            shadowElevation = 10.dp,
        ) {
            Row(
                modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = badge,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    Text(
                        text = title.ifBlank { "恢复小窗" },
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onClose),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("×", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun OrbisFloatingChatPickerOverlay(
    assistantId: String,
    assistantName: String,
    selectedConversationId: String?,
    currentFullscreenGameTitle: String?,
    onFloatCurrentGameToChat: (() -> Unit)?,
    onSelectConversation: (Conversation) -> Unit,
    onDismiss: () -> Unit,
) {
    val repository = koinInject<ConversationRepository>()
    val ownerUuid = remember(assistantId) { runCatching { Uuid.parse(assistantId) }.getOrNull() }
    var query by rememberSaveable(assistantId) { mutableStateOf("") }
    var offset by remember(assistantId, query) { mutableIntStateOf(0) }
    var items by remember(assistantId, query) { mutableStateOf(emptyList<Conversation>()) }
    var nextOffset by remember(assistantId, query) { mutableStateOf<Int?>(null) }
    var loading by remember(assistantId, query) { mutableStateOf(true) }
    var error by remember(assistantId, query) { mutableStateOf<String?>(null) }

    LaunchedEffect(ownerUuid, query, offset) {
        if (ownerUuid == null) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        try {
            val page = if (query.isBlank()) repository.getConversationsOfAssistantPage(ownerUuid, offset, 30)
            else repository.searchConversationsOfAssistantPage(ownerUuid, query.trim(), offset, 30)
            val filtered = page.items.filter { it.assistantId == ownerUuid }
            items = if (offset == 0) filtered else (items + filtered).distinctBy { it.id }
            nextOffset = page.nextOffset
            error = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = "未能读取聊天列表"
        } finally {
            loading = false
        }
    }

    BackHandler(onBack = onDismiss)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(26f)
            .background(Color.Black.copy(alpha = 0.28f))
            .clickable(onClick = onDismiss)
            .testTag("orbis-floating-picker-scrim"),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            onClick = {},
            modifier = Modifier
                .fillMaxWidth(0.88f)
                .widthIn(max = 420.dp)
                .heightIn(max = 540.dp)
                .safeDrawingPadding()
                .testTag("orbis-floating-chat-picker"),
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 12.dp,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Orbis 分屏小窗", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "选择「${assistantName.ifBlank { "当前 AI" }}」的完整聊天窗口",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = onDismiss) { Text("取消") }
                }
                if (currentFullscreenGameTitle != null && onFloatCurrentGameToChat != null) {
                    Surface(
                        onClick = onFloatCurrentGameToChat,
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth().testTag("orbis-float-current-game-btn"),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "把《$currentFullscreenGameTitle》转为悬浮小窗",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    "回到主聊天界面，同时在悬浮小窗里继续操作游戏",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                                )
                            }
                            Text("切换 ›", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it; offset = 0 },
                    singleLine = true,
                    placeholder = { Text("搜索聊天窗口标题…") },
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (loading && items.isEmpty()) {
                    Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(28.dp))
                    }
                } else if (items.isEmpty()) {
                    Text(
                        if (query.isBlank()) "当前助手还没有聊天窗口，先在主聊天发一条消息吧。" else "没有找到匹配的聊天窗口。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 20.dp),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f, fill = false).heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(items, key = { it.id.toString() }) { conversation ->
                            val isSelected = conversation.id.toString() == selectedConversationId
                            Surface(
                                onClick = { onSelectConversation(conversation) },
                                shape = RoundedCornerShape(14.dp),
                                color = if (isSelected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                                else MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                                    else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = conversation.title.ifBlank { "未命名聊天" },
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = if (isSelected) "当前小窗 · 完整聊天功能" else "以完整悬浮小窗打开",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Text("小窗 ›", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                        nextOffset?.let { next ->
                            item {
                                TextButton(
                                    enabled = !loading,
                                    onClick = { offset = next },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("加载更多聊天") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun OrbisFloatingGamePickerOverlay(
    games: List<OrbisActiveGameSession>,
    onFloatGame: (OrbisActiveGameSession) -> Unit,
    onFullscreenGame: (OrbisActiveGameSession) -> Unit,
    onCloseGame: (OrbisActiveGameSession) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(26f)
            .background(Color.Black.copy(alpha = 0.28f))
            .clickable(onClick = onDismiss)
            .testTag("orbis-floating-game-picker-scrim"),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            onClick = {},
            modifier = Modifier
                .fillMaxWidth(0.88f)
                .widthIn(max = 420.dp)
                .safeDrawingPadding()
                .testTag("orbis-floating-game-picker"),
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shadowElevation = 12.dp,
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("正在进行的游戏", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text(
                            "点选任意游戏即可在聊天页拉起可操作悬浮小窗",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = onDismiss) { Text("取消") }
                }
                if (games.isEmpty()) {
                    Text(
                        "当前没有正在进行的游戏。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp),
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier.heightIn(max = 340.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(games, key = { it.sessionId }) { session ->
                            Surface(
                                onClick = { onFloatGame(session) },
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = session.title,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text = session.subtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    FilledTonalButton(
                                        onClick = { onFloatGame(session) },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                        modifier = Modifier.height(32.dp),
                                    ) { Text("小窗", fontSize = 12.sp) }
                                    TextButton(
                                        onClick = { onFullscreenGame(session) },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(32.dp),
                                    ) { Text("全屏", fontSize = 12.sp) }
                                    if (session !is OrbisActiveGameSession.Tabletop || session.roomId == null) {
                                        TextButton(
                                            onClick = { onCloseGame(session) },
                                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                            modifier = Modifier.height(32.dp),
                                        ) { Text("结束", fontSize = 11.sp, color = MaterialTheme.colorScheme.error) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Self-contained floating chat host used when inside a separate Dialog Window (e.g., CommunityPage)
 * where RouteActivity's overlay would sit underneath the Dialog window.
 */
@Composable
internal fun OrbisStandaloneFloatingChatHost(
    visible: Boolean,
    ownerAssistantId: String? = null,
    openRequest: Int = 0,
    initialConversationId: String? = null,
    onConversationSelected: ((Conversation) -> Unit)? = null,
    onOpenChanged: ((Boolean) -> Unit)? = null,
) {
    val settingsStore = koinInject<SettingsStore>()
    val storedSettings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val workspace = LocalOrbisWorkspace.current
    val owner = if (ownerAssistantId == null) storedSettings.assistantId
    else runCatching { Uuid.parse(ownerAssistantId) }.getOrNull() ?: return
    val assistant = storedSettings.getAssistantById(owner) ?: return
    val repository = koinInject<ConversationRepository>()

    var pickerOpen by rememberSaveable { mutableStateOf(false) }
    var activeChatId by rememberSaveable { mutableStateOf<String?>(null) }
    var activeChatOwner by rememberSaveable { mutableStateOf<String?>(null) }
    var activeChatTitle by rememberSaveable { mutableStateOf("") }
    var presentation by rememberSaveable { mutableStateOf(OrbisFloatingPresentation.EXPANDED) }
    var localGeometry by remember { mutableStateOf<OrbisFloatingWindowGeometry?>(null) }
    var localEdgeHandleYFraction by remember { mutableFloatStateOf(0.5f) }
    var minimizedOnRight by remember { mutableStateOf(true) }
    var minimizedYDp by remember { mutableFloatStateOf(160f) }
    val geometry = workspace?.floatingGeometry ?: localGeometry
    val edgeYFraction = workspace?.edgeHandleYFraction ?: localEdgeHandleYFraction

    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val reportOpen by rememberUpdatedState(onOpenChanged)

    val isExpanded = visible && activeChatId != null && presentation == OrbisFloatingPresentation.EXPANDED
    LaunchedEffect(isExpanded, pickerOpen, visible) {
        reportOpen?.invoke(visible && (isExpanded || pickerOpen))
    }
    DisposableEffect(Unit) { onDispose { reportOpen?.invoke(false) } }

    LaunchedEffect(initialConversationId, assistant.id) {
        if (activeChatId == null && initialConversationId != null) {
            runCatching { Uuid.parse(initialConversationId) }.getOrNull()?.let { uuid ->
                repository.getConversationById(uuid)?.takeIf { it.assistantId == assistant.id }?.let { conv ->
                    activeChatId = conv.id.toString()
                    activeChatOwner = conv.assistantId.toString()
                    activeChatTitle = conv.title.ifBlank { "未命名聊天" }
                }
            }
        }
    }
    LaunchedEffect(openRequest) {
        if (openRequest > 0 && visible) {
            if (activeChatId != null && activeChatOwner == assistant.id.toString()) {
                presentation = OrbisFloatingPresentation.EXPANDED
                pickerOpen = false
            } else {
                pickerOpen = true
            }
        }
    }
    LaunchedEffect(visible) {
        if (!visible) {
            focus.clearFocus()
            keyboard?.hide()
            pickerOpen = false
            if (activeChatId != null) presentation = OrbisFloatingPresentation.MINIMIZED
        }
    }

    if (!visible) return

    Box(Modifier.fillMaxSize().zIndex(15f)) {
        if (activeChatId == null && !pickerOpen) {
            OrbisFloatingEdgeHandle(
                contentDescriptionText = "开启 Orbis 聊天悬浮窗",
                yFraction = edgeYFraction,
                onYFractionChange = { next ->
                    if (workspace != null) workspace.edgeHandleYFraction = next else localEdgeHandleYFraction = next
                },
                onClick = { pickerOpen = true },
            )
        }
        activeChatId?.let { chatId ->
            val mode = if (presentation == OrbisFloatingPresentation.EXPANDED) {
                OrbisHostedContainerMode.FLOATING
            } else {
                OrbisHostedContainerMode.BACKGROUND
            }
            key(chatId) {
                var navDepth by remember(chatId) { mutableIntStateOf(1) }
                var backSignal by remember(chatId) { mutableIntStateOf(0) }
                OrbisTransformableWindowContainer(
                    mode = mode,
                    title = activeChatTitle.ifBlank { assistant.name.ifBlank { "小窗聊天" } },
                    geometry = geometry,
                    onGeometryChange = { next ->
                        localGeometry = next
                        workspace?.floatingGeometry = next
                    },
                    onNavigateBack = if (navDepth > 1) ({ backSignal++ }) else null,
                    onSwitch = { pickerOpen = true },
                    onMinimize = {
                        focus.clearFocus()
                        keyboard?.hide()
                        presentation = OrbisFloatingPresentation.MINIMIZED
                    },
                    onClose = {
                        focus.clearFocus()
                        keyboard?.hide()
                        activeChatId = null
                        pickerOpen = false
                    },
                ) { _, _ ->
                    OrbisFloatingEmbeddedChat(
                        conversationId = chatId,
                        backSignal = backSignal,
                        onBackDepthChange = { navDepth = it },
                        onMinimizeForHome = { presentation = OrbisFloatingPresentation.MINIMIZED },
                    )
                }
            }
            if (presentation == OrbisFloatingPresentation.MINIMIZED) {
                OrbisMinimizedFloatingPill(
                    badge = "小窗聊天",
                    title = activeChatTitle.ifBlank { assistant.name },
                    onRight = minimizedOnRight,
                    yDp = minimizedYDp,
                    onPositionChange = { right, y ->
                        minimizedOnRight = right
                        minimizedYDp = y
                    },
                    onRestore = { presentation = OrbisFloatingPresentation.EXPANDED },
                    onClose = { activeChatId = null },
                )
            }
        }
        if (pickerOpen) {
            OrbisFloatingChatPickerOverlay(
                assistantId = assistant.id.toString(),
                assistantName = assistant.name,
                selectedConversationId = activeChatId,
                currentFullscreenGameTitle = null,
                onFloatCurrentGameToChat = null,
                onSelectConversation = { chosen ->
                    activeChatId = chosen.id.toString()
                    activeChatOwner = chosen.assistantId.toString()
                    activeChatTitle = chosen.title.ifBlank { "未命名聊天" }
                    presentation = OrbisFloatingPresentation.EXPANDED
                    pickerOpen = false
                    onConversationSelected?.invoke(chosen)
                },
                onDismiss = { pickerOpen = false },
            )
        }
    }
}

/**
 * Global right-edge floating chat overlay for any full-screen Dialog-hosted Orbis screen
 * (e.g., Market, Secret Base / Extras, Photo Wall, Gallery, Music, Boardgames, Health, Body).
 * Respects DisplaySetting.enableInAppGlobalFloatingChat and shares vertical handle position.
 */
@Composable
internal fun OrbisGlobalDialogFloatingChatOverlay(
    ownerAssistantId: String? = null,
    visible: Boolean = true,
) {
    if (!visible) return
    val settingsStore = koinInject<SettingsStore>()
    val storedSettings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    if (!storedSettings.displaySetting.enableInAppGlobalFloatingChat) return
    OrbisVisualTheme {
        OrbisStandaloneFloatingChatHost(
            visible = true,
            ownerAssistantId = ownerAssistantId,
        )
    }
}

/**
 * Activity-level unified In-App Workspace Host mounted inside RouteActivity's root Box.
 * Hosts all running games persistently (Fullscreen <-> Floating <-> Background without reloading)
 * and hosts full-featured floating ChatPage windows seamlessly across Settings, Market, Garden,
 * Games, and all non-chat routes.
 */
@Composable
internal fun OrbisInAppWorkspaceHost(
    workspace: OrbisInAppWorkspaceController,
    isMainChatVisible: Boolean,
    isOnMainChatRoute: Boolean = isMainChatVisible,
    isAppReady: Boolean = true,
    isImmersiveFullscreen: Boolean = false,
    onReturnToChat: () -> Unit,
    onOpenChatFullscreen: (conversationId: String) -> Unit,
) {
    val context = LocalContext.current
    val settingsStore = koinInject<SettingsStore>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val tabletopHost = remember(context) { TabletopConversationHost.get(context) }
    val encounterHost = remember(context) { EncounterConversationHost.get(context) }
    val hostScope = rememberCoroutineScope()
    val activeTabletopRooms by tabletopHost.activeSessions.collectAsStateWithLifecycle()

    // Allow EncounterConversationHost to silently mount Encounter in BACKGROUND mode whenever
    // the AI calls encounter_join directly (so humans playing on PC never need to tap open a phone page).
    DisposableEffect(workspace, encounterHost, hostScope) {
        val launcher: suspend (String, String) -> Boolean = { aid, cid ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                val sid = OrbisActiveGameSession.encounterSessionId(aid)
                workspace.mountGameInBackgroundIfAbsent(
                    OrbisActiveGameSession.Encounter(
                        sessionId = sid,
                        assistantId = aid,
                        originConversationId = cid,
                    )
                )
                true
            }
        }
        encounterHost.registerBackgroundLauncher(launcher)
        onDispose {
            encounterHost.unregisterBackgroundLauncher(launcher)
        }
    }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current

    // Merge mounted games + any active tabletop rooms still alive in TabletopConversationHost
    val availableRunningGames = remember(workspace.mountedGames.toList(), activeTabletopRooms) {
        val merged = linkedMapOf<String, OrbisActiveGameSession>()
        workspace.mountedGames.forEach { merged[it.sessionId] = it }
        activeTabletopRooms.forEach { active ->
            if (active.gameKind in ORBIS_FLOATABLE_TABLETOP_KINDS) {
                val sid = OrbisActiveGameSession.tabletopSessionId(active.assistantId, active.gameKind)
                val existing = merged[sid] as? OrbisActiveGameSession.Tabletop
                if (existing == null) {
                    merged[sid] = OrbisActiveGameSession.Tabletop(
                        sessionId = sid,
                        assistantId = active.assistantId,
                        originConversationId = active.conversationId,
                        gameKind = active.gameKind,
                        roomId = active.room,
                    )
                } else if (existing.roomId == null) {
                    merged[sid] = existing.copy(roomId = active.room)
                }
            }
        }
        merged.values.toList()
    }

    val fullscreenGame = workspace.fullscreenGame()
    val floatingTarget = workspace.floatingTarget
    val hasFloatingWindow = floatingTarget != null

    // Must sit above NavDisplay (0f) and OrbisHomeOverlay (1f), while staying below OrbisStartupCover (20f).
    Box(Modifier.fillMaxSize().zIndex(5f)) {
        // 1. Persistently mounted live games (never destroyed when toggling fullscreen <-> floating <-> minimized)
        workspace.mountedGames.forEach { session ->
            key(session.sessionId) {
                val mode = when {
                    workspace.fullscreenGameId == session.sessionId -> OrbisHostedContainerMode.FULLSCREEN
                    (floatingTarget as? OrbisFloatingTarget.Game)?.sessionId == session.sessionId &&
                        workspace.floatingPresentation == OrbisFloatingPresentation.EXPANDED -> OrbisHostedContainerMode.FLOATING
                    else -> OrbisHostedContainerMode.BACKGROUND
                }
                OrbisTransformableWindowContainer(
                    mode = mode,
                    title = session.title,
                    geometry = workspace.floatingGeometry,
                    onGeometryChange = { workspace.floatingGeometry = it },
                    onSwitch = if (availableRunningGames.size > 1) ({ workspace.openGamePicker() }) else null,
                    keepWebViewTimersAlive = session is OrbisActiveGameSession.Encounter,
                    onMinimize = {
                        focus.clearFocus()
                        keyboard?.hide()
                        workspace.minimizeFloatingWindow()
                    },
                    onExpandFullscreen = {
                        focus.clearFocus()
                        keyboard?.hide()
                        workspace.expandFloatingGameToFullscreen(session.sessionId)
                    },
                    onClose = {
                        focus.clearFocus()
                        keyboard?.hide()
                        // Hides floating window while keeping the running game selectable via the right-edge arrow.
                        workspace.closeFloatingWindow()
                    },
                ) { floatingMode, visible ->
                    HostedOrbisGameBody(
                        session = session,
                        workspace = workspace,
                        floatingMode = floatingMode,
                        visible = visible,
                        onReturnToChat = onReturnToChat,
                        onExitFullscreen = {
                            val isActiveRoom = session is OrbisActiveGameSession.Tabletop &&
                                activeTabletopRooms.any {
                                    it.assistantId == session.assistantId && it.gameKind == session.gameKind
                                }
                            if (isActiveRoom || session is OrbisActiveGameSession.Encounter) {
                                workspace.leaveFullscreenKeepingAlive(session.sessionId)
                            } else {
                                workspace.closeGameSession(session.sessionId)
                            }
                        },
                    )
                }
            }
        }

        // 2. Floating full-featured ChatPage window (when floating a chat over a game or Home)
        (floatingTarget as? OrbisFloatingTarget.Chat)?.let { chatTarget ->
            val mode = if (workspace.floatingPresentation == OrbisFloatingPresentation.EXPANDED) {
                OrbisHostedContainerMode.FLOATING
            } else {
                OrbisHostedContainerMode.BACKGROUND
            }
            key(chatTarget.conversationId) {
                var navDepth by remember(chatTarget.conversationId) { mutableIntStateOf(1) }
                var backSignal by remember(chatTarget.conversationId) { mutableIntStateOf(0) }
                OrbisTransformableWindowContainer(
                    mode = mode,
                    title = chatTarget.title,
                    geometry = workspace.floatingGeometry,
                    onGeometryChange = { workspace.floatingGeometry = it },
                    onNavigateBack = if (navDepth > 1) ({ backSignal++ }) else null,
                    onSwitch = { workspace.openChatPicker(chatTarget.assistantId) },
                    onMinimize = {
                        focus.clearFocus()
                        keyboard?.hide()
                        workspace.minimizeFloatingWindow()
                    },
                    onExpandFullscreen = {
                        focus.clearFocus()
                        keyboard?.hide()
                        val targetId = chatTarget.conversationId
                        workspace.hideFullscreenForMainChat()
                        onOpenChatFullscreen(targetId)
                    },
                    onClose = {
                        focus.clearFocus()
                        keyboard?.hide()
                        workspace.closeFloatingWindow()
                    },
                ) { _, _ ->
                    OrbisFloatingEmbeddedChat(
                        conversationId = chatTarget.conversationId,
                        backSignal = backSignal,
                        onBackDepthChange = { navDepth = it },
                        onMinimizeForHome = { workspace.minimizeFloatingWindow() },
                    )
                }
            }
        }

        // 3. Minimized docked edge pill for whichever floating window (Chat or Game) is minimized
        if (floatingTarget != null && workspace.floatingPresentation == OrbisFloatingPresentation.MINIMIZED) {
            val (badge, title) = when (floatingTarget) {
                is OrbisFloatingTarget.Chat -> "小窗聊天" to floatingTarget.title
                is OrbisFloatingTarget.Game -> "小窗游戏" to (
                    workspace.mountedGames.firstOrNull { it.sessionId == floatingTarget.sessionId }?.title ?: "游戏"
                )
            }
            OrbisMinimizedFloatingPill(
                badge = badge,
                title = title,
                onRight = workspace.minimizedOnRight,
                yDp = workspace.minimizedYDp,
                onPositionChange = { right, y ->
                    workspace.minimizedOnRight = right
                    workspace.minimizedYDp = y
                },
                onRestore = { workspace.restoreFloatingWindow() },
                onClose = { workspace.closeFloatingWindow() },
            )
        }

        // 4. Right-edge pull arrow inside any Fullscreen Hosted Game OR globally on ANY non-chat screen
        //    (Settings, Assistant Config, MCP, Lorebook, Garden, Memory Atlas, Backup, Schedule, etc.)
        val showGlobalChatHandle = !isOnMainChatRoute && !isImmersiveFullscreen && isAppReady &&
            settings.displaySetting.enableInAppGlobalFloatingChat
        if ((fullscreenGame != null || showGlobalChatHandle) && !hasFloatingWindow && workspace.pickerMode == null) {
            OrbisFloatingEdgeHandle(
                contentDescriptionText = if (fullscreenGame != null) {
                    "开启 Orbis 分屏小窗选择聊天或将游戏转为小窗"
                } else {
                    "开启 Orbis 聊天悬浮窗"
                },
                hasActiveIndicator = false,
                yFraction = workspace.edgeHandleYFraction,
                onYFractionChange = { workspace.edgeHandleYFraction = it },
                onClick = {
                    val ownerId = fullscreenGame?.assistantId ?: settings.assistantId.toString()
                    workspace.openChatPicker(ownerId)
                },
            )
        }

        // 5. Right-edge pull arrow inside Main ChatPage ONLY when at least one game is currently running
        if (isMainChatVisible && fullscreenGame == null && availableRunningGames.isNotEmpty() &&
            !hasFloatingWindow && workspace.pickerMode == null
        ) {
            OrbisFloatingEdgeHandle(
                contentDescriptionText = "拉起正在进行的游戏悬浮小窗",
                hasActiveIndicator = true,
                yFraction = workspace.edgeHandleYFraction,
                onYFractionChange = { workspace.edgeHandleYFraction = it },
                onClick = { workspace.openGamePicker() },
            )
        }

        // 6. Picker overlays
        when (workspace.pickerMode) {
            OrbisFloatingPickerMode.CHAT -> {
                val targetOwnerId = workspace.pickerAssistantId ?: settings.assistantId.toString()
                val targetAssistant = runCatching { Uuid.parse(targetOwnerId) }.getOrNull()
                    ?.let { settings.getAssistantById(it) }
                    ?: settings.assistants.firstOrNull { it.id == settings.assistantId }
                if (targetAssistant != null) {
                    OrbisFloatingChatPickerOverlay(
                        assistantId = targetAssistant.id.toString(),
                        assistantName = targetAssistant.name,
                        selectedConversationId = (floatingTarget as? OrbisFloatingTarget.Chat)?.conversationId
                            ?: workspace.lastFloatingChatId,
                        currentFullscreenGameTitle = fullscreenGame?.title,
                        onFloatCurrentGameToChat = fullscreenGame?.let { activeGame ->
                            {
                                focus.clearFocus()
                                keyboard?.hide()
                                onReturnToChat()
                                workspace.floatGame(activeGame)
                            }
                        },
                        onSelectConversation = { chosen ->
                            workspace.openFloatingChat(
                                conversationId = chosen.id.toString(),
                                assistantId = chosen.assistantId.toString(),
                                title = chosen.title.ifBlank { "未命名聊天" },
                            )
                        },
                        onDismiss = { workspace.dismissPicker() },
                    )
                }
            }
            OrbisFloatingPickerMode.GAME -> {
                OrbisFloatingGamePickerOverlay(
                    games = availableRunningGames,
                    onFloatGame = { chosen ->
                        focus.clearFocus()
                        keyboard?.hide()
                        workspace.floatGame(chosen)
                    },
                    onFullscreenGame = { chosen ->
                        focus.clearFocus()
                        keyboard?.hide()
                        workspace.openFullscreenGame(chosen)
                    },
                    onCloseGame = { chosen ->
                        if (chosen is OrbisActiveGameSession.Encounter) {
                            hostScope.launch {
                                encounterHost.leaveIfSeatedBestEffort(chosen.sessionId)
                                workspace.closeGameSession(chosen.sessionId)
                            }
                        } else {
                            workspace.closeGameSession(chosen.sessionId)
                        }
                    },
                    onDismiss = { workspace.dismissPicker() },
                )
            }
            null -> Unit
        }
    }
}

@Composable
private fun HostedOrbisGameBody(
    session: OrbisActiveGameSession,
    workspace: OrbisInAppWorkspaceController,
    floatingMode: Boolean,
    visible: Boolean,
    onReturnToChat: () -> Unit,
    onExitFullscreen: () -> Unit,
) {
    when (session) {
        is OrbisActiveGameSession.Tabletop -> {
            OrbisTabletopPage(
                assistantId = session.assistantId,
                originConversationId = session.originConversationId,
                gameKind = session.gameKind,
                roomId = session.roomId,
                autoJoinInvite = session.autoJoinInvite,
                inviteLaunchToken = session.launchToken,
                close = onExitFullscreen,
                useDialog = false,
                floatingMode = floatingMode,
                hostVisible = visible,
                workspaceSessionId = session.sessionId,
            )
        }
        is OrbisActiveGameSession.GameSheet -> {
            OrbisGameSheet(
                onDismiss = onExitFullscreen,
                useDialog = false,
                floatingMode = floatingMode,
                originConversationId = session.originConversationId,
                initialGameId = session.initialGameId,
                autoEnableCoPlay = session.autoEnableCoPlay,
                launchToken = session.launchToken,
            )
        }
        is OrbisActiveGameSession.LocalSoup -> {
            OrbisInterfaceTheme {
                Surface(Modifier.fillMaxSize(), color = OrbisTheme.colors.panel) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .then(if (!floatingMode) Modifier.safeDrawingPadding() else Modifier)
                    ) {
                        OrbisLocalSoupPanel(
                            onClose = onExitFullscreen,
                            floatingMode = floatingMode,
                        )
                    }
                }
            }
        }
        is OrbisActiveGameSession.Encounter -> {
            OrbisEncounterPage(
                assistantId = session.assistantId,
                originConversationId = session.originConversationId,
                entryUrl = session.entryUrl,
                close = onExitFullscreen,
                useDialog = false,
                floatingMode = floatingMode,
                hostVisible = visible,
                workspaceSessionId = session.sessionId,
                onRequestFloat = {
                    onReturnToChat()
                    workspace.floatGame(session)
                },
                onRequestClosePermanently = {
                    workspace.closeGameSession(session.sessionId)
                },
            )
        }
    }
}
