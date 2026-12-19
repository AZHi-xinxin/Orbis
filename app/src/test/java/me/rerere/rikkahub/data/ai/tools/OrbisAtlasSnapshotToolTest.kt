package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.AtlasCapturedJpeg
import me.rerere.rikkahub.data.orbis.AtlasSnapshotAction
import me.rerere.rikkahub.data.orbis.AtlasSnapshotAspect
import me.rerere.rikkahub.data.orbis.AtlasSnapshotException
import me.rerere.rikkahub.data.orbis.AtlasSnapshotSource
import me.rerere.rikkahub.data.orbis.AtlasSpectrumViewPreset
import me.rerere.rikkahub.data.orbis.OrbisAtlasDisplayMode
import me.rerere.rikkahub.data.orbis.OrbisLocalMemoryAtlas
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas
import me.rerere.rikkahub.data.orbis.ResolvedSpectrumStar
import me.rerere.rikkahub.data.orbis.buildSpectrumCaptureViewScript
import me.rerere.rikkahub.data.orbis.injectSpectrumCaptureBootstrap
import me.rerere.rikkahub.data.orbis.localMemoryAtlas
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryMetadata
import me.rerere.rikkahub.data.orbis.parseAtlasSnapshotRequest
import me.rerere.rikkahub.data.orbis.resolveSpectrumStarTarget
import org.junit.Assert.*
import org.junit.Test

class OrbisAtlasSnapshotToolTest {
    private fun star(i: Int, type: String, storedAt: String) =
        Atlas.Star(i.toString(16).padStart(64, '0'), type, storedAt)

    private fun sampleSnapshot(): Atlas.Snapshot {
        // Deliberately unsorted timestamps to verify chronological sorting & visitId mapping
        val stars = List(12) { i ->
            val day = 20 - i
            val type = when (i % 4) {
                0 -> "情感"
                1 -> "学习"
                2 -> "规划"
                else -> "工具"
            }
            star(i + 1, type, "2026-12-${day.toString().padStart(2, '0')}T10:00:00Z")
        }
        return Atlas.Snapshot(
            stars = stars,
            edges = listOf(Atlas.Edge(0, 1), Atlas.Edge(2, 3)),
            generatedAt = "2026-12-16T10:00:00Z",
            truncated = false,
        )
    }

    private fun sampleLocalAtlas(): OrbisLocalMemoryAtlas = localMemoryAtlas(
        listOf(
            OrbisMemoryMetadata("m1", "pinned", listOf("日常"), 1765800000000L, 1765800000000L, 1, false),
            OrbisMemoryMetadata("m2", "conditional", listOf("日常", "计划"), 1765800060000L, 1765800060000L, 1, false),
        ),
        availableCount = 2,
    )

    private val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 1, 2, 3, 4)

    @Test fun parsesDefaultsAliasesAndRejectsInvalidArguments() {
        val def = parseAtlasSnapshotRequest(JsonObject(emptyMap()))
        assertEquals(AtlasSnapshotAction.CAPTURE, def.action)
        assertEquals(AtlasSnapshotSource.AUTO, def.source)
        assertEquals(AtlasSpectrumViewPreset.SPIRAL, def.view)
        assertEquals(OrbisAtlasDisplayMode.GALAXY, def.localStyle)
        assertEquals(AtlasSnapshotAspect.LANDSCAPE, def.aspect)

        val chinese = parseAtlasSnapshotRequest(buildJsonObject {
            put("view", "银心")
            put("aspect", "竖屏")
            put("style", "轻量")
        })
        assertEquals(AtlasSpectrumViewPreset.CORE, chinese.view)
        assertEquals(AtlasSnapshotAspect.PORTRAIT, chinese.aspect)
        assertEquals(OrbisAtlasDisplayMode.LIGHTWEIGHT, chinese.localStyle)

        // Passing star_type without explicit view auto-selects STAR close-up
        val autoStar = parseAtlasSnapshotRequest(buildJsonObject { put("star_type", "星焰") })
        assertEquals(AtlasSpectrumViewPreset.STAR, autoStar.view)
        assertEquals("情感", autoStar.starType)

        listOf(
            buildJsonObject { put("unknown", "x") },
            buildJsonObject { put("view", "invalid_view") },
            buildJsonObject { put("star_index", 0) },
            buildJsonObject { put("star_index", 2001) },
            buildJsonObject { put("zoom", 9.0) },
            buildJsonObject { put("action", "delete") },
        ).forEach { bad ->
            val err = runCatching { parseAtlasSnapshotRequest(bad) }.exceptionOrNull()
            assertTrue("Expected AtlasSnapshotException for $bad", err is AtlasSnapshotException)
            assertEquals("atlas_invalid_arguments", (err as AtlasSnapshotException).code)
        }
    }

    @Test fun resolvesChronologicalStarOrderAndVisitIdBoundaryMatchingSpectrumHtml() {
        val snap = sampleSnapshot()
        // Earliest star is original index 11 (2026-12-09), sortedIndex=0 -> visitId=3
        val first = resolveSpectrumStarTarget(snap, starIndex1Based = 1)
        assertNotNull(first)
        assertEquals(0, first!!.sortedIndex)
        assertEquals(1, first.displayOrder)
        assertEquals(11, first.originalIndex)
        assertEquals(3, first.visitId)

        // Boundary at sortedIndex=8 (9th star -> visitId=11) vs sortedIndex=9 (10th star -> visitId=14)
        val ninth = resolveSpectrumStarTarget(snap, starIndex1Based = 9)!!
        val tenth = resolveSpectrumStarTarget(snap, starIndex1Based = 10)!!
        assertEquals(11, ninth.visitId)
        assertEquals(14, tenth.visitId)

        // Latest star overall is original index 0 (2026-12-20, 情感), sortedIndex=11 -> visitId=16
        val latest = resolveSpectrumStarTarget(snap)!!
        assertEquals(11, latest.sortedIndex)
        assertEquals(12, latest.displayOrder)
        assertEquals("情感", latest.type)
        assertEquals("星焰", latest.familyName)
        assertEquals(16, latest.visitId)

        // Latest by type ("规划" -> original index 2, 2026-12-18 -> sortedIndex=9)
        val latestPlan = resolveSpectrumStarTarget(snap, starType = "规划")!!
        assertEquals("规划", latestPlan.type)
        assertEquals("星环", latestPlan.familyName)
        assertEquals(2, latestPlan.originalIndex)

        assertNull(resolveSpectrumStarTarget(snap, starIndex1Based = 99))
    }

    @Test fun injectsBootstrapScriptIntoHeadWithoutCorruptingDocument() {
        val raw = "<!doctype html><html><head><meta charset=\"utf-8\"></head><body><script>boot()</script></body></html>"
        val patched = injectSpectrumCaptureBootstrap(raw)
        assertTrue(patched.indexOf("prefers-reduced-motion") in (patched.indexOf("<head>") + 1) until patched.indexOf("<meta"))
        assertTrue(patched.contains("HTMLCanvasElement.prototype.toBlob"))
        assertTrue(patched.contains("spectrum.capture.ready"))
        assertTrue(patched.contains("boot()"))

        val starScript = buildSpectrumCaptureViewScript(
            AtlasSpectrumViewPreset.STAR,
            ResolvedSpectrumStar(9, 10, 2, "规划", "星环", "2026-12-18T10:00:00Z", 14),
        )
        assertTrue(starScript.contains("data-visit"))
        assertTrue(starScript.contains("'14'"))
    }

    @Test fun toolCapturesStWebGlFallsBackCleanlyAndHonorsVisionCheck() = runBlocking {
        var webGlResult: AtlasCapturedJpeg? = AtlasCapturedJpeg(fakeJpeg, 1024, 576)
        var stConfigured = true
        var lastPreset: AtlasSpectrumViewPreset? = null
        var lastStar: ResolvedSpectrumStar? = null

        val backend = object : AtlasSnapshotBackend {
            override fun isStAtlasConfigured(): Boolean = stConfigured
            override suspend fun loadStAtlas(): LoadedStAtlasBundle =
                LoadedStAtlasBundle(sampleSnapshot(), """{"identity":["自我"],"identityMore":false,"merges":[],"transient":[]}""")
            override suspend fun loadLocalAtlas(): OrbisLocalMemoryAtlas = sampleLocalAtlas()
            override suspend fun captureSpectrumWebGl(
                snapshot: Atlas.Snapshot,
                preset: AtlasSpectrumViewPreset,
                resolvedStar: ResolvedSpectrumStar?,
                aspect: AtlasSnapshotAspect,
                orbitPayload: String?,
            ): AtlasCapturedJpeg? {
                lastPreset = preset
                lastStar = resolvedStar
                return webGlResult
            }
            override suspend fun renderNativeBitmap(
                graph: Atlas.Graph,
                displayMode: OrbisAtlasDisplayMode,
                aspect: AtlasSnapshotAspect,
                camera: Atlas.Camera,
                isLocalStates: Boolean,
            ): AtlasCapturedJpeg = AtlasCapturedJpeg(fakeJpeg, aspect.widthPx, aspect.heightPx)
        }

        // 1. Auto + ST available -> 3D WebGL Spectrum capture + Image part
        val visionTool = createOrbisAtlasSnapshotTool(modelSupportsImages = true, backend = backend)
        val res1 = visionTool.execute(buildJsonObject {
            put("view", "star")
            put("star_type", "情感")
            put("aspect", "square")
        })
        assertEquals(2, res1.size)
        val json1 = Json.parseToJsonElement((res1[0] as UIMessagePart.Text).text).jsonObject
        assertEquals("true", json1.getValue("ok").jsonPrimitive.content)
        assertEquals("webgl_spectrum_1.1.9", json1.getValue("renderer").jsonPrimitive.content)
        assertEquals("true", json1.getValue("orbit_loaded").jsonPrimitive.content)
        assertEquals(12, json1.getValue("selected_star").jsonObject.getValue("order").jsonPrimitive.int)
        assertEquals(AtlasSpectrumViewPreset.STAR, lastPreset)
        assertEquals("情感", lastStar?.type)
        assertTrue((res1[1] as UIMessagePart.Image).url.startsWith("data:image/jpeg;base64,"))

        // 2. WebGL unavailable (e.g. background sentinel) -> honest native galaxy fallback on real ST snapshot
        webGlResult = null
        val resFallback = visionTool.execute(buildJsonObject { put("view", "vista") })
        assertEquals(2, resFallback.size)
        val jsonFallback = Json.parseToJsonElement((resFallback[0] as UIMessagePart.Text).text).jsonObject
        assertEquals("true", jsonFallback.getValue("ok").jsonPrimitive.content)
        assertEquals("native_galaxy_fallback", jsonFallback.getValue("renderer").jsonPrimitive.content)
        assertEquals("foreground_activity_unavailable", jsonFallback.getValue("fallback_reason").jsonPrimitive.content)
        assertEquals(JsonNull, jsonFallback.getValue("selected_star"))

        // 3. Status action returns stats with zero images
        val statusRes = visionTool.execute(buildJsonObject { put("action", "status") })
        assertEquals(1, statusRes.size)
        val statusJson = Json.parseToJsonElement((statusRes[0] as UIMessagePart.Text).text).jsonObject
        assertEquals(12, statusJson.getValue("st_atlas").jsonObject.getValue("star_count").jsonPrimitive.int)
        assertEquals(2, statusJson.getValue("local_atlas").jsonObject.getValue("star_count").jsonPrimitive.int)

        // 4. Non-vision model returns honest error + stats without image
        val textOnlyTool = createOrbisAtlasSnapshotTool(modelSupportsImages = false, backend = backend)
        val noVision = textOnlyTool.execute(JsonObject(emptyMap()))
        assertEquals(1, noVision.size)
        val noVisionJson = Json.parseToJsonElement((noVision[0] as UIMessagePart.Text).text).jsonObject
        assertEquals("false", noVisionJson.getValue("ok").jsonPrimitive.content)
        assertEquals("atlas_model_no_vision", noVisionJson.getValue("error").jsonPrimitive.content)

        // 5. ST not configured -> auto falls back to local_atlas; explicit source=st fails cleanly (never demo)
        stConfigured = false
        val localAuto = visionTool.execute(JsonObject(emptyMap()))
        assertEquals(2, localAuto.size)
        val localJson = Json.parseToJsonElement((localAuto[0] as UIMessagePart.Text).text).jsonObject
        assertEquals("local_atlas", localJson.getValue("source").jsonPrimitive.content)

        val forcedSt = visionTool.execute(buildJsonObject { put("source", "st") })
        assertEquals(1, forcedSt.size)
        val forcedStJson = Json.parseToJsonElement((forcedSt[0] as UIMessagePart.Text).text).jsonObject
        assertEquals("atlas_st_not_configured", forcedStJson.getValue("error").jsonPrimitive.content)
    }
}
