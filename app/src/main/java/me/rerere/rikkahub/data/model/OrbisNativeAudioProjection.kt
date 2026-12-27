package me.rerere.rikkahub.data.model

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES
import me.rerere.rikkahub.data.orbis.audioanalysis.AUDIO_OBSERVATION_KEY
import me.rerere.rikkahub.data.orbis.audioanalysis.isCallObservationAudio
import me.rerere.rikkahub.data.orbis.audioanalysis.isOwnedCallAudioTurn
import me.rerere.rikkahub.data.orbis.voice.VoiceNoteExport
import me.rerere.rikkahub.data.orbis.voice.VoiceNoteMp3Encoder
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

internal const val ORBIS_NATIVE_AUDIO_WIRE_KEY = "orbis_native_audio_wire_v1"
internal const val ORBIS_CALL_NATIVE_AUDIO_KEY = "orbis_call_native_audio_v1"
internal const val ORBIS_NATIVE_AUDIO_ATTACHED_NOTE = "[音频附件：已附当轮原始音频]"
internal const val ORBIS_NATIVE_AUDIO_MAX_PARTS_PER_TURN = 1
internal const val ORBIS_NATIVE_AUDIO_MAX_STITCHED_CLIPS = 4
internal const val ORBIS_NATIVE_AUDIO_MAX_STITCHED_DURATION_MS = 60_000L
internal const val ORBIS_NATIVE_AUDIO_STITCH_GAP_MS = 300
private const val ORBIS_STITCH_TARGET_SAMPLE_RATE = 16_000
private const val ORBIS_DEFAULT_UNKNOWN_CLIP_DURATION_MS = 15_000L
private const val ORBIS_DIRECT_WAV_PASSTHROUGH_BYTES = 256_000L
private const val NATIVE_AUDIO_CACHE_DIR = "native-audio-wire"
private const val NATIVE_AUDIO_CACHE_TTL_MS = 86_400_000L
internal const val CALL_NATIVE_AUDIO_DIR = "call-native-audio"
internal const val CALL_NATIVE_AUDIO_WIRE_CACHE_DIR = "call-native-audio-wire"
internal const val CALL_NATIVE_AUDIO_TTL_MS = 600_000L

internal fun UIMessagePart.Audio.isPreparedNativeAudioPart(): Boolean =
    (metadata?.get(ORBIS_NATIVE_AUDIO_WIRE_KEY) as? JsonPrimitive)
        ?.takeUnless { it.isString }?.booleanOrNull == true

internal fun UIMessagePart.Audio.isCallNativeAudio(): Boolean =
    (metadata?.get(ORBIS_CALL_NATIVE_AUDIO_KEY) as? JsonPrimitive)
        ?.takeUnless { it.isString }?.booleanOrNull == true

internal fun UIMessagePart.Audio.callNativeAudioCallId(): String? =
    (metadata?.get("call_id") as? JsonPrimitive)
        ?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

internal fun UIMessagePart.Audio.voiceNoteDurationMsOrNull(): Long? {
    val direct = (metadata?.get("duration_ms") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0L }
    if (direct != null) return direct
    val nested = runCatching {
        metadata?.get("orbis_voice_note")?.jsonObject?.get("durationMs") as? JsonPrimitive
    }.getOrNull()?.longOrNull?.takeIf { it > 0L }
    return nested
}

internal sealed class PreparedNativeAudioResult {
    data class Ready(
        val url: String,
        val format: String,
        val includedClipCount: Int = 1,
    ) : PreparedNativeAudioResult()

    data class Skipped(val reason: String) : PreparedNativeAudioResult()
}

private fun UIMessage.isEligibleNativeAudioUserMessage(): Boolean =
    role == MessageRole.USER && orbisEvent == null && !isSynthetic && !orbisRecalled

/**
 * Selects the ordered prefix of current-turn audio parts eligible for single-block MP3 stitching.
 * Always keeps the first clip; appends subsequent clips up to [maxClips] while cumulative duration
 * stays within [maxTotalDurationMs].
 */
internal fun selectStitchedNativeAudioIndices(
    audios: List<UIMessagePart.Audio>,
    maxClips: Int = ORBIS_NATIVE_AUDIO_MAX_STITCHED_CLIPS,
    maxTotalDurationMs: Long = ORBIS_NATIVE_AUDIO_MAX_STITCHED_DURATION_MS,
): List<Int> {
    if (audios.isEmpty() || maxClips <= 0) return emptyList()
    val selected = mutableListOf(0)
    var totalMs = audios[0].voiceNoteDurationMsOrNull() ?: ORBIS_DEFAULT_UNKNOWN_CLIP_DURATION_MS
    val cap = minOf(audios.size, maxClips)
    for (i in 1 until cap) {
        val dur = audios[i].voiceNoteDurationMsOrNull() ?: ORBIS_DEFAULT_UNKNOWN_CLIP_DURATION_MS
        if (totalMs + dur <= maxTotalDurationMs) {
            selected += i
            totalMs += dur
        } else {
            break
        }
    }
    return selected
}

/**
 * Finds ONLY the active current-turn real user message index (never backtracks across adjacent
 * USER messages or across an intervening non-human event/sentinel wake).
 * - Single turn `[U1, A1, U2]` -> `{2}`
 * - Adjacent USER burst `[U1(voice), U2("follow-up text")]` -> `{1}` (`U1` degrades to text; never sends stale audio)
 * - In-turn tool continuation `[U1, A1, U2, A2(tool)]` -> still `{2}` (byte-stable for prompt cache)
 * - Intervening sentinel/event wake `[U1(voice), A1, sentinelEvent]` -> `emptySet()` (`U1` degrades cleanly to text)
 * - Next human turn `[U1, A1, U2, A2, U3]` -> `{4}` (`U2` automatically degrades to text)
 */
internal fun findCurrentNativeAudioUserTurnIndices(messages: List<UIMessage>): Set<Int> {
    val latestUserIndex = messages.indexOfLast {
        it.role == MessageRole.USER && (!it.isSynthetic || it.orbisEvent != null) && !it.orbisRecalled
    }
    if (latestUserIndex < 0) return emptySet()
    return if (messages[latestUserIndex].isEligibleNativeAudioUserMessage()) {
        setOf(latestUserIndex)
    } else {
        emptySet()
    }
}

/**
 * Projects current-turn raw audio onto the request copy without ever mutating persisted history.
 *
 * Contract aligned with StillerBrain (ST 1.0.12):
 * - Wire cardinality is ALWAYS <= 1 `input_audio` part per latest user message (ST rejects >=2 with 400
 *   `multiple_input_audio_parts`) and <= 1.2 MiB decoded bytes (`1_258_291 B`), paired with non-empty text.
 * - When `nativeAudioEnabled == true` and a user sends 2..4 short voice notes in one turn (total <= 60s)
 *   with [prepareCombinedWireAudio] supplied, Orbis stitches them in order into ONE compliant MP3 block
 *   while retaining every clip's individual companion `[语音条转写]` text.
 * - When `callNativeAudioEnabled == true`, a live voice/video call utterance carrying `isCallNativeAudio()`
 *   attaches raw audio ONLY on the current turn and strips it silently on every subsequent turn.
 * - ASSISTANT / TOOL / SYSTEM audio parts are never attached as raw input.
 */
internal suspend fun projectOrbisNativeAudioForRequest(
    messages: List<UIMessage>,
    nativeAudioEnabled: Boolean,
    degradeOrdinaryAudioWhenDisabled: Boolean = false,
    address: HostUserAddress = HostUserAddress(),
    maxPartsPerTurn: Int = ORBIS_NATIVE_AUDIO_MAX_PARTS_PER_TURN,
    callNativeAudioEnabled: Boolean = false,
    maxStitchedClips: Int = ORBIS_NATIVE_AUDIO_MAX_STITCHED_CLIPS,
    maxStitchedDurationMs: Long = ORBIS_NATIVE_AUDIO_MAX_STITCHED_DURATION_MS,
    isCallNativeAudioPermitted: ((UIMessage, String) -> Boolean)? = null,
    prepareCombinedWireAudio: (suspend (List<UIMessagePart.Audio>) -> PreparedNativeAudioResult)? = null,
    prepareWireAudio: suspend (UIMessagePart.Audio) -> PreparedNativeAudioResult,
): List<UIMessage> {
    val hasCallNativeAudio = messages.any { msg ->
        msg.role == MessageRole.USER && msg.parts.any { it is UIMessagePart.Audio && it.isCallNativeAudio() }
    }
    if (!nativeAudioEnabled && !callNativeAudioEnabled && !degradeOrdinaryAudioWhenDisabled && !hasCallNativeAudio) return messages
    val currentTurnIndices = if (nativeAudioEnabled || callNativeAudioEnabled) {
        findCurrentNativeAudioUserTurnIndices(messages)
    } else {
        emptySet()
    }
    var remainingBudget = maxPartsPerTurn.coerceAtLeast(0)

    return messages.mapIndexed { index, message ->
        if (message.role != MessageRole.USER || message.parts.none { it is UIMessagePart.Audio }) {
            return@mapIndexed message
        }
        val isCurrentTurn = index in currentTurnIndices && message.isEligibleNativeAudioUserMessage()

        // Multi-clip current-turn stitching path (#28): keeps 1 wire input_audio block for ST compatibility
        // while preserving every voice note's companion transcript text in original order.
        val stitchEligibleEntries = if (isCurrentTurn && nativeAudioEnabled && prepareCombinedWireAudio != null && remainingBudget > 0) {
            message.parts.mapIndexedNotNull { partIndex, part ->
                if (part !is UIMessagePart.Audio) return@mapIndexedNotNull null
                if (part.isCallObservationAudio() || part.isCallNativeAudio()) return@mapIndexedNotNull null
                val companion = UIMessage(role = MessageRole.USER, parts = listOf(part))
                    .withVoiceNoteTranscripts(address).parts.filterIsInstance<UIMessagePart.Text>()
                if (part.metadata?.containsKey(AUDIO_OBSERVATION_KEY) == true && companion.isNotEmpty()) {
                    null
                } else {
                    partIndex to part
                }
            }
        } else {
            emptyList()
        }
        val stitchCandidateIndices = if (stitchEligibleEntries.size >= 2) {
            selectStitchedNativeAudioIndices(
                stitchEligibleEntries.map { it.second },
                maxStitchedClips,
                maxStitchedDurationMs,
            )
        } else {
            emptyList()
        }
        var stitchedReady: PreparedNativeAudioResult.Ready? = null
        var stitchedIncludedPartIndices: Set<Int> = emptySet()
        var stitchedSkippedReason: String? = null
        if (stitchCandidateIndices.size >= 2 && prepareCombinedWireAudio != null) {
            val candidateEntries = stitchCandidateIndices.map { stitchEligibleEntries[it] }
            val candidates = candidateEntries.map { it.second }
            when (val combined = prepareCombinedWireAudio(candidates)) {
                is PreparedNativeAudioResult.Ready -> {
                    val count = combined.includedClipCount.coerceIn(1, candidates.size)
                    stitchedReady = combined.copy(includedClipCount = count)
                    stitchedIncludedPartIndices = candidateEntries.take(count).map { it.first }.toSet()
                    remainingBudget -= 1
                }
                is PreparedNativeAudioResult.Skipped -> {
                    stitchedSkippedReason = combined.reason
                }
            }
        }

        val projectedParts = buildList<UIMessagePart> {
            var stitchedAudioEmitted = false
            var stitchedIncludedSeen = 0
            message.parts.forEachIndexed { partIndex, part ->
                if (part !is UIMessagePart.Audio || part.isCallObservationAudio()) {
                    add(part)
                    return@forEachIndexed
                }

                // Live voice/video call utterance raw audio (#19): current-turn only, strictly requires
                // owned call-turn message, matching call_id, and live call permission; otherwise silent strip.
                if (part.isCallNativeAudio()) {
                    val partCallId = part.callNativeAudioCallId()
                    val permitted = isCurrentTurn &&
                        callNativeAudioEnabled &&
                        message.isOwnedCallAudioTurn() &&
                        partCallId != null &&
                        partCallId == message.orbisVoiceCallId &&
                        (isCallNativeAudioPermitted?.invoke(message, partCallId) != false)
                    if (!permitted || remainingBudget <= 0) {
                        return@forEachIndexed
                    }
                    when (val prepared = prepareWireAudio(part)) {
                        is PreparedNativeAudioResult.Ready -> {
                            remainingBudget -= 1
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
                        is PreparedNativeAudioResult.Skipped -> Unit
                    }
                    return@forEachIndexed
                }

                // Compute what text/transcript/observation `withVoiceNoteTranscripts` would emit for this part.
                val companionTexts = UIMessage(role = MessageRole.USER, parts = listOf(part))
                    .withVoiceNoteTranscripts(address)
                    .parts
                    .filterIsInstance<UIMessagePart.Text>()

                if (!isCurrentTurn || !nativeAudioEnabled) {
                    if (companionTexts.isNotEmpty()) {
                        // Voice note or observed audio: let `withVoiceNoteTranscripts` handle it uniformly.
                        add(part)
                    } else if (nativeAudioEnabled || degradeOrdinaryAudioWhenDisabled) {
                        add(UIMessagePart.Text("[历史音频附件：原始音频仅在发送当轮提供，后续轮已自动退回文字占位]"))
                    } else {
                        add(part)
                    }
                    return@forEachIndexed
                }

                // Current user turn with native audio enabled: always retain companion text for ST recall/capture.
                if (companionTexts.isNotEmpty()) {
                    addAll(companionTexts)
                }

                // The model can change while independent analysis is running or before a retry.
                // Preserve that decision, including a failed/uncertain result, on the request copy.
                if (part.metadata?.containsKey(AUDIO_OBSERVATION_KEY) == true && companionTexts.isNotEmpty()) {
                    return@forEachIndexed
                }

                // If this clip was stitched into the single combined current-turn wire audio:
                val readyCombined = stitchedReady
                if (readyCombined != null) {
                    if (partIndex in stitchedIncludedPartIndices) {
                        stitchedIncludedSeen++
                        if (stitchedIncludedSeen == readyCombined.includedClipCount && !stitchedAudioEmitted) {
                            stitchedAudioEmitted = true
                            if (readyCombined.includedClipCount >= 2) {
                                add(
                                    UIMessagePart.Text(
                                        "[原声提示：已将本轮前 ${readyCombined.includedClipCount} 条语音按顺序合成为一段原始音频随转写一同直传]"
                                    )
                                )
                            } else if (companionTexts.isEmpty()) {
                                add(UIMessagePart.Text(ORBIS_NATIVE_AUDIO_ATTACHED_NOTE))
                            }
                            add(
                                UIMessagePart.Audio(
                                    url = readyCombined.url,
                                    metadata = buildJsonObject {
                                        put(ORBIS_NATIVE_AUDIO_WIRE_KEY, true)
                                        put("format", readyCombined.format)
                                    },
                                )
                            )
                        }
                    } else {
                        val limitNote = "最多 $maxStitchedClips 段、总计 ${maxStitchedDurationMs / 1000} 秒，单段 ≤ ${formatMb(ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES)}"
                        if (companionTexts.isEmpty()) {
                            add(UIMessagePart.Text("[音频附件：超出单轮原声直传上限（$limitNote），本条仅保留文字占位]"))
                        } else {
                            add(UIMessagePart.Text("[原声提示：超出单轮原声直传上限（$limitNote），本条仅保留以上文字]"))
                        }
                    }
                    return@forEachIndexed
                }

                if (remainingBudget <= 0) {
                    if (companionTexts.isEmpty()) {
                        add(UIMessagePart.Text("[音频附件：单轮最多直传 ${maxPartsPerTurn} 段原始音频，超出部分仅保留文字占位]"))
                    } else {
                        add(UIMessagePart.Text("[原声提示：单轮最多直传 ${maxPartsPerTurn} 段原始音频，本条仅保留以上文字]"))
                    }
                    return@forEachIndexed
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
                        val reason = stitchedSkippedReason ?: prepared.reason
                        if (companionTexts.isEmpty()) {
                            add(UIMessagePart.Text("[音频附件未附原始音频：$reason]"))
                        } else {
                            add(UIMessagePart.Text("[原声提示：本条原始音频未随当轮发送（$reason），仅保留以上文字]"))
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

    val isCallAudio = audio.isCallNativeAudio()
    val cacheDir = File(context.cacheDir, if (isCallAudio) CALL_NATIVE_AUDIO_WIRE_CACHE_DIR else NATIVE_AUDIO_CACHE_DIR).apply { mkdirs() }
    pruneAudioCacheDir(cacheDir, ttlMs = if (isCallAudio) CALL_NATIVE_AUDIO_TTL_MS else NATIVE_AUDIO_CACHE_TTL_MS)

    val cacheKey = sha256Hex("${file.canonicalPath}|$fileSize|${file.lastModified()}|$maxBytes|call=$isCallAudio")
    val cachedMp3 = File(cacheDir, "$cacheKey.mp3")
    if (cachedMp3.isFile && cachedMp3.length() in 1L..maxBytes) {
        return@withContext PreparedNativeAudioResult.Ready(cachedMp3.toURI().toString(), "mp3")
    }

    // Fast pure-JVM WAV -> 16kHz mono MP3 path (handles call-native-audio in cacheDir too,
    // since VoiceNoteExport restricts to filesDir/upload).
    if (detectedFormat == "wav") {
        val wavEncoded = runCatching {
            val tempDest = File(cacheDir, "$cacheKey.part.${System.nanoTime()}")
            try {
                stitchLocalAudioFilesToMp3WithBudget(
                    files = listOf(file),
                    outputFile = tempDest,
                    maxTotalDurationMs = Long.MAX_VALUE,
                )
                val len = tempDest.length()
                if (len in 1L..maxBytes) {
                    moveAtomically(tempDest, cachedMp3)
                    PreparedNativeAudioResult.Ready(cachedMp3.toURI().toString(), "mp3")
                } else if (len > maxBytes) {
                    PreparedNativeAudioResult.Skipped("音频体积超出当轮直传上限（${formatMb(maxBytes)}）")
                } else {
                    null
                }
            } finally {
                if (tempDest.exists()) tempDest.delete()
            }
        }.getOrNull()
        if (wavEncoded != null) return@withContext wavEncoded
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
                    moveAtomically(tempDest, cachedMp3)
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
        if (detectedFormat == "wav" && fileSize <= maxBytes) {
            PreparedNativeAudioResult.Ready(file.toURI().toString(), "wav")
        } else if (fileSize > maxBytes) {
            PreparedNativeAudioResult.Skipped("音频体积超出当轮直传上限（${formatMb(maxBytes)}）")
        } else {
            PreparedNativeAudioResult.Skipped("暂不支持该音频格式转码")
        }
    }
}

/**
 * Stitches 2..N current-turn short voice clips in order into ONE deterministic cached 16 kHz mono MP3
 * (<= [maxBytes], default 1.2 MiB) separated by 300ms silence so ST 1.0.12 never rejects with
 * `400 multiple_input_audio_parts`. Automatically shrinks clip count if final encoded bytes exceed [maxBytes].
 */
internal suspend fun prepareAndroidCombinedNativeWireAudio(
    context: Context,
    audios: List<UIMessagePart.Audio>,
    maxBytes: Long = ORBIS_DEFAULT_WIRE_AUDIO_MAX_BYTES,
    maxTotalDurationMs: Long = ORBIS_NATIVE_AUDIO_MAX_STITCHED_DURATION_MS,
): PreparedNativeAudioResult = withContext(Dispatchers.IO) {
    if (audios.isEmpty()) return@withContext PreparedNativeAudioResult.Skipped("没有可拼接的音频")
    if (audios.size == 1) return@withContext prepareAndroidNativeWireAudio(context, audios.single(), maxBytes)

    val resolvedFiles = buildList<File> {
        for (audio in audios) {
            val f = resolveSafeLocalAudioFile(context, audio.url) ?: break
            add(f)
        }
    }
    if (resolvedFiles.size < 2) {
        return@withContext prepareAndroidNativeWireAudio(context, audios.first(), maxBytes)
    }

    val cacheDir = File(context.cacheDir, NATIVE_AUDIO_CACHE_DIR).apply { mkdirs() }
    pruneAudioCacheDir(cacheDir, ttlMs = NATIVE_AUDIO_CACHE_TTL_MS)

    // Try full prefix first; actual decoded duration (+300ms gaps) strictly enforces maxTotalDurationMs,
    // empty clips stop prefix growth, and size > maxBytes shrinks count until compliant.
    for (count in resolvedFiles.size downTo 2) {
        currentCoroutineContext().ensureActive()
        val subset = resolvedFiles.take(count)
        val keyMaterial = subset.joinToString("||") { "${it.canonicalPath}|${it.length()}|${it.lastModified()}" } +
            "|stitched_v2|$maxBytes|$maxTotalDurationMs"
        val cacheKey = sha256Hex(keyMaterial)
        val cachedMp3 = File(cacheDir, "$cacheKey.mp3")
        val cachedCountFile = File(cacheDir, "$cacheKey.count")
        if (cachedMp3.isFile && cachedMp3.length() in 1L..maxBytes && cachedCountFile.isFile) {
            val cachedCount = runCatching { cachedCountFile.readText().trim().toInt() }.getOrNull()
            if (cachedCount != null && cachedCount in 1..count) {
                return@withContext PreparedNativeAudioResult.Ready(
                    url = cachedMp3.toURI().toString(),
                    format = "mp3",
                    includedClipCount = cachedCount,
                )
            }
        }
        val tempDest = File(cacheDir, "$cacheKey.part.${System.nanoTime()}")
        try {
            val stitched = runCatching {
                stitchLocalAudioFilesToMp3WithBudget(
                    files = subset,
                    outputFile = tempDest,
                    maxTotalDurationMs = maxTotalDurationMs,
                    decodeFallback = { f -> decodeAudioFileWithAndroidMediaCodec(f) },
                )
            }.getOrNull()
            if (stitched != null && tempDest.length() in 1L..maxBytes) {
                moveAtomically(tempDest, cachedMp3)
                runCatching { cachedCountFile.writeText(stitched.includedClipCount.toString()) }
                return@withContext PreparedNativeAudioResult.Ready(
                    url = cachedMp3.toURI().toString(),
                    format = "mp3",
                    includedClipCount = stitched.includedClipCount,
                )
            }
        } finally {
            if (tempDest.exists()) tempDest.delete()
        }
    }

    // Fallback to single first clip if even 2 stitched clips exceed maxBytes or cannot decode.
    prepareAndroidNativeWireAudio(context, audios.first(), maxBytes)
}

internal data class DecodedMonoPcm16(val samples: ShortArray, val sampleRate: Int)

internal data class StitchedAudioResult(
    val includedClipCount: Int,
    val totalDurationMs: Long,
)

/**
 * Pure JVM + pluggable fallback stitcher: decodes contiguous prefix clips, resamples to 16 kHz mono,
 * inserts [gapMs] silence between clips, enforces actual decoded sample duration <= [maxTotalDurationMs]
 * (stopping prefix before exceeding the budget even when metadata duration is missing), never counts
 * empty/0-sample clips as included, and encodes MP3.
 */
internal fun stitchLocalAudioFilesToMp3WithBudget(
    files: List<File>,
    outputFile: File,
    gapMs: Int = ORBIS_NATIVE_AUDIO_STITCH_GAP_MS,
    maxTotalDurationMs: Long = ORBIS_NATIVE_AUDIO_MAX_STITCHED_DURATION_MS,
    decodeFallback: ((File) -> DecodedMonoPcm16?)? = null,
): StitchedAudioResult {
    require(files.isNotEmpty()) { "no_audio_files" }
    val gapSamples = ShortArray((ORBIS_STITCH_TARGET_SAMPLE_RATE * gapMs) / 1000)
    val maxTotalSamples = if (maxTotalDurationMs == Long.MAX_VALUE) {
        Long.MAX_VALUE
    } else {
        (maxTotalDurationMs.coerceAtLeast(0L) * ORBIS_STITCH_TARGET_SAMPLE_RATE) / 1000L
    }
    var includedCount = 0
    var writtenSamples = 0L
    outputFile.outputStream().use { out ->
        VoiceNoteMp3Encoder(ORBIS_STITCH_TARGET_SAMPLE_RATE, 1, out).use { encoder ->
            for (index in files.indices) {
                val file = files[index]
                val decoded = decodePcm16WavToMono(file)
                    ?: decodeFallback?.invoke(file)
                if (decoded == null || decoded.samples.isEmpty()) {
                    if (index == 0) error("empty_or_unsupported_first_audio_clip")
                    break
                }
                val resampled = resampleMonoPcm16(decoded.samples, decoded.sampleRate, ORBIS_STITCH_TARGET_SAMPLE_RATE)
                if (resampled.isEmpty()) {
                    if (index == 0) error("empty_resampled_first_audio_clip")
                    break
                }
                if (includedCount > 0) {
                    val projectedSamples = writtenSamples + gapSamples.size.toLong() + resampled.size.toLong()
                    if (projectedSamples > maxTotalSamples) {
                        break
                    }
                    if (gapSamples.isNotEmpty()) {
                        encoder.write(gapSamples)
                        writtenSamples += gapSamples.size.toLong()
                    }
                }
                encoder.write(resampled)
                writtenSamples += resampled.size.toLong()
                includedCount++
            }
            check(includedCount > 0) { "empty_stitched_audio" }
            encoder.finish()
        }
    }
    val totalDurationMs = (writtenSamples * 1000L) / ORBIS_STITCH_TARGET_SAMPLE_RATE
    return StitchedAudioResult(includedClipCount = includedCount, totalDurationMs = totalDurationMs)
}

/** Convenience wrapper preserving existing signature while enforcing decoded sample budget. */
internal fun stitchLocalAudioFilesToMp3(
    files: List<File>,
    outputFile: File,
    gapMs: Int = ORBIS_NATIVE_AUDIO_STITCH_GAP_MS,
    maxTotalDurationMs: Long = ORBIS_NATIVE_AUDIO_MAX_STITCHED_DURATION_MS,
    decodeFallback: ((File) -> DecodedMonoPcm16?)? = null,
): StitchedAudioResult = stitchLocalAudioFilesToMp3WithBudget(
    files = files,
    outputFile = outputFile,
    gapMs = gapMs,
    maxTotalDurationMs = maxTotalDurationMs,
    decodeFallback = decodeFallback,
)

/** Pure JVM RIFF/WAVE PCM16 decoder (mono or stereo -> mono). Returns null for non-WAV or non-PCM16. */
internal fun decodePcm16WavToMono(file: File): DecodedMonoPcm16? {
    val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
    if (bytes.size < 44) return null
    if (bytes[0] != 'R'.code.toByte() || bytes[1] != 'I'.code.toByte() ||
        bytes[2] != 'F'.code.toByte() || bytes[3] != 'F'.code.toByte() ||
        bytes[8] != 'W'.code.toByte() || bytes[9] != 'A'.code.toByte() ||
        bytes[10] != 'V'.code.toByte() || bytes[11] != 'E'.code.toByte()
    ) return null
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    var pos = 12
    var audioFormat = 0
    var channels = 0
    var sampleRate = 0
    var bitsPerSample = 0
    var dataOffset = -1
    var dataSize = 0
    while (pos + 8 <= bytes.size) {
        val id0 = bytes[pos].toInt().toChar()
        val id1 = bytes[pos + 1].toInt().toChar()
        val id2 = bytes[pos + 2].toInt().toChar()
        val id3 = bytes[pos + 3].toInt().toChar()
        val chunkId = "$id0$id1$id2$id3"
        val chunkSize = buf.getInt(pos + 4).coerceAtLeast(0)
        val chunkStart = pos + 8
        if (chunkStart + chunkSize > bytes.size) break
        when (chunkId) {
            "fmt " -> if (chunkSize >= 16) {
                audioFormat = buf.getShort(chunkStart).toInt() and 0xFFFF
                channels = buf.getShort(chunkStart + 2).toInt() and 0xFFFF
                sampleRate = buf.getInt(chunkStart + 4)
                bitsPerSample = buf.getShort(chunkStart + 14).toInt() and 0xFFFF
            }
            "data" -> {
                dataOffset = chunkStart
                dataSize = chunkSize
            }
        }
        pos = chunkStart + chunkSize + (chunkSize and 1)
    }
    if (audioFormat != 1 || bitsPerSample != 16 || channels !in 1..2 || sampleRate !in 8_000..96_000 || dataOffset < 0) {
        return null
    }
    val frameBytes = channels * 2
    val frameCount = dataSize / frameBytes
    if (frameCount <= 0) return DecodedMonoPcm16(ShortArray(0), sampleRate)
    val mono = ShortArray(frameCount)
    var offset = dataOffset
    for (i in 0 until frameCount) {
        mono[i] = if (channels == 1) {
            buf.getShort(offset)
        } else {
            val left = buf.getShort(offset).toInt()
            val right = buf.getShort(offset + 2).toInt()
            ((left + right) / 2).toShort()
        }
        offset += frameBytes
    }
    return DecodedMonoPcm16(mono, sampleRate)
}

internal fun resampleMonoPcm16(samples: ShortArray, fromRate: Int, toRate: Int): ShortArray {
    if (samples.isEmpty() || fromRate == toRate) return samples
    val ratio = fromRate.toDouble() / toRate.toDouble()
    val outLen = (samples.size / ratio).toInt().coerceAtLeast(1)
    val out = ShortArray(outLen)
    val lastIdx = samples.lastIndex
    for (i in 0 until outLen) {
        val srcPos = i * ratio
        val idx0 = srcPos.toInt().coerceIn(0, lastIdx)
        val idx1 = (idx0 + 1).coerceAtMost(lastIdx)
        val frac = srcPos - idx0
        val v = samples[idx0] * (1.0 - frac) + samples[idx1] * frac
        out[i] = v.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
    return out
}

private fun decodeAudioFileWithAndroidMediaCodec(file: File): DecodedMonoPcm16? {
    val extractor = MediaExtractor()
    var decoder: MediaCodec? = null
    return try {
        extractor.setDataSource(file.path)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: return null
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else AudioFormat.ENCODING_PCM_16BIT

        val outSamples = ArrayList<Short>()
        val maxSamples = 96_000 * 75 // Safety cap (~75s at 96kHz)

        fun absorb(buffer: ByteBuffer) {
            buffer.order(ByteOrder.LITTLE_ENDIAN)
            val sampleBytes = when (encoding) {
                AudioFormat.ENCODING_PCM_16BIT -> 2
                AudioFormat.ENCODING_PCM_FLOAT -> 4
                AudioFormat.ENCODING_PCM_8BIT -> 1
                else -> return
            }
            val frameBytes = channels * sampleBytes
            while (buffer.remaining() >= frameBytes && outSamples.size < maxSamples) {
                var sum = 0L
                for (c in 0 until channels) {
                    val s = when (encoding) {
                        AudioFormat.ENCODING_PCM_FLOAT -> (buffer.float.coerceIn(-1f, 1f) * 32767).toInt()
                        AudioFormat.ENCODING_PCM_8BIT -> ((buffer.get().toInt() and 0xFF) - 128) shl 8
                        else -> buffer.short.toInt()
                    }
                    sum += s
                }
                outSamples.add((sum / channels).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
            }
        }

        if (mime == "audio/raw") {
            val buf = ByteBuffer.allocate(256 * 1024)
            while (outSamples.size < maxSamples) {
                buf.clear()
                val size = extractor.readSampleData(buf, 0)
                if (size < 0) break
                buf.position(0); buf.limit(size)
                absorb(buf)
                extractor.advance()
            }
        } else {
            val codec = MediaCodec.createDecoderByType(mime).also { decoder = it }
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputEnded = false
            var outputEnded = false
            while (!outputEnded && outSamples.size < maxSamples) {
                if (!inputEnded) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        val size = extractor.readSampleData(inBuf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    encoding = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    } else AudioFormat.ENCODING_PCM_16BIT
                } else if (outIdx >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val outBuf = codec.getOutputBuffer(outIdx)!!
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            absorb(outBuf)
                        }
                        outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    } finally {
                        codec.releaseOutputBuffer(outIdx, false)
                    }
                }
            }
        }
        val arr = ShortArray(outSamples.size) { outSamples[it] }
        DecodedMonoPcm16(arr, rate)
    } catch (_: Throwable) {
        null
    } finally {
        decoder?.let { runCatching { it.stop() }; runCatching { it.release() } }
        runCatching { extractor.release() }
    }
}

private fun pruneAudioCacheDir(cacheDir: File, ttlMs: Long, nowMs: Long = System.currentTimeMillis(), deleteAll: Boolean = false): Int {
    var removed = 0
    cacheDir.listFiles().orEmpty().forEach { file ->
        if (!file.isFile) return@forEach
        val expired = deleteAll || file.lastModified() > nowMs + 60_000L || nowMs - file.lastModified() >= ttlMs
        if (expired && runCatching { file.delete() }.getOrDefault(false)) {
            removed++
        }
    }
    return removed
}

/** Sweeps BOTH transient call WAVs and derived call wire MP3s under the shared 10-minute TTL (or deletes all on call end). */
internal fun cleanupCallNativeAudioCache(
    context: Context,
    nowMs: Long = System.currentTimeMillis(),
    deleteAll: Boolean = false,
): Int {
    val wavDir = File(context.cacheDir, CALL_NATIVE_AUDIO_DIR)
    val wireDir = File(context.cacheDir, CALL_NATIVE_AUDIO_WIRE_CACHE_DIR)
    var removed = 0
    if (wavDir.isDirectory) removed += pruneAudioCacheDir(wavDir, CALL_NATIVE_AUDIO_TTL_MS, nowMs, deleteAll)
    if (wireDir.isDirectory) removed += pruneAudioCacheDir(wireDir, CALL_NATIVE_AUDIO_TTL_MS, nowMs, deleteAll)
    return removed
}

/**
 * Returns the remaining delay (ms) until the earliest unexpired transient call audio file reaches
 * [CALL_NATIVE_AUDIO_TTL_MS], or `null` when both call audio cache directories are empty.
 */
internal fun nextCallNativeAudioExpiryDelayMs(
    context: Context,
    nowMs: Long = System.currentTimeMillis(),
): Long? {
    val dirs = listOf(
        File(context.cacheDir, CALL_NATIVE_AUDIO_DIR),
        File(context.cacheDir, CALL_NATIVE_AUDIO_WIRE_CACHE_DIR),
    )
    var earliestModified: Long? = null
    dirs.forEach { dir ->
        if (!dir.isDirectory) return@forEach
        dir.listFiles().orEmpty().forEach { file ->
            if (!file.isFile) return@forEach
            val modified = file.lastModified()
            if (earliestModified == null || modified < earliestModified!!) {
                earliestModified = modified
            }
        }
    }
    val oldest = earliestModified ?: return null
    val expiresAt = oldest + CALL_NATIVE_AUDIO_TTL_MS
    return (expiresAt - nowMs).coerceAtLeast(1_000L)
}

private fun moveAtomically(tempDest: File, target: File) {
    if (!tempDest.renameTo(target)) {
        tempDest.copyTo(target, overwrite = true)
        tempDest.delete()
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
