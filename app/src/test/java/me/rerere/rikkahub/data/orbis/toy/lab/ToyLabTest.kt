package me.rerere.rikkahub.data.orbis.toy.lab

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ToyLabTest {
    private val service = "0000ffe0-0000-1000-8000-00805f9b34fb"
    private val characteristic = "0000ffe1-0000-1000-8000-00805f9b34fb"
    private val report = LabDeviceReport("Synthetic",listOf(LabChannel(service,characteristic,28)),"TEST","1")
    private fun profile() = labCandidates(report).single()
    private fun rev() = LabProfileRevision(1,profile(),0,"synthetic")
    private fun reject(block: () -> Unit) { try { block(); fail("must reject") } catch (_: IllegalArgumentException) {} }
    private class Fake(override val report: LabDeviceReport): LabTransport {
        val packets = mutableListOf<String>()
        var closed = false
        var failStop = false
        var blockWrite = false
        var failSecond = false
        override suspend fun subscribe(channel: LabNotify) { check(!closed) }
        override suspend fun write(packet: LabPacket) {
            check(!closed)
            if (blockWrite) awaitCancellation()
            if (failStop && packet.hex == "55 04 00 00 00 00 AA") error("stop_write_failed")
            if (failSecond && packets.isNotEmpty()) error("write_failed")
            packets += packet.hex
        }
        override fun close() { closed = true }
    }
    @Test fun unknownGattNeverGetsGuessedCommand() {
        assertTrue(labCandidates(report.copy(channels = listOf(LabChannel("0000180f-0000-1000-8000-00805f9b34fb",characteristic,8)))).isEmpty())
        assertTrue(labCandidates(report.copy(channels = report.channels + LabChannel(service,"0000ffe2-0000-1000-8000-00805f9b34fb",8))).isEmpty())
        assertTrue(labCandidates(report.copy(channels = listOf(report.channels.single().copy(properties = 2)))).isEmpty())
    }
    @Test fun candidateUsesKnownExplicitDiscreteEncodingAndStop() {
        val p = profile(); p.validate(report)
        assertEquals(listOf(50,100,160,210,255),p.actions.map { it.packet.bytes()[5].toInt() and 255 })
        assertEquals("55 04 00 00 00 00 AA",p.stop!!.hex)
        assertEquals("packet_then_disconnect",p.stopMethod)
    }
    @Test fun packetRejectsExpressionsUnknownChannelAndWrongWriteMode() {
        val packet = profile().actions.first().packet
        listOf("FF;alert(1)","0xFF","{strength}","A","AA".repeat(65)).forEach { hex -> reject { packet.copy(hex = hex).validate(report) } }
        reject { packet.copy(characteristic = "0000ffe2-0000-1000-8000-00805f9b34fb").validate(report) }
        reject { packet.copy(mode = "guess").validate(report) }
        reject { packet.copy(mode = "response").validate(report.copy(channels = listOf(report.channels.single().copy(properties = 4)))) }
    }
    @Test fun stopIsExplicitAndDisconnectDoesNotInventZeroPacket() {
        profile().copy(stop = null,stopMethod = "disconnect").validate(report)
        reject { profile().copy(stop = null).validate(report) }
        reject { profile().copy(stopMethod = "disconnect").validate(report) }
        reject { profile().copy(stopMethod = "send_zero").validate(report) }
    }
    @Test fun boundCountsRatesAndPayloadsRejectMalformedProfiles() {
        reject { profile().copy(repeatMs = 1).validate(report) }
        reject { profile().copy(maxRunSeconds = 301).validate(report) }
        reject { profile().copy(actions = emptyList()).validate(report) }
        reject { profile().copy(actions = listOf(profile().actions.first(),profile().actions.first())).validate(report) }
        reject { profile().copy(source = "").validate(report) }
        reject { profile().copy(handshake = List(9) { profile().actions.first().packet }).validate(report) }
        reject { profile().copy(notifications = listOf(LabNotify(service,"0000ffe3-0000-1000-8000-00805f9b34fb"))).validate(report) }
    }
    @Test fun identityFingerprintIgnoresNameAndTimestampButDetectsFirmwareAndProperties() {
        assertEquals(report.fingerprint(),report.copy(name = "rename",capturedAt = 100).fingerprint())
        assertNotEquals(report.fingerprint(),report.copy(firmware = "2").fingerprint())
        assertNotEquals(report.fingerprint(),report.copy(channels = listOf(report.channels.single().copy(properties = 4))).fingerprint())
    }
    @Test fun archiveRoundTripPreservesProtocolAndObservationsWithoutGrants() {
        val trial = LabTrial("trial",1,"level_1",2,0,true,"sent",true)
        val archive = LabArchive(report = report).addProfile(profile(),"人类",1).copy(observations = listOf(LabObservation(trial,"有反应","轻微","确认已停",2)))
        archive.validate()
        val text = ToyLabJson.encodeToString(archive)
        assertEquals(archive,decodeLabArchive(text))
        assertFalse(text.contains("sharedWith")); assertFalse(text.contains("address"))
        reject { decodeLabArchive(text.dropLast(1) + ",\"sharedWith\":\"all\"}") }
    }
    @Test fun importedObservationsMustReferenceExactActionsAndVersions() {
        val archive = LabArchive(report = report).addProfile(profile(),"test",1)
        val observation = LabObservation(LabTrial("trial",7,"missing",2,0),"有反应","","确认已停",1)
        reject { archive.copy(observations = listOf(observation)).validate() }
    }
    @Test fun editingCreatesVersionAndKeepsPreviousEvidence() {
        val first = LabArchive(report = report).addProfile(profile(),"human",1)
        val second = first.addProfile(profile().copy(name = "modified"),"AI",2)
        assertEquals(2,second.latest()!!.revision)
        assertEquals(first.revisions.single(),second.revisions.first())
    }
    @Test fun deadlineStopsThenDisconnectsAndNeverRepeatsAfterward() = runTest {
        val link = Fake(report); val session = ToyLabSession(this) { testScheduler.currentTime }
        session.start(link,rev(),"level_1",2,{true},{})
        runCurrent(); assertEquals(1,link.packets.size)
        advanceTimeBy(2001); runCurrent()
        assertTrue(link.closed); assertFalse(session.state.value.busy)
        assertEquals(profile().stop!!.hex,link.packets.last())
        assertTrue(session.state.value.trial!!.writeSucceeded)
        val count = link.packets.size; advanceTimeBy(10000); assertEquals(count,link.packets.size)
    }
    @Test fun stopCancelsRepeatImmediatelyAndKeepsFailedStopVisible() = runTest {
        val link = Fake(report).also { it.failStop = true }; val session = ToyLabSession(this)
        session.start(link,rev(),"level_1",10,{true},{})
        runCurrent(); session.stop(); val count = link.packets.size
        advanceTimeBy(10000); runCurrent()
        assertTrue(link.closed); assertEquals(count,link.packets.size)
        assertFalse(session.state.value.trial!!.stopRequestSucceeded)
        assertTrue(session.state.value.message.contains("停止指令未确认"))
    }
    @Test fun revokedLeasePreventsNextWriteAndCloses() = runTest {
        var valid = true; val link = Fake(report); val session = ToyLabSession(this)
        session.start(link,rev(),"level_1",10,{valid},{})
        runCurrent(); valid = false; advanceTimeBy(1500); runCurrent()
        assertTrue(link.closed); assertFalse(session.state.value.busy)
        assertEquals(1,link.packets.count { it == profile().actions.first().packet.hex })
    }
    @Test fun blockedWriteCannotEscapeDeadlineOrBeReportedAsSuccess() = runTest {
        val link = Fake(report).also { it.blockWrite = true }; val session = ToyLabSession(this)
        session.start(link,rev(),"level_1",2,{true},{})
        advanceTimeBy(2001); runCurrent()
        assertTrue(link.closed); assertFalse(session.state.value.trial!!.writeSucceeded)
        assertTrue(session.state.value.message.contains("未确认"))
    }
    @Test fun disconnectStopNeverSendsInventedCommand() = runTest {
        val link = Fake(report); val session = ToyLabSession(this)
        val revision = rev().copy(profile = profile().copy(stop = null,stopMethod = "disconnect",repeatMs = 0))
        session.start(link,revision,"level_1",2,{true},{})
        advanceTimeBy(2001); runCurrent(); assertEquals(1,link.packets.size); assertTrue(link.closed)
    }
    @Test fun invalidScopeAndActionsAreRejectedBeforeAnyWrite() = runTest {
        val link = Fake(report); val session = ToyLabSession(this)
        try { session.start(link,rev(),"level_1",2,{false},{}); fail() } catch (_: IllegalStateException) {}
        try { session.start(link,rev(),"unknown",2,{true},{}); fail() } catch (_: IllegalStateException) {}
        assertTrue(link.packets.isEmpty())
    }
    @Test fun concurrentStartCannotReplaceRunningCommand() = runTest {
        val link = Fake(report); val session = ToyLabSession(this)
        session.start(link,rev(),"level_1",2,{true},{})
        try { session.start(link,rev(),"level_2",2,{true},{}); fail() } catch (_: IllegalStateException) {}
        session.stop()
    }
    @Test fun continuousModeSwitchesActionsAndPausesWithoutDisconnecting() = runTest {
        val link = Fake(report); val session = ToyLabSession(this)
        session.start(link,rev(),"level_1",0,{true},{},continuous = true)
        runCurrent()
        assertFalse(link.closed)
        assertTrue(session.state.value.busy)
        assertEquals(profile().actions[0].packet.hex, link.packets.last())

        // Seamless switch to level_2 without closing BLE link
        session.start(link,rev(),"level_2",0,{true},{},continuous = true)
        runCurrent()
        assertFalse(link.closed)
        assertTrue(session.state.value.busy)
        assertEquals(profile().actions[1].packet.hex, link.packets.last())

        // Pause sends explicit stop packet while keeping BLE link alive
        session.pauseKeepLink(link, profile())
        runCurrent()
        assertFalse(link.closed)
        assertFalse(session.state.value.busy)
        assertEquals(profile().stop!!.hex, link.packets.last())
    }
    @Test fun continuousModeTimedActionSendsStopAndKeepsLinkOpen() = runTest {
        val link = Fake(report); val session = ToyLabSession(this)
        session.start(link,rev(),"level_1",2,{true},{},continuous = true)
        runCurrent()
        advanceTimeBy(2001); runCurrent()
        assertFalse(link.closed)
        assertFalse(session.state.value.busy)
        assertEquals(profile().stop!!.hex, link.packets.last())
    }
    @Test fun continuousModeStillForcesDisconnectOnRevocationOrBlockedWrite() = runTest {
        var valid = true; val link = Fake(report); val session = ToyLabSession(this)
        session.start(link,rev(),"level_1",0,{valid},{},continuous = true)
        runCurrent(); valid = false; advanceTimeBy(1500); runCurrent()
        assertTrue(link.closed); assertFalse(session.state.value.busy)

        val blocked = Fake(report).also { it.blockWrite = true }
        val session2 = ToyLabSession(this)
        session2.start(blocked,rev(),"level_1",2,{true},{},continuous = true)
        advanceTimeBy(2001); runCurrent()
        assertTrue(blocked.closed); assertFalse(session2.state.value.busy)
    }
    @Test fun boundedByteParamsResolveAndRejectOutOfRangeOrUnknown() {
        val baseVibe = LabPacket(service, characteristic, "55 04 00 00 01 32 AA", "no_response")
        val basePattern = LabPacket(service, characteristic, "55 03 00 00 01 01 00", "no_response")
        val vibeAction = LabAction(
            id = "vibrate",
            label = "连续震动",
            packet = baseVibe,
            params = listOf(LabByteParam("intensity", "强度", byteIndex = 5, min = 1, max = 255, defaultValue = 50)),
        )
        val patternAction = LabAction(
            id = "pattern",
            label = "花样",
            packet = basePattern,
            params = listOf(
                LabByteParam("mode", "模式", byteIndex = 4, min = 1, max = 11, defaultValue = 1),
                LabByteParam("level", "档位", byteIndex = 5, min = 1, max = 5, defaultValue = 2),
            ),
        )
        val p = profile().copy(actions = listOf(vibeAction, patternAction))
        p.validate(report)

        assertEquals("55 04 00 00 01 32 AA", vibeAction.resolvePacket().hex)
        assertEquals("55 04 00 00 01 78 AA", vibeAction.resolvePacket(mapOf("intensity" to 120)).hex)
        assertEquals("55 03 00 00 04 03 00", patternAction.resolvePacket(mapOf("mode" to 4, "level" to 3)).hex)

        reject { vibeAction.resolvePacket(mapOf("intensity" to 0)) }
        reject { vibeAction.resolvePacket(mapOf("intensity" to 256)) }
        reject { vibeAction.resolvePacket(mapOf("cmd" to 5)) }
        reject { profile().actions.first().resolvePacket(mapOf("intensity" to 10)) }
        // Duplicate byteIndex or out-of-bounds byteIndex rejected at profile validation
        reject {
            p.copy(actions = listOf(vibeAction.copy(params = listOf(
                LabByteParam("a", "A", byteIndex = 5, min = 1, max = 10),
                LabByteParam("b", "B", byteIndex = 5, min = 1, max = 10),
            )))).validate(report)
        }
        reject {
            p.copy(actions = listOf(vibeAction.copy(params = listOf(
                LabByteParam("a", "A", byteIndex = 9, min = 1, max = 10),
            )))).validate(report)
        }
    }
    @Test fun multiChannelStopPacketsSentOnPauseAndParamSwitchInContinuousMode() = runTest {
        val stopA = LabPacket(service, characteristic, "55 04 00 00 00 00 AA", "no_response")
        val stopB = LabPacket(service, characteristic, "55 09 00 00 00 00 00", "no_response")
        val stopC = LabPacket(service, characteristic, "55 08 00 00 00 00 00", "no_response")
        val vibeAction = LabAction(
            id = "vibe",
            label = "震动",
            packet = LabPacket(service, characteristic, "55 04 00 00 01 32 AA", "no_response"),
            params = listOf(LabByteParam("intensity", "强度", byteIndex = 5, min = 1, max = 255, defaultValue = 50)),
        )
        val multiProfile = profile().copy(
            actions = listOf(vibeAction),
            stop = null,
            stopPackets = listOf(stopA, stopB, stopC),
            stopMethod = "packet_then_disconnect",
        )
        multiProfile.validate(report)
        val rev = LabProfileRevision(1, multiProfile, 0, "synthetic")
        val link = Fake(report)
        val session = ToyLabSession(this)

        session.start(link, rev, "vibe", 0, { true }, {}, continuous = true, params = mapOf("intensity" to 120))
        runCurrent()
        assertEquals("55 04 00 00 01 78 AA", link.packets.last())
        assertEquals(mapOf("intensity" to 120), session.state.value.trial?.params)

        // Seamless intensity update in continuous mode
        session.start(link, rev, "vibe", 0, { true }, {}, continuous = true, params = mapOf("intensity" to 200))
        runCurrent()
        assertFalse(link.closed)
        assertEquals("55 04 00 00 01 C8 AA", link.packets.last())

        // Pause sends all 3 channel stop packets while keeping link open
        session.pauseKeepLink(link, multiProfile)
        advanceTimeBy(200); runCurrent()
        assertFalse(link.closed)
        assertFalse(session.state.value.busy)
        assertEquals(listOf(stopA.hex, stopB.hex, stopC.hex), link.packets.takeLast(3))
    }
    @Test fun standaloneShareableProfileIgnoresProfileSchemaAndRejectsUnknownPrivilegedKeys() {
        val raw = ToyLabJson.encodeToJsonElement(LabProfile.serializer(), profile()).let { it as kotlinx.serialization.json.JsonObject }
        val shareable = kotlinx.serialization.json.JsonObject(raw + mapOf(
            "profileSchema" to kotlinx.serialization.json.JsonPrimitive("orbis-toy-profile/1"),
            "format" to kotlinx.serialization.json.JsonPrimitive("orbis-toy-profile"),
        ))
        assertTrue(isStandaloneLabProfileJson(shareable))
        val decoded = decodeLabProfile(shareable, report)
        assertEquals(profile(), decoded)

        val poisoned = kotlinx.serialization.json.JsonObject(shareable + ("sharedWith" to kotlinx.serialization.json.JsonPrimitive("all")))
        try {
            decodeLabProfile(poisoned, report)
            fail("must reject unknown privileged key")
        } catch (_: Exception) {}
    }

    @Test fun commandSurfaceDigestIgnoresCosmeticMetadataButDetectsAnyHardwareCommandChange() {
        val vibeAction = LabAction(
            id = "vibe",
            label = "震动",
            meaning = "原始说明",
            channel = "vib",
            packet = LabPacket(service, characteristic, "55 04 00 00 01 32 aa", "no_response"),
            stopPackets = listOf(LabPacket(service, characteristic, "55 04 00 00 00 00 aa", "no_response")),
            params = listOf(LabByteParam("intensity", "强度", byteIndex = 5, min = 1, max = 255, defaultValue = 50)),
        )
        val base = profile().copy(actions = listOf(vibeAction))
        base.validate(report)

        val cosmeticOnly = base.copy(
            name = "重命名方案",
            model = "新备注型号",
            firmware = "2.0-note",
            protocol = "proto-doc-v2",
            source = "补充来源说明",
            notes = "纯文字说明更新，不改指令",
            actions = listOf(
                vibeAction.copy(
                    label = "柔和连续震动",
                    meaning = "更新了文字描述",
                    packet = vibeAction.packet.copy(hex = "55 04 00 00 01 32 AA"),
                    params = listOf(vibeAction.params.single().copy(label = "精细强度")),
                )
            ),
        )
        assertNotEquals(base.digest(), cosmeticOnly.digest())
        assertEquals(base.commandSurfaceDigest(), cosmeticOnly.commandSurfaceDigest())

        // Any BLE command, param range, channel, stop packet, repeatMs, or maxRunSeconds change MUST change digest!
        assertNotEquals(
            base.commandSurfaceDigest(),
            base.copy(actions = listOf(vibeAction.copy(packet = vibeAction.packet.copy(hex = "55 04 00 00 01 33 AA")))).commandSurfaceDigest(),
        )
        assertNotEquals(
            base.commandSurfaceDigest(),
            base.copy(actions = listOf(vibeAction.copy(params = listOf(vibeAction.params.single().copy(max = 200))))).commandSurfaceDigest(),
        )
        assertNotEquals(
            base.commandSurfaceDigest(),
            base.copy(actions = listOf(vibeAction.copy(channel = "suction"))).commandSurfaceDigest(),
        )
        assertNotEquals(
            base.commandSurfaceDigest(),
            base.copy(repeatMs = 500).commandSurfaceDigest(),
        )
        assertNotEquals(
            base.commandSurfaceDigest(),
            base.copy(maxRunSeconds = 60).commandSurfaceDigest(),
        )
        assertNotEquals(
            base.commandSurfaceDigest(),
            base.copy(stop = base.stop!!.copy(hex = "55 04 00 00 00 01 AA")).commandSurfaceDigest(),
        )
    }

    @Test fun multiChannelConcurrentRunAndIndependentChannelPauseKeepsOtherChannelRunning() = runTest {
        val stopVib = LabPacket(service, characteristic, "55 04 00 00 00 00 AA", "no_response")
        val stopSuc = LabPacket(service, characteristic, "55 09 00 00 00 00 00", "no_response")
        val vib = LabAction(
            id = "vibe",
            label = "震动",
            channel = "vib",
            packet = LabPacket(service, characteristic, "55 04 00 00 01 32 AA", "no_response"),
            stopPackets = listOf(stopVib),
            repeatMs = 1000,
            params = listOf(LabByteParam("intensity", "强度", byteIndex = 5, min = 1, max = 255, defaultValue = 50)),
        )
        val suc = LabAction(
            id = "suction",
            label = "吮吸",
            channel = "suction",
            packet = LabPacket(service, characteristic, "55 09 00 00 01 32 00", "no_response"),
            stopPackets = listOf(stopSuc),
            repeatMs = 1000,
            params = listOf(LabByteParam("intensity", "吮吸强度", byteIndex = 5, min = 1, max = 255, defaultValue = 50)),
        )
        val dualProfile = profile().copy(
            actions = listOf(vib, suc),
            stop = null,
            stopPackets = listOf(stopVib, stopSuc),
            stopMethod = "packet_then_disconnect",
        )
        dualProfile.validate(report)
        val revision = LabProfileRevision(1, dualProfile, 0, "synthetic")
        val link = Fake(report)
        val session = ToyLabSession(this)

        session.start(link, revision, "vibe", 0, { true }, {}, continuous = true, params = mapOf("intensity" to 100))
        runCurrent()
        session.start(link, revision, "suction", 0, { true }, {}, continuous = true, params = mapOf("intensity" to 80))
        runCurrent()

        assertFalse(link.closed)
        assertEquals(setOf("vib", "suction"), session.state.value.activeChannels.map { it.channel }.toSet())
        assertTrue(link.packets.contains("55 04 00 00 01 64 AA"))
        assertTrue(link.packets.contains("55 09 00 00 01 50 00"))

        // Fine-tune vibration without disturbing suction
        session.start(link, revision, "vibe", 0, { true }, {}, continuous = true, params = mapOf("intensity" to 160))
        runCurrent()
        assertFalse(link.closed)
        assertEquals(setOf("vib", "suction"), session.state.value.activeChannels.map { it.channel }.toSet())
        assertEquals("55 04 00 00 01 A0 AA", link.packets.last())

        // Pause ONLY suction: only stopSuc is sent, vib keeps running and BLE link stays open!
        val beforePauseCount = link.packets.size
        session.pauseKeepLink(link, dualProfile, targetChannel = "suction")
        runCurrent()
        assertFalse(link.closed)
        assertTrue(session.state.value.busy)
        assertEquals(listOf("vib"), session.state.value.activeChannels.map { it.channel })
        assertEquals(listOf(stopSuc.hex), link.packets.drop(beforePauseCount))

        // Advance time: vib continues keepalive, suction does NOT repeat
        val afterSuctionPause = link.packets.size
        advanceTimeBy(1050); runCurrent()
        val subsequent = link.packets.drop(afterSuctionPause)
        assertTrue(subsequent.contains("55 04 00 00 01 A0 AA"))
        assertFalse(subsequent.any { it.startsWith("55 09") })

        // Pause all stops vib and keeps link open
        session.pauseKeepLink(link, dualProfile)
        runCurrent()
        assertFalse(link.closed)
        assertFalse(session.state.value.busy)
        assertTrue(session.state.value.activeChannels.isEmpty())
        assertEquals(stopVib.hex, link.packets.last())
    }

    @Test fun gracefulSwitchWaitsForInFlightBleWriteWithoutFalseWriteUncertainDisconnect() = runTest {
        val slowLink = object : LabTransport {
            override val report: LabDeviceReport = this@ToyLabTest.report
            val packets = mutableListOf<String>()
            var closed = false
            override suspend fun subscribe(channel: LabNotify) = Unit
            override suspend fun write(packet: LabPacket) {
                delay(50) // Realistic 50ms BLE GATT write round-trip
                packets += packet.hex
            }
            override fun close() { closed = true }
        }
        val session = ToyLabSession(this)
        val firstJob = launch {
            session.start(slowLink, rev(), "level_1", 0, { true }, {}, continuous = true)
        }
        advanceTimeBy(20); runCurrent() // Right in the middle of level_1's 50ms BLE write!
        // Switching to level_2 mid-write waits gracefully for the 50ms write instead of cancelling & tearing down GATT!
        val switchJob = launch {
            session.start(slowLink, rev(), "level_2", 0, { true }, {}, continuous = true)
        }
        advanceTimeBy(200); runCurrent()
        firstJob.join(); switchJob.join()

        assertFalse(slowLink.closed)
        assertTrue(session.state.value.busy)
        assertFalse(session.state.value.trial?.writeUncertain == true)
        assertEquals(
            listOf(profile().actions[0].packet.hex, profile().actions[1].packet.hex),
            slowLink.packets.take(2),
        )
        session.pauseKeepLink(slowLink, profile())
        advanceTimeBy(100); runCurrent()
        assertFalse(slowLink.closed)
        assertFalse(session.state.value.busy)
    }

    @Test fun realWriteFailureMarksWriteUncertainAndClosesLinkWithoutAppendingStop() = runTest {
        val link = Fake(report).also { it.blockWrite = true }
        val session = ToyLabSession(this)
        session.start(link, rev(), "level_1", 2, { true }, {})
        advanceTimeBy(2001); runCurrent()
        assertTrue(link.closed)
        assertTrue(session.state.value.trial!!.writeUncertain)
        assertFalse(session.state.value.trial!!.writeSucceeded)
        assertFalse(session.state.value.trial!!.stopRequestSucceeded)
        assertTrue(link.packets.isEmpty())
    }

    @Test fun emergencyStopAndRevocationTearDownAllConcurrentChannels() = runTest {
        val stopVib = LabPacket(service, characteristic, "55 04 00 00 00 00 AA", "no_response")
        val stopSuc = LabPacket(service, characteristic, "55 09 00 00 00 00 00", "no_response")
        val vib = LabAction(
            id = "vibe", label = "震动", channel = "vib",
            packet = LabPacket(service, characteristic, "55 04 00 00 01 32 AA", "no_response"),
            stopPackets = listOf(stopVib), repeatMs = 1000,
        )
        val suc = LabAction(
            id = "suction", label = "吮吸", channel = "suction",
            packet = LabPacket(service, characteristic, "55 09 00 00 01 32 00", "no_response"),
            stopPackets = listOf(stopSuc), repeatMs = 1000,
        )
        val dualProfile = profile().copy(
            actions = listOf(vib, suc), stop = null,
            stopPackets = listOf(stopVib, stopSuc), stopMethod = "packet_then_disconnect",
        )
        val revision = LabProfileRevision(1, dualProfile, 0, "synthetic")

        // 1. Emergency stop closes link and stops both channels
        val link1 = Fake(report)
        val session1 = ToyLabSession(this)
        session1.start(link1, revision, "vibe", 0, { true }, {}, continuous = true)
        runCurrent()
        session1.start(link1, revision, "suction", 0, { true }, {}, continuous = true)
        runCurrent()
        var closedCount = 0
        session1.stop()
        advanceTimeBy(200); runCurrent()
        assertTrue(link1.closed)
        assertFalse(session1.state.value.busy)
        assertTrue(session1.state.value.activeChannels.isEmpty())
        assertTrue(link1.packets.contains(stopVib.hex))
        assertTrue(link1.packets.contains(stopSuc.hex))

        // 2. Revocation on one channel tears down sibling channel and fires onClosed once
        var valid = true
        val link2 = Fake(report)
        val session2 = ToyLabSession(this)
        session2.start(link2, revision, "vibe", 0, { valid }, { closedCount++ }, continuous = true)
        runCurrent()
        session2.start(link2, revision, "suction", 0, { valid }, { closedCount++ }, continuous = true)
        runCurrent()
        valid = false
        advanceTimeBy(1200); runCurrent()
        assertTrue(link2.closed)
        assertFalse(session2.state.value.busy)
        assertTrue(session2.state.value.activeChannels.isEmpty())
        assertEquals(1, closedCount)
        assertTrue(link2.packets.contains(stopVib.hex))
        assertTrue(link2.packets.contains(stopSuc.hex))
    }

    @Test fun targetedPauseRejectsActionWithoutDedicatedStopPacketsWhenAnotherChannelIsRunning() = runTest {
        val stopVib = LabPacket(service, characteristic, "55 04 00 00 00 00 AA", "no_response")
        val stopSuc = LabPacket(service, characteristic, "55 09 00 00 00 00 00", "no_response")
        val vib = LabAction(
            id = "vibe", label = "震动", channel = "vib",
            packet = LabPacket(service, characteristic, "55 04 00 00 01 32 AA", "no_response"),
            stopPackets = listOf(stopVib), repeatMs = 1000,
        )
        val noStopAct = LabAction(
            id = "pulse", label = "无独立停包", channel = "pulse",
            packet = LabPacket(service, characteristic, "55 09 00 00 01 32 00", "no_response"),
            stopPackets = emptyList(), repeatMs = 1000,
        )
        val p = profile().copy(
            actions = listOf(vib, noStopAct), stop = null,
            stopPackets = listOf(stopVib, stopSuc), stopMethod = "packet_then_disconnect",
        )
        val revision = LabProfileRevision(1, p, 0, "synthetic")
        val link = Fake(report)
        val session = ToyLabSession(this)
        session.start(link, revision, "vibe", 0, { true }, {}, continuous = true)
        runCurrent()
        try {
            session.pauseKeepLink(link, p, targetActionId = "pulse")
            fail("must reject solo pause without dedicated stopPackets while another channel runs")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("独立 stopPackets"))
        }
        assertFalse(link.closed)
        assertEquals(listOf("vib"), session.state.value.activeChannels.map { it.channel })
        session.stop()
    }
}
