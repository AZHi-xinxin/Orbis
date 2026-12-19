package me.rerere.rikkahub.data.ai.tools

import android.content.Context
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.orbis.AtlasCapturedJpeg
import me.rerere.rikkahub.data.orbis.AtlasSnapshotAction
import me.rerere.rikkahub.data.orbis.AtlasSnapshotAspect
import me.rerere.rikkahub.data.orbis.AtlasSnapshotException
import me.rerere.rikkahub.data.orbis.AtlasSnapshotRequest
import me.rerere.rikkahub.data.orbis.AtlasSnapshotSource
import me.rerere.rikkahub.data.orbis.AtlasSpectrumViewPreset
import me.rerere.rikkahub.data.orbis.ORBIS_ATLAS_SNAPSHOT_TOOL
import me.rerere.rikkahub.data.orbis.OrbisAtlasBitmapRenderer
import me.rerere.rikkahub.data.orbis.OrbisAtlasDisplayMode
import me.rerere.rikkahub.data.orbis.OrbisLocalMemoryAtlas
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas
import me.rerere.rikkahub.data.orbis.ResolvedSpectrumStar
import me.rerere.rikkahub.data.orbis.atlasSnapshotErrorHint
import me.rerere.rikkahub.data.orbis.integration.OrbisAtlasClient
import me.rerere.rikkahub.data.orbis.integration.OrbisAtlasException
import me.rerere.rikkahub.data.orbis.integration.OrbisIntegration
import me.rerere.rikkahub.data.orbis.integration.OrbisIntegrationConnections
import me.rerere.rikkahub.data.orbis.localMemoryAtlas
import me.rerere.rikkahub.data.orbis.localMemoryStateLabel
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRepository
import me.rerere.rikkahub.data.orbis.parseAtlasSnapshotRequest
import me.rerere.rikkahub.data.orbis.resolveSpectrumStarTarget
import me.rerere.rikkahub.ui.pages.orbis.OrbisSpectrumOffscreenCapturer
import org.koin.core.context.GlobalContext

internal data class LoadedStAtlasBundle(
    val snapshot: Atlas.Snapshot,
    val orbitPayload: String?,
)

internal interface AtlasSnapshotBackend {
    fun isStAtlasConfigured(): Boolean
    suspend fun loadStAtlas(): LoadedStAtlasBundle
    suspend fun loadLocalAtlas(): OrbisLocalMemoryAtlas
    suspend fun captureSpectrumWebGl(
        snapshot: Atlas.Snapshot,
        preset: AtlasSpectrumViewPreset,
        resolvedStar: ResolvedSpectrumStar?,
        aspect: AtlasSnapshotAspect,
        orbitPayload: String?,
    ): AtlasCapturedJpeg?
    suspend fun renderNativeBitmap(
        graph: Atlas.Graph,
        displayMode: OrbisAtlasDisplayMode,
        aspect: AtlasSnapshotAspect,
        camera: Atlas.Camera,
        isLocalStates: Boolean,
    ): AtlasCapturedJpeg
}

internal fun createOrbisAtlasSnapshotTool(
    modelSupportsImages: Boolean,
    backend: AtlasSnapshotBackend,
): Tool = Tool(
    name = ORBIS_ATLAS_SNAPSHOT_TOOL,
    description = "截取当前记忆星图画面给 AI 查看（只读，不含私密正文或摘要）。" +
        "默认自动优先截取已授权的 ST 3D 星海漫游（支持 view=spiral 旋臂 / vista 远眺 / edge 侧影 / nebula 星云 / core 银心 / companion 伴星系 / star 单星特写，单星可传 star_index 或 star_type=情感|学习|规划|工具）；" +
        "未连接 ST 或指定 source=local 时截取当前助手的本机记忆星盘（style=galaxy 银河 / lightweight 轻量）。" +
        "也可传 action=status 仅查星图可用性与各类星点数。绝不伪造演示数据。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putJsonObject("action") {
                    put("type", "string")
                    put("description", "capture（默认，截取画面）或 status（仅查星图元信息统计，不渲染图片）。")
                    putJsonArray("enum") { add(JsonPrimitive("capture")); add(JsonPrimitive("status")) }
                }
                putJsonObject("source") {
                    put("type", "string")
                    put("description", "auto（默认，有 ST 星图则截 3D 星海，否则截本机星盘）、st（强制 ST 3D 星海）、local（强制本机星盘）。")
                    putJsonArray("enum") { add(JsonPrimitive("auto")); add(JsonPrimitive("st")); add(JsonPrimitive("local")) }
                }
                putJsonObject("view") {
                    put("type", "string")
                    put("description", "ST 3D 星海机位：spiral（默认旋臂总览）、vista（远眺全景）、edge（侧影）、nebula（星云）、core（银心）、companion（工具伴星系）、star（单星特写）。")
                    putJsonArray("enum") {
                        AtlasSpectrumViewPreset.entries.forEach { add(JsonPrimitive(it.wire)) }
                    }
                }
                putJsonObject("style") {
                    put("type", "string")
                    put("description", "本机星盘或原生星盘外观：galaxy（默认银河静览）或 lightweight（轻量星盘）。")
                    putJsonArray("enum") { add(JsonPrimitive("galaxy")); add(JsonPrimitive("lightweight")) }
                }
                putJsonObject("aspect") {
                    put("type", "string")
                    put("description", "画幅比例：landscape（默认 16:9 横幅）、portrait（9:16 竖屏）、square（1:1 方形，适合单星特写）。")
                    putJsonArray("enum") {
                        AtlasSnapshotAspect.entries.forEach { add(JsonPrimitive(it.wire)) }
                    }
                }
                putJsonObject("star_index") {
                    put("type", "integer")
                    put("description", "view=star 时指定 1-based 时间顺序序号（1 为最早，总数对应最新）。省略时按 star_type 或最新星点。")
                }
                putJsonObject("star_type") {
                    put("type", "string")
                    put("description", "view=star 时按类别挑最新一颗星：情感（星焰）/ 学习（潮海）/ 规划（星环）/ 工具（岩月）。")
                }
                putJsonObject("yaw") {
                    put("type", "number")
                    put("description", "仅本机星盘可选：水平旋转弧度。")
                }
                putJsonObject("pitch") {
                    put("type", "number")
                    put("description", "仅本机星盘可选：俯仰弧度（-1.3..1.3）。")
                }
                putJsonObject("zoom") {
                    put("type", "number")
                    put("description", "仅本机星盘可选：缩放倍数（0.55..2.0）。")
                }
            },
            required = emptyList(),
        )
    },
    needsApproval = { false },
    execute = { rawArgs ->
        try {
            val req = parseAtlasSnapshotRequest(rawArgs)
            executeAtlasSnapshot(req, modelSupportsImages, backend)
        } catch (cancelled: CancellationException) {
            if (cancelled is TimeoutCancellationException) {
                errorParts("atlas_capture_timeout")
            } else {
                throw cancelled
            }
        } catch (error: AtlasSnapshotException) {
            errorParts(error.code, error.message)
        } catch (_: Exception) {
            errorParts("atlas_capture_failed")
        }
    },
)

private suspend fun executeAtlasSnapshot(
    req: AtlasSnapshotRequest,
    modelSupportsImages: Boolean,
    backend: AtlasSnapshotBackend,
): List<UIMessagePart> {
    if (req.action == AtlasSnapshotAction.STATUS) {
        return handleStatus(modelSupportsImages, backend)
    }

    val useSt = when (req.source) {
        AtlasSnapshotSource.ST -> {
            if (!backend.isStAtlasConfigured()) throw AtlasSnapshotException("atlas_st_not_configured")
            true
        }
        AtlasSnapshotSource.LOCAL -> false
        AtlasSnapshotSource.AUTO -> backend.isStAtlasConfigured()
    }

    return if (useSt) {
        captureStAtlas(req, modelSupportsImages, backend)
    } else {
        captureLocalAtlas(req, modelSupportsImages, backend)
    }
}

private suspend fun handleStatus(
    modelSupportsImages: Boolean,
    backend: AtlasSnapshotBackend,
): List<UIMessagePart> {
    val stConfigured = backend.isStAtlasConfigured()
    val stBundle = if (stConfigured) runCatching { backend.loadStAtlas() }.getOrNull() else null
    val local = runCatching { backend.loadLocalAtlas() }.getOrNull()
    val json = buildJsonObject {
        put("ok", true)
        put("read_only", true)
        put("model_supports_images", modelSupportsImages)
        put("st_atlas_configured", stConfigured)
        if (stBundle != null) {
            putJsonObject("st_atlas") {
                put("available", true)
                put("star_count", stBundle.snapshot.stars.size)
                put("edge_count", stBundle.snapshot.edges.size)
                put("truncated", stBundle.snapshot.truncated)
                put("generated_at", stBundle.snapshot.generatedAt)
                put("orbit_available", stBundle.orbitPayload != null)
                putJsonObject("type_counts") {
                    stBundle.snapshot.stars.groupingBy { it.type }.eachCount().toSortedMap()
                        .forEach { (k, v) -> put(k, v) }
                }
            }
        } else {
            putJsonObject("st_atlas") {
                put("available", false)
            }
        }
        if (local != null) {
            putJsonObject("local_atlas") {
                put("available", true)
                put("star_count", local.stars.size)
                put("edge_count", local.edges.size)
                put("truncated", local.truncated)
                putJsonObject("state_counts") {
                    local.stars.groupingBy { localMemoryStateLabel(it.type) }.eachCount().toSortedMap()
                        .forEach { (k, v) -> put(k, v) }
                }
            }
        }
        putJsonArray("available_views") {
            AtlasSpectrumViewPreset.entries.forEach { add(JsonPrimitive(it.wire)) }
        }
        putJsonArray("available_aspects") {
            AtlasSnapshotAspect.entries.forEach { add(JsonPrimitive(it.wire)) }
        }
    }
    return listOf(UIMessagePart.Text(json.toString()))
}

private suspend fun captureStAtlas(
    req: AtlasSnapshotRequest,
    modelSupportsImages: Boolean,
    backend: AtlasSnapshotBackend,
): List<UIMessagePart> {
    val bundle = backend.loadStAtlas()
    val snapshot = bundle.snapshot
    val typeCounts = snapshot.stars.groupingBy { it.type }.eachCount().toSortedMap()

    val resolvedStar = if (req.view == AtlasSpectrumViewPreset.STAR) {
        resolveSpectrumStarTarget(snapshot, req.starIndex1Based, req.starType)
            ?: throw AtlasSnapshotException("atlas_star_not_found")
    } else null

    if (!modelSupportsImages) {
        val json = buildJsonObject {
            put("ok", false)
            put("read_only", true)
            put("error", "atlas_model_no_vision")
            put("hint", atlasSnapshotErrorHint("atlas_model_no_vision"))
            put("source", "st_spectrum")
            put("star_count", snapshot.stars.size)
            put("edge_count", snapshot.edges.size)
            put("truncated", snapshot.truncated)
            putJsonObject("type_counts") { typeCounts.forEach { (k, v) -> put(k, v) } }
        }
        return listOf(UIMessagePart.Text(json.toString()))
    }

    var fallbackReason: String? = null
    val captured = try {
        backend.captureSpectrumWebGl(
            snapshot = snapshot,
            preset = req.view,
            resolvedStar = resolvedStar,
            aspect = req.aspect,
            orbitPayload = bundle.orbitPayload,
        )
    } catch (cancelled: CancellationException) {
        if (cancelled is TimeoutCancellationException) {
            fallbackReason = "webgl_timeout"
            null
        } else {
            throw cancelled
        }
    } catch (e: AtlasSnapshotException) {
        fallbackReason = e.code
        null
    } catch (_: Exception) {
        fallbackReason = "webgl_unavailable"
        null
    }

    val (finalImage, rendererName) = if (captured != null) {
        captured to "webgl_spectrum_1.1.9"
    } else {
        val reason = fallbackReason ?: "foreground_activity_unavailable"
        fallbackReason = reason
        val fallbackCamera = Atlas.Camera(
            yaw = req.yaw ?: -0.3,
            pitch = req.pitch ?: -0.62,
            zoom = req.zoom ?: 1.0,
        )
        val nativeImg = backend.renderNativeBitmap(
            graph = snapshot,
            displayMode = req.localStyle,
            aspect = req.aspect,
            camera = fallbackCamera,
            isLocalStates = false,
        )
        nativeImg to "native_${req.localStyle.storedValue}_fallback"
    }

    val meta = buildJsonObject {
        put("ok", true)
        put("read_only", true)
        put("source", "st_spectrum")
        put("renderer", rendererName)
        if (fallbackReason != null) put("fallback_reason", fallbackReason)
        put("view", req.view.wire)
        put("view_label", req.view.label)
        put("aspect", req.aspect.wire)
        put("width_px", finalImage.widthPx)
        put("height_px", finalImage.heightPx)
        put("image_bytes", finalImage.bytes.size)
        put("star_count", snapshot.stars.size)
        put("edge_count", snapshot.edges.size)
        put("truncated", snapshot.truncated)
        put("generated_at", snapshot.generatedAt)
        put("orbit_loaded", bundle.orbitPayload != null && captured != null)
        putJsonObject("type_counts") { typeCounts.forEach { (k, v) -> put(k, v) } }
        if (resolvedStar != null) {
            putJsonObject("selected_star") {
                put("order", resolvedStar.displayOrder)
                put("total", snapshot.stars.size)
                put("type", resolvedStar.type)
                put("family", resolvedStar.familyName)
                put("stored_at", resolvedStar.storedAt)
            }
        } else {
            put("selected_star", JsonNull)
        }
        put("available_views", JsonArray(AtlasSpectrumViewPreset.entries.map { JsonPrimitive(it.wire) }))
        put(
            "note",
            if (captured != null) {
                "画面为 3D 星海漫游纯视觉截屏（不含私密正文或摘要文字）。如需换角度或近看单星，可传 view=spiral|vista|edge|nebula|core|companion|star（单星可选 star_index 或 star_type）再次截取。"
            } else {
                "当前无可用前台 WebGL 画面（$fallbackReason），已自动以原生记忆星盘渲染同一份真实 ST 元信息快照（未改用演示数据）。"
            },
        )
    }

    val b64 = Base64.getEncoder().encodeToString(finalImage.bytes)
    return listOf(
        UIMessagePart.Text(meta.toString()),
        UIMessagePart.Image(url = "data:image/jpeg;base64,$b64"),
    )
}

private suspend fun captureLocalAtlas(
    req: AtlasSnapshotRequest,
    modelSupportsImages: Boolean,
    backend: AtlasSnapshotBackend,
): List<UIMessagePart> {
    val local = backend.loadLocalAtlas()
    val stateCounts = local.stars.groupingBy { localMemoryStateLabel(it.type) }.eachCount().toSortedMap()

    if (!modelSupportsImages) {
        val json = buildJsonObject {
            put("ok", false)
            put("read_only", true)
            put("error", "atlas_model_no_vision")
            put("hint", atlasSnapshotErrorHint("atlas_model_no_vision"))
            put("source", "local_atlas")
            put("star_count", local.stars.size)
            put("edge_count", local.edges.size)
            put("truncated", local.truncated)
            putJsonObject("state_counts") { stateCounts.forEach { (k, v) -> put(k, v) } }
        }
        return listOf(UIMessagePart.Text(json.toString()))
    }

    val camera = Atlas.Camera(
        yaw = req.yaw ?: -0.3,
        pitch = req.pitch ?: -0.62,
        zoom = req.zoom ?: 1.0,
    )
    val rendered = backend.renderNativeBitmap(
        graph = local,
        displayMode = req.localStyle,
        aspect = req.aspect,
        camera = camera,
        isLocalStates = true,
    )
    val meta = buildJsonObject {
        put("ok", true)
        put("read_only", true)
        put("source", "local_atlas")
        put("renderer", "native_${req.localStyle.storedValue}")
        put("style", req.localStyle.storedValue)
        put("aspect", req.aspect.wire)
        put("width_px", rendered.widthPx)
        put("height_px", rendered.heightPx)
        put("image_bytes", rendered.bytes.size)
        put("star_count", local.stars.size)
        put("edge_count", local.edges.size)
        put("truncated", local.truncated)
        putJsonObject("state_counts") { stateCounts.forEach { (k, v) -> put(k, v) } }
        put(
            "note",
            "画面为当前助手本机记忆星盘渲染（按记忆状态配色，不含正文或摘要）。可传 style=galaxy|lightweight 或 yaw/pitch/zoom 调整视角。",
        )
    }
    val b64 = Base64.getEncoder().encodeToString(rendered.bytes)
    return listOf(
        UIMessagePart.Text(meta.toString()),
        UIMessagePart.Image(url = "data:image/jpeg;base64,$b64"),
    )
}

private fun errorParts(code: String, hint: String? = null): List<UIMessagePart> = listOf(
    UIMessagePart.Text(
        buildJsonObject {
            put("ok", false)
            put("read_only", true)
            put("error", code)
            put("hint", hint ?: atlasSnapshotErrorHint(code))
        }.toString(),
    ),
)

internal fun createAndroidOrbisAtlasSnapshotTool(
    context: Context,
    assistantId: String,
    modelSupportsImages: Boolean,
): Tool {
    val appContext = context.applicationContext
    val client = OrbisAtlasClient()
    val backend = object : AtlasSnapshotBackend {
        private fun connections(): OrbisIntegrationConnections =
            GlobalContext.get().get<OrbisIntegrationConnections>()

        override fun isStAtlasConfigured(): Boolean {
            val conn = runCatching { connections() }.getOrNull() ?: return false
            val stState = conn[OrbisIntegration.ST_ATLAS].state.value
            val bootState = conn.atlasBootstrap.state.value
            return stState.available && bootState.readAllowed
        }

        override suspend fun loadStAtlas(): LoadedStAtlasBundle {
            val conn = connections()
            val store = conn[OrbisIntegration.ST_ATLAS]
            val stState = store.state.value
            val bootState = conn.atlasBootstrap.state.value
            if (!stState.available || !bootState.readAllowed) {
                throw AtlasSnapshotException("atlas_st_not_configured")
            }
            val credential = store.readCredential()
                ?: throw AtlasSnapshotException("atlas_st_not_configured")
            val snapshot = try {
                client.load(credential)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: OrbisAtlasException) {
                throw when (e.reason) {
                    "unauthorized" -> AtlasSnapshotException("atlas_st_unauthorized")
                    else -> AtlasSnapshotException("atlas_st_unavailable")
                }
            } catch (_: Exception) {
                throw AtlasSnapshotException("atlas_st_unavailable")
            }
            val summaryState = conn.atlasSummary.state.value
            val orbitPayload = if (summaryState.loaded && summaryState.enabled && !summaryState.unreadable && !summaryState.busy) {
                runCatching { conn.atlasSummary.fetchOrbit(credential.revision, snapshot.stars.map { it.id }) }.getOrNull()
            } else null
            return LoadedStAtlasBundle(snapshot = snapshot, orbitPayload = orbitPayload)
        }

        override suspend fun loadLocalAtlas(): OrbisLocalMemoryAtlas = withContext(Dispatchers.IO) {
            val db = GlobalContext.get().get<AppDatabase>()
            val repo = OrbisMemoryRepository(db)
            val rows = repo.metadataSnapshot(assistantId, limit = 500)
            val counts = repo.stats(assistantId)
            localMemoryAtlas(rows, (counts.total - counts.deleted).coerceAtLeast(0))
        }

        override suspend fun captureSpectrumWebGl(
            snapshot: Atlas.Snapshot,
            preset: AtlasSpectrumViewPreset,
            resolvedStar: ResolvedSpectrumStar?,
            aspect: AtlasSnapshotAspect,
            orbitPayload: String?,
        ): AtlasCapturedJpeg? = OrbisSpectrumOffscreenCapturer.capture(
            context = appContext,
            snapshot = snapshot,
            preset = preset,
            resolvedStar = resolvedStar,
            aspect = aspect,
            orbitPayload = orbitPayload,
        )

        override suspend fun renderNativeBitmap(
            graph: Atlas.Graph,
            displayMode: OrbisAtlasDisplayMode,
            aspect: AtlasSnapshotAspect,
            camera: Atlas.Camera,
            isLocalStates: Boolean,
        ): AtlasCapturedJpeg = withContext(Dispatchers.Default) {
            OrbisAtlasBitmapRenderer.render(
                graph = graph,
                displayMode = displayMode,
                widthPx = aspect.widthPx,
                heightPx = aspect.heightPx,
                camera = camera,
                isLocalStates = isLocalStates,
            )
        }
    }
    return createOrbisAtlasSnapshotTool(
        modelSupportsImages = modelSupportsImages,
        backend = backend,
    )
}
