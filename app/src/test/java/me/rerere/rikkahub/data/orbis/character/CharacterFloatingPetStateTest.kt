package me.rerere.rikkahub.data.orbis.character

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CharacterFloatingPetStateTest {
    @get:Rule val temp = TemporaryFolder()

    private val ownerA = "11111111-1111-4111-8111-111111111111"
    private val ownerB = "22222222-2222-4222-8222-222222222222"

    @Test fun storeDefaultsInactiveAndPersistsPopOutDockBackAndAppearance() {
        val store = CharacterFloatingPetStore(File(temp.root, "pet/state.json"))
        val initial = store.read()
        assertFalse(initial.active)
        assertNull(initial.owner)

        val popped = store.popOut(ownerA, "伙伴A", nowMs = 1000L)
        assertTrue(popped.active)
        assertEquals(ownerA, popped.owner)
        assertEquals("伙伴A", popped.assistantName)
        assertEquals(popped, store.read())

        val styled = store.updateAppearance(scale = 1.25f, alpha = 0.8f, snapToEdge = false, showGreetingBubbleOnTap = false, nowMs = 2000L)
        assertEquals(1.25f, styled.scale, 0.001f)
        assertEquals(0.8f, styled.alpha, 0.001f)
        assertFalse(styled.snapToEdge)
        assertFalse(styled.showGreetingBubbleOnTap)

        val moved = store.savePosition(0.15f, 0.42f, nowMs = 3000L)
        assertEquals(0.15f, moved.normalizedX, 0.001f)
        assertEquals(0.42f, moved.normalizedY, 0.001f)

        val docked = store.dockBack(nowMs = 4000L)
        assertFalse(docked.active)
        // Retains preferred appearance & last position for next pop-out.
        assertEquals(1.25f, docked.scale, 0.001f)
        assertEquals(0.15f, docked.normalizedX, 0.001f)
    }

    @Test fun sanitizerClampsExtremeValuesRejectsInvalidOwnerAndClearsMissingOwner() {
        val raw = FloatingPetConfig(
            active = true,
            owner = "../evil",
            assistantName = "坏\n名\u0000字",
            normalizedX = Float.NaN,
            normalizedY = 99f,
            scale = 9.0f,
            alpha = -3.0f,
        )
        val safe = FloatingPetPolicy.sanitize(raw)
        assertFalse(safe.active)
        assertNull(safe.owner)
        assertEquals("坏名字", safe.assistantName)
        assertEquals(0.86f, safe.normalizedX, 0.001f)
        assertEquals(FloatingPetPolicy.MAX_NORM_Y, safe.normalizedY, 0.001f)
        assertEquals(FloatingPetPolicy.MAX_SCALE, safe.scale, 0.001f)
        assertEquals(FloatingPetPolicy.MIN_ALPHA, safe.alpha, 0.001f)

        val store = CharacterFloatingPetStore(File(temp.root, "pet2/state.json"))
        store.popOut(ownerA, "浮光")
        val cleared = store.clearIfOwnerMissing(setOf(ownerB))
        assertFalse(cleared.active)
        assertNull(cleared.owner)
    }

    @Test fun geometryClampsAndSnapsToNearestScreenEdge() {
        val sizePx = FloatingPetPolicy.computePixelSize(density = 3.0f, scale = 1.0f)
        assertEquals(312, sizePx)

        val (cx, cy) = FloatingPetPolicy.clampPosition(
            x = -200,
            y = 5000,
            screenWidth = 1080,
            screenHeight = 2400,
            petWidth = 300,
            petHeight = 300,
            topInset = 80,
            bottomInset = 60,
            marginPx = 18,
        )
        assertEquals(18, cx)
        assertEquals(2040, cy)

        // Left half snaps left; right half snaps right.
        assertEquals(18, FloatingPetPolicy.snapX(100, 1080, 300, 18, snapToEdge = true))
        assertEquals(762, FloatingPetPolicy.snapX(600, 1080, 300, 18, snapToEdge = true))
        assertEquals(400, FloatingPetPolicy.snapX(400, 1080, 300, 18, snapToEdge = false))

        val (nx, ny) = FloatingPetPolicy.normalizePosition(762, 1200, 1080, 2400, 300, 300)
        val (rx, ry) = FloatingPetPolicy.denormalizePosition(nx, ny, 1080, 2400, 300, 300, topInset = 80, bottomInset = 60, marginPx = 18)
        assertEquals(762, rx)
        assertEquals(1200, ry)
    }

    @Test fun reconcileWithLiveWindowHealsStaleActiveStateAcrossColdStartMismatchAndRevokedPermission() {
        val persistedActive = FloatingPetConfig(
            active = true,
            owner = ownerA,
            assistantName = "伙伴A",
            normalizedX = 0.22f,
            normalizedY = 0.55f,
            scale = 1.2f,
            alpha = 0.85f,
        )

        // Cold start / service killed (liveAttachedOwner == null) -> heals active=false, keeps preferences.
        val coldStart = FloatingPetPolicy.reconcileWithLiveWindow(
            persisted = persistedActive,
            liveAttachedOwner = null,
            hasOverlayPermission = true,
        )
        assertFalse(coldStart.active)
        assertEquals(ownerA, coldStart.owner)
        assertEquals(1.2f, coldStart.scale, 0.001f)
        assertEquals(0.22f, coldStart.normalizedX, 0.001f)

        // Mismatched live attached owner -> heals active=false.
        val mismatched = FloatingPetPolicy.reconcileWithLiveWindow(
            persisted = persistedActive,
            liveAttachedOwner = ownerB,
            hasOverlayPermission = true,
        )
        assertFalse(mismatched.active)

        // Revoked overlay permission -> heals active=false even if liveAttachedOwner matched.
        val revoked = FloatingPetPolicy.reconcileWithLiveWindow(
            persisted = persistedActive,
            liveAttachedOwner = ownerA,
            hasOverlayPermission = false,
        )
        assertFalse(revoked.active)

        // Live overlay attached for matching owner with permission -> stays active=true.
        val healthy = FloatingPetPolicy.reconcileWithLiveWindow(
            persisted = persistedActive,
            liveAttachedOwner = ownerA,
            hasOverlayPermission = true,
        )
        assertTrue(healthy.active)
    }

    @Test fun shouldApplyAsyncResultRejectsCrossOwnerAndStaleGenerationCallbacks() {
        assertTrue(FloatingPetPolicy.shouldApplyAsyncResult(ownerA, 3L, ownerA, 3L))
        assertFalse(FloatingPetPolicy.shouldApplyAsyncResult(ownerA, 3L, ownerB, 3L))
        assertFalse(FloatingPetPolicy.shouldApplyAsyncResult(ownerA, 2L, ownerA, 3L))
        assertFalse(FloatingPetPolicy.shouldApplyAsyncResult(null, 3L, ownerA, 3L))
        assertFalse(FloatingPetPolicy.shouldApplyAsyncResult(ownerA, 0L, ownerA, 0L))

        // Failed popOut/dockBack service dispatch must NOT clobber persisted active state while an overlay is live!
        assertFalse(FloatingPetPolicy.shouldClearPersistedActiveWhenDispatchFails(ownerA))
        assertTrue(FloatingPetPolicy.shouldClearPersistedActiveWhenDispatchFails(null))
    }
}
