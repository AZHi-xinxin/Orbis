package me.rerere.rikkahub.service

/**
 * Decides whether a fresh human message sent while AI is currently replying should be queued
 * behind the active generation (non-interrupting) instead of immediately cutting in via
 * [HumanContinuationLane].
 *
 * Only returns true when the user explicitly opted into [queueSendEnabled] AND the session is in a
 * healthy active generation with no recovery hold, pending unexecuted tools, paused queue, or
 * active continuation lane — so a broken or stuck session can NEVER trap human input.
 */
internal fun shouldQueueHumanSendWhileGenerating(
    queueSendEnabled: Boolean,
    hasUnfinishedJobs: Boolean,
    hasSubmittingMessage: Boolean,
    humanContinuationActive: Boolean,
    manualContextWriteInProgress: Boolean,
    generationRecoveryBlocked: Boolean,
    queuePaused: Boolean,
    queueResetting: Boolean,
    gatewayBlocked: Boolean,
    hasUnexecutedTools: Boolean,
): Boolean {
    if (!queueSendEnabled) return false
    if (!hasUnfinishedJobs && !hasSubmittingMessage) return false
    return !humanContinuationActive &&
        !manualContextWriteInProgress &&
        !generationRecoveryBlocked &&
        !queuePaused &&
        !queueResetting &&
        !gatewayBlocked &&
        !hasUnexecutedTools
}
