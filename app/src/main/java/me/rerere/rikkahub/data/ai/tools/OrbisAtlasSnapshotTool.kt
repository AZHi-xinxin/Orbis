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
import me.rerere.rikkahub.data.orbis.integration.OrbisAtlasSummaryLookupResult
import me.rerere.rikkahub.data.orbis.integration.OrbisIntegration
import me.rerere.rikkahub.data.orbis.integration.OrbisIntegrationConnections
import me.rerere.rikkahub.data.orbis.extractCurrentTurnHumanAtlasRefs
import me.rerere.rikkahub.data.orbis.localMemoryAtlas
import me.rerere.rikkahub.data.orbis.localMemoryStateLabel
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRepository
import me.rerere.rikkahub.data.orbis.memoryRefAt
import me.rerere.rikkahub.data.orbis.parseAtlasSnapshotRequest
import me.rerere.rikkahub.data.orbis.resolveSpectrumStarTarget
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.ui.pages.orbis.OrbisSpectrumOffscreenCapturer
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

internal data class LoadedStAtlasBundle(
    val snapshot: Atlas.Snapshot,
    val orbitPayload: String?,
    val credentialRevision: Long = 0L,
    val authorized: () -> Boolean,
) {
    fun checkGrant() {
        if (!authorized()) throw AtlasSnapshotException("atlas_st_unauthorized")
    }
}

internal sealed interface AtlasStarSummaryOutcome {
    data class Available(
        val line: String,
        val verifyStillAuthorized: suspend () -> Boolean = { true },
    ) : AtlasStarSummaryOutcome

    data class Unavailable(
        val reason: String,
        val hint: String,
    ) : AtlasStarSummaryOutcome
}

private const val ATLAS_SUMMARY_LINE_NOTE =
    "最多 58 字的单星一句话摘要（优先取已有摘要，缺摘要时可能取自原文首句），并非完整记忆原文。"

internal interface AtlasSnapshotBackend {
    fun isStAtlasConfigured(): Boolean
    suspend fun loadStAtlas(includeOrbit: Boolean = true): LoadedStAtlasBundle
    suspend fun loadLocalAtlas(): OrbisLocalMemoryAtlas
    suspend fun loadStarSummary(
        bundle: LoadedStAtlasBundle,
        starId: String,
        memoryRef: String,
    ): AtlasStarSummaryOutcome = AtlasStarSummaryOutcome.Unavailable(
        reason = "summary_disabled",
        hint = "尚未开启单星一句话摘要或助手分享授权，当前仅定位到了星点元信息；请如实说明，不要用 atlas-... 引用去 ST 记忆工具多轮盲搜。",
    )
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
    description = "截取或查询当前授权的 ST 星海或本机记忆星盘。优先用 action=status 加显式 memory_ref（纯文本模型也可用），" +
        "capture 带同一 memory_ref 行为一致：当人类在本轮主动发出 atlas-... 引用且已开启 ST 单星一句话与当前助手分享授权时，" +
        "selected_star 返回 summary_available=true 与最多 58 字的 summary_line（可能取自原文首句，非完整原文）；" +
        "若 summary_available=false，请如实告知仅定位到了星点及原因，不要拿 atlas-... 或时间去 ST MCP 多轮盲搜。" +
        "按 star_index、star_type 或默认选星仅定位不返回摘要。",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                putJsonObject("action") {
                    put("type", "string")
                    put("description", "capture 截取画面（默认），status 查统计或单星元信息。")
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
                putJsonObject("memory_ref") {
                    put("type", "string")
                    put("description", "从 ST 星点详情复制的 atlas-... 记忆引用，或上次返回的 selected_star.memory_ref。单独传入即可定位；仅当本轮人类主动发出且已授权助手分享单星一句话时可一并返回 summary_line。")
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
    val starStatus = req.action == AtlasSnapshotAction.STATUS && req.view == AtlasSpectrumViewPreset.STAR
    if (req.action == AtlasSnapshotAction.STATUS && !starStatus) {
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

    if (!useSt && (req.memoryRef != null || starStatus)) throw AtlasSnapshotException("atlas_st_not_configured")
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
    stBundle?.checkGrant()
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
    val statusOnly = req.action == AtlasSnapshotAction.STATUS
    val bundle = backend.loadStAtlas(includeOrbit = modelSupportsImages && !statusOnly)
    bundle.checkGrant()
    val snapshot = bundle.snapshot
    val typeCounts = snapshot.stars.groupingBy { it.type }.eachCount().toSortedMap()

    val resolvedStar = if (req.view == AtlasSpectrumViewPreset.STAR) {
        resolveSpectrumStarTarget(snapshot, req.starIndex1Based, req.starType, req.memoryRef)
            ?: throw AtlasSnapshotException("atlas_star_not_found")
    } else null

    val summaryOutcome: AtlasStarSummaryOutcome? = if (resolvedStar != null && req.memoryRef != null) {
        val starId = snapshot.stars[resolvedStar.originalIndex].id
        backend.loadStarSummary(bundle, starId, req.memoryRef).also {
            bundle.checkGrant()
        }
    } else null

    suspend fun buildSelectedStarJson(): kotlinx.serialization.json.JsonElement {
        val star = resolvedStar ?: return JsonNull
        val ref = snapshot.memoryRefAt(star.originalIndex) ?: throw AtlasSnapshotException("atlas_star_not_found")
        val finalSummary = when (summaryOutcome) {
            is AtlasStarSummaryOutcome.Available -> {
                if (summaryOutcome.verifyStillAuthorized()) summaryOutcome
                else AtlasStarSummaryOutcome.Unavailable(
                    reason = "authorization_changed",
                    hint = "读取期间单星一句话、原消息或助手分享授权已变更，未返回摘要；当前仅保留星点定位。",
                )
            }
            else -> summaryOutcome
        }
        return buildJsonObject {
            put("order", star.displayOrder)
            put("total", snapshot.stars.size)
            put("type", star.type)
            put("family", star.familyName)
            put("stored_at", star.storedAt)
            put("memory_ref", ref)
            when (finalSummary) {
                is AtlasStarSummaryOutcome.Available -> {
                    put("summary_available", true)
                    put("summary_line", finalSummary.line)
                    put("summary_note", ATLAS_SUMMARY_LINE_NOTE)
                }
                is AtlasStarSummaryOutcome.Unavailable -> {
                    put("summary_available", false)
                    put("summary_reason", finalSummary.reason)
                    put("summary_hint", finalSummary.hint)
                }
                null -> {
                    put("summary_available", false)
                    put("summary_reason", "location_only")
                }
            }
        }
    }

    if (statusOnly || !modelSupportsImages) {
        bundle.checkGrant()
        val selected = buildSelectedStarJson()
        val json = buildJsonObject {
            put("ok", statusOnly)
            put("read_only", true)
            if (!statusOnly) {
                put("error", "atlas_model_no_vision")
                put("hint", atlasSnapshotErrorHint("atlas_model_no_vision"))
            }
            put("selected_star", selected)
            put("source", "st_spectrum")
            put("star_count", snapshot.stars.size)
            put("edge_count", snapshot.edges.size)
            put("truncated", snapshot.truncated)
            putJsonObject("type_counts") { typeCounts.forEach { (k, v) -> put(k, v) } }
        }
        bundle.checkGrant()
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

    val b64 = Base64.getEncoder().encodeToString(finalImage.bytes)
    // Perform final grant, summary-auth, and live source-message verification AFTER capture & encoding
    // so any mid-capture revocation or message recall immediately strips the summary before delivery.
    bundle.checkGrant()
    val selectedStarJson = buildSelectedStarJson()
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
        put("selected_star", selectedStarJson)
        put("available_views", JsonArray(AtlasSpectrumViewPreset.entries.map { JsonPrimitive(it.wire) }))
        put(
            "note",
            if (captured != null) {
                "3D 星海漫游截屏。传 memory_ref 可再次定位；若本轮人类主动发送引用且已开启单星一句话与助手分享授权，selected_star 会附带最多 58 字的 summary_line。"
            } else {
                "当前无可用前台 WebGL 画面（$fallbackReason），已自动以原生记忆星盘渲染同一份真实 ST 元信息快照（未改用演示数据）。"
            },
        )
    }
    bundle.checkGrant()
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

internal data class AtlasSummaryAuthSnapshot(
    val busy: Boolean,
    val enabled: Boolean,
    val unreadable: Boolean,
    val generation: Long,
)

internal suspend fun isAtlasStarSummaryStillAuthorized(
    bundleAuthorized: () -> Boolean,
    verifyHumanProvidedRef: suspend () -> Boolean,
    readSummaryAuthorization: () -> AtlasSummaryAuthSnapshot,
    expectedGeneration: Long,
    isAssistantSummaryShareAllowed: () -> Boolean,
): Boolean {
    if (!bundleAuthorized()) return false
    val validRef = try {
        verifyHumanProvidedRef()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
    // The source-message lookup can suspend while the user revokes sharing.
    if (!validRef || !bundleAuthorized()) return false
    val now = readSummaryAuthorization()
    if (now.busy || !now.enabled || now.unreadable || now.generation != expectedGeneration) return false
    return isAssistantSummaryShareAllowed()
}

internal fun createAndroidOrbisAtlasSnapshotTool(
    context: Context,
    assistantId: String,
    modelSupportsImages: Boolean,
    verifyHumanProvidedRef: suspend (memoryRef: String) -> Boolean = { false },
    isAssistantSummaryShareAllowed: () -> Boolean = {
        runCatching {
            val uid = Uuid.parse(assistantId)
            GlobalContext.get().get<SettingsStore>().settingsFlow.value.getAssistantById(uid)?.allowAtlasRefSummary == true
        }.getOrDefault(false)
    },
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

        override suspend fun loadStAtlas(includeOrbit: Boolean): LoadedStAtlasBundle {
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
            val orbitPayload = if (includeOrbit && summaryState.loaded && summaryState.enabled && !summaryState.unreadable && !summaryState.busy) {
                runCatching { conn.atlasSummary.fetchOrbit(credential.revision, snapshot.stars.map { it.id }) }.getOrNull()
            } else null
            return LoadedStAtlasBundle(
                snapshot = snapshot,
                orbitPayload = orbitPayload,
                credentialRevision = credential.revision,
            ) {
                val current = store.state.value
                current.available && current.revision == credential.revision && conn.atlasBootstrap.state.value.readAllowed
            }
        }

        override suspend fun loadStarSummary(
            bundle: LoadedStAtlasBundle,
            starId: String,
            memoryRef: String,
        ): AtlasStarSummaryOutcome {
            bundle.checkGrant()
            val refValidBefore = runCatching { verifyHumanProvidedRef(memoryRef) }.getOrDefault(false)
            if (!refValidBefore) {
                return AtlasStarSummaryOutcome.Unavailable(
                    reason = "not_human_provided_ref",
                    hint = "当前引用并非人类在本轮有效消息中主动发出（或原消息已撤回/变更），仅定位星点元信息；如需查看这颗星的一句话摘要，请让人类在本轮重新发送该 atlas-... 引用。请勿用 atlas-... 去 ST MCP 多轮盲搜。",
                )
            }
            val conn = connections()
            if (!conn.atlasSummary.state.value.loaded) {
                runCatching { conn.atlasSummary.reload() }
            }
            val summaryBefore = conn.atlasSummary.state.value
            if (summaryBefore.busy) {
                return AtlasStarSummaryOutcome.Unavailable(
                    reason = "summary_busy",
                    hint = "星图单星摘要授权正在变更，暂未读取摘要；当前仅保留星点定位，请稍后再试。",
                )
            }
            if (summaryBefore.unreadable) {
                return AtlasStarSummaryOutcome.Unavailable(
                    reason = "summary_unreadable",
                    hint = "本机星图摘要凭据暂时无法读取，仅定位到了星点；请引导人类在「记忆星盘 → 连接设置」重新读取或重新开启，不要去 ST MCP 盲搜。",
                )
            }
            if (!summaryBefore.enabled) {
                return AtlasStarSummaryOutcome.Unavailable(
                    reason = "summary_disabled",
                    hint = "尚未开启「单星一句话摘要」，当前仅定位到了星点元信息；请如实说明，可在「记忆星盘 → 连接设置」开启单星一句话摘要与助手分享授权，不要用 atlas-... 去 ST MCP 多轮盲搜。",
                )
            }
            if (!isAssistantSummaryShareAllowed()) {
                return AtlasStarSummaryOutcome.Unavailable(
                    reason = "assistant_share_not_enabled",
                    hint = "人类尚未为当前助手开启「允许按星图引用查看单星一句话」，当前仅定位到了星点元信息；请如实告知人类可在「记忆星盘 → 连接设置」打开该助手开关后再发一次引用，不要去 ST MCP 多轮盲搜。",
                )
            }
            val genBefore = summaryBefore.generation
            val lookup = conn.atlasSummary.fetchSummary(bundle.credentialRevision, starId)
            bundle.checkGrant()
            suspend fun stillAuthorized(): Boolean = isAtlasStarSummaryStillAuthorized(
                bundleAuthorized = bundle.authorized,
                verifyHumanProvidedRef = { verifyHumanProvidedRef(memoryRef) },
                readSummaryAuthorization = {
                    val now = conn.atlasSummary.state.value
                    AtlasSummaryAuthSnapshot(
                        busy = now.busy,
                        enabled = now.enabled,
                        unreadable = now.unreadable,
                        generation = now.generation,
                    )
                },
                expectedGeneration = genBefore,
                isAssistantSummaryShareAllowed = isAssistantSummaryShareAllowed,
            )
            if (!stillAuthorized()) {
                return AtlasStarSummaryOutcome.Unavailable(
                    reason = "authorization_changed",
                    hint = "读取期间摘要授权、原消息或助手分享开关已变化，未返回摘要；当前仅保留星点定位。",
                )
            }
            return when (lookup) {
                is OrbisAtlasSummaryLookupResult.Loaded -> {
                    val line = lookup.line?.trim().orEmpty()
                    if (line.isNotEmpty()) {
                        AtlasStarSummaryOutcome.Available(line = line, verifyStillAuthorized = ::stillAuthorized)
                    } else {
                        AtlasStarSummaryOutcome.Unavailable(
                            reason = "empty_or_restricted",
                            hint = "ST 未返回该星点的一句话摘要（可能无内容或受限），当前仅定位到了星点元信息；请如实告知人类，不要去 ST MCP 多轮盲搜。",
                        )
                    }
                }
                is OrbisAtlasSummaryLookupResult.AuthInvalid -> when (lookup.reason) {
                    "unsupported" -> AtlasStarSummaryOutcome.Unavailable(
                        reason = "st_unsupported",
                        hint = "当前 ST 服务端暂不支持单星一句话摘要，请先更新 ST；当前仅保留星点定位，请勿去 ST MCP 盲搜。",
                    )
                    "grant_changed" -> {
                        bundle.checkGrant()
                        AtlasStarSummaryOutcome.Unavailable(
                            reason = "authorization_changed",
                            hint = "星图授权已变化，未返回摘要；当前仅保留星点定位。",
                        )
                    }
                    else -> AtlasStarSummaryOutcome.Unavailable(
                        reason = "summary_unauthorized",
                        hint = "ST 单星摘要授权未通过，请人类在「记忆星盘 → 连接设置」核对单星一句话摘要授权；当前仅保留星点定位，请勿盲搜。",
                    )
                }
                OrbisAtlasSummaryLookupResult.Unavailable -> AtlasStarSummaryOutcome.Unavailable(
                    reason = "summary_unavailable",
                    hint = "暂时无法从 ST 读取该星点一句话摘要，当前仅定位到了星点元信息；请如实告知人类，不要去 ST MCP 多轮盲搜。",
                )
            }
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
