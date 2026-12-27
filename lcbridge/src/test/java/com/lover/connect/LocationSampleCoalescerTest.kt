package com.lover.connect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocationSampleCoalescerTest {
    @Test
    fun `coarse network sample arriving 2ms before fine gps loses and 200m fence confirms arrival`() {
        val zone = SafetyZone("school", "学校", 0.0, 0.0, 200)
        // 200m fence -> enterRadius = 150m, exitRadius = 300m
        val machine = GeofenceStateMachine(
            LocationSafetyConfig(
                zones = listOf(zone),
                stableDurationMs = 60_000L,
                minimumSampleSpacingMs = 30_000L,
            )
        )
        val coalescer = LocationSampleCoalescer(windowMs = 1_000L)
        // Start AWAY with an active trip
        var snapshot = GeofenceSnapshot(
            state = GeofenceState.AWAY,
            awaySessionId = "trip-1",
            originZoneId = "home",
            departedAt = 1_000L,
            lastAcceptedSampleAt = 1_000L,
        )
        // ~140m, ~160m, ~70m north of (0.0, 0.0) in latitude degrees (1 deg ~= 111,195 m)
        val lat140 = 140.0 / 111_195.0
        val lat160 = 160.0 / 111_195.0
        val lat70 = 70.0 / 111_195.0

        val arrivals = mutableListOf<LocationSafetyEvent>()
        repeat(5) { idx ->
            val t = 40_000L + idx * 30_500L
            val coarseLat = if (idx % 2 == 0) lat140 else lat160
            // Coarse network (70m accuracy) arrives 2ms BEFORE fine GPS (5m accuracy)
            val d1 = coalescer.submit(LocationSample(coarseLat, 0.0, 70f, t), t)
            assertEquals(LocationSampleCoalescer.Decision.START_WINDOW, d1)
            val d2 = coalescer.submit(LocationSample(lat70, 0.0, 5f, t + 2L), t + 2L)
            assertEquals(LocationSampleCoalescer.Decision.REPLACED_BETTER, d2)
            assertNull(coalescer.flushIfDue(t + 999L))
            val best = checkNotNull(coalescer.flushIfDue(t + 1_000L))
            assertEquals(5f, best.accuracyMeters, 0.001f)
            val tr = machine.process(snapshot, best)
            assertEquals(true, tr.accepted)
            snapshot = tr.snapshot
            arrivals += tr.events
        }

        assertEquals(GeofenceState.INSIDE, snapshot.state)
        assertEquals("school", snapshot.currentZoneId)
        assertEquals(1, arrivals.size)
        assertEquals(LocationSafetyEventType.ARRIVED, arrivals.single().type)
    }

    @Test
    fun `worse later sample does not replace existing finer sample`() {
        val coalescer = LocationSampleCoalescer(windowMs = 1_000L)
        assertEquals(
            LocationSampleCoalescer.Decision.START_WINDOW,
            coalescer.submit(LocationSample(0.0, 0.0, 8f, 10_000L), 10_000L),
        )
        assertEquals(
            LocationSampleCoalescer.Decision.KEPT_EXISTING,
            coalescer.submit(LocationSample(0.0, 0.001, 45f, 10_050L), 10_050L),
        )
        assertEquals(8f, coalescer.flushNow()!!.accuracyMeters, 0.001f)
    }
}
