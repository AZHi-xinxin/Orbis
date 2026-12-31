package me.rerere.rikkahub.data.sync

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.jvm.javaio.toByteReadChannel
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Thrown when a backup run either stalls without observable byte/phase progress for [idleTimeoutMs]
 * or hits the outer hard safety ceiling [maxTotalMs]. Subclasses [CancellationException] so
 * coroutine cancellation propagates cleanly while remaining distinguishable from user/config cancel.
 */
internal class BackupProgressTimeoutException(message: String) : CancellationException(message)

internal class BackupProgressLease(
    private val onActivity: () -> Unit,
) {
    fun touch() = onActivity()
}

internal class BackupProgressLeaseElement(
    val lease: BackupProgressLease,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BackupProgressLeaseElement>
}

internal suspend fun touchBackupProgress() {
    currentCoroutineContext()[BackupProgressLeaseElement]?.lease?.touch()
}

internal suspend fun currentBackupProgressLease(): BackupProgressLease? =
    currentCoroutineContext()[BackupProgressLeaseElement]?.lease

/**
 * Progress-based watchdog for large backup snapshot, upload, and verification transfers.
 * Active transfers keep renewing their idle deadline whenever bytes flow or phases advance,
 * while genuinely stalled transfers still abort after [idleTimeoutMs] and never exceed [maxTotalMs].
 */
internal suspend fun <T> withProgressTimeout(
    idleTimeoutMs: Long = DEFAULT_BACKUP_IDLE_TIMEOUT_MS,
    maxTotalMs: Long = DEFAULT_BACKUP_MAX_TOTAL_MS,
    pollIntervalMs: Long = 1_000L,
    clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    block: suspend CoroutineScope.(BackupProgressLease) -> T,
): T {
    require(idleTimeoutMs > 0 && maxTotalMs >= idleTimeoutMs && pollIntervalMs > 0)
    return coroutineScope {
        val startedAt = clockMs()
        val lastProgressAt = AtomicLong(startedAt)
        val lease = BackupProgressLease { lastProgressAt.set(clockMs()) }
        var timedOut: BackupProgressTimeoutException? = null
        val worker = async(BackupProgressLeaseElement(lease)) { block(lease) }
        val stepMs = minOf(pollIntervalMs, (idleTimeoutMs / 4).coerceAtLeast(10L))
        val watchdog = launch {
            while (worker.isActive) {
                delay(stepMs)
                val now = clockMs()
                val idle = now - lastProgressAt.get()
                val elapsed = now - startedAt
                if (idle >= idleTimeoutMs) {
                    val err = BackupProgressTimeoutException("backup_idle_timeout")
                    timedOut = err
                    worker.cancel(err)
                    break
                }
                if (elapsed >= maxTotalMs) {
                    val err = BackupProgressTimeoutException("backup_max_duration_exceeded")
                    timedOut = err
                    worker.cancel(err)
                    break
                }
            }
        }
        try {
            worker.await()
        } catch (cancelled: CancellationException) {
            throw timedOut ?: cancelled
        } finally {
            watchdog.cancel()
        }
    }
}

private class ProgressReportingInputStream(
    input: InputStream,
    private val lease: BackupProgressLease?,
) : FilterInputStream(input) {
    override fun read(): Int = super.read().also { if (it >= 0) lease?.touch() }
    override fun read(b: ByteArray, off: Int, len: Int): Int =
        super.read(b, off, len).also { if (it > 0) lease?.touch() }
}

/** Streams a backup file for upload without buffering into heap while renewing the progress lease. */
internal fun File.backupUploadReadChannel(lease: BackupProgressLease?): ByteReadChannel =
    ProgressReportingInputStream(inputStream(), lease).toByteReadChannel(context = Dispatchers.IO)

internal const val DEFAULT_BACKUP_IDLE_TIMEOUT_MS = 8 * 60_000L
internal const val DEFAULT_BACKUP_MAX_TOTAL_MS = 90 * 60_000L
