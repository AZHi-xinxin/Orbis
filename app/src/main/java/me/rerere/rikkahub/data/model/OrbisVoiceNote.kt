package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkahub.data.ai.hostToolFailure
import me.rerere.rikkahub.data.orbis.audioanalysis.isOwnedCallAudioTurn
import me.rerere.rikkahub.data.orbis.audioanalysis.isCallObservationAudio
import me.rerere.rikkahub.data.orbis.audioanalysis.callObservationNote
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID
import kotlin.uuid.Uuid

private const val VOICE_NOTE_KEY = "orbis_voice_note"
private const val VOICE_NOTE_FINISH_TURN_KEY = "finish_turn"
private const val VOICE_NOTE_CLOSING_PREVIEW_MAX_CHARS = 200
private val VOICE_NOTE_TOOL_NAMES = setOf("orbis_voice_note", "orbis_send_audio")
const val ORBIS_VOICE_NOTE_MAX_TEXT_CHARS = 2000
fun UIMessagePart.Audio.isOrbisVoiceNote() = (metadata?.get(VOICE_NOTE_KEY) as? JsonPrimitive)
    ?.takeUnless { it.isString }?.booleanOrNull == true
fun UIMessagePart.Audio.voiceNoteTranscript() = (metadata?.get("transcript") as? JsonPrimitive)
    ?.takeIf { it.isString }?.contentOrNull?.take(32_000).orEmpty()
fun UIMessagePart.Audio.voiceNoteDurationMs() = (metadata?.get("duration_ms") as? JsonPrimitive)
    ?.takeUnless { it.isString }?.longOrNull?.takeIf { it in 0..86_400_000L } ?: 0L
fun UIMessagePart.Audio.voiceNoteId(): String? = (metadata?.get("voice_note_id") as? JsonPrimitive)
    ?.takeIf { it.isString }?.contentOrNull?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,128}")) }
fun UIMessagePart.Audio.voiceNotePlayed(): Boolean = (metadata?.get("voice_note_played") as? JsonPrimitive)
    ?.takeUnless { it.isString }?.booleanOrNull == true
fun UIMessagePart.Audio.voiceNoteFinishedTurn(): Boolean = (metadata?.get(VOICE_NOTE_FINISH_TURN_KEY) as? JsonPrimitive)
    ?.takeUnless { it.isString }?.booleanOrNull == true

fun UIMessagePart.Audio.withVoiceNoteFinishTurn(finishTurn: Boolean): UIMessagePart.Audio {
    if (!finishTurn) return this
    return copy(metadata = buildJsonObject {
        metadata?.forEach { (key, value) -> put(key, value) }
        put(VOICE_NOTE_FINISH_TURN_KEY, true)
    })
}

/** Stable across database replay and backup URL relocation. Legacy notes use their original slot. */
fun UIMessagePart.Audio.voiceNotePlaybackKey(messageKey: String, occurrenceKey: String = ""): String =
    MessageDigest.getInstance("SHA-256").digest(
        "$messageKey|${voiceNoteId() ?: "legacy:$occurrenceKey:${JsonObject(metadata.orEmpty().filterKeys { it != "voice_note_played" }.toSortedMap())}"}"
            .toByteArray(Charsets.UTF_8)
    ).joinToString("") { "%02x".format(it.toInt() and 255) }

fun orbisVoiceNoteMetadata(transcript: String, original: String = transcript, durationMs: Long = 0L,
    noteId: String = UUID.randomUUID().toString(), finishTurn: Boolean = false) = buildJsonObject {
    require(noteId.matches(Regex("[A-Za-z0-9_-]{1,128}")))
    put(VOICE_NOTE_KEY, true)
    put("voice_note_id", noteId)
    put("voice_note_played", false)
    put("transcript", transcript.take(32_000))
    put("original_transcript", original.take(32_000))
    put("duration_ms", durationMs.takeIf { it in 0..86_400_000L } ?: 0L)
    if (finishTurn) put(VOICE_NOTE_FINISH_TURN_KEY, true)
}

/**
 * Resolves the effective native voice-note tool name for both direct calls (`orbis_voice_note`,
 * `orbis_send_audio`) and deferred proxy calls (`orbis_tool_call`).
 * When [hostResolvedName] is supplied from host tool dispatch, it takes strict precedence.
 */
@JvmOverloads
fun UIMessagePart.Tool.resolvedVoiceNoteToolName(hostResolvedName: String? = null): String? {
    if (hostResolvedName != null) {
        return hostResolvedName.takeIf { it in VOICE_NOTE_TOOL_NAMES }
    }
    if (toolName in VOICE_NOTE_TOOL_NAMES) return toolName
    if (toolName == "orbis_tool_call") {
        val approvalId = hostApproval?.stableId
        if (approvalId == "orbis:voice_note") return "orbis_voice_note"
        if (approvalId?.startsWith("orbis:send_audio:") == true) return "orbis_send_audio"
        val parsedName = runCatching {
            (Json.parseToJsonElement(input.ifBlank { "{}" }) as? JsonObject)
                ?.get("name")
                ?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim() }
        }.getOrNull()
        return parsedName?.takeIf { it in VOICE_NOTE_TOOL_NAMES }
    }
    return null
}

/** Only a completed, audio-only native result is presentation-safe. Never conceal errors/mixed output. */
@JvmOverloads
fun UIMessagePart.Tool.successfulOrbisVoiceNotes(hostResolvedName: String? = null): List<UIMessagePart.Audio> {
    if (resolvedVoiceNoteToolName(hostResolvedName) == null || !isExecuted || hostToolFailure() != null ||
        approvalState is ToolApprovalState.Denied || approvalState is ToolApprovalState.Pending) return emptyList()
    if (output.isEmpty() || output.any { it !is UIMessagePart.Audio || !it.isOrbisVoiceNote() }) return emptyList()
    return output.filterIsInstance<UIMessagePart.Audio>()
}

@JvmOverloads
fun UIMessagePart.Tool.isSuccessfulFinishTurnVoiceNote(hostResolvedName: String? = null): Boolean =
    successfulOrbisVoiceNotes(hostResolvedName).any { it.voiceNoteFinishedTurn() }

/**
 * Extracts the contiguous trailing batch of `UIMessagePart.Tool` parts from [parts], skipping only
 * blank whitespace `Text` parts and stopping at any non-blank `Text`, `Reasoning`, or other part.
 * Returns empty when the last meaningful part is NOT a `Tool` (e.g., model already wrote prose).
 */
internal fun trailingToolBatch(parts: List<UIMessagePart>): List<UIMessagePart.Tool> {
    val lastMeaningfulIdx = parts.indexOfLast { part ->
        part !is UIMessagePart.Text || part.text.isNotBlank()
    }
    if (lastMeaningfulIdx < 0) return emptyList()
    if (parts[lastMeaningfulIdx] !is UIMessagePart.Tool) return emptyList()

    val batch = mutableListOf<UIMessagePart.Tool>()
    var idx = lastMeaningfulIdx
    while (idx >= 0) {
        val part = parts[idx]
        when {
            part is UIMessagePart.Tool -> {
                batch.add(0, part)
                idx--
            }
            part is UIMessagePart.Text && part.text.isBlank() -> idx--
            else -> break
        }
    }
    return batch
}

/**
 * Allows `GenerationLoop` to end the turn right after a voice-note tool batch completes when:
 * - The active route supports local early finish ([allowEarlyFinishForRoute] is false on ST routes
 *   until both sides negotiate a dedicated voice-note completion receipt so ST captures short-term
 *   handover cleanly and returns to `gateway_lane_idle`).
 * - No terminal prose evidence is required by the caller (e.g. consultation/summary runners).
 * - No compaction is pending in the same batch.
 * - No unexecuted or pending tools remain on [currentAssistantMessage].
 * - Every tool in the full original step batch (or full trailing batch on approval resume — NEVER
 *   only the resumed subset, so an earlier failed/non-voice peer in the same batch cannot be missed)
 *   resolved by the host to a native voice-note tool (including via `orbis_tool_call`), succeeded,
 *   and at least one requested `finish_turn = true`.
 */
@JvmOverloads
internal fun shouldFinishTurnAfterVoiceNoteTools(
    executedTools: List<UIMessagePart.Tool>,
    currentAssistantMessage: UIMessage,
    hasPendingCompaction: Boolean,
    emitTerminalEvidence: Boolean,
    allowEarlyFinishForRoute: Boolean = true,
    originalBatchToolCallIds: Set<String>? = null,
    resolvedToolNamesByCallId: Map<String, String> = emptyMap(),
): Boolean {
    if (!allowEarlyFinishForRoute || emitTerminalEvidence || hasPendingCompaction || executedTools.isEmpty()) {
        return false
    }
    if (executedTools.any { it.isPending }) return false
    val allMessageTools = currentAssistantMessage.getTools()
    if (allMessageTools.any { !it.isExecuted }) return false

    val trailingBatch = trailingToolBatch(currentAssistantMessage.parts)
    if (trailingBatch.isEmpty()) return false
    val trailingIds = trailingBatch.map { it.toolCallId }.toSet()

    val effectiveBatch = if (originalBatchToolCallIds != null) {
        if (originalBatchToolCallIds.isEmpty()) return false
        val byId = allMessageTools.associateBy { it.toolCallId }
        val originalTools = originalBatchToolCallIds.map { id -> byId[id] ?: return false }
        if (!originalBatchToolCallIds.all { it in trailingIds }) return false
        originalTools
    } else {
        if (!executedTools.all { it.toolCallId in trailingIds }) return false
        trailingBatch
    }

    return effectiveBatch.all { tool ->
        tool.successfulOrbisVoiceNotes(resolvedToolNamesByCallId[tool.toolCallId]).isNotEmpty()
    } && effectiveBatch.any { tool ->
        tool.isSuccessfulFinishTurnVoiceNote(resolvedToolNamesByCallId[tool.toolCallId])
    }
}

/** Host should merge this narrow edit into the latest persisted message, never replace a streamed node. */
data class OrbisVoiceNotePlayedEdit(
    val nodeId: Uuid,
    val messageId: Uuid,
    val partIndex: Int,
    val outputIndex: Int?,
    val expectedPlaybackKey: String,
) {
    fun applyTo(message: UIMessage): UIMessage = if (message.id == messageId)
        message.withVoiceNotePlayed(partIndex, outputIndex, expectedPlaybackKey) else message
}

/** Presentation metadata only; keep tool call identity, provider metadata and original output in place. */
fun UIMessage.withVoiceNotePlayed(partIndex: Int, outputIndex: Int?, expectedPlaybackKey: String): UIMessage {
    val part = parts.getOrNull(partIndex) ?: return this
    val audio = (if (outputIndex == null) part else (part as? UIMessagePart.Tool)?.output?.getOrNull(outputIndex))
        as? UIMessagePart.Audio ?: return this
    val occurrenceKey = "$partIndex:${outputIndex ?: "direct"}"
    if (!audio.isOrbisVoiceNote() || audio.voiceNotePlayed() ||
        audio.voiceNotePlaybackKey(id.toString(), occurrenceKey) != expectedPlaybackKey) return this
    val played = audio.copy(metadata = buildJsonObject {
        audio.metadata?.forEach { (key, value) -> put(key, value) }
        put("voice_note_played", true)
    })
    val replacement = if (outputIndex == null) played else (part as UIMessagePart.Tool).copy(
        output = part.output.mapIndexed { index, value -> if (index == outputIndex) played else value })
    return copy(parts = parts.mapIndexed { index, value -> if (index == partIndex) replacement else value })
}

/** Preserve committed presentation-only playback state when an older generation snapshot is saved. */
fun withCommittedVoiceNotePlayed(snapshot: Conversation, current: Conversation): Conversation {
    if (snapshot === current) return snapshot
    if (snapshot.id != current.id) return snapshot
    val currentNodes = current.messageNodes.associateBy { it.id }
    var changed = false
    val nodes = snapshot.messageNodes.map { node ->
        val latest = currentNodes[node.id] ?: return@map node
        if (latest === node) return@map node
        val latestMessages = latest.messages.associateBy { it.id }
        val messages = node.messages.map messages@{ message ->
            val committed = latestMessages[message.id] ?: return@messages message
            if (message === committed || message.parts === committed.parts) return@messages message
            val playedIds = mutableSetOf<String>()
            fun collect(parts: List<UIMessagePart>) {
                parts.forEach { part -> when (part) {
                    is UIMessagePart.Audio -> if (part.isOrbisVoiceNote() && part.voiceNotePlayed()) part.voiceNoteId()?.let(playedIds::add)
                    is UIMessagePart.Tool -> collect(part.output)
                    else -> Unit
                } }
            }
            collect(committed.parts)
            fun merge(part: UIMessagePart, old: UIMessagePart?): UIMessagePart = when (part) {
                is UIMessagePart.Audio -> {
                    val legacy = old as? UIMessagePart.Audio
                    val matches = part.voiceNoteId()?.let { it in playedIds } ?: (
                        legacy != null && legacy.voiceNoteId() == null && legacy.isOrbisVoiceNote() && legacy.voiceNotePlayed() &&
                            legacy.url == part.url && legacy.metadata?.filterKeys { it != "voice_note_played" } ==
                            part.metadata?.filterKeys { it != "voice_note_played" })
                    if (part.isOrbisVoiceNote() && !part.voiceNotePlayed() && matches) part.copy(metadata = buildJsonObject {
                        part.metadata?.forEach { (key, value) -> put(key, value) }
                        put("voice_note_played", true)
                    }) else part
                }
                is UIMessagePart.Tool -> {
                    val previous = (old as? UIMessagePart.Tool)?.takeIf { it.toolCallId == part.toolCallId && it.toolName == part.toolName }
                    val output = part.output.mapIndexed { index, child -> merge(child, previous?.output?.getOrNull(index)) }
                    if (output == part.output) part else part.copy(output = output)
                }
                else -> part
            }
            val parts = message.parts.mapIndexed { index, part -> merge(part, committed.parts.getOrNull(index)) }
            if (parts == message.parts) message else message.copy(parts = parts)
        }
        if (messages == node.messages) node else { changed = true; node.copy(messages = messages) }
    }
    return if (changed) snapshot.copy(messageNodes = nodes) else snapshot
}

/** Only project native voice notes to text on the request copy. Never change stored history.
 * Works inside tool results too, so text-only gateways never receive an unsupported audio part.
 * When [closeTrailingFinishTurnVoiceNote] is true (i.e. a completed historical assistant turn
 * followed by a later message), appends a faithful closing text part on the request copy ONLY
 * so OpenAI/DeepSeek/Claude/Gemini/ST see a protocol-legal closed assistant turn before the next user message.
 */
fun UIMessage.withVoiceNoteTranscripts(
    address: me.rerere.ai.ui.HostUserAddress = me.rerere.ai.ui.HostUserAddress(),
    closeTrailingFinishTurnVoiceNote: Boolean = false,
): UIMessage {
    val call = isOwnedCallAudioTurn()
    val closingVoiceNoteText = if (closeTrailingFinishTurnVoiceNote && role == MessageRole.ASSISTANT) {
        trailingFinishTurnVoiceNoteClosure(parts, orbisVoiceNoteFinishedToolCallIds)
    } else null
    val projected = parts.mapNotNull { part ->
        if (part is UIMessagePart.Audio && part.isCallNativeAudio()) {
            // Transient call native audio is only projected by OrbisNativeAudioProjection on the current turn;
            // older turns or non-audio models already have the ASR transcript text in this message.
            null
        } else if (call && part is UIMessagePart.Audio && part.isCallObservationAudio()) {
            // No repeated ASR or failure paragraph. The opening rule establishes this source.
            part.callObservationNote()?.let { UIMessagePart.Text("【声音补充】$it") }
        } else part.voiceNoteRequestPart(includeAudioObservation = role == MessageRole.USER, address = address)
    }
    return copy(parts = if (closingVoiceNoteText != null) projected + UIMessagePart.Text(closingVoiceNoteText) else projected)
}

/**
 * Projects native voice notes across a full request message list:
 * - Never closes the trailing message (in-progress tool continuation must stay open).
 * - Closes an earlier completed assistant message ONLY when the host explicitly recorded
 *   `orbisVoiceNoteTurnFinished = true` (proving the turn actually early-finished after voice-note
 *   tool execution) AND a later `USER` turn boundary follows. Non-early-stopped mixed batches or
 *   ST routes that continued normally are NEVER falsely synthesized.
 * - When `orbisVoiceNoteFinishedToolCallIds` is present, builds the closure strictly from those
 *   persisted tool calls (still present at the end of the message), so an earlier step's non-voice
 *   tool or earlier voice note merged into the same UI bubble is never mixed in, and deleting the
 *   finished voice note never falsely closes an earlier non-finishing voice note.
 */
fun List<UIMessage>.withVoiceNoteTranscripts(
    address: me.rerere.ai.ui.HostUserAddress = me.rerere.ai.ui.HostUserAddress(),
): List<UIMessage> = mapIndexed { idx, msg ->
    val hasFollowingUser = idx < lastIndex && subList(idx + 1, size).any { it.role == MessageRole.USER }
    msg.withVoiceNoteTranscripts(
        address = address,
        closeTrailingFinishTurnVoiceNote = hasFollowingUser && msg.orbisVoiceNoteTurnFinished,
    )
}

private fun trailingFinishTurnVoiceNoteClosure(
    parts: List<UIMessagePart>,
    finishedToolCallIds: List<String>? = null,
): String? {
    val trailingTools = trailingToolBatch(parts)
    if (trailingTools.isEmpty()) return null
    val closingTools = if (finishedToolCallIds != null) {
        if (finishedToolCallIds.isEmpty()) return null
        val distinctIds = finishedToolCallIds.distinct()
        val trailingById = trailingTools.associateBy { it.toolCallId }
        val surviving = distinctIds.mapNotNull { trailingById[it] }
        if (surviving.isEmpty()) return null
        // The surviving finished-batch calls must still occupy the exact tail of the message
        // (e.g. deleting an earlier non-finishing voice note from the same batch keeps the
        // surviving finishing voice note closed cleanly, while appending another tool after it
        // or deleting the finishing voice note itself stops closure).
        val tailIds = trailingTools.takeLast(surviving.size).map { it.toolCallId }.toSet()
        if (surviving.map { it.toolCallId }.toSet() != tailIds) return null
        surviving
    } else {
        trailingTools
    }
    if (closingTools.any { it.successfulOrbisVoiceNotes().isEmpty() } ||
        closingTools.none { it.isSuccessfulFinishTurnVoiceNote() }
    ) {
        return null
    }
    val transcripts = closingTools
        .flatMap { it.successfulOrbisVoiceNotes() }
        .map { it.voiceNoteTranscript().trim() }
        .filter { it.isNotBlank() }
    if (transcripts.isEmpty()) return "[已发送语音条]"
    val joined = transcripts.joinToString("\n")
    // Keep the closing assistant turn concise: the verbatim full transcript is already present in
    // the immediately-preceding tool result, avoiding tripling multi-kilobyte audio transcripts.
    return if (joined.length <= VOICE_NOTE_CLOSING_PREVIEW_MAX_CHARS) {
        "[语音条回复] $joined"
    } else {
        "[语音条回复] ${joined.take(VOICE_NOTE_CLOSING_PREVIEW_MAX_CHARS)}…（完整转写见上方工具结果）"
    }
}
fun UIMessagePart.Audio.withSharedAcoustics(measurement: OrbisVoiceAcoustics): UIMessagePart.Audio = copy(metadata = buildJsonObject {
    metadata?.forEach { (key, value) -> put(key, value) }
    put("acoustic_v1_shared", true)
    put("acoustic_v1", Json.encodeToJsonElement(OrbisVoiceAcoustics.serializer(), measurement))
})

private fun UIMessagePart.Audio.sharedAcousticsText(address: me.rerere.ai.ui.HostUserAddress = me.rerere.ai.ui.HostUserAddress()): String {
    if (metadata?.get("acoustic_v1_shared") != JsonPrimitive(true)) return ""
    val measurement = runCatching { Json.decodeFromJsonElement(OrbisVoiceAcoustics.serializer(), metadata!!.getValue("acoustic_v1")) }.getOrNull() ?: return ""
    if (measurement.durationMs !in 1..120_000 || measurement.sampleRate !in 8000..48000 ||
        measurement.pitchHz.size > 480 || measurement.pitchHz.any { it != null && (!it.isFinite() || it !in 50.0..600.0) } ||
        measurement.rmsDbfs !in -100.0..0.0 || measurement.peakDbfs !in -100.0..0.0 || measurement.dynamicRangeDb !in 0.0..100.0 ||
        measurement.pauseThresholdDbfs !in -70.0..-10.0 || measurement.minimumPauseMs !in 100..2000 ||
        measurement.pitchStepMs != 250 || measurement.lowEnergySegments.size > 1200 ||
        measurement.lowEnergyPauseCount != measurement.lowEnergySegments.size ||
        measurement.lowEnergyPauseMs !in 0..measurement.durationMs ||
        measurement.lowEnergySegments.any { it.startMs !in 0..measurement.durationMs || it.durationMs !in 1..measurement.durationMs || it.startMs + it.durationMs > measurement.durationMs }) return ""
    return "\n[本机声学测量] " + measurement.description(voiceNoteTranscript()) +
        "\n[acoustic_v1，F0每250ms取50ms窗口粗估，null表示该点无法可靠估计] " +
        Json.encodeToString(OrbisVoiceAcoustics.serializer(), measurement)
}
private fun UIMessagePart.Audio.audioObservationRequestText(address: me.rerere.ai.ui.HostUserAddress = me.rerere.ai.ui.HostUserAddress()): String? {
    val observation = metadata?.get(me.rerere.rikkahub.data.orbis.audioanalysis.AUDIO_OBSERVATION_KEY) as? JsonObject ?: return null
    if (observation["schema"] != JsonPrimitive(1)) return null
    fun text(key: String) = (observation[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull.orEmpty()
    val onlyObservation = metadata?.get("orbis_audio_observation_only") == JsonPrimitive(true)
    return when (text("status")) {
        "completed" -> buildString {
            val source = if (text("origin") == "pcm_zero_test") "本机音频检测" else "原声分析模型的短观察"
            val note = text("observation").take(1200)
            append("[$source]"); append(if (note.isBlank()) " 未取得可用的声音观察。" else " $note")
            if (!onlyObservation) {
                val transcript = text("transcript").take(32_000)
                append(if (transcript.isBlank()) "\n[原声模型独立转写] 未取得可辨语音文字。"
                    else "\n[原声模型独立转写] $transcript")
            }
            append("\n[以上是本段音频的分析资料。]")
        }
        "failed", "unconfirmed", "started" -> if (onlyObservation)
            "[本句原声观察未完成；沿用已有文字。]"
            else "[原声分析未完成；有原转写时仍保留原转写，否则这段音频尚未解析。]"
        else -> null
    }
}

private fun UIMessagePart.voiceNoteRequestPart(includeAudioObservation: Boolean = false,
    address: me.rerere.ai.ui.HostUserAddress = me.rerere.ai.ui.HostUserAddress()): UIMessagePart = when (this) {
    is UIMessagePart.Audio -> {
        if (isPreparedNativeAudioPart()) {
            this
        } else {
            val observation = if (includeAudioObservation) audioObservationRequestText(address) else null
            val onlyObservation = observation != null && metadata?.get("orbis_audio_observation_only") == JsonPrimitive(true)
            if (onlyObservation) UIMessagePart.Text(observation!!)
            else if (isOrbisVoiceNote()) UIMessagePart.Text(
                (if (voiceNoteTranscript().isBlank()) "[语音条：未取得转写文字。]"
                else "[语音条转写] ${voiceNoteTranscript()}") + sharedAcousticsText(address) + (observation?.let { "\n$it" } ?: "")
            ) else if (observation != null) UIMessagePart.Text(observation) else this
        }
    }
    // Observation is only accepted on top-level human audio. Preserve the old tool-audio projection.
    is UIMessagePart.Tool -> copy(output = output.map { it.voiceNoteRequestPart(address = address) })
    else -> this
}

/** PCM16 LE, mono. A bounded collector; the capture thread never touches the UI or a second mic. */
class OrbisVoicePcmBuffer(private val maxSeconds: Int = 120) {
    init { require(maxSeconds in 1..120) { "录音上限须为 1–120 秒" } }
    private val bytes = ByteArrayOutputStream()
    private var rate = 0
    private var closed = false
    @Volatile var limitReached: Boolean = false
        private set
    @Synchronized fun append(data: ByteArray, sampleRate: Int) {
        if (closed || data.isEmpty() || limitReached) return
        require(sampleRate in 8_000..48_000) { "不支持的录音采样率" }
        if (rate == 0) rate = sampleRate
        require(rate == sampleRate) { "录音格式在中途改变" }
        val remaining = (rate * 2 * maxSeconds - bytes.size()).coerceAtLeast(0)
        // Transport/capture chunk boundaries need not coincide with a 16-bit sample.
        // Retain every byte here so the next block completes an odd trailing byte.
        val count = minOf(data.size, remaining)
        bytes.write(data, 0, count)
        if (bytes.size() >= rate * 2 * maxSeconds) limitReached = true
    }
    @Synchronized fun finish(): Pair<ByteArray, Long> {
        closed = true
        require(rate > 0 && bytes.size() >= rate / 5) { "录音太短或没有取得声音，请重新录制" }
        // Do not silently drop or invent a final half-sample in a corrupted stream.
        require(bytes.size() % 2 == 0) { "录音数据未完整结束，请重新录制" }
        return pcm16MonoWav(bytes.toByteArray(), rate) to (bytes.size().toLong() * 1000 / (rate * 2))
    }
    @Synchronized fun discard() { closed = true; bytes.reset() }
    @Synchronized fun acousticSnapshot(): Pair<ByteArray, Int>? =
        if (rate == 0 || bytes.size() < 2 || bytes.size() % 2 != 0) null else bytes.toByteArray() to rate
}

fun pcm16MonoWav(pcm: ByteArray, sampleRate: Int): ByteArray {
    require(sampleRate in 8_000..192_000 && pcm.size % 2 == 0)
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    header.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + pcm.size)
    header.put("WAVEfmt ".toByteArray(Charsets.US_ASCII)).putInt(16).putShort(1).putShort(1)
    header.putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
    header.put("data".toByteArray(Charsets.US_ASCII)).putInt(pcm.size)
    return header.array() + pcm
}
