package me.rerere.rikkahub.ui.components.ui

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import coil3.compose.rememberAsyncImagePainter
import com.dokar.sonner.ToastType
import com.jvziyaoyao.scale.image.pager.ImagePager
import com.jvziyaoyao.scale.zoomable.pager.rememberZoomablePagerState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.utils.ImageExportOutcome
import org.koin.compose.koinInject

@Composable
fun ImagePreviewDialog(
    images: List<String>,
    initialPage: Int = 0,
    onDismissRequest: () -> Unit,
) {
    if (images.isEmpty()) return
    val context = LocalContext.current
    val filesManager: FilesManager = koinInject()
    val safeInitialPage = initialPage.coerceIn(0, images.lastIndex)
    val state = rememberZoomablePagerState(initialPage = safeInitialPage) { images.size }
    val toaster = LocalToaster.current
    val lifecycleOwner = LocalLifecycleOwner.current
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        )
    ) {
        me.rerere.rikkahub.ui.pages.orbis.OrbisFullScreenDialogBars(lightSystemBars = false)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.94f)),
        ) {
            ImagePager(
                modifier = Modifier.fillMaxSize(),
                pagerState = state,
                imageLoader = { index ->
                    val safeIdx = index.coerceIn(0, images.lastIndex)
                    val painter = rememberAsyncImagePainter(images[safeIdx])
                    return@ImagePager Pair(painter, painter.intrinsicSize)
                },
            )

            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .zIndex(1f),
            ) {
                if (images.size > 1) {
                    val displayIndex = (state.currentPage + 1).coerceIn(1, images.size)
                    Surface(
                        modifier = Modifier.align(Alignment.Center),
                        shape = RoundedCornerShape(50),
                        color = Color.Black.copy(alpha = 0.56f),
                    ) {
                        Text(
                            text = "$displayIndex / ${images.size}",
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
                        )
                    }
                }
                Surface(
                    modifier = Modifier.align(Alignment.CenterEnd),
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.56f),
                ) {
                    IconButton(
                        onClick = onDismissRequest,
                        modifier = Modifier.size(38.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = "关闭预览",
                            tint = Color.White,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .zIndex(1f)
                    .padding(bottom = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = Color.Black.copy(alpha = 0.56f),
                ) {
                    IconButton(
                        onClick = {
                            lifecycleOwner.lifecycleScope.launch {
                                try {
                                    toaster.show("正在保存")
                                    val imgUrl = images[state.currentPage.coerceIn(0, images.lastIndex)]
                                    val (toastMsg, toastType) = imageExportOutcomeFeedback(
                                        filesManager.saveMessageImage(context, imgUrl),
                                    )
                                    toaster.show(message = toastMsg, type = toastType)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (e: Exception) {
                                    Log.w("ImagePreviewDialog", "Failed to save preview image (${e.javaClass.simpleName})")
                                    toaster.show(
                                        message = "保存图片失败，请稍后重试",
                                        type = ToastType.Error,
                                    )
                                }
                            }
                        }
                    ) {
                        Icon(HugeIcons.Download01, "保存原图", tint = Color.White)
                    }
                }
            }
        }
    }
}

internal fun imageExportOutcomeFeedback(outcome: ImageExportOutcome): Pair<String, ToastType> = when (outcome) {
    ImageExportOutcome.SAVED -> "已保存图片" to ToastType.Success
    ImageExportOutcome.PERMISSION_REQUESTED -> "请先授予存储权限后再保存" to ToastType.Warning
    ImageExportOutcome.FAILED -> "保存图片失败，请稍后重试" to ToastType.Error
}
