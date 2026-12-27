package me.rerere.rikkahub.data.orbis.sentinel

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class OrbisSentinelLocationStoreTest {
    private fun event(id: String, type: String, at: Long = 1000, override: Boolean = false) = buildJsonObject {
        put("event_id", id); put("away_session_id", "trip-1"); put("type", type)
        put("zone_label", "合成区域"); put("occurred_at", at); put("reported_override", override)
    }.toString()
    private class Fixture {
        var disk: String? = null
        fun store() = OrbisSentinelLocationStore({ disk }, { disk = it })
    }
    @Test fun departureJobAndDuplicateSurviveRestart() {
        val f = Fixture()
        assertTrue(f.store().accept("rule-1", event("e1", "zone_exit_confirmed"), 2000, true))
        assertFalse(f.store().accept("rule-1", event("e1", "zone_exit_confirmed"), 2001, true))
        assertEquals(1, f.store().due(2001).size)
    }
    @Test fun arrivalCancelsPendingReportAndAddsOnlyArrival() {
        val f = Fixture()
        f.store().accept("rule-1", event("e1", "zone_exit_confirmed"), 2000, true)
        f.store().accept("rule-1", event("e2", "zone_enter_confirmed", 3000), 3000, true)
        assertEquals(listOf("arrival"), f.store().due(9999).map { it.kind })
    }
    @Test fun reportAcknowledgementSuppressesChecksAndOnlyCorrectsAnEarlierNotice() {
        val f = Fixture()
        f.store().accept("rule-1", event("e1", "zone_exit_confirmed"), 2000, true)
        val first = f.store().due(2000).single()
        f.store().mark(first, "accepted", 2000)
        f.store().accept("rule-1", event("e2", "distance_tier_crossed", 3000), 3000, true)
        f.store().accept("rule-1", event("e3", "report_acknowledged", 4000, true), 4000, true)
        assertEquals(listOf("correction"), f.store().due(2_000_000).map { it.kind })
    }
    @Test fun distanceBeforeFirstDeliveryStillSchedulesSecondAfterDelay() {
        val f = Fixture()
        f.store().accept("rule-1", event("e1", "zone_exit_confirmed"), 2000, true)
        f.store().accept("rule-1", event("e2", "distance_tier_crossed", 3000), 3000, true)
        f.store().mark(f.store().due(4000).single(), "accepted", 4000)
        assertTrue(f.store().due(4000 + OrbisSentinelLocationStore.SECOND_DELAY - 1).isEmpty())
        assertEquals("distance", f.store().due(4000 + OrbisSentinelLocationStore.SECOND_DELAY).single().kind)
    }
    @Test fun pausedEventsNeverBecomeNewJobsAfterResume() {
        val f = Fixture()
        f.store().accept("rule-1", event("e1", "zone_exit_confirmed"), 2000, false)
        f.store().accept("rule-1", event("e1", "zone_exit_confirmed"), 3000, true)
        assertTrue(f.store().due(10_000).isEmpty())
    }
    @Test fun inactiveRulesAndResumeCancelOldJobs() {
        val f = Fixture()
        f.store().accept("rule-1", event("e1", "zone_exit_confirmed"), 2000, true)
        f.store().cancelInactive(setOf("rule-1"), 3000)
        assertTrue(f.store().due(10_000).isEmpty())
    }
    @Test fun reportedDepartureAndOfflineReturnAvoidStaleDeparture() {
        val f = Fixture()
        f.store().accept("rule-1", event("e1", "zone_exit_confirmed", override = true), 2000, true)
        assertTrue(f.store().due(2000).isEmpty())
        f.store().accept("rule-1", event("e2", "offline_trip_summary", 3000), 3000, true)
        val job = f.store().due(4000).single()
        assertEquals("offline", job.kind)
        assertTrue(sentinelLocationFacts(job, f.store().trip(job)!!).contains("不补发"))
    }
    @Test fun humanReportNegationQuestionAndHypotheticalDoNotCount() {
        for (text in listOf("我不出门了", "如果我出门你会知道吗", "我出门了吗？", "假如我回家"))
            assertFalse(text, sentinelHumanReported(listOf(text)))
        for (text in listOf("我出门啦", "我现在在外面", "我已经到家了", "我准备去公司"))
            assertTrue(text, sentinelHumanReported(listOf(text)))
    }

    @Test fun lateDepartureCannotReopenAlreadyCompletedTrip() {
        val f = Fixture()
        f.store().accept("rule-1", event("return", "zone_enter_confirmed", 4000), 5000, true)
        f.store().accept("rule-1", event("late-exit", "zone_exit_confirmed", 1000), 6000, true)
        assertEquals(listOf("arrival"), f.store().due(7000).map { it.kind })
        assertFalse(f.store().trip(f.store().due(7000).single())!!.away)
    }

    @Test fun offlineAndOnlineArrivalOnlyNotifyOncePerTrip() {
        val f = Fixture()
        f.store().accept("rule-1", event("offline", "offline_trip_summary", 4000), 5000, true)
        f.store().accept("rule-1", event("online", "zone_enter_confirmed", 4001), 6000, true)
        assertEquals(listOf("offline"), f.store().due(7000).map { it.kind })
    }

    @Test fun reportScanBoundsTotalRecentTextNotEveryMessageIndividually() {
        assertFalse(sentinelHumanReported(listOf("我准备出门", "空".repeat(6000))))
        assertTrue(sentinelHumanReported(listOf("空".repeat(6000), "我准备出门")))
    }
    @Test fun laterCancelledPlanDoesNotSuppressActualDeparture() {
        assertFalse(sentinelHumanReported(listOf("我待会儿出门", "我不出门了")))
        assertTrue(sentinelHumanReported(listOf("我不出门了", "我现在出门了")))
    }

    @Test fun arrivalPhraseNeverSuppressesLaterDepartureAndPreviousTripBoundsWindow() {
        val f = Fixture()
        val store = f.store()
        val tArriveSchool = 8 * 3_600_000L + 35 * 60_000L
        val tDepartSchool = 12 * 3_600_000L + 19 * 60_000L
        store.accept("rule-1", buildJsonObject {
            put("event_id", "e-arr-school"); put("away_session_id", "trip-morning"); put("type", "zone_enter_confirmed")
            put("zone_label", "工作"); put("occurred_at", tArriveSchool); put("reported_override", false)
        }.toString(), tArriveSchool, true)
        store.accept("rule-1", buildJsonObject {
            put("event_id", "e-dep-school"); put("away_session_id", "trip-noon"); put("type", "zone_exit_confirmed")
            put("zone_label", "工作"); put("occurred_at", tDepartSchool); put("reported_override", false)
        }.toString(), tDepartSchool, true)

        val noonJob = store.due(tDepartSchool).first { it.kind == "initial" }
        val prevClosed = store.latestClosedAtBefore("rule-1", tDepartSchool, excludeTripKey = noonJob.tripKey)
        assertEquals(tArriveSchool, prevClosed)
        // Window is tightened to 2h before noon departure (10:19), never reaching back to 08:25 morning departure.
        assertEquals(tDepartSchool - OrbisSentinelLocationStore.PRE_DEPARTURE_REPORT_LOOKBACK_MS,
            sentinelHumanReportWindowStartMs(tDepartSchool, prevClosed))
        // If departure happens only 30 min after arriving, previous arrival bounds the window so earlier trip's departure is excluded.
        val quickDepart = tArriveSchool + 30 * 60_000L
        assertEquals(tArriveSchool, sentinelHumanReportWindowStartMs(quickDepart, prevClosed))

        // Saying "我到学校了" after arriving must NOT suppress leaving school later.
        assertFalse(sentinelHumanReportedForTrip(
            listOf(TimedHumanMessage(tArriveSchool + 60_000L, "我到学校了")),
            departedAtMs = tDepartSchool,
            jobKind = "initial",
        ))
        // Genuine departure report before leaving DOES suppress initial departure notice.
        assertTrue(sentinelHumanReportedForTrip(
            listOf(TimedHumanMessage(tDepartSchool - 5 * 60_000L, "我准备回家了")),
            departedAtMs = tDepartSchool,
            jobKind = "initial",
        ))
        // For distance check, arrival phrase BEFORE departure still does not count, while arrival AFTER departure counts.
        assertFalse(sentinelHumanReportedForTrip(
            listOf(TimedHumanMessage(tDepartSchool - 10 * 60_000L, "我已经到学校了")),
            departedAtMs = tDepartSchool,
            jobKind = "distance",
        ))
        assertTrue(sentinelHumanReportedForTrip(
            listOf(TimedHumanMessage(tDepartSchool + 10 * 60_000L, "我已经到家了")),
            departedAtMs = tDepartSchool,
            jobKind = "distance",
        ))
    }

    @Test fun nonTravelMessagesHypotheticalsAndArrivalQuestionsNeverCountAsReported() {
        val tDepart = 10 * 3_600_000L
        for (nonReport in listOf(
            "我已经告诉你作业写完了",
            "我准备离开这个群了",
            "如果我出发就告诉你",
            "假如我离开学校会说一声",
            "我已经报备过了吗？",
            "我已报备加班申请",
            "我准备出门，算了，不出门了",
            "我准备去公司，临时取消行程了",
            "我准备出门，不打算出门了",
            "我准备去公司，我不打算出门了",
            "我准备去公司，我临时取消行程了",
        )) {
            assertFalse(nonReport, sentinelHumanReported(listOf(nonReport)))
            assertFalse(nonReport, sentinelHumanReportedForTrip(
                listOf(TimedHumanMessage(tDepart - 60_000L, nonReport)),
                departedAtMs = tDepart,
                jobKind = "initial",
            ))
        }
        assertFalse(sentinelHumanReported(listOf("我到家了吗？")))
        assertFalse(sentinelHumanReportedForTrip(
            listOf(TimedHumanMessage(tDepart + 60_000L, "我到家了吗？")),
            departedAtMs = tDepart,
            jobKind = "distance",
        ))
        for (realReport in listOf(
            "我已向你报备了",
            "我已经报备完了",
            "我已向你报备过了",
            "我已经告诉你我要出门了",
            "我准备离开学校了",
            "我出发了，你吃饭了吗？",
            "我不出门了，我现在出发了",
            "我准备去公司，不打算取消行程",
            "我准备去公司，我不打算取消行程",
            "我准备去公司，我不会取消行程",
            "我准备去公司，我没有取消行程",
            "我准备去公司，我不想取消行程",
            "我准备去公司，我不要取消行程",
            "我准备去公司，我没打算取消行程",
            "我出门了，我妈今天不出门",
            "我出门了，咱妈不出门",
        )) {
            assertTrue(realReport, sentinelHumanReportedForTrip(
                listOf(TimedHumanMessage(tDepart - 60_000L, realReport)),
                departedAtMs = tDepart,
                jobKind = "initial",
            ))
        }
    }

    @Test fun interruptedPendingDepartureReconcilesOnArrivalOrReportAndUnblocksNextTrip() {
        var ruleDisk: String? = null
        val ruleStore = OrbisSentinelRuleStore({ ruleDisk }, { ruleDisk = it })
        ruleStore.setHumanEnabled(true, 1_000L)
        val rule = ruleStore.create(
            OrbisSentinelRule(
                id = "geo-rule-1",
                assistantId = "11111111-1111-4111-8111-111111111111",
                conversationId = "22222222-2222-4222-8222-222222222222",
                type = OrbisSentinelType.GEOFENCE,
                prompt = "",
                enabled = true,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
                scheduleSinceMs = 1_000L,
            ),
        )
        val locStore = Fixture().store()

        // 1. Departure A is reserved on the rule, then interrupted before entering inbox.
        locStore.accept(rule.id, event("e-dep-1", "zone_exit_confirmed", at = 2_000L), 2_000L, true)
        val depJob = locStore.due(2_000L).single()
        val resA = ruleStore.evaluateAndReserve(
            rule.id, depJob.eventId, OrbisSentinelObservation(2_000L, eventKey = depJob.eventId, eventObservedAtMs = 2_000L),
        )
        assertNotNull(resA)
        assertEquals(depJob.eventId, ruleStore.get(rule.id)!!.pendingEventId)

        // 2. Arrival B arrives and cancels pending departure A in locations store.
        locStore.accept(rule.id, event("e-arr-1", "zone_enter_confirmed", at = 3_000L), 3_000L, true)
        val arrJob = locStore.due(3_000L).single()
        assertEquals("arrival", arrJob.kind)

        // Without reconciliation, rule.pendingEventId == A would block reserving B.
        reconcileGeofencePendingReservation(
            rule = ruleStore.get(rule.id)!!,
            rules = ruleStore,
            locations = locStore,
            now = 3_000L,
            readReceipt = { null },
            settleFromInbox = { error("must not settle absent receipt") },
        )
        assertNull(ruleStore.get(rule.id)!!.pendingEventId)

        // Arrival B can now be reserved cleanly!
        val resB = ruleStore.evaluateAndReserve(
            rule.id, arrJob.eventId, OrbisSentinelObservation(3_000L, eventKey = arrJob.eventId, eventObservedAtMs = 3_000L),
        )
        assertNotNull(resB)
        assertEquals(arrJob.eventId, resB!!.rule.pendingEventId)
        ruleStore.abandonPending(rule.id, arrJob.eventId, 3_500L, "test_finish_arrival")
        ruleStore.rearm(rule.id, 3_500L)
        locStore.mark(arrJob, "accepted", 3_500L)

        // 3. Next trip departure C is reserved, interrupted before inbox, then human reports -> abandoned & next trip D works!
        locStore.accept(rule.id, buildJsonObject {
            put("event_id", "e-dep-2"); put("away_session_id", "trip-2"); put("type", "zone_exit_confirmed")
            put("zone_label", "合成区域"); put("occurred_at", 5_000L); put("reported_override", false)
        }.toString(), 5_000L, true)
        val depJob2 = locStore.due(5_000L).first { it.kind == "initial" }
        assertNotNull(ruleStore.evaluateAndReserve(
            rule.id, depJob2.eventId, OrbisSentinelObservation(5_000L, eventKey = depJob2.eventId, eventObservedAtMs = 5_000L),
        ))
        locStore.mark(depJob2, "reported", 5_500L)
        reconcileGeofencePendingReservation(
            rule = ruleStore.get(rule.id)!!,
            rules = ruleStore,
            locations = locStore,
            now = 5_500L,
            readReceipt = { null },
            settleFromInbox = { error("must not settle absent receipt") },
        )
        assertNull(ruleStore.get(rule.id)!!.pendingEventId)

        // Next trip arrival D reserves cleanly!
        locStore.accept(rule.id, buildJsonObject {
            put("event_id", "e-arr-2"); put("away_session_id", "trip-2"); put("type", "zone_enter_confirmed")
            put("zone_label", "合成区域"); put("occurred_at", 6_000L); put("reported_override", false)
        }.toString(), 6_000L, true)
        val arrJob2 = locStore.due(6_000L).single()
        val resD = ruleStore.evaluateAndReserve(
            rule.id, arrJob2.eventId, OrbisSentinelObservation(6_000L, eventKey = arrJob2.eventId, eventObservedAtMs = 6_000L),
        )
        assertNotNull(resD)
        assertEquals(arrJob2.eventId, resD!!.rule.pendingEventId)
    }

    @Test fun asyncUnknownOrFailedInitialReceiptClearsFirstSentAndCancelsDistanceWithoutResend() {
        val locStore = Fixture().store()
        assertEquals("unknown", sentinelLocationJobStatusFromReceipt("unknown"))
        assertEquals("unknown", sentinelLocationJobStatusFromReceipt("failed"))
        assertEquals("unknown", sentinelLocationJobStatusFromReceipt("target_invalid"))
        assertEquals("cancelled", sentinelLocationJobStatusFromReceipt("suppressed"))
        assertEquals("cancelled", sentinelLocationJobStatusFromReceipt("skipped"))
        assertEquals("accepted", sentinelLocationJobStatusFromReceipt("accepted"))

        locStore.accept("rule-1", event("e1", "zone_exit_confirmed", at = 2_000L), 2_000L, true)
        val initial = locStore.due(2_000L).single()
        locStore.mark(initial, "accepted", 2_000L)
        locStore.accept("rule-1", event("e2", "distance_tier_crossed", at = 3_000L), 3_000L, true)
        assertEquals(1, locStore.due(2_000L + OrbisSentinelLocationStore.SECOND_DELAY).size)

        // Initial asynchronously transitions to unknown -> clears firstSentAtMs and cancels pending distance without resending initial.
        val distanceJob = locStore.due(2_000L + OrbisSentinelLocationStore.SECOND_DELAY).single()
        assertTrue(isGeofenceLocationJobDeliverable(distanceJob, locStore) { null })
        assertTrue(locStore.reconcileDeliveredReceipt(initial.eventId, "unknown"))
        assertEquals("unknown", locStore.job(initial.eventId)!!.status)
        assertNull(locStore.trip(initial)!!.firstSentAtMs)
        assertTrue(locStore.due(2_000L + OrbisSentinelLocationStore.SECOND_DELAY + 10_000L).isEmpty())
        // Re-check catches mid-suspension cancellation immediately before reserve/deliver.
        assertFalse(isGeofenceLocationJobDeliverable(distanceJob, locStore) { null })
    }

    @Test fun inboxAcceptAtomicallyBlocksCancelledDistanceAndPreservesExistingReceipt() {
        var inboxDisk: String? = null
        val inbox = me.rerere.rikkahub.data.orbis.OrbisEventInbox({ inboxDisk }, { inboxDisk = it })
        val locStore = Fixture().store()
        val ruleId = "rule-1"
        val source = "native_sentinel.$ruleId"
        val binding = me.rerere.rikkahub.data.orbis.OrbisEventBinding(
            assistantId = "11111111-1111-4111-8111-111111111111",
            conversationId = "22222222-2222-4222-8222-222222222222",
        )
        inbox.bind(setOf(source), binding)

        // Initial departure accepted in inbox + marked accepted in location store; distance becomes due.
        locStore.accept(ruleId, event("e1", "zone_exit_confirmed", at = 2_000L), 2_000L, true)
        val initial = locStore.due(2_000L).single()
        val (initEv, _) = inbox.accept(
            me.rerere.rikkahub.data.orbis.OrbisIncomingEvent(
                event_id = initial.eventId, source = source, text = "initial", wake = true, occurred_at = 2_000L,
            ),
            binding,
            now = 2_000L,
            independentDelivery = true,
        )
        locStore.mark(initial, "accepted", 2_000L)
        locStore.accept(ruleId, event("e2", "distance_tier_crossed", at = 3_000L), 3_000L, true)
        val distanceJob = locStore.due(2_000L + OrbisSentinelLocationStore.SECOND_DELAY).single()

        // Just before distance enters inbox, initial transitions to unknown (and listener cancels distance).
        inbox.mark(initEv.id, "unknown", "dispatch_interrupted_no_auto_retry", now = 4_000L)
        locStore.reconcileDeliveredReceipt(initial.eventId, "unknown")

        var cancelled = false
        try {
            inbox.accept(
                me.rerere.rikkahub.data.orbis.OrbisIncomingEvent(
                    event_id = distanceJob.eventId, source = source, text = "distance", wake = true, occurred_at = 3_000L,
                ),
                binding,
                now = 5_000L,
                independentDelivery = true,
                beforeCommitNew = { readReceipt ->
                    isGeofenceLocationJobDeliverable(distanceJob, locStore) { eid -> readReceipt(source, eid) }
                },
            )
        } catch (_: me.rerere.rikkahub.data.orbis.OrbisEventCancelledBeforeAcceptException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertNull(inbox.receipt(source, distanceJob.eventId))

        // Existing receipt on the same event_id still returns idempotently without throwing.
        val (replayEv, dup) = inbox.accept(
            me.rerere.rikkahub.data.orbis.OrbisIncomingEvent(
                event_id = initial.eventId, source = source, text = "initial", wake = true, occurred_at = 2_000L,
            ),
            binding,
            now = 6_000L,
            independentDelivery = true,
            beforeCommitNew = { false },
        )
        assertTrue(dup)
        assertEquals(initEv.id, replayEv.id)
        assertEquals("unknown", replayEv.state)
    }

    @Test fun reportAcknowledgedAfterCrashBeforeLocationMarkStillSchedulesCorrection() {
        var inboxDisk: String? = null
        val inbox = me.rerere.rikkahub.data.orbis.OrbisEventInbox({ inboxDisk }, { inboxDisk = it })
        val f = Fixture()
        val ruleId = "rule-1"
        val source = "native_sentinel.$ruleId"
        val binding = me.rerere.rikkahub.data.orbis.OrbisEventBinding(
            assistantId = "11111111-1111-4111-8111-111111111111",
            conversationId = "22222222-2222-4222-8222-222222222222",
        )
        inbox.bind(setOf(source), binding)

        // Departure enters inbox as accepted, then process restarts BEFORE locations.mark persists.
        f.store().accept(ruleId, event("e1", "zone_exit_confirmed", at = 2_000L), 2_000L, true)
        val initial = f.store().due(2_000L).single()
        inbox.accept(
            me.rerere.rikkahub.data.orbis.OrbisIncomingEvent(
                event_id = initial.eventId, source = source, text = "initial", wake = true, occurred_at = 2_000L,
            ),
            binding,
            now = 2_500L,
            independentDelivery = true,
        )

        // Reopen store after simulated crash: LC sends report_acknowledged BEFORE scheduler tick.
        val reopened = f.store()
        reconcilePendingLocationJobsFromInbox(ruleId, reopened, now = 4_000L) { eid -> inbox.receipt(source, eid) }
        reopened.accept(ruleId, event("e2", "report_acknowledged", at = 4_000L, override = true), 4_000L, true)

        assertEquals("accepted", reopened.job(initial.eventId)!!.status)
        assertEquals(2_500L, reopened.trip(initial)!!.firstSentAtMs)
        assertEquals(listOf("correction"), reopened.due(5_000L).map { it.kind })
    }
}
