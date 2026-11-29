package me.rerere.rikkahub.ui.pages.chat

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.orbis.readreceipt.HumanReadReceiptStore
import me.rerere.rikkahub.data.orbis.readreceipt.humanReadReceipt
import kotlin.uuid.Uuid

/** Only normal, visible message rows. Opening an archive card never marks its hidden sources. */
@Composable
internal fun ObserveHumanReadReceipts(
    enabled: Boolean, assistant: Uuid, conversation: Uuid, listState: LazyListState,
    messagesByRow: Map<Uuid, UIMessage>, unfinishedMessage: Uuid?,
) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val active = enabled && LocalOrbisChatAnimationVisible.current && LocalWindowInfo.current.isWindowFocused
    val currentMessages by rememberUpdatedState(messagesByRow)
    val currentUnfinished by rememberUpdatedState(unfinishedMessage)
    LaunchedEffect(active, assistant, conversation, lifecycle, listState) {
        if (!active) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val store = HumanReadReceiptStore(context, assistant, conversation)
            val recorded = mutableMapOf<String, String>()
            snapshotFlow {
                val layout = listState.layoutInfo
                layout.visibleItemsInfo.mapNotNull { row ->
                    val overlap = minOf(row.offset + row.size, layout.viewportEndOffset) -
                        maxOf(row.offset, layout.viewportStartOffset)
                    // Ignore a one-pixel sliver during navigation/scroll. Long replies may be partly displayed.
                    if (overlap < minOf(row.size, 64) / 2 || overlap <= 0) null
                    else currentMessages[row.key]?.takeUnless { it.id == currentUnfinished }
                }
            }.collectLatest { messages ->
                // A short settled frame prevents offscreen/precomposed rows and fast flings counting.
                delay(250)
                try {
                    withContext(Dispatchers.IO) {
                        val receipts = messages.mapNotNull { humanReadReceipt(it, System.currentTimeMillis()) }
                            .filter { recorded[it.messageId] != it.sourceDigest }
                        store.record(receipts)
                        receipts.forEach { recorded[it.messageId] = it.sourceDigest }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    android.util.Log.w("HumanReadReceipts", "Read acknowledgement not saved")
                }
            }
        }
    }
}
