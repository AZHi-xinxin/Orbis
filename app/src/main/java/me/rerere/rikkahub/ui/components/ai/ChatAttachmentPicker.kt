package me.rerere.rikkahub.ui.components.ai

import android.net.Uri
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.android.appTempFolder
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.CameraVideo
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.ZipAttachmentArchive
import me.rerere.rikkahub.data.files.ZipAttachmentException
import me.rerere.rikkahub.ui.components.ui.permission.PermissionCamera
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.utils.ImageUtils
import me.rerere.rikkahub.utils.isAllowedFileType
import org.koin.compose.koinInject
import java.io.File
import kotlin.uuid.Uuid

internal data class ChatAttachmentPickerActions(
    val onTakePicture: () -> Unit,
    val onPickImage: () -> Unit,
    val onPickVideo: () -> Unit,
    val onPickAudio: () -> Unit,
    val onPickFile: () -> Unit,
    val onPickAlbum: () -> Unit = onPickImage,
    val onShoot: () -> Unit = onTakePicture,
    val onPickLocation: () -> Unit = {},
)

private enum class PendingCameraCapture { PHOTO, VIDEO }

@Composable
internal fun rememberChatAttachmentPickerActions(
    inputState: ChatInputState,
    setting: Settings,
    onAttachmentAdded: () -> Unit,
): ChatAttachmentPickerActions {
    val context = LocalContext.current
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    val filesManager: FilesManager = koinInject()
    val fileScope = rememberCoroutineScope()
    val cameraPermission = rememberPermissionState(PermissionCamera)
    PermissionManager(permissionState = cameraPermission)

    var pendingPreviewVideo by remember { mutableStateOf<UIMessagePart.Video?>(null) }
    var showShootChooser by remember { mutableStateOf(false) }
    var showLocationPicker by remember { mutableStateOf(false) }
    var pendingCameraCapture by remember { mutableStateOf<PendingCameraCapture?>(null) }

    fun importVideoUriForPreview(sourceUri: Uri, cleanupTempFile: File? = null) {
        fileScope.launch {
            try {
                val copiedUris = withContext(Dispatchers.IO) {
                    filesManager.createChatFilesByContents(listOf(sourceUri))
                }
                val firstUri = copiedUris.firstOrNull() ?: return@launch
                val localFile = me.rerere.rikkahub.data.model.resolveChatVideoFile(firstUri.toString())
                if (localFile != null && localFile.length() > me.rerere.rikkahub.data.orbis.video.OrbisChatVideoLimits.MAX_IMPORT_BYTES) {
                    filesManager.deleteChatFiles(listOf(firstUri))
                    toaster.show("所选视频文件过大（超过 150 MB），请先裁剪或换一段更轻量的视频。", type = ToastType.Warning)
                    return@launch
                }
                pendingPreviewVideo = UIMessagePart.Video(url = firstUri.toString())
            } finally {
                cleanupTempFile?.delete()
            }
        }
    }

    var cameraOutputUri by remember { mutableStateOf<Uri?>(null) }
    var cameraOutputFile by remember { mutableStateOf<File?>(null) }
    val (_, launchCameraCrop) = useCropLauncher(
        onCroppedImageReady = { croppedUri ->
            inputState.addImages(filesManager.createChatFilesByContents(listOf(croppedUri)))
            onAttachmentAdded()
        },
        onCleanup = {
            cameraOutputFile?.delete()
            cameraOutputFile = null
            cameraOutputUri = null
        }
    )
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { captureSuccessful ->
        if (captureSuccessful && cameraOutputUri != null) {
            if (setting.displaySetting.skipCropImage) {
                inputState.addImages(filesManager.createChatFilesByContents(listOf(cameraOutputUri!!)))
                cameraOutputFile?.delete()
                cameraOutputFile = null
                cameraOutputUri = null
                onAttachmentAdded()
            } else {
                launchCameraCrop(cameraOutputUri!!)
            }
        } else {
            cameraOutputFile?.delete()
            cameraOutputFile = null
            cameraOutputUri = null
        }
    }
    fun startPhotoCapture() {
        cameraOutputFile = context.cacheDir.resolve("camera_${Uuid.random()}.jpg")
        cameraOutputUri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", cameraOutputFile!!
        )
        cameraLauncher.launch(cameraOutputUri!!)
    }

    var videoCaptureOutputUri by remember { mutableStateOf<Uri?>(null) }
    var videoCaptureOutputFile by remember { mutableStateOf<File?>(null) }
    val videoCaptureLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CaptureVideo()) { captureSuccessful ->
        val outFile = videoCaptureOutputFile
        val outUri = videoCaptureOutputUri
        videoCaptureOutputFile = null
        videoCaptureOutputUri = null
        if (captureSuccessful && outUri != null && outFile != null && outFile.exists() && outFile.length() > 0L) {
            importVideoUriForPreview(outUri, cleanupTempFile = outFile)
        } else {
            outFile?.delete()
        }
    }
    fun startVideoCapture() {
        val file = context.cacheDir.resolve("camera_video_${Uuid.random()}.mp4")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        videoCaptureOutputFile = file
        videoCaptureOutputUri = uri
        runCatching {
            videoCaptureLauncher.launch(uri)
        }.onFailure {
            file.delete()
            videoCaptureOutputFile = null
            videoCaptureOutputUri = null
            toaster.show("未能调起系统录像相机，请检查相机权限或使用相册导入视频。", type = ToastType.Warning)
        }
    }

    LaunchedEffect(cameraPermission.allRequiredPermissionsGranted, pendingCameraCapture) {
        val pending = pendingCameraCapture ?: return@LaunchedEffect
        if (cameraPermission.allRequiredPermissionsGranted) {
            pendingCameraCapture = null
            when (pending) {
                PendingCameraCapture.PHOTO -> startPhotoCapture()
                PendingCameraCapture.VIDEO -> startVideoCapture()
            }
        }
    }

    val onTakePicture: () -> Unit = {
        if (cameraPermission.allRequiredPermissionsGranted) {
            startPhotoCapture()
        } else {
            pendingCameraCapture = PendingCameraCapture.PHOTO
            cameraPermission.requestPermissions()
        }
    }
    val onRecordVideo: () -> Unit = {
        if (cameraPermission.allRequiredPermissionsGranted) {
            startVideoCapture()
        } else {
            pendingCameraCapture = PendingCameraCapture.VIDEO
            cameraPermission.requestPermissions()
        }
    }

    var preCropTempFile by remember { mutableStateOf<File?>(null) }
    val (_, launchImageCrop) = useCropLauncher(
        onCroppedImageReady = { croppedUri ->
            inputState.addImages(filesManager.createChatFilesByContents(listOf(croppedUri)))
            onAttachmentAdded()
        },
        onCleanup = {
            preCropTempFile?.delete()
            preCropTempFile = null
        }
    )

    fun handlePickedImages(selectedUris: List<Uri>) {
        if (selectedUris.isEmpty()) return
        Log.d("ImagePickButton", "Selected URIs: $selectedUris")
        if (setting.displaySetting.skipCropImage) {
            inputState.addImages(filesManager.createChatFilesByContents(selectedUris))
            onAttachmentAdded()
        } else if (selectedUris.size == 1) {
            val source = selectedUris.first()
            val isGif = isGifContentUri(context, source)
            if (isGif) {
                // Bypass UCrop for GIFs so animated GIF frames are preserved intact.
                inputState.addImages(filesManager.createChatFilesByContents(selectedUris))
                onAttachmentAdded()
            } else {
                val tempFile = File(context.appTempFolder, "pick_temp_${System.currentTimeMillis()}.jpg")
                runCatching {
                    // HEIF/HEIC（尤其 HDR HEIF）交给 UCrop 前先解码转为 JPEG，规避裁剪解码失败
                    val converted = ImageUtils.isHeifImage(context, source) &&
                        ImageUtils.convertHeifToJpeg(context, source, tempFile)
                    if (!converted) {
                        context.contentResolver.openInputStream(source)?.use { input ->
                            tempFile.outputStream().use { output -> input.copyTo(output) }
                        }
                    }
                    preCropTempFile = tempFile
                    launchImageCrop(tempFile.toUri())
                }.onFailure {
                    Log.e("ImagePickButton", "Failed to copy image to temp, falling back", it)
                    launchImageCrop(selectedUris.first())
                }
            }
        } else {
            inputState.addImages(filesManager.createChatFilesByContents(selectedUris))
            onAttachmentAdded()
        }
    }

    val imagePickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            if (selectedUris.isNotEmpty()) {
                handlePickedImages(selectedUris)
            } else {
                Log.d("ImagePickButton", "No images selected")
            }
        }

    val videoPickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            val first = selectedUris.firstOrNull() ?: return@rememberLauncherForActivityResult
            importVideoUriForPreview(first)
        }

    // Unified WeChat-style Album picker: supports selecting photos, GIFs, and videos together.
    val albumPickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { selectedUris ->
            if (selectedUris.isEmpty()) return@rememberLauncherForActivityResult
            val (videoUris, imageUris) = selectedUris.partition { isVideoContentUri(context, it) }
            if (imageUris.isNotEmpty()) {
                handlePickedImages(imageUris)
            }
            if (videoUris.isNotEmpty()) {
                if (videoUris.size > 1) {
                    toaster.show("已导入第 1 段视频进行预览配置（每次支持配置 1 段视频）。", type = ToastType.Normal)
                }
                importVideoUriForPreview(videoUris.first())
            }
        }

    if (showShootChooser) {
        OrbisShootModeChooserDialog(
            onDismiss = { showShootChooser = false },
            onPhoto = {
                showShootChooser = false
                onTakePicture()
            },
            onVideo = {
                showShootChooser = false
                onRecordVideo()
            },
        )
    }

    if (showLocationPicker) {
        OrbisLocationPickerDialog(
            onDismiss = { showLocationPicker = false },
            onConfirm = { card ->
                inputState.addLocationCard(card)
                showLocationPicker = false
                onAttachmentAdded()
            },
        )
    }

    pendingPreviewVideo?.let { videoPart ->
        OrbisVideoPreviewDialog(
            videoPart = videoPart,
            settings = setting,
            onDismiss = {
                filesManager.deleteChatFiles(listOf(videoPart.url.toUri()))
                pendingPreviewVideo = null
            },
            onConfirm = { configured ->
                inputState.messageContent = inputState.messageContent + configured
                pendingPreviewVideo = null
                onAttachmentAdded()
            },
        )
    }

    val audioPickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { selectedUris ->
            if (selectedUris.isNotEmpty()) {
                inputState.addAudios(filesManager.createChatFilesByContents(selectedUris))
                onAttachmentAdded()
            }
        }

    val filePickerLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) fileScope.launch {
                val documents = uris.mapNotNull { uri ->
                    val fileName = filesManager.getFileNameFromUri(uri) ?: "file"
                    val mime = filesManager.getFileMimeType(uri) ?: "text/plain"
                    if (ZipAttachmentArchive.isZip(fileName, mime)) {
                        try {
                            val saved = withContext(Dispatchers.IO) { filesManager.saveManagedZipFromUri(uri, fileName) }
                            return@mapNotNull UIMessagePart.Document(
                                url = filesManager.getFile(saved).toUri().toString(), fileName = fileName, mime = "application/zip")
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Exception) {
                            val detail = when ((error as? ZipAttachmentException)?.code) {
                                "zip_archive_too_large", "zip_archive_size_or_type" -> "ZIP 最大 32 MiB。"
                                "zip_filename_encoding_unsupported" -> "文件名需使用 UTF-8 编码；请重新打包后发送。"
                                else -> "文件损坏、加密或超出安全限额；不会展开压缩包。"
                            }
                            toaster.show("无法添加 ZIP：$detail", type = ToastType.Error)
                            return@mapNotNull null
                        }
                    }
                    if (isAllowedFileType(fileName, mime)) {
                        val localUri = filesManager.createChatFilesByContents(listOf(uri)).firstOrNull()
                            ?: run {
                                toaster.show(
                                    resources.getString(R.string.chat_input_file_read_failed, fileName),
                                    type = ToastType.Error
                                )
                                return@mapNotNull null
                            }
                        UIMessagePart.Document(url = localUri.toString(), fileName = fileName, mime = mime)
                    } else {
                        toaster.show(
                            resources.getString(R.string.chat_input_unsupported_file_type, fileName),
                            type = ToastType.Error
                        )
                        null
                    }
                }
                if (documents.isNotEmpty()) {
                    inputState.addFiles(documents)
                    onAttachmentAdded()
                }
            }
        }

    return ChatAttachmentPickerActions(
        onTakePicture = onTakePicture,
        onPickImage = { imagePickerLauncher.launch("image/*") },
        onPickVideo = { videoPickerLauncher.launch("video/*") },
        onPickAudio = { audioPickerLauncher.launch("audio/*") },
        onPickFile = { filePickerLauncher.launch(arrayOf("*/*")) },
        onPickAlbum = {
            runCatching {
                albumPickerLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                )
            }.onFailure {
                // Graceful fallback on stripped ROMs without Photo Picker activity
                imagePickerLauncher.launch("image/*")
            }
        },
        onShoot = { showShootChooser = true },
        onPickLocation = { showLocationPicker = true },
    )
}

@Composable
private fun OrbisShootModeChooserDialog(
    onDismiss: () -> Unit,
    onPhoto: () -> Unit,
    onVideo: () -> Unit,
) {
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
                Text(
                    text = "拍摄",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(onClick = onPhoto),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Camera01,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("拍照", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text(
                                "使用系统相机拍摄一张照片",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(onClick = onVideo),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.CameraVideo,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("拍视频", fontWeight = FontWeight.Medium, fontSize = 14.sp)
                            Text(
                                "录制一段视频，拍完可预览、选发送方式后再发",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(2.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) {
                        Text("取消")
                    }
                }
            }
        }
    }
}

private fun isVideoContentUri(context: android.content.Context, uri: android.net.Uri): Boolean {
    val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
    if (mime?.startsWith("video/", ignoreCase = true) == true) return true
    val path = uri.lastPathSegment?.lowercase().orEmpty()
    return path.endsWith(".mp4") || path.endsWith(".mov") || path.endsWith(".m4v") ||
        path.endsWith(".mkv") || path.endsWith(".webm") || path.endsWith(".3gp")
}

private fun isGifContentUri(context: android.content.Context, uri: android.net.Uri): Boolean {
    val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
    if (mime.equals("image/gif", ignoreCase = true)) return true
    val header = ByteArray(6)
    val n = runCatching {
        context.contentResolver.openInputStream(uri)?.use { it.read(header) } ?: 0
    }.getOrDefault(0)
    return n >= 6 && me.rerere.rikkahub.data.orbis.gif.OrbisGifCodec.isGifHeader(header)
}
