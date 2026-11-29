package me.rerere.rikkahub.data.orbis.external

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.orbis.*
import me.rerere.rikkahub.data.orbis.plugins.*
import me.rerere.rikkahub.data.repository.ConversationRepository
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

/** Reuses the ordinary conversation dispatcher; no second model, recovery gate or retry queue. */
class ExternalChatHost(
    private val context: Context,
    private val inbox: OrbisEventInbox,
    private val scope: CoroutineScope,
    private val files: FilesManager,
    private val conversations: ConversationRepository,
    private val bind: suspend (String, OrbisEventBinding) -> Unit,
    private val accept: suspend (OrbisIncomingEvent) -> Pair<OrbisInboxEvent, Boolean>,
    private val messages: suspend (String) -> List<UIMessage>,
) {
    private val submissions = Array(64) { Mutex() }
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    suspend fun send(request: ExternalChatRequest, caller: ExternalChatCaller = ExternalChatCaller()): ExternalChatResult {
        require(request.source.isNotBlank() && request.request_id.isNotBlank()) { "external_chat_identity_required" }
        require(request.message.isNotBlank() || request.attachments.isNotEmpty()) { "external_chat_content_required" }
        val target = conversations.getConversationById(Uuid.parse(request.conversation_id))
            ?: error("external_chat_conversation_missing")
        caller.checkOwner(target.assistantId.toString())
        val source = externalChatSource(request.conversation_id, caller.actor, request.source)
        val eventId = UUID.nameUUIDFromBytes(request.request_id.toByteArray()).toString()
        val fingerprint = externalChatFingerprint(request)
        return submissions[("$source/$eventId".hashCode() and Int.MAX_VALUE) % submissions.size].withLock {
            inbox.receipt(source, eventId)?.let { previous ->
                require(previous.externalChat?.fingerprint == fingerprint) { "external_chat_request_id_conflict" }
                return@withLock result(previous.id, caller).copy(duplicate = true)
            }
            request.callback_url?.let { caller.checkUrl(it.toHttpUrlOrNull() ?: error("external_chat_callback_url_invalid")) }
            val parts = buildList {
                if (request.message.isNotEmpty()) add(UIMessagePart.Text(request.message))
                request.attachments.forEach { add(attachment(it, caller)) }
            }
            caller.checkOwner(target.assistantId.toString())
            val delivery = ExternalChatDelivery(request.request_id, fingerprint, caller.actor, parts,
                caller.pluginId, caller.pluginHash, request.callback_url, request.callback_headers)
            bind(source, OrbisEventBinding(target.assistantId.toString(), target.id.toString()))
            val (event, duplicate) = accept(OrbisIncomingEvent(eventId, source,
                request.message.ifBlank { "[外部附件]" }, request.generate, request.occurred_at, externalChat = delivery))
            if (!duplicate) watchResult(event, caller)
            result(event.id, caller).copy(duplicate = duplicate)
        }
    }

    suspend fun result(receiptId: String, caller: ExternalChatCaller = ExternalChatCaller(), waitMs: Long = 0): ExternalChatResult {
        require(waitMs >= 0) { "external_chat_wait_invalid" }
        fun checked(): OrbisInboxEvent {
            val event = inbox.get(receiptId)?.takeIf { it.externalChat != null } ?: error("external_chat_receipt_missing")
            caller.checkOwner(event.assistantId)
            require(caller.pluginId == null || event.externalChat?.actor == caller.actor) { "external_chat_receipt_scope" }
            return event
        }
        val initial = checked()
        if (waitMs > 0 && !externalChatFinished(initial)) withTimeoutOrNull(waitMs) {
            inbox.state.first { externalChatFinished(checked()) }
        }
        val event = checked()
        val target = conversations.getConversationById(Uuid.parse(event.conversationId))
            ?: return externalChatResult(event, emptyList()).copy(error = "external_chat_conversation_missing")
        require(target.assistantId.toString() == event.assistantId) { "external_chat_conversation_owner_changed" }
        val result = (event.externalResult ?: externalChatResult(event, messages(event.conversationId)))
            .copy(state = event.state, finished = externalChatFinished(event), error = event.error,
                callback_status = event.externalCallbackStatus)
        if (result.finished && result.message_id != null && event.externalResult == null)
            inbox.saveExternalResult(event.id, result)
        return if (caller.pluginId != null) result else result.copy(replies = result.replies.map { reply ->
            reply.copy(parts = reply.parts.map(::webAttachment))
        })
    }

    private fun webAttachment(part: UIMessagePart): UIMessagePart {
        fun url(value: String): String {
            if (!value.startsWith("file:")) return value
            val file = runCatching { File(java.net.URI(value)).canonicalFile }.getOrNull() ?: return value
            val root = context.filesDir.canonicalFile
            if (!file.toPath().startsWith(root.toPath())) return value
            return "/api/files/path/" + file.relativeTo(root).invariantSeparatorsPath.split('/').joinToString("/") { Uri.encode(it) }
        }
        return when (part) {
            is UIMessagePart.Image -> part.copy(url = url(part.url))
            is UIMessagePart.Document -> part.copy(url = url(part.url))
            is UIMessagePart.Audio -> part.copy(url = url(part.url))
            is UIMessagePart.Video -> part.copy(url = url(part.url))
            else -> part
        }
    }

    private suspend fun attachment(input: ExternalChatAttachment, caller: ExternalChatCaller): UIMessagePart = withContext(Dispatchers.IO) {
        require(input.type in setOf("image", "file", "document", "audio", "video")) { "external_chat_attachment_type" }
        require(listOfNotNull(input.file_id, input.url, input.name).size == 1) { "external_chat_attachment_source" }
        val entity = when {
            input.file_id != null -> {
                caller.checkManagedFile()
                files.get(input.file_id) ?: error("external_chat_file_missing")
            }
            input.name != null -> {
                val file = caller.localFile(input.name)
                files.saveManagedFromUri(FileFolders.UPLOAD, Uri.fromFile(file), input.filename ?: file.name, input.mime_type)
            }
            else -> {
                val url = requireNotNull(input.url).toHttpUrlOrNull() ?: error("external_chat_attachment_url_invalid")
                caller.checkUrl(url)
                // Copy remote content to managed storage so documents and old history remain usable.
                val temp = File.createTempFile("external-chat-", ".part", context.cacheDir)
                try {
                    var request = Request.Builder().url(url).build()
                    var saved: me.rerere.rikkahub.data.db.entity.ManagedFileEntity? = null
                    repeat(6) {
                        if (saved != null) return@repeat
                        caller.checkUrl(request.url)
                        caller.client().newCall(request).execute().use { response ->
                            if (response.code in setOf(301, 302, 303, 307, 308)) {
                                val next = request.url.resolve(response.header("Location").orEmpty())
                                    ?: error("external_chat_attachment_redirect")
                                caller.checkUrl(next)
                                request = Request.Builder().url(next).build()
                            } else {
                                check(response.isSuccessful) { "external_chat_attachment_http_${response.code}" }
                                response.body.byteStream().use { source -> temp.outputStream().use { source.copyTo(it) } }
                                caller.checkUrl(request.url)
                                saved = files.saveManagedFromUri(FileFolders.UPLOAD, Uri.fromFile(temp),
                                    input.filename ?: url.pathSegments.lastOrNull()?.takeIf { it.isNotBlank() } ?: "attachment",
                                    input.mime_type ?: response.header("Content-Type")?.substringBefore(';'))
                            }
                        }
                    }
                    saved ?: error("external_chat_attachment_redirect")
                } finally { temp.delete() }
            }
        }
        val file = files.getFile(entity)
        check(file.isFile) { "external_chat_file_missing" }
        val uri = Uri.fromFile(file).toString()
        when (input.type) {
            "image" -> UIMessagePart.Image(uri)
            "audio" -> UIMessagePart.Audio(uri)
            "video" -> UIMessagePart.Video(uri)
            else -> UIMessagePart.Document(uri, input.filename ?: entity.displayName, input.mime_type ?: entity.mimeType)
        }
    }

    private fun watchResult(event: OrbisInboxEvent, caller: ExternalChatCaller) {
        scope.launch(Dispatchers.IO) {
            // Observation only. It never repeats the message or the model request.
            inbox.state.first { inbox.get(event.id)?.let(::externalChatFinished) != false }
            val result = runCatching { result(event.id, caller) }.getOrNull() ?: return@launch
            val payload = json.encodeToJsonElement(ExternalChatResult.serializer(), result)
            runCatching { emitPluginEvent(context, "chat.result", event.id, payload as kotlinx.serialization.json.JsonObject,
                event.assistantId, event.conversationId) }
            val delivery = event.externalChat ?: return@launch
            val url = delivery.callbackUrl?.toHttpUrlOrNull() ?: return@launch
            val status = try {
                caller.checkOwner(event.assistantId)
                caller.checkUrl(url)
                inbox.markExternalCallback(event.id, "sending")
                val request = Request.Builder().url(url)
                    .post(json.encodeToString(result).toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .apply { delivery.callbackHeaders.forEach { (name, value) -> header(name, value) } }.build()
                caller.client().newCall(request).execute().use { if (it.isSuccessful) "sent" else "http_${it.code}" }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { "failed" }
            inbox.markExternalCallback(event.id, status)
        }
    }
}

/** HTTP follows Web access settings; plugin calls retain their human-approved owner and grants. */
class ExternalChatCaller(
    val actor: String = "http",
    val pluginId: String? = null,
    val pluginHash: String? = null,
    private val ownerCheck: (String) -> Unit = {},
    private val urlCheck: (HttpUrl) -> Unit = {},
    private val managedFileCheck: () -> Unit = {},
    private val file: (String) -> File = { error("external_chat_use_file_id_or_url") },
    private val httpClient: () -> OkHttpClient = { defaultClient },
) {
    fun checkOwner(owner: String) = ownerCheck(owner)
    fun checkUrl(url: HttpUrl) = urlCheck(url)
    fun checkManagedFile() = managedFileCheck()
    fun localFile(name: String) = file(name)
    fun client() = httpClient()
    companion object {
        private val defaultClient by lazy { OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).build() }
    }
}
