package me.rerere.rikkahub.ui.components.ai

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toFile
import com.dokar.sonner.ToastType
import com.yalantis.ucrop.UCrop
import com.yalantis.ucrop.UCropActivity
import me.rerere.common.android.Logging
import me.rerere.common.android.appTempFolder
import me.rerere.rikkahub.ui.context.LocalToaster
import java.io.File

internal enum class CropOutputKind(
    val extension: String,
    val quality: Int,
) {
    JPEG(extension = "jpg", quality = 90),
    PNG(extension = "png", quality = 100),
}

internal fun resolveCropOutputKind(
    headerBytes: ByteArray?,
    mimeType: String? = null,
    fileNameOrPath: String? = null,
): CropOutputKind {
    if (headerBytes != null) {
        if (headerBytes.size >= 8 &&
            headerBytes[0] == 0x89.toByte() &&
            headerBytes[1] == 0x50.toByte() &&
            headerBytes[2] == 0x4E.toByte() &&
            headerBytes[3] == 0x47.toByte() &&
            headerBytes[4] == 0x0D.toByte() &&
            headerBytes[5] == 0x0A.toByte() &&
            headerBytes[6] == 0x1A.toByte() &&
            headerBytes[7] == 0x0A.toByte()
        ) {
            return CropOutputKind.PNG
        }
        if (headerBytes.size >= 12 &&
            headerBytes[0] == 'R'.code.toByte() &&
            headerBytes[1] == 'I'.code.toByte() &&
            headerBytes[2] == 'F'.code.toByte() &&
            headerBytes[3] == 'F'.code.toByte() &&
            headerBytes[8] == 'W'.code.toByte() &&
            headerBytes[9] == 'E'.code.toByte() &&
            headerBytes[10] == 'B'.code.toByte() &&
            headerBytes[11] == 'P'.code.toByte()
        ) {
            return CropOutputKind.PNG
        }
        if (headerBytes.size >= 3 &&
            headerBytes[0] == 0xFF.toByte() &&
            headerBytes[1] == 0xD8.toByte() &&
            headerBytes[2] == 0xFF.toByte()
        ) {
            return CropOutputKind.JPEG
        }
    }

    val normalizedMime = mimeType?.trim()?.lowercase()
    when (normalizedMime) {
        "image/png", "image/webp" -> return CropOutputKind.PNG
        "image/jpeg", "image/jpg", "image/heic", "image/heif", "image/avif" -> return CropOutputKind.JPEG
    }

    val normalizedName = fileNameOrPath?.trim()?.lowercase()
    if (normalizedName != null && (normalizedName.endsWith(".png") || normalizedName.endsWith(".webp"))) {
        return CropOutputKind.PNG
    }

    return CropOutputKind.JPEG
}

private fun readCropSourceHeaderBytes(context: Context, sourceUri: Uri): ByteArray? = runCatching {
    context.contentResolver.openInputStream(sourceUri)?.use { input ->
        val buffer = ByteArray(16)
        var total = 0
        while (total < buffer.size) {
            val read = input.read(buffer, total, buffer.size - total)
            if (read <= 0) break
            total += read
        }
        if (total > 0) buffer.copyOf(total) else null
    }
}.getOrNull()

@Composable
internal fun useCropLauncher(
    onCroppedImageReady: (Uri) -> Unit,
    onCleanup: (() -> Unit)? = null,
    aspectRatio: Pair<Float, Float>? = null,
    freeStyleCropEnabled: Boolean = true
): Pair<ActivityResultLauncher<Intent>, (Uri) -> Unit> {
    val context = LocalContext.current
    val toaster = LocalToaster.current
    var cropOutputUri by remember { mutableStateOf<Uri?>(null) }

    val cropActivityLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        when (result.resultCode) {
            android.app.Activity.RESULT_OK -> {
                cropOutputUri?.let { croppedUri ->
                    onCroppedImageReady(croppedUri)
                }
            }

            UCrop.RESULT_ERROR -> {
                val error = result.data?.let { UCrop.getError(it) }
                Logging.log(
                    "CropLauncher",
                    "crop failed: ${error?.message} | ${error?.stackTraceToString()}"
                )
                toaster.show(
                    "Failed to crop image: ${error?.message ?: "unknown error"}",
                    type = ToastType.Error
                )
            }
        }
        cropOutputUri?.toFile()?.delete()
        cropOutputUri = null
        onCleanup?.invoke()
    }

    val launchCrop: (Uri) -> Unit = { sourceUri ->
        val outputKind = resolveCropOutputKind(
            headerBytes = readCropSourceHeaderBytes(context, sourceUri),
            mimeType = runCatching { context.contentResolver.getType(sourceUri) }.getOrNull(),
            fileNameOrPath = sourceUri.lastPathSegment,
        )
        val outputFile = File(
            context.appTempFolder,
            "crop_output_${System.currentTimeMillis()}.${outputKind.extension}",
        )
        cropOutputUri = Uri.fromFile(outputFile)

        var crop = UCrop.of(sourceUri, cropOutputUri!!).withOptions(UCrop.Options().apply {
            setFreeStyleCropEnabled(freeStyleCropEnabled)
            setAllowedGestures(
                UCropActivity.SCALE, UCropActivity.ROTATE, UCropActivity.NONE
            )
            setCompressionFormat(
                if (outputKind == CropOutputKind.PNG) Bitmap.CompressFormat.PNG
                else Bitmap.CompressFormat.JPEG
            )
            setCompressionQuality(outputKind.quality)
        }).withMaxResultSize(4096, 4096)
        aspectRatio?.let { (x, y) ->
            crop = crop.withAspectRatio(x, y)
        }
        val cropIntent = crop.getIntent(context)

        cropActivityLauncher.launch(cropIntent)
    }

    return Pair(cropActivityLauncher, launchCrop)
}
