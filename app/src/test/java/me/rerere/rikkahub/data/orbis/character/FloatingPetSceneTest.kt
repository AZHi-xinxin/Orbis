package me.rerere.rikkahub.data.orbis.character

import org.junit.Assert.*
import org.junit.Test

class FloatingPetSceneTest {
    private val bounds = PetBounds(left = 5, top = 50, right = 905, bottom = 1820, side = 165, reach = 32, snap = true)
    private fun pose(tag: String) = CharacterAsset(tag, CharacterAssetKind.POSE, tag, "1".repeat(64), 384, 384)
    private val neutral = pose("pose-neutral")
    private val special = DragPose.entries.map { pose(it.tag) }

    @Test fun exactEdgesCornersAndFreeStanding() {
        assertEquals(PetSpot(5, 500, PetPlace.LEFT), bounds.dock(32, 500))
        assertEquals(PetSpot(905, 500, PetPlace.RIGHT), bounds.dock(899, 500))
        assertEquals(PetSpot(17, 50, PetPlace.TOP), bounds.dock(17, 81))
        assertEquals(PetSpot(902, 1820), bounds.dock(902, 1810))
        assertEquals(PetSpot(620, 1384), bounds.dock(620, 1384))
        assertEquals(PetSpot(5, 500, PetPlace.LEFT), bounds.dock(-10, 500))
    }

    @Test fun manualContactStillWorksWithSnapOffAndNormalizedPositionsRoundTrip() {
        val free = bounds.copy(snap = false)
        assertEquals(PetPlace.STANDING, free.dock(11, 64).place)
        assertEquals(PetPlace.TOP, free.dock(11, 50).place)
        assertEquals(PetPlace.RIGHT, free.dock(905, 600).place)
        for (spot in listOf(free.dock(5, 1760), free.dock(255, 50), free.dock(800, 1820), free.dock(810, 1024))) {
            val (u, v) = free.normalized(spot)
            assertEquals(spot, free.restore(u, v))
        }
    }

    @Test fun keyboardHeightChangesDoNotOverwriteSavedPlace() {
        val session = PetKeyboardSession()
        val home = bounds.dock(580, 1517)
        session.update(1170, false)
        assertEquals(PetSpot(580, 1005, PetPlace.KEYBOARD), session.spot(home, bounds))
        session.update(1190, false)
        assertEquals(1025, session.spot(home, bounds).y)
        session.update(null, false)
        assertEquals(home, session.spot(home, bounds))
        session.update(135, false)
        assertEquals(home, session.spot(home, bounds))
    }

    @Test fun movingAwayDismissesCurrentKeyboardOnlyAndAcceptsAnotherEdge() {
        val session = PetKeyboardSession()
        val lowSide = bounds.dock(5, 1300)
        session.update(1160, false)
        assertEquals(PetPlace.KEYBOARD, session.spot(lowSide, bounds).place)
        session.takeAway()
        val upperSide = bounds.dock(5, 402)
        assertEquals(upperSide, session.spot(upperSide, bounds))
        session.update(999, false)
        assertEquals(upperSide, session.spot(upperSide, bounds))
        session.update(null, false)
        session.update(1160, true)
        assertEquals(upperSide, session.spot(upperSide, bounds))
        session.update(null, false)
        // Upper-screen pet stays put when keyboard opens; lower-screen pet gets lifted onto keyboard.
        session.update(1160, false)
        assertEquals(upperSide, session.spot(upperSide, bounds))
        assertEquals(PetPlace.KEYBOARD, session.spot(lowSide, bounds).place)
        session.update(null, false)
        assertEquals(lowSide, session.spot(lowSide, bounds))
    }

    @Test fun upperScreenPetStaysPutWhenKeyboardOpensAndLowerPetGetsLifted() {
        val session = PetKeyboardSession()
        val ceiling = bounds.dock(420, 50)
        val upperLeft = bounds.dock(5, 400)
        val upperRight = bounds.dock(905, 500)
        val upperMid = bounds.dock(350, 700)
        val lowerStand = bounds.dock(350, 1450)
        val lowerLeft = bounds.dock(5, 1100) // 1100 + 165 = 1265 >= 1160

        session.update(1160, false)
        // Upper-half positions stay untouched.
        assertEquals(ceiling, session.spot(ceiling, bounds))
        assertFalse(session.resting(ceiling, bounds))
        assertEquals(upperLeft, session.spot(upperLeft, bounds))
        assertEquals(upperRight, session.spot(upperRight, bounds))
        assertEquals(upperMid, session.spot(upperMid, bounds))

        // Lower-half positions overlapping the keyboard get pushed up onto the keyboard rim.
        assertEquals(PetSpot(350, 995, PetPlace.KEYBOARD), session.spot(lowerStand, bounds))
        assertTrue(session.resting(lowerStand, bounds))
        assertEquals(PetSpot(5, 995, PetPlace.KEYBOARD), session.spot(lowerLeft, bounds))

        // Even while home is on the ceiling, manually dragging onto the keyboard rim perches there until keyboard closes.
        assertTrue(session.placeAfterDrag(PetSpot(700, 980), bounds))
        assertTrue(session.resting(ceiling, bounds))
        assertEquals(PetSpot(700, 995, PetPlace.KEYBOARD), session.spot(ceiling, bounds))
        session.update(null, false)
        assertEquals(ceiling, session.spot(ceiling, bounds))
    }

    @Test fun draggingAlongKeyboardStaysAboveImeAndReperchesOnOtherSide() {
        val session = PetKeyboardSession()
        val home = bounds.dock(5, 1400)
        session.update(1160, false)
        assertEquals(PetSpot(5, 995, PetPlace.KEYBOARD), session.spot(home, bounds))

        // Dragging downward into the keyboard area is clamped strictly above keyboardTop - side.
        val clamped = bounds.clampForKeyboard(880, 1500, 1160)
        assertEquals(PetSpot(880, 995, PetPlace.STANDING), clamped)

        // Dropping near the right side of the keyboard keeps him resting on the keyboard at the new X (never RIGHT/STANDING).
        val snap = session.snapshot()
        session.takeAway()
        assertTrue(session.placeAfterDrag(PetSpot(905, 950), bounds))
        assertTrue(session.resting(home, bounds))
        assertEquals(PetSpot(905, 995, PetPlace.KEYBOARD), session.spot(home, bounds))

        // Candidate bar shifting keyboard height keeps him at the user's new horizontal perchX.
        session.update(1080, false)
        assertEquals(PetSpot(905, 915, PetPlace.KEYBOARD), session.spot(home, bounds))

        // Dragging high above the keyboard leaves the keyboard perch and allows normal docking.
        assertFalse(session.placeAfterDrag(PetSpot(905, 300), bounds))
        val away = bounds.dock(905, 300)
        assertFalse(session.resting(away, bounds))
        assertEquals(PetPlace.RIGHT, away.place)
        assertEquals(away, session.spot(away, bounds))

        // Dragging back down onto the keyboard rim re-perches cleanly while keyboard is still open.
        assertTrue(session.placeAfterDrag(PetSpot(420, 915), bounds))
        assertEquals(PetSpot(420, 915, PetPlace.KEYBOARD), session.spot(away, bounds))

        // Closing keyboard restores home cleanly and clears temporary perchX.
        session.update(null, false)
        assertEquals(away, session.spot(away, bounds))

        // Snapshot restore preserves resting state on cancelled drag.
        session.update(1160, false)
        session.takeAway()
        session.restore(snap)
        assertTrue(session.resting(home, bounds))
        assertEquals(PetSpot(5, 995, PetPlace.KEYBOARD), session.spot(home, bounds))
    }

    @Test fun manualRestRequiresNoKeyboardAndCanBeDismissed() {
        val session = PetKeyboardSession()
        val home = bounds.dock(270, 1000)
        session.toggleRest(home, bounds)
        assertEquals(home.copy(place = PetPlace.KEYBOARD), session.spot(home, bounds))
        session.toggleRest(home, bounds)
        assertEquals(home, session.spot(home, bounds))
        session.toggleRest(home, bounds)
        session.takeAway()
        assertFalse(session.resting(home, bounds))
        // When keyboard opens covering home (1000 + 165 >= 1100), pet is lifted onto 935; toggling stand keeps him visible above keyboard.
        session.update(1100, false)
        assertEquals(PetSpot(270, 935, PetPlace.KEYBOARD), session.spot(home, bounds))
        session.toggleRest(home, bounds)
        assertEquals(PetSpot(270, 935, PetPlace.STANDING), session.spot(home, bounds))
        session.toggleRest(home, bounds)
        assertEquals(PetSpot(270, 935, PetPlace.KEYBOARD), session.spot(home, bounds))
    }

    @Test fun idleFramesBlinkWaveSleepAndWakeWithoutBusyLoops() {
        for (place in PetPlace.entries) {
            var time = 0L
            val frames = mutableSetOf<DragPose>()
            while (time < 24_000L) {
                val frame = PetIdle.frame(place, time)
                assertTrue(frame.nextInMs > 0)
                frames.add(frame.pose)
                time += frame.nextInMs
            }
            val expected = when (place) {
                PetPlace.STANDING -> setOf(DragPose.STAND, DragPose.STAND_BLINK)
                PetPlace.LEFT, PetPlace.RIGHT -> setOf(DragPose.SIDE, DragPose.SIDE_BLINK)
                PetPlace.TOP -> setOf(DragPose.TOP, DragPose.TOP_WAVE)
                PetPlace.KEYBOARD -> setOf(DragPose.REST, DragPose.REST_BLINK, DragPose.DOZE)
            }
            assertEquals(expected, frames)
        }
        assertEquals(DragPose.REST, PetIdle.frame(PetPlace.KEYBOARD, 23_001).pose)
    }

    @Test fun swingingUsesThreeDrawingsAndLeanTracksMotion() {
        assertEquals(
            listOf(DragPose.LIFT_A, DragPose.LIFT_B, DragPose.LIFT_C, DragPose.LIFT_B, DragPose.LIFT_A),
            (0..4).map { PetIdle.lift(it * 160L).pose },
        )
        val drag = FloatingPetDrag(DragPose.entries.toSet(), 0)
        drag.move(25f, 2f, 15)
        assertTrue(drag.lean(80) > 0f)
        drag.move(10f, 1f, 120)
        assertTrue(drag.lean(125) < 0f)
        assertEquals(0f, drag.lean(450), 0f)
    }

    @Test fun fullDesktopSetNeverReplacesWidgetSelectionOrOverlaysItsOwnFace() {
        val wave = pose("pose-wave")
        val anchor = CharacterFaceAnchor("slot", .25f, .25f, .5f, .4f)
        val face = pose("expression-smile").copy(kind = CharacterAssetKind.EXPRESSION, emotion = "smile", faceAnchor = anchor)
        val still = neutral.copy(faceAnchor = anchor)
        val pack = CharacterPresentation(
            assets = special + listOf(still, wave, face),
            widgetAssetId = still.id,
            widgetExpressionId = face.id,
        )
        validatePresentation(pack)
        assertTrue(pack.hasAmbientArt)
        assertEquals(18, pack.dragAssets(0).size)
        assertEquals(listOf(still, wave, face), pack.selectableSprites())
        assertEquals(CharacterWidgetLayers(still, face), pack.widgetLayers(0))
        assertEquals(wave, pack.cycle(CharacterAssetKind.POSE, 0).widgetAsset(0))
        assertThrows(IllegalArgumentException::class.java) { pack.selectSprite("pose-doze", 0) }
        assertEquals(wave, pack.removingAssets({ it.id == still.id }).widgetAsset(0))
        assertEquals(still, pack.copy(widgetAssetId = "pose-top").widgetAsset(0))
        assertEquals(still.id, pack.widgetAssetId)
        assertEquals(face.id, pack.widgetExpressionId)
    }

    @Test fun unrelatedCustomTagRemainsAnOrdinaryPose() {
        for (single in listOf("pose-stand", "pose-drag-left", "pose-top", "pose-pick")) {
            val custom = pose(single)
            val pack = CharacterPresentation(assets = listOf(neutral, custom), widgetAssetId = neutral.id)
            assertFalse(pack.hasAmbientArt)
            assertEquals(custom, pack.cycle(CharacterAssetKind.POSE, 0).widgetAsset(0))
        }
    }
}
