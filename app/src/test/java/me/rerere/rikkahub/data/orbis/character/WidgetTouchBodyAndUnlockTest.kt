package me.rerere.rikkahub.data.orbis.character

import me.rerere.rikkahub.data.orbis.activities.ActivityStorage
import me.rerere.rikkahub.data.orbis.body.BodyClock
import me.rerere.rikkahub.data.orbis.body.BodyCooling
import me.rerere.rikkahub.data.orbis.body.BodyDefinition
import me.rerere.rikkahub.data.orbis.body.BodyDimension
import me.rerere.rikkahub.data.orbis.body.BodyRepository
import me.rerere.rikkahub.data.orbis.body.BodyRule
import me.rerere.rikkahub.data.orbis.body.OrbisBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.LocalTime
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class WidgetTouchBodyAndUnlockTest {
    private class MemoryStorage : ActivityStorage {
        private var text: String? = null
        override fun read(): String? = text
        override fun write(value: String) { text = value }
    }

    @Before
    fun setUp() {
        WidgetTouchThrottle.resetForTest()
    }

    @After
    fun tearDown() {
        WidgetTouchThrottle.resetForTest()
    }

    @Test
    fun `touch throttle enforces 30s per-zone cooldown, 3-in-10s poke burst, and reordered timestamp monotonicity`() {
        val owner = "owner-1"
        val t0 = 1_000_000L

        assertEquals(listOf(EVENT_WIDGET_HEAD), WidgetTouchThrottle.recordTap(owner, WidgetTouchZone.HEAD, t0))
        assertEquals(emptyList<String>(), WidgetTouchThrottle.recordTap(owner, WidgetTouchZone.HEAD, t0 + 2_000L))
        assertEquals(
            listOf(EVENT_WIDGET_HAND, EVENT_WIDGET_POKE_BURST),
            WidgetTouchThrottle.recordTap(owner, WidgetTouchZone.HAND, t0 + 4_000L),
        )
        assertEquals(emptyList<String>(), WidgetTouchThrottle.recordTap(owner, WidgetTouchZone.HEAD, t0 + 5_000L))
        assertEquals(emptyList<String>(), WidgetTouchThrottle.recordTap(owner, WidgetTouchZone.HEAD, t0 + 6_000L))
        assertEquals(emptyList<String>(), WidgetTouchThrottle.recordTap(owner, WidgetTouchZone.HEAD, t0 + 7_000L))
        assertEquals(listOf(EVENT_WIDGET_HEAD), WidgetTouchThrottle.recordTap(owner, WidgetTouchZone.HEAD, t0 + 30_000L))

        // Slightly out-of-order concurrent timestamps (1100, 1000, 1200) MUST still emit 1 head + 1 burst (never 2 heads, 0 bursts)
        val owner2 = "owner-reordered"
        val r1 = WidgetTouchThrottle.recordTap(owner2, WidgetTouchZone.HEAD, 1100L)
        val r2 = WidgetTouchThrottle.recordTap(owner2, WidgetTouchZone.HEAD, 1000L)
        val r3 = WidgetTouchThrottle.recordTap(owner2, WidgetTouchZone.HEAD, 1200L)
        val all = r1 + r2 + r3
        assertEquals(1, all.count { it == EVENT_WIDGET_HEAD })
        assertEquals(1, all.count { it == EVENT_WIDGET_POKE_BURST })
    }

    @Test
    fun `body repository enforces running, persistent-only deltas, and cooling blockedEvents`() {
        var wall = 5_000_000L
        val repo = BodyRepository(
            storage = MemoryStorage(),
            now = { BodyClock("test-proc", wall, wall) },
        )
        val def = BodyDefinition(
            triggerMode = "auto",
            dimensions = listOf(
                BodyDimension(
                    id = "warmth",
                    label = "暖意",
                    scope = "persistent",
                    min = 0.0,
                    max = 100.0,
                    baseline = 50.0,
                    halfLifeMinutes = 120.0,
                ),
                BodyDimension(
                    id = "mood_local",
                    label = "本窗心情",
                    scope = "session",
                    min = 0.0,
                    max = 100.0,
                    baseline = 50.0,
                    halfLifeMinutes = 120.0,
                ),
            ),
            rules = listOf(
                BodyRule(event = EVENT_WIDGET_HEAD, deltas = mapOf("warmth" to 6.0)),
                BodyRule(event = EVENT_WIDGET_HAND, deltas = mapOf("warmth" to 3.0)),
                BodyRule(event = EVENT_WIDGET_POKE_BURST, deltas = mapOf("mood_local" to 8.0)),
            ),
            cooling = BodyCooling(
                keywords = listOf("冷静一下"),
                cooldownMinutes = 15,
                pauseAuto = false,
                blockedEvents = listOf(EVENT_WIDGET_HEAD),
            ),
        )
        repo.define(def, expected = 0, key = "define-1")
        repo.activate(expected = repo.snapshot().revision, key = "activate-1")

        // Paused -> clean no-op
        assertFalse(repo.applyExternalTouchEvent(EVENT_WIDGET_HEAD, wall))
        assertEquals(50.0, repo.snapshot().snapshot.persistent["warmth"]!!, 0.01)

        // Running -> session-only rule (widget_poke_burst) must be clean no-op without bumping revision
        repo.setRunning(true)
        val revBeforeSessionOnly = repo.snapshot().revision
        assertFalse(repo.applyExternalTouchEvent(EVENT_WIDGET_POKE_BURST, wall + 500L))
        assertEquals(revBeforeSessionOnly, repo.snapshot().revision)

        // Trigger cooling via humanAuto with pauseAuto=false, blockedEvents=[widget_head]
        wall += 1_000L
        repo.human("conv-1", "msg-cool-1", "冷静一下", keywordsEnabled = true)
        assertTrue(wall < repo.snapshot().auto.cooldownUntil)
        assertTrue(EVENT_WIDGET_HEAD in repo.snapshot().auto.blockedEvents)

        // Blocked event during cooling -> no-op
        assertFalse(repo.applyExternalTouchEvent(EVENT_WIDGET_HEAD, wall + 1_000L))
        assertEquals(50.0, repo.snapshot().snapshot.persistent["warmth"]!!, 0.01)

        // Unblocked event during cooling -> applies cleanly
        assertTrue(repo.applyExternalTouchEvent(EVENT_WIDGET_HAND, wall + 2_000L))
        assertEquals(53.0, repo.snapshot().snapshot.persistent["warmth"]!!, 0.05)
        assertEquals("widget", repo.snapshot().logs.last().conversation)
    }

    @Test
    fun `unlock refresh enforces quiet hours, cross-midnight 15m cooldown, dynamic banner removal, and rollover clear`() {
        assertTrue(isInWidgetQuietHours(LocalTime.of(23, 30), "23:00", "07:00"))
        assertTrue(isInWidgetQuietHours(LocalTime.of(3, 15), "23:00", "07:00"))
        assertFalse(isInWidgetQuietHours(LocalTime.of(7, 0), "23:00", "07:00"))
        assertFalse(isInWidgetQuietHours(LocalTime.of(2, 0), null, null))

        val greetings = listOf("早安", "欢迎回来")
        val t0 = 10_000_000L

        // Unlock at 23:59 with quiet hours disabled
        val d1 = evaluateWidgetUnlockRefresh(
            previous = WidgetUnlockOwnerState(),
            nowMs = t0,
            todayDate = "2026-12-23",
            localTime = LocalTime.of(23, 59),
            greetings = greetings,
            fallbackGreeting = "默认短句",
            quietStart = null,
            quietEnd = null,
        )
        assertTrue(d1.refreshed)
        assertEquals("早安 · 今日第 1 次见面", resolveWidgetUnlockBanner(d1.nextState, "2026-12-23", greetings, "默认短句"))

        // Deleting "早安" immediately reflects dynamically (never replays deleted text!)
        assertEquals("欢迎回来 · 今日第 1 次见面", resolveWidgetUnlockBanner(d1.nextState, "2026-12-23", listOf("欢迎回来"), "默认短句"))

        // 2 minutes later across midnight (00:01): 15-minute cooldown STILL blocks refresh, while displayChanged clears yesterday's count
        val dMidnightCooldown = evaluateWidgetUnlockRefresh(
            previous = d1.nextState,
            nowMs = t0 + 2 * 60_000L,
            todayDate = "2026-12-24",
            localTime = LocalTime.of(0, 1),
            greetings = greetings,
            fallbackGreeting = "默认短句",
            quietStart = null,
            quietEnd = null,
        )
        assertFalse(dMidnightCooldown.refreshed)
        assertEquals("cooldown", dMidnightCooldown.reason)
        assertTrue(dMidnightCooldown.displayChanged)
        assertEquals(0, dMidnightCooldown.nextState.count)

        // Quiet hours after midnight also clears yesterday's count and requests widget redraw
        val dMidnightQuiet = evaluateWidgetUnlockRefresh(
            previous = d1.nextState,
            nowMs = t0 + 20 * 60_000L,
            todayDate = "2026-12-24",
            localTime = LocalTime.of(0, 19),
            greetings = greetings,
            fallbackGreeting = "默认短句",
            quietStart = "23:00",
            quietEnd = "07:00",
        )
        assertFalse(dMidnightQuiet.refreshed)
        assertEquals("quiet_hours", dMidnightQuiet.reason)
        assertTrue(dMidnightQuiet.displayChanged)
        assertEquals(0, dMidnightQuiet.nextState.count)

        // After 15m and outside quiet hours on next day -> refreshes to count 1
        val dNextDay = evaluateWidgetUnlockRefresh(
            previous = dMidnightQuiet.nextState,
            nowMs = t0 + 8 * 60 * 60_000L,
            todayDate = "2026-12-24",
            localTime = LocalTime.of(8, 0),
            greetings = emptyList(),
            fallbackGreeting = "新的一天",
            quietStart = "23:00",
            quietEnd = "07:00",
        )
        assertTrue(dNextDay.refreshed)
        assertEquals(1, dNextDay.nextState.count)
        assertEquals("新的一天 · 今日第 1 次见面", resolveWidgetUnlockBanner(dNextDay.nextState, "2026-12-24", emptyList(), "新的一天"))
    }

    @Test
    fun `export strips local switches, import preserves receiver preferences, and installDefaultIfEmpty keeps todayNote`() {
        val tempDir = Files.createTempDirectory("char-unlock-export").toFile()
        try {
            val senderOwner = "11111111-1111-1111-1111-111111111111"
            val receiverOwner = "22222222-2222-2222-2222-222222222222"
            val freshOwner = "33333333-3333-3333-3333-333333333333"
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x01, 0x02)
            val sha = characterSha(png)
            val pack = CharacterPack(title = "Starter", sha256 = sha, width = 64, height = 64)

            // Sender has all switches ON
            val senderStore = CharacterStore(tempDir, senderOwner)
            senderStore.save(
                CharacterProfile(
                    presentation = CharacterPresentation(
                        greeting = "发送方短句",
                        todayNote = "发送方今日叮嘱",
                        todayNoteDate = "2026-12-23",
                        showTodayNoteOnWidget = true,
                        widgetTouchBodyEnabled = true,
                        widgetUnlockRefreshEnabled = true,
                        widgetUnlockGreetings = listOf("私密早安", "私密晚安"),
                        widgetUnlockQuietStart = "22:00",
                        widgetUnlockQuietEnd = "08:00",
                    )
                ),
                expectedRevision = 0,
            )
            val senderProfile = senderStore.read()
            senderStore.install(CharacterDraft(pack, CharacterInteractions(), png, senderProfile.presentation), expectedRevision = senderProfile.revision)

            // Export assets-only: strips ALL lines AND local switches
            val assetsOnlyOut = ByteArrayOutputStream()
            senderStore.export(assetsOnlyOut, includeLines = false)
            val assetsOnly = CharacterArchive.read(ByteArrayInputStream(assetsOnlyOut.toByteArray()))
            assertEquals("", assetsOnly.presentation?.greeting)
            assertEquals("", assetsOnly.presentation?.todayNote)
            assertEquals(emptyList<String>(), assetsOnly.presentation?.widgetUnlockGreetings)
            assertFalse(assetsOnly.presentation!!.showTodayNoteOnWidget)
            assertFalse(assetsOnly.presentation!!.widgetTouchBodyEnabled)
            assertFalse(assetsOnly.presentation!!.widgetUnlockRefreshEnabled)

            // Export with-lines: keeps shareable lines, STILL strips local switches & todayNote
            val withLinesOut = ByteArrayOutputStream()
            senderStore.export(withLinesOut, includeLines = true)
            val withLines = CharacterArchive.read(ByteArrayInputStream(withLinesOut.toByteArray()))
            assertEquals("发送方短句", withLines.presentation?.greeting)
            assertEquals(listOf("私密早安", "私密晚安"), withLines.presentation?.widgetUnlockGreetings)
            assertEquals("", withLines.presentation?.todayNote)
            assertFalse(withLines.presentation!!.showTodayNoteOnWidget)
            assertFalse(withLines.presentation!!.widgetTouchBodyEnabled)
            assertFalse(withLines.presentation!!.widgetUnlockRefreshEnabled)

            // Receiver with switches ON importing assets-only pack MUST keep receiver's ON switches & quiet hours
            val onReceiverOwner = "44444444-4444-4444-4444-444444444444"
            val onReceiverStore = CharacterStore(tempDir, onReceiverOwner)
            onReceiverStore.save(
                CharacterProfile(
                    presentation = CharacterPresentation(
                        showTodayNoteOnWidget = true,
                        widgetTouchBodyEnabled = true,
                        widgetUnlockRefreshEnabled = true,
                        widgetUnlockQuietStart = "21:30",
                        widgetUnlockQuietEnd = "06:30",
                    )
                ),
                expectedRevision = 0,
            )
            val onAfterAssets = onReceiverStore.install(
                CharacterDraft(pack, CharacterInteractions(), png, assetsOnly.presentation),
                expectedRevision = onReceiverStore.read().revision,
            )
            assertTrue(onAfterAssets.presentation.showTodayNoteOnWidget)
            assertTrue(onAfterAssets.presentation.widgetTouchBodyEnabled)
            assertTrue(onAfterAssets.presentation.widgetUnlockRefreshEnabled)
            assertEquals("21:30", onAfterAssets.presentation.widgetUnlockQuietStart)
            assertEquals("06:30", onAfterAssets.presentation.widgetUnlockQuietEnd)

            // Receiver with switches ON importing with-lines pack MUST also keep receiver's ON switches & quiet hours
            val onAfterWithLines = onReceiverStore.install(
                CharacterDraft(pack, CharacterInteractions(), png, withLines.presentation),
                expectedRevision = onAfterAssets.revision,
            )
            assertTrue(onAfterWithLines.presentation.showTodayNoteOnWidget)
            assertTrue(onAfterWithLines.presentation.widgetTouchBodyEnabled)
            assertTrue(onAfterWithLines.presentation.widgetUnlockRefreshEnabled)
            assertEquals("21:30", onAfterWithLines.presentation.widgetUnlockQuietStart)
            assertEquals(listOf("私密早安", "私密晚安"), onAfterWithLines.presentation.widgetUnlockGreetings)

            // Receiver has all switches OFF + own todayNote; importing a malicious/raw draft with switches ON MUST preserve receiver's OFF switches & todayNote!
            val receiverStore = CharacterStore(tempDir, receiverOwner)
            receiverStore.save(
                CharacterProfile(
                    presentation = CharacterPresentation(
                        todayNote = "接收方自己的今日便签",
                        todayNoteDate = "2026-12-23",
                        showTodayNoteOnWidget = false,
                        widgetTouchBodyEnabled = false,
                        widgetUnlockRefreshEnabled = false,
                        widgetUnlockQuietStart = "23:00",
                        widgetUnlockQuietEnd = "07:00",
                    )
                ),
                expectedRevision = 0,
            )
            val rawIncoming = CharacterDraft(
                pack = pack,
                interactions = CharacterInteractions(),
                png = png,
                presentation = CharacterPresentation(
                    showTodayNoteOnWidget = true,
                    widgetTouchBodyEnabled = true,
                    widgetUnlockRefreshEnabled = true,
                    todayNote = "注入便签",
                    todayNoteDate = "2026-12-23",
                    widgetUnlockQuietStart = "00:00",
                    widgetUnlockQuietEnd = "01:00",
                ),
            )
            val installed = receiverStore.install(rawIncoming, expectedRevision = receiverStore.read().revision)
            assertFalse(installed.presentation.showTodayNoteOnWidget)
            assertFalse(installed.presentation.widgetTouchBodyEnabled)
            assertFalse(installed.presentation.widgetUnlockRefreshEnabled)
            assertEquals("接收方自己的今日便签", installed.presentation.todayNote)
            assertEquals("23:00", installed.presentation.widgetUnlockQuietStart)

            // Fresh unconfigured owner writes todayNote + showTodayNoteOnWidget BEFORE first installDefaultIfEmpty -> MUST keep them!
            val freshStore = CharacterStore(tempDir, freshOwner)
            freshStore.save(
                CharacterProfile(
                    presentation = CharacterPresentation(
                        todayNote = "今天记得带伞",
                        todayNoteDate = "2026-12-23",
                        showTodayNoteOnWidget = true,
                    )
                ),
                expectedRevision = 0,
            )
            val afterDefault = freshStore.installDefaultIfEmpty {
                CharacterDraft(pack, CharacterInteractions(), png, CharacterPresentation())
            }
            assertEquals("今天记得带伞", afterDefault.presentation.todayNote)
            assertEquals("2026-12-23", afterDefault.presentation.todayNoteDate)
            assertTrue(afterDefault.presentation.showTodayNoteOnWidget)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test(timeout = 5_000)
    fun `concurrent OrbisBody touch dispatch, prune, and viewSnapshot do not deadlock across lock boundaries`() {
        val key = "test-lock-order-owner"
        val repo = BodyRepository(
            storage = MemoryStorage(),
            now = { OrbisBody.clock() },
        )
        val def = BodyDefinition(
            dimensions = listOf(
                BodyDimension(
                    id = "warmth",
                    label = "暖意",
                    scope = "persistent",
                    min = 0.0,
                    max = 100.0,
                    baseline = 50.0,
                    halfLifeMinutes = 120.0,
                ),
            ),
            rules = listOf(
                BodyRule(event = EVENT_WIDGET_HEAD, deltas = mapOf("warmth" to 0.25)),
            ),
        )
        repo.define(def, expected = 0, key = "define-lock")
        repo.activate(expected = repo.snapshot().revision, key = "activate-lock")
        repo.setRunning(true)
        OrbisBody.registerRepositoryForTest(key, repo)
        try {
            val barrier = CyclicBarrier(2)
            val err = AtomicReference<Throwable?>()
            val tTouch = thread(name = "orbis-body-touch") {
                try {
                    barrier.await()
                    repeat(200) { i ->
                        OrbisBody.dispatchWidgetTouchByKey(key, EVENT_WIDGET_HEAD, System.currentTimeMillis() + i)
                        if (i % 20 == 0) {
                            OrbisBody.pruneConversationByKey(key, "conv-temp-$i")
                        }
                    }
                } catch (t: Throwable) {
                    err.compareAndSet(null, t)
                }
            }
            val tRead = thread(name = "orbis-body-read") {
                try {
                    barrier.await()
                    repeat(200) {
                        repo.viewSnapshot()
                    }
                } catch (t: Throwable) {
                    err.compareAndSet(null, t)
                }
            }
            tTouch.join(4_000)
            tRead.join(4_000)
            assertFalse("Touch thread deadlocked", tTouch.isAlive)
            assertFalse("Read thread deadlocked", tRead.isAlive)
            err.get()?.let { throw AssertionError("Concurrent body access failed", it) }
            assertTrue(repo.snapshot().snapshot.persistent["warmth"]!! > 50.0)
        } finally {
            OrbisBody.removeRepositoryForTest(key)
        }
    }
}
