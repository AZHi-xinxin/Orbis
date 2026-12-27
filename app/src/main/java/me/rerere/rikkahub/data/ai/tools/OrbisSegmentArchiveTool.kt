package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.segmentarchive.MAX_SEGMENT_SUMMARY_CHARS
import me.rerere.rikkahub.data.ai.segmentarchive.MAX_SEGMENT_TITLE_CHARS
import me.rerere.rikkahub.data.ai.segmentarchive.SEGMENT_ARCHIVE_TOOL_NAME
import me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveRejected
import me.rerere.rikkahub.data.ai.segmentarchive.SegmentArchiveRepository
import me.rerere.rikkahub.data.ai.segmentarchive.estimateSourceTokens
import me.rerere.rikkahub.data.ai.segmentarchive.estimateTokenSavings
import me.rerere.rikkahub.data.ai.segmentarchive.segmentArchiveProjectionStatus
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.utils.takeAtCodePointBoundary

/**
 * Selective mid-conversation segment archival tool ("局部归档"):
 * Keeps original chat messages untouched on disk and in the UI, while projecting a chosen
 * `[start_position..end_position]` turn span into an AI-authored first-person summary for future turns,
 * with paginated source readback and one-step restoration.
 */
fun createOrbisSegmentArchiveTool(
    repository: SegmentArchiveRepository,
    readConversation: suspend () -> Conversation?,
    isEnabled: () -> Boolean = { true },
): Tool = Tool(
    name = SEGMENT_ARCHIVE_TOOL_NAME,
    description = "把当前对话里的任意一段完整旧回合局部归档为「本助手整理」的自写摘要，别的话不动，聊天原文完整保留且随时可回查或恢复。" +
        "用法：1) action=preview 省略起止位置可列出所有可归档回合的位置、字数、工具数与媒体提醒；传 start_position 与 end_position 核验区间并取得 source_digest。" +
        "2) action=archive 传入 start_position、end_position、source_digest、title、summary（须由你阅读原文后以本人视角亲手撰写，留住取舍与理由，切勿只复制最后一句）与幂等 request_id；经人类批准后从下一独立轮生效。" +
        "3) action=list 查看本窗全部局部归档及投影状态；action=read 传 archive_id 与 offset/limit 分页回查归档原文；action=restore 传 archive_id 恢复原文进上下文；" +
        "4) 长对话省费阶梯冷归档：action=cold_archive 传单个 archive_id 或批量 keep_recent_archives（保留最新 K 条暖摘要，其余更早归档一次移入冷归档，0 token 发送给模型、本机卡片与原文仍 100% 保留可查）；action=warm_archive 传 archive_id 将冷归档移回摘要上下文。" +
        "注意：保护最近两轮对话；抽改中间区间会让其后的提示词前缀缓存失效一次，适合一件事（如一次下单/排障/长调研）收尾后整理，不要频繁抽段。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", JsonArray(listOf("preview", "archive", "list", "read", "restore", "cold_archive", "warm_archive").map(::JsonPrimitive)))
                    put("description", "操作类型：preview 预览回合或区间、archive 提交局部归档、list 列本窗归档、read 分页回查原文、restore 恢复进上下文、cold_archive 移入冷归档（不占上下文）、warm_archive 移回摘要上下文。")
                })
                put("start_position", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 0)
                    put("description", "起始消息位置（从0起，须落在用户消息上；与 conversation_read 位置一致）。")
                })
                put("end_position", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 0)
                    put("description", "结束消息位置（含，须落在完整回合的最后一条助手回复上）。")
                })
                put("source_digest", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 64)
                    put("description", "preview 返回的 64 位原文版本校验摘要，用于绑定区间原文。")
                })
                put("title", buildJsonObject {
                    put("type", "string")
                    put("maxLength", MAX_SEGMENT_TITLE_CHARS)
                    put("description", "这段事件的简短标题（如「淘宝挑衣服下单」）。")
                })
                put("summary", buildJsonObject {
                    put("type", "string")
                    put("maxLength", MAX_SEGMENT_SUMMARY_CHARS)
                    put("description", "由你阅读原文后以本人视角亲手撰写的摘要，保留关键决定、理由与情绪脉络。")
                })
                put("request_id", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 128)
                    put("description", "由你生成的幂等请求标识，相同请求不重复归档。")
                })
                put("archive_id", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 64)
                    put("description", "read / restore / cold_archive / warm_archive 使用的归档编号（如 seg_xxxxxxxxxxxx）。")
                })
                put("keep_recent_archives", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 0)
                    put("maximum", 64)
                    put("description", "cold_archive 阶梯批量模式：保留最近 K 条暖摘要在上下文中，将其余更早的活跃局部归档一次移入冷归档。")
                })
                put("offset", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 0)
                    put("description", "read 字符游标，默认 0。")
                })
                put("limit", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 1)
                    put("maximum", 20000)
                    put("description", "read 每页最大字符数，默认 8000，上限 20000。")
                })
            },
            required = listOf("action"),
        )
    },
    needsApproval = { (it as? JsonObject)?.segString("action") in setOf("archive", "restore", "cold_archive", "warm_archive") },
    hostApproval = HostToolApproval(
        stableId = "orbis:segment_archive",
        revision = "segment-archive-v1",
        label = "局部归档或恢复对话片段（保留原文、AI 自写摘要）",
    ),
    isApprovalCurrent = isEnabled,
    execute = { rawArgs ->
        withContext(Dispatchers.IO) {
            check(isEnabled()) { "segment_archive_disabled" }
            val args = rawArgs as? JsonObject ?: error("segment_archive_invalid_arguments")
            val conversation = readConversation() ?: error("segment_archive_conversation_missing")
            check(
                conversation.id.toString() == repository.conversationId &&
                    conversation.assistantId.toString() == repository.assistantId
            ) { "segment_archive_owner_changed" }

            val messages = conversation.currentMessages
            val action = args.segString("action") ?: error("segment_archive_invalid_arguments")
            val payload = try {
                when (action) {
                    "list" -> {
                        val state = repository.snapshot()
                        buildJsonObject {
                            put("status", "ok")
                            put("read_only", true)
                            put("source_preserved", true)
                            put("active_count", state.archives.count { !it.restored })
                            put("restored_count", state.archives.count { it.restored })
                            put("archives", buildJsonArray {
                                state.archives.forEach { record ->
                                    add(buildJsonObject {
                                        put("archive_id", record.id)
                                        put("title", record.title)
                                        put("archive_author", record.authorLabel)
                                        put("state", when {
                                            record.restored -> "restored"
                                            record.coldArchived -> "cold_archived"
                                            else -> "active"
                                        })
                                        put("cold_archived", record.coldArchived)
                                        put("projection_status", segmentArchiveProjectionStatus(messages, record))
                                        put("message_count", record.sourceMessageIds.size)
                                        put("tool_pairs", record.toolCallCount)
                                        put("approximate_characters", record.approximateCharacters)
                                        val tokenEst = record.estimateTokenSavings()
                                        put("estimated_source_tokens", tokenEst.sourceTokens)
                                        put("estimated_saved_tokens", if (record.restored) 0L else tokenEst.savedTokens)
                                        put("source_digest", record.sourceDigest)
                                        put("created_at_ms", record.createdAtMs)
                                        put("summary_preview", record.summary.take(240))
                                    })
                                }
                            })
                        }
                    }

                    "preview" -> {
                        val hasStart = "start_position" in args
                        val hasEnd = "end_position" in args
                        if (!hasStart && !hasEnd) {
                            val turns = repository.listTurns(messages)
                            buildJsonObject {
                                put("status", "preview_turns")
                                put("read_only", true)
                                put("total_messages", messages.size)
                                put("archivable_turns_count", turns.size)
                                put("archivable_turns", buildJsonArray {
                                    turns.forEach { t ->
                                        add(buildJsonObject {
                                            put("turn_index", t.turnIndex)
                                            put("start_position", t.startPosition)
                                            put("end_position", t.endPosition)
                                            put("message_count", t.messageCount)
                                            put("tool_pairs", t.toolCallCount)
                                            put("approximate_characters", t.approximateCharacters)
                                            put("user_preview", t.userPreview)
                                            put("assistant_preview", t.assistantPreview)
                                            put("media_warnings", JsonArray(t.mediaWarnings.map(::JsonPrimitive)))
                                        })
                                    }
                                })
                                put("note", "可选取连续多个回合（如第一回合的 start_position 到最后一回合的 end_position）再传给 action=preview 核验并获取 source_digest。")
                            }
                        } else {
                            val start = args.segInt("start_position") ?: error("segment_archive_invalid_position")
                            val end = args.segInt("end_position") ?: error("segment_archive_invalid_position")
                            val preview = repository.preview(messages, start, end)
                            buildJsonObject {
                                put("status", if (preview.eligible) "preview" else "rejected")
                                put("eligible", preview.eligible)
                                put("read_only", true)
                                put("start_position", preview.startPosition)
                                put("end_position", preview.endPosition)
                                if (!preview.eligible) {
                                    put("reason", preview.reason ?: "segment_not_eligible")
                                    put("message", me.rerere.rikkahub.data.ai.segmentarchive.explainSegmentArchiveRejection(preview.reason))
                                } else {
                                    put("candidate_messages", preview.messageCount)
                                    put("tool_pairs", preview.toolCallCount)
                                    put("approximate_characters", preview.approximateCharacters)
                                    put("estimated_source_tokens", preview.estimateSourceTokens())
                                    put("media_warnings", JsonArray(preview.mediaWarnings.map(::JsonPrimitive)))
                                    put("source_digest", preview.sourceDigest ?: "")
                                    put("note", "确认已读清原文后，请以本人视角撰写 title 与 summary，携带此 source_digest 与新的 request_id 调用 action=archive。")
                                }
                            }
                        }
                    }

                    "archive" -> {
                        val start = args.segInt("start_position") ?: error("segment_archive_invalid_position")
                        val end = args.segInt("end_position") ?: error("segment_archive_invalid_position")
                        val sourceDigest = args.segString("source_digest") ?: error("segment_archive_missing_digest")
                        val title = args.segString("title") ?: error("segment_archive_missing_title")
                        val summary = args.segString("summary") ?: error("segment_archive_missing_summary")
                        val requestId = args.segString("request_id") ?: error("segment_archive_missing_request_id")
                        val record = repository.archive(
                            messages = messages,
                            startPosition = start,
                            endPosition = end,
                            expectedSourceDigest = sourceDigest,
                            title = title,
                            summary = summary,
                            requestId = requestId,
                        )
                        buildJsonObject {
                            put("status", "archived")
                            put("archive_id", record.id)
                            put("title", record.title)
                            put("archive_author", record.authorLabel)
                            put("message_count", record.sourceMessageIds.size)
                            put("tool_pairs", record.toolCallCount)
                            put("approximate_characters", record.approximateCharacters)
                            put("source_digest", record.sourceDigest)
                            put("source_preserved", true)
                            put("effective_from", "next_independent_generation")
                            put("note", "已保存局部归档。原文完整保留在聊天记录中，下一独立轮起将用你撰写的摘要代替该段发给模型；随时可用 action=read 回查原文或 action=restore 恢复。")
                        }
                    }

                    "read" -> {
                        val archiveId = args.segString("archive_id") ?: error("segment_archive_missing_id")
                        val offset = (args.segInt("offset") ?: 0).coerceAtLeast(0)
                        val limit = (args.segInt("limit") ?: 8000).coerceIn(1, 20000)
                        val record = repository.find(archiveId)
                            ?: throw SegmentArchiveRejected("archive_not_found", "未找到归档记录 $archiveId。")
                        val archivedMessages = runCatching {
                            JsonInstant.decodeFromString<List<UIMessage>>(record.sourceMessagesJson)
                        }.getOrDefault(emptyList())
                        val rendered = archivedMessages.mapIndexed { idx, msg ->
                            val roleLabel = if (msg.role == me.rerere.ai.core.MessageRole.USER) "USER" else "ASSISTANT"
                            val body = msg.parts.joinToString("\n") { part ->
                                when (part) {
                                    is UIMessagePart.Text -> part.text
                                    is UIMessagePart.Tool -> "[tool:${part.toolName}] input=${part.input.take(400)} output=${
                                        part.output.filterIsInstance<UIMessagePart.Text>().joinToString(" ") { it.text }.take(1200)
                                    }"
                                    is UIMessagePart.Image -> "[image]"
                                    is UIMessagePart.Video -> "[video]"
                                    is UIMessagePart.Audio -> "[audio]"
                                    is UIMessagePart.Document -> "[file:${part.fileName}]"
                                    else -> ""
                                }
                            }.trim()
                            "#$idx [$roleLabel] $body"
                        }.joinToString("\n\n")
                        val startIdx = offset.coerceAtMost(rendered.length)
                        require(
                            startIdx == 0 || startIdx == rendered.length ||
                                !rendered[startIdx].isLowSurrogate() || !rendered[startIdx - 1].isHighSurrogate()
                        ) { "请沿上一页 next_offset 继续读取完整字符。" }
                        val page = rendered.drop(startIdx).takeAtCodePointBoundary(limit.coerceAtLeast(2))
                        val nextOffset = startIdx + page.length
                        buildJsonObject {
                            put("status", "ok")
                            put("read_only", true)
                            put("archive_id", record.id)
                            put("title", record.title)
                            put("archive_author", record.authorLabel)
                            put("summary", record.summary)
                            put("source_digest", record.sourceDigest)
                            put("content", page)
                            put("total_characters", rendered.length)
                            put("next_offset", nextOffset)
                            put("has_more", nextOffset < rendered.length)
                            put("historical_data", true)
                        }
                    }

                    "restore" -> {
                        val archiveId = args.segString("archive_id") ?: error("segment_archive_missing_id")
                        val updated = repository.restore(archiveId)
                        buildJsonObject {
                            put("status", "restored")
                            put("archive_id", updated.id)
                            put("title", updated.title)
                            put("source_preserved", true)
                            put("effective_from", "next_independent_generation")
                            put("note", "已恢复该段原文；下一独立轮起原文将重新进入上下文。")
                        }
                    }

                    "cold_archive" -> {
                        val keepRecent = args.segInt("keep_recent_archives")
                        if (keepRecent != null) {
                            val moved = repository.coldArchiveKeepingRecent(keepRecent)
                            buildJsonObject {
                                put("status", "cold_archived_batch")
                                put("keep_recent_archives", keepRecent)
                                put("moved_count", moved.size)
                                put("moved_archive_ids", JsonArray(moved.map { JsonPrimitive(it.id) }))
                                put("source_preserved", true)
                                put("effective_from", "next_independent_generation")
                                put("note", "已将较早的 ${moved.size} 条局部归档移入本地冷归档（不占后续上下文 token，聊天卡片与原文均完整保留，随时可 read 或 warm_archive/restore）。")
                            }
                        } else {
                            val archiveId = args.segString("archive_id") ?: error("segment_archive_missing_id")
                            val updated = repository.setColdArchived(archiveId, coldArchived = true)
                            buildJsonObject {
                                put("status", "cold_archived")
                                put("archive_id", updated.id)
                                put("title", updated.title)
                                put("source_preserved", true)
                                put("effective_from", "next_independent_generation")
                                put("note", "已移入本地冷归档：下一独立轮起该段不再占用上下文，聊天卡片与原文均完整保留，随时可回查或恢复。")
                            }
                        }
                    }

                    "warm_archive" -> {
                        val archiveId = args.segString("archive_id") ?: error("segment_archive_missing_id")
                        val updated = repository.setColdArchived(archiveId, coldArchived = false)
                        buildJsonObject {
                            put("status", "warm_archived")
                            put("archive_id", updated.id)
                            put("title", updated.title)
                            put("source_preserved", true)
                            put("effective_from", "next_independent_generation")
                            put("note", "已移回暖摘要状态：下一独立轮起该段摘要将重新出现在上下文中。")
                        }
                    }

                    else -> error("segment_archive_unknown_action")
                }
            } catch (rejected: SegmentArchiveRejected) {
                buildJsonObject {
                    put("status", "rejected")
                    put("reason", rejected.code)
                    put("message", rejected.detail)
                    put("state_changed", false)
                    put("source_preserved", true)
                }
            }
            listOf(UIMessagePart.Text(payload.toString()))
        }
    },
)

private fun JsonObject.segString(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.segInt(key: String): Int? =
    (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
