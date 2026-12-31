package me.rerere.rikkahub.data.orbis.character

import org.junit.Assert.*
import org.junit.Test

class FloatingPetDragTest {
    private val all = DragPose.entries.filterNot { it.isAmbient }.toSet()

    private fun asset(tag: String, emotion: String = "calm") = CharacterAsset(
        tag, CharacterAssetKind.POSE, tag, "c".repeat(64), 512, 512, emotion,
    )

    @Test fun followsTheLatestDirectionIncludingReversalsWithinOneSwipe() {
        val drag = FloatingPetDrag(all, 1000)
        assertTrue(drag.move(24f, 0f, 1000))
        assertEquals(FloatingPetDrag.Frame(DragPose.PICK, 76), drag.frame(1000))
        assertEquals(DragPose.RIGHT, drag.frame(1076).pose)
        assertTrue(drag.move(10f, 0f, 1180))
        assertEquals(DragPose.LEFT, drag.frame(1180).pose)
        assertTrue(drag.move(12f, -18f, 1270))
        assertEquals(DragPose.UP, drag.frame(1270).pose)
        assertTrue(drag.move(12f, -5f, 1360))
        assertEquals(DragPose.DOWN, drag.frame(1360).pose)
        drag.release(1368)
        assertEquals(FloatingPetDrag.Frame(DragPose.LAND, 240), drag.frame(1368))
        assertEquals(FloatingPetDrag.Frame(null), drag.frame(1608))
        assertFalse(drag.move(99f, 12f, 1711))
    }

    @Test fun filtersHandShakeAndKeepsAxisUntilAClearTurn() {
        val drag = FloatingPetDrag(all, 0)
        drag.move(15f, 5f, 0)
        assertEquals(DragPose.RIGHT, drag.frame(80).pose)
        assertFalse(drag.move(17f, 3f, 90))
        assertTrue(drag.move(25f, 17f, 95))
        assertEquals(DragPose.RIGHT, drag.frame(95).pose)
        drag.move(24f, 31f, 120)
        assertEquals(FloatingPetDrag.Frame(DragPose.RIGHT, 32), drag.frame(120))
        assertEquals(DragPose.DOWN, drag.frame(152).pose)
        assertEquals(FloatingPetDrag.Frame(DragPose.PICK), drag.frame(350))
        drag.move(-25f, 31f, 600)
        assertEquals(DragPose.LEFT, drag.frame(600).pose)
    }

    @Test fun quickFlickStillLiftsTravelsAndLandsExactlyOnce() {
        val drag = FloatingPetDrag(all, 10)
        drag.move(-24f, 2f, 10)
        drag.release(16)
        assertEquals(FloatingPetDrag.Frame(DragPose.PICK, 70), drag.frame(16))
        assertEquals(FloatingPetDrag.Frame(DragPose.LEFT, 90), drag.frame(86))
        assertEquals(FloatingPetDrag.Frame(DragPose.LAND, 240), drag.frame(176))
        assertEquals(FloatingPetDrag.Frame(null), drag.frame(416))
        assertEquals(FloatingPetDrag.Frame(null), drag.frame(1000))
    }

    @Test fun partialPacksUseLiftOrBaseWhenDirectionIsMissing() {
        val left = FloatingPetDrag(setOf(DragPose.LEFT), 500)
        left.move(-21f, 0f, 500)
        assertEquals(FloatingPetDrag.Frame(DragPose.LEFT), left.frame(500))
        left.move(-3f, 0f, 650)
        assertEquals(FloatingPetDrag.Frame(null), left.frame(650))
        left.release(660)
        assertEquals(FloatingPetDrag.Frame(null), left.frame(660))
        val lift = FloatingPetDrag(setOf(DragPose.PICK), 0)
        lift.move(0f, 20f, 0)
        assertEquals(DragPose.PICK, lift.frame(90).pose)
        lift.release(90)
        assertEquals(FloatingPetDrag.Frame(null), lift.frame(90))
    }

    @Test fun ordinaryPosesAndBakedFacesRemainIndependentFromDragFrames() {
        val neutral = asset("pose-neutral")
        val wave = asset("pose-wave", "smile")
        val frames = all.map { asset(it.tag) }
        val pack = CharacterPresentation(
            assets = listOf(neutral) + frames + wave,
            widgetAssetId = neutral.id,
        )
        validatePresentation(pack)
        assertEquals(all, pack.dragAssets(0).keys)
        assertEquals(neutral, pack.widgetAsset(0))
        val next = pack.cycle(CharacterAssetKind.POSE, 0)
        assertEquals(wave, next.widgetAsset(0))
        assertEquals(neutral, next.cycle(CharacterAssetKind.POSE, 0).widgetAsset(0))
        assertEquals(neutral, pack.widgetAsset(0))
        val plain = pack.copy(assets = listOf(neutral, wave))
        assertTrue(plain.dragAssets(0).isEmpty())
        assertEquals(wave, plain.cycle(CharacterAssetKind.POSE, 0).widgetAsset(0))
    }

    @Test fun ignoresWrongKindsAmbiguousFramesAndRestrictedEmotions() {
        val pack = CharacterPresentation(
            assets = listOf(
                asset("pose-neutral"),
                asset("pose-pick"),
                asset("pose-drag-left"),
                asset("pose-drag-left").copy(id = "other"),
                asset("pose-drag-up").copy(kind = CharacterAssetKind.EXPRESSION),
                asset("pose-drag-down", "excited"),
            ),
            expressionPolicy = CharacterExpressionPolicy(listOf("calm"), 100),
        )
        validatePresentation(pack)
        assertEquals(setOf(DragPose.PICK), pack.dragAssets(40).keys)
        assertEquals(setOf(DragPose.PICK, DragPose.DOWN), pack.dragAssets(100).keys)
    }
}
