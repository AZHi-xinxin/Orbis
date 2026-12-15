package me.rerere.rikkahub.data.model

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES
import me.rerere.rikkahub.data.orbis.audioanalysis.AUDIO_OBSERVATION_KEY
import me.rerere.rikkahub.data.orbis.audioanalysis.isCallObservationAudio
import me.rerere.rikkahub.data.orbis.voice.VoiceNoteExport
import java.io.File
import java.net.URI
import java.security.MessageDigest

internal const val ORBIS_NATIVE_AUDIO_WIRE_KEY = "orbis_native_audio_wire_v1"
internal const val ORBIS_NATIVE_AUDIO_ATTACHED_NOTE = "[音频附件：已附当轮原始音频]"
internal const val ORBIS_NATIVE_AUDIO_MAX_PARTS_PER_TURN = 1
private const val ORBIS_DIRECT_WAV_PASSTHROUGH_BYTES = 256_000L
private const val NATIVE_AUDIO_CACHE_DIR = "native-audio-wire"
private const val NATIVE_AUDIO_CACHE_TTL_MS = 86_400_000L

internal fun UIMessagePart.Audio.isPreparedNativeAudioPart(): Boolean =
    (metadata?.get(ORBIS_NATIVE_AUDIO_WIRE_KEY) as? JsonPrimitive)
        ?.takeUnless { it.isString }?.booleanOrNull == true

internal sealed class PreparedNativeAudioResult {
    data class Ready(val url: String, val format: String) : PreparedNativeAudioResult()
    data class Skipped(val reason: String) : PreparedNativeAudioResult()
}

private fun UIMessage.isEligibleNativeAudioUserMessage(): Boolean =
    role == MessageRole.USER && orbisEvent == null && !isSynthetic && !orbisRecalled

/**
 * Finds ONLY the latest real user message index (never backtracks across adjacent USER messages).
 * - Single turn `[U1, A1, U2]` -> `{2}`
 * - Adjacent USER burst `[U1(voice), U2("follow-up text")]` -> `{1}` (`U1` degrades to text; never sends stale audio)
 * - In-turn tool continuation `[U1, A1, U2, A2(tool)]` -> still `{2}` (byte-stable for prompt cache)
 * - Next human turn `[U1, A1, U2, A2, U3]` -> `{4}` (`U2` automatically degrades to text)
 */
internal fun findCurrentNativeAudioUserTurnIndices(messages: List<UIMessage>): Set<Int> {
    val latestUserIndex = messages.indexOfLast { it.isEligibleNativeAudioUserMessage() }
    return if (latestUserIndex < 0) emptySet() else setOf(latestUserIndex)
}

/**
 * Projects current-turn raw audio onto the request copy without ever mutating persisted history.
 *
 * Contract aligned with StillerBrain (ST):
 * - When `nativeAudioEnabled == true`:
 *   - Only real USER messages in the latest user turn attach prepared raw audio (`mp3`/`wav`, <= 1.2 MiB),
 *     always paired with companion text/transcript so ST `_text_content()` recall/capture keeps working.
 *   - Every earlier user turn (`index !in currentTurnIndices`) degrades voice notes to transcripts (via
 *     `withVoiceNoteTranscripts`) and ordinary audio attachments to a short text placeholder so raw audio
 *     tokens never snowball across turns.
 * - When `nativeAudioEnabled == false`:
 *   - No raw audio is attached for voice notes; if `degradeOrdinaryAudioWhenDisabled == true` (non-Google
 *     OpenAI/ST routes), ordinary audio parts without observation also degrade cleanly to text placeholders.
 * - ASSISTANT / TOOL / SYSTEM audio parts are never attached as raw input.
 */
internal suspend fun projectOrbisNativeAudioForRequest(
    messages: List<UIMessage>,
    nativeAudioEnabled: Boolean,
    degradeOrdinaryAudioWhenDisabled: Boolean = false,
    address: HostUserAddress = HostUserAddress(),
    maxPartsPerTurn: Int = ORBIS_NATIVE_AUDIO_MAX_PARTS_PER_TURN,
    prepareWireAudio: suspend (UIMessagePart.Audio) -> PreparedNativeAudioResult,
): List<UIMessage> {
    if (!nativeAudioEnabled && !degradeOrdinaryAudioWhenDisabled) return messages
    val currentTurnIndices = if (nativeAudioEnabled) {
        findCurrentNativeAudioUserTurnIndices(messages)
    } else {
        emptySet()
    }
    var remainingBudget = maxPartsPerTurn.coerceAtLeast(0)

    return messages.mapIndexed { index, message ->
        if (message.role != MessageRole.USER || message.parts.none { it is UIMessagePart.Audio }) {
            return@mapIndexed message
        }
        val isCurrentTurn = nativeAudioEnabled && index in currentTurnIndices && message.isEligibleNativeAudioUserMessage()
        val projectedParts = buildList<UIMessagePart> {
            message.parts.forEach { part ->
                if (part !is UIMessagePart.Audio || part.isCallObservationAudio()) {
                    add(part)
                    return@forEach
                }

                // Compute what text/transcript/observation `withVoiceNoteTranscripts` would emit for this part.
                val companionTexts = UIMessage(role = MessageRole.USER, parts = listOf(part))
                    .withVoiceNoteTranscripts(address)
                    .parts
                    .filterIsInstance<UIMessagePart.Text>()

                if (!isCurrentTurn) {
                    if (companionTexts.isNotEmpty()) {
                        // Voice note or observed audio: let `withVoiceNoteTranscripts` handle it uniformly.
                        add(part)
                    } else if (nativeAudioEnabled || degradeOrdinaryAudioWhenDisabled) {
                        add(UIMessagePart.Text("[历史音频附件：原始音频仅在发送当轮提供，后续轮已自动退回文字占位]"))
                    } else {
                        add(part)
                    }
                    return@forEach
                }

                // Current user turn with native audio enabled: always retain companion text for ST recall/capture.
                if (companionTexts.isNotEmpty()) {
                    addAll(companionTexts)
                }

                // The model can change while independent analysis is running or before a retry.
                // Preserve that decision, including a failed/uncertain result, on the request copy.
                if (part.metadata?.containsKey(AUDIO_OBSERVATION_KEY) == true && companionTexts.isNotEmpty()) {
                    return@forEach
                }

                if (remainingBudget <= 0) {
                    if (companionTexts.isEmpty()) {
                        add(UIMessagePart.Text("[音频附件：单轮最多直传 ${maxPartsPerTurn} 段原始音频，超出部分仅保留文字占位]"))
                    } else {
                        add(UIMessagePart.Text("[原声提示：单轮最多直传 ${maxPartsPerTurn} 段原始音频，本条仅保留以上文字]"))
                    }
                    return@forEach
                }

                when (val prepared = prepareWireAudio(part)) {
                    is PreparedNativeAudioResult.Ready -> {
                        remainingBudget -= 1
                        if (companionTexts.isEmpty()) {
                            add(UIMessagePart.Text(ORBIS_NATIVE_AUDIO_ATTACHED_NOTE))
                        }
                        add(
                            UIMessagePart.Audio(
                                url = prepared.url,
                                metadata = buildJsonObject {
                                    put(ORBIS_NATIVE_AUDIO_WIRE_KEY, true)
                                    put("format", prepared.format)
                                },
                            )
                        )
                    }

                    is PreparedNativeAudioResult.Skipped -> {
                        if (companionTexts.isEmpty()) {
                            add(UIMessagePart.Text("[音频附件未附原始音频：${prepared.reason}]"))
                        } else {
                            add(UIMessagePart.Text("[原声提示：本条原始音频未随当轮发送（${prepared.reason}），仅保留以上文字]"))
                        }
                    }
                }
            }
        }
        if (projectedParts == message.parts) message else message.copy(parts = projectedParts)
    }
}

/**
 * Android host audio preparation:
 * - Restricts input strictly to canonical local files inside `filesDir/upload` or `cacheDir`.
 * - Reuses compact `mp3` (<= maxBytes) and short `wav` (<= 256 KB) with zero transcoding latency.
 * - Transcodes larger `wav` or other formats (`m4a`/`ogg`/`flac`/`aac`) to deterministic cached `.mp3`
 *   under `cacheDir/native-audio-wire/` so in-turn tool continuations and retries send byte-identical audio.
 * - Gracefully degrades to `Skipped` when missing, unsupported, or exceeding `maxBytes` (default 1.2 MiB).
 */
internal suspend fun prepareAndroidNativeWireAudio(
    context: Context,
    audio: UIMessagePart.Audio,
    maxBytes: Long = ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES,
): PreparedNativeAudioResult = withContext(Dispatchers.IO) {
    val file = resolveSafeLocalAudioFile(context, audio.url)
        ?: return@withContext PreparedNativeAudioResult.Skipped("找不到本机音频文件")
    val fileSize = file.length()
    if (fileSize <= 0L) {
        return@withContext PreparedNativeAudioResult.Skipped("音频文件为空")
    }

    val detectedFormat = sniffAudioFileFormat(file)
    if (detectedFormat == "mp3" && fileSize <= maxBytes) {
        return@withContext PreparedNativeAudioResult.Ready(file.toURI().toString(), "mp3")
    }
    if (detectedFormat == "wav" && fileSize <= minOf(ORBIS_DIRECT_WAV_PASSTHROUGH_BYTES, maxBytes)) {
        return@withContext PreparedNativeAudioResult.Ready(file.toURI().toString(), "wav")
    }

    val cacheDir = File(context.cacheDir, NATIVE_AUDIO_CACHE_DIR).apply { mkdirs() }
    val now = System.currentTimeMillis()
    cacheDir.listFiles().orEmpty()
        .filter { now - it.lastModified() > NATIVE_AUDIO_CACHE_TTL_MS }
        .forEach { runCatching { it.delete() } }

    val cacheKey = sha256Hex("${file.canonicalPath}|$fileSize|${file.lastModified()}|$maxBytes")
    val cachedMp3 = File(cacheDir, "$cacheKey.mp3")
    if (cachedMp3.isFile && cachedMp3.length() in 1L..maxBytes) {
        return@withContext PreparedNativeAudioResult.Ready(cachedMp3.toURI().toString(), "mp3")
    }

    val transcodeResult = runCatching {
        val exported = VoiceNoteExport.prepare(context, audio.url)
        try {
            val produced = exported.file
            val producedLength = produced.length()
            if (producedLength <= 0L) {
                PreparedNativeAudioResult.Skipped("音频转码后为空")
            } else if (producedLength > maxBytes) {
                PreparedNativeAudioResult.Skipped("音频体积超出当轮直传上限（${formatMb(maxBytes)}）")
            } else if (!exported.temporary) {
                PreparedNativeAudioResult.Ready(produced.toURI().toString(), "mp3")
            } else {
                val tempDest = File(cacheDir, "$cacheKey.part.${System.nanoTime()}")
                try {
                    produced.copyTo(tempDest, overwrite = true)
                    if (!tempDest.renameTo(cachedMp3)) {
                        tempDest.copyTo(cachedMp3, overwrite = true)
                        tempDest.delete()
                    }
                    PreparedNativeAudioResult.Ready(cachedMp3.toURI().toString(), "mp3")
                } finally {
                    if (tempDest.exists()) tempDest.delete()
                }
            }
        } finally {
            VoiceNoteExport.discard(context, exported)
        }
    }

    transcodeResult.getOrElse {
        // Fallback: if transcoding failed on a WAV that still fits within the wire limit, send WAV directly.
        if (detectedFormat == "wav" && fileSize <= maxBytes) {
            PreparedNativeAudioResult.Ready(file.toURI().toString(), "wav")
        } else if (fileSize > maxBytes) {
            PreparedNativeAudioResult.Skipped("音频体积超出当轮直传上限（${formatMb(maxBytes)}）")
        } else {
            PreparedNativeAudioResult.Skipped("暂不支持该音频格式转码")
        }
    }
}

private fun resolveSafeLocalAudioFile(context: Context, url: String): File? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    if (!uri.scheme.equals("file", ignoreCase = true) || !uri.authority.isNullOrEmpty()) return null
    val path = uri.path ?: return null
    val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
    val allowedRoots = listOf(
        File(context.filesDir, "upload").canonicalFile,
        context.cacheDir.canonicalFile,
    )
    if (allowedRoots.none { file.toPath().startsWith(it.toPath()) }) return null
    return file.takeIf { it.isFile }
}

private fun sniffAudioFileFormat(file: File): String? {
    val header = ByteArray(16)
    val read = runCatching {
        file.inputStream().use { it.read(header) }
    }.getOrDefault(0)
    if (read <= 0) return null
    val prefix = header.copyOf(read)
    if (prefix.size >= 12 &&
        prefix[0] == 'R'.code.toByte() && prefix[1] == 'I'.code.toByte() &&
        prefix[2] == 'F'.code.toByte() && prefix[3] == 'F'.code.toByte() &&
        prefix[8] == 'W'.code.toByte() && prefix[9] == 'A'.code.toByte() &&
        prefix[10] == 'V'.code.toByte() && prefix[11] == 'E'.code.toByte()
    ) return "wav"
    if (prefix.size >= 3 &&
        prefix[0] == 'I'.code.toByte() && prefix[1] == 'D'.code.toByte() && prefix[2] == '3'.code.toByte()
    ) return "mp3"
    if (prefix.size >= 2 &&
        (prefix[0].toInt() and 0xFF) == 0xFF &&
        (prefix[1].toInt() and 0xE0) == 0xE0 &&
        (prefix[1].toInt() and 0x06) != 0x00
    ) return "mp3"
    return when (file.extension.lowercase()) {
        "mp3" -> "mp3"
        "wav" -> "wav"
        else -> null
    }
}

private fun sha256Hex(input: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(input.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xFF) }

private fun formatMb(bytes: Long): String =
    String.format(java.util.Locale.US, "%.1f MiB", bytes.toDouble() / (1024.0 * 1024.0))
