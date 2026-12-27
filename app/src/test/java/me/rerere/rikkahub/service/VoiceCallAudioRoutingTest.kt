package me.rerere.rikkahub.service

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class VoiceCallAudioRoutingTest {
    private val speaker = VoiceCallAudioDevice(1, VoiceCallAudioDeviceKind.SPEAKER)
    private val earpiece = VoiceCallAudioDevice(2, VoiceCallAudioDeviceKind.OTHER)
    private val wired = VoiceCallAudioDevice(3, VoiceCallAudioDeviceKind.EXTERNAL)
    private val bluetooth = VoiceCallAudioDevice(4, VoiceCallAudioDeviceKind.EXTERNAL)

    private inner class Backend(override val modernRouting: Boolean = true) : VoiceCallAudioBackend {
        var refuseMode = false
        var throwOnModeWrite = false
        var modeWrites = 0
        private var effectiveMode = VoiceCallAudioMode.NORMAL
        override var mode: VoiceCallAudioMode
            get() = effectiveMode
            set(value) {
                modeWrites++
                if (throwOnModeWrite) error("synthetic mode release failure")
                if (!refuseMode) effectiveMode = value
            }
        override var currentDevice: VoiceCallAudioDevice? = earpiece
        override var availableDevices = listOf(earpiece, speaker)
        override var legacyHeadsetConnected = false
        override var legacyUnconfirmedBluetooth = false
        override var speakerphoneOn = false
        var acceptSelection = true
        var completeSelectionImmediately = true
        var throwOnClear = false
        var onClear: () -> Unit = {}
        val selections = mutableListOf<Int>()
        var clears = 0
        override fun selectDevice(id: Int): Boolean {
            selections += id
            if (acceptSelection && completeSelectionImmediately) currentDevice = availableDevices.single { it.id == id }
            return acceptSelection
        }
        override fun clearDevice() {
            clears++
            onClear()
            if (throwOnClear) error("synthetic route release failure")
            currentDevice = earpiece
        }
    }

    @Test fun speakerIsDefaultInsteadOfEarpieceAndCloseReleasesRequestAndMode() {
        val backend = Backend()
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertEquals(VoiceCallAudioMode.COMMUNICATION, backend.mode)
        assertEquals(listOf(speaker.id), backend.selections)
        lease.close()
        lease.close()
        assertEquals(1, backend.clears)
        assertEquals(VoiceCallAudioMode.NORMAL, backend.mode)
    }

    @Test fun idleModeLossRecoversBuiltInSpeakerWithoutRequiringHeadphones() {
        val backend = Backend()
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertTrue(lease.isConfirmed())
        repeat(320) { // Repeated synthetic mode transitions, not an overnight phone test.
            backend.mode = VoiceCallAudioMode.NORMAL
            backend.currentDevice = earpiece
            assertFalse(lease.isPreferredAndConfirmed())
            assertTrue(lease.resume(allowSpeakerFallback = false))
            assertTrue(lease.isPreferredAndConfirmed())
            assertEquals(speaker, backend.currentDevice)
        }
        lease.close()
        assertEquals(VoiceCallAudioMode.NORMAL, backend.mode)
    }

    @Test fun mutedIdleModeReleaseKeepsTheSameConfirmedSpeakerEligibleWithoutChangingUnmutedPolicy() {
        val backend = Backend()
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertFalse(lease.isMutedSpeakerIdleRelease(true)) // Must have confirmed once.
        assertTrue(lease.isConfirmed())
        repeat(50) {
            backend.mode = VoiceCallAudioMode.NORMAL
            backend.currentDevice = earpiece // Android has temporarily released our idle route.
            assertTrue(lease.isMutedSpeakerIdleRelease(true))
            assertFalse(lease.isMutedSpeakerIdleRelease(false))
            assertTrue(lease.resume(allowSpeakerFallback = false))
            assertTrue(lease.isConfirmed())
            assertFalse(lease.isMutedSpeakerIdleRelease(true))
            assertTrue(lease.mayPreserveMutedSpeakerOutput(true))
        }
        lease.close()
        assertFalse(lease.mayPreserveMutedSpeakerOutput(true))
    }

    @Test fun mutedIdleExceptionNeverCoversHeadsetLossOrNewDevicesOrAnotherCall() {
        val backend = Backend()
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start()); assertTrue(lease.isConfirmed())
        backend.mode = VoiceCallAudioMode.NORMAL
        backend.availableDevices = listOf(speaker, wired)
        assertFalse(lease.mayPreserveMutedSpeakerOutput(true))
        assertTrue(lease.resume()); assertTrue(lease.isConfirmed())
        backend.mode = VoiceCallAudioMode.NORMAL
        assertFalse(lease.isMutedSpeakerIdleRelease(true)) // Even a present headset uses original path.
        backend.availableDevices = listOf(speaker, earpiece)
        backend.currentDevice = earpiece
        assertFalse(lease.mayPreserveMutedSpeakerOutput(true))
        assertFalse(lease.resume(allowSpeakerFallback = false))
        assertTrue(lease.resume()); assertTrue(lease.isConfirmed())
        backend.mode = VoiceCallAudioMode.OTHER
        assertFalse(lease.mayPreserveMutedSpeakerOutput(true))
        lease.close()
        assertEquals(VoiceCallAudioMode.OTHER, backend.mode)
    }

    @Test fun mutedIdleRecoveryStillRequiresReadbackAndDoesNotClaimSuccessOnRefusal() {
        val backend = Backend()
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start()); assertTrue(lease.isConfirmed())
        backend.mode = VoiceCallAudioMode.NORMAL
        backend.refuseMode = true
        assertTrue(lease.isMutedSpeakerIdleRelease(true))
        assertFalse(lease.resume(allowSpeakerFallback = false))
        assertFalse(lease.isConfirmed())
        lease.close()
        val legacy = VoiceCallAudioRouting(Backend(modernRouting = false))
        assertTrue(legacy.start()); assertTrue(legacy.isConfirmed())
        assertFalse(legacy.mayPreserveMutedSpeakerOutput(true))
        legacy.close()
    }

    @Test fun idleModeLossRecoversExistingHeadsetButNeverChangesToSpeakerOnItsOwn() {
        val backend = Backend().apply { currentDevice = wired; availableDevices = listOf(speaker, wired) }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertTrue(lease.isConfirmed())
        backend.mode = VoiceCallAudioMode.NORMAL
        assertTrue(lease.resume(allowSpeakerFallback = false))
        assertTrue(lease.isConfirmed())
        backend.mode = VoiceCallAudioMode.NORMAL
        backend.availableDevices = listOf(speaker, earpiece)
        backend.currentDevice = earpiece
        assertFalse(lease.resume(allowSpeakerFallback = false))
        assertTrue(backend.selections.isEmpty())
        assertTrue(lease.resume())
        assertTrue(lease.isConfirmed())
        lease.close()
    }

    @Test fun idleModeRecoveryStillRequiresActualRouteConfirmation() = runTest {
        val backend = Backend()
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertTrue(lease.isConfirmed())
        backend.mode = VoiceCallAudioMode.NORMAL
        backend.currentDevice = earpiece
        backend.completeSelectionImmediately = false
        assertTrue(lease.resume(allowSpeakerFallback = false))
        val signal = VoiceCallRouteConfirmation()
        val waiting = async { signal.awaitReady(lease::isConfirmed) }
        runCurrent()
        assertFalse(waiting.isCompleted)
        backend.currentDevice = speaker
        signal.changed()
        assertTrue(waiting.await())
        lease.close()
    }

    @Test fun rejectedIdleModeRecoveryNeverReportsSuccess() {
        val backend = Backend()
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        backend.mode = VoiceCallAudioMode.NORMAL
        backend.refuseMode = true
        assertFalse(lease.resume(allowSpeakerFallback = false))
        assertFalse(lease.isConfirmed())
        lease.close()
    }

    @Test fun currentExternalRouteWinsEvenWhenAnotherHeadsetIsListedFirst() {
        val backend = Backend().apply {
            availableDevices = listOf(speaker, wired, bluetooth)
            currentDevice = bluetooth
        }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertTrue(backend.selections.isEmpty())
        lease.close()
        assertEquals(0, backend.clears)
        assertEquals(bluetooth, backend.currentDevice)
    }

    @Test fun connectedHeadsetIsPreferredOverSpeaker() {
        for (headset in listOf(wired, bluetooth)) {
            val backend = Backend().apply { availableDevices = listOf(speaker, headset) }
            val lease = VoiceCallAudioRouting(backend)
            assertTrue(lease.start())
            assertEquals(listOf(headset.id), backend.selections)
            lease.close()
        }
    }

    @Test fun plugAndUnplugReevaluateTheActualAvailableDevices() {
        val backend = Backend()
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        backend.availableDevices = listOf(speaker, wired)
        assertTrue(lease.refresh())
        assertEquals(wired, backend.currentDevice)
        backend.availableDevices = listOf(earpiece, speaker)
        backend.currentDevice = earpiece
        assertTrue(lease.refresh())
        assertEquals(listOf(speaker.id, wired.id, speaker.id), backend.selections)
        lease.close()
    }

    @Test fun rejectedModeAssignmentDoesNotPretendToRouteAudio() {
        val backend = Backend().apply { refuseMode = true }
        val lease = VoiceCallAudioRouting(backend)
        assertFalse(lease.start())
        assertTrue(backend.selections.isEmpty())
        lease.close()
        assertEquals(VoiceCallAudioMode.NORMAL, backend.mode)
    }

    @Test fun rejectedRouteIsNotReportedAsReadyAndUnwindsOwnedMode() {
        val backend = Backend().apply { acceptSelection = false }
        val lease = VoiceCallAudioRouting(backend)
        assertFalse(lease.start())
        lease.close()
        assertEquals(0, backend.clears)
        assertEquals(VoiceCallAudioMode.NORMAL, backend.mode)
    }

    @Test fun acceptedAsynchronousBluetoothRequestIsReleasedEvenBeforeItBecomesCurrent() {
        val backend = Backend().apply {
            availableDevices = listOf(speaker, bluetooth)
            completeSelectionImmediately = false
        }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertEquals(earpiece, backend.currentDevice)
        assertFalse("Request acceptance is not proof of actual routing", lease.isConfirmed())
        lease.close()
        assertEquals(1, backend.clears)
    }

    @Test fun noCommunicationOutputFailsInsteadOfSilentlyKeepingEarpiece() {
        val backend = Backend().apply { availableDevices = listOf(earpiece) }
        val lease = VoiceCallAudioRouting(backend)
        assertFalse(lease.start())
        lease.close()
    }

    @Test fun otherCallAtEntryIsUntouched() {
        val backend = Backend().apply { mode = VoiceCallAudioMode.OTHER }
        val writesBefore = backend.modeWrites
        val lease = VoiceCallAudioRouting(backend)
        assertFalse(lease.start())
        lease.close()
        assertEquals(writesBefore, backend.modeWrites)
        assertTrue(backend.selections.isEmpty())
    }

    @Test fun focusLossReleasesOurRouteAndGainCanAcquireItAgain() {
        val backend = Backend()
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        lease.suspendRouting()
        assertEquals(1, backend.clears)
        assertTrue(lease.resume())
        assertEquals(listOf(speaker.id, speaker.id), backend.selections)
        lease.close()
        assertEquals(2, backend.clears)
    }

    @Test fun realPhoneCallDuringSuspensionCannotBeOverwrittenByRefreshResumeOrClose() {
        val backend = Backend()
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        lease.suspendRouting()
        backend.mode = VoiceCallAudioMode.OTHER
        val writesBefore = backend.modeWrites
        assertFalse(lease.refresh())
        assertFalse(lease.resume())
        lease.close()
        assertEquals(writesBefore, backend.modeWrites)
        assertEquals(VoiceCallAudioMode.OTHER, backend.mode)
    }

    @Test fun lateDeviceCallbackCannotRestoreAnEndedCall() {
        val backend = Backend()
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        lease.close()
        val writesBefore = backend.modeWrites
        assertFalse(lease.refresh())
        assertFalse(lease.resume())
        assertFalse(lease.start())
        assertEquals(writesBefore, backend.modeWrites)
        assertEquals(1, backend.selections.size)
    }

    @Test fun legacyDefaultSpeakerIsRestoredWithoutChangingVolume() {
        val backend = Backend(modernRouting = false)
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertTrue(backend.speakerphoneOn)
        lease.close()
        assertFalse(backend.speakerphoneOn)
        assertEquals(VoiceCallAudioMode.NORMAL, backend.mode)
        assertTrue(backend.selections.isEmpty())
    }

    @Test fun legacyHeadsetIsNeverOverriddenBySpeakerAndItsPreviousFlagIsRestored() {
        val backend = Backend(modernRouting = false).apply {
            legacyHeadsetConnected = true
            speakerphoneOn = true
        }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertFalse(backend.speakerphoneOn)
        lease.close()
        assertTrue(backend.speakerphoneOn)
    }

    @Test fun legacyExternalSpeakerChangeIsNotUndoneOnExit() {
        val backend = Backend(modernRouting = false).apply { speakerphoneOn = true; legacyHeadsetConnected = true }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        backend.speakerphoneOn = true // Changed by another owner, no longer our last value.
        lease.close()
        assertTrue(backend.speakerphoneOn)
    }

    @Test fun legacyHangupDoesNotChangeTheRoutingOfARealPhoneCall() {
        val backend = Backend(modernRouting = false)
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        backend.mode = VoiceCallAudioMode.OTHER
        lease.close()
        assertTrue(backend.speakerphoneOn)
        assertEquals(VoiceCallAudioMode.OTHER, backend.mode)
    }

    @Test fun releaseFailureDoesNotSkipModeCleanup() {
        val backend = Backend().apply { throwOnClear = true }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertEquals(listOf("AUDIO_DEVICE_RELEASE"), lease.close())
        assertEquals(VoiceCallAudioMode.NORMAL, backend.mode)
    }

    @Test fun failedReleaseIsObservableBoundedAndCannotRetryOverTheNextCall() {
        val backend = Backend()
        val old = VoiceCallAudioRouting(backend)
        assertTrue(old.start())
        backend.throwOnClear = true
        backend.throwOnModeWrite = true
        val failures = old.close()
        assertEquals(listOf("AUDIO_DEVICE_RELEASE", "AUDIO_MODE_RELEASE"), failures)
        val attempts = backend.modeWrites
        assertEquals(failures, old.close())
        assertFalse(old.resume())
        assertFalse(old.refresh())
        assertEquals(attempts, backend.modeWrites)
        assertEquals(1, backend.clears)

        backend.throwOnClear = false
        backend.throwOnModeWrite = false
        backend.mode = VoiceCallAudioMode.NORMAL
        backend.currentDevice = earpiece
        val replacement = VoiceCallAudioRouting(backend)
        assertTrue(replacement.start())
        val replacementWrites = backend.modeWrites
        val replacementSelections = backend.selections.size
        old.close() // A delayed old callback must not release the replacement's route.
        assertFalse(old.resume())
        assertEquals(replacementWrites, backend.modeWrites)
        assertEquals(replacementSelections, backend.selections.size)
        assertEquals(VoiceCallAudioMode.COMMUNICATION, backend.mode)
        assertTrue(replacement.close().isEmpty())
    }

    @Test fun silentModeReleaseRefusalIsReportedWithoutRepeatedGlobalReset() {
        val backend = Backend()
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        backend.refuseMode = true
        assertEquals(listOf("AUDIO_MODE_RELEASE_UNCONFIRMED"), lease.close())
        assertEquals(VoiceCallAudioMode.COMMUNICATION, backend.mode)
        assertEquals(1, backend.clears)
        val attempts = backend.modeWrites
        repeat(5) { lease.close(); assertFalse(lease.resume()) }
        assertEquals(attempts, backend.modeWrites)
        assertEquals(1, backend.clears)
    }

    @Test fun synchronousDeviceReleaseCallbackCannotReacquireTheClosingLease() {
        val backend = Backend()
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        backend.onClear = {
            assertFalse(lease.resume())
            assertFalse(lease.refresh())
            assertFalse(lease.isConfirmed())
        }
        assertTrue(lease.close().isEmpty())
        assertEquals(listOf(speaker.id), backend.selections)
        assertEquals(VoiceCallAudioMode.NORMAL, backend.mode)
    }

    @Test fun callVolumeKeysNeverInvokeTheChatScrollerWhileInactiveKeysStillDo() {
        val observed = mutableListOf<Boolean>()
        val scroll: (Boolean) -> Boolean = { observed += it; true }
        for (down in listOf(true, false)) for (up in listOf(true, false)) {
            assertFalse(dispatchChatVolumeKey(callActive = true, down = down, volumeUp = up, chatHandler = scroll))
        }
        assertTrue(observed.isEmpty())
        assertTrue(dispatchChatVolumeKey(false, true, true, scroll))
        assertTrue(dispatchChatVolumeKey(false, true, false, scroll))
        assertFalse(dispatchChatVolumeKey(false, false, true, scroll))
        assertFalse(dispatchChatVolumeKey(false, true, null, scroll))
        assertEquals(listOf(true, false), observed)
    }

    @Test fun legacyA2dpOnlyFailsWithoutForcingSpeakerOrPretendingScoExists() {
        val backend = Backend(modernRouting = false).apply { legacyUnconfirmedBluetooth = true }
        val lease = VoiceCallAudioRouting(backend)
        assertFalse(lease.start())
        assertFalse(lease.isConfirmed())
        assertFalse(backend.speakerphoneOn)
        lease.close()
        assertEquals(VoiceCallAudioMode.NORMAL, backend.mode)
    }

    @Test fun legacyConfirmedWiredOrScoCanBeUsedEvenIfAnA2dpDeviceIsAlsoPresent() {
        val backend = Backend(modernRouting = false).apply {
            legacyUnconfirmedBluetooth = true
            legacyHeadsetConnected = true
        }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertTrue(lease.isConfirmed())
        assertFalse(backend.speakerphoneOn)
        lease.close()
    }

    @Test fun losingAModernHeadsetRequiresHumanResumeBeforeSpeakerFallback() {
        val backend = Backend().apply { currentDevice = wired; availableDevices = listOf(speaker, wired) }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertTrue(lease.isConfirmed())
        backend.availableDevices = listOf(speaker, earpiece)
        backend.currentDevice = earpiece
        assertFalse(lease.refresh(allowSpeakerFallback = false))
        assertTrue(backend.selections.isEmpty())
        assertFalse(lease.isConfirmed())
        assertTrue(lease.resume()) // Explicit human action authorizes choosing available speaker.
        assertTrue(lease.isConfirmed())
        assertEquals(listOf(speaker.id), backend.selections)
        lease.close()
    }

    @Test fun losingALegacyHeadsetDoesNotAutomaticallyTurnOnSpeaker() {
        val backend = Backend(modernRouting = false).apply { legacyHeadsetConnected = true }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertTrue(lease.isConfirmed())
        backend.legacyHeadsetConnected = false
        assertFalse(lease.isConfirmed())
        assertFalse(lease.refresh(allowSpeakerFallback = false))
        assertFalse(backend.speakerphoneOn)
        assertTrue(lease.resume())
        assertTrue(lease.isConfirmed())
        assertTrue(backend.speakerphoneOn)
        lease.close()
    }

    @Test fun actualCommunicationCallbackConfirmsWithoutAnyDeviceListChange() = runTest {
        val backend = Backend().apply { completeSelectionImmediately = false }
        val lease = VoiceCallAudioRouting(backend)
        val signal = VoiceCallRouteConfirmation()
        assertTrue(lease.start())
        val waiting = async { signal.awaitReady(lease::isConfirmed) }
        runCurrent()
        assertFalse(waiting.isCompleted)
        backend.currentDevice = speaker // Actual OnCommunicationDeviceChanged, not added/removed.
        signal.changed()
        assertTrue(waiting.await())
        assertEquals(listOf(earpiece, speaker), backend.availableDevices)
        lease.close()
    }

    @Test fun acceptedButNeverAppliedRouteTimesOutInsteadOfPlayingThroughOldOutput() = runTest {
        val backend = Backend().apply { completeSelectionImmediately = false }
        val lease = VoiceCallAudioRouting(backend)
        val signal = VoiceCallRouteConfirmation()
        assertTrue(lease.start())
        val waiting = async { signal.awaitReady(lease::isConfirmed) }
        runCurrent()
        signal.changed() // Unrelated callback must not be treated as confirmation.
        advanceTimeBy(2_999)
        runCurrent()
        assertFalse(waiting.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertFalse(waiting.await())
        lease.suspendRouting()
        assertEquals(1, backend.clears)
        lease.close()
    }

    @Test fun canceledRouteWaitCannotResumeOnALateCallbackAndLeavesNoTimerWork() = runTest {
        val backend = Backend().apply { completeSelectionImmediately = false }
        val lease = VoiceCallAudioRouting(backend)
        val signal = VoiceCallRouteConfirmation()
        assertTrue(lease.start())
        var continuedPlayback = false
        val waiting = async {
            if (signal.awaitReady(lease::isConfirmed)) continuedPlayback = true
        }
        runCurrent()
        waiting.cancelAndJoin()
        lease.close()
        backend.currentDevice = speaker
        signal.changed()
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(waiting.isCancelled)
        assertFalse(continuedPlayback)
        assertFalse(lease.isConfirmed())
        assertEquals(1, backend.clears)
    }

    @Test fun headsetDisappearingDuringAcceptedPendingRequestCannotAutoFallback() {
        val backend = Backend().apply {
            availableDevices = listOf(speaker, bluetooth)
            completeSelectionImmediately = false
        }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertFalse(lease.isConfirmed())
        backend.availableDevices = listOf(speaker, earpiece)
        assertFalse(lease.refresh(allowSpeakerFallback = false))
        assertEquals(listOf(bluetooth.id), backend.selections)
        lease.close()
    }

    @Test fun focusLossInvalidatesPendingStartupEvenIfRouteConfirmationArrivesTogether() = runTest {
        val signal = VoiceCallRouteConfirmation()
        var epoch = 1L
        val startupEpoch = epoch
        var actualReady = false
        var startedCapture = false
        val waiting = async {
            if (signal.awaitReady(isConfirmed = { actualReady }, mayContinue = { epoch == startupEpoch })) {
                startedCapture = true
            }
        }
        runCurrent()
        epoch++ // Same invalidation performed by adapter.suspendRouting() on focus loss.
        actualReady = true
        signal.changed()
        waiting.await()
        assertFalse(startedCapture)
    }

    @Test fun actualRouteReadbackExceptionBecomesTimeoutNotUncaughtCoroutineFailure() = runTest {
        val signal = VoiceCallRouteConfirmation()
        val waiting = async { signal.awaitReady(isConfirmed = { throw SecurityException("synthetic route read denied") }) }
        runCurrent()
        signal.changed()
        advanceTimeBy(3_000)
        runCurrent()
        assertFalse(waiting.await())
    }

    @Test fun manualSelectSpeakerOverridesConnectedBluetoothAndSurvivesRefreshAndRestoreAuto() {
        val bt = VoiceCallAudioDevice(10, VoiceCallAudioDeviceKind.EXTERNAL, VoiceCallAudioDeviceRole.BLUETOOTH, "AirPods")
        val spk = VoiceCallAudioDevice(11, VoiceCallAudioDeviceKind.SPEAKER, VoiceCallAudioDeviceRole.SPEAKER)
        val ear = VoiceCallAudioDevice(12, VoiceCallAudioDeviceKind.OTHER, VoiceCallAudioDeviceRole.EARPIECE)
        val backend = Backend().apply {
            availableDevices = listOf(bt, spk, ear)
            currentDevice = ear
        }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertTrue(lease.isConfirmed())
        assertEquals(bt, backend.currentDevice)
        assertFalse(lease.snapshot().manualSelection)

        // User manually switches output from Bluetooth to built-in speaker.
        assertTrue(lease.selectManualDevice(spk.id))
        assertTrue(lease.isPreferredAndConfirmed())
        assertEquals(spk, backend.currentDevice)
        val manualSnap = lease.snapshot()
        assertTrue(manualSnap.manualSelection)
        assertEquals(spk.id, manualSnap.selectedDeviceId)
        assertEquals(spk, manualSnap.activeOutput)
        assertTrue(manualSnap.confirmed)

        // Background refresh / idle mode release does not fight manual speaker choice.
        assertTrue(lease.refresh(allowSpeakerFallback = false))
        assertEquals(spk, backend.currentDevice)
        backend.mode = VoiceCallAudioMode.NORMAL
        backend.currentDevice = ear
        assertTrue(lease.isMutedSpeakerIdleRelease(true))
        assertTrue(lease.resume(allowSpeakerFallback = false))
        assertEquals(spk, backend.currentDevice)

        // Restoring automatic routing switches back to connected Bluetooth.
        assertTrue(lease.restoreAutoRoute())
        assertTrue(lease.isPreferredAndConfirmed())
        assertEquals(bt, backend.currentDevice)
        assertFalse(lease.snapshot().manualSelection)
        assertNull(lease.snapshot().selectedDeviceId)

        lease.close()
        assertEquals(VoiceCallAudioMode.NORMAL, backend.mode)
        assertFalse(lease.snapshot().manualSelection)
    }

    @Test fun manualSelectEarpieceAndUnknownDeviceRejectionPreserveState() {
        val spk = VoiceCallAudioDevice(11, VoiceCallAudioDeviceKind.SPEAKER, VoiceCallAudioDeviceRole.SPEAKER)
        val ear = VoiceCallAudioDevice(12, VoiceCallAudioDeviceKind.OTHER, VoiceCallAudioDeviceRole.EARPIECE)
        val backend = Backend().apply {
            availableDevices = listOf(spk, ear)
            currentDevice = ear
        }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertEquals(spk, backend.currentDevice)

        // Reject unknown device without disturbing active speaker route.
        assertFalse(lease.canSelectManualDevice(999))
        assertFalse(lease.selectManualDevice(999))
        assertEquals(spk, backend.currentDevice)
        assertFalse(lease.snapshot().manualSelection)

        // Manually pick earpiece.
        assertTrue(lease.selectManualDevice(ear.id))
        assertTrue(lease.isPreferredAndConfirmed())
        assertEquals(ear, backend.currentDevice)
        assertTrue(lease.snapshot().manualSelection)

        // Rejected backend switch rolls back manualDeviceId and requestedDevice cleanly.
        backend.acceptSelection = false
        assertFalse(lease.selectManualDevice(spk.id))
        assertEquals(ear.id, lease.snapshot().selectedDeviceId)
        assertTrue(lease.isConfirmed())

        lease.close()
    }

    @Test fun manuallySelectedBluetoothDisconnectingBlocksSilentSpeakerFallbackUntilExplicitResume() {
        val bt = VoiceCallAudioDevice(20, VoiceCallAudioDeviceKind.EXTERNAL, VoiceCallAudioDeviceRole.BLUETOOTH, "Headset")
        val spk = VoiceCallAudioDevice(21, VoiceCallAudioDeviceKind.SPEAKER, VoiceCallAudioDeviceRole.SPEAKER)
        val ear = VoiceCallAudioDevice(22, VoiceCallAudioDeviceKind.OTHER, VoiceCallAudioDeviceRole.EARPIECE)
        val backend = Backend().apply {
            availableDevices = listOf(bt, spk, ear)
            currentDevice = spk
        }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertTrue(lease.selectManualDevice(bt.id))
        assertTrue(lease.isConfirmed())
        assertEquals(bt, backend.currentDevice)

        // Bluetooth disconnects while call is active.
        backend.availableDevices = listOf(spk, ear)
        backend.currentDevice = ear
        assertFalse(lease.isPreferredAndConfirmed())
        // Auto-recovery with allowSpeakerFallback=false must NOT blast private audio onto speaker,
        // and must clear the stale manual pin.
        assertFalse(lease.refresh(allowSpeakerFallback = false))
        assertFalse(lease.snapshot().manualSelection)
        assertEquals(ear, backend.currentDevice)

        // Explicit human choice (selectManualDevice or resume) recovers speaker cleanly.
        backend.mode = VoiceCallAudioMode.NORMAL
        assertTrue(lease.selectManualDevice(spk.id))
        assertTrue(lease.isPreferredAndConfirmed())
        assertEquals(spk, backend.currentDevice)

        lease.close()
        assertEquals(VoiceCallAudioMode.NORMAL, backend.mode)
    }

    @Test fun manualSelectAsyncBluetoothStillRequiresActualReadbackConfirmation() = runTest {
        val bt = VoiceCallAudioDevice(30, VoiceCallAudioDeviceKind.EXTERNAL, VoiceCallAudioDeviceRole.BLUETOOTH, "BT")
        val spk = VoiceCallAudioDevice(31, VoiceCallAudioDeviceKind.SPEAKER, VoiceCallAudioDeviceRole.SPEAKER)
        val backend = Backend().apply {
            availableDevices = listOf(spk, bt)
            currentDevice = spk
        }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertTrue(lease.selectManualDevice(spk.id))
        assertTrue(lease.isConfirmed())

        backend.completeSelectionImmediately = false
        assertTrue(lease.selectManualDevice(bt.id))
        assertFalse("Acceptance alone is not confirmation", lease.isConfirmed())
        assertFalse(lease.snapshot().confirmed)

        val signal = VoiceCallRouteConfirmation()
        val waiting = async { signal.awaitReady(lease::isConfirmed) }
        runCurrent()
        assertFalse(waiting.isCompleted)
        backend.currentDevice = bt
        signal.changed()
        assertTrue(waiting.await())
        assertTrue(lease.snapshot().confirmed)
        assertEquals(bt, lease.snapshot().activeOutput)
        lease.close()
    }

    @Test fun legacyManualSpeakerSwitchRespectsUnconfirmedBluetoothAndRestoresOnClose() {
        val backend = Backend(modernRouting = false).apply {
            legacyHeadsetConnected = true
            speakerphoneOn = false
        }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertTrue(lease.isConfirmed())
        assertFalse(backend.speakerphoneOn)

        // User manually forces speaker even while wired headset is plugged in.
        assertTrue(lease.selectLegacySpeaker(true))
        assertTrue(lease.isConfirmed())
        assertTrue(backend.speakerphoneOn)
        assertTrue(lease.snapshot().manualSelection)

        // Restore auto goes back to wired headset.
        assertTrue(lease.restoreAutoRoute())
        assertTrue(lease.isConfirmed())
        assertFalse(backend.speakerphoneOn)
        assertFalse(lease.snapshot().manualSelection)

        // Unconfirmed A2DP Bluetooth rejects switching to non-speaker.
        backend.legacyHeadsetConnected = false
        backend.legacyUnconfirmedBluetooth = true
        assertFalse(lease.selectLegacySpeaker(false))
        // Explicit manual speaker still works when user chooses speaker.
        assertTrue(lease.selectLegacySpeaker(true))
        assertTrue(lease.isConfirmed())
        assertTrue(backend.speakerphoneOn)

        lease.close()
        assertFalse(backend.speakerphoneOn)
        assertEquals(VoiceCallAudioMode.NORMAL, backend.mode)
    }

    @Test fun confirmedIdleModeReleasePreservesBluetoothAndEarpieceWithoutWeakeningUnplugSafety() {
        val bt = VoiceCallAudioDevice(40, VoiceCallAudioDeviceKind.EXTERNAL, VoiceCallAudioDeviceRole.BLUETOOTH, "TWS")
        val spk = VoiceCallAudioDevice(41, VoiceCallAudioDeviceKind.SPEAKER, VoiceCallAudioDeviceRole.SPEAKER)
        val ear = VoiceCallAudioDevice(42, VoiceCallAudioDeviceKind.OTHER, VoiceCallAudioDeviceRole.EARPIECE)
        val backend = Backend().apply {
            availableDevices = listOf(bt, spk, ear)
            currentDevice = ear
        }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertFalse(lease.isConfirmedIdleModeRelease()) // Must have confirmed at least once.
        assertTrue(lease.isConfirmed())
        assertEquals(bt, backend.currentDevice)

        // Android 15/16 releases idle MODE_IN_COMMUNICATION every 6s on Bluetooth SCO even while TTS synthesizes.
        backend.mode = VoiceCallAudioMode.NORMAL
        backend.currentDevice = ear
        assertTrue(lease.isConfirmedIdleModeRelease())
        assertTrue(lease.mayPreserveConfirmedIdleOutput())
        assertTrue(lease.resume(allowSpeakerFallback = false))
        assertTrue(lease.isConfirmed())
        assertEquals(bt, backend.currentDevice)

        // Manual Bluetooth pin also survives periodic idle mode release.
        assertTrue(lease.selectManualDevice(bt.id))
        assertTrue(lease.isConfirmed())
        backend.mode = VoiceCallAudioMode.NORMAL
        backend.currentDevice = ear
        assertTrue(lease.isConfirmedIdleModeRelease())
        assertTrue(lease.resume(allowSpeakerFallback = false))
        assertEquals(bt, backend.currentDevice)

        // Bluetooth HFP ~30s idle SCO sleep drops currentDevice to earpiece while mode stays COMMUNICATION
        // and bt_sco_hs stays present in availableDevices -> must preserve TTS and quietly re-wake SCO.
        assertEquals(VoiceCallAudioMode.COMMUNICATION, backend.mode)
        assertFalse(lease.isConfirmedIdleModeRelease()) // Already on bt -> false.
        backend.currentDevice = ear
        assertTrue(lease.isConfirmedIdleModeRelease())
        assertTrue(lease.resume(allowSpeakerFallback = false))
        assertTrue(lease.isConfirmed())
        assertEquals(bt, backend.currentDevice)

        // Unplugging Bluetooth during idle mode release immediately invalidates preservation and blocks speaker fallback!
        backend.mode = VoiceCallAudioMode.NORMAL
        backend.availableDevices = listOf(spk, ear)
        backend.currentDevice = ear
        assertFalse(lease.mayPreserveConfirmedIdleOutput())
        assertFalse(lease.isConfirmedIdleModeRelease())
        assertFalse(lease.resume(allowSpeakerFallback = false))

        // Recover manually to earpiece: earpiece must also survive periodic idle mode release (muted or half-duplex).
        assertTrue(lease.selectManualDevice(ear.id))
        assertTrue(lease.isConfirmed())
        assertEquals(ear, backend.currentDevice)
        backend.mode = VoiceCallAudioMode.NORMAL
        assertTrue(lease.isConfirmedIdleModeRelease())
        assertTrue(lease.resume(allowSpeakerFallback = false))
        assertTrue(lease.isConfirmed())
        assertEquals(ear, backend.currentDevice)

        // Another phone call taking OTHER mode immediately stops preservation.
        backend.mode = VoiceCallAudioMode.OTHER
        assertFalse(lease.mayPreserveConfirmedIdleOutput())
        assertFalse(lease.isConfirmedIdleModeRelease())

        lease.close()
        assertEquals(VoiceCallAudioMode.OTHER, backend.mode)
    }

    @Test fun confirmedIdleModeReleaseDoesNotPreserveAutoSpeakerWhenNewHeadsetAppears() {
        val wiredDev = VoiceCallAudioDevice(50, VoiceCallAudioDeviceKind.EXTERNAL, VoiceCallAudioDeviceRole.WIRED)
        val spk = VoiceCallAudioDevice(51, VoiceCallAudioDeviceKind.SPEAKER, VoiceCallAudioDeviceRole.SPEAKER)
        val ear = VoiceCallAudioDevice(52, VoiceCallAudioDeviceKind.OTHER, VoiceCallAudioDeviceRole.EARPIECE)
        val backend = Backend().apply {
            availableDevices = listOf(spk, ear)
            currentDevice = ear
        }
        val lease = VoiceCallAudioRouting(backend)
        assertTrue(lease.start())
        assertTrue(lease.isConfirmed())

        // Same speaker idle release -> preserved.
        backend.mode = VoiceCallAudioMode.NORMAL
        backend.currentDevice = ear
        assertTrue(lease.isConfirmedIdleModeRelease())

        // Plugging in wired headset changes desired device -> must pause and switch instead of preserving speaker.
        backend.availableDevices = listOf(wiredDev, spk, ear)
        assertFalse(lease.mayPreserveConfirmedIdleOutput())
        assertFalse(lease.isConfirmedIdleModeRelease())

        lease.close()
    }
}
