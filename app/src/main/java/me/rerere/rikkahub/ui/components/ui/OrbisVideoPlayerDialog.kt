package me.rerere.rikkahub.ui.components.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.LayoutInflater
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Pause
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Share08
import me.rerere.hugeicons.stroke.VolumeHigh
import me.rerere.hugeicons.stroke.VolumeOff
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.model.ChatVideoAttachmentMeta
import me.rerere.rikkahub.data.model.OrbisAttachmentMaterialFormat
import me.rerere.rikkahub.data.model.resolveChatVideoFile
import me.rerere.rikkahub.ui.pages.orbis.OrbisFullScreenDialogBars
import java.io.File
import java.util.Locale

internal fun formatVideoPlaybackClock(ms: Long): String {
    val safeSec = (ms.coerceAtLeast(0L) / 1000L)
    val hours = safeSec / 3600L
    val minutes = (safeSec % 3600L) / 60L
    val seconds = safeSec % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

internal fun resolveInitialVideoPlaybackPositionMs(meta: ChatVideoAttachmentMeta?): Long {
    if (meta == null || meta.hasInvalidBounds || !meta.isTrimmed) return 0L
    val start = meta.startMs.coerceAtLeast(0L)
    return if (meta.durationMs > 0L) start.coerceAtMost((meta.durationMs - 1L).coerceAtLeast(0L)) else start
}

private fun openVideoInExternalApp(context: Context, videoUrl: String, localFile: File?, mimeType: String?) {
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val resolvedMime = mimeType?.takeIf { it.startsWith("video/") } ?: "video/*"
            val contentUri = if (localFile != null && localFile.isFile) {
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", localFile)
            } else {
                videoUrl.toUri()
            }
            setDataAndType(contentUri, resolvedMime)
        }
        context.startActivity(Intent.createChooser(intent, null))
    }
}

@OptIn(UnstableApi::class)
@Composable
internal fun OrbisVideoPlayerDialog(
    videoUrl: String,
    videoMeta: ChatVideoAttachmentMeta? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val localFile = remember(videoUrl) { resolveChatVideoFile(videoUrl) }
    val playableUri: Uri? = remember(videoUrl, localFile) {
        when {
            localFile != null -> if (localFile.isFile && localFile.length() > 0L) Uri.fromFile(localFile) else null
            videoUrl.startsWith("content://") -> runCatching { videoUrl.toUri() }.getOrNull()
            else -> null
        }
    }
    val initialStartMs = remember(videoMeta) { resolveInitialVideoPlaybackPositionMs(videoMeta) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        OrbisFullScreenDialogBars(lightSystemBars = false)

        if (playableUri == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black),
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .statusBarsPadding()
                        .padding(12.dp),
                ) {
                    Icon(HugeIcons.Cancel01, contentDescription = "关闭", tint = Color.White)
                }
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "本机视频文件已缺失或无法播放",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = "该视频原文件可能已被清理，暂时无法在应用内回看。",
                        color = Color.White.copy(alpha = 0.72f),
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            return@Dialog
        }

        var isPlaying by remember { mutableStateOf(false) }
        var playbackState by remember { mutableIntStateOf(Player.STATE_BUFFERING) }
        var playbackError by remember { mutableStateOf<String?>(null) }
        var durationMs by remember(videoMeta) {
            mutableLongStateOf((videoMeta?.durationMs ?: 0L).coerceAtLeast(0L))
        }
        var currentPositionMs by remember(initialStartMs) { mutableLongStateOf(initialStartMs) }
        var isMuted by remember { mutableStateOf(false) }
        var controlsVisible by remember { mutableStateOf(true) }
        var hudInteractionTick by remember { mutableIntStateOf(0) }
        var isScrubbing by remember { mutableStateOf(false) }
        var scrubFraction by remember { mutableFloatStateOf(0f) }

        val exoPlayer = remember(playableUri) {
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build()
            ExoPlayer.Builder(context.applicationContext)
                .setHandleAudioBecomingNoisy(true)
                .build()
                .apply {
                    setAudioAttributes(audioAttrs, true)
                    setMediaItem(MediaItem.fromUri(playableUri))
                    if (initialStartMs > 0L) {
                        seekTo(initialStartMs)
                    }
                    playWhenReady = true
                    prepare()
                }
        }

        DisposableEffect(exoPlayer) {
            val listener = object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                }

                override fun onPlaybackStateChanged(state: Int) {
                    playbackState = state
                    val liveDuration = exoPlayer.duration
                    if (liveDuration != C.TIME_UNSET && liveDuration > 0L) {
                        durationMs = liveDuration
                    }
                    if (state == Player.STATE_ENDED) {
                        currentPositionMs = durationMs
                        controlsVisible = true
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    playbackError = error.localizedMessage?.takeIf { it.isNotBlank() } ?: "视频解码失败，可尝试使用其他应用打开"
                    controlsVisible = true
                }
            }
            exoPlayer.addListener(listener)
            onDispose {
                exoPlayer.removeListener(listener)
                exoPlayer.release()
            }
        }

        DisposableEffect(lifecycleOwner, exoPlayer) {
            val observer = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_PAUSE) {
                    exoPlayer.pause()
                }
            }
            lifecycleOwner.lifecycle.addObserver(observer)
            onDispose {
                lifecycleOwner.lifecycle.removeObserver(observer)
            }
        }

        LaunchedEffect(exoPlayer, isPlaying, isScrubbing) {
            while (true) {
                if (!isScrubbing) {
                    val liveDuration = exoPlayer.duration
                    if (liveDuration != C.TIME_UNSET && liveDuration > 0L) {
                        durationMs = liveDuration
                    }
                    currentPositionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                }
                delay(if (isPlaying) 100L else 300L)
            }
        }

        LaunchedEffect(controlsVisible, isPlaying, isScrubbing, hudInteractionTick) {
            if (controlsVisible && isPlaying && !isScrubbing) {
                delay(2800L)
                controlsVisible = false
            }
        }

        fun togglePlayPause() {
            hudInteractionTick++
            if (playbackState == Player.STATE_ENDED) {
                exoPlayer.seekTo(0L)
                exoPlayer.playWhenReady = true
                exoPlayer.play()
            } else if (exoPlayer.isPlaying) {
                exoPlayer.pause()
                controlsVisible = true
            } else {
                exoPlayer.play()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {
                    controlsVisible = !controlsVisible
                    if (controlsVisible) hudInteractionTick++
                },
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { viewContext ->
                    (LayoutInflater.from(viewContext)
                        .inflate(R.layout.orbis_in_app_video_player_view, null, false) as PlayerView).apply {
                        player = exoPlayer
                        keepScreenOn = true
                    }
                },
                update = { playerView ->
                    if (playerView.player !== exoPlayer) {
                        playerView.player = exoPlayer
                    }
                    playerView.keepScreenOn = isPlaying
                },
            )

            if (playbackState == Player.STATE_BUFFERING && playbackError == null) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    color = Color.White,
                    strokeWidth = 2.5.dp,
                )
            }

            playbackError?.let { errMsg ->
                Surface(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 28.dp),
                    shape = RoundedCornerShape(16.dp),
                    color = Color.Black.copy(alpha = 0.78f),
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "应用内播放失败",
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp,
                        )
                        Text(
                            text = errMsg,
                            color = Color.White.copy(alpha = 0.78f),
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = controlsVisible || !isPlaying || playbackError != null,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    // Top bar with close, optional trim badge, and external open action
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter)
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color.Black.copy(alpha = 0.72f), Color.Transparent)
                                )
                            )
                            .statusBarsPadding()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            onClick = onDismiss,
                            shape = CircleShape,
                            color = Color.Black.copy(alpha = 0.45f),
                            modifier = Modifier.size(38.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = HugeIcons.Cancel01,
                                    contentDescription = "关闭视频",
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }

                        Spacer(Modifier.weight(1f))

                        if (videoMeta?.isTrimmed == true && !videoMeta.hasInvalidBounds) {
                            val trimText = "发送选段 ${OrbisAttachmentMaterialFormat.formatDurationLabel(videoMeta.startMs)}–${OrbisAttachmentMaterialFormat.formatDurationLabel(videoMeta.effectiveEndMs)}"
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = Color.Black.copy(alpha = 0.48f),
                            ) {
                                Text(
                                    text = trimText,
                                    color = Color.White.copy(alpha = 0.92f),
                                    fontSize = 11.sp,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                        }

                        Surface(
                            onClick = {
                                exoPlayer.pause()
                                openVideoInExternalApp(context, videoUrl, localFile, videoMeta?.mimeType)
                            },
                            shape = RoundedCornerShape(999.dp),
                            color = Color.Black.copy(alpha = 0.48f),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Share08,
                                    contentDescription = "用其他应用打开",
                                    tint = Color.White,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = "其他应用",
                                    color = Color.White,
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }

                    // Center play / pause / replay button
                    if (playbackError == null && playbackState != Player.STATE_BUFFERING) {
                        Surface(
                            onClick = { togglePlayPause() },
                            shape = CircleShape,
                            color = Color.Black.copy(alpha = 0.56f),
                            modifier = Modifier
                                .align(Alignment.Center)
                                .size(64.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                val centerIcon = when {
                                    playbackState == Player.STATE_ENDED -> HugeIcons.Refresh01
                                    isPlaying -> HugeIcons.Pause
                                    else -> HugeIcons.Play
                                }
                                Icon(
                                    imageVector = centerIcon,
                                    contentDescription = if (isPlaying) "暂停" else "播放",
                                    tint = Color.White,
                                    modifier = Modifier.size(30.dp),
                                )
                            }
                        }
                    }

                    // Bottom playback controls & seek bar
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.78f))
                                )
                            )
                            .navigationBarsPadding()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        val effectiveDurationMs = durationMs.coerceAtLeast(1L)
                        val displayPositionMs = if (isScrubbing) {
                            (scrubFraction * effectiveDurationMs).toLong().coerceIn(0L, effectiveDurationMs)
                        } else {
                            currentPositionMs.coerceIn(0L, effectiveDurationMs)
                        }
                        val sliderValue = if (isScrubbing) {
                            scrubFraction.coerceIn(0f, 1f)
                        } else {
                            (currentPositionMs.toFloat() / effectiveDurationMs.toFloat()).coerceIn(0f, 1f)
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconButton(
                                onClick = { togglePlayPause() },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = when {
                                        playbackState == Player.STATE_ENDED -> HugeIcons.Refresh01
                                        isPlaying -> HugeIcons.Pause
                                        else -> HugeIcons.Play
                                    },
                                    contentDescription = if (isPlaying) "暂停" else "播放",
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp),
                                )
                            }

                            Text(
                                text = formatVideoPlaybackClock(displayPositionMs),
                                color = Color.White,
                                fontSize = 11.sp,
                            )

                            Slider(
                                value = sliderValue,
                                onValueChange = { next ->
                                    isScrubbing = true
                                    scrubFraction = next
                                    hudInteractionTick++
                                },
                                onValueChangeFinished = {
                                    val targetMs = (scrubFraction * effectiveDurationMs).toLong().coerceIn(0L, effectiveDurationMs)
                                    exoPlayer.seekTo(targetMs)
                                    currentPositionMs = targetMs
                                    isScrubbing = false
                                    hudInteractionTick++
                                },
                                enabled = durationMs > 0L && playbackError == null,
                                colors = SliderDefaults.colors(
                                    thumbColor = Color.White,
                                    activeTrackColor = Color.White,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 8.dp),
                            )

                            Text(
                                text = formatVideoPlaybackClock(durationMs),
                                color = Color.White.copy(alpha = 0.85f),
                                fontSize = 11.sp,
                            )

                            IconButton(
                                onClick = {
                                    hudInteractionTick++
                                    isMuted = !isMuted
                                    exoPlayer.volume = if (isMuted) 0f else 1f
                                },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = if (isMuted) HugeIcons.VolumeOff else HugeIcons.VolumeHigh,
                                    contentDescription = if (isMuted) "取消静音" else "静音",
                                    tint = Color.White,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
