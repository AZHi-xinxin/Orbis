package me.rerere.rikkahub.ui.pages.orbis

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Favourite
import me.rerere.rikkahub.R

/**
 * Full-width illustrated hero entrance card for "相遇" (Encounter / 灯火草甸).
 * Keeps the 3-column community/tabletop row symmetrical above it while giving
 * Encounter a dedicated panoramic meadow card.
 */
@Composable
internal fun OrbisEncounterBannerCard(
    title: String = "相遇",
    subtitle: String = "双人原野 · 灯火草甸",
    badgeText: String = "等待开放",
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val radius = (LocalInterfaceTheme.current?.body?.interfaceTheme?.surfaceFor("card")?.radius ?: 20).dp
    val shape = RoundedCornerShape(radius)
    val warmGold = Color(0xFFF3D7A4)
    val ivory = Color(0xFFFFFBF2)
    val softCream = Color(0xECF4EBD8)

    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = shape,
        color = Color(0xFF1A241E),
        border = BorderStroke(1.dp, warmGold.copy(alpha = if (enabled) 0.58f else 0.28f)),
        shadowElevation = 2.dp,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 104.dp)
            .alpha(if (enabled) 1f else 0.6f)
            .semantics(mergeDescendants = true) {},
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 104.dp)
                .height(IntrinsicSize.Min)
        ) {
            Image(
                painter = painterResource(R.drawable.orbis_encounter_banner),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
            )
            // Left-to-right warm twilight forest scrim for crisp typography while
            // keeping the glowing lantern, fireflies, and cottage radiant on the right.
            Box(
                Modifier
                    .matchParentSize()
                    .background(
                        Brush.horizontalGradient(
                            0.0f to Color(0xCC16201B),
                            0.44f to Color(0x8818231D),
                            0.72f to Color(0x2818231D),
                            1.0f to Color(0x1418231D),
                        )
                    )
            )
            // Subtle bottom vignette for edge refinement.
            Box(
                Modifier
                    .matchParentSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color(0x1416201B),
                            0.65f to Color.Transparent,
                            1.0f to Color(0x52121A16),
                        )
                    )
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = "✦ 灯火草甸",
                        color = warmGold,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 1.2.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = title,
                        color = ivory,
                        fontSize = 21.sp,
                        lineHeight = 26.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 2.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleLarge.copy(
                            shadow = Shadow(
                                color = Color(0x880B120E),
                                offset = Offset(0f, 2f),
                                blurRadius = 6f,
                            )
                        ),
                    )
                    Text(
                        text = if (enabled) subtitle else "请先选择 AI 配置",
                        color = softCream,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Color(0x9916201B),
                    border = BorderStroke(1.dp, warmGold.copy(alpha = 0.65f)),
                    modifier = Modifier.align(Alignment.Bottom),
                ) {
                    Text(
                        text = badgeText,
                        color = Color(0xFFFFF3D6),
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        fontWeight = FontWeight.Medium,
                        letterSpacing = 0.6.sp,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

/**
 * Clean public coming-soon screen for Encounter while internal co-play testing continues.
 * Loads zero WebViews, zero remote URLs, and exposes zero room-creation tools.
 */
@Composable
internal fun OrbisEncounterComingSoonPage(
    onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)
    val colors = OrbisTheme.colors
    val warmGold = Color(0xFFF3D7A4)
    OrbisPageSurface {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                OrbisPageHeader(
                    title = "相遇",
                    subtitle = "双人原野 · 等待开放",
                    avatar = { Icon(HugeIcons.Favourite, contentDescription = null) },
                    navigationIcon = {
                        IconButton(onClick = onClose) {
                            Icon(HugeIcons.ArrowLeft01, contentDescription = "返回", tint = colors.ink)
                        }
                    },
                    modifier = Modifier.statusBarsPadding(),
                )
            },
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = colors.raisedPanel,
                    border = BorderStroke(1.dp, colors.border),
                    shadowElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(16f / 9f)
                                .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)),
                        ) {
                            Image(
                                painter = painterResource(R.drawable.orbis_encounter_hero),
                                contentDescription = "相遇 · 灯火草甸",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .background(
                                        Brush.verticalGradient(
                                            0.0f to Color.Transparent,
                                            0.55f to Color.Transparent,
                                            1.0f to Color(0xBB141E19),
                                        )
                                    )
                            )
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = Color(0xA616201B),
                                border = BorderStroke(1.dp, warmGold.copy(alpha = 0.72f)),
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(14.dp),
                            ) {
                                Text(
                                    text = "✦ 等待开放",
                                    color = Color(0xFFFFF3D6),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    letterSpacing = 0.8.sp,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                                )
                            }
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                text = "《相遇》· 灯火草甸",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.ink,
                            )
                            Text(
                                text = "双人原野同游正在内测打磨中，等待正式开放，敬请期待。",
                                style = MaterialTheme.typography.bodyMedium,
                                lineHeight = 22.sp,
                                color = colors.ink.copy(alpha = 0.9f),
                            )
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = colors.tintedPanel,
                                border = BorderStroke(1.dp, colors.border.copy(alpha = 0.65f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "当前公开版本暂未开启房间创建与同游入座，AI 也不会为《相遇》建房；待内测成熟稳定后将在新版中正式开放。",
                                    style = MaterialTheme.typography.bodySmall,
                                    lineHeight = 19.sp,
                                    color = colors.mutedInk,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Button(
                                onClick = onClose,
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.accent,
                                    contentColor = colors.onAccent,
                                ),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("返回工具与娱乐", fontWeight = FontWeight.Medium)
                            }
                        }
                    }
                }
            }
        }
    }
}
