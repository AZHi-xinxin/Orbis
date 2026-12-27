package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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
import me.rerere.rikkahub.data.orbis.copyRefForPrompt
import me.rerere.rikkahub.data.orbis.injectSpectrumCaptureBootstrap
import me.rerere.rikkahub.data.orbis.localMemoryAtlas
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryMetadata
import me.rerere.rikkahub.data.orbis.memoryRefAt
import me.rerere.rikkahub.data.orbis.parseAtlasSnapshotRequest
import me.rerere.rikkahub.data.orbis.resolveSpectrumStarTarget
import me.rerere.rikkahub.data.orbis.spectrumPayload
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

    @Test fun starRefSurvivesSortingAndRejectsStaleOrAmbiguousSnapshots() {
        val snap = sampleSnapshot()
        val ref = "atlas-c386d8e8d07342f2e39e189c"
        assertEquals(ref, snap.memoryRefAt(0))
        assertEquals(ref, snap.copyRefForPrompt("0:3", generation = 3))
        listOf("0:2", "0:4", "00:3", "12:3", "-1:3", "0:3 ", ref).forEach {
            assertNull(snap.copyRefForPrompt(it, generation = 3))
        }
        val payload = spectrumPayload(snap)
        assertFalse(payload.contains(ref))
        assertFalse(payload.contains(snap.stars.first().id))
        val changed = snap.copy(stars = snap.stars.take(5).reversed())
        val target = resolveSpectrumStarTarget(changed, memoryRef = ref)!!
        assertEquals(4, target.originalIndex)
        assertEquals(5, target.displayOrder)
        assertEquals(ref, changed.memoryRefAt(target.originalIndex))
        assertNull(resolveSpectrumStarTarget(snap.copy(stars = snap.stars.drop(1)), memoryRef = ref))
        assertNull(resolveSpectrumStarTarget(snap.copy(stars = snap.stars + snap.stars.first()), memoryRef = ref))
        assertNull(snap.copy(stars = Atlas.demo().stars).memoryRefAt(0))
    }

    @Test fun starRefSelectsStOnlyAndRejectsConflictingOrMalformedInput() {
        val ref = sampleSnapshot().memoryRefAt(0)!!
        val single = parseAtlasSnapshotRequest(buildJsonObject { put("memory_ref", ref) })
        assertEquals(AtlasSpectrumViewPreset.STAR, single.view)
        assertEquals(ref, single.memoryRef)
        listOf(
            buildJsonObject { put("memory_ref", "") },
            buildJsonObject { put("memory_ref", sampleSnapshot().stars[0].id) },
            buildJsonObject { put("memory_ref", 3) },
            buildJsonObject { put("memory_ref", ref); put("star_index", 2) },
            buildJsonObject { put("memory_ref", ref); put("star_type", "情感") },
            buildJsonObject { put("memory_ref", ref); put("source", "local") },
            buildJsonObject { put("memory_ref", ref); put("view", "vista") },
        ).forEach { args ->
            val error = runCatching { parseAtlasSnapshotRequest(args) }.exceptionOrNull()
            assertEquals("atlas_invalid_arguments", (error as AtlasSnapshotException).code)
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
        var grantValid = true
        var revokeDuringRender = false
        var orbitRequested = false
        var lastPreset: AtlasSpectrumViewPreset? = null
        var lastStar: ResolvedSpectrumStar? = null

        val backend = object : AtlasSnapshotBackend {
            override fun isStAtlasConfigured(): Boolean = stConfigured
            override suspend fun loadStAtlas(includeOrbit: Boolean): LoadedStAtlasBundle {
                orbitRequested = includeOrbit
                val orbit = if (includeOrbit) """{"identity":["自我"],"identityMore":false,"merges":[],"transient":[]}""" else null
                return LoadedStAtlasBundle(sampleSnapshot(), orbit) { grantValid }
            }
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
                if (revokeDuringRender) grantValid = false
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

        val ref = json1.getValue("selected_star").jsonObject.getValue("memory_ref").jsonPrimitive.content
        assertEquals(sampleSnapshot().copyRefForPrompt("0:3", 3), ref)
        assertFalse(json1.toString().contains(sampleSnapshot().stars.first().id))
        val other = sampleSnapshot().memoryRefAt(3)!!
        val byRef = visionTool.execute(buildJsonObject { put("memory_ref", other) })
        assertEquals(3, lastStar?.originalIndex)
        assertEquals(2, byRef.size)
        val unknown = visionTool.execute(buildJsonObject { put("memory_ref", "atlas-" + "f".repeat(24)) })
        assertEquals(1, unknown.size)
        assertTrue((unknown.single() as UIMessagePart.Text).text.contains("atlas_star_not_found"))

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
        val resolved = textOnlyTool.execute(buildJsonObject { put("action", "status"); put("memory_ref", ref) })
        val resolvedJson = Json.parseToJsonElement((resolved.single() as UIMessagePart.Text).text).jsonObject
        assertEquals("true", resolvedJson.getValue("ok").jsonPrimitive.content)
        val statusStar = resolvedJson.getValue("selected_star").jsonObject
        val captureStar = json1.getValue("selected_star").jsonObject
        assertEquals(captureStar["order"], statusStar["order"])
        assertEquals(captureStar["memory_ref"], statusStar["memory_ref"])
        assertEquals("false", statusStar.getValue("summary_available").jsonPrimitive.content)
        assertFalse(statusStar.containsKey("summary_line"))
        assertFalse(orbitRequested)
        assertFalse(resolvedJson.toString().contains("自我"))

        revokeDuringRender = true
        val stale = visionTool.execute(buildJsonObject { put("memory_ref", ref) })
        val staleJson = Json.parseToJsonElement((stale.single() as UIMessagePart.Text).text).jsonObject
        assertEquals("atlas_st_unauthorized", staleJson.getValue("error").jsonPrimitive.content)
        assertFalse(staleJson.toString().contains(ref))

        // 5. ST not configured -> auto falls back to local_atlas; explicit source=st fails cleanly (never demo)
        stConfigured = false
        val disconnected = visionTool.execute(buildJsonObject { put("memory_ref", ref) })
        assertTrue((disconnected.single() as UIMessagePart.Text).text.contains("atlas_st_not_configured"))
        val localAuto = visionTool.execute(JsonObject(emptyMap()))
        assertEquals(2, localAuto.size)
        val localJson = Json.parseToJsonElement((localAuto[0] as UIMessagePart.Text).text).jsonObject
        assertEquals("local_atlas", localJson.getValue("source").jsonPrimitive.content)

        val forcedSt = visionTool.execute(buildJsonObject { put("source", "st") })
        assertEquals(1, forcedSt.size)
        val forcedStJson = Json.parseToJsonElement((forcedSt[0] as UIMessagePart.Text).text).jsonObject
        assertEquals("atlas_st_not_configured", forcedStJson.getValue("error").jsonPrimitive.content)
    }

    @Test fun humanProvidedRefScopingRejectsOldTurnsAssistantTextAndAutomaticWakes() {
        val refA = "atlas-" + "ab".repeat(12)
        val refB = "atlas-" + "cd".repeat(12)
        val refOld = "atlas-" + "99".repeat(12)

        // Current turn human pasted refA, and an in-flight assistant node is already appended at the tail.
        val activeTurn = listOf(
            me.rerere.ai.ui.UIMessage.user("前几轮提到过 $refOld"),
            me.rerere.ai.ui.UIMessage.assistant("模型以前见过 $refB"),
            me.rerere.ai.ui.UIMessage.user("帮我看下这颗星 ${refA.uppercase()}"),
            me.rerere.ai.ui.UIMessage.assistant(""),
        )
        assertEquals(setOf(refA), me.rerere.rikkahub.data.orbis.extractCurrentTurnHumanAtlasRefs(activeTurn))

        // Next turn without a ref must NOT see old human ref or assistant-mentioned ref.
        val nextTurn = activeTurn.dropLast(1) + listOf(
            me.rerere.ai.ui.UIMessage.assistant("刚才看到 $refA"),
            me.rerere.ai.ui.UIMessage.user("那再看看别的"),
            me.rerere.ai.ui.UIMessage.assistant(""),
        )
        assertTrue(me.rerere.rikkahub.data.orbis.extractCurrentTurnHumanAtlasRefs(nextTurn).isEmpty())

        // Automatic / sentinel wake turns never grant human-provided ref scope.
        assertTrue(me.rerere.rikkahub.data.orbis.extractCurrentTurnHumanAtlasRefs(activeTurn, isAutomaticWake = true).isEmpty())
        val eventTurn = listOf(
            me.rerere.ai.ui.UIMessage(
                role = me.rerere.ai.core.MessageRole.USER,
                parts = listOf(UIMessagePart.Text("哨兵提到 $refA")),
                orbisEvent = me.rerere.ai.ui.OrbisEventMetadata(
                    recordId = "r1",
                    source = "native_sentinel.test",
                    eventId = "e1",
                    receivedAt = 1000L,
                ),
            ),
        )
        assertTrue(me.rerere.rikkahub.data.orbis.extractCurrentTurnHumanAtlasRefs(eventTurn).isEmpty())
    }

    @Test fun explicitMemoryRefFetchesSingleStarSummaryOnceForStatusAndCaptureAndRespectsRevocation() = runBlocking {
        var grantValid = true
        var shareStillValid = true
        var summaryCalls = 0
        var nextSummary: AtlasStarSummaryOutcome = AtlasStarSummaryOutcome.Available(
            line = "一起在海边看流星雨许愿的那一晚…",
            verifyStillAuthorized = { shareStillValid },
        )
        val snap = sampleSnapshot()
        val ref0 = snap.memoryRefAt(0)!!
        val expectedStarId0 = snap.stars[0].id

        val backend = object : AtlasSnapshotBackend {
            override fun isStAtlasConfigured(): Boolean = true
            override suspend fun loadStAtlas(includeOrbit: Boolean): LoadedStAtlasBundle =
                LoadedStAtlasBundle(snap, null, credentialRevision = 7L) { grantValid }
            override suspend fun loadLocalAtlas(): OrbisLocalMemoryAtlas = sampleLocalAtlas()
            override suspend fun loadStarSummary(
                bundle: LoadedStAtlasBundle,
                starId: String,
                memoryRef: String,
            ): AtlasStarSummaryOutcome {
                summaryCalls++
                assertEquals(expectedStarId0, starId)
                assertEquals(ref0, memoryRef)
                assertEquals(7L, bundle.credentialRevision)
                return nextSummary
            }
            override suspend fun captureSpectrumWebGl(
                snapshot: Atlas.Snapshot,
                preset: AtlasSpectrumViewPreset,
                resolvedStar: ResolvedSpectrumStar?,
                aspect: AtlasSnapshotAspect,
                orbitPayload: String?,
            ): AtlasCapturedJpeg? = AtlasCapturedJpeg(fakeJpeg, aspect.widthPx, aspect.heightPx)
            override suspend fun renderNativeBitmap(
                graph: Atlas.Graph,
                displayMode: OrbisAtlasDisplayMode,
                aspect: AtlasSnapshotAspect,
                camera: Atlas.Camera,
                isLocalStates: Boolean,
            ): AtlasCapturedJpeg = AtlasCapturedJpeg(fakeJpeg, aspect.widthPx, aspect.heightPx)
        }

        // 1. Pure-text model + action=status + explicit memory_ref fetches summary ONCE
        val textTool = createOrbisAtlasSnapshotTool(modelSupportsImages = false, backend = backend)
        val statusRes = textTool.execute(buildJsonObject { put("action", "status"); put("memory_ref", ref0) })
        assertEquals(1, summaryCalls)
        val statusStar = Json.parseToJsonElement((statusRes.single() as UIMessagePart.Text).text)
            .jsonObject.getValue("selected_star").jsonObject
        assertEquals("true", statusStar.getValue("summary_available").jsonPrimitive.content)
        assertEquals("一起在海边看流星雨许愿的那一晚…", statusStar.getValue("summary_line").jsonPrimitive.content)
        assertTrue(statusStar.getValue("summary_note").jsonPrimitive.content.contains("58"))

        // 2. Vision model + capture + same explicit memory_ref matches identically
        val visionTool = createOrbisAtlasSnapshotTool(modelSupportsImages = true, backend = backend)
        val capRes = visionTool.execute(buildJsonObject { put("action", "capture"); put("memory_ref", ref0) })
        assertEquals(2, summaryCalls)
        assertEquals(2, capRes.size)
        val capStar = Json.parseToJsonElement((capRes[0] as UIMessagePart.Text).text)
            .jsonObject.getValue("selected_star").jsonObject
        assertEquals("true", capStar.getValue("summary_available").jsonPrimitive.content)
        assertEquals("一起在海边看流星雨许愿的那一晚…", capStar.getValue("summary_line").jsonPrimitive.content)

        // 3. star_index / star_type / default view=star MUST NOT fetch summary
        val byIndex = visionTool.execute(buildJsonObject { put("view", "star"); put("star_index", 1) })
        assertEquals(2, summaryCalls)
        val idxStar = Json.parseToJsonElement((byIndex[0] as UIMessagePart.Text).text)
            .jsonObject.getValue("selected_star").jsonObject
        assertEquals("false", idxStar.getValue("summary_available").jsonPrimitive.content)
        assertEquals("location_only", idxStar.getValue("summary_reason").jsonPrimitive.content)
        assertFalse(idxStar.containsKey("summary_line"))

        // 4. Mid-flight assistant share revocation drops summary_line while preserving location
        shareStillValid = false
        val revokedShare = visionTool.execute(buildJsonObject { put("action", "capture"); put("memory_ref", ref0) })
        assertEquals(3, summaryCalls)
        val revokedStar = Json.parseToJsonElement((revokedShare[0] as UIMessagePart.Text).text)
            .jsonObject.getValue("selected_star").jsonObject
        assertEquals("false", revokedStar.getValue("summary_available").jsonPrimitive.content)
        assertEquals("authorization_changed", revokedStar.getValue("summary_reason").jsonPrimitive.content)
        assertFalse(revokedStar.containsKey("summary_line"))
        assertEquals(ref0, revokedStar.getValue("memory_ref").jsonPrimitive.content)

        // 5. Summary disabled / unavailable preserves location and omits summary_line
        shareStillValid = true
        nextSummary = AtlasStarSummaryOutcome.Unavailable("assistant_share_not_enabled", "请在连接设置开启助手分享")
        val unavail = textTool.execute(buildJsonObject { put("action", "status"); put("memory_ref", ref0) })
        val unavailStar = Json.parseToJsonElement((unavail.single() as UIMessagePart.Text).text)
            .jsonObject.getValue("selected_star").jsonObject
        assertEquals("false", unavailStar.getValue("summary_available").jsonPrimitive.content)
        assertEquals("assistant_share_not_enabled", unavailStar.getValue("summary_reason").jsonPrimitive.content)
        assertFalse(unavailStar.containsKey("summary_line"))
        assertEquals(ref0, unavailStar.getValue("memory_ref").jsonPrimitive.content)

        // 6. Full ST atlas grant revocation fails closed and leaks neither ref nor summary
        grantValid = false
        val failed = textTool.execute(buildJsonObject { put("action", "status"); put("memory_ref", ref0) })
        val failedText = (failed.single() as UIMessagePart.Text).text
        assertTrue(failedText.contains("atlas_st_unauthorized"))
        assertFalse(failedText.contains(ref0))
        assertFalse(failedText.contains("流星雨"))
    }

    @Test fun oldTurnRegenerationAndApprovalResumeLockOriginalHumanMessageIdOnly() {
        val refA = "atlas-" + "ab".repeat(12)
        val refB = "atlas-" + "cd".repeat(12)
        val userA = me.rerere.ai.ui.UIMessage.user("第一轮看这颗星 $refA")
        val replyA = me.rerere.ai.ui.UIMessage.assistant("已定位 A")
        val userB = me.rerere.ai.ui.UIMessage.user("第二轮看另一颗 $refB")
        val replyB = me.rerere.ai.ui.UIMessage.assistant("已定位 B")
        val fullWindow = listOf(userA, replyA, userB, replyB)

        // Regenerating old turn A passes only prefix [userA] at tool creation time:
        // refA is locked to userA.id and allowed; later turn B's refB MUST be rejected!
        val regenScope = me.rerere.rikkahub.data.orbis.captureCurrentTurnHumanAtlasRefScope(listOf(userA))
        assertEquals(setOf(refA), regenScope.refs)
        assertTrue(me.rerere.rikkahub.data.orbis.verifyLiveHumanAtlasRefScope(regenScope, fullWindow, refA))
        assertFalse(me.rerere.rikkahub.data.orbis.verifyLiveHumanAtlasRefScope(regenScope, fullWindow, refB))

        // Approval resume uses prefix before pendingOwner.id; if original human message ID disappears, fail closed.
        val approvalPrefix = fullWindow.takeWhile { it.id != replyA.id }
        val approvalScope = me.rerere.rikkahub.data.orbis.captureCurrentTurnHumanAtlasRefScope(approvalPrefix)
        assertTrue(me.rerere.rikkahub.data.orbis.verifyLiveHumanAtlasRefScope(approvalScope, fullWindow, refA))
        val withoutUserA = listOf(replyA, userB, replyB)
        assertFalse(me.rerere.rikkahub.data.orbis.verifyLiveHumanAtlasRefScope(approvalScope, withoutUserA, refA))
    }

    @Test fun recallAndSyntheticMessagesBlockPriorRefAndMidCaptureRecallStripsSummaryBeforeDelivery() = runBlocking {
        val refOld = "atlas-111111111111111111111111"
        val snap = sampleSnapshot()
        val ref0 = snap.memoryRefAt(0)!!

        // 1. Recalled current message keeps parts in storage but MUST NOT share ref0 OR walk back to refOld.
        val oldUser = me.rerere.ai.ui.UIMessage.user("旧轮发过 $refOld")
        val recalledCurrent = me.rerere.ai.ui.UIMessage.user("撤回前发过 $ref0").copy(orbisRecalled = true)
        assertTrue(me.rerere.rikkahub.data.orbis.captureCurrentTurnHumanAtlasRefScope(listOf(oldUser, recalledCurrent)).isEmpty())

        // 2. Synthetic user turn (e.g. voice opening/visual) MUST NOT share or walk back to refOld.
        val syntheticTurn = me.rerere.ai.ui.UIMessage.user("合成内容 $ref0").copy(isSynthetic = true)
        assertTrue(me.rerere.rikkahub.data.orbis.captureCurrentTurnHumanAtlasRefScope(listOf(oldUser, syntheticTurn)).isEmpty())

        // 3. Mid-capture recall: summary was fetched BEFORE screenshot, then user recalls message
        //    DURING captureSpectrumWebGl -> final delivery MUST strip summary_line!
        val liveMsg = me.rerere.ai.ui.UIMessage.user("请帮我看 $ref0")
        var liveConversationMessages = listOf(liveMsg, me.rerere.ai.ui.UIMessage.assistant(""))
        val lockedScope = me.rerere.rikkahub.data.orbis.captureCurrentTurnHumanAtlasRefScope(liveConversationMessages)
        assertTrue(me.rerere.rikkahub.data.orbis.verifyLiveHumanAtlasRefScope(lockedScope, liveConversationMessages, ref0))

        var captureCalled = false
        var verifyCallsAfterCapture = 0
        val backend = object : AtlasSnapshotBackend {
            override fun isStAtlasConfigured(): Boolean = true
            override suspend fun loadStAtlas(includeOrbit: Boolean): LoadedStAtlasBundle =
                LoadedStAtlasBundle(snap, null, credentialRevision = 9L) { true }
            override suspend fun loadLocalAtlas(): OrbisLocalMemoryAtlas = sampleLocalAtlas()
            override suspend fun loadStarSummary(
                bundle: LoadedStAtlasBundle,
                starId: String,
                memoryRef: String,
            ): AtlasStarSummaryOutcome {
                assertTrue(me.rerere.rikkahub.data.orbis.verifyLiveHumanAtlasRefScope(lockedScope, liveConversationMessages, memoryRef))
                return AtlasStarSummaryOutcome.Available(
                    line = "撤回前不该漏出的一句话…",
                    verifyStillAuthorized = {
                        if (captureCalled) verifyCallsAfterCapture++
                        me.rerere.rikkahub.data.orbis.verifyLiveHumanAtlasRefScope(lockedScope, liveConversationMessages, memoryRef)
                    },
                )
            }
            override suspend fun captureSpectrumWebGl(
                snapshot: Atlas.Snapshot,
                preset: AtlasSpectrumViewPreset,
                resolvedStar: ResolvedSpectrumStar?,
                aspect: AtlasSnapshotAspect,
                orbitPayload: String?,
            ): AtlasCapturedJpeg {
                captureCalled = true
                // Simulate human recalling the message mid-capture (parts retained, orbisRecalled=true)
                liveConversationMessages = listOf(liveMsg.copy(orbisRecalled = true), me.rerere.ai.ui.UIMessage.assistant(""))
                return AtlasCapturedJpeg(fakeJpeg, aspect.widthPx, aspect.heightPx)
            }
            override suspend fun renderNativeBitmap(
                graph: Atlas.Graph,
                displayMode: OrbisAtlasDisplayMode,
                aspect: AtlasSnapshotAspect,
                camera: Atlas.Camera,
                isLocalStates: Boolean,
            ): AtlasCapturedJpeg = AtlasCapturedJpeg(fakeJpeg, aspect.widthPx, aspect.heightPx)
        }

        val visionTool = createOrbisAtlasSnapshotTool(modelSupportsImages = true, backend = backend)
        val res = visionTool.execute(buildJsonObject { put("action", "capture"); put("memory_ref", ref0) })
        assertTrue(captureCalled)
        assertTrue("verifyStillAuthorized must run after capture", verifyCallsAfterCapture >= 1)
        val starJson = Json.parseToJsonElement((res[0] as UIMessagePart.Text).text)
            .jsonObject.getValue("selected_star").jsonObject
        assertEquals("false", starJson.getValue("summary_available").jsonPrimitive.content)
        assertEquals("authorization_changed", starJson.getValue("summary_reason").jsonPrimitive.content)
        assertFalse(starJson.containsKey("summary_line"))
        assertFalse((res[0] as UIMessagePart.Text).text.contains("撤回前不该漏出"))
    }

    @Test fun cloneAssistantResetsAllowAtlasRefSummaryWhilePreservingOriginal() {
        val original = me.rerere.rikkahub.data.model.Assistant(
            name = "星海伙伴",
            allowAtlasRefSummary = true,
        )
        val cloned = me.rerere.rikkahub.ui.pages.assistant.cloneAssistantResettingPrivateGrants(original)
        assertTrue(original.allowAtlasRefSummary)
        assertFalse(cloned.allowAtlasRefSummary)
        assertTrue(cloned.id != original.id)
    }

    @Test fun statusDropsSummaryWhenShareRevokedWhileLastSourceMessageReadSuspends() = runBlocking {
        val snap = sampleSnapshot()
        val ref0 = snap.memoryRefAt(0)!!
        var assistantShareAllowed = true
        val summaryAuth = AtlasSummaryAuthSnapshot(busy = false, enabled = true, unreadable = false, generation = 5L)
        val enteredLastRead = kotlinx.coroutines.CompletableDeferred<Unit>()
        val resumeLastRead = kotlinx.coroutines.CompletableDeferred<Unit>()
        var refReads = 0

        val backend = object : AtlasSnapshotBackend {
            override fun isStAtlasConfigured(): Boolean = true
            override suspend fun loadStAtlas(includeOrbit: Boolean): LoadedStAtlasBundle =
                LoadedStAtlasBundle(snap, null, credentialRevision = 11L) { true }
            override suspend fun loadLocalAtlas(): OrbisLocalMemoryAtlas = sampleLocalAtlas()
            override suspend fun loadStarSummary(
                bundle: LoadedStAtlasBundle,
                starId: String,
                memoryRef: String,
            ): AtlasStarSummaryOutcome {
                val verifyStill: suspend () -> Boolean = {
                    isAtlasStarSummaryStillAuthorized(
                        bundleAuthorized = bundle.authorized,
                        verifyHumanProvidedRef = {
                            refReads++
                            if (refReads == 2) {
                                enteredLastRead.complete(Unit)
                                resumeLastRead.await()
                            }
                            true
                        },
                        readSummaryAuthorization = { summaryAuth },
                        expectedGeneration = 5L,
                        isAssistantSummaryShareAllowed = { assistantShareAllowed },
                    )
                }
                assertTrue(verifyStill()) // post-fetch check passes (refReads == 1)
                return AtlasStarSummaryOutcome.Available(
                    line = "撤权时序测试绝不能泄漏的摘要",
                    verifyStillAuthorized = verifyStill,
                )
            }
            override suspend fun captureSpectrumWebGl(
                snapshot: Atlas.Snapshot,
                preset: AtlasSpectrumViewPreset,
                resolvedStar: ResolvedSpectrumStar?,
                aspect: AtlasSnapshotAspect,
                orbitPayload: String?,
            ): AtlasCapturedJpeg = AtlasCapturedJpeg(fakeJpeg, aspect.widthPx, aspect.heightPx)
            override suspend fun renderNativeBitmap(
                graph: Atlas.Graph,
                displayMode: OrbisAtlasDisplayMode,
                aspect: AtlasSnapshotAspect,
                camera: Atlas.Camera,
                isLocalStates: Boolean,
            ): AtlasCapturedJpeg = AtlasCapturedJpeg(fakeJpeg, aspect.widthPx, aspect.heightPx)
        }

        val textTool = createOrbisAtlasSnapshotTool(modelSupportsImages = false, backend = backend)
        val job = async {
            textTool.execute(buildJsonObject { put("action", "status"); put("memory_ref", ref0) })
        }
        enteredLastRead.await()
        // User revokes assistant sharing while the final DB read is suspended
        assistantShareAllowed = false
        resumeLastRead.complete(Unit)

        val parts = job.await()
        assertEquals(2, refReads)
        val text = (parts.single() as UIMessagePart.Text).text
        val starJson = Json.parseToJsonElement(text).jsonObject.getValue("selected_star").jsonObject
        assertEquals("false", starJson.getValue("summary_available").jsonPrimitive.content)
        assertEquals("authorization_changed", starJson.getValue("summary_reason").jsonPrimitive.content)
        assertFalse(starJson.containsKey("summary_line"))
        assertFalse(text.contains("绝不能泄漏"))
    }

    @Test fun captureDropsSummaryWhenSummaryDisabledWhileLastSourceMessageReadSuspends() = runBlocking {
        val snap = sampleSnapshot()
        val ref0 = snap.memoryRefAt(0)!!
        var summaryAuth = AtlasSummaryAuthSnapshot(busy = false, enabled = true, unreadable = false, generation = 8L)
        val enteredLastRead = kotlinx.coroutines.CompletableDeferred<Unit>()
        val resumeLastRead = kotlinx.coroutines.CompletableDeferred<Unit>()
        var refReads = 0

        val backend = object : AtlasSnapshotBackend {
            override fun isStAtlasConfigured(): Boolean = true
            override suspend fun loadStAtlas(includeOrbit: Boolean): LoadedStAtlasBundle =
                LoadedStAtlasBundle(snap, null, credentialRevision = 12L) { true }
            override suspend fun loadLocalAtlas(): OrbisLocalMemoryAtlas = sampleLocalAtlas()
            override suspend fun loadStarSummary(
                bundle: LoadedStAtlasBundle,
                starId: String,
                memoryRef: String,
            ): AtlasStarSummaryOutcome {
                val verifyStill: suspend () -> Boolean = {
                    isAtlasStarSummaryStillAuthorized(
                        bundleAuthorized = bundle.authorized,
                        verifyHumanProvidedRef = {
                            refReads++
                            if (refReads == 2) {
                                enteredLastRead.complete(Unit)
                                resumeLastRead.await()
                            }
                            true
                        },
                        readSummaryAuthorization = { summaryAuth },
                        expectedGeneration = 8L,
                        isAssistantSummaryShareAllowed = { true },
                    )
                }
                assertTrue(verifyStill()) // post-fetch check passes (refReads == 1)
                return AtlasStarSummaryOutcome.Available(
                    line = "截图末次读库撤权绝不能泄漏的摘要",
                    verifyStillAuthorized = verifyStill,
                )
            }
            override suspend fun captureSpectrumWebGl(
                snapshot: Atlas.Snapshot,
                preset: AtlasSpectrumViewPreset,
                resolvedStar: ResolvedSpectrumStar?,
                aspect: AtlasSnapshotAspect,
                orbitPayload: String?,
            ): AtlasCapturedJpeg = AtlasCapturedJpeg(fakeJpeg, aspect.widthPx, aspect.heightPx)
            override suspend fun renderNativeBitmap(
                graph: Atlas.Graph,
                displayMode: OrbisAtlasDisplayMode,
                aspect: AtlasSnapshotAspect,
                camera: Atlas.Camera,
                isLocalStates: Boolean,
            ): AtlasCapturedJpeg = AtlasCapturedJpeg(fakeJpeg, aspect.widthPx, aspect.heightPx)
        }

        val visionTool = createOrbisAtlasSnapshotTool(modelSupportsImages = true, backend = backend)
        val job = async {
            visionTool.execute(buildJsonObject { put("action", "capture"); put("memory_ref", ref0) })
        }
        enteredLastRead.await()
        // User disables summary (and bumps generation) while final DB read is suspended
        summaryAuth = summaryAuth.copy(enabled = false, generation = 9L)
        resumeLastRead.complete(Unit)

        val parts = job.await()
        assertEquals(2, refReads)
        val text = (parts[0] as UIMessagePart.Text).text
        val starJson = Json.parseToJsonElement(text).jsonObject.getValue("selected_star").jsonObject
        assertEquals("false", starJson.getValue("summary_available").jsonPrimitive.content)
        assertEquals("authorization_changed", starJson.getValue("summary_reason").jsonPrimitive.content)
        assertFalse(starJson.containsKey("summary_line"))
        assertFalse(text.contains("绝不能泄漏"))
    }
}
