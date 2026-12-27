package me.rerere.rikkahub.data.orbis.character

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class CharacterPresentationTest {
    @get:Rule val folder = TemporaryFolder()
    private val owner = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val bytes = "synthetic-not-pixels".toByteArray()
    private val png = "synthetic-portrait-pixels".toByteArray()
    private fun asset(id: String, emotion: String = "calm", kind: CharacterAssetKind = CharacterAssetKind.EXPRESSION) =
        CharacterAsset(id, kind, emotion, characterSha(bytes), 100, 100, emotion,
            faceAnchor = CharacterFaceAnchor("synthetic", .2f, .3f, .6f, .25f))
    private fun presentation() = CharacterPresentation(assets = listOf(asset("calm"), asset("smile", "smile"), asset("angry", "angry"), asset("pose", kind = CharacterAssetKind.POSE)))
    private fun draft() = CharacterDraft(CharacterPack(sha256 = characterSha(png), width = 100, height = 100), CharacterInteractions(), png,
        presentation(), mapOf(characterSha(bytes) to bytes))

    @Test fun emptyWidgetNeverUsesRoomPortrait() { assertNull(CharacterPresentation().widgetAsset(0)) }
    @Test fun displayFramingRoundTripsButDoesNotChangeImageBytes() {
        val a = asset("fold", kind = CharacterAssetKind.POSE).copy(trimBodyAtCardEdge = true)
        val d = draft().copy(presentation = CharacterPresentation(assets = listOf(a)))
        val out = ByteArrayOutputStream(); CharacterArchive.write(out, d, false)
        val read = CharacterArchive.read(out.toByteArray().inputStream())
        assertTrue(read.presentation!!.assets.single().trimBodyAtCardEdge)
        assertArrayEquals(bytes, read.assets[a.sha256])
        assertFalse(asset("legacy").trimBodyAtCardEdge)
    }
    @Test fun policyFiltersCurrentAndCycling() {
        val p = presentation().copy(widgetAssetId = "angry", expressionPolicy = CharacterExpressionPolicy(listOf("calm", "smile"), 1000))
        assertEquals("angry", p.widgetAsset(100)?.id) // Body stays; disallowed face is replaced.
        assertEquals("calm", p.widgetLayers(100).expression?.id)
        assertEquals("smile", p.cycle(CharacterAssetKind.EXPRESSION, 100).widgetExpressionId)
        assertEquals("angry", p.cycle(CharacterAssetKind.EXPRESSION, 100).widgetAssetId)
        assertFalse(p.allowedAssets(100).any { it.emotion == "angry" })
    }
    @Test fun expiryRestoresAvailableSet() { assertEquals(4, presentation().copy(expressionPolicy = CharacterExpressionPolicy(listOf("calm"), 1000)).allowedAssets(1000).size) }
    @Test fun poseAlsoHonorsPolicy() { assertTrue(presentation().copy(expressionPolicy = CharacterExpressionPolicy(listOf("smile"), 1000)).allowedAssets(10, CharacterAssetKind.POSE).isEmpty()) }
    @Test fun expressionAndPoseAreIndependentAndPolicyUsesVisibleFace() {
        val p = presentation().copy(widgetAssetId = "pose").selectSprite("smile", 10)
        assertEquals("pose", p.widgetAssetId)
        assertEquals("smile", p.widgetLayers(10).expression?.id)
        val calm = p.copy(expressionPolicy = CharacterExpressionPolicy(listOf("calm"), 100))
        assertEquals("pose", calm.widgetAsset(20)?.id)
        assertNotEquals("smile", calm.widgetLayers(20).expression?.id)
        assertEquals("smile", calm.widgetLayers(100).expression?.id)
    }
    @Test fun unknownAlignmentNeverChangesTheBodyToFakeExpressionSwitch() {
        val p = presentation().let { it.copy(assets = it.assets.map { a -> a.copy(faceAnchor = null) }, widgetAssetId = "pose") }
        assertEquals(p, p.cycle(CharacterAssetKind.EXPRESSION, 0))
        assertThrows(IllegalArgumentException::class.java) { p.selectSprite("smile", 0) }
    }
    @Test fun alignmentMustBeValidAndSurvivesArchiveRoundTrip() {
        val d = draft(); val out = ByteArrayOutputStream(); CharacterArchive.write(out, d, false)
        assertEquals(d.presentation!!.assets.first().faceAnchor, CharacterArchive.read(out.toByteArray().inputStream()).presentation!!.assets.first().faceAnchor)
        val a = asset("bad").copy(faceAnchor = CharacterFaceAnchor("group", Float.NaN, .1f, .2f, .2f))
        assertThrows(IllegalArgumentException::class.java) { validatePresentation(CharacterPresentation(assets = listOf(a))) }
    }
    @Test fun emptyAllowedRejects() { assertThrows(IllegalArgumentException::class.java) { validatePresentation(presentation().copy(expressionPolicy = CharacterExpressionPolicy(emptyList(), 1000))) } }
    @Test fun unknownEmotionRejects() { assertThrows(IllegalArgumentException::class.java) { validatePresentation(presentation().copy(expressionPolicy = CharacterExpressionPolicy(listOf("unexpected"), 1000))) } }
    @Test fun traversalIdRejects() { assertThrows(IllegalArgumentException::class.java) { validatePresentation(CharacterPresentation(assets = listOf(asset("../bad")))) } }
    @Test fun duplicatedAssetIdRejects() { assertThrows(IllegalArgumentException::class.java) { validatePresentation(CharacterPresentation(assets = listOf(asset("same"), asset("same")))) } }
    @Test fun unknownSelectedIdRejects() { assertThrows(IllegalArgumentException::class.java) { validatePresentation(presentation().copy(widgetAssetId = "absent")) } }
    @Test fun fractionalDaylightIsContinuous() {
        assertEquals(1f, characterNightFraction(6, 0, RoomMode.AUTO), .0001f)
        assertEquals(.5f, characterNightFraction(7, 0, RoomMode.AUTO), .0001f)
        assertEquals(0f, characterNightFraction(8, 0, RoomMode.AUTO), .0001f)
        assertEquals(.5f, characterNightFraction(18, 0, RoomMode.AUTO), .0001f)
        assertEquals(1f, characterNightFraction(19, 0, RoomMode.AUTO), .0001f)
        assertEquals(0f, characterNightFraction(23, 59, RoomMode.DAY), .0001f)
    }
    @Test fun expandedArchiveRoundTripsAndExcludesPrivateText() {
        val d = draft().copy(presentation = presentation().copy(greeting = "private", expressionPolicy = CharacterExpressionPolicy(listOf("calm"), 1000)))
        val out = ByteArrayOutputStream(); CharacterArchive.write(out, d, false)
        val read = CharacterArchive.read(out.toByteArray().inputStream())
        assertEquals(4, read.presentation!!.assets.size); assertEquals("", read.presentation.greeting); assertNull(read.presentation.expressionPolicy)
        assertArrayEquals(bytes, read.assets[characterSha(bytes)])
    }
    @Test fun missingAssetRejectsBeforeReplacingProfile() {
        val store = CharacterStore(folder.root, owner)
        val before = store.install(draft(), 0)
        val bad = asset("missing").copy(sha256 = "f".repeat(64))
        assertThrows(Exception::class.java) { store.install(draft().copy(presentation = CharacterPresentation(assets = listOf(bad)), assets = emptyMap()), 1) }
        assertEquals(before, store.read())
    }
    @Test fun portraitReplacementRetainsGallery() {
        val store = CharacterStore(folder.root, owner); store.install(draft(), 0)
        val d = draft(); store.install(CharacterDraft(d.pack, d.interactions, d.png), 1)
        assertEquals(4, store.read().presentation.assets.size)
        assertArrayEquals(bytes, store.assetBytes(store.read().presentation.assets.first()))
    }
    @Test fun assetTamperingCannotBeSaved() {
        val store = CharacterStore(folder.root, owner); val p = store.install(draft(), 0)
        java.io.File(folder.root, "orbis-characters/$owner/${characterSha(bytes)}.png").writeText("tampered")
        assertThrows(IllegalArgumentException::class.java) { store.save(p, 1) }
    }
    @Test fun stagePreservesAspectAndMapsCenterToSource() {
        val frame = characterStageFrame(400f, 800f, 1024, 1536)
        assertEquals(1024f / 1536f, frame.width / frame.height, .0001f)
        assertTrue(frame.top >= 0f)
        assertEquals(.5f, frame.point(200f, 400f)!!.x, .0001f)
        assertEquals(.5f, frame.point(200f, 400f)!!.y, .0001f)
        assertEquals(533.3333f, frame.width, .01f)
    }
    @Test fun stageZeroAndLandscapeStayValid() {
        assertNull(characterStageFrame(0f, 0f, 100, 100).point(0f, 0f))
        val frame = characterStageFrame(800f, 400f, 1024, 1536)
        assertEquals(400f, frame.height, .01f)
        assertEquals(0f, frame.top, .01f)
    }
    @Test fun maximumChineseDialogueRoundTripsWithoutUnreadableProfile() {
        val store = CharacterStore(folder.root, owner)
        val regions = (1..12).map { CharacterRegion("part_$it", "部位", .1f, .1f, .1f, .1f) }
        val d = draft().copy(pack = draft().pack.copy(regions = regions),
            interactions = CharacterInteractions(lines = regions.associate { it.id to List(10) { "昕".repeat(240) } }))
        val saved = store.install(d, 0)
        assertEquals(saved, store.read())
        val out = ByteArrayOutputStream(); store.export(out, true)
        assertEquals(d.interactions, CharacterArchive.read(out.toByteArray().inputStream()).interactions)
    }

    @Test fun widgetTransparentCardAlphaTextColorAndArchiveRoundTrip() {
        val styled = presentation().copy(
            card = WIDGET_CARD_FROSTED_DARK,
            widgetCardAlpha = 0.65f,
            widgetTextColor = "#FFFFFF",
        )
        validatePresentation(styled)
        val out = ByteArrayOutputStream()
        CharacterArchive.write(out, draft().copy(presentation = styled), false)
        val read = CharacterArchive.read(out.toByteArray().inputStream()).presentation!!
        assertEquals(WIDGET_CARD_FROSTED_DARK, read.card)
        assertEquals(0.65f, read.widgetCardAlpha, 0.0001f)
        assertEquals("#FFFFFF", read.widgetTextColor)

        assertEquals(0f, resolveEffectiveWidgetCardAlpha(WIDGET_CARD_TRANSPARENT, 0.8f), 0.0001f)
        assertEquals(0.4f, resolveEffectiveWidgetCardAlpha("cloud-blue", 0.4f), 0.0001f)
        assertEquals(0xFF283B40.toInt(), resolveWidgetTextColors(null).primaryArgb)
        assertEquals(0xFFFFFFFF.toInt(), resolveWidgetTextColors("#ffffff").primaryArgb)
        assertEquals(0xCCFFFFFF.toInt(), resolveWidgetTextColors("#ffffff").secondaryArgb)
        assertEquals(0xFF283B40.toInt(), resolveWidgetTextColors("bad-hex").primaryArgb)

        assertThrows(IllegalArgumentException::class.java) { validatePresentation(presentation().copy(widgetCardAlpha = Float.NaN)) }
        assertThrows(IllegalArgumentException::class.java) { validatePresentation(presentation().copy(widgetCardAlpha = 1.2f)) }
        assertThrows(IllegalArgumentException::class.java) { validatePresentation(presentation().copy(widgetTextColor = "not-a-color")) }
    }

    @Test fun widgetGreetingPaginationSplitsLongTextWithoutBreakingEmojiAndCyclesCleanly() {
        val shortPage = paginateWidgetGreeting("今天也要好好吃饭。")
        assertEquals(1, shortPage.pageCount)
        assertEquals(0, shortPage.pageIndex)
        assertEquals("今天也要好好吃饭。", shortPage.text)

        val longGreeting = "下雪啦，出门记得多穿一件外套，手套也要戴好哦❄️外面风很大，等下回家记得泡一杯热乎乎的姜茶暖暖手，我在桌面上一直等你回来！"
        val p0 = paginateWidgetGreeting(longGreeting, requestedPage = 0)
        assertTrue("Long greeting must split into multiple pages", p0.pageCount >= 2)
        assertTrue(p0.text.endsWith("(1/${p0.pageCount})"))
        val p1 = paginateWidgetGreeting(longGreeting, requestedPage = 1)
        assertEquals(1, p1.pageIndex)
        assertTrue(p1.text.endsWith("(2/${p0.pageCount})"))
        val wrapped = paginateWidgetGreeting(longGreeting, requestedPage = p0.pageCount)
        assertEquals(p0.text, wrapped.text)
        // Verify no lone surrogate code units across all pages.
        for (idx in 0 until p0.pageCount) {
            val pageText = paginateWidgetGreeting(longGreeting, idx).text
            var i = 0
            while (i < pageText.length) {
                val c = pageText[i]
                if (Character.isHighSurrogate(c)) {
                    assertTrue(i + 1 < pageText.length && Character.isLowSurrogate(pageText[i + 1]))
                    i += 2
                } else {
                    assertFalse(Character.isLowSurrogate(c))
                    i++
                }
            }
        }
    }

    @Test fun widgetAdaptiveLayoutSupports2x4PreventsLargeFontClippingAndExpandsWidePagination() {
        // 1. Compact 2x4 launcher height (110..135dp) shrinks cleanly instead of clamping at 150dp.
        val (w2x4, h2x4) = resolveWidgetBoundsDp(minWidthDp = 330, maxWidthDp = 360, minHeightDp = 118, maxHeightDp = 140)
        assertEquals(330, w2x4)
        assertEquals(118, h2x4)
        val compact = computeWidgetAdaptiveLayout(w2x4, h2x4, fontScale = 1.0f, canAdjustCardMargins = true)
        assertEquals(118, compact.stageHeightDp)
        assertTrue("Compact 2x4 text height must fit strictly within card inner height", compact.estimatedContentHeightDp <= compact.innerTextHeightDp * 0.92f)

        // 2. ColorOS / OnePlus large system font scale (1.35x) on 145dp / 110dp cards must never overflow vertically.
        for (height in listOf(110, 125, 145, 160, 180)) {
            for (fontScale in listOf(0.85f, 1.0f, 1.25f, 1.5f)) {
                val layout = computeWidgetAdaptiveLayout(340, height, fontScale = fontScale, canAdjustCardMargins = true)
                assertTrue(
                    "Height=$height fontScale=$fontScale overflowed: est=${layout.estimatedContentHeightDp} inner=${layout.innerTextHeightDp}",
                    layout.estimatedContentHeightDp <= layout.innerTextHeightDp * 0.92f,
                )
            }
        }

        // 3. Pre-API-31 selects compact XML margins (<150dp) or standard XML margins (>=150dp) and prevents vertical clipping.
        for (legacyHeight in listOf(110, 145, 150, 180)) {
            val legacyLargeFont = computeWidgetAdaptiveLayout(340, legacyHeight, fontScale = 1.5f, canAdjustCardMargins = false)
            if (legacyHeight < 150) {
                assertEquals(14, legacyLargeFont.cardTopMarginDp)
                assertEquals(8, legacyLargeFont.cardBottomMarginDp)
            } else {
                assertEquals(24, legacyLargeFont.cardTopMarginDp)
                assertEquals(12, legacyLargeFont.cardBottomMarginDp)
            }
            assertTrue(
                "Legacy height=$legacyHeight overflowed: est=${legacyLargeFont.estimatedContentHeightDp} inner=${legacyLargeFont.innerTextHeightDp}",
                legacyLargeFont.estimatedContentHeightDp <= legacyLargeFont.innerTextHeightDp * 0.92f,
            )
        }

        // 3a. OriginOS / iQOO 15 portrait bounds: OPTION_APPWIDGET_SIZES and MIN/MAX fallback never collapse 4-col portrait card.
        val (origW, origH) = resolveWidgetBoundsDpFromOptions(
            sizesDp = listOf(352f to 176f, 440f to 118f),
            minWidthDp = 250,
            maxWidthDp = 352,
            minHeightDp = 112,
            maxHeightDp = 176,
            isLandscape = false,
        )
        assertEquals(352, origW)
        assertEquals(176, origH)
        val (origFallbackW, origFallbackH) = resolveWidgetBoundsDpFromOptions(
            sizesDp = emptyList(),
            minWidthDp = 250,
            maxWidthDp = 352,
            minHeightDp = 112,
            maxHeightDp = 176,
            isLandscape = false,
        )
        assertEquals(352, origFallbackW)
        assertEquals(176, origFallbackH)
        val origLayout = computeWidgetAdaptiveLayout(origFallbackW, origFallbackH, fontScale = 1.0f, canAdjustCardMargins = true)
        assertTrue("4-col portrait card must keep generous top margin (>=22dp)", origLayout.cardTopMarginDp >= 22)
        assertTrue("4-col portrait card must keep balanced bottom margin (>=11dp)", origLayout.cardBottomMarginDp >= 11)
        assertTrue("4-col portrait card must allow full 2-line greeting without splitting at 11 chars", origLayout.multiPageMaxUnits >= 44)
        assertEquals(330, origLayout.cardWidthDp)
        assertEquals(origLayout.stageHeightDp - origLayout.cardTopMarginDp - origLayout.cardBottomMarginDp, origLayout.cardHeightDp)

        // 3b. Narrow 220x110dp widget @ 1.5x font scale must paginate 16 full-width CJK chars (no artificial 84dp/32-unit floor).
        val sixteenCjk = "春夏秋冬".repeat(4)
        for (dynamicMargins in listOf(true, false)) {
            val narrowCompact = computeWidgetAdaptiveLayout(220, 110, fontScale = 1.5f, canAdjustCardMargins = dynamicMargins)
            assertTrue("220dp width must not artificially inflate budget to 32 (got ${narrowCompact.singlePageMaxUnits})", narrowCompact.singlePageMaxUnits < 32)
            val narrowPaged = paginateWidgetGreeting(
                sixteenCjk,
                singlePageMaxUnits = narrowCompact.singlePageMaxUnits,
                multiPageMaxUnits = narrowCompact.multiPageMaxUnits,
            )
            assertTrue("16 CJK chars in 220x110dp (dynamic=$dynamicMargins) must split into >=2 pages", narrowPaged.pageCount >= 2)
        }

        // 4. Wide 4-column phone (e.g. Xiaomi 14 Pro, ~360dp wide) allows 28-char greeting on 1 page without premature (1/2).
        val wide = computeWidgetAdaptiveLayout(360, 150, fontScale = 1.0f, canAdjustCardMargins = true)
        val narrow = computeWidgetAdaptiveLayout(250, 150, fontScale = 1.0f, canAdjustCardMargins = true)
        assertTrue("Wide layout must have larger singlePageMaxUnits than narrow layout", wide.singlePageMaxUnits > narrow.singlePageMaxUnits)
        assertTrue("Wide 4-col should hold >= 56 units on single page", wide.singlePageMaxUnits >= 56)
        val greeting28Chars = "今天降温啦记得多加一件厚外套，出门路上慢点走别着凉了哦。" // 28 CJK chars = 56 units
        val widePage = paginateWidgetGreeting(
            greeting28Chars,
            singlePageMaxUnits = wide.singlePageMaxUnits,
            multiPageMaxUnits = wide.multiPageMaxUnits,
        )
        assertEquals(1, widePage.pageCount)
        assertFalse(widePage.text.contains("(1/"))
        val narrowPage = paginateWidgetGreeting(
            greeting28Chars,
            singlePageMaxUnits = narrow.singlePageMaxUnits,
            multiPageMaxUnits = narrow.multiPageMaxUnits,
        )
        assertTrue("Narrow widget should paginate 28-char greeting safely", narrowPage.pageCount >= 2)
    }

    @Test
    fun wideShortWidgetCardBitmapPreservesExactContainerAspectRatio() {
        val wideShort = computeWidgetAdaptiveLayout(440, 118, fontScale = 1.0f, canAdjustCardMargins = true)
        assertEquals(418, wideShort.cardWidthDp)
        assertEquals(95, wideShort.cardHeightDp)
        val (w, h) = me.rerere.rikkahub.ui.widget.computeWidgetCardBitmapSize(wideShort.cardWidthDp, wideShort.cardHeightDp)
        assertEquals(640, w)
        assertEquals(145, h)
        val targetAspect = wideShort.cardWidthDp.toFloat() / wideShort.cardHeightDp.toFloat()
        val bitmapAspect = w.toFloat() / h.toFloat()
        assertTrue(
            "Bitmap aspect ($bitmapAspect) must closely match wide-short card aspect ($targetAspect)",
            kotlin.math.abs(bitmapAspect - targetAspect) / targetAspect < 0.02f,
        )
    }
}
