package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/**
 * A producer failure normally cancels flowOn's buffered updates. Tool receipts already represent
 * real side effects, so deliver those updates before reporting an ordinary provider failure.
 * Cancellation deliberately keeps its original immediate-stop behavior.
 *
 * When [canReplacePending] returns true for `(pendingTail, incoming)`, the stale pending
 * intermediate snapshot is replaced in-place so fast token streams never build a FIFO backlog
 * while downstream persists or renders. Durable boundaries, tool receipts, final replies, and
 * failures are never coalesced or reordered.
 */
internal fun <T> Flow<T>.orderedGenerationFlow(
    context: CoroutineContext,
    canReplacePending: (pending: T, incoming: T) -> Boolean = { _, _ -> false },
): Flow<T> = flow {
    coroutineScope {
        val lock = Any()
        val queue = ArrayDeque<Result<T>>()
        var producerDone = false
        var producerCancellation: CancellationException? = null
        val signal = Channel<Unit>(Channel.CONFLATED)

        fun enqueue(item: Result<T>) {
            synchronized(lock) {
                if (item.isSuccess && queue.isNotEmpty()) {
                    val tail = queue.last()
                    if (tail.isSuccess && canReplacePending(tail.getOrThrow(), item.getOrThrow())) {
                        queue.removeLast()
                    }
                }
                queue.addLast(item)
            }
            signal.trySend(Unit)
        }

        val producer = launch(context) {
            try {
                collect { value -> enqueue(Result.success(value)) }
            } catch (cancelled: CancellationException) {
                synchronized(lock) { producerCancellation = cancelled }
                throw cancelled
            } catch (failure: Throwable) {
                enqueue(Result.failure(failure))
            } finally {
                synchronized(lock) { producerDone = true }
                signal.trySend(Unit)
            }
        }

        try {
            while (true) {
                val cancelled = synchronized(lock) { producerCancellation }
                if (cancelled != null) throw cancelled
                val next = synchronized(lock) {
                    if (queue.isNotEmpty()) queue.removeFirst() else null
                }
                if (next != null) {
                    emit(next.getOrThrow())
                    continue
                }
                val done = synchronized(lock) { producerDone && queue.isEmpty() }
                if (done) {
                    val finalCancelled = synchronized(lock) { producerCancellation }
                    if (finalCancelled != null) throw finalCancelled
                    break
                }
                signal.receive()
            }
            producer.join()
        } finally {
            producer.cancel()
            signal.close()
        }
    }
}
