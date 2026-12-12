package me.rerere.rikkahub.data.sync

import kotlinx.coroutines.CancellationException

/** One write attempt followed by readback. A lost reply is not permission to repeat PUT. */
internal suspend fun verifyBackupUpload(upload: suspend () -> Unit, verify: suspend () -> Unit) {
    val uncertain = try { upload(); null }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (failure: Exception) { failure }
    try { verify() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (notConfirmed: Exception) {
        if (uncertain != null) { uncertain.addSuppressed(notConfirmed); throw uncertain }
        throw notConfirmed
    }
}
