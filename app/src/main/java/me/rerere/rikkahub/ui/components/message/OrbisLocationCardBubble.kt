package me.rerere.rikkahub.ui.components.message

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.net.toUri
import coil3.compose.AsyncImage
import com.dokar.sonner.ToastType
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Location01
import me.rerere.rikkahub.data.model.OrbisLocationCardData
import me.rerere.rikkahub.data.model.formatOrbisLatLng
import me.rerere.rikkahub.ui.components.ai.OrbisLocationTileFetcher
import me.rerere.rikkahub.ui.components.ai.OrbisMapPinMarker
import me.rerere.rikkahub.ui.components.ai.OrbisVectorMiniMap
import me.rerere.rikkahub.ui.context.LocalToaster
import java.io.File

/**
 * WeChat-style location share card for chat bubbles: crisp header (title + address) on top,
 * live/cached map snapshot (with deterministic offline vector map backdrop) + red center pin below.
 */
@Composable
internal fun OrbisLocationCardBubble(
    card: OrbisLocationCardData,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var showDetail by remember(card) { mutableStateOf(false) }

    val localSnapshotFile = remember(card.snapshotUrl) {
        val raw = card.snapshotUrl?.takeIf { it.startsWith("file:") } ?: return@remember null
        runCatching { File(raw.toUri().path.orEmpty()) }.getOrNull()?.takeIf { it.isFile && it.length() > 0L }
    }
    val lazyTileBitmap by produceState<Bitmap?>(
        initialValue = null,
        key1 = localSnapshotFile,
        key2 = card.latitude,
        key3 = card.longitude,
    ) {
        if (localSnapshotFile == null && card.hasValidCoordinates) {
            value = OrbisLocationTileFetcher.fetchCenteredMapBitmap(
                latitude = card.latitude,
                longitude = card.longitude,
                zoom = 16,
                outputWidth = 520,
                outputHeight = 240,
            )
        }
    }

    Surface(
        modifier = modifier
            .width(236.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable { showDetail = true },
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.8.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)),
        shadowElevation = 1.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 11.dp, vertical = 9.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = card.title.ifBlank { "位置分享" },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (card.address.isNotBlank() && card.address != card.title) {
                    Text(
                        text = card.address,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (card.note.isNotBlank()) {
                    Text(
                        text = card.note,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(108.dp)
                    .background(Color(0xFFF3EFE6)),
            ) {
                OrbisVectorMiniMap(
                    latitude = card.latitude,
                    longitude = card.longitude,
                    modifier = Modifier.fillMaxSize(),
                )
                if (localSnapshotFile != null) {
                    AsyncImage(
                        model = localSnapshotFile,
                        contentDescription = "位置地图缩略图",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    lazyTileBitmap?.takeUnless { it.isRecycled }?.let { bmp ->
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "位置地图缩略图",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                OrbisMapPinMarker(
                    modifier = Modifier.align(Alignment.Center),
                    pinSize = 26.dp,
                )

                if (card.hasValidCoordinates) {
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp),
                        shape = RoundedCornerShape(6.dp),
                        color = Color.Black.copy(alpha = 0.52f),
                    ) {
                        Text(
                            text = formatOrbisLatLng(card.latitude, card.longitude),
                            color = Color.White,
                            fontSize = 9.sp,
                            lineHeight = 11.sp,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                        )
                    }
                }
            }
        }
    }

    if (showDetail) {
        OrbisLocationDetailDialog(
            card = card,
            localSnapshotFile = localSnapshotFile,
            fallbackBitmap = lazyTileBitmap,
            onDismiss = { showDetail = false },
        )
    }
}

@Composable
private fun OrbisLocationDetailDialog(
    card: OrbisLocationCardData,
    localSnapshotFile: File?,
    fallbackBitmap: Bitmap?,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val coordText = formatOrbisLatLng(card.latitude, card.longitude)

    fun copyText(label: String, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
        toaster.show("已复制$label", type = ToastType.Success)
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 4.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Location01,
                        contentDescription = null,
                        tint = Color(0xFFE54D42),
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = card.title.ifBlank { "位置详情" },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(156.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFFF3EFE6)),
                ) {
                    OrbisVectorMiniMap(
                        latitude = card.latitude,
                        longitude = card.longitude,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (localSnapshotFile != null) {
                        AsyncImage(
                            model = localSnapshotFile,
                            contentDescription = "位置地图预览",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        fallbackBitmap?.takeUnless { it.isRecycled }?.let { bmp ->
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = "位置地图预览",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    OrbisMapPinMarker(
                        modifier = Modifier.align(Alignment.Center),
                        pinSize = 32.dp,
                    )
                }

                if (card.address.isNotBlank()) {
                    Text(
                        text = card.address,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (card.hasValidCoordinates) {
                    Text(
                        text = "WGS-84 坐标：$coordText",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (card.note.isNotBlank()) {
                    Text(
                        text = "备注：${card.note}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = { copyText("坐标", coordText) },
                    ) {
                        Icon(HugeIcons.Copy01, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("复制坐标", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            copyText("地址", card.address.ifBlank { card.title })
                        },
                    ) {
                        Icon(HugeIcons.Copy01, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("复制地址", fontSize = 12.sp)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("关闭")
                    }
                    Spacer(Modifier.weight(1f))
                    Button(
                        enabled = card.hasValidCoordinates,
                        onClick = {
                            val label = Uri.encode(card.title.ifBlank { "位置" })
                            val geoUri = Uri.parse(
                                "geo:${card.latitude},${card.longitude}?q=${card.latitude},${card.longitude}($label)"
                            )
                            val intent = Intent(Intent.ACTION_VIEW, geoUri).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            runCatching {
                                context.startActivity(intent)
                                onDismiss()
                            }.onFailure {
                                toaster.show("未找到可打开地图的应用，可复制坐标后手动查看。", type = ToastType.Warning)
                            }
                        },
                    ) {
                        Text("在地图 App 中打开")
                    }
                }
            }
        }
    }
}
