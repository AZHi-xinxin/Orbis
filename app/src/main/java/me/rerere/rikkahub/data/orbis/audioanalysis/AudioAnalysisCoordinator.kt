package me.rerere.rikkahub.data.orbis.audioanalysis

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ModelAccessContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.video.ExtractedVideoAudioAnalysis
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

internal fun audioSha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

internal data class AudioAnalysisResult(val observation: String, val transcript: String)
internal class AudioAnalysisFailure(val code: String) : Exception(code)
internal data class AudioAnalysisInput(val bytes: ByteArray, val format: String, val mime: String, val allZeroPcm: Boolean)
internal fun interface AudioAnalysisTransport {
    suspend fun analyze(config: AudioAnalysisConfig, audio: AudioAnalysisInput): AudioAnalysisResult
}

/** One durable reservation per accepted message/part. It is deliberately independent of model changes. */
internal class AudioAnalysisTaskStore(private val directory: File) {
    companion object { private val lock = Any() }
    private fun path(id: String): File { require(id.matches(Regex("[a-f0-9]{64}"))); return File(directory, "$id.json") }
    fun read(id: String): JsonObject? = synchronized(lock) {
        val file = path(id)
        if (!file.exists()) return@synchronized null
        // A partial/corrupt reservation is never interpreted as permission to pay again.
        runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrElse {
            buildJsonObject { put("schema", 1); put("status", "unconfirmed"); put("error_code", "task_record_unreadable"); put("task_id", id) }
        }
    }
    fun reserve(id: String, record: JsonObject): Boolean = synchronized(lock) {
        directory.mkdirs()
        val file = path(id)
        if (!file.createNewFile()) return@synchronized false
        // Creation reserves the identity even if writing or fsync fails. No request may precede this.
        FileOutputStream(file).use { stream -> stream.write(record.toString().toByteArray()); stream.fd.sync() }
        true
    }
    fun finish(id: String, record: JsonObject) = synchronized(lock) {
        check(path(id).exists())
        val temp = File.createTempFile("finish-", ".tmp", directory)
        try {
            FileOutputStream(temp).use { stream -> stream.write(record.toString().toByteArray()); stream.fd.sync() }
            Files.move(temp.toPath(), path(id).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }
}

internal class AudioAnalysisCoordinator(
    taskDirectory: File,
    private val managedFilesRoot: File,
    private val transport: AudioAnalysisTransport,
    private val clock: () -> Long = System::currentTimeMillis,
    private val timeoutMs: Long = 20_000,
) {
    private val store = AudioAnalysisTaskStore(taskDirectory)

    suspend fun prepare(capturedConfig: AudioAnalysisConfig?, conversationId: String, message: UIMessage): UIMessage {
        val config = capturedConfig?.let { if (message.isOwnedCallAudioTurn() && message.parts.filterIsInstance<UIMessagePart.Audio>().any { it.isCallObservationAudio() }) it.forCall() else it }
        if (config == null || message.role != MessageRole.USER || message.parts.none { it is UIMessagePart.Audio }) return message
        val parts = message.parts.toMutableList()
        val done = mutableSetOf<Int>()
        withTimeoutOrNull(if (config.callObservation) minOf(timeoutMs, CALL_AUDIO_ANALYSIS_BUDGET_MS) else timeoutMs) {
            for ((index, part) in message.parts.withIndex()) {
                if (part !is UIMessagePart.Audio) continue
                val result = try { analyzePart(config, conversationId, message.id.toString(), index, part) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { record(config, taskId(config, conversationId, message.id.toString(), index),
                    part, "failed", "local_state_unavailable") }
                parts[index] = withResult(part, result)
                done += index
            }
        }
        // If the message's total budget expires, freeze truthful failure metadata for the rest.
        for ((index, part) in message.parts.withIndex()) if (part is UIMessagePart.Audio && index !in done) {
            val id = taskId(config, conversationId, message.id.toString(), index)
            val result = withContext(Dispatchers.IO) {
                runCatching { store.read(id)?.let { existing -> reuse(config, id, part, existing) }
                    ?: saveUnsent(config, id, part, "analysis_budget_expired") }
                    .getOrElse { record(config, id, part, "failed", "local_state_unavailable") }
            }
            parts[index] = withResult(part, result)
        }
        return message.copy(parts = parts)
    }

    /**
     * Runs the exact same durable, non-double-billing audio-analysis pipeline on an extracted
     * video WAV track under a dedicated `"video:<partIndex>"` task identity so it never collides
     * with independent audio attachments on the same user message.
     */
    suspend fun analyzeManagedVideoAudio(
        capturedConfig: AudioAnalysisConfig?,
        conversationId: String,
        messageId: String,
        partIndex: Int,
        wavFile: File,
        truncatedByDurationCap: Boolean = false,
    ): ExtractedVideoAudioAnalysis? {
        if (capturedConfig == null) return null
        val syntheticPart = UIMessagePart.Audio(wavFile.toURI().toString())
        val slotKey = "video:$partIndex"
        val id = taskIdForSlot(capturedConfig, conversationId, messageId, slotKey)
        val resultJson = withTimeoutOrNull(timeoutMs) {
            try {
                analyzePartWithSlot(capturedConfig, conversationId, messageId, slotKey, syntheticPart)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                record(capturedConfig, id, syntheticPart, "failed", "local_state_unavailable")
            }
        } ?: withContext(Dispatchers.IO) {
            runCatching {
                store.read(id)?.let { existing -> reuse(capturedConfig, id, syntheticPart, existing) }
                    ?: saveUnsent(capturedConfig, id, syntheticPart, "analysis_budget_expired")
            }.getOrElse {
                record(capturedConfig, id, syntheticPart, "failed", "local_state_unavailable")
            }
        }
        return ExtractedVideoAudioAnalysis(
            status = resultJson["status"]?.jsonPrimitive?.contentOrNull ?: "failed",
            modelName = resultJson["model_name"]?.jsonPrimitive?.contentOrNull ?: capturedConfig.modelName,
            observation = resultJson["observation"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            transcript = resultJson["transcript"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            errorCode = resultJson["error_code"]?.jsonPrimitive?.contentOrNull,
            truncatedByDurationCap = truncatedByDurationCap,
            origin = resultJson["origin"]?.jsonPrimitive?.contentOrNull ?: "model",
        )
    }

    private fun taskId(config: AudioAnalysisConfig, conversation: String, message: String, part: Int): String =
        taskIdForSlot(config, conversation, message, part.toString())

    private fun taskIdForSlot(config: AudioAnalysisConfig, conversation: String, message: String, slot: String): String =
        audioSha256(JsonArray(listOf(config.assistantId, conversation, message, slot).map(::JsonPrimitive)).toString().toByteArray())

    private fun record(config: AudioAnalysisConfig, id: String, part: UIMessagePart.Audio, status: String,
        error: String? = null, sourceHash: String? = null, result: AudioAnalysisResult? = null,
        origin: String = "model"): JsonObject = buildJsonObject {
        put("schema", 1); put("task_id", id); put("status", status)
        put("source_ref_sha256", audioSha256(part.url.toByteArray()))
        sourceHash?.let { put("source_sha256", it) }
        config.modelId?.let { put("model_id", it) }; config.modelName?.let { put("model_name", it) }
        put("speaker_label", config.speakerLabel)
        put("prompt_version", if (config.callObservation) CALL_AUDIO_PROMPT_VERSION else AUDIO_OBSERVATION_PROMPT_VERSION); put("created_at_ms", clock()); put("origin", origin)
        error?.let { put("error_code", it) }
        result?.let { put("observation", it.observation); put("transcript", it.transcript) }
    }

    private fun safeExisting(record: JsonObject): JsonObject = if (record["status"]?.jsonPrimitive?.content == "started")
        JsonObject(record + ("status" to JsonPrimitive("unconfirmed")) + ("error_code" to JsonPrimitive("previous_request_unconfirmed")))
        else record

    private fun reuse(config: AudioAnalysisConfig, id: String, part: UIMessagePart.Audio, previous: JsonObject): JsonObject {
        if (previous["source_ref_sha256"]?.jsonPrimitive?.content?.let { it != audioSha256(part.url.toByteArray()) } == true)
            return record(config, id, part, "unconfirmed", "source_changed")
        previous["source_sha256"]?.jsonPrimitive?.content?.let { expected ->
            val current = runCatching { audioSha256(readManagedAudio(managedFilesRoot, part.url).bytes) }.getOrNull()
                ?: return record(config, id, part, "unconfirmed", "source_unavailable")
            if (current != expected) return record(config, id, part, "unconfirmed", "source_changed")
        }
        return safeExisting(previous)
    }

    private fun withResult(part: UIMessagePart.Audio, result: JsonObject): UIMessagePart.Audio = part.copy(
        metadata = JsonObject(part.metadata.orEmpty() + (AUDIO_OBSERVATION_KEY to JsonObject(result.filterKeys { it != "source_ref_sha256" }))))

    private suspend fun analyzePart(config: AudioAnalysisConfig, conversation: String, message: String,
        index: Int, part: UIMessagePart.Audio): JsonObject =
        analyzePartWithSlot(config, conversation, message, index.toString(), part)

    private suspend fun analyzePartWithSlot(config: AudioAnalysisConfig, conversation: String, message: String,
        slot: String, part: UIMessagePart.Audio): JsonObject = withContext(Dispatchers.IO) {
        val id = taskIdForSlot(config, conversation, message, slot)
        store.read(id)?.let { previous ->
            return@withContext reuse(config, id, part, previous)
        }
        config.errorCode?.let { return@withContext saveUnsent(config, id, part, it) }
        val input = try { readManagedAudio(managedFilesRoot, part.url) }
        catch (e: AudioAnalysisFailure) { return@withContext saveUnsent(config, id, part, e.code) }
        val sourceHash = audioSha256(input.bytes)
        try { config.modelId?.let { coroutineContext[ModelAccessContext]?.check?.invoke(it) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { return@withContext saveUnsent(config, id, part, "model_not_allowed") }
        coroutineContext.ensureActive()
        val started = record(config, id, part, "started", sourceHash = sourceHash)
        if (!store.reserve(id, started)) return@withContext reuse(config, id, part, checkNotNull(store.read(id)))
        try {
            coroutineContext.ensureActive()
            val output = if (input.allZeroPcm) AudioAnalysisResult(
                "本机检测：这段 PCM 音频的采样全部为零，没有可听内容可供判断；未调用分析模型。", "")
                else transport.analyze(config, input)
            coroutineContext.ensureActive()
            val frozen = if (config.callObservation) AudioAnalysisResult(compactCallObservation(output.observation).orEmpty(), "") else output
            val completed = record(config, id, part, "completed", sourceHash = sourceHash, result = frozen,
                origin = if (input.allZeroPcm) "pcm_zero_test" else "model")
            store.finish(id, completed)
            completed
        } catch (e: CancellationException) {
            // This may already have reached the provider. Keep the durable reservation if final write fails.
            runCatching { store.finish(id, record(config, id, part, "unconfirmed", "request_cancelled_or_timed_out", sourceHash)) }
            throw e
        } catch (e: Exception) {
            val code = (e as? AudioAnalysisFailure)?.code ?: "request_unconfirmed"
            val failed = record(config, id, part, if (e is AudioAnalysisFailure) "failed" else "unconfirmed", code, sourceHash)
            runCatching { store.finish(id, failed) }
            failed
        }
    }

    private fun saveUnsent(config: AudioAnalysisConfig, id: String, part: UIMessagePart.Audio, error: String): JsonObject {
        val result = record(config, id, part, "failed", error)
        return if (store.reserve(id, result)) result else reuse(config, id, part, checkNotNull(store.read(id)))
    }
}

internal fun readManagedAudio(root: File, url: String): AudioAnalysisInput {
    val file = try {
        val uri = URI(url)
        if (uri.scheme != "file" || uri.authority?.isNotEmpty() == true) throw AudioAnalysisFailure("audio_not_managed")
        File(uri).canonicalFile
    } catch (e: AudioAnalysisFailure) { throw e }
    catch (_: Exception) { throw AudioAnalysisFailure("audio_not_managed") }
    val allowed = listOf("upload", "orbis-audio-analysis-input").any { folder ->
        file.toPath().startsWith(File(root.canonicalFile, folder).toPath())
    }
    if (!allowed || !file.isFile) throw AudioAnalysisFailure("audio_not_managed")
    if (file.length() !in 1..12L * 1024 * 1024) throw AudioAnalysisFailure("audio_too_large_or_empty")
    val (format, mime) = when (file.extension.lowercase()) {
        "wav" -> "wav" to "audio/wav"
        "mp3" -> "mp3" to "audio/mpeg"
        "flac" -> "flac" to "audio/flac"
        "ogg", "oga" -> "ogg" to "audio/ogg"
        "m4a" -> "m4a" to "audio/m4a"
        "aac" -> "aac" to "audio/aac"
        "amr" -> "amr" to "audio/amr"
        "3gp", "3gpp" -> "3gpp" to "audio/3gpp"
        "aif", "aiff" -> "aiff" to "audio/aiff"
        else -> throw AudioAnalysisFailure("audio_format_not_supported")
    }
    val bytes = file.inputStream().use { stream ->
        val buffer = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) { val n = stream.read(chunk); if (n < 0) break
            if (buffer.size() + n > 12 * 1024 * 1024) throw AudioAnalysisFailure("audio_too_large_or_empty")
            buffer.write(chunk, 0, n)
        }; buffer.toByteArray()
    }
    if (bytes.isEmpty()) throw AudioAnalysisFailure("audio_too_large_or_empty")
    return AudioAnalysisInput(bytes, format, mime, format == "wav" && isAllZeroPcm16Wav(bytes))
}

/** Recognize only a complete PCM16 WAV. No inference from volume, compressed bytes, or model output. */
internal fun isAllZeroPcm16Wav(bytes: ByteArray): Boolean {
    fun text(at: Int, length: Int) = String(bytes, at, length, Charsets.US_ASCII)
    fun u16(at: Int) = (bytes[at].toInt() and 255) or ((bytes[at + 1].toInt() and 255) shl 8)
    fun u32(at: Int): Long = (0..3).fold(0L) { n, shift -> n or ((bytes[at + shift].toLong() and 255) shl (shift * 8)) }
    if (bytes.size < 44 || text(0, 4) != "RIFF" || text(8, 4) != "WAVE" || u32(4) + 8 != bytes.size.toLong()) return false
    var cursor = 12; var align = 0; var validFormat = false; var dataCount = 0; var allZero = true
    while (cursor + 8 <= bytes.size) {
        val name = text(cursor, 4); val length = u32(cursor + 4)
        val start = cursor + 8
        if (length > Int.MAX_VALUE || start.toLong() + length > bytes.size) return false
        val end = start + length.toInt()
        if (name == "fmt ") {
            if (validFormat || length < 16 || u16(start) != 1 || u16(start + 14) != 16) return false
            val channels = u16(start + 2); val sampleRate = u32(start + 4); align = u16(start + 12)
            if (channels !in 1..8 || sampleRate !in 8000..192000 || align != channels * 2 || u32(start + 8) != sampleRate * align) return false
            validFormat = true
        } else if (name == "data") {
            if (!validFormat || length == 0L || length % align != 0L) return false
            dataCount++
            if ((start until end).any { bytes[it] != 0.toByte() }) allZero = false
        }
        cursor = end + (length.toInt() and 1)
    }
    return cursor == bytes.size && validFormat && dataCount == 1 && allZero
}
