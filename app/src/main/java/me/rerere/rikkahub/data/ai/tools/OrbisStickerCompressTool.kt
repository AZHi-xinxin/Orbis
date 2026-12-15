package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.orbis.OrbisSticker
import me.rerere.rikkahub.data.orbis.OrbisStickerRepository
import me.rerere.rikkahub.data.orbis.OrbisStickers
import me.rerere.rikkahub.data.orbis.market.CompressedMarketSticker
import me.rerere.rikkahub.data.orbis.market.MarketStickerLimits
import me.rerere.rikkahub.data.orbis.market.compressStickerForMarket
import java.io.File
import java.net.URI

internal const val ORBIS_STICKER_COMPRESS_TOOL_NAME = "orbis_sticker_compress"

internal data class StickerCompressRequest(
    val source: String, // "sticker" or "chat_image"
    val stickerId: String?,
    val imageCode: String?,
    val tags: List<String>?,
    val maxEdge: Int,
)

internal fun parseStickerCompressRequest(value: JsonElement): StickerCompressRequest? {
    val obj = value as? JsonObject ?: return null
    val allowed = setOf("source", "sticker_id", "image_code", "tags", "max_edge")
    if (obj.keys.any { it !in allowed }) return null

    fun str(key: String): String? =
        (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()

    val source = str("source") ?: when {
        "sticker_id" in obj -> "sticker"
        "image_code" in obj -> "chat_image"
        else -> return null
    }
    if (source != "sticker" && source != "chat_image") return null

    val stickerId = str("sticker_id")?.takeIf { it.isNotEmpty() }
    val imageCode = str("image_code")?.takeIf { it.isNotEmpty() }
    if (source == "sticker" && (stickerId == null || !OrbisStickerRepository.validId(stickerId) || imageCode != null)) {
        return null
    }
    if (source == "chat_image" && stickerId != null) {
        return null
    }

    val tags = if ("tags" in obj) {
        val arr = obj["tags"] as? JsonArray ?: return null
        val parsed = arr.mapNotNull { elem ->
            (elem as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
        }.distinct()
        if (parsed.isEmpty() || parsed.size > 12 || parsed.any { it.length > 24 || it.any(Character::isISOControl) }) {
            return null
        }
        parsed
    } else null

    val maxEdge = if ("max_edge" in obj) {
        (obj["max_edge"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            ?.takeIf { it in 64..MarketStickerLimits.MAX_DIMENSION } ?: return null
    } else MarketStickerLimits.MAX_DIMENSION

    return StickerCompressRequest(
        source = source,
        stickerId = stickerId,
        imageCode = imageCode,
        tags = tags,
        maxEdge = maxEdge,
    )
}

/**
 * Pure-JVM unit-testable AI quick sticker compressor tool (`orbis_sticker_compress`).
 * Compresses an existing local sticker (`sticker_id`) or a chat image (`image_code` / latest chat
 * image) into a market-ready static (<= 80 KB) or animated GIF (<= 512 KB, <= 320px) sticker and
 * saves it into the user's local Orbis sticker library so they can directly pick & upload it in
 * Sticker Market. Never performs any network upload itself.
 */
internal fun createOrbisStickerCompressTool(
    loadLocalSticker: suspend (String) -> Pair<ByteArray, List<String>>?,
    loadChatImage: suspend (String?) -> ByteArray?,
    compress: suspend (ByteArray, Int) -> CompressedMarketSticker = { raw, maxEdge ->
        compressStickerForMarket(raw, maxEdge = maxEdge)
    },
    saveToLibrary: suspend (ByteArray, List<String>) -> OrbisSticker,
): Tool = Tool(
    name = ORBIS_STICKER_COMPRESS_TOOL_NAME,
    description = "把本机表情库里的已有表情（source=\"sticker\"，填 sticker_id）或当前聊天窗口里的图片/动图（source=\"chat_image\"，可选填 image_code，省略则取本窗最新一张图）快捷压缩成符合表情包市场要求（静态图≤80KB、动图GIF≤512KB且≤300帧、尺寸≤320×320）的本地新表情，并存进本机 Orbis 表情库，方便用户直接去表情包市场点「从 Orbis 库选」上传。仅本地压缩保存，不联网上传。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("source", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { add("sticker"); add("chat_image") })
                    put("description", "图片来源：sticker（本机表情库）或 chat_image（当前聊天窗口图片/动图）。")
                })
                put("sticker_id", buildJsonObject {
                    put("type", "string")
                    put("pattern", "^st[0-9]{6}$")
                    put("description", "source=sticker 时必填，来自 orbis_stickers 的真实编号。")
                })
                put("image_code", buildJsonObject {
                    put("type", "string")
                    put("maxLength", 80)
                    put("description", "source=chat_image 时可选，来自 orbis_list_current_images 的图片编号；省略时默认取当前窗口最新图片。")
                })
                put("tags", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string"); put("maxLength", 24) })
                    put("minItems", 1)
                    put("maxItems", 12)
                    put("description", "保存进本机表情库的标签（1–12 个）；source=sticker 时可省略（自动沿用原标签），source=chat_image 时必填。")
                })
                put("max_edge", buildJsonObject {
                    put("type", "integer")
                    put("minimum", 64)
                    put("maximum", MarketStickerLimits.MAX_DIMENSION)
                    put("default", MarketStickerLimits.MAX_DIMENSION)
                    put("description", "目标最大边长像素（64–320，默认 320）。")
                })
            },
            required = listOf("source"),
        )
    },
    needsApproval = { true },
    hostApproval = HostToolApproval(
        "orbis:stickers:compress",
        "device-local-v1",
        "表情库 · 快捷压缩生成市场可用表情",
    ),
    execute = { arguments ->
        val req = parseStickerCompressRequest(arguments)
            ?: return@Tool listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("ok", false)
                        put("error", "invalid_parameters")
                        put("message", "参数有误：source 须为 sticker（带 sticker_id）或 chat_image（可选 image_code，建议带 tags）；max_edge 范围 64–320。")
                    }.toString()
                )
            )

        try {
            val (rawBytes, effectiveTags) = when (req.source) {
                "sticker" -> {
                    val loaded = loadLocalSticker(req.stickerId!!)
                        ?: return@Tool listOf(
                            UIMessagePart.Text(
                                buildJsonObject {
                                    put("ok", false)
                                    put("error", "sticker_not_found")
                                    put("message", "未在本机表情库找到编号 ${req.stickerId} 对应的图片。")
                                }.toString()
                            )
                        )
                    val tags = req.tags ?: loaded.second.ifEmpty { listOf("压缩表情") }
                    loaded.first to tags
                }
                else -> {
                    val tags = req.tags
                        ?: return@Tool listOf(
                            UIMessagePart.Text(
                                buildJsonObject {
                                    put("ok", false)
                                    put("error", "tags_required")
                                    put("message", "从聊天图片制作表情包时，请提供 1–12 个表情标签（tags）。")
                                }.toString()
                            )
                        )
                    val loaded = loadChatImage(req.imageCode)
                        ?: return@Tool listOf(
                            UIMessagePart.Text(
                                buildJsonObject {
                                    put("ok", false)
                                    put("error", "chat_image_not_found")
                                    put("message", "当前聊天窗口中未找到对应图片，请确认图片已发送在当前窗口。")
                                }.toString()
                            )
                        )
                    loaded to tags
                }
            }

            val compressed = compress(rawBytes, req.maxEdge)
            val saved = saveToLibrary(compressed.bytes, effectiveTags)
            val limitKb = compressed.marketLimitBytes / 1024

            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("ok", true)
                        put("local_only", true)
                        put("uploaded_to_market", false)
                        put("id", saved.id)
                        put("reference", saved.reference)
                        put("format", compressed.format)
                        put("animated", compressed.animated)
                        put("frame_count", compressed.frameCount)
                        put("width", compressed.width)
                        put("height", compressed.height)
                        put("original_bytes", compressed.originalBytes)
                        put("compressed_bytes", compressed.bytes.size)
                        put("market_ready", compressed.bytes.size <= compressed.marketLimitBytes)
                        put("market_limit_kb", limitKb)
                        put("tags", buildJsonArray { saved.tags.forEach { add(it) } })
                        put(
                            "next_step",
                            "已压缩并存进本机表情库（${saved.id}，${compressed.bytes.size / 1024} KB / 上限 ${limitKb} KB）。用户可直接前往「表情包市场 → ＋ 上传 → 从 Orbis 库选」选中它上传。",
                        )
                    }.toString()
                )
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("ok", false)
                        put("error", "sticker_compress_failed")
                        put("static_limit_kb", MarketStickerLimits.MAX_UPLOAD_BYTES / 1024)
                        put("gif_limit_kb", MarketStickerLimits.MAX_GIF_UPLOAD_BYTES / 1024)
                        put("message", error.message ?: "压缩失败，请检查原图格式与体积（静态图最大 80 KB，动图 GIF 最大 512 KB）。")
                    }.toString()
                )
            )
        }
    },
)

internal fun createAndroidOrbisStickerCompressTool(
    context: Context,
    readBoundConversation: suspend () -> Conversation?,
): Tool = createOrbisStickerCompressTool(
    loadLocalSticker = { stickerId ->
        withContext(Dispatchers.IO) {
            val repo = OrbisStickers.open(context.applicationContext)
            val entry = repo.readSnapshot().stickers.firstOrNull { it.id == stickerId } ?: return@withContext null
            val file = repo.fileForId(stickerId) ?: return@withContext null
            if (!file.isFile || file.length() !in 1..MarketStickerLimits.MAX_SOURCE_READ_BYTES.toLong()) {
                return@withContext null
            }
            file.readBytes() to entry.tags
        }
    },
    loadChatImage = { requestedCode ->
        withContext(Dispatchers.IO) {
            val conv = readBoundConversation() ?: return@withContext null
            val imageParts = conv.currentMessages.asReversed().flatMap { msg ->
                if (msg.role !in setOf(MessageRole.USER, MessageRole.ASSISTANT) || msg.isSynthetic || msg.orbisRecalled) {
                    emptyList()
                } else {
                    msg.parts.filterIsInstance<UIMessagePart.Image>().map { img ->
                        chatImageCode(conv.assistantId, conv.id, msg.id, img.url) to img
                    }
                }
            }
            val chosen = if (requestedCode == null) {
                imageParts.firstOrNull()?.second
            } else {
                imageParts.firstOrNull { (code, _) -> code == requestedCode }?.second
            } ?: return@withContext null

            val file = if (chosen.url.startsWith("file://")) {
                runCatching { File(URI(chosen.url)) }.getOrNull()
            } else null
            if (file == null || !file.isFile || file.length() !in 1..MarketStickerLimits.MAX_SOURCE_READ_BYTES.toLong()) {
                return@withContext null
            }
            file.readBytes()
        }
    },
    saveToLibrary = { bytes, tags ->
        withContext(Dispatchers.IO) {
            OrbisStickers.open(context.applicationContext).importImageBytes(bytes, tags)
        }
    },
)
