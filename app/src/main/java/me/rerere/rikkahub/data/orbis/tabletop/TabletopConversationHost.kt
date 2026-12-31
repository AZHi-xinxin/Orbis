package me.rerere.rikkahub.data.orbis.tabletop

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.orbis.market.ms
import me.rerere.rikkahub.data.orbis.market.mi
import me.rerere.rikkahub.data.orbis.OrbisInboxEvent
import me.rerere.rikkahub.data.orbis.OrbisEventBinding
import me.rerere.rikkahub.data.orbis.OrbisIncomingEvent
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.data.repository.ConversationRepository
import kotlin.uuid.Uuid

internal data class TabletopCompanionState(val enabled:Boolean=false,val message:String="和当前助手一起入席，沿用你们的聊天与记忆。")

internal data class TabletopActiveSessionSummary(
    val assistantId: String,
    val room: String,
    val gameKind: String,
    val conversationId: String?,
)

/** Adds game tools to the chosen assistant's normal chats. Never copies or replaces its identity. */
internal class TabletopConversationHost private constructor(context:Context) {
    private val appContext=context.applicationContext
    private val prefs by lazy { context.applicationContext.getSharedPreferences("tabletop-assistant-chats-v1",0) }
    private val bindings=mutableMapOf<String,TabletopConversationBinding>()
    private val clients=mutableMapOf<String,TabletopGameApi>()
    private val restoring=Mutex()
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val listeners=mutableMapOf<String,Job>()
    private var archiveRecovery:Job?=null
    private val recoveryLocks=java.util.concurrent.ConcurrentHashMap<String,Mutex>()
    private val states=mutableMapOf<String,MutableStateFlow<TabletopCompanionState>>()
    private val activeSessionsFlow=MutableStateFlow<List<TabletopActiveSessionSummary>>(emptyList())
    val activeSessions:StateFlow<List<TabletopActiveSessionSummary>> = activeSessionsFlow.asStateFlow()
    init { refreshActiveSessions() }
    @Synchronized fun refreshActiveSessions() {
        val result=linkedMapOf<String,TabletopActiveSessionSummary>()
        val now=System.currentTimeMillis()
        for((assistant,binding) in bindings) {
            if(!binding.connected(now)) continue
            val kind=clients[assistant]?.gameKind ?: prefs.getString("game:$assistant:${binding.room}","tabletop") ?: "tabletop"
            result[assistant]=TabletopActiveSessionSummary(assistant,binding.room,kind,binding.conversationId)
        }
        for((key,value) in prefs.all) {
            if(!key.startsWith("active:") || value !is String || value.isBlank()) continue
            val assistant=key.removePrefix("active:")
            if(assistant in result) continue
            val kind=prefs.getString("game:$assistant:$value","tabletop") ?: "tabletop"
            val conv=prefs.getString("$assistant:$value",null)
            result[assistant]=TabletopActiveSessionSummary(assistant,value,kind,conv)
        }
        activeSessionsFlow.value=result.values.toList()
    }
    @Synchronized fun state(assistant:String)=states.getOrPut(assistant){MutableStateFlow(TabletopCompanionState())}
    @Synchronized fun report(assistant:String,message:String) { state(assistant).value=state(assistant).value.copy(message=message) }
    @Synchronized fun hasAutomatic()=bindings.values.any { it.automatic } || prefs.all.any { (k,v)->
        k.startsWith("active:") && v is String && prefs.getBoolean("automatic:${k.removePrefix("active:")}:$v",true)
    }
    @Synchronized fun pauseAll() {
        for((key,value) in prefs.all)if(key.startsWith("active:") && value is String)
            prefs.edit().putBoolean("automatic:${key.removePrefix("active:")}:$value",false).apply()
        bindings.keys.toList().forEach { setAutomatic(it,false) }
    }
    companion object {
        @Volatile private var instance:TabletopConversationHost?=null
        fun get(context:Context)=instance?:synchronized(this){instance?:TabletopConversationHost(context).also{instance=it}}
    }
    @Synchronized fun current(assistant:String)=bindings[assistant]?.takeIf { it.connected(System.currentTimeMillis()) }
    fun saved(assistant:String,room:String):String?=prefs.getString("$assistant:$room",null)
    @Synchronized fun boundConversationId(assistant:String):String? {
        val room=knownRoom(assistant) ?: return null
        return current(assistant)?.takeIf { it.room==room }?.conversationId ?: saved(assistant,room)
    }
    @Synchronized fun isBoundToConversation(assistant:String,conversationId:String?):Boolean =
        matchesPinnedTabletopConversation(boundConversationId(assistant),conversationId)
    private fun savedEnding(assistant:String,room:String):JsonObject?=
        prefs.getString("ending:$assistant:$room",null)?.let { Json.parseToJsonElement(it).jsonObject }
    @Synchronized fun bind(api:TabletopGameApi,conversation:String,title:String):TabletopConversationBinding {
        val old=current(api.assistantId)?.takeIf { it.room==api.room }
        if(clients[api.assistantId]!==api)listeners.remove(api.assistantId)?.cancel()
        val binding=TabletopConversationBinding(api.assistantId,conversation,api.room,title,
            old?.automatic ?: prefs.getBoolean("automatic:${api.assistantId}:${api.room}",true))
        clients[api.assistantId]=api;bindings[api.assistantId]=binding
        prefs.edit().putString("${api.assistantId}:${api.room}",conversation)
            .putString("active:${api.assistantId}",api.room).putString("game:${api.assistantId}:${api.room}",api.gameKind).apply()
        state(api.assistantId).value=state(api.assistantId).value.copy(enabled=binding.automatic)
        refreshActiveSessions()
        return binding
    }
    @Synchronized fun useConversation(assistant:String,conversation:String,title:String?=null) {
        val room=knownRoom(assistant)?:return
        bindings[assistant]?.takeIf { it.room==room }?.let { old ->
            bindings[assistant]=old.copy(conversationId=conversation,title=title ?: "当前聊天")
        }
        prefs.edit().putString("$assistant:$room",conversation).apply()
        refreshActiveSessions()
    }
    @Synchronized fun setAutomatic(assistant:String,enabled:Boolean) {
        current(assistant)?.let {
            bindings[assistant]=it.copy(automatic=enabled)
            prefs.edit().putBoolean("automatic:$assistant:${it.room}",enabled).apply()
            state(assistant).value=state(assistant).value.copy(enabled=enabled,
                message=if(enabled)"本局 AI 监听已开启，断线会自动重联。" else "本局 AI 已由你暂停，可随时重新开启。")
            if(!enabled)listeners.remove(assistant)?.cancel()
        }
    }
    @Synchronized fun setVisible(assistant:String,visible:Boolean) {
        current(assistant)?.let { bindings[assistant]=it.copy(awaySince=if(visible)null else it.awaySince ?: System.currentTimeMillis()) }
    }
    @Synchronized fun clear(assistant:String) {
        bindings[assistant]?.let { prefs.edit().remove("ending:$assistant:${it.room}").apply() }
        listeners.remove(assistant)?.cancel();bindings.remove(assistant);clients.remove(assistant)
        prefs.edit().remove("active:$assistant").apply();state(assistant).value=TabletopCompanionState()
        refreshActiveSessions()
    }
    /** Only a confirmed human leave receipt removes a mixed pair and its listeners. */
    @Synchronized fun confirmHumanLeave(api:TabletopClient,result:JsonObject) {
        if(result["left"]?.jsonPrimitive?.booleanOrNull!=true)return
        val room=api.room
        val paired=api.gameKind in SCOPED_TABLE_GAMES && result["paired_leave"]?.jsonPrimitive?.booleanOrNull==true
        val assistants=mutableSetOf(api.assistantId)
        if(paired) {
            assistants.addAll(bindings.values.filter { it.room==room }.map { it.assistantId })
            prefs.all.forEach { (key,value)->if(key.startsWith("active:") && value==room)assistants.add(key.removePrefix("active:")) }
        }
        for(assistant in assistants) {
            val client=clients[assistant] as? TabletopClient
            clear(assistant)
            prefs.edit().remove("ending:$assistant:$room").apply()
            client?.takeIf { it.room==room }?.forgetConnection()
        }
        api.forgetConnection()
    }
    @Synchronized fun invalidateConnection(api:TabletopClient,room:String) {
        // A late failure from an old request must not disconnect a newer room.
        if(api.room!=room)return
        if(current(api.assistantId)?.room==room)clear(api.assistantId)
        api.forgetConnection()
    }
    @Synchronized private fun finish(assistant:String) {
        bindings[assistant]?.let { bindings[assistant]=it.copy(automatic=false) }
        prefs.edit().remove("active:$assistant").apply()
        // The loop reports whether play ended or an unused waiting seat expired.
        state(assistant).value=state(assistant).value.copy(enabled=false)
        refreshActiveSessions()
    }
    @Synchronized private fun markArchiveComplete(assistant:String,room:String) {
        check(
            prefs.edit()
                .remove("archive-pending:$assistant:$room")
                .remove("ending-outbox:$assistant:$room")
                .putBoolean("archive-complete:$assistant:$room",true)
                .commit()
        ) {"归档状态尚未确认"}
    }
    @Synchronized private fun stopArchivedListener(assistant:String,room:String) {
        if(current(assistant)?.room==room) {
            listeners.remove(assistant)?.cancel()
            finish(assistant)
            report(assistant,"本局已归档，自动监听已收起。")
        } else if(prefs.getString("active:$assistant",null)==room) {
            prefs.edit().remove("active:$assistant").apply()
            refreshActiveSessions()
        }
    }
    @Synchronized private fun writePendingIfIncomplete(assistant:String,room:String,pending:JsonObject):Boolean {
        val key="archive-pending:$assistant:$room"
        if(prefs.getBoolean("archive-complete:$assistant:$room",false)) {
            prefs.edit().remove(key).apply();return true
        }
        check(prefs.edit().putString(key,pending.toString()).commit()) {"待归档状态尚未保存"}
        return false
    }
    private suspend fun archiveReply(chat:ChatService?,assistant:String,room:String,game:String,record:String):Boolean {
        val key="archive-pending:$assistant:$room"
        val store=TabletopArchiveStore(appContext)
        if(prefs.getBoolean("archive-complete:$assistant:$room",false)) {
            prefs.edit().remove(key).apply()
            // Reconcile if an already-in-flight official ending retry completed AFTER manual recovery
            // persisted a recovered archive: atomically upgrade to the official full-room archive.
            if(chat!=null) {
                val recovered=withContext(Dispatchers.IO) { store.indexes(assistant).firstOrNull { it.room==room && it.isRecovered } }
                if(recovered!=null) {
                    val inboxState=chat.orbisEvents.inbox.state.value
                    val event=tabletopPreferredEndingEvent(inboxState,assistant,room,record)
                        ?: chat.orbisEvents.inbox.get(record)?.takeIf { it.assistantId==assistant }
                    if(event!=null && event.assistantId==assistant &&
                        event.conversationId==recovered.conversation &&
                        gameArchiveSourceMatchesWindow(event.source,assistant,event.conversationId) &&
                        (event.state=="replied" || event.state=="unknown")) {
                        withContext(Dispatchers.IO) {
                            val conversation=runCatching { chat.readConversationForArchive(Uuid.parse(event.conversationId)) }.getOrNull()
                            if(conversation?.assistantId?.toString()==assistant) {
                                store.save(assistant,event.conversationId,room,game,conversation.currentMessages,event.id,requireAutoEnabled=false)
                            }
                        }
                    }
                }
            }
            return true
        }
        if(!prefs.getBoolean("summary-request:$assistant:$room",false)) {
            prefs.edit().remove(key).apply();return true
        }
        val inboxState=chat?.orbisEvents?.inbox?.state?.value
        val event=inboxState?.let { tabletopPreferredEndingEvent(it,assistant,room,record) }
            ?: chat?.orbisEvents?.inbox?.get(record)?.takeIf { it.assistantId==assistant }
        val resolvedRecord=event?.id ?: record
        var sourceMissing=false
        if(event!=null && event.assistantId==assistant && gameArchiveSourceMatchesWindow(event.source,assistant,event.conversationId)) {
            val existing=withContext(Dispatchers.IO) {
                store.indexes(assistant).firstOrNull { it.id==store.archiveId(assistant,event.conversationId,room) }
            }
            if(existing!=null) {
                if(existing.isRecovered && chat!=null && (event.state=="replied" || event.state=="unknown")) {
                    withContext(Dispatchers.IO) {
                        val conversation=runCatching { chat.readConversationForArchive(Uuid.parse(event.conversationId)) }.getOrNull()
                        if(conversation?.assistantId?.toString()==assistant) {
                            store.save(assistant,event.conversationId,room,game,conversation.currentMessages,event.id,requireAutoEnabled=false)
                        }
                    }
                }
                markArchiveComplete(assistant,room)
                return true
            }
            if(!store.enabled()) {
                // Turning off auto-summary stops automatic archival AND lets the companion loop finish
                // cleanly instead of spinning every 15s, while preserving archive-pending for manual recovery.
                return true
            }
            if(chat!=null && (event.state=="replied" || event.state=="unknown")) {
                val present = try {
                    chat.tabletopWindowExists(Uuid.parse(event.conversationId))
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    null // Keep the receipt for retry without reading a stale session.
                }
                sourceMissing = present == false
                val saved = present == true && withContext(Dispatchers.IO) {
                    val conversation=runCatching { chat.readConversationForArchive(Uuid.parse(event.conversationId)) }.getOrNull()
                    conversation?.assistantId?.toString()==assistant &&
                        store.save(assistant,event.conversationId,room,game,conversation.currentMessages,event.id)
                }
                if(saved) {
                    markArchiveComplete(assistant,room)
                    return true
                }
            }
        }
        if(!store.enabled()) return true
        val eventState=event?.state
        val isReplied=eventState=="replied"
        val isActive=eventState in TABLETOP_ACTIVE_EVENT_STATES
        val existingCreatedAt=prefs.getString(key,null)?.let {
            runCatching { Json.parseToJsonElement(it).jsonObject["created_at"]?.jsonPrimitive?.longOrNull }.getOrNull()
        }?.takeIf { it>0L }
        val pendingCreatedAt=existingCreatedAt ?: event?.receivedAt?.takeIf { it>0L } ?: System.currentTimeMillis()
        val pending=buildJsonObject {
            put("record",resolvedRecord);put("game",game);put("assistant",assistant);put("room",room)
            put("status",if(isReplied)"save_pending" else "summary_pending")
            put("event_state",eventState ?: "missing")
            put("created_at",pendingCreatedAt)
            put("recoverable",!isActive)
            put("message",when {
                isReplied -> "总结已完成，摘要与带来源原文尚未确认匹配或写入；原文保留，稍后重试保存。"
                isActive -> "结束通知已保存，等待原助手完成总结（$eventState）；原文保留。"
                else -> "尚未确认原助手完成本局总结（${eventState ?: "回执未找到"}）；原文保留，可在星夜桌游→对局记录中手动恢复总结并归档，或让助手补写总结。"
            })
        }
        // Retain the receipt for a restored window, but stop polling this absent source.
        return writePendingIfIncomplete(assistant,room,pending) || sourceMissing
    }
    fun onEventCompleted(chat:ChatService,event:OrbisInboxEvent) {
        if(!isGameArchiveEventSource(event.source) || ":ended:" !in event.eventId)return
        val room=event.eventId.substringBefore(':')
        if(room.isBlank())return
        if(!prefs.getBoolean("summary-request:${event.assistantId}:$room",false) &&
            !prefs.contains("archive-pending:${event.assistantId}:$room") &&
            !prefs.getBoolean("archive-complete:${event.assistantId}:$room",false))return
        val fallbackGame = if (event.source.startsWith("encounter.")) "encounter" else "tabletop"
        val game=prefs.getString("game:${event.assistantId}:$room",fallbackGame) ?: fallbackGame
        scope.launch {
            try { archiveReply(chat,event.assistantId,room,game,event.id) }
            catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){ /* Durable pending stays intact for retry or manual recovery. */ }
        }
    }

    /**
     * Atomically persist a durable external-game ending summary outbox (with fixed `eventId`, `text`,
     * and `occurredAtMs`) BEFORE attempting inbox delivery, so transient `ChatService` absence or
     * delivery failure never loses the ending receipt and never replays game actions.
     */
    @Synchronized fun prepareExternalEndingOutbox(
        assistant: String,
        conversationId: String,
        room: String,
        game: String,
        eventId: String,
        text: String,
        occurredAtMs: Long,
    ): ExternalEndingOutbox? {
        if (assistant.isBlank() || conversationId.isBlank() || room.isBlank() || eventId.isBlank()) return null
        val outboxKey = "ending-outbox:$assistant:$room"
        if (prefs.getBoolean("archive-complete:$assistant:$room", false)) {
            prefs.edit().remove(outboxKey).apply()
            return null
        }
        prefs.getString(outboxKey, null)?.let { raw ->
            parseExternalEndingOutbox(raw)?.let { existing ->
                if (existing.assistant == assistant && existing.room == room) {
                    return existing
                }
            }
        }
        val outbox = ExternalEndingOutbox(
            assistant = assistant,
            conversationId = conversationId,
            room = room,
            game = game,
            eventId = eventId,
            text = text,
            occurredAtMs = occurredAtMs,
        )
        val payload = buildJsonObject {
            put("assistant", outbox.assistant)
            put("conversation", outbox.conversationId)
            put("room", outbox.room)
            put("game", outbox.game)
            put("event_id", outbox.eventId)
            put("text", outbox.text)
            put("occurred_at", outbox.occurredAtMs)
        }.toString()
        check(
            prefs.edit()
                .putString("$assistant:$room", conversationId)
                .putString("game:$assistant:$room", game)
                .putBoolean("summary-request:$assistant:$room", true)
                .putString(outboxKey, payload)
                .commit()
        ) { "归档待投递状态尚未保存" }
        return outbox
    }

    private fun parseExternalEndingOutbox(raw: String): ExternalEndingOutbox? {
        val obj = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
        val assistant = obj.ms("assistant")
        val conversationId = obj.ms("conversation")
        val room = obj.ms("room")
        val game = obj.ms("game").ifBlank { "encounter" }
        val eventId = obj.ms("event_id")
        val text = obj.ms("text")
        val occurredAt = obj["occurred_at"]?.jsonPrimitive?.longOrNull ?: 0L
        if (assistant.isBlank() || conversationId.isBlank() || room.isBlank() || eventId.isBlank() || text.isBlank()) return null
        return ExternalEndingOutbox(assistant, conversationId, room, game, eventId, text, occurredAt)
    }

    suspend fun flushExternalEndingOutbox(
        chat: ChatService?,
        outbox: ExternalEndingOutbox,
        repo: ConversationRepository? = null,
    ): Boolean {
        val lock = recoveryLocks.computeIfAbsent("outbox:${outbox.assistant}:${outbox.room}") { Mutex() }
        return lock.withLock {
            val outboxKey = "ending-outbox:${outbox.assistant}:${outbox.room}"
            val complete = synchronized(this) { prefs.getBoolean("archive-complete:${outbox.assistant}:${outbox.room}", false) }
            if (complete) {
                prefs.edit().remove(outboxKey).apply()
                return@withLock true
            }
            if (chat == null) return@withLock false
            val inboxState = chat.orbisEvents.inbox.state.value
            when (val action = resolveExternalEndingOutboxAction(outbox, archiveComplete = false, inboxState = inboxState)) {
                ExternalEndingOutboxAction.AlreadyCompleted -> {
                    prefs.edit().remove(outboxKey).apply()
                    true
                }
                is ExternalEndingOutboxAction.AttachExistingReceipt -> {
                    registerExternalEndingPending(
                        assistant = outbox.assistant,
                        conversationId = outbox.conversationId,
                        room = outbox.room,
                        game = outbox.game,
                        receipt = action.receipt,
                        chat = chat,
                    )
                    prefs.edit().remove(outboxKey).apply()
                    true
                }
                is ExternalEndingOutboxAction.DeliverNew -> {
                    val targetUuid = Uuid.parseOrNull(outbox.conversationId) ?: return@withLock false
                    if (repo != null) {
                        val exists = runCatching { repo.existsConversationById(targetUuid) }.getOrNull()
                        if (exists == false) return@withLock false
                    }
                    val source = if (outbox.game == "encounter") {
                        "encounter.${outbox.assistant}.${outbox.conversationId}"
                    } else {
                        "tabletop.${outbox.assistant}.${outbox.conversationId}"
                    }
                    chat.bindOrbisEvents(setOf(source), OrbisEventBinding(outbox.assistant, outbox.conversationId))
                    val receipt = chat.acceptOrbisEvent(
                        OrbisIncomingEvent(
                            event_id = outbox.eventId,
                            source = source,
                            text = outbox.text,
                            wake = true,
                            occurred_at = outbox.occurredAtMs,
                        ),
                    ).first
                    registerExternalEndingPending(
                        assistant = outbox.assistant,
                        conversationId = outbox.conversationId,
                        room = outbox.room,
                        game = outbox.game,
                        receipt = receipt,
                        chat = chat,
                    )
                    prefs.edit().remove(outboxKey).apply()
                    true
                }
            }
        }
    }

    private suspend fun flushExternalEndingOutboxes(chat: ChatService, repo: ConversationRepository) {
        val entries = prefs.all.filterKeys { it.startsWith("ending-outbox:") }.entries.take(24)
        for ((key, value) in entries) {
            val raw = value as? String ?: continue
            val outbox = parseExternalEndingOutbox(raw) ?: continue
            if (key != "ending-outbox:${outbox.assistant}:${outbox.room}") continue
            try {
                flushExternalEndingOutbox(chat, outbox, repo)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Keep durable outbox intact for next restore with exact original eventId.
            }
        }
    }

    /** Persist durable `archive-pending` receipt for an external ending event and kick recovery. */
    fun registerExternalEndingPending(
        assistant: String,
        conversationId: String,
        room: String,
        game: String,
        receipt: OrbisInboxEvent,
        chat: ChatService?,
    ) {
        if (assistant.isBlank() || conversationId.isBlank() || room.isBlank()) return
        synchronized(this) {
            if (prefs.getBoolean("archive-complete:$assistant:$room", false)) return
            val pending = buildJsonObject {
                put("record", receipt.id)
                put("game", game)
                put("assistant", assistant)
                put("room", room)
                put("status", "summary_pending")
                put("event_state", receipt.state)
                put("created_at", receipt.receivedAt.takeIf { it > 0L } ?: System.currentTimeMillis())
                put("recoverable", receipt.state !in TABLETOP_ACTIVE_EVENT_STATES)
                put("message", "结束通知已保存，等待原助手完成总结；原文保留。")
            }
            writePendingIfIncomplete(assistant, room, pending)
        }
        if (chat != null) recoverArchives(chat)
    }

    /** Durable admission check for `:ended:` summary events owned by external native games (e.g. Encounter). */
    @Synchronized fun acceptsExternalEndingEvent(event: OrbisInboxEvent): Boolean {
        if (!isGameArchiveEventSource(event.source) || ":ended:" !in event.eventId) return false
        if (!gameArchiveSourceMatchesWindow(event.source, event.assistantId, event.conversationId)) return false
        val room = event.eventId.substringBefore(':')
        if (room.isBlank()) return false
        if (!prefs.getBoolean("summary-request:${event.assistantId}:$room", false)) return false
        if (prefs.getBoolean("archive-complete:${event.assistantId}:$room", false)) return false
        val savedConv = saved(event.assistantId, room)
        return savedConv == null || savedConv == event.conversationId
    }
    private suspend fun missingPendingSource(
        repo: ConversationRepository,
        assistant: String,
        room: String,
        pending: JsonObject?,
        inbox: me.rerere.rikkahub.data.orbis.OrbisInboxState,
    ) = pending != null && !isActivePlayingRoomLocked(assistant,room) &&
        !prefs.getBoolean("archive-complete:$assistant:$room",false) &&
        tabletopWindowMissing(assistant, room, pending, inbox, saved(assistant,room), repo::existsConversationById)

    suspend fun recoverPendingArchive(chat:ChatService,repo:ConversationRepository,assistant:String,room:String):JsonObject {
        require(assistant.isNotBlank() && room.isNotBlank()) { "缺少待恢复对局的房间标识。" }
        val lock=recoveryLocks.computeIfAbsent("$assistant:$room") { Mutex() }
        return lock.withLock {
            val key="archive-pending:$assistant:$room"
            val store=TabletopArchiveStore(appContext)
            val pendingObj=prefs.getString(key,null)?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
            val hasRequest=pendingObj!=null || prefs.getBoolean("summary-request:$assistant:$room",false) ||
                prefs.getBoolean("archive-complete:$assistant:$room",false)
            val inboxState=chat.orbisEvents.inbox.state.value
            val hasInboxEnding=tabletopEndingEventsForRoom(inboxState,assistant,room,pendingObj?.ms("record")).isNotEmpty()
            check(hasRequest || hasInboxEnding) { "未找到这局待恢复的归档记录。" }
            val game=pendingObj?.ms("game")?.takeIf { it.isNotBlank() }
                ?: prefs.getString("game:$assistant:$room","tabletop") ?: "tabletop"
            if (missingPendingSource(repo,assistant,room,pendingObj,inboxState))
                return@withLock tabletopSourceUnavailable()
            val outcome=recoverPendingTabletopArchive(
                assistant=assistant,
                room=room,
                game=game,
                pendingRecordId=pendingObj?.ms("record")?.takeIf { it.isNotBlank() },
                savedConversationId=saved(assistant,room),
                loadInboxState={ chat.orbisEvents.inbox.state.value },
                loadConversation={ convId ->
                    runCatching { chat.readConversationForArchive(Uuid.parse(convId)) }.getOrNull()
                        ?: runCatching { repo.getConversationById(Uuid.parse(convId)) }.getOrNull()
                },
                hasExistingArchive={ convId -> store.hasArchive(assistant,convId,room) },
                saveExistingEndingSummary={ convId,messages,endingRec ->
                    store.save(assistant,convId,room,game,messages,endingRec,requireAutoEnabled=false)
                },
                saveRecoveredSummary={ convId,messages,digests,anchorId,summaryText ->
                    store.saveRecovered(assistant,convId,room,game,messages,digests,anchorId,summaryText)
                },
                generateSummary={ transcript,kind -> chat.generateTabletopRecoverySummary(assistant,transcript,kind) },
                isActivePlayingRoom={
                    synchronized(this@TabletopConversationHost) {
                        current(assistant)?.room==room &&
                            clients[assistant]?.latestStatus?.ms("stage")!="ended" &&
                            savedEnding(assistant,room)==null
                    }
                },
            )
            when(outcome) {
                is TabletopArchiveRecoveryOutcome.AlreadyArchived -> {
                    markArchiveComplete(assistant,room)
                    stopArchivedListener(assistant,room)
                    buildJsonObject {
                        put("ok",true);put("status","already_archived");put("id",outcome.archiveId)
                        put("message","这局已经完成归档，已清理残留待归档标记，未生成重复摘要。")
                    }
                }
                is TabletopArchiveRecoveryOutcome.ArchivedExistingSummary -> {
                    markArchiveComplete(assistant,room)
                    stopArchivedListener(assistant,room)
                    buildJsonObject {
                        put("ok",true);put("status","archived");put("id",outcome.archiveId)
                        put("reused_existing_summary",true)
                        put("message","已复用原结束轮的总结完成归档；原文保留可查。")
                    }
                }
                is TabletopArchiveRecoveryOutcome.ArchivedRecovered -> {
                    markArchiveComplete(assistant,room)
                    stopArchivedListener(assistant,room)
                    buildJsonObject {
                        put("ok",true);put("status","archived");put("id",outcome.archiveId)
                        put("recovered",true)
                        put("message","已完成旧局总结恢复与归档；后续请求将排除本局详细轮次，原文保留可查。")
                    }
                }
                is TabletopArchiveRecoveryOutcome.Failed -> tabletopArchiveFailure(outcome.code, outcome.message)
            }
        }
    }

    /**
     * Human-initiated dismissal of a stuck or unwanted pending tabletop archive reminder.
     * Never deletes chat messages or completed archive files; refuses while the game is still active.
     */
    suspend fun abandonPendingArchive(assistant: String, room: String): JsonObject {
        require(assistant.isNotBlank() && room.isNotBlank()) { "缺少待放弃对局的房间标识。" }
        val lock = recoveryLocks.computeIfAbsent("$assistant:$room") { Mutex() }
        return lock.withLock {
            if (isActivePlayingRoomLocked(assistant, room)) {
                return@withLock tabletopArchiveFailure(
                    "room_still_active",
                    "这局桌游仍在进行中，请先正常结束对局后再决定是否放弃待归档。",
                )
            }
            val pendingKey = "archive-pending:$assistant:$room"
            val summaryKey = "summary-request:$assistant:$room"
            val completeKey = "archive-complete:$assistant:$room"
            val store = TabletopArchiveStore(appContext)
            val alreadyArchived = prefs.getBoolean(completeKey, false) ||
                store.indexes(assistant).any { it.room == room }
            if (alreadyArchived) {
                prefs.edit().remove(pendingKey).putBoolean(completeKey, true).commit()
                stopArchivedListener(assistant, room)
                return@withLock buildJsonObject {
                    put("ok", true)
                    put("status", "already_archived")
                    put("message", "这局已有完整归档，已为你清理残留的待归档提醒。")
                }
            }
            val hadPending = prefs.contains(pendingKey) || prefs.contains(summaryKey)
            check(
                prefs.edit()
                    .remove(pendingKey)
                    .remove(summaryKey)
                    .putBoolean(completeKey, true)
                    .commit()
            ) { "放弃待归档状态未能保存，请稍后重试。" }
            stopArchivedListener(assistant, room)
            buildJsonObject {
                put("ok", true)
                put("status", if (hadPending) "abandoned" else "already_cleared")
                put("message", "已放弃这条待归档提醒；原聊天消息与已有归档均完整保留，不会删除。")
            }
        }
    }
    private fun isActivePlayingRoomLocked(assistant:String,room:String):Boolean {
        if (room.startsWith("encounter-") &&
            me.rerere.rikkahub.data.orbis.encounter.EncounterConversationHost.get(appContext).isActiveRun(assistant, room)
        ) {
            return true
        }
        return synchronized(this) {
            current(assistant)?.room==room &&
                clients[assistant]?.latestStatus?.ms("stage")!="ended" &&
                savedEnding(assistant,room)==null
        }
    }
    suspend fun readPendingRoomSource(
        chat:ChatService?,
        repo:ConversationRepository,
        assistant:String,
        room:String,
        offset:Int=0,
        limit:Int=12_000,
    ):JsonObject {
        require(assistant.isNotBlank() && room.isNotBlank()) { "缺少待读取对局的房间标识。" }
        val key="archive-pending:$assistant:$room"
        val store=TabletopArchiveStore(appContext)
        val pendingObj=prefs.getString(key,null)?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
        val inboxState=chat?.orbisEvents?.inbox?.state?.value ?: me.rerere.rikkahub.data.orbis.OrbisInboxState()
        val existingByRoom=withContext(Dispatchers.IO) { store.indexes(assistant).firstOrNull { it.room==room } }
        val hasRequest=pendingObj!=null || prefs.getBoolean("summary-request:$assistant:$room",false) ||
            existingByRoom!=null
        val hasInboxEnding=tabletopEndingEventsForRoom(inboxState,assistant,room,pendingObj?.ms("record")).isNotEmpty()
        check(hasRequest || hasInboxEnding) { "未找到这局待归档的历史对局记录。" }
        val game=pendingObj?.ms("game")?.takeIf { it.isNotBlank() }
            ?: existingByRoom?.game?.takeIf { it.isNotBlank() }
            ?: prefs.getString("game:$assistant:$room","tabletop") ?: "tabletop"
        if (existingByRoom == null && missingPendingSource(repo,assistant,room,pendingObj,inboxState))
            return tabletopSourceUnavailable()
        return readPendingTabletopSource(
            assistant=assistant,
            room=room,
            game=game,
            pendingRecordId=pendingObj?.ms("record")?.takeIf { it.isNotBlank() },
            savedConversationId=saved(assistant,room) ?: existingByRoom?.conversation,
            offset=offset,
            limit=limit,
            loadInboxState={ chat?.orbisEvents?.inbox?.state?.value ?: me.rerere.rikkahub.data.orbis.OrbisInboxState() },
            loadConversation={ convId ->
                runCatching { chat?.readConversationForArchive(Uuid.parse(convId)) }.getOrNull()
                    ?: runCatching { repo.getConversationById(Uuid.parse(convId)) }.getOrNull()
            },
            findExistingArchive={ convId -> store.findIndex(assistant,convId,room) },
            isActivePlayingRoom={ isActivePlayingRoomLocked(assistant,room) },
        )
    }
    suspend fun submitAssistantArchive(
        chat:ChatService?,
        repo:ConversationRepository,
        assistant:String,
        room:String,
        sourceDigest:String,
        requestId:String,
        summaryText:String,
    ):JsonObject {
        require(assistant.isNotBlank() && room.isNotBlank()) { "缺少待归档对局的房间标识。" }
        val lock=recoveryLocks.computeIfAbsent("$assistant:$room") { Mutex() }
        return lock.withLock {
            val key="archive-pending:$assistant:$room"
            val store=TabletopArchiveStore(appContext)
            val pendingObj=prefs.getString(key,null)?.let { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
            val inboxState=chat?.orbisEvents?.inbox?.state?.value ?: me.rerere.rikkahub.data.orbis.OrbisInboxState()
            val existingByRoom=withContext(Dispatchers.IO) { store.indexes(assistant).firstOrNull { it.room==room } }
            val hasRequest=pendingObj!=null || prefs.getBoolean("summary-request:$assistant:$room",false) ||
                existingByRoom!=null
            val hasInboxEnding=tabletopEndingEventsForRoom(inboxState,assistant,room,pendingObj?.ms("record")).isNotEmpty()
            check(hasRequest || hasInboxEnding) { "未找到这局待归档的历史对局记录。" }
            val game=pendingObj?.ms("game")?.takeIf { it.isNotBlank() }
                ?: existingByRoom?.game?.takeIf { it.isNotBlank() }
                ?: prefs.getString("game:$assistant:$room","tabletop") ?: "tabletop"
            if (existingByRoom == null && missingPendingSource(repo,assistant,room,pendingObj,inboxState))
                return@withLock tabletopSourceUnavailable()
            val outcome=submitAssistantTabletopArchive(
                assistant=assistant,
                room=room,
                game=game,
                sourceDigest=sourceDigest,
                requestId=requestId,
                summaryText=summaryText,
                pendingRecordId=pendingObj?.ms("record")?.takeIf { it.isNotBlank() },
                savedConversationId=saved(assistant,room) ?: existingByRoom?.conversation,
                loadInboxState={ chat?.orbisEvents?.inbox?.state?.value ?: me.rerere.rikkahub.data.orbis.OrbisInboxState() },
                loadConversation={ convId ->
                    runCatching { chat?.readConversationForArchive(Uuid.parse(convId)) }.getOrNull()
                        ?: runCatching { repo.getConversationById(Uuid.parse(convId)) }.getOrNull()
                },
                findExistingArchive={ convId -> store.findIndex(assistant,convId,room) },
                saveExistingEndingSummary={ convId,messages,endingRec ->
                    store.save(assistant,convId,room,game,messages,endingRec,requireAutoEnabled=false)
                },
                saveAssistantSummary={ convId,messages,digests,anchorId,cleanSummary,reqId,digest ->
                    store.saveRecovered(
                        assistant=assistant,
                        conversation=convId,
                        room=room,
                        game=game,
                        messages=messages,
                        expectedSourceDigests=digests,
                        anchorId=anchorId,
                        summaryText=cleanSummary,
                        archiveKind=TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT,
                        submitRequestId=reqId,
                        sourceDigest=digest,
                        allowReplaceExpiredNoSummary=true,
                        rejectIfAlreadyExists=true,
                    )
                },
                isActivePlayingRoom={ isActivePlayingRoomLocked(assistant,room) },
            )
            when(outcome) {
                is TabletopAssistantArchiveSubmitOutcome.Submitted -> {
                    markArchiveComplete(assistant,room)
                    stopArchivedListener(assistant,room)
                    buildJsonObject {
                        put("ok",true);put("status","archived");put("id",outcome.archiveId);put("room",room)
                        put("archive_kind",TABLETOP_ARCHIVE_KIND_ASSISTANT_SUBMIT)
                        put("archive_author","ASSISTANT_TOOL")
                        put("receipt_id",outcome.receiptId)
                        put("idempotent_replay",outcome.idempotentReplay)
                        put("source_preserved",true);put("network_request_sent",false)
                        put("message",if(outcome.idempotentReplay) "已复核同一笔补写归档回执，未重复写入。" else "已保存你补写的本局总结并完成归档；后续请求将排除本局详细轮次，聊天原文保留可查。")
                    }
                }
                is TabletopAssistantArchiveSubmitOutcome.ReusedOfficialSummary -> {
                    markArchiveComplete(assistant,room)
                    stopArchivedListener(assistant,room)
                    buildJsonObject {
                        put("ok",true);put("status","archived");put("id",outcome.archiveId);put("room",room)
                        put("archive_kind",TABLETOP_ARCHIVE_KIND_OFFICIAL)
                        put("reused_existing_summary",true)
                        put("source_preserved",true);put("network_request_sent",false)
                        put("message","原结束轮的总结已存在，已直接复用原总结完成归档；未重复生成摘要，原文保留可查。")
                    }
                }
                is TabletopAssistantArchiveSubmitOutcome.Failed -> tabletopArchiveFailure(outcome.code, outcome.message)
            }
        }
    }
    internal suspend fun sweepExpiredPendingArchives(
        chat:ChatService,
        repo:ConversationRepository,
        nowMs:Long=System.currentTimeMillis(),
    ):Int {
        val store=TabletopArchiveStore(appContext)
        if(!store.enabled()) return 0
        val fallbackDays=store.expiredFallbackDays()
        if(fallbackDays<=0) return 0
        var archivedCount=0
        var checked=0
        for((key,value) in prefs.all) {
            if(checked>=24) break
            if(!key.startsWith("archive-pending:")) continue
            val p=runCatching { Json.parseToJsonElement(value as String).jsonObject }.getOrNull() ?: continue
            val assistant=p.ms("assistant")
            val room=p.ms("room")
            if(assistant.isBlank() || room.isBlank() || key!="archive-pending:$assistant:$room") continue
            if(prefs.getBoolean("archive-complete:$assistant:$room",false)) {
                prefs.edit().remove(key).apply();continue
            }
            val game=p.ms("game").ifBlank { prefs.getString("game:$assistant:$room","tabletop") ?: "tabletop" }
            val recordId=p.ms("record").takeIf { it.isNotBlank() }
            val pendingCreatedAt=p["created_at"]?.jsonPrimitive?.longOrNull
            val lock=recoveryLocks.computeIfAbsent("$assistant:$room") { Mutex() }
            try {
                lock.withLock {
                    if(prefs.getBoolean("archive-complete:$assistant:$room",false)) {
                        prefs.edit().remove(key).apply();return@withLock
                    }
                    if(!store.enabled() || store.expiredFallbackDays()<=0) return@withLock
                    if(missingPendingSource(repo,assistant,room,p,chat.orbisEvents.inbox.state.value)) return@withLock
                    checked++
                    val outcome=archiveExpiredPendingTabletop(
                        assistant=assistant,
                        room=room,
                        game=game,
                        pendingRecordId=recordId,
                        pendingCreatedAtMs=pendingCreatedAt,
                        savedConversationId=saved(assistant,room),
                        fallbackDays=store.expiredFallbackDays(),
                        nowMs=nowMs,
                        loadInboxState={ chat.orbisEvents.inbox.state.value },
                        loadConversation={ convId ->
                            runCatching { chat.readConversationForArchive(Uuid.parse(convId)) }.getOrNull()
                                ?: runCatching { repo.getConversationById(Uuid.parse(convId)) }.getOrNull()
                        },
                        hasExistingArchive={ convId -> store.hasArchive(assistant,convId,room) },
                        saveExistingEndingSummary={ convId,messages,endingRec ->
                            store.save(assistant,convId,room,game,messages,endingRec,requireAutoEnabled=false)
                        },
                        saveExpiredNoSummary={ convId,messages,digests,anchorId,placeholder,digest ->
                            store.saveRecovered(
                                assistant=assistant,
                                conversation=convId,
                                room=room,
                                game=game,
                                messages=messages,
                                expectedSourceDigests=digests,
                                anchorId=anchorId,
                                summaryText=placeholder,
                                now=nowMs,
                                archiveKind=TABLETOP_ARCHIVE_KIND_EXPIRED_NO_SUMMARY,
                                sourceDigest=digest,
                                rejectIfAlreadyExists=true,
                            )
                        },
                        isActivePlayingRoom={ isActivePlayingRoomLocked(assistant,room) },
                    )
                    when(outcome) {
                        is TabletopExpiredFallbackOutcome.ArchivedOfficial,
                        is TabletopExpiredFallbackOutcome.ArchivedExpiredNoSummary,
                        is TabletopExpiredFallbackOutcome.AlreadyArchived -> {
                            markArchiveComplete(assistant,room)
                            stopArchivedListener(assistant,room)
                            archivedCount++
                        }
                        is TabletopExpiredFallbackOutcome.Skipped -> Unit
                    }
                }
            } catch(cancel:CancellationException) { throw cancel }
            catch(_:Exception) { /* Keep pending receipt intact for next restore or manual/AI recovery. */ }
        }
        return archivedCount
    }
    /** Only reuse host-confirmed completed endings. No model request, action replay or old wake. */
    private fun recoverArchives(chat:ChatService) {
        if(archiveRecovery?.isActive==true)return
        archiveRecovery=scope.launch {
            val state=chat.orbisEvents.inbox.state.value
            for((key,value) in prefs.all) {
                if(!key.startsWith("summary-request:") || value!=true)continue
                val ownerRoom=key.removePrefix("summary-request:");val assistant=ownerRoom.substringBefore(':');val room=ownerRoom.substringAfter(':')
                if(prefs.getBoolean("archive-complete:$assistant:$room",false))continue
                val event=tabletopPreferredEndingEvent(state,assistant,room) ?: continue
                try {archiveReply(chat,assistant,room,prefs.getString("game:$assistant:$room","tabletop") ?: "tabletop",event.id)}
                catch(cancel:CancellationException){throw cancel} catch(_:Exception){ /* Retry durable pending below. */ }
            }
            while(isActive) {
                val pending=prefs.all.filterKeys {it.startsWith("archive-pending:")}.values.toList()
                if(pending.isEmpty())break
                if(!TabletopArchiveStore(appContext).enabled())break
                var needsPoll=false
                val liveInbox=chat.orbisEvents.inbox.state.value
                for(value in pending)try {
                    val p=Json.parseToJsonElement(value as String).jsonObject
                    val assistant=p.ms("assistant");val room=p.ms("room");val rec=p.ms("record")
                    val archived=archiveReply(chat,assistant,room,p.ms("game"),rec)
                    if(!archived) {
                        val live=tabletopPreferredEndingEvent(liveInbox,assistant,room,rec)?.state
                        if(live in TABLETOP_ACTIVE_EVENT_STATES || live=="replied") needsPoll=true
                    }
                }catch(cancel:CancellationException){throw cancel} catch(_:Exception){ needsPoll=true }
                if(!needsPoll)break
                delay(15_000)
            }
        }
    }
    @Synchronized fun listen(assistant:String,chat:ChatService) {
        val api=clients[assistant]?:return
        val listeningRoom=api.room
        if(current(assistant)?.automatic!=true || listeners[assistant]?.isActive==true)return
        me.rerere.rikkahub.service.TabletopCompanionService.start(appContext)
        listeners[assistant]=scope.launch {
            TabletopCompanionLoop(api,
                enabled={current(assistant)?.let { it.automatic && it.room==api.room }==true},
                visible={current(assistant)?.awaySince==null},busy={chat.hasActiveGeneration()},
                eventState={chat.orbisEvents.inbox.get(it)?.state},
                restoreWake={key -> current(assistant)?.let { binding ->
                    latestHeartPrisonReceipt(chat.orbisEvents.inbox.state.value, assistant,
                        binding.source, api.room, key)
                }},
                quoteReceipt={seq -> current(assistant)?.let { binding ->
                    latestTabletopQuoteReceipt(chat.orbisEvents.inbox.state.value,assistant,
                        binding.source,api.room,seq)
                }},
                report={report(assistant,it)},
                finished={finish(assistant)},
                closed={if(api is TabletopClient)invalidateConnection(api,listeningRoom) else if(current(assistant)?.room==listeningRoom)clear(assistant)},
                loadEnding={savedEnding(assistant,api.room)},
                saveEnding={status -> check(prefs.edit().putString("ending:$assistant:${api.room}",status.toString()).commit()) { "结局暂未保存" }},
                restoreEnding={status -> tabletopEndingReceipt(chat.orbisEvents.inbox.state.value,assistant,api.room,status.mi("phase_version"))},
                archiveFinished={record -> archiveReply(chat,assistant,api.room,api.gameKind,record)},
                isArchiveComplete={prefs.getBoolean("archive-complete:$assistant:${api.room}",false)},
                deliver={id,status,cursor ->
                    val binding=current(assistant)?:error("本局助手已离席")
                    chat.bindOrbisEvents(setOf(binding.source),OrbisEventBinding(assistant,binding.conversationId))
                    val summarize=status.ms("stage")=="ended" && TabletopArchiveStore(appContext).enabled()
                    if(summarize)check(prefs.edit().putBoolean("summary-request:$assistant:${api.room}",true).commit())
                    val reminder=tabletopReminder(status,cursor).let { if(summarize)it.replace(WEREWOLF_COMMUNITY_RECAP,"")+"\n【本局自动总结】请以自己的口吻总结本局结果、关键片段与约定。\n" else it }
                    val receipt=chat.acceptOrbisEvent(OrbisIncomingEvent(event_id=id,source=binding.source,
                        text=reminder,occurred_at=System.currentTimeMillis())).first
                    if(summarize && !prefs.getBoolean("archive-complete:$assistant:${api.room}",false)) {
                        check(prefs.edit().putString("archive-pending:$assistant:${api.room}",buildJsonObject {
                            put("record",receipt.id);put("game",api.gameKind);put("assistant",assistant);put("room",api.room)
                            put("status","summary_pending");put("event_state",receipt.state)
                            put("created_at",receipt.receivedAt.takeIf { it>0L } ?: System.currentTimeMillis())
                            put("recoverable",receipt.state !in TABLETOP_ACTIVE_EVENT_STATES)
                            put("message","结束通知已保存，等待原助手完成总结；原文保留。")
                        }.toString()).commit()) {"待总结状态尚未保存"}
                    }
                    if(summarize)recoverArchives(chat)
                    receipt.id
                }).run()
        }
    }
    suspend fun restore(chat:ChatService,repo:ConversationRepository) {
        flushExternalEndingOutboxes(chat,repo)
        recoverArchives(chat)
        // A new table or a deliberate leave may replace the listener. Completed summaries
        // awaiting disk confirmation remain independent of that binding and never wake AI.
        for((key,value) in prefs.all.filterKeys {it.startsWith("archive-pending:")}.entries.take(24)) {
            try {
                val p=Json.parseToJsonElement(value as String).jsonObject
                archiveReply(chat,p.ms("assistant"),p.ms("room"),p.ms("game"),p.ms("record"))
            } catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){ /* Keep pending receipt and original chat for the next restore. */ }
        }
        sweepExpiredPendingArchives(chat,repo)
        for((key,value) in prefs.all) {
            if(!key.startsWith("active:") || value !is String)continue
            val assistant=key.removePrefix("active:");val room=value
            if(!prefs.getBoolean("automatic:$assistant:$room",true) || current(assistant)!=null)continue
            try {
                val conversation=saved(assistant,room)?:continue
                val target=repo.getConversationById(Uuid.parse(conversation))?.takeIf { it.assistantId.toString()==assistant }?:continue
                val ending=savedEnding(assistant,room)
                if(ending!=null && prefs.getBoolean("archive-complete:$assistant:$room",false)) {
                    prefs.edit().remove(key).apply();continue
                }
                val api:TabletopGameApi=if(ending!=null) savedTabletopEndingApi(assistant,room,ending)
                    else TabletopClient(appContext,assistant,prefs.getString("game:$assistant:$room","tabletop") ?: "tabletop").also { it.resume() }
                if(api.room!=room){prefs.edit().remove(key).apply();continue}
                bind(api,conversation,target.title);setVisible(assistant,false);listen(assistant,chat)
            }catch(cancel:CancellationException){throw cancel}
            catch(_:Exception){report(assistant,"暂未连接上圆桌，恢复网络后会继续重联。");throw java.io.IOException("tabletop_restore_unavailable")}
        }
    }
    @Synchronized fun accepts(event:OrbisInboxEvent)=current(event.assistantId)?.let {
        it.automatic && event.eventId.startsWith(it.room+":") &&
            !(":ended:" in event.eventId && prefs.getBoolean("archive-complete:${event.assistantId}:${it.room}",false))
    }==true
    suspend fun prepareWake(event:OrbisInboxEvent):Boolean {
        if(":ended:" in event.eventId) {
            val room=event.eventId.substringBefore(':')
            if(room.isNotBlank() && (prefs.getBoolean("archive-complete:${event.assistantId}:$room",false) ||
                    withContext(Dispatchers.IO) { TabletopArchiveStore(appContext).hasArchive(event.assistantId,event.conversationId,room) })) {
                return false
            }
        }
        val api=synchronized(this){clients[event.assistantId]} ?: return false
        if(api.gameKind !in SCOPED_TABLE_GAMES)return true
        if(!accepts(event))return false
        val status=savedEnding(event.assistantId,api.room) ?: try {
            api.game("script_status",asAi=true)
        }catch(e:me.rerere.rikkahub.data.orbis.market.MarketProblem) {
            if(e.status in setOf(404,410))return false
            throw e
        }
        return accepts(event) && (when(api.gameKind) {in CARD_TABLE_GAMES->cardTableEventMatchesTurn(event.eventId,api.room,status);"heartprison"->heartPrisonEventMatchesTurn(event.eventId,api.room,status);"drawguess"->drawGuessEventMatchesTurn(event.eventId,api.room,status);else->werewolfEventMatchesTurn(event.eventId,api.room,status)})
    }
    @Synchronized fun requireRoomAvailable(assistant:String,kind:String,room:String) {
        val old=knownRoom(assistant) ?: return
        val previous=clients[assistant]?.gameKind ?: prefs.getString("game:$assistant:$old","tabletop")
        check(previous==kind || savedEnding(assistant,old)!=null) { "这位助手还在另一种圆桌游戏中，请先回原桌结束并离席。" }
    }
    @Synchronized fun currentGameKind(assistant:String):String? = clients[assistant]?.gameKind
        ?: knownRoom(assistant)?.let { prefs.getString("game:$assistant:$it","tabletop") }
    private fun knownRoom(assistant:String):String? =
        current(assistant)?.room ?: prefs.getString("active:$assistant",null)

    private suspend fun connection(assistant:String,room:String):TabletopGameApi = restoring.withLock {
        synchronized(this) {
            check(knownRoom(assistant)==room) { "原桌连接已改变，请重新查询当前对局。" }
            clients[assistant]?.takeIf { it.room==room }?.let { api ->
                // Leaving the game page does not remove game tools from normal chat.
                bindings[assistant]?.let { bindings[assistant]=it.copy(awaySince=null) }
                return@withLock api
            }
        }
        val api:TabletopGameApi = savedEnding(assistant,room)?.let { savedTabletopEndingApi(assistant,room,it) }
            ?: TabletopClient(appContext,assistant,prefs.getString("game:$assistant:$room","tabletop") ?: "tabletop")
                .also { it.resumeExisting(room) }
        withContext(Dispatchers.Main.immediate) {
            synchronized(this@TabletopConversationHost) {
                check(knownRoom(assistant)==room) { "原桌连接已改变，请重新查询当前对局。" }
                // Another entry may have completed while the network request was in flight.
                clients[assistant]?.takeIf { it.room==room } ?: api.also {
                    bind(it,checkNotNull(saved(assistant,room)),"当前聊天")
                    if(current(assistant)?.automatic==true)
                        listen(assistant,org.koin.core.context.GlobalContext.get().get<ChatService>())
                }
            }
        }
    }

    @Synchronized fun tools(assistant:String,supportsImages:Boolean):List<Tool> {
        val room=knownRoom(assistant) ?: return emptyList()
        val kind=clients[assistant]?.gameKind ?: prefs.getString("game:$assistant:$room","tabletop") ?: "tabletop"
        // Registration is local and stable. Restore the existing connection when a tool
        // actually runs; temporary disconnection must not make valid tool names disappear.
        val api=object:TabletopGameApi {
            override val assistantId=assistant
            override val room=room
            override val gameKind=kind
            override val latestStatus get()=synchronized(this@TabletopConversationHost) { clients[assistant]?.latestStatus ?: buildJsonObject {} }
            override suspend fun game(path:String,body:JsonObject?,params:Map<String,String>,asAi:Boolean)=
                connection(assistant,room).game(path,body,params,asAi)
            override suspend fun roleImage(name:String)=connection(assistant,room).roleImage(name)
            override suspend fun reconcilePending()=connection(assistant,room).reconcilePending()
            override suspend fun restoreConnection() {
                val api=connection(assistant,room)
                api.restoreConnection()
                withContext(Dispatchers.Main.immediate) {
                    synchronized(this@TabletopConversationHost) {
                        check(knownRoom(assistant)==room && clients[assistant]===api) { "原桌连接已改变，请重新查询当前对局。" }
                        // Renew the connection only; a human-paused listener stays paused.
                        if(current(assistant)?.automatic==true)
                            listen(assistant,org.koin.core.context.GlobalContext.get().get<ChatService>())
                    }
                }
            }
            override fun pending(asAi:Boolean)=synchronized(this@TabletopConversationHost) { clients[assistant]?.pending(asAi) ?: false }
        }
        return tabletopTools(api,supportsImages,onLeave={synchronized(this) { if(knownRoom(assistant)==room)clear(assistant) }}) {
            synchronized(this) { check(knownRoom(assistant)==room) { "已离开这张圆桌，请回游戏重新连接。" } }
        }
    }
}
