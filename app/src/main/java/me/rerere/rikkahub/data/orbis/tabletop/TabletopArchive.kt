package me.rerere.rikkahub.data.orbis.tabletop

import me.rerere.rikkahub.data.orbis.privateroom.privateRoomSafePresentation
import android.content.Context
import android.util.AtomicFile
import me.rerere.rikkahub.data.orbis.OrbisInboxState
import kotlin.uuid.Uuid
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.extractLeadingThinkingBlocks
import me.rerere.rikkahub.data.orbis.market.ms
import me.rerere.rikkahub.data.orbis.market.mi
import me.rerere.rikkahub.utils.JsonInstant

internal const val TABLETOP_ARCHIVE_KIND_OFFICIAL = "official"
internal const val TABLETOP_ARCHIVE_KIND_MANUAL_RECOVERY = "manual_recovery"
internal const val TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT = "assistant_submit"
internal const val TABLETOP_ARCHIVE_KIND_EXPIRED_NO_SUMMARY = "expired_no_summary"
internal const val DEFAULT_TABLETOP_EXPIRED_ARCHIVE_DAYS = 7
internal val TABLETOP_EXPIRED_ARCHIVE_DAY_OPTIONS = listOf(0, 3, 7, 14)
internal const val TABLETOP_DAY_MS = 24L * 60L * 60L * 1000L

@Serializable
internal data class TabletopArchive(
    val id:String, val assistant:String, val conversation:String, val room:String, val game:String,
    val created:Long, val summary:UIMessage, val source:List<UIMessage>,
    val anchorId:String?=null,
    val archiveKind:String?=null,
    val submitRequestId:String?=null,
    val sourceDigest:String?=null,
)

@Serializable
internal data class TabletopArchiveIndex(
    val id:String,val assistant:String,val conversation:String,val game:String,val room:String,val created:Long,
    val summaryId:String,val summaryDigest:String,val summaryText:String,val sourceDigests:Map<String,String>,
    val anchorId:String?=null,
    val archiveSha256:String?=null,
    val archiveBytes:Long?=null,
    val archiveLastModified:Long?=null,
    val archiveKind:String?=null,
    val submitRequestId:String?=null,
    val sourceDigest:String?=null,
)
internal fun TabletopArchiveIndex.anchorOrSummaryId():String = anchorId ?: summaryId
internal val TabletopArchiveIndex.isRecovered:Boolean get() = anchorId != null
internal val TabletopArchiveIndex.effectiveArchiveKind:String get() =
    archiveKind ?: if(anchorId!=null) TABLETOP_ARCHIVE_KIND_MANUAL_RECOVERY else TABLETOP_ARCHIVE_KIND_OFFICIAL
internal val TABLETOP_ACTIVE_EVENT_STATES = setOf("accepted","queued","generating","pending_tool")

internal fun tabletopSourceDigest(sourceDigests:Map<String,String>):String =
    gameDigest(sourceDigests.entries.sortedBy { it.key }.joinToString("\n") { "${it.key}:${it.value}" })

/**
 * Extracts clean summary prose for tabletop archive cards and projections, filtering out hidden
 * reasoning, tool placeholder blank lines left by `UIMessage.toText()`, and leading `<think>`/`<thought>` tags.
 */
internal fun sanitizeTabletopSummaryText(raw: String): String {
    val normalized = raw.replace("\r\n", "\n").trim()
    val stripped = extractLeadingThinkingBlocks(normalized)?.remainingText ?: normalized
    return stripped
        .trim()
        .replace(Regex("\n{3,}"), "\n\n")
}

internal fun tabletopSummaryDisplayText(summary: UIMessage): String =
    summary.privateRoomSafePresentation()
        .parts
        .asSequence()
        .filterIsInstance<UIMessagePart.Text>()
        .map { sanitizeTabletopSummaryText(it.text) }
        .filter { it.isNotBlank() }
        .joinToString("\n\n")

private fun TabletopArchive.index(
    archiveSha256:String?=null,
    archiveBytes:Long?=null,
    archiveLastModified:Long?=null,
):TabletopArchiveIndex {
    val digests=source.associate { it.id.toString() to messageDigest(it) }
    return TabletopArchiveIndex(
        id,assistant,conversation,game,room,created,
        summary.id.toString(),messageDigest(summary),tabletopSummaryDisplayText(summary),digests,anchorId,
        archiveSha256=archiveSha256,
        archiveBytes=archiveBytes,
        archiveLastModified=archiveLastModified,
        archiveKind=archiveKind,
        submitRequestId=submitRequestId,
        sourceDigest=sourceDigest ?: tabletopSourceDigest(digests),
    )
}

internal fun gameDigestBytes(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
internal fun gameDigest(text:String)=gameDigestBytes(text.toByteArray())
internal fun tabletopMessageDigest(m:UIMessage)=gameDigest(m.role.name+JsonInstant.encodeToString(m.parts))
private fun messageDigest(m:UIMessage)=tabletopMessageDigest(m)
internal fun tabletopRecoverySummaryId(archiveId:String)=
    java.util.UUID.nameUUIDFromBytes("tabletop-recovery-summary:$archiveId".toByteArray()).toString()

/**
 * Detect an assistant bubble proven by host metadata to belong to an ordinary human turn,
 * voice call, body drive, or non-game sentinel rather than a game event — preventing an
 * orphaned reply (e.g. after deleting a single ordinary USER bubble) from ever being swallowed
 * into game archive sources or mistaken for an ending summary by position alone.
 */
internal fun isIncompatibleReplyForGameEvent(m: UIMessage): Boolean {
    if (m.role != MessageRole.ASSISTANT) return false
    if (m.orbisBodyDriveReply) return true
    if (m.orbisVoiceCallId != null || m.orbisVoiceCallKind != null) return true
    val wake = m.turnUsage?.wakeSource
    return wake != null && wake != "event"
}

internal fun tabletopOwnedRoomMessages(
    messages:List<UIMessage>,
    room:String,
    assistant:String?=null,
    conversation:String?=null,
):List<UIMessage> {
    if(room.isBlank())return emptyList()
    var owned=false
    return messages.filter { m ->
        if(m.role==MessageRole.USER) {
            owned=m.orbisEvent?.let { ev ->
                ev.eventId.startsWith("$room:") &&
                    if(assistant!=null && conversation!=null) gameArchiveSourceMatchesWindow(ev.source,assistant,conversation)
                    else isGameArchiveEventSource(ev.source)
            }==true
        } else if (owned && isIncompatibleReplyForGameEvent(m)) {
            owned = false
        }
        owned && m.role in setOf(MessageRole.USER,MessageRole.ASSISTANT,MessageRole.TOOL)
    }
}

internal fun hasForeignTabletopRoomSource(
    messages:List<UIMessage>,
    room:String,
    assistant:String,
    conversation:String,
):Boolean = room.isNotBlank() && messages.any { m ->
    val ev=m.orbisEvent ?: return@any false
    m.role==MessageRole.USER && isGameArchiveEventSource(ev.source) &&
        ev.eventId.startsWith("$room:") && !gameArchiveSourceMatchesWindow(ev.source,assistant,conversation)
}

internal fun archiveProjectionReason(messages:List<UIMessage>,a:TabletopArchiveIndex):String {
    val current=messages.associateBy {it.id.toString()}
    if(a.sourceDigests.keys.none {it in current})return "source_not_in_branch"
    if(a.anchorId!=null) {
        if(a.summaryText.isBlank() || a.anchorId !in a.sourceDigests || current[a.anchorId]==null)return "summary_missing"
        // Recovered archives must match the complete source set and contents on the active branch
        // (switching a bubble to a new ID or deleting a source bubble immediately disables exclusion).
        if(a.sourceDigests.any {(id,digest)->current[id]?.let {messageDigest(it)==digest}!=true})return "source_changed"
        if(hasForeignTabletopRoomSource(messages,a.room,a.assistant,a.conversation))return "source_changed"
        val hasRoomEvents=messages.any { m ->
            m.role==MessageRole.USER && m.orbisEvent?.let { ev ->
                isGameArchiveEventSource(ev.source) && ev.eventId.startsWith("${a.room}:")
            }==true
        }
        if(hasRoomEvents) {
            val liveOwned=tabletopOwnedRoomMessages(messages,a.room,a.assistant,a.conversation)
            if(liveOwned.size!=a.sourceDigests.size || liveOwned.any { m -> a.sourceDigests[m.id.toString()]!=messageDigest(m) }) {
                return "source_changed"
            }
        }
        return "ready_to_exclude"
    }
    val summary=current[a.summaryId] ?: return "summary_missing"
    if(messageDigest(summary)!=a.summaryDigest)return "summary_changed"
    // Every archived source message must still exist unchanged on the active branch:
    // editing, deleting, or switching any source bubble to a new ID disables exclusion & folding.
    if(a.sourceDigests.any {(id,digest)->current[id]?.let {messageDigest(it)==digest}!=true})return "source_changed"
    if(hasForeignTabletopRoomSource(messages,a.room,a.assistant,a.conversation))return "source_changed"
    val hasRoomEvents=messages.any { m ->
        m.role==MessageRole.USER && m.orbisEvent?.let { ev ->
            isGameArchiveEventSource(ev.source) && ev.eventId.startsWith("${a.room}:")
        }==true
    }
    if(hasRoomEvents) {
        val liveOwned=tabletopOwnedRoomMessages(messages,a.room,a.assistant,a.conversation)
        val expectedIds=a.sourceDigests.keys + a.summaryId
        if(liveOwned.any { it.id.toString() !in expectedIds })return "source_changed"
        if(liveOwned.any { m -> m.id.toString()!=a.summaryId && a.sourceDigests[m.id.toString()]!=messageDigest(m) })return "source_changed"
    }
    return "ready_to_exclude"
}

internal fun gameArchiveProjectionReport(messages:List<UIMessage>,indexes:List<TabletopArchiveIndex>):JsonObject {
    val projected=projectGameIndexes(messages,indexes)
    val kept=projected.map {it.id}.toSet()
    val excluded=messages.filter {it.id !in kept}
    return buildJsonObject {
        put("retained_chat_messages",messages.size)
        put("excluded_game_messages",excluded.size)
        put("excluded_game_tool_records",messages.sumOf {it.getTools().size}-projected.sumOf {it.getTools().size})
        put("excluded_body_estimated_tokens",me.rerere.rikkahub.data.ai.compaction.estimateActiveMessageBodies(excluded).tokens)
        put("after_game_projection_messages",projected.size)
        put("basis","current branch after verified game archive exclusion, before message limits and request injections; not billing")
        put("note","原聊天气泡与正文统计保留原文；本报告为当前归档排除核对，不证明远端已收到请求。后续请求使用同一排除逻辑。")
        put("records",buildJsonArray {indexes.forEach {a -> add(buildJsonObject {
            put("id",a.id);put("game",a.game);put("room",a.room);put("status",archiveProjectionReason(messages,a))
            put("stored_messages",a.sourceDigests.size)
        })}})
    }
}

/** Ownership comes from host event metadata, never from model-authored text or a room name. */
internal fun gameArchiveSource(
    messages:List<UIMessage>,
    room:String,
    endingRecord:String,
    assistant:String?=null,
    conversation:String?=null,
):Pair<List<UIMessage>,UIMessage>? {
    if(room.isBlank())return null
    if(assistant!=null && conversation!=null && hasForeignTabletopRoomSource(messages,room,assistant,conversation))return null
    val end=messages.indexOfFirst { it.orbisEvent?.recordId==endingRecord }
    val endEvent=messages.getOrNull(end)?.orbisEvent
    val endSourceOk=endEvent!=null && if(assistant!=null && conversation!=null)
        gameArchiveSourceMatchesWindow(endEvent.source,assistant,conversation) else isGameArchiveEventSource(endEvent.source)
    if(end<0 || messages[end].role!=MessageRole.USER || !endSourceOk || endEvent.eventId.startsWith("$room:")!=true)return null
    val replies=messages.drop(end+1).takeWhile { it.role!=MessageRole.USER && !isIncompatibleReplyForGameEvent(it) }
    val summary=replies.lastOrNull { it.role==MessageRole.ASSISTANT && tabletopSummaryDisplayText(it).isNotBlank() && it.finishedAt!=null } ?: return null
    if(replies.any { m->m.getTools().any { !it.isExecuted } })return null
    val source=tabletopOwnedRoomMessages(messages.take(end),room,assistant,conversation)
    // Encounter co-play may finish via human-driven chat turns with zero ambient wakes before the
    // ending summary request; keep strict pre-ending requirement for tabletop rooms.
    val allowEmptyPreEnding = endEvent.source.startsWith("encounter.")
    if(source.isEmpty() && !allowEmptyPreEnding)return null
    if(source.any { m -> m.getTools().any { it.isPending } })return null
    // Archive the ending instruction and any completed tools before the actual summary too.
    // A merged summary bubble may itself contain tool parts; retain that exact original in
    // the archive, while the request projection keeps only its authored summary text.
    val ending=messages.subList(end,messages.indexOf(summary))
    val combined=source+ending+listOfNotNull(summary.takeIf {it.getTools().isNotEmpty()})
    if(combined.isEmpty())return null
    return combined to summary
}

internal data class TabletopRecoverySource(
    val source:List<UIMessage>,
    val anchor:UIMessage,
    val sourceDigests:Map<String,String>,
)

/**
 * Extract host-owned turns of an already-ended game room for manual recovery.
 * Ownership comes strictly from host-written `orbisEvent` metadata, never from ordinary chat prose or room names.
 */
internal fun gameArchiveRecoverySource(
    messages:List<UIMessage>,
    room:String,
    endingRecord:String?=null,
    hasHostEndingEvidence:Boolean=false,
    assistant:String?=null,
    conversation:String?=null,
):TabletopRecoverySource? {
    if(room.isBlank())return null
    if(assistant!=null && conversation!=null && hasForeignTabletopRoomSource(messages,room,assistant,conversation))return null
    val ownedMessages=tabletopOwnedRoomMessages(messages,room,assistant,conversation)
    if(ownedMessages.isEmpty())return null
    if(ownedMessages.any { m -> m.getTools().any { it.isPending } })return null
    val endingInBranch=ownedMessages.any { m ->
        m.role==MessageRole.USER && m.orbisEvent?.let { ev ->
            val sourceOk=if(assistant!=null && conversation!=null) gameArchiveSourceMatchesWindow(ev.source,assistant,conversation) else isGameArchiveEventSource(ev.source)
            sourceOk && ev.eventId.startsWith("$room:") &&
                ((!endingRecord.isNullOrBlank() && ev.recordId==endingRecord) || ev.eventId.startsWith("$room:ended:"))
        }==true
    }
    if(!endingInBranch && !hasHostEndingEvidence)return null
    val anchor=ownedMessages.last()
    return TabletopRecoverySource(
        source=ownedMessages,
        anchor=anchor,
        sourceDigests=ownedMessages.associate { it.id.toString() to messageDigest(it) },
    )
}

internal fun buildTabletopRecoveryTranscript(
    source:List<UIMessage>,
    endingEventText:String?=null,
    maxChars:Int=24_000,
):String {
    val hasEndedText=source.any { it.role==MessageRole.USER && it.orbisEvent?.eventId?.contains(":ended:")==true }
    val lines=buildList {
        source.forEach { original ->
            val safe=original.privateRoomSafePresentation()
            val label=when(safe.role) {
                MessageRole.USER -> "游戏提醒"
                MessageRole.ASSISTANT -> "原助手"
                MessageRole.TOOL -> "工具记录"
                else -> safe.role.name
            }
            val text=tabletopSummaryDisplayText(safe)
            val tools=safe.getTools().mapNotNull { it.toolName.takeIf { name -> name.isNotBlank() } }.distinct()
            val body=when {
                text.isNotBlank() && tools.isNotEmpty() -> "$text\n（本轮调用工具：${tools.joinToString("、")}）"
                text.isNotBlank() -> text
                tools.isNotEmpty() -> "（本轮调用工具：${tools.joinToString("、")}）"
                else -> ""
            }
            if(body.isNotBlank()) add("$label：\n${body.take(2_500)}")
        }
        if(!hasEndedText && !endingEventText.isNullOrBlank()) {
            add("宿主结束通知：\n${endingEventText.trim().take(3_000)}")
        }
    }
    val joined=lines.joinToString("\n\n")
    if(joined.length<=maxChars)return joined
    val headChars=(maxChars*0.45).toInt().coerceAtLeast(1000)
    val tailChars=(maxChars-headChars-48).coerceAtLeast(1000)
    return joined.take(headChars)+"\n\n……（中间对局轮次已省略，原文完整保留可查）……\n\n"+joined.takeLast(tailChars)
}

/** Keep originals in chat and archive. Only exact, unchanged source messages leave model input. */
internal fun projectGameArchives(messages:List<UIMessage>,archives:List<TabletopArchive>):List<UIMessage> =
    projectGameIndexes(messages,archives.map {it.index()})

private fun gameArchiveSummaryMetadata()=buildJsonObject {
    put("source", "orbis_game_archive"); put("orbis_game_archive_projection", "summary_v1")
    put("request_only", true); put("human_authored", false); put("instruction_authority", "none")
}

internal fun projectGameIndexes(messages:List<UIMessage>,archives:List<TabletopArchiveIndex>):List<UIMessage> {
    val hidden=mutableSetOf<String>()
    val summaries=mutableMapOf<String,String>()
    val recoveredAnchors=mutableMapOf<String,TabletopArchiveIndex>()
    val seenArchiveIds=mutableSetOf<String>()
    for(a in archives) {
        if(!seenArchiveIds.add(a.id))continue
        if(archiveProjectionReason(messages,a)!="ready_to_exclude")continue
        hidden.addAll(a.sourceDigests.keys)
        if(a.anchorId!=null) {
            recoveredAnchors[a.anchorId]=a
        } else {
            summaries[a.summaryId]=a.summaryText+"\n【本局记录已归档：${a.id}；详细游戏轮次及工具记录不再自动加入上下文，可用 orbis_game_record 查询。】"
        }
    }
    val emittedRecovered=mutableSetOf<String>()
    return buildList {
        for(m in messages) {
            val id=m.id.toString()
            val recovered=recoveredAnchors[id]
            if(recovered!=null) {
                if(emittedRecovered.add(recovered.id)) {
                    val notice=when(recovered.effectiveArchiveKind) {
                        TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT ->
                            "\n【本局记录已由助手补写归档：${recovered.id}；详细游戏轮次及工具记录不再自动加入上下文，可用 orbis_game_record 查询。】"
                        TABLETOP_ARCHIVE_KIND_EXPIRED_NO_SUMMARY ->
                            "\n【本局已到期无总结归档：${recovered.id}；详细游戏轮次及工具记录不再自动加入上下文，原文保留可用 orbis_game_record 查询，如需补写总结可用 orbis_game_archive_submit。】"
                        else ->
                            "\n【本局记录已恢复归档：${recovered.id}；详细游戏轮次及工具记录不再自动加入上下文，可用 orbis_game_record 查询。】"
                    }
                    add(UIMessage(
                        id=kotlin.uuid.Uuid.parse(recovered.summaryId),
                        role=MessageRole.ASSISTANT,
                        parts=listOf(UIMessagePart.Text(
                            recovered.summaryText+notice,
                            gameArchiveSummaryMetadata(),
                        )),
                    ))
                }
                continue
            }
            if(id in hidden && id !in summaries)continue
            val summaryText=summaries[id]
            if(summaryText!=null) {
                add(m.copy(parts=listOf(UIMessagePart.Text(summaryText, gameArchiveSummaryMetadata()))))
            } else {
                add(m)
            }
        }
    }
}

internal class TabletopArchiveStore internal constructor(
    private val context:Context,
    private val writeFile:(File,ByteArray)->Unit=::defaultWriteVerified,
    private val readFile:(File)->ByteArray={ AtomicFile(it).readFully() },
) {
    constructor(context:Context):this(context,::defaultWriteVerified,{ AtomicFile(it).readFully() })
    internal constructor(context:Context,writeFile:(File,ByteArray)->Unit):this(context,writeFile,{ AtomicFile(it).readFully() })
    private val root get()=File(context.filesDir,"orbis-game-records")
    private val prefs get()=context.getSharedPreferences("tabletop-assistant-chats-v1",0)
    val revision get()=revisions.computeIfAbsent(root.absolutePath) {kotlinx.coroutines.flow.MutableStateFlow(0L)}
    fun enabled()=prefs.getBoolean("auto-game-summary",true)
    fun setEnabled(value:Boolean){prefs.edit().putBoolean("auto-game-summary",value).apply()}
    fun expiredFallbackDays():Int=prefs.getInt("auto-archive-expired-days",DEFAULT_TABLETOP_EXPIRED_ARCHIVE_DAYS).coerceIn(0,90)
    fun setExpiredFallbackDays(days:Int){prefs.edit().putInt("auto-archive-expired-days",days.coerceIn(0,90)).apply()}
    private fun directory(assistant:String)=File(root,gameDigest(assistant))
    private fun writeArchivePair(file:File,record:TabletopArchive) {
        val jsonBytes=JsonInstant.encodeToString(record).toByteArray()
        val jsonSha=gameDigestBytes(jsonBytes)
        val indexFile=File(file.parentFile,"${record.id}.index")
        val pendingMarker=File(file.parentFile,"${record.id}.index.pending")
        var jsonWritten=false
        // Mark the pair dirty before touching .json so a crash or failed .index write always
        // forces a full .json hash verification & self-heal on next reopen, while healthy pairs
        // avoid re-reading .json bodies on every chat turn.
        defaultWriteVerified(pendingMarker,jsonSha.toByteArray())
        try {
            writeFile(file,jsonBytes)
            jsonWritten=true
            val indexBytes=JsonInstant.encodeToString(
                record.index(
                    archiveSha256=jsonSha,
                    archiveBytes=file.length(),
                    archiveLastModified=file.lastModified(),
                )
            ).toByteArray()
            writeFile(indexFile,indexBytes)
            runCatching { pendingMarker.delete() }
        } finally {
            if(!jsonWritten) runCatching { pendingMarker.delete() }
            if(jsonWritten) revision.value+=1
        }
    }
    fun archiveId(assistant:String,conversation:String,room:String)=gameDigest("$assistant:$conversation:$room")
    fun hasArchive(assistant:String,conversation:String,room:String):Boolean = synchronized(lock) {
        val id=archiveId(assistant,conversation,room)
        File(directory(assistant),"$id.json").exists() &&
            indexes(assistant,conversationFilter=conversation).any { it.id==id }
    }
    fun findIndex(assistant:String,conversation:String,room:String):TabletopArchiveIndex? = synchronized(lock) {
        val id=archiveId(assistant,conversation,room)
        if(!File(directory(assistant),"$id.json").exists()) return@synchronized null
        indexes(assistant,conversationFilter=conversation).firstOrNull { it.id==id }
    }
    fun hasRecords(assistant:String)=directory(assistant).listFiles().orEmpty().any {it.extension=="json"}
    fun hasPending(assistant:String):Boolean {
        val prefix="archive-pending:$assistant:"
        return prefs.all.any { (key,value) ->
            if(!key.startsWith(prefix) || value !is String) return@any false
            val room=key.removePrefix(prefix)
            room.isNotBlank() && !prefs.getBoolean("archive-complete:$assistant:$room",false)
        }
    }
    fun hasRecordsOrPending(assistant:String):Boolean = hasRecords(assistant) || hasPending(assistant)
    fun hasSubmittablePendingOrExpired(assistant:String):Boolean =
        hasPending(assistant) || indexes(assistant).any { it.archiveKind==TABLETOP_ARCHIVE_KIND_EXPIRED_NO_SUMMARY }
    suspend fun pending(assistant: String, inbox: OrbisInboxState?, exists: suspend (Uuid) -> Boolean): TabletopPendingView =
        tabletopPendingView(assistant, prefs.all, indexes(assistant).map { it.room }.toSet(), inbox, exists)

    // Healthy indexes carry archiveSha256 + file size/mtime and have no .index.pending marker, so
    // hot chat turns and unrelated conversations read 0 bytes of .json bodies. Any partial write
    // (.index.pending present), missing/legacy .index, or size/mtime drift falls back to full
    // .json SHA-256 verification and best-effort self-heal; corrupt .index stays fail-closed.
    fun indexes(assistant:String,conversationFilter:String?=null):List<TabletopArchiveIndex> = synchronized(lock) {
        directory(assistant).listFiles().orEmpty().filter {it.extension=="json"}.mapNotNull {file ->
            runCatching {
                val id=file.nameWithoutExtension
                val indexFile=File(file.parentFile,"$id.index")
                val pendingMarker=File(file.parentFile,"$id.index.pending")
                val cached=if(indexFile.exists()) {
                    JsonInstant.decodeFromString<TabletopArchiveIndex>(readFile(indexFile).decodeToString())
                } else null
                if(conversationFilter!=null && cached!=null && cached.assistant==assistant &&
                    cached.id==id && cached.conversation!=conversationFilter) {
                    return@runCatching null
                }
                val statBytes=file.length()
                val statMtime=file.lastModified()
                val markerPending=pendingMarker.exists()
                val index=if(!markerPending && cached!=null &&
                    cached.assistant==assistant && cached.id==id &&
                    cached.archiveSha256!=null &&
                    cached.archiveBytes!=null && cached.archiveLastModified!=null &&
                    cached.archiveBytes==statBytes && cached.archiveLastModified==statMtime) {
                    cached
                } else {
                    val jsonBytes=readFile(file)
                    val jsonSha=gameDigestBytes(jsonBytes)
                    if(cached!=null && cached.archiveSha256==jsonSha && cached.assistant==assistant && cached.id==id) {
                        val refreshed=cached.copy(archiveBytes=statBytes,archiveLastModified=statMtime)
                        if(refreshed!=cached || markerPending) {
                            val healed=runCatching { writeFile(indexFile,JsonInstant.encodeToString(refreshed).toByteArray()) }.isSuccess
                            if(healed && markerPending) runCatching { pendingMarker.delete() }
                        }
                        refreshed
                    } else {
                        val archive=JsonInstant.decodeFromString<TabletopArchive>(jsonBytes.decodeToString())
                        check(archive.assistant==assistant && archive.id==id) { "游戏记录归属不符" }
                        archive.index(
                            archiveSha256=jsonSha,
                            archiveBytes=statBytes,
                            archiveLastModified=statMtime,
                        ).also { rebuilt ->
                            val healed=runCatching { writeFile(indexFile,JsonInstant.encodeToString(rebuilt).toByteArray()) }.isSuccess
                            if(healed && markerPending) runCatching { pendingMarker.delete() }
                        }
                    }
                }
                index.takeIf {
                    it.assistant==assistant && it.id==id &&
                        (conversationFilter==null || it.conversation==conversationFilter)
                }
            }.getOrNull()
        }.sortedByDescending {it.created}
    }
    fun save(assistant:String,conversation:String,room:String,game:String,messages:List<UIMessage>,endingRecord:String,requireAutoEnabled:Boolean=true):Boolean = synchronized(lock) {
        if(requireAutoEnabled && !enabled())return false
        val id=archiveId(assistant,conversation,room)
        val file=File(directory(assistant),"$id.json")
        if(file.exists()) {
            val existing=indexes(assistant,conversationFilter=conversation).firstOrNull { it.id==id } ?: return false
            if(!existing.isRecovered)return true
            if(existing.assistant!=assistant || existing.conversation!=conversation || existing.room!=room)return false
            // A late official ending summary arrived after a recovered/fallback archive was persisted.
            // Verify EVERY previously archived source message is still present unchanged before superseding,
            // so editing/deleting/switching branches never drops previously queryable originals.
            val (source,summary)=gameArchiveSource(messages,room,endingRecord,assistant,conversation) ?: return false
            val newSourceDigests=source.associate { it.id.toString() to messageDigest(it) }
            if(existing.sourceDigests.any { (oldId, oldDigest) -> newSourceDigests[oldId] != oldDigest }) return false
            val upgraded=TabletopArchive(id,assistant,conversation,room,game,System.currentTimeMillis(),summary,source,anchorId=null,archiveKind=null)
            writeArchivePair(file,upgraded)
            return true
        }
        val (source,summary)=gameArchiveSource(messages,room,endingRecord,assistant,conversation) ?: return false
        val record=TabletopArchive(id,assistant,conversation,room,game,System.currentTimeMillis(),summary,source)
        writeArchivePair(file,record)
        true
    }

    /**
     * Save a recovered, AI-submitted, or expired-fallback archive for an already-ended game whose
     * original ending turn never produced a confirmed summary. Uses the same deterministic archive
     * ID as normal saves, verifies the full live host-owned room message set, and never overwrites
     * an existing official/manual/AI summary (only allowing an expired no-summary placeholder to be
     * upgraded when explicitly requested and every original message matches unchanged).
     */
    fun saveRecovered(
        assistant:String,
        conversation:String,
        room:String,
        game:String,
        messages:List<UIMessage>,
        expectedSourceDigests:Map<String,String>,
        anchorId:String,
        summaryText:String,
        now:Long=System.currentTimeMillis(),
        archiveKind:String=TABLETOP_ARCHIVE_KIND_MANUAL_RECOVERY,
        submitRequestId:String?=null,
        sourceDigest:String?=null,
        allowReplaceExpiredNoSummary:Boolean=false,
        rejectIfAlreadyExists:Boolean=false,
    ):String? = synchronized(lock) {
        val cleanSummary=summaryText.trim()
        if(cleanSummary.isBlank() || expectedSourceDigests.isEmpty() || anchorId !in expectedSourceDigests)return null
        val id=archiveId(assistant,conversation,room)
        val file=File(directory(assistant),"$id.json")
        val canonicalDigest=sourceDigest ?: tabletopSourceDigest(expectedSourceDigests)
        if(file.exists()) {
            val existing=indexes(assistant,conversationFilter=conversation).firstOrNull { it.id==id } ?: return null
            if(archiveKind==TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT &&
                existing.archiveKind==TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT &&
                submitRequestId!=null && existing.submitRequestId==submitRequestId &&
                existing.sourceDigest==canonicalDigest && existing.summaryText==cleanSummary) {
                return id
            }
            if(allowReplaceExpiredNoSummary && existing.archiveKind==TABLETOP_ARCHIVE_KIND_EXPIRED_NO_SUMMARY) {
                if(existing.assistant!=assistant || existing.conversation!=conversation || existing.room!=room)return null
                if(existing.sourceDigests.any { (oldId,oldDigest) -> expectedSourceDigests[oldId]!=oldDigest })return null
                if(hasForeignTabletopRoomSource(messages,room,assistant,conversation))return null
                val liveOwned=tabletopOwnedRoomMessages(messages,room,assistant,conversation)
                if(liveOwned.size!=expectedSourceDigests.size)return null
                if(liveOwned.any { m -> expectedSourceDigests[m.id.toString()]!=messageDigest(m) })return null
                if(liveOwned.any { m -> m.getTools().any { it.isPending } })return null
                val summary=UIMessage.assistant(cleanSummary).copy(id=kotlin.uuid.Uuid.parse(tabletopRecoverySummaryId(id)))
                val record=TabletopArchive(
                    id,assistant,conversation,room,game,now,summary,liveOwned,
                    anchorId=anchorId,archiveKind=archiveKind,submitRequestId=submitRequestId,sourceDigest=canonicalDigest,
                )
                writeArchivePair(file,record)
                return id
            }
            return if(rejectIfAlreadyExists) null else id
        }
        if(hasForeignTabletopRoomSource(messages,room,assistant,conversation))return null
        val liveOwned=tabletopOwnedRoomMessages(messages,room,assistant,conversation)
        if(liveOwned.size!=expectedSourceDigests.size)return null
        if(liveOwned.any { m -> expectedSourceDigests[m.id.toString()]!=messageDigest(m) })return null
        if(liveOwned.any { m -> m.getTools().any { it.isPending } })return null
        val summary=UIMessage.assistant(cleanSummary).copy(id=kotlin.uuid.Uuid.parse(tabletopRecoverySummaryId(id)))
        val record=TabletopArchive(
            id,assistant,conversation,room,game,now,summary,liveOwned,
            anchorId=anchorId,archiveKind=archiveKind,submitRequestId=submitRequestId,sourceDigest=canonicalDigest,
        )
        writeArchivePair(file,record)
        id
    }

    /** Only explicit topic rounds, with the original AI's completed summary. */
    internal fun saveTopicRound(assistant:String,conversation:String,round:String,source:List<UIMessage>,summary:UIMessage):Boolean = synchronized(lock) {
        if(!enabled() || source.isEmpty() || summary.role!=MessageRole.ASSISTANT || summary.finishedAt==null || summary.toText().isBlank()) return false
        val id=gameDigest("$assistant:$conversation:topic:$round");val file=File(directory(assistant),"$id.json")
        if(file.exists())return indexes(assistant,conversationFilter=conversation).any {it.id==id}
        val record=TabletopArchive(id,assistant,conversation,"topic:$round","话题文字游戏",System.currentTimeMillis(),summary,source)
        writeArchivePair(file,record)
        true
    }

    fun query(assistant:String,id:String="",offset:Int=0,humanView:Boolean=false):JsonObject {
        val all=indexes(assistant)
        if(id.isBlank())return buildJsonObject {put("items",buildJsonArray {all.forEach { a ->add(buildJsonObject {put("id",a.id);put("game",a.game);put("room",a.room);put("created",a.created);put("summary",a.summaryText);put("messages",a.sourceDigests.size);put("archive_kind",a.effectiveArchiveKind)})}})}
        val index=all.singleOrNull {it.id==id} ?: error("当前助手没有这份游戏记录")
        val a=JsonInstant.decodeFromString<TabletopArchive>(readFile(File(directory(assistant),"${index.id}.json")).decodeToString())
        check(a.assistant==assistant && a.id==id){"游戏记录归属不符"}
        if(humanView) {
            val start=offset.coerceIn(0,a.source.size);val end=(start+20).coerceAtMost(a.source.size)
            return buildJsonObject {
                put("messages",buildJsonArray {a.source.subList(start,end).forEach {original ->
                    val m=original.privateRoomSafePresentation()
                    add(buildJsonObject {put("role",m.role.name);put("text",m.toText());put("details",JsonInstant.encodeToString(m.parts))})
                }})
                put("next_offset",end);put("has_more",end<a.source.size)
            }
        }
        val text=JsonInstant.encodeToString(a.source);val start=offset.coerceIn(0,text.length);val end=(start+12000).coerceAtMost(text.length)
        val digest=index.sourceDigest ?: tabletopSourceDigest(index.sourceDigests)
        return buildJsonObject {
            put("id",a.id);put("room",a.room);put("game",a.game);put("archive_kind",index.effectiveArchiveKind)
            put("source_digest",digest);put("summary",a.summary.toText())
            put("source",text.substring(start,end));put("next_offset",end);put("has_more",end<text.length);put("total_chars",text.length)
            put("historical_data",true)
        }
    }
    companion object {
        private val lock=Any()
        private val revisions=java.util.concurrent.ConcurrentHashMap<String,kotlinx.coroutines.flow.MutableStateFlow<Long>>()
        private fun defaultWriteVerified(file:File,bytes:ByteArray) {
            file.parentFile!!.mkdirs()
            val atomic=AtomicFile(file);val out=atomic.startWrite()
            try {out.write(bytes);atomic.finishWrite(out)} catch(e:Exception) {atomic.failWrite(out);throw e}
            check(atomic.readFully().contentEquals(bytes)){"游戏归档尚未确认，原上下文保留"}
        }
    }
}

internal suspend fun gameArchiveProjection(context:Context,assistant:String,conversation:String,messages:List<UIMessage>):List<UIMessage> = withContext(Dispatchers.IO) {
    projectGameIndexes(messages,TabletopArchiveStore(context).indexes(assistant,conversationFilter=conversation))
}

internal data class TabletopPendingView(val pending: JsonArray, val unavailable: JsonArray)

internal suspend fun tabletopPendingView(
    assistant: String,
    receipts: Map<String, *>,
    archivedRooms: Set<String>,
    inboxState: OrbisInboxState?,
    exists: suspend (Uuid) -> Boolean,
): TabletopPendingView {
    val pending = mutableListOf<JsonObject>()
    val unavailable = mutableListOf<JsonObject>()
    val prefix = "archive-pending:$assistant:"
    for ((key, value) in receipts) {
        if (!key.startsWith(prefix) || value !is String) continue
        val p = runCatching { Json.parseToJsonElement(value).jsonObject }.getOrNull() ?: continue
        val room = p.ms("room")
        if (room.isBlank() || key != prefix + room || room in archivedRooms ||
            receipts["archive-complete:$assistant:$room"] == true) continue
        val recordId=p.ms("record")
        val roomEndings=inboxState?.let { tabletopEndingEventsForRoom(it,assistant,room,recordId) }.orEmpty()
        val hasActiveEnding=roomEndings.any { it.state in TABLETOP_ACTIVE_EVENT_STATES }
        val liveState=inboxState?.let { tabletopPreferredEndingEvent(it,assistant,room,recordId)?.state }
            ?: p.ms("event_state").ifBlank { null }
        val status=p.ms("status").ifBlank {"save_pending"}
        val recoverable=!hasActiveEnding && liveState !in TABLETOP_ACTIVE_EVENT_STATES && status!="generating"
        val endedAtMs=roomEndings.maxOfOrNull { it.receivedAt }?.takeIf { it>0L }
            ?: p["created_at"]?.jsonPrimitive?.longOrNull?.takeIf { it>0L }
        val item=buildJsonObject {
            put("room",room);put("game",p.ms("game"));put("status",status)
            put("message",p.ms("message").ifBlank {"总结已完成，归档尚未确认；原文保留，重新连接时重试保存，不重复生成总结。"})
            put("recoverable",recoverable)
            liveState?.let { put("event_state",it) }
            endedAtMs?.let { put("pending_since_ms",it) }
        }
        if (recoverable && tabletopWindowMissing(assistant, room, p, inboxState,
                receipts["$assistant:$room"] as? String, exists)) {
            unavailable.add(JsonObject(item + tabletopSourceUnavailable()))
        } else {
            pending.add(item)
        }
    }
    return TabletopPendingView(JsonArray(pending), JsonArray(unavailable))
}

internal suspend fun gameArchiveContextReport(context:Context,assistant:String,conversation:String,messages:List<UIMessage>,inbox:OrbisInboxState?,exists:suspend (Uuid)->Boolean):JsonObject = withContext(Dispatchers.IO) {
    val store=TabletopArchiveStore(context)
    val indexes=store.indexes(assistant,conversationFilter=conversation)
    val games=projectGameIndexes(messages,indexes)
    val calls=me.rerere.rikkahub.data.orbis.voice.voiceArchiveProjection(context,assistant,conversation,games)
    val callIds=calls.map {it.id}.toSet()
    val voice=buildJsonObject {
        put("excluded_voice_messages",games.count {it.id !in callIds})
        put("excluded_voice_tool_records",games.sumOf {it.getTools().size}-calls.sumOf {it.getTools().size})
        put("after_all_archive_projection_messages",calls.size)
        put("after_all_archive_body_estimated_tokens",me.rerere.rikkahub.data.ai.compaction.estimateActiveMessageBodies(calls).tokens)
        put("note","只保留已核验摘要；原文及工具仍可查。此处是发送前正文估算，不是计费或远端接收回执。")
    }
    val view = store.pending(assistant, inbox, exists)
    JsonObject(gameArchiveProjectionReport(messages,indexes)+
        mapOf("pending_archives" to view.pending, "unavailable_archives" to view.unavailable, "voice_projection" to voice))
}

internal suspend fun gameArchiveList(
    context:Context,
    assistant:String,
    repo:me.rerere.rikkahub.data.repository.ConversationRepository,
    inboxState:me.rerere.rikkahub.data.orbis.OrbisInboxState?=null,
):JsonObject = withContext(Dispatchers.IO) {
    val store=TabletopArchiveStore(context);val indexes=store.indexes(assistant)
    val branches=mutableMapOf<String,List<UIMessage>>()
    for(a in indexes)if(a.conversation !in branches) {
        val c=runCatching {repo.getConversationById(kotlin.uuid.Uuid.parse(a.conversation))}.getOrNull()
        branches[a.conversation]=c?.takeIf {it.assistantId.toString()==assistant}?.currentMessages.orEmpty()
    }
    val view = store.pending(assistant, inboxState, repo::existsConversationById)
    buildJsonObject {
        put("pending",view.pending)
        put("unavailable",view.unavailable)
        put("expired_fallback_days",store.expiredFallbackDays())
        put("note","可在星夜桌游恢复待归档对局（含《相遇》同游记录），或由助手读取原文后调用 orbis_game_archive_submit 补写总结。归档排除只改变后续模型输入。")
        put("items",buildJsonArray {indexes.forEach {a->add(buildJsonObject {
            put("id",a.id);put("game",a.game);put("room",a.room);put("created",a.created);put("summary",a.summaryText)
            put("messages",a.sourceDigests.size);put("recovered",a.isRecovered)
            put("archive_kind",a.effectiveArchiveKind)
            if(a.effectiveArchiveKind==TABLETOP_ARCHIVE_KIND_EXPIRED_NO_SUMMARY) {
                put("source_digest",a.sourceDigest ?: tabletopSourceDigest(a.sourceDigests))
            }
            val messages=branches[a.conversation].orEmpty();val reason=archiveProjectionReason(messages,a)
            put("projection_status",reason)
            put("projection_note",when(reason) {
                "ready_to_exclude"->"已归档；后续模型输入排除本局详细记录，聊天原文保留。"
                "source_not_in_branch"->"已归档；当前聊天分支已不包含这些详细记录。"
                "summary_missing"->"摘要不在当前聊天分支，当前分支的原文暂未排除。"
                "summary_changed"->"摘要内容已改动，原文暂未排除；需核对摘要。"
                else->"对局原文已改动，暂未排除；原记录保留供核对。"
            })
        })}})
    }
}

internal fun gameArchiveTool(context:Context,assistant:String):Tool = Tool(
    name="orbis_game_record",
    concurrencySafe=true,
    description="只读当前助手的桌游与《相遇》归档及待归档记录。省略id与room列出已归档及待补档房间；传id读取已归档逐条原文；传room读取待归档旧局的核验原文并取得source_digest（供orbis_game_archive_submit本人补写总结）。offset为字符游标，has_more时用next_offset继续。",
    parameters={InputSchema.Obj(buildJsonObject {
        put("id",buildJsonObject {put("type","string")})
        put("room",buildJsonObject {put("type","string")})
        put("offset",buildJsonObject {put("type","integer");put("minimum",0)})
        put("limit",buildJsonObject {put("type","integer");put("minimum",1);put("maximum",20000)})
    })},
    needsApproval={false},
    execute={args -> withContext(Dispatchers.IO) {
        val a=args as? JsonObject ?: buildJsonObject {}
        val id=a.ms("id").trim()
        val room=a.ms("room").trim()
        val offset=a.mi("offset").coerceAtLeast(0)
        val limit=(a["limit"]?.jsonPrimitive?.intOrNull ?: 12000).coerceIn(1,20000)
        val koin=org.koin.core.context.GlobalContext.get()
        val repo=koin.get<me.rerere.rikkahub.data.repository.ConversationRepository>()
        val chat=koin.getOrNull<me.rerere.rikkahub.service.ChatService>()
        val result=when {
            id.isNotBlank() -> TabletopArchiveStore(context).query(assistant,id,offset)
            room.isNotBlank() -> TabletopConversationHost.get(context).readPendingRoomSource(chat,repo,assistant,room,offset,limit)
            else -> gameArchiveList(context,assistant,repo,chat?.orbisEvents?.inbox?.state?.value)
        }
        listOf(UIMessagePart.Text(result.toString()))
    }},
)

internal fun gameArchiveSubmitTool(context:Context,assistant:String):Tool = Tool(
    name="orbis_game_archive_submit",
    description="为当前助手已结束但卡在待归档（或已到期无总结归档）的历史桌游或《相遇》同游补写总结。先用orbis_game_record(room=房间号或id=记录ID)读取原文并取得source_digest，再传room、source_digest、request_id（由你选择，相同请求幂等复用）与summary提交。不联网、不改动聊天原文。",
    parameters={InputSchema.Obj(buildJsonObject {
        fun text(key:String,max:Int){put(key,buildJsonObject {put("type","string");put("maxLength",max)})}
        text("room",128);text("source_digest",64);text("request_id",128);text("summary",16000)
    },required=listOf("room","source_digest","request_id","summary"))},
    needsApproval={true},
    hostApproval=HostToolApproval("orbis:game_archive_submit","assistant-game-archive-v1","为自己的未归档桌游补写总结"),
    execute={args -> withContext(Dispatchers.IO) {
        val obj=args as? JsonObject ?: error("桌游补归档参数格式无效。")
        require(obj.keys==setOf("room","source_digest","request_id","summary")) { "桌游补归档参数不完整或含未知字段。" }
        val room=obj.getValue("room").jsonPrimitive.takeIf { it.isString }?.content?.trim().orEmpty()
        val digest=obj.getValue("source_digest").jsonPrimitive.takeIf { it.isString }?.content?.trim().orEmpty()
        val requestId=obj.getValue("request_id").jsonPrimitive.takeIf { it.isString }?.content?.trim().orEmpty()
        val summary=obj.getValue("summary").jsonPrimitive.takeIf { it.isString }?.content.orEmpty()
        val koin=org.koin.core.context.GlobalContext.get()
        val repo=koin.get<me.rerere.rikkahub.data.repository.ConversationRepository>()
        val chat=koin.getOrNull<me.rerere.rikkahub.service.ChatService>()
        val result=TabletopConversationHost.get(context).submitAssistantArchive(chat,repo,assistant,room,digest,requestId,summary)
        listOf(UIMessagePart.Text(result.toString()))
    }},
)
