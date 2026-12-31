package me.rerere.rikkahub.ui.floating

import androidx.compose.ui.graphics.Color
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.orbis.market.CreationArchive
import me.rerere.rikkahub.data.orbis.market.CreationImageInfo
import me.rerere.rikkahub.data.orbis.market.CreationImporter
import me.rerere.rikkahub.data.orbis.market.CreationItem
import me.rerere.rikkahub.data.orbis.market.CreationLocalLibrary
import me.rerere.rikkahub.data.orbis.market.CreationLocalManagement
import me.rerere.rikkahub.data.orbis.market.CreationManifest
import me.rerere.rikkahub.data.orbis.market.CreationProvenance
import me.rerere.rikkahub.data.orbis.market.creationSha
import me.rerere.rikkahub.data.orbis.market.decodeCreationPackage
import me.rerere.rikkahub.data.orbis.market.encodeCreationPackage
import me.rerere.rikkahub.data.orbis.plugins.PluginRepository
import me.rerere.rikkahub.data.orbis.theme.LocalThemeFile
import me.rerere.rikkahub.data.orbis.theme.ThemeRepository
import me.rerere.rikkahub.data.orbis.theme.parseLocalThemeFile
import me.rerere.rikkahub.data.orbis.theme.parseTheme
import me.rerere.rikkahub.service.MessageQueueState
import me.rerere.rikkahub.data.orbis.theme.MaterialThemePreset
import me.rerere.rikkahub.data.orbis.theme.optics
import me.rerere.rikkahub.data.orbis.theme.crystals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

class OrbisFloatingChatStyleTest {

    @Test
    fun panelGeometry_defaultBoundsDragResizeAndVisibleHeightClampWorkAccurately() {
        val screenW = 1080
        val screenH = 2400
        val density = 3f

        val compact = OrbisFloatingPanelGeometry.defaultBounds(OrbisFloatingSizePreset.COMPACT, screenW, screenH, density)
        val balanced = OrbisFloatingPanelGeometry.defaultBounds(OrbisFloatingSizePreset.BALANCED, screenW, screenH, density)
        val reading = OrbisFloatingPanelGeometry.defaultBounds(OrbisFloatingSizePreset.READING, screenW, screenH, density)

        assertTrue(compact.height < balanced.height)
        assertTrue(balanced.height < reading.height)
        assertTrue(compact.width <= balanced.width)
        assertTrue(balanced.width <= reading.width)

        assertEquals(OrbisFloatingSizePreset.BALANCED, OrbisFloatingSizePreset.COMPACT.next())
        assertEquals(OrbisFloatingSizePreset.READING, OrbisFloatingSizePreset.BALANCED.next())
        assertEquals(OrbisFloatingSizePreset.COMPACT, OrbisFloatingSizePreset.READING.next())

        val margin = OrbisFloatingPanelGeometry.edgeMarginPx(density)
        val draggedTopLeft = OrbisFloatingPanelGeometry.applyDragDelta(balanced, -5000f, -5000f, screenW, screenH, density)
        assertEquals(margin, draggedTopLeft.x)
        assertEquals(margin, draggedTopLeft.y)
        assertEquals(balanced.width, draggedTopLeft.width)
        assertEquals(balanced.height, draggedTopLeft.height)

        val draggedBottomRight = OrbisFloatingPanelGeometry.applyDragDelta(balanced, 5000f, 5000f, screenW, screenH, density)
        assertEquals(screenW - balanced.width - margin, draggedBottomRight.x)
        assertEquals(screenH - balanced.height - margin, draggedBottomRight.y)

        // Short visible panel (e.g., 420px tall) can glide all the way down to bottom edge using visibleHeightOverride.
        val shortBottom = OrbisFloatingPanelGeometry.applyDragDelta(
            start = balanced,
            dxPx = 0f,
            dyPx = 5000f,
            screenW = screenW,
            screenH = screenH,
            density = density,
            visibleHeightOverride = 420,
        )
        assertEquals(screenH - 420 - margin, shortBottom.y)

        val shrunk = OrbisFloatingPanelGeometry.applyResizeDelta(balanced, -9000f, -9000f, screenW, screenH, density)
        assertEquals(OrbisFloatingPanelGeometry.minWidthPx(screenW, density), shrunk.width)
        assertEquals(OrbisFloatingPanelGeometry.minHeightPx(screenH, density), shrunk.height)

        val cornerStart = OrbisFloatingPanelBounds(
            x = screenW - shrunk.width - margin,
            y = screenH - shrunk.height - margin,
            width = shrunk.width,
            height = shrunk.height,
        )
        val expanded = OrbisFloatingPanelGeometry.applyResizeDelta(cornerStart, 4000f, 4000f, screenW, screenH, density)
        assertEquals(OrbisFloatingPanelGeometry.maxWidthPx(screenW, density), expanded.width)
        assertEquals(OrbisFloatingPanelGeometry.maxHeightPx(screenH, density), expanded.height)
        assertTrue(expanded.x >= margin && expanded.x + expanded.width <= screenW - margin)
        assertTrue(expanded.y >= margin && expanded.y + expanded.height <= screenH - margin)

        val midY = OrbisFloatingPanelBounds(x = 60, y = 520, width = compact.width, height = compact.height)
        val cycled = OrbisFloatingPanelGeometry.applySizePreset(OrbisFloatingSizePreset.BALANCED, midY, screenW, screenH, density)
        assertEquals(520, cycled.y)
        assertEquals(balanced.width, cycled.width)
        assertEquals(balanced.height, cycled.height)
    }

    @Test
    fun builtInThreePresets_matchExactDesignTokensBlurFallbackAndContrastFloor() {
        // Default / legacy follow_theme fall back cleanly to MIST_BLUE (雾蓝 · 毛玻璃); dark keys stay FROSTED_GLASS
        assertEquals(OrbisFloatingCardPreset.MIST_BLUE, OrbisFloatingCardPreset.fromKey(null))
        assertEquals(OrbisFloatingCardPreset.MIST_BLUE, OrbisFloatingCardPreset.fromKey("follow_theme"))
        assertEquals(OrbisFloatingCardPreset.FROSTED_GLASS, OrbisFloatingCardPreset.fromKey("frosted_glass"))
        assertEquals(OrbisFloatingCardPreset.FROSTED_GLASS, OrbisFloatingCardPreset.fromKey("night_glass"))
        assertEquals(OrbisFloatingCardPreset.DEEPSEEK_OFFICIAL, OrbisFloatingCardPreset.fromKey("deepseek"))

        // 1. Dark Mist Frosted Glass: #0E1B22->#142831 / #F8FAFC / #D8E9F0, 56% + 25dp blur
        val darkGlass = resolveOrbisFloatingCardStyle("frosted_glass", hardwareBlurAvailable = true)
        assertEquals(Color(0xFF0E1B22), darkGlass.containerBg)
        assertEquals(Color(0xFF142831), darkGlass.containerGradientEnd)
        assertEquals(Color(0xFFF8FAFC), darkGlass.titleColor)
        assertEquals(Color(0xFFD8E9F0), darkGlass.subtitleColor)
        assertEquals(0.56f, darkGlass.effectiveOpacity, 0.001f)
        assertEquals(25, darkGlass.blurRadiusDp)
        assertEquals(24, darkGlass.cornerRadiusDp)
        assertTrue("dark glass worst-case contrast >= 4.5", darkGlass.worstCaseContrast >= 4.5)

        // 2. Icy Clear Glass: #F4F8FF->#E5EFFA / #111827 / #304657, 62% + 11dp blur
        val lightGlass = resolveOrbisFloatingCardStyle("frosted_light", hardwareBlurAvailable = true)
        assertEquals(Color(0xFFF4F8FF), lightGlass.containerBg)
        assertEquals(Color(0xFFE5EFFA), lightGlass.containerGradientEnd)
        assertEquals(Color(0xFF111827), lightGlass.titleColor)
        assertEquals(Color(0xFF304657), lightGlass.subtitleColor)
        assertEquals(0.62f, lightGlass.effectiveOpacity, 0.001f)
        assertEquals(11, lightGlass.blurRadiusDp)
        assertTrue(lightGlass.inlineIdentity)
        assertTrue("light glass worst-case contrast >= 4.5", lightGlass.worstCaseContrast >= 4.5)

        // 3. DeepSeek Clean: #FFFFFF->#FAFBFF / #172033 / #475569 / #3B57E8, 96% + 0 blur
        val ds = resolveOrbisFloatingCardStyle("deepseek", hardwareBlurAvailable = true)
        assertEquals(Color(0xFFFFFFFF), ds.containerBg)
        assertEquals(Color(0xFFFAFBFF), ds.containerGradientEnd)
        assertEquals(Color(0xFF172033), ds.titleColor)
        assertEquals(Color(0xFF475569), ds.subtitleColor)
        assertEquals(Color(0xFF3B57E8), ds.accentColor)
        assertEquals(0.96f, ds.effectiveOpacity, 0.001f)
        assertEquals(0, ds.blurRadiusDp)
        assertEquals(22, ds.cornerRadiusDp)
        assertTrue("deepseek accent contrast >= 4.5", colorContrastRatio(ds.onAccentColor, ds.accentColor) >= 4.5)
        assertTrue("deepseek worst-case contrast >= 4.5", ds.worstCaseContrast >= 4.5)

        // Hardware blur disabled fallback lifts veil to 92% dark / 94% light while keeping materialAlpha honest
        val darkNoBlur = resolveOrbisFloatingCardStyle("frosted_glass", hardwareBlurAvailable = false)
        assertEquals(0, darkNoBlur.blurRadiusDp)
        assertTrue("dark no-blur veil lifted", darkNoBlur.readingVeilAlpha > darkGlass.readingVeilAlpha)
        assertTrue(darkNoBlur.worstCaseContrast >= 4.5)

        val lightNoBlur = resolveOrbisFloatingCardStyle("frosted_light", hardwareBlurAvailable = false)
        assertEquals(0, lightNoBlur.blurRadiusDp)
        assertTrue("light no-blur veil lifted", lightNoBlur.readingVeilAlpha > lightGlass.readingVeilAlpha)
        assertTrue(lightNoBlur.worstCaseContrast >= 4.5)

        // Opacity clamping 20%..100% + text color switching stays >=4.5 worst-case contrast across ALL 8 options!
        val minOpacity = resolveOrbisFloatingCardStyle("frosted_glass", userOpacityOverride = 0.05f, hardwareBlurAvailable = true)
        assertEquals(FLOATING_CARD_MIN_OPACITY, minOpacity.effectiveOpacity, 0.001f)
        assertTrue("even at 20% opacity reading veil keeps contrast >= 4.5", minOpacity.worstCaseContrast >= 4.5)

        for (opt in OrbisFloatingTextColorOption.entries) {
            for (preset in OrbisFloatingCardPreset.entries) {
                val styled = resolveOrbisFloatingCardStyle(
                    presetKey = preset.key,
                    userOpacityOverride = 0.35f,
                    userTextColorOverride = opt.key,
                    hardwareBlurAvailable = true,
                )
                assertTrue(
                    "preset=$preset ink=$opt worst-case contrast=${styled.worstCaseContrast}",
                    styled.worstCaseContrast >= 4.5,
                )
                if (opt.color != null && preset.finish == null) {
                    assertEquals(opt.color, styled.titleColor)
                }
            }
        }
    }

    @Test
    fun clearFinishes_shareThemeOptics_keepLocalInk_andIgnoreStaleDarkOverrides() {
        val finishes = mapOf(
            MaterialThemePreset.FROSTED to (.30f to 20),
            MaterialThemePreset.LIQUID_STILL to (.14f to 3),
            MaterialThemePreset.ICE to (.28f to 14),
        )
        assertEquals(6, OrbisFloatingCardPreset.entries.map { it.key }.distinct().size)
        for ((finish, params) in finishes) {
            val preset = OrbisFloatingCardPreset.fromKey(finish.id)
            assertEquals(finish.title, preset.label)
            assertEquals(finish, preset.finish)
            assertEquals(params.first, preset.defaultOpacity, .001f)
            assertEquals(params.second, preset.defaultBlurDp)
            for (blur in listOf(false, true)) {
                val style = resolveOrbisFloatingCardStyle(preset.key, 1f, "pure_white", blur)
                assertEquals(resolveOrbisFloatingCardStyle(preset.key, hardwareBlurAvailable = blur), style)
                assertFalse(style.adjustable)
                assertFalse(style.isDarkBacking)
                assertEquals(params.first, style.materialAlpha, .001f)
                assertEquals(if (blur) params.second else 0, style.blurRadiusDp)
                assertTrue(style.readingVeilAlpha > 0f && style.readingVeilAlpha < 1f)
                assertTrue(style.worstCaseContrast >= 4.5)
                assertTrue(colorContrastRatio(style.onAccentColor, style.accentColor) >= 4.5)
                for (field in listOf(style.fieldStart, style.fieldEnd)) {
                    fun channel(f: Float, bg: Float) = f * field.alpha + bg * style.materialAlpha * (1 - field.alpha)
                    val dark = Color(channel(field.red, .90f), channel(field.green, .93f), channel(field.blue, .97f))
                    assertTrue(colorContrastRatio(style.fieldPlaceholder, dark) >= 4.5)
                }
            }
        }
        assertEquals(0f, MaterialThemePreset.LIQUID_STILL.optics().flow, 0f)
        assertFalse(MaterialThemePreset.LIQUID_STILL.optics().shimmer)
        assertEquals("ice", MaterialThemePreset.ICE.crystals()?.type)
        assertNull(MaterialThemePreset.FROSTED.crystals())
    }

    @Test
    fun popupSkin_strictValidationControlFieldsNinePatchAndMarketImportRoundTrip() {
        val fakePng = ByteArray(128) { (it + 7).toByte() }
        val frameHash = creationSha(fakePng)
        val frameName = "$frameHash.png"
        val validSkinJson = """
            {
              "schemaVersion": 1,
              "name": "暗夜街机果冻",
              "base": "cyber",
              "surface": "#120F1D",
              "surfaceEnd": "#1D152E",
              "text": "#F8FAFC",
              "muted": "#C9BFE6",
              "accent": "#FF7A3D",
              "onAccent": "#1B0D06",
              "field": "#2A1B45",
              "opacity": 0.88,
              "blurDp": 16,
              "radiusDp": 22,
              "fieldRadiusDp": 18,
              "frame": "$frameName",
              "capDp": 24,
              "control": "jelly",
              "fieldEnd": "#4E2A70",
              "fieldInk": "#FFF5EE"
            }
        """.trimIndent()

        val parsed = parsePopupSkin(validSkinJson)
        assertEquals("暗夜街机果冻", parsed.name)
        assertEquals("jelly", parsed.control)
        assertEquals("#4E2A70", parsed.fieldEnd)
        assertEquals("#FFF5EE", parsed.fieldInk)
        assertEquals(24, parsed.capDp)

        // Dimension check for @3x nine-patch: capDp=24 needs >= 24*6+1 = 145px
        validatePopupSkinFrameDimensions(parsed, 145, 145)
        assertTrue(runCatching { validatePopupSkinFrameDimensions(parsed, 144, 145) }.isFailure)

        // Paired field rejections: frame without capDp, partial control group, unknown base/control, bad opacity
        val invalidSkins = listOf(
            // frame without capDp
            """{"schemaVersion":1,"name":"坏框","base":"cyber","surface":"#111111","surfaceEnd":"#222222","text":"#FFFFFF","muted":"#CCCCCC","accent":"#FF6600","onAccent":"#000000","field":"#1A1A1A","opacity":0.8,"blurDp":10,"radiusDp":20,"fieldRadiusDp":16,"frame":"$frameName"}""",
            // control without fieldEnd/fieldInk
            """{"schemaVersion":1,"name":"缺字段","base":"cyber","surface":"#111111","surfaceEnd":"#222222","text":"#FFFFFF","muted":"#CCCCCC","accent":"#FF6600","onAccent":"#000000","field":"#1A1A1A","opacity":0.8,"blurDp":10,"radiusDp":20,"fieldRadiusDp":16,"control":"jelly"}""",
            // invalid control enum
            """{"schemaVersion":1,"name":"坏控件","base":"cyber","surface":"#111111","surfaceEnd":"#222222","text":"#FFFFFF","muted":"#CCCCCC","accent":"#FF6600","onAccent":"#000000","field":"#1A1A1A","opacity":0.8,"blurDp":10,"radiusDp":20,"fieldRadiusDp":16,"control":"wood","fieldEnd":"#333333","fieldInk":"#FFFFFF"}""",
            // opacity below 0.2
            """{"schemaVersion":1,"name":"太透","base":"frosted_glass","surface":"#111111","surfaceEnd":"#222222","text":"#FFFFFF","muted":"#CCCCCC","accent":"#FF6600","onAccent":"#000000","field":"#1A1A1A","opacity":0.15,"blurDp":10,"radiusDp":20,"fieldRadiusDp":16}""",
            // unknown extra key
            """{"schemaVersion":1,"name":"多余键","base":"frosted_glass","surface":"#111111","surfaceEnd":"#222222","text":"#FFFFFF","muted":"#CCCCCC","accent":"#FF6600","onAccent":"#000000","field":"#1A1A1A","opacity":0.8,"blurDp":10,"radiusDp":20,"fieldRadiusDp":16,"extra":1}""",
        )
        invalidSkins.forEach { bad ->
            assertTrue("Expected parsePopupSkin failure for $bad", runCatching { parsePopupSkin(bad) }.isFailure)
        }

        // Full orbis-creation v1 ZIP -> CreationLocalLibrary -> CreationImporter -> PopupSkinStore -> resolve -> delete
        val tempRoot = Files.createTempDirectory("orbis-popup-skin-test-").toFile()
        try {
            val skinBytes = validSkinJson.toByteArray(Charsets.UTF_8)
            val skinSha = creationSha(skinBytes)
            val manifest = CreationManifest(
                kind = "popup_skin",
                title = "暗夜街机果冻",
                summary = "黑底果冻输入框与街机装饰框",
                license = "CC0-1.0",
                attribution = "",
                provenance = CreationProvenance(type = "original", source = "Orbis 官方制作"),
                tags = listOf("弹窗", "街机"),
                items = listOf(
                    CreationItem("popup_skin", "暗夜街机果冻", "popup_skin", "popup_skin.json", skinSha, skinBytes.size, "application/json"),
                    CreationItem("P001", "装饰框", "image", "assets/$frameName", frameHash, fakePng.size, "image/png"),
                ),
            )
            val archive = CreationArchive(
                manifest = manifest,
                files = mapOf("popup_skin.json" to skinBytes, "assets/$frameName" to fakePng),
            )
            val fakeInspect: (ByteArray) -> CreationImageInfo = { CreationImageInfo(300, 300, "image/png") }
            val zipBytes = encodeCreationPackage(archive, fakeInspect)
            val decoded = decodeCreationPackage(zipBytes, fakeInspect)
            assertEquals("popup_skin", decoded.manifest.kind)
            assertEquals("jelly", decoded.popupSkin?.control)

            val creationsDir = File(tempRoot, "orbis-creations/owner1").apply { mkdirs() }
            val themesDir = File(tempRoot, "orbis-themes/owner1").apply { mkdirs() }
            val pluginsDir = File(tempRoot, "orbis-plugins/owner1").apply { mkdirs() }
            val skinStore = PopupSkinStore(File(tempRoot, "orbis-popup-skins"))
            val library = CreationLocalLibrary(
                root = creationsDir,
                themes = ThemeRepository(themesDir),
                plugins = PluginRepository(pluginsDir),
                imageInspector = fakeInspect,
                popupSkins = skinStore,
            )
            val prepared = library.prepareFile(zipBytes)
            val importer = CreationImporter(library)
            val plan = importer.inspect(prepared)
            val result = importer.importNew(plan)
            assertEquals(skinSha, result.popupSkinId)

            val loaded = skinStore.find(skinSha)
            assertNotNull(loaded)
            assertEquals("暗夜街机果冻", loaded!!.definition.name)
            assertTrue(loaded.frameFile!!.isFile)

            // Official Market skins lock their curated palette & opacity (ignore human custom overrides).
            val resolved = resolveOrbisFloatingCardStyle(
                presetKey = "frosted_glass",
                userOpacityOverride = 0.25f,
                userTextColorOverride = "deep_ink",
                activeSkin = loaded,
            )
            assertEquals(PopupControlStyle.JELLY, resolved.controlStyle)
            assertEquals(Color(0xFF4E2A70), resolved.fieldEnd)
            assertEquals(Color(0xFFFFF5EE), resolved.fieldInk)
            assertEquals(Color(0xFFF8FAFC), resolved.titleColor)
            assertEquals(0.88f, resolved.effectiveOpacity, 0.001f)
            assertEquals(24, resolved.capDp)
            assertNotNull(resolved.frameFile)
            assertTrue(resolved.worstCaseContrast >= 4.5)

            // Cross-assistant shared ownership: Assistant B installs the exact same skin; deleting from A keeps B intact!
            val creationsDirB = File(tempRoot, "orbis-creations/owner2").apply { mkdirs() }
            val themesDirB = File(tempRoot, "orbis-themes/owner2").apply { mkdirs() }
            val pluginsDirB = File(tempRoot, "orbis-plugins/owner2").apply { mkdirs() }
            val libraryB = CreationLocalLibrary(
                root = creationsDirB,
                themes = ThemeRepository(themesDirB),
                plugins = PluginRepository(pluginsDirB),
                imageInspector = fakeInspect,
                popupSkins = skinStore,
            )
            val importerB = CreationImporter(libraryB)
            val resB = importerB.importNew(importerB.inspect(libraryB.prepareFile(zipBytes)))
            assertEquals(skinSha, resB.popupSkinId)

            val managementA = CreationLocalManagement(library)
            val managementB = CreationLocalManagement(libraryB)
            val rowA = managementA.installed().single { it.installation.kind == "popup_skin" }
            assertEquals(1, rowA.sharedRecordCount)
            val delA = managementA.deleteInstallation(rowA.installation.id, rowA.expectedSnapshot)
            assertFalse("Deleting owner1 copy must NOT remove shared file still owned by owner2", delA.importedContentDeleted)
            val stillForB = skinStore.find(skinSha)
            assertNotNull("owner2 skin must remain readable after owner1 deletes", stillForB)
            assertTrue("owner2 nine-patch PNG must still exist", stillForB!!.frameFile!!.isFile)
            val rowB = managementB.installed().single { it.installation.kind == "popup_skin" }
            assertTrue(rowB.present && rowB.canDelete)
            assertEquals(0, rowB.sharedRecordCount)

            // Deleting the last remaining copy (owner2) physically deletes the skin & PNG, and lookup falls back to built-in.
            val delB = managementB.deleteInstallation(rowB.installation.id, rowB.expectedSnapshot)
            assertTrue("Deleting last remaining owner must physically delete skin", delB.importedContentDeleted)
            assertNull(skinStore.find(skinSha))
            val fallbackStyle = resolveOrbisFloatingCardStyle(presetKey = "frosted_glass", activeSkin = skinStore.find(skinSha))
            assertNull(fallbackStyle.skinId)
            assertEquals(OrbisFloatingCardPreset.FROSTED_GLASS, fallbackStyle.preset)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun legacyThemeFloatingCard_remainsReadCompatibleInThemeParser() {
        val legacyJson = """
            {
              "schemaVersion": 1,
              "name": "旧主题兼容测试",
              "floatingCard": {
                "style": "frosted",
                "bg": "#F5F8FD",
                "text": "#182230",
                "opacity": 0.82,
                "radius": 24
              }
            }
        """.trimIndent()
        val parsed = parseTheme(legacyJson)
        assertEquals("frosted", parsed.floatingCard?.style)
        val local = parseLocalThemeFile(legacyJson.toByteArray())
        assertTrue(local is LocalThemeFile.Design)
    }

    @Test
    fun buildUiState_exposesAssistantIdAndReasoningForFloatingPopup() {
        val assistantId = Uuid.random()
        val assistant = Assistant(id = assistantId, name = "沈止戈", avatar = Avatar.Emoji("🌙"))
        val conversation = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "晚安",
            messageNodes = listOf(
                MessageNode.of(
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Reasoning("先确认一下时间"),
                            UIMessagePart.Text("早点休息。"),
                        ),
                    )
                ),
            ),
        )
        val ui = buildOrbisFloatingChatUiState(
            conversation = conversation,
            assistant = assistant,
            generating = false,
            processingStatus = null,
            queue = MessageQueueState(),
            error = null,
        )
        assertEquals(assistantId, ui.assistantId)
        assertEquals("先确认一下时间", ui.reasoningText)
        assertEquals("早点休息。", ui.preview)
        assertFalse(ui.previewIsReasoning)
    }

    @Test
    fun realMarketPopupSkinBundles_all29DecodeValidateImportAndResolveCleanly() {
        val publishDir = System.getenv("ORBIS_POPUP_PUBLISH_DIR")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let(::File)
            ?: return
        if (!publishDir.isDirectory) return
        val zips = publishDir.listFiles { f -> f.isFile && f.name.endsWith(".zip") }?.sortedBy { it.name }.orEmpty()
        if (zips.isEmpty()) return
        assertEquals("Expected all 29 published popup_skin bundles", 29, zips.size)

        // Read PNG header width/height directly in pure JVM without Android BitmapFactory native stub.
        fun pngInspect(bytes: ByteArray): CreationImageInfo {
            require(bytes.size >= 24 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte())
            fun u32(off: Int): Int =
                ((bytes[off].toInt() and 0xFF) shl 24) or
                    ((bytes[off + 1].toInt() and 0xFF) shl 16) or
                    ((bytes[off + 2].toInt() and 0xFF) shl 8) or
                    (bytes[off + 3].toInt() and 0xFF)
            return CreationImageInfo(u32(16), u32(20), "image/png")
        }

        val tempRoot = Files.createTempDirectory("orbis-real-29-popup-skins-").toFile()
        try {
            val creationsDir = File(tempRoot, "orbis-creations/owner1").apply { mkdirs() }
            val themesDir = File(tempRoot, "orbis-themes/owner1").apply { mkdirs() }
            val pluginsDir = File(tempRoot, "orbis-plugins/owner1").apply { mkdirs() }
            val skinStore = PopupSkinStore(File(tempRoot, "orbis-popup-skins"))
            val library = CreationLocalLibrary(
                root = creationsDir,
                themes = ThemeRepository(themesDir),
                plugins = PluginRepository(pluginsDir),
                imageInspector = ::pngInspect,
                popupSkins = skinStore,
            )
            val importer = CreationImporter(library)
            var arcadeLoaded: LoadedPopupSkin? = null
            var fogLoaded: LoadedPopupSkin? = null
            var fogZipSha: String? = null

            zips.forEach { zipFile ->
                val raw = zipFile.readBytes()
                val archive = decodeCreationPackage(raw, ::pngInspect)
                assertEquals("kind mismatch in ${zipFile.name}", "popup_skin", archive.manifest.kind)
                assertNotNull("popupSkin missing in ${zipFile.name}", archive.popupSkin)

                val prepared = library.prepareFile(raw)
                val plan = importer.inspect(prepared)
                val result = importer.importNew(plan)
                val skinId = result.popupSkinId
                assertNotNull("popupSkinId missing after import for ${zipFile.name}", skinId)

                val loaded = skinStore.find(skinId)
                assertNotNull("skinStore failed to load ${zipFile.name}", loaded)
                val resolved = resolveOrbisFloatingCardStyle(presetKey = "frosted_glass", activeSkin = loaded)
                assertEquals(loaded!!.definition.name, resolved.skinName)
                assertTrue("contrast < 4.5 for ${zipFile.name}: ${resolved.worstCaseContrast}", resolved.worstCaseContrast >= 4.5)
                if (zipFile.name == "arcade.zip") {
                    arcadeLoaded = loaded
                }
                if (zipFile.name == "fog.zip") {
                    fogLoaded = loaded
                    fogZipSha = creationSha(raw)
                }
            }

            val arcade = requireNotNull(arcadeLoaded) { "arcade.zip must be present" }
            assertEquals("午夜续币", arcade.definition.name)
            assertEquals("jelly", arcade.definition.control)
            assertEquals("#000000", arcade.definition.surface)
            assertEquals(76, arcade.definition.capDp)

            val fog = requireNotNull(fogLoaded) { "fog.zip must be present" }
            assertEquals("极夜微光", fog.definition.name)
            assertEquals(0.75f, fog.definition.opacity, 0.001f)
            assertTrue("Expected fog.zip sha prefix ac87f31589d6, got $fogZipSha", fogZipSha!!.startsWith("ac87f31589d6"))
            assertEquals(29, skinStore.list().size)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
