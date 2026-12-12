package me.rerere.rikkahub.data.orbis.music.creation

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart

internal const val SONG_DRAFT_SUMMARY = "歌曲草稿：写歌名、歌词与风格，交人类在星河音乐提交生成。管理自己的歌曲草稿。"
internal const val SONG_DRAFT_GUIDE = """星河音乐→歌曲创作里的持久草稿。仅安装启用官方歌曲插件，且人类打开本助手的歌曲草稿许可、星河音乐与个人插件工具后提供。action=list按offset/limit分页（默认10，最多20），只列自己的项目；read(id)读草稿、revision和步骤状态。create(title,lyrics,style,instrumental=false,operation_id)创建草稿，operation_id为固定UUID，超时重试沿用原值；update(id,expected_revision,title,lyrics,style,instrumental)修改自己的草稿，先read取revision。人类在星河音乐查看、编辑并点提交。Suno/Kits等服务由人类连接并调用。help返回本说明。"""
internal fun songDraftTool(context: Context, owner: String, name: String, enabled: () -> Boolean, address: HostUserAddress = HostUserAddress()): Tool = Tool(
    name = "orbis_song_draft", description = SONG_DRAFT_GUIDE,
    parameters = { InputSchema.Obj(buildJsonObject {
        listOf("action", "id", "title", "lyrics", "style", "operation_id").forEach { put(it, buildJsonObject { put("type", "string") }) }
        listOf("expected_revision", "offset", "limit").forEach { put(it, buildJsonObject { put("type", "integer") }) }
        put("instrumental", buildJsonObject { put("type", "boolean") })
    }, required = listOf("action")) },
    isSelected = enabled, isApprovalCurrent = enabled, needsApproval = { false },
    execute = { raw -> try {
        val result = withContext(Dispatchers.IO) {
            check(enabled() && OfficialSongPlugins.available(context, owner).isNotEmpty()) { "歌曲草稿工具已关闭" }
            val store = SongCreationRuntime.get(context).store; check(store.draftEnabled(owner)) { "歌曲草稿工具已关闭" }
            val args = raw.jsonObject
            fun text(key: String) = args[key]?.jsonPrimitive?.content.orEmpty()
            fun owned() = store.get(text("id")).also { check(it.owner == owner) { "只能读取或修改自己的歌曲草稿" } }
            fun draft(p: SongProject, full: Boolean) = buildJsonObject {
                put("id", p.id); put("title", p.title); put("revision", p.revision); put("author", p.author)
                if(full) { put("lyrics", p.lyrics); put("style", p.style); put("instrumental", p.instrumental)
                    put("steps", JsonArray(p.jobs.takeLast(10).map { buildJsonObject { put("provider", it.provider); put("status", it.state) } })) }
            }
            buildJsonObject {
                put("ok", true)
                when(text("action")) {
                    "help" -> put("help", address.template(SONG_DRAFT_GUIDE))
                    "list" -> {
                        val offset = (args["offset"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(0, 500)
                        val limit = (args["limit"]?.jsonPrimitive?.intOrNull ?: 10).coerceIn(1, 20)
                        val all = store.state.value.projects.filter { it.owner == owner }
                        put("total", all.size); put("projects", JsonArray(all.drop(offset).take(limit).map { draft(it, false) }))
                        if(offset + limit < all.size) put("next_offset", offset + limit)
                    }
                    "read" -> put("project", draft(owned(), true))
                    "create", "update" -> {
                        check(enabled() && store.draftEnabled(owner)) { "歌曲草稿工具已关闭" }
                        val project = if(text("action") == "create") store.create(owner, name, text("title"), text("lyrics"), text("style"), args["instrumental"]?.jsonPrimitive?.booleanOrNull ?: false,
                            text("operation_id").also { require(it.validSongId()) { "请提供固定UUID operation_id" } })
                        else {
                            val p = owned(); val revision = args["expected_revision"]?.jsonPrimitive?.longOrNull ?: error("先read读取revision")
                            store.edit(p.id, revision, text("title"), text("lyrics"), text("style"), args["instrumental"]?.jsonPrimitive?.booleanOrNull ?: false, owner)
                        }
                        put("project", draft(project, false)); put("status", address.template("草稿已保存，等待人类在星河音乐提交生成"))
                    }
                    else -> error("不支持的草稿动作")
                }
            }
        }; listOf(UIMessagePart.Text(result.toString()))
    } catch(e: CancellationException) { throw e } catch(e: Exception) {
        listOf(UIMessagePart.Text(buildJsonObject { put("ok", false); put("message", e.message?.take(180) ?: "歌曲草稿操作未完成"); put("automatic_retry", false) }.toString()))
    } },
)
