package me.rerere.rikkahub.data.orbis.character

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class CharacterGalleryImportTest {
    @get:Rule val folder = TemporaryFolder()
    private val store by lazy { CharacterStore(folder.root, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa") }
    private val head = "test-portrait-png".toByteArray()
    private val body = "test-pose-png".toByteArray()
    private val face = "test-expression-png".toByteArray()
    private val card = "test-room-png".toByteArray()
    private val pose = CharacterAsset("new-pose", CharacterAssetKind.POSE, "pose-neutral", characterSha(body), 50, 50)
    private val smile = CharacterAsset("smile", CharacterAssetKind.EXPRESSION, "expression-smile", characterSha(face), 50, 50, "smile")
    private val incoming = CharacterDraft(
        CharacterPack(sha256 = characterSha(body), width = 50, height = 50),
        CharacterInteractions(lines = mapOf("head" to listOf("new-line"))), body,
        CharacterPresentation(assets = listOf(pose, smile), widgetAssetId = pose.id, greeting = "new-greeting"),
        mapOf(pose.sha256 to body, smile.sha256 to face),
    )
    private fun oldProfile(cards: Int = 1, conflict: Boolean = false): CharacterProfile {
        val rooms = List(cards) {
            CharacterAsset(if (it == 0 && conflict) pose.id else "room-$it", CharacterAssetKind.CARD,
                "card", characterSha(card), 50, 50)
        }
        val old = CharacterPresentation(
            assets = rooms + pose.copy(id = "old", sha256 = characterSha(head)), widgetAssetId = "old",
            card = rooms.first().id, scene = "study", widgetCardAlpha = .6f,
            widgetTextColor = "#FFCCDD", greeting = "old-greeting",
            expressionPolicy = CharacterExpressionPolicy(listOf("smile"), Long.MAX_VALUE),
        )
        return store.install(CharacterDraft(
            CharacterPack(sha256 = characterSha(head), width = 50, height = 50),
            CharacterInteractions(lines = mapOf("head" to listOf("old-line"))), head, old,
            mapOf(characterSha(head) to head, characterSha(card) to card),
        ), 0)
    }

    @Test fun galleryReplacesOnlyWidgetArtAndSupportsExport() {
        val first = oldProfile()
        val old = store.save(first.copy(presentation = first.presentation.copy(
            todayNote = "local", todayNoteDate = "2026-12-29", widgetTouchBodyEnabled = true,
            widgetUnlockRefreshEnabled = true, widgetUnlockGreetings = listOf("local-greeting"),
        )), first.revision)
        val result = store.installWidgetGallery(incoming, old.revision)
        assertEquals(old.copy(
            revision = old.revision + 1,
            presentation = old.presentation.copy(
                assets = listOf(pose, smile, old.presentation.assets.first()),
                widgetAssetId = pose.id, widgetExpressionId = null,
            ),
        ), result)
        assertArrayEquals(head, store.imageBytes(requireNotNull(result.pack)))
        val exported = ByteArrayOutputStream().also { store.export(it, true) }
        val roundTrip = CharacterArchive.read(exported.toByteArray().inputStream())
        assertEquals(old.interactions, roundTrip.interactions)
        assertEquals(setOf(characterSha(card), pose.sha256, smile.sha256), roundTrip.assets.keys)
        assertArrayEquals(head, roundTrip.png)
    }
    @Test fun existingCardIdsWinAndNewSelectionFollowsRemappedPose() {
        val old = oldProfile(conflict = true)
        val p = store.installWidgetGallery(incoming, old.revision).presentation
        assertEquals(old.presentation.card, p.card)
        assertNotEquals(p.card, p.widgetAssetId)
        assertEquals(pose.sha256, p.assets.single { it.id == p.widgetAssetId }.sha256)
        assertEquals("pose-neutral", p.assets.single { it.id == p.widgetAssetId }.tag)
    }
    @Test fun emptyOwnerGetsPortraitAndFullImportRemainsAvailable() {
        val first = store.installWidgetGallery(incoming, 0)
        assertEquals(incoming.pack, first.pack)
        assertEquals(CharacterInteractions(), first.interactions)
        assertEquals("", first.presentation.greeting)
        val full = store.install(incoming, first.revision)
        assertEquals("new-greeting", full.presentation.greeting)
        assertEquals(incoming.interactions, full.interactions)
    }
    @Test fun staleOrPartialDraftLeavesLastSavedVersionUntouched() {
        val old = oldProfile()
        assertThrows(IllegalArgumentException::class.java) { store.installWidgetGallery(incoming, 0) }
        assertThrows(IllegalArgumentException::class.java) {
            store.installWidgetGallery(incoming.copy(assets = emptyMap()), old.revision)
        }
        assertEquals(old, store.read())
    }
    @Test fun excludesRoomAndPortraitOnlyPacks() {
        assertTrue(incoming.isWidgetGallery())
        assertFalse(incoming.copy(presentation = null).isWidgetGallery())
        assertFalse(incoming.copy(presentation = CharacterPresentation(assets = listOf(smile))).isWidgetGallery())
        assertFalse(incoming.copy(presentation = CharacterPresentation(assets = listOf(
            pose, smile.copy(kind = CharacterAssetKind.ROOM_DAY),
        ))).isWidgetGallery())
    }
    @Test fun combinedCapCheckedBeforeWriting() {
        val old = oldProfile(cards = 63)
        val e = assertThrows(IllegalArgumentException::class.java) { store.installWidgetGallery(incoming, old.revision) }
        assertEquals("character_assets_full", e.message)
        assertEquals(old, store.read())
    }

    private val stand = pose.copy(id = "stand", tag = "pose-stand")
    private val blink = pose.copy(id = "blink", tag = "pose-stand-blink")

    @Test fun automaticOnlyKeepsBaseBitmapOutsideManualSelection() {
        val draft = incoming.copy(
            presentation = CharacterPresentation(assets = listOf(blink, stand)),
            assets = mapOf(stand.sha256 to body),
        )
        val p = store.installWidgetGallery(draft, 0).presentation
        assertEquals(stand.id, p.widgetAssetId)
        assertTrue(p.selectableSprites().isEmpty())
        assertEquals(stand, p.widgetAsset(0))
        assertEquals(stand, p.cycle(CharacterAssetKind.POSE, 0).widgetAsset(0))
        val policy = CharacterExpressionPolicy(listOf("angry"), 50)
        assertNull(p.copy(expressionPolicy = policy).widgetAsset(0))
    }

    @Test fun importPrefersOrdinaryPoseAndRemovingItFallsBackToStand() {
        val art = listOf(blink, stand, pose, smile)
        for (selected in listOf(null, blink.id)) {
            val draft = incoming.copy(presentation = CharacterPresentation(assets = art, widgetAssetId = selected))
            val profile = store.installWidgetGallery(draft, store.read().revision)
            assertEquals(pose.id, profile.presentation.widgetAssetId)
            val remaining = store.removeAsset(pose.id, profile.revision).presentation
            assertEquals(stand.id, remaining.widgetAssetId)
            assertEquals(stand, remaining.widgetAsset(0))
            assertEquals(listOf(smile), remaining.selectableSprites())
        }
    }

    @Test fun concurrentGalleryImportsAcrossOwnerHandlesCommitOnlyOnce() {
        val old = oldProfile()
        val other = CharacterStore(folder.root, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
        val start = java.util.concurrent.CountDownLatch(1)
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val jobs = listOf(store, other).map { handle ->
                workers.submit<String> {
                    start.await()
                    try {
                        handle.installWidgetGallery(incoming, old.revision)
                        "committed"
                    } catch (e: IllegalArgumentException) {
                        e.message.orEmpty()
                    }
                }
            }
            start.countDown()
            assertEquals(setOf("committed", "character_conflict"),
                jobs.map { it.get(10, java.util.concurrent.TimeUnit.SECONDS) }.toSet())
            assertEquals(old.revision + 1L, store.read().revision)
        } finally {
            workers.shutdownNow()
        }
    }
}
