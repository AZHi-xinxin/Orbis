package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.model.Conversation
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

private const val TAG = "ConversationSession"
private const val IDLE_TIMEOUT_MS = 5_000L

class ConversationSession(
    val id: Uuid,
    initial: Conversation,
    private val scope: CoroutineScope,
    private val onIdle: (Uuid) -> Unit,
    private val onGenerationFinished: (Uuid, Throwable?) -> Unit = { _, _ -> },
    val messageQueue: MessageQueue = MessageQueue(),
    val automaticWakeQueue: AutomaticWakeQueue = AutomaticWakeQueue(),
) {
    // 会话状态
    val state = MutableStateFlow(initial)
    internal val writeFence = ConversationWriteFence()
    // Continuation owns turn orchestration; its state is this same live conversation.
    internal val humanContinuation = MutableStateFlow<HumanContinuationLane?>(null)
    // Phone and Web observe the same state, including before Room catches up.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val displayedState = humanContinuation.flatMapLatest { it?.state ?: state }
        .stateIn(scope, SharingStarted.Eagerly, initial)
    internal fun displayedSnapshot(): Conversation = humanContinuation.value?.state?.value ?: state.value
    // Initialization, whole-conversation saves and prompt commits share this mutex.
    val orbisPromptEditMutex = Mutex()
    // Guarded by orbisPromptEditMutex; a new fork may seed its inherited prompt exactly once.
    var isInitialized: Boolean = false
        internal set

    // A corrupt/conflicting private checkpoint must not be overwritten by a fresh generation.
    var generationRecoveryBlocked: Boolean = false
        internal set

    // An ended remote owner has not yet been proven retired. Never cleared by a plain resume.
    @Volatile
    var gatewayRecoveryBlocked: Boolean = false
        internal set

    // A short manual transaction may suspend for Room IO. RAM-only UI edits must not be
    // silently overwritten by its publication. Mutations/changes use synchronized(this).
    @Volatile
    var manualContextWriteInProgress: Boolean = false
        internal set

    // Only the external append transaction uses this reservation. A fresh-human lane
    // must not take a pre-commit snapshot while Room is suspended.
    @Volatile
    internal var externalAssistantAppendInProgress: Boolean = false

    // 从队列取出到写入会话历史之间，附件仍需作为有效引用保留。
    @Volatile
    var submittingMessage: QueuedMessage? = null
        internal set

    // Survives closing/reopening the drawer while Room is saving an accepted input.
    // Guarded by synchronized(this); completion does not resume any old queue.
    internal var gardenInputReceipt: kotlinx.coroutines.Deferred<Boolean>? = null

    // Captured/cleared with synchronized(this). A continuation may retain the immutable
    // value after the ordinary writer ends, including a commit with a lost callback.
    @Volatile
    internal var ordinaryInputSaveHandoff: HumanContinuationOrdinaryInputHandoff? = null

    // 原子引用计数
    private val refCount = AtomicInteger(0)

    // 处理状态（如 OCR 识别中）
    val processingStatus = MutableStateFlow<String?>(null)
    val generationStartedAt = MutableStateFlow<Long?>(null)

    // 生成任务（内聚在 session 中）
    private val _generationJob = MutableStateFlow<Job?>(null)
    // Cancellation may leave a tool/Room finalizer alive. Retain that internal owner,
    // but never show it as a new reply when an idle continuation hands the page back.
    private val _displayedGenerationJob = MutableStateFlow<Job?>(null)
    private val activeJobs = mutableSetOf<Job>()
    val generationJob: StateFlow<Job?> = _displayedGenerationJob.asStateFlow()
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    internal val displayedGenerationJob = humanContinuation.flatMapLatest { it?.job ?: generationJob }
    internal fun displayedJobSnapshot(): Job? = when (val lane = humanContinuation.value) {
        null -> _displayedGenerationJob.value
        else -> lane.job.value
    }
    val isGenerating: Boolean get() = _generationJob.value?.isActive == true
    val isInUse: Boolean
        get() = humanContinuation.value != null || refCount.get() > 0 || hasUnfinishedJobs() || gatewayRecoveryBlocked ||
                messageQueue.state.value.messages.isNotEmpty() || automaticWakeQueue.pending.isNotEmpty()

    // 空闲检查任务
    private var idleCheckJob: Job? = null

    fun acquire(): Int = refCount.incrementAndGet().also {
        cancelIdleCheck()
        Log.d(TAG, "acquire $id (refs=$it)")
    }

    fun release(): Int = refCount.decrementAndGet().also {
        Log.d(TAG, "release $id (refs=$it)")
        if (it <= 0) scheduleIdleCheck()
    }

    // 作用域 API - 短请求（REST）
    inline fun <T> withRef(block: () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    // 作用域 API - 长连接（SSE、挂起函数）
    suspend inline fun <T> withRefSuspend(block: () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    @Synchronized
    fun setJob(job: Job?, cancelPrevious: Boolean = true) {
        val previous = _generationJob.value
        _generationJob.value = job
        _displayedGenerationJob.value = job
        if (job != null) generationStartedAt.value = System.currentTimeMillis()
        if (cancelPrevious) previous?.cancel()
        if (job != null) activeJobs.add(job)
        job?.invokeOnCompletion { cause ->
            synchronized(this) {
                activeJobs.remove(job)
                // Also propagate cancellation when a queued coroutine never entered its body.
                if (!cancelPrevious && cause is CancellationException) previous?.cancel()
                _displayedGenerationJob.compareAndSet(job, null)
                // A replaced job must not clear or advance its successor.
                if (_generationJob.compareAndSet(job, null)) {
                    onGenerationFinished(id, cause)
                    if (refCount.get() <= 0) scheduleIdleCheck()
                }
            }
        }
        job?.start()
    }

    fun getJob(): Job? = _generationJob.value

    /** Includes replaced/cancelled predecessors still inside NonCancellable persistence/cleanup. */
    @Synchronized
    fun hasUnfinishedJobs(): Boolean = activeJobs.any { !it.isCompleted }

    @Synchronized
    fun unfinishedJobsSnapshot(): List<Job> = activeJobs.filter { !it.isCompleted }

    @Synchronized
    fun cancelJobs(): List<Job> = activeJobs.toList().also { jobs ->
        _displayedGenerationJob.value = null
        // Cancel waiters first so a predecessor finishing cannot start the next approval.
        jobs.asReversed().forEach { it.cancel() }
    }

    private fun scheduleIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            if (refCount.get() <= 0 && !isGenerating) {
                onIdle(id)
            }
        }
    }

    private fun cancelIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = null
    }

    @Synchronized
    fun cleanup() {
        _generationJob.value = null
        _displayedGenerationJob.value = null
        cancelJobs()
        idleCheckJob?.cancel()
        idleCheckJob = null
    }
}

/** Serialize approval saves without cancelling earlier decisions; stopping cancels the whole chain. */
internal suspend fun afterPreviousGeneration(previous: Job?, block: suspend () -> Unit) {
    try {
        previous?.join()
        block()
    } catch (e: CancellationException) {
        previous?.cancel()
        withContext(NonCancellable) { previous?.join() }
        throw e
    }
}
