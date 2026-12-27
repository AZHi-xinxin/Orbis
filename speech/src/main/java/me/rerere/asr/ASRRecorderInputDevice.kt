package me.rerere.asr

import android.media.AudioDeviceInfo
import android.media.AudioRecord
import android.media.AudioRouting
import java.util.concurrent.atomic.AtomicBoolean

enum class ASRInputDeviceKind {
    BUILTIN_MIC,
    BLUETOOTH_SCO,
    BLE_HEADSET,
    WIRED_HEADSET,
    USB_HEADSET,
    OTHER,
    UNKNOWN,
}

/**
 * Actual capture microphone reported directly by Android's [AudioRecord.getRoutedDevice].
 * Never inferred from the call's output communication device.
 */
data class ASRInputDeviceInfo(
    val id: Int,
    val kind: ASRInputDeviceKind,
    val productName: String = "",
)

internal fun mapAudioInputDeviceType(type: Int): ASRInputDeviceKind = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_MIC -> ASRInputDeviceKind.BUILTIN_MIC
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> ASRInputDeviceKind.BLUETOOTH_SCO
    AudioDeviceInfo.TYPE_BLE_HEADSET -> ASRInputDeviceKind.BLE_HEADSET
    AudioDeviceInfo.TYPE_WIRED_HEADSET -> ASRInputDeviceKind.WIRED_HEADSET
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_USB_DEVICE,
    AudioDeviceInfo.TYPE_USB_ACCESSORY -> ASRInputDeviceKind.USB_HEADSET
    else -> ASRInputDeviceKind.OTHER
}

internal fun AudioDeviceInfo.toAsrInputDeviceInfo(): ASRInputDeviceInfo = ASRInputDeviceInfo(
    id = id,
    kind = mapAudioInputDeviceType(type),
    productName = productName?.toString()?.trim().orEmpty().take(48),
)

/**
 * Observes the actual routed capture device of an active [AudioRecord].
 * Emits the immediate [AudioRecord.getRoutedDevice] readback (or null if unreported) and listens
 * for live routing changes until the returned detach callback is invoked.
 */
internal fun AudioRecord.attachRoutedInputObserver(
    onChanged: (ASRInputDeviceInfo?) -> Unit,
): () -> Unit {
    val closed = AtomicBoolean(false)
    fun publish(device: AudioDeviceInfo?) {
        if (!closed.get()) {
            onChanged(device?.toAsrInputDeviceInfo())
        }
    }
    val listener = AudioRouting.OnRoutingChangedListener { routing ->
        val reported = runCatching { routing?.routedDevice }.getOrNull()
        publish(reported)
    }
    runCatching { addOnRoutingChangedListener(listener, null) }
    publish(runCatching { routedDevice }.getOrNull())
    return {
        if (closed.compareAndSet(false, true)) {
            runCatching { removeOnRoutingChangedListener(listener) }
        }
    }
}
