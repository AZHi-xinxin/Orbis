package me.rerere.rikkahub.data.orbis.toy.lab

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

internal interface LabTransport {
    val report: LabDeviceReport
    suspend fun subscribe(channel: LabNotify)
    suspend fun write(packet: LabPacket)
    fun close()
}

internal data class LabActiveChannel(
    val channel: String,
    val actionId: String,
    val label: String,
    val params: Map<String, Int> = emptyMap(),
)

internal data class LabRunState(
    val busy: Boolean = false,
    val trial: LabTrial? = null,
    val message: String = "尚未试调",
    val continuous: Boolean = false,
    val activeChannels: List<LabActiveChannel> = emptyList(),
)

private const val DEFAULT_CHANNEL_SLOT = "__default__"

/** Every path (deadline, cancel, revocation, transport failure) converges on the same cleanup. */
internal class ToyLabSession(private val scope: CoroutineScope, private val now: () -> Long = System::currentTimeMillis) {
    private class ActiveSlot(
        val slotKey: String,
        val channel: String,
        val actionId: String,
        val label: String,
        val params: Map<String, Int>,
        val stops: List<LabPacket>,
        val trial: LabTrial,
        val exclusive: Boolean,
        var job: Job? = null,
        @Volatile var switching: Boolean = false,
        @Volatile var pausing: Boolean = false,
        @Volatile var wrote: Boolean = false,
        @Volatile var writeInFlight: Boolean = false,
        @Volatile var writeDone: CompletableDeferred<Unit>? = null,
        @Volatile var writeUncertain: Boolean = false,
        @Volatile var tornDownByPeer: Boolean = false,
    )

    private val mutable = MutableStateFlow(LabRunState())
    val state = mutable.asStateFlow()
    private val mutex = Mutex()
    private val writeMutex = Mutex()
    private val slots = linkedMapOf<String, ActiveSlot>()
    private var activeLink: LabTransport? = null
    private var lastStops: List<LabPacket> = emptyList()
    private var lastContinuous: Boolean = false

    private fun currentActiveChannels(): List<LabActiveChannel> = slots.values
        .filter { it.job?.isActive == true }
        .map { LabActiveChannel(it.channel, it.actionId, it.label, it.params) }

    private fun formatActiveSummary(active: List<LabActiveChannel>): String =
        active.joinToString(" + ") { ch ->
            val p = if (ch.params.isEmpty()) "" else " " + ch.params.entries.joinToString(", ") { "${it.key}=${it.value}" }
            "${ch.label}$p"
        }

    private suspend fun cancelSlotGracefully(slot: ActiveSlot, isSwitch: Boolean) {
        if (isSwitch) slot.switching = true else slot.pausing = true
        try {
            // Let a normal in-flight BLE write (~30-100ms) complete cleanly before stopping the
            // keepalive loop so continuous fine-tuning or pausing does not cancel ToyLabBleLink
            // mid-write and trigger spurious GATT teardown / "写入结果不确定".
            val inflight = slot.writeDone
            if (inflight != null && !inflight.isCompleted) {
                withTimeoutOrNull(1000) { inflight.await() }
            }
            slot.job?.cancelAndJoin()
        } finally {
            slot.switching = false
            slot.pausing = false
        }
    }

    suspend fun start(
        link: LabTransport,
        revision: LabProfileRevision,
        actionId: String,
        seconds: Int,
        valid: () -> Boolean,
        onClosed: () -> Unit,
        continuous: Boolean = false,
        params: Map<String, Int> = emptyMap(),
    ) = mutex.withLock {
        val profile = revision.profile
        profile.validate(link.report)
        if (continuous) {
            require(seconds in 0..profile.maxRunSeconds)
        } else {
            require(seconds in 1..profile.maxRunSeconds)
        }
        val action = profile.actions.singleOrNull { it.id == actionId } ?: error("没有这个档位或动作。")
        val normalizedParams = action.normalizedParams(params)
        val resolvedPacket = action.resolvePacket(normalizedParams).also { it.validate(link.report) }
        check(valid()) { "设备或授权已经改变。" }
        val stopsForAction = action.stopPackets.ifEmpty { profile.allStopPackets() }
        if (continuous) {
            require(stopsForAction.isNotEmpty()) { "持续控制模式要求方案提供明确的停止指令包。" }
        }
        val canRunConcurrently = continuous && action.channel.isNotBlank() && action.stopPackets.isNotEmpty()
        val slotKey = if (canRunConcurrently) action.channel else DEFAULT_CHANNEL_SLOT
        val activeBefore = slots.values.filter { it.job?.isActive == true }
        if (activeBefore.isNotEmpty()) {
            if (continuous && lastContinuous && activeLink === link) {
                val toReplace = if (canRunConcurrently) {
                    activeBefore.filter { it.slotKey == slotKey || it.exclusive }
                } else {
                    activeBefore
                }
                for (old in toReplace) {
                    val sameSlotSwitch = old.slotKey == slotKey && (old.exclusive == !canRunConcurrently)
                    cancelSlotGracefully(old, isSwitch = sameSlotSwitch)
                    if (slots[old.slotKey] === old) slots.remove(old.slotKey)
                }
                check(valid()) { "设备或授权已经改变。" }
                check(activeLink === link) { "蓝牙连接已中断，请重新连接。" }
            } else {
                error("上次试调尚未结束，请先停止。")
            }
        }
        val trial = LabTrial(UUID.randomUUID().toString(), revision.revision, actionId, seconds, now(), params = normalizedParams)
        val slot = ActiveSlot(
            slotKey = slotKey,
            channel = action.channel,
            actionId = actionId,
            label = action.label,
            params = normalizedParams,
            stops = stopsForAction,
            trial = trial,
            exclusive = !canRunConcurrently,
        )
        activeLink = link
        lastStops = stopsForAction
        lastContinuous = continuous
        slots[slotKey] = slot
        val activeSummary = formatActiveSummary(
            slots.values.map { LabActiveChannel(it.channel, it.actionId, it.label, it.params) }
        )
        mutable.value = LabRunState(
            busy = true,
            trial = trial,
            message = if (continuous) "持续运行中（$activeSummary）· 切档不断连" else "正在发送；实际反应请本人观察",
            continuous = continuous,
            activeChannels = slots.values.map { LabActiveChannel(it.channel, it.actionId, it.label, it.params) },
        )
        slot.job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var failure: String? = null
            var stopOk = false
            var timedOutNormally = false
            suspend fun send(packet: LabPacket, actionWrite: Boolean = true) {
                if (slot.switching || slot.pausing) throw CancellationException("graceful_transition")
                check(valid()) { "授权已收回" }
                val done = CompletableDeferred<Unit>()
                writeMutex.withLock {
                    if (slot.switching || slot.pausing) {
                        done.complete(Unit)
                        throw CancellationException("graceful_transition")
                    }
                    check(valid()) { "授权已收回" }
                    slot.writeInFlight = true
                    slot.writeDone = done
                    try {
                        withTimeout(3000) { link.write(packet) }
                        if (actionWrite) slot.wrote = true
                    } catch (e: Exception) {
                        slot.writeUncertain = true
                        throw e
                    } finally {
                        slot.writeInFlight = false
                        done.complete(Unit)
                    }
                }
                if (slot.switching || slot.pausing) throw CancellationException("graceful_transition")
            }
            suspend fun sequence(steps: List<LabStep>) {
                for (step in steps) {
                    send(step.packet)
                    delay(step.delayAfterMs)
                }
            }
            suspend fun runLoop() {
                for (channel in profile.notifications) {
                    check(valid()) { "授权已收回" }
                    writeMutex.withLock {
                        check(valid()) { "授权已收回" }
                        withTimeout(3000) { link.subscribe(channel) }
                    }
                }
                for (packet in profile.handshake) {
                    send(packet, actionWrite = false)
                }
                sequence(action.startup)
                do {
                    if (action.cycle.isEmpty()) send(resolvedPacket) else sequence(action.cycle)
                    val repeat = action.repeatMs ?: profile.repeatMs
                    if (repeat == 0L && action.cycle.isEmpty()) awaitCancellation() else delay(repeat)
                } while (isActive)
            }
            try {
                if (continuous && seconds == 0) {
                    runLoop()
                } else {
                    // Whole trial deadline includes notifications/handshake. Never replay a failed write.
                    withTimeoutOrNull(seconds * 1000L) { runLoop() }
                    timedOutNormally = true
                    if (slot.writeUncertain) failure = "本次写入超时，未确认发送结果；未自动重试。"
                    else if (!slot.wrote) failure = "时限内未确认控制指令发送成功。"
                }
            } catch (_: TimeoutCancellationException) {
                // Deadline is normal only if an action was submitted. A timed-out write is uncertain.
                failure = "本次写入超时，未确认发送结果；未自动重试。"
            } catch (_: CancellationException) {
                if (!slot.switching && !slot.pausing) failure = "已取消本次试调"
            } catch (e: Exception) {
                failure = e.message?.take(200) ?: "发送失败"
            } finally {
                if (slot.tornDownByPeer) return@launch
                val keepConnectedForSwitch = continuous && slot.switching && !slot.writeUncertain && !slot.writeInFlight && valid()
                val keepConnectedForPauseOrTimer = continuous && !slot.switching && (slot.pausing || timedOutNormally) &&
                    failure == null && !slot.writeUncertain && !slot.writeInFlight && valid()
                var mustCloseLink = !keepConnectedForSwitch && !keepConnectedForPauseOrTimer
                withContext(NonCancellable) {
                    if (keepConnectedForSwitch) {
                        // Switching directly to the next action on the same channel without disconnecting.
                        stopOk = true
                    } else {
                        if (slots[slotKey] === slot) slots.remove(slotKey)
                        val otherSlots = slots.values.filter { it !== slot && it.job?.isActive == true }
                        try {
                            // A failed/timed-out transaction must not receive another characteristic write.
                            if (slot.writeUncertain || slot.writeInFlight) {
                                mustCloseLink = true
                                failure = listOfNotNull(failure, "写入结果不确定，未追加指令；已尝试断开，请检查实体开关").joinToString("；")
                            } else {
                                val packetsToStop = if (mustCloseLink) {
                                    buildList {
                                        if (slot.wrote) slot.stops.forEach { if (it !in this) add(it) }
                                        otherSlots.filter { it.wrote }.forEach { other ->
                                            other.stops.forEach { if (it !in this) add(it) }
                                        }
                                    }
                                } else {
                                    if (slot.wrote) slot.stops else emptyList()
                                }
                                if (packetsToStop.isNotEmpty()) {
                                    writeMutex.withLock {
                                        withTimeout(2500) {
                                            for ((index, packet) in packetsToStop.withIndex()) {
                                                if (index > 0) delay(40)
                                                link.write(packet)
                                            }
                                        }
                                    }
                                }
                                stopOk = true
                            }
                        } catch (_: Exception) {
                            mustCloseLink = true
                            failure = listOfNotNull(failure, "停止指令未确认发送成功；已尝试断开，请检查实体开关").joinToString("；")
                        } finally {
                            if (mustCloseLink) {
                                // Safety first: if this link failed/revoked/stopped, tear down all sibling channels too.
                                for (other in otherSlots) {
                                    other.tornDownByPeer = true
                                    other.job?.cancel()
                                    if (slots[other.slotKey] === other) slots.remove(other.slotKey)
                                }
                                slots.clear()
                                try {
                                    link.close()
                                } catch (_: Exception) {
                                    stopOk = false
                                    failure = "断开请求失败，请检查实体开关。"
                                }
                                val wasActive = activeLink === link
                                if (wasActive) {
                                    activeLink = null
                                    lastStops = emptyList()
                                    lastContinuous = false
                                }
                                if (wasActive) onClosed()
                            }
                        }
                    }
                }
                if (!keepConnectedForSwitch) {
                    val remainingActive = currentActiveChannels()
                    val anyStillRunning = !mustCloseLink && remainingActive.isNotEmpty()
                    val uncertain = slot.writeUncertain || slot.writeInFlight
                    val result = failure ?: if (keepConnectedForPauseOrTimer) {
                        if (anyStillRunning) {
                            "已停止「${action.label}」，其他通道继续运行（${formatActiveSummary(remainingActive)}）。"
                        } else {
                            "已停止当前输出，蓝牙保持连接待命。"
                        }
                    } else {
                        "本次发送结束，已请求停止并断开；实际动作和停止由本人确认"
                    }
                    mutable.value = LabRunState(
                        busy = anyStillRunning,
                        trial = trial.copy(
                            writeSucceeded = slot.wrote,
                            transportResult = result,
                            stopRequestSucceeded = stopOk,
                            writeUncertain = uncertain,
                        ),
                        message = result,
                        continuous = anyStillRunning && lastContinuous,
                        activeChannels = if (anyStillRunning) remainingActive else emptyList(),
                    )
                }
            }
        }
        trial
    }

    suspend fun pauseKeepLink(
        link: LabTransport?,
        profile: LabProfile?,
        targetActionId: String? = null,
        targetChannel: String? = null,
    ) = mutex.withLock {
        val wantAction = targetActionId?.trim()?.takeIf { it.isNotEmpty() }
        val wantChannel = targetChannel?.trim()?.takeIf { it.isNotEmpty() }
        if (wantAction == null && wantChannel == null) {
            val active = slots.values.filter { it.job?.isActive == true }
            if (active.isNotEmpty() && lastContinuous) {
                for (slot in active) {
                    cancelSlotGracefully(slot, isSwitch = false)
                    if (slots[slot.slotKey] === slot) slots.remove(slot.slotKey)
                }
                return@withLock
            }
            val stops = lastStops.ifEmpty { profile?.allStopPackets().orEmpty() }
            if (link != null && stops.isNotEmpty()) {
                writeMutex.withLock {
                    withTimeout(2500) {
                        for ((index, packet) in stops.withIndex()) {
                            if (index > 0) delay(40)
                            link.write(packet)
                        }
                    }
                }
                mutable.value = state.value.copy(
                    busy = false,
                    continuous = false,
                    activeChannels = emptyList(),
                    message = "已发送停止指令，蓝牙保持连接待命。",
                )
            }
            return@withLock
        }

        // Targeted per-channel / per-action pause without disturbing other running channels.
        val resolvedAction = wantAction?.let { id ->
            profile?.actions?.singleOrNull { it.id == id } ?: error("方案中没有动作 $id。")
        }
        val effectiveChannel = wantChannel ?: resolvedAction?.channel?.takeIf { it.isNotBlank() }
        if (wantChannel != null && resolvedAction != null && resolvedAction.channel.isNotBlank() && resolvedAction.channel != wantChannel) {
            error("动作 ${resolvedAction.id} 属于通道 ${resolvedAction.channel}，与指定通道 $wantChannel 不一致。")
        }
        val matchingActions = when {
            resolvedAction != null && effectiveChannel == null -> listOf(resolvedAction)
            effectiveChannel != null -> profile?.actions?.filter { it.channel == effectiveChannel }.orEmpty()
            else -> emptyList()
        }
        val matchingSlots = slots.values.filter { slot ->
            slot.job?.isActive == true && (
                (wantAction != null && slot.actionId == wantAction) ||
                    (effectiveChannel != null && slot.channel == effectiveChannel)
                )
        }
        if (matchingActions.isEmpty() && matchingSlots.isEmpty()) {
            error("方案中未找到通道或动作：${wantChannel ?: wantAction}。")
        }
        val otherActiveSlots = slots.values.filter { it !in matchingSlots && it.job?.isActive == true }
        val dedicatedStops = buildList {
            resolvedAction?.stopPackets?.forEach { if (it !in this) add(it) }
            matchingActions.forEach { a -> a.stopPackets.forEach { if (it !in this) add(it) } }
            matchingSlots.forEach { s -> s.stops.forEach { if (it !in this) add(it) } }
        }
        if (otherActiveSlots.isNotEmpty() && dedicatedStops.isEmpty()) {
            error("该动作/通道未配置独立 stopPackets，无法在不影响其他通道的情况下单独暂停；可不传 channel/action_id 暂停全部，或为该动作补充独立 stopPackets。")
        }
        if (matchingSlots.isNotEmpty()) {
            for (slot in matchingSlots) {
                cancelSlotGracefully(slot, isSwitch = false)
                if (slots[slot.slotKey] === slot) slots.remove(slot.slotKey)
            }
            return@withLock
        }
        // Not actively repeating (e.g., single-shot repeatMs == 0): send its stop packet(s) directly while keeping BLE open.
        val stopsToSend = dedicatedStops.ifEmpty {
            if (otherActiveSlots.isEmpty()) profile?.allStopPackets().orEmpty() else emptyList()
        }
        require(stopsToSend.isNotEmpty()) { "该通道未配置明确的停止指令包。" }
        if (link != null) {
            writeMutex.withLock {
                withTimeout(2500) {
                    for ((index, packet) in stopsToSend.withIndex()) {
                        if (index > 0) delay(40)
                        link.write(packet)
                    }
                }
            }
            val remaining = currentActiveChannels()
            val label = resolvedAction?.label ?: effectiveChannel ?: wantAction ?: "指定通道"
            mutable.value = state.value.copy(
                busy = remaining.isNotEmpty(),
                continuous = remaining.isNotEmpty() && lastContinuous,
                activeChannels = remaining,
                message = if (remaining.isNotEmpty()) {
                    "已暂停「$label」，其他通道继续运行（${formatActiveSummary(remaining)}）。"
                } else {
                    "已发送「$label」停止指令，蓝牙保持连接待命。"
                },
            )
        }
    }

    fun clearResult() { check(!state.value.busy); mutable.value = LabRunState() }
    suspend fun stop() = mutex.withLock {
        val currentSlots = slots.values.toList()
        for (slot in currentSlots) {
            slot.job?.cancelAndJoin()
        }
        slots.clear()
        activeLink = null
        lastStops = emptyList()
        lastContinuous = false
    }
}
