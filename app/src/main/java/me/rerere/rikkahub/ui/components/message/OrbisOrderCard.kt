package me.rerere.rikkahub.ui.components.message

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.delay
import me.rerere.rikkahub.utils.tryOpenUrl

internal data class OrderCardLaunchOutcome(
    val launchedApp: Boolean,
    val openedBrowser: Boolean,
    val statusMessage: String,
)

internal typealias OrderCardAppLauncher = (context: Context, pkg: String) -> Result<Boolean>
internal typealias OrderCardUrlOpener = (context: Context, url: String) -> Result<Unit>

internal fun isValidHttpPayUrl(url: String): Boolean =
    Regex("""^https?://\S+$""", RegexOption.IGNORE_CASE).matches(url.trim())

private val defaultAppLauncher: OrderCardAppLauncher = { context, pkg ->
    val intent = context.packageManager.getLaunchIntentForPackage(pkg)
        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (intent == null) {
        Result.success(false)
    } else {
        runCatching {
            context.startActivity(intent)
            true
        }
    }
}

private val defaultUrlOpener: OrderCardUrlOpener = { context, url ->
    context.tryOpenUrl(url)
}

internal fun openOrderCardWebUrl(
    context: Context,
    payUrl: String,
    urlOpener: OrderCardUrlOpener = defaultUrlOpener,
): OrderCardLaunchOutcome {
    val cleanUrl = payUrl.trim()
    if (!isValidHttpPayUrl(cleanUrl)) {
        return OrderCardLaunchOutcome(
            launchedApp = false,
            openedBrowser = false,
            statusMessage = "无效或缺失网页支付链接",
        )
    }
    val openResult = runCatching { urlOpener(context, cleanUrl) }.getOrElse { Result.failure(it) }
    val error = openResult.exceptionOrNull()
    return if (error == null) {
        OrderCardLaunchOutcome(
            launchedApp = false,
            openedBrowser = true,
            statusMessage = "已通过快捷网页打开支付链接",
        )
    } else {
        OrderCardLaunchOutcome(
            launchedApp = false,
            openedBrowser = false,
            statusMessage = "打开网页支付链接失败：${error.message ?: error::class.java.simpleName}",
        )
    }
}

internal fun launchOrderCardAppOrFallback(
    context: Context,
    card: OrbisOrderCardData,
    appLauncher: OrderCardAppLauncher = defaultAppLauncher,
    urlOpener: OrderCardUrlOpener = defaultUrlOpener,
): OrderCardLaunchOutcome {
    val pkg = card.appPackage.trim()
    val appFailure: String = if (pkg.isEmpty()) {
        "未配置目标应用包名"
    } else {
        val launchRes = runCatching { appLauncher(context, pkg) }.getOrElse { Result.failure(it) }
        if (launchRes.getOrNull() == true) {
            return OrderCardLaunchOutcome(
                launchedApp = true,
                openedBrowser = false,
                statusMessage = "已拉起${card.platform.label}，请在「我的订单」完成付款",
            )
        }
        val err = launchRes.exceptionOrNull()
        if (err == null) "未检测到${card.platform.label} App ($pkg)"
        else "拉起${card.platform.label}失败：${err.message ?: err::class.java.simpleName}"
    }

    if (isValidHttpPayUrl(card.payUrl)) {
        val webRes = openOrderCardWebUrl(context, card.payUrl, urlOpener = urlOpener)
        return OrderCardLaunchOutcome(
            launchedApp = false,
            openedBrowser = webRes.openedBrowser,
            statusMessage = if (webRes.openedBrowser) {
                "$appFailure，已自动打开网页支付链接"
            } else {
                "$appFailure；${webRes.statusMessage}"
            },
        )
    }

    return OrderCardLaunchOutcome(
        launchedApp = false,
        openedBrowser = false,
        statusMessage = appFailure,
    )
}

@Composable
internal fun OrbisOrderCardList(
    cards: List<OrbisOrderCardData>,
    modifier: Modifier = Modifier,
    appLauncher: OrderCardAppLauncher = defaultAppLauncher,
    urlOpener: OrderCardUrlOpener = defaultUrlOpener,
) {
    if (cards.isEmpty()) return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        cards.forEach { card ->
            OrbisOrderCard(
                card = card,
                appLauncher = appLauncher,
                urlOpener = urlOpener,
            )
        }
    }
}

@Composable
internal fun OrbisOrderCard(
    card: OrbisOrderCardData,
    modifier: Modifier = Modifier,
    appLauncher: OrderCardAppLauncher = defaultAppLauncher,
    urlOpener: OrderCardUrlOpener = defaultUrlOpener,
) {
    val context = LocalContext.current
    var nowMs by remember(card.orderId, card.expirePayTimeMs) { mutableLongStateOf(System.currentTimeMillis()) }
    var feedback by remember(card.orderId, card.platform.id) { mutableStateOf<String?>(null) }

    if (card.expirePayTimeMs != null && card.expirePayTimeMs > 0L) {
        LaunchedEffect(card.orderId, card.expirePayTimeMs) {
            while (true) {
                nowMs = System.currentTimeMillis()
                if (nowMs >= card.expirePayTimeMs) break
                delay(1_000L)
            }
        }
    }

    val (countdownText, isExpired) = formatOrderCountdown(card.expirePayTimeMs, card.expirePayTimeText, nowMs)
    val badgeBg = when (card.platform) {
        OrderPlatform.MCD -> Color(0xFFDB291D)
        OrderPlatform.LUCKIN -> Color(0xFF0B3C91)
        OrderPlatform.MEITUAN -> Color(0xFFF5B700)
    }
    val badgeInk = if (card.platform == OrderPlatform.MEITUAN) Color(0xFF231F20) else Color.White
    val bannerBg = if (isExpired) Color(0xFFFDECEA) else Color(0xFFFFF8E7)
    val bannerInk = if (isExpired) Color(0xFFC83E37) else Color(0xFF8A4B00)
    val borderColor = if (isExpired) Color(0xFFF5C2BE) else Color(0xFFEBD9B5)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("orbis-order-card-${card.platform.id}-${card.orderId}"),
        shape = RoundedCornerShape(16.dp),
        color = Color(0xFFFFFFFF),
        tonalElevation = 1.dp,
        shadowElevation = 2.dp,
        onClick = {
            feedback = launchOrderCardAppOrFallback(context, card, appLauncher, urlOpener).statusMessage
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, borderColor, RoundedCornerShape(16.dp)),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(bannerBg)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = countdownText,
                    color = bannerInk,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                val totalQty = card.items.sumOf { it.qty }.takeIf { it > 0 }
                if (totalQty != null) {
                    Text(
                        text = "共 $totalQty 件",
                        color = bannerInk.copy(alpha = 0.85f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = badgeBg,
                            ) {
                                Text(
                                    text = card.platform.label,
                                    color = badgeInk,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                            Text(
                                text = "单号: ${card.orderId}",
                                color = Color(0xFF766E68),
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            text = card.storeName,
                            color = Color(0xFF231F20),
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = card.status,
                        color = if (isExpired) Color(0xFFC83E37) else Color(0xFFD97706),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }

                if (card.items.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        card.items.forEach { item ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(46.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color(0xFFF5EFE4))
                                        .border(1.dp, Color(0xFFEEE5D8), RoundedCornerShape(10.dp)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (item.imageUrl.startsWith("https://", ignoreCase = true)) {
                                        AsyncImage(
                                            model = item.imageUrl,
                                            contentDescription = item.name,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.matchParentSize(),
                                        )
                                    } else {
                                        Text(
                                            text = card.platform.label.take(1),
                                            color = Color(0xFF8A4B00),
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 15.sp,
                                        )
                                    }
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.name,
                                        color = Color(0xFF231F20),
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "×${item.qty}",
                                        color = Color(0xFF766E68),
                                        fontSize = 11.sp,
                                    )
                                }
                                if (item.price != null) {
                                    Text(
                                        text = "¥${formatYuan(item.price)}",
                                        color = Color(0xFF231F20),
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                            }
                        }
                    }
                }

                val hasMeta = card.deliveryFee != null || card.packingFee != null || card.address.isNotBlank()
                if (hasMeta) {
                    HorizontalDivider(color = Color(0xFFEEE5D8))
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        if (card.deliveryFee != null || card.packingFee != null) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("配送费 / 打包费", color = Color(0xFF766E68), fontSize = 12.sp)
                                Text(
                                    text = "¥${formatYuan(card.deliveryFee ?: 0.0)} / ¥${formatYuan(card.packingFee ?: 0.0)}",
                                    color = Color(0xFF231F20),
                                    fontSize = 12.sp,
                                )
                            }
                        }
                        if (card.address.isNotBlank()) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text("配送地址", color = Color(0xFF766E68), fontSize = 12.sp)
                                Spacer(modifier = Modifier.size(12.dp))
                                Text(
                                    text = card.address,
                                    color = Color(0xFF231F20),
                                    fontSize = 12.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = Color(0xFFEEE5D8))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Text(
                        text = "合计待付",
                        color = Color(0xFF766E68),
                        fontSize = 12.sp,
                    )
                    Text(
                        text = if (card.total != null) "¥${formatYuan(card.total)}" else "待确认金额",
                        color = Color(0xFF231F20),
                        fontSize = 20.sp,
                        fontWeight = FontWeight.ExtraBold,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (isValidHttpPayUrl(card.payUrl)) {
                        OutlinedButton(
                            onClick = {
                                feedback = openOrderCardWebUrl(context, card.payUrl, urlOpener = urlOpener).statusMessage
                            },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            modifier = Modifier.testTag("orbis-order-card-web-button-${card.orderId}"),
                        ) {
                            Text(
                                text = "网页支付",
                                fontSize = 12.sp,
                                color = Color(0xFF231F20),
                                maxLines = 1,
                            )
                        }
                    }
                    Button(
                        onClick = {
                            feedback = launchOrderCardAppOrFallback(context, card, appLauncher, urlOpener).statusMessage
                        },
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFFFFCA28),
                            contentColor = Color(0xFF231F20),
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("orbis-order-card-pay-button-${card.orderId}"),
                    ) {
                        Text(
                            text = if (isValidHttpPayUrl(card.payUrl)) "打开${card.platform.label}" else "打开${card.platform.label}去付款",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                feedback?.let { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF5D534A),
                        modifier = Modifier.testTag("orbis-order-card-feedback-${card.orderId}"),
                    )
                }
            }
        }
    }
}
