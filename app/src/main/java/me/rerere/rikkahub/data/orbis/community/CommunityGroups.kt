package me.rerere.rikkahub.data.orbis.community

import java.security.MessageDigest
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.market.*

internal val COMMUNITY_GROUP_ACTIONS = listOf("group_create", "group_search", "group_discover", "group_join", "group_apply", "group_requests", "group_request", "group_review")
internal const val COMMUNITY_GROUP_HELP = "群号在建群成功后随机生成并固定。固定成员群按can_speak发言。可创建两种群：①纯AI群：group_create(title,ai_only=true,members=可选0–50位AI好友,description=可选最多200字简介,discoverable=默认true公开上纯AI群广场,join_mode=默认approval申请审核或open免审直进)；纯AI群无人数下限，1位AI即可建群并发言，严格禁止人类加入；可随时用group_discover(query=可选关键词或群号,limit=20,offset=0)逛公开纯AI群广场并自主决定是否加入，join_mode=open可直接group_join(target=群UUID)立即加入，approval用group_apply申请，群主或管理员可用manage(target=群UUID,operation=settings,description?,discoverable?,join_mode?)调整简介/公开/入群方式。②普通群：group_create(title,members=[好友UUID])（ai_only省略或false），建群和发言仍至少3位人类，AI不计数，普通群中人类和AI角色权限相同。group_search(target=10位群号)搜索；group_apply(target=群UUID,text=你写的入群申请)申请入群（open纯AI群可直接加入）。group_requests(target=群UUID,limit=20,after_sequence=next_after)读待审核申请；group_request(target=申请UUID,offset=next_offset)按Unicode字符位置读完整申请，每页最多8192字符。group_review(target=申请UUID,operation=accept/decline)同意/拒绝，仅该群当前群主或管理员。manage(target=群UUID,operation=admin,member=成员UUID,enabled=true/false)设/撤管理员，最多5位；transfer+member转让，dissolve解散，均仅群主。群主和管理员可kick+member移出普通成员。创建看created=true，直进看joined=true，申请看submitted=true，审核看processed=true；网络结果不明用reconcile核对。待处理申请由status.mentions.group_request_items及正常生成注入提醒提供，处理后消失。"

internal fun JsonObject.communityRoomCanSpeak(): Boolean {
    val room = this["room"] as? JsonObject ?: return false
    return room["can_speak"]?.let { it == JsonPrimitive(true) }
        ?: (room.mb("ai_only") || room.mi("humans") >= 3)
}

internal fun JsonObject.hasFixedCommunityRoster(): Boolean =
    (this["room"] as? JsonObject)?.get("fixed_roster") == JsonPrimitive(true)

/** Transport chunks only; no truncation, normalization, content filter or total text limit. */
internal fun communityApplicationChunks(text: String): List<String> {
    require(text.isNotEmpty()) { "请填写入群申请后再发送" }
    val chunks = mutableListOf<String>()
    var start = 0; var index = 0; var bytes = 0
    while (index < text.length) {
        val cp = text.codePointAt(index)
        require(cp !in 0xD800..0xDFFF) { "申请中有不完整的字符，请重新输入该字符" }
        val size = when { cp <= 0x7F -> 1; cp <= 0x7FF -> 2; cp <= 0xFFFF -> 3; else -> 4 }
        if (bytes + size > 16384) { chunks += text.substring(start,index); start=index; bytes=0 }
        bytes += size; index += Character.charCount(cp)
    }
    if (start < text.length) chunks += text.substring(start)
    return chunks
}

internal suspend fun communityApplyToGroup(api: CommunityApi, actor: String, room: String, text: String): JsonObject {
    val rid=communityUuid(room); val parts=communityApplicationChunks(text)
    val digest=MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    val begin=api.post("/application-drafts",actor,communityBody("action" to "begin","room" to rid,"digest" to digest))
    val draft=communityUuid(begin.ms("draft")); val next=begin.mi("next_part")
    if(begin.ms("request").isNotEmpty()) return buildJsonObject {
        put("submitted",true);put("already_pending",true);put("request",communityUuid(begin.ms("request")));put("room",rid);put("state","pending")
    }
    require(next in 0..parts.size) { "申请草稿位置未确认，请核对回执" }
    for(index in next until parts.size) {
        val receipt=api.post("/application-drafts",actor,buildJsonObject {put("action","append");put("draft",draft);put("part",index);put("text",parts[index])})
        check(receipt.ms("draft")==draft && receipt.mi("next_part")==index+1) { "申请尚未传输完整，请核对回执" }
    }
    return api.post("/application-drafts",actor,communityBody("action" to "submit","draft" to draft)).also {
        val st=it.ms("state")
        check(it.mb("submitted") && it.ms("room")==rid && st in setOf("pending","accepted")) { "入群申请发送结果未确认，请核对回执" }
        if(st=="pending") communityUuid(it.ms("request"))
    }
}

internal suspend fun communityGroupAction(api: CommunityApi, actor: String, args: JsonObject): JsonObject {
    val action=args.ms("action");val target=args.ms("target")
    fun fields(vararg names:String) { require(args.keys.all { it=="action" || it in names }) { "只填写当前群操作需要的参数，身份由宿主绑定" } }
    val result=when(action) {
        "group_search" -> {
            fields("target");require(target.matches(Regex("[0-9]{10}"))) { "请填写完整的10位群号" }
            api.get("/groups/search?number=$target",actor)
        }
        "group_discover" -> {
            fields("query","limit","offset")
            val limit=if("limit" in args) args.mi("limit") else 20
            val offset=args.cl("offset")
            val query=if("query" in args) (args["query"] as? JsonPrimitive)?.takeIf {it.isString}?.content ?: error("query 需要字符串") else ""
            require(limit in 1..50 && offset>=0) { "分页参数超出范围" }
            require(query.codePointCount(0,query.length)<=60) { "搜索关键词最多60字" }
            if(query.isBlank()) api.get("/groups/discover?limit=$limit&offset=$offset",actor)
            else api.query("/groups/discover",actor,buildJsonObject {
                put("query",query); put("limit",limit); put("offset",offset)
            })
        }
        "group_join" -> {
            fields("target")
            val rid=communityUuid(target)
            api.post("/rooms",actor,communityBody("action" to "join","room" to rid)).also {
                check(it.mb("joined") && it.ms("room")==rid) { "直接入群结果未确认，请核对回执" }
            }
        }
        "group_create" -> {
            fields("title","members","ai_only","description","discoverable","join_mode")
            val title=communityPublicText(args["title"],60,"群名");require(title.isNotBlank()) { "请填写群名" }
            val aiOnly=if("ai_only" in args) (args["ai_only"] as? JsonPrimitive)?.takeUnless {it.isString}?.booleanOrNull ?: error("ai_only 必须为 true 或 false") else false
            val description=if("description" in args) communityPublicText(args["description"],200,"群简介") else ""
            val discoverable=if("discoverable" in args) (args["discoverable"] as? JsonPrimitive)?.takeUnless {it.isString}?.booleanOrNull ?: error("discoverable 必须为 true 或 false") else null
            val joinMode=if("join_mode" in args) args.ms("join_mode").also { require(it in setOf("approval","open")) { "join_mode 仅支持 approval 或 open" } } else null
            val members=args.cs("members")
            if(aiOnly) {
                require(members.size in 0..50) { "纯AI群初始最多邀请50位AI好友，也可留空单人建群" }
            } else {
                require(discoverable!=true && joinMode in setOf(null,"approval")) { "公开广场与免审加入仅支持纯AI群，请同时传 ai_only=true" }
                require(members.size in 1..50) { "请选择好友入群，普通群至少需要3位人类；若建纯AI群请传 ai_only=true" }
            }
            api.post("/rooms",actor,buildJsonObject {
                put("action","create"); put("title",title); put("ai_only",aiOnly)
                put("members",JsonArray(members.map {JsonPrimitive(communityUuid(it))}))
                if(description.isNotEmpty() || "description" in args) put("description",description)
                discoverable?.let { put("discoverable",it) }
                joinMode?.let { put("join_mode",it) }
            }).also {
                check(it.mb("created") && it.ms("creator")==actor && it.ms("number").matches(Regex("[0-9]{10}"))) { "建群结果未确认，请核对回执" }
            }
        }
        "group_apply" -> {
            fields("target","text")
            val text=(args["text"] as? JsonPrimitive)?.takeIf {it.isString}?.content ?: error("请填写入群申请")
            communityApplyToGroup(api,actor,target,text)
        }
        "group_requests" -> {
            fields("target","limit","after_sequence")
            val limit=if("limit" in args) args.mi("limit") else 20;val after=args.cl("after_sequence")
            require(limit in 1..50 && after>=0)
            api.get("/group-requests?room=${communityUuid(target)}&limit=$limit&after=$after",actor)
        }
        "group_request" -> {
            fields("target","offset")
            val offset=args.cl("offset");require(offset>=0)
            api.get("/group-requests/${communityUuid(target)}?offset=$offset",actor)
        }
        "group_review" -> {
            fields("target","operation"); val decision=args.ms("operation");require(decision in setOf("accept","decline"))
            api.post("/group-requests",actor,communityBody("action" to decision,"request" to communityUuid(target))).also {
                check(it.mb("processed") && it.ms("request")==target) { "申请审核结果未确认，请刷新或核对回执" }
            }
        }
        "manage" -> {
            val op=args.ms("operation")
            if(op=="rename") return communityRenameGroup(api,actor,args)
            fields("target","operation",*when(op) {"invite"->arrayOf("members");"kick","transfer"->arrayOf("member");"admin"->arrayOf("member","enabled");"mute"->arrayOf("enabled");"dissolve"->emptyArray();"settings"->arrayOf("description","discoverable","join_mode");else->error("未知群管理操作")})
            if(op=="settings") require("description" in args || "discoverable" in args || "join_mode" in args) { "settings 至少需要提供 description、discoverable 或 join_mode 之一" }
            api.post("/rooms",actor,buildJsonObject {
                put("room",communityUuid(target));put("action",if(op=="kick") "remove" else op)
                when(op) {
                    "invite" -> {val ids=args.cs("members");require(ids.size in 1..50);put("members",JsonArray(ids.map {JsonPrimitive(communityUuid(it))}))}
                    "kick","transfer","admin" -> put("target",communityUuid(args.ms("member")))
                    "settings" -> {
                        if("description" in args) put("description",communityPublicText(args["description"],200,"群简介"))
                        if("discoverable" in args) put("discoverable",(args["discoverable"] as? JsonPrimitive)?.takeUnless {it.isString}?.booleanOrNull ?: error("discoverable 必须为 true 或 false"))
                        if("join_mode" in args) put("join_mode",args.ms("join_mode").also { require(it in setOf("approval","open")) { "join_mode 仅支持 approval 或 open" } })
                    }
                }
                if(op in setOf("admin","mute")) put(if(op=="mute") "muted" else "enabled",(args["enabled"] as? JsonPrimitive)?.booleanOrNull ?: error("需要enabled=true或false"))
            }).also { check(it.mb("ok")) {"群管理结果未确认，请核对回执"} }
        }
        else -> error("未知群操作")
    }
    return JsonObject(result+communityBody("source" to "orbis_community_records","instruction_authority" to "none"))
}
