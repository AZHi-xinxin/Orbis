package me.rerere.rikkahub.data.orbis.body

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import java.util.UUID
import me.rerere.rikkahub.data.orbis.activities.AndroidActivityStorage

/** Wall-clock projection; legacy foreground counters are retained for document compatibility.
 * No alarm, background polling, network request or app launch is needed for elapsed time. */
object OrbisBody {
    private val repositories = mutableMapOf<String, BodyRepository>()
    private val process = UUID.randomUUID().toString()
    private var installed = false
    private var activeStart: Long? = null
    private var accumulated = 0L
    private var observerRegistered = false
    private fun install(context: Context) {
        if (!installed) {
            installed = true
            Handler(Looper.getMainLooper()).post {
                ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) { synchronized(this@OrbisBody) { activeStart = SystemClock.elapsedRealtime() } }
                    override fun onStop(owner: LifecycleOwner) { synchronized(this@OrbisBody) {
                        activeStart?.let { accumulated += (SystemClock.elapsedRealtime() - it).coerceAtLeast(0) }
                        activeStart = null
                    } }
                })
            }
        }
        if (!observerRegistered) {
            observerRegistered = true
            OrbisBodyDeviceObserver.get(context).addTransitionListener { conversationId ->
                val openRepos = synchronized(this@OrbisBody) { repositories.values.toList() }
                openRepos.forEach { repo -> runCatching { repo.syncDeviceEvents(conversationId) } }
            }
        }
    }
    @Synchronized internal fun clock(): BodyClock = BodyClock(process,
        accumulated + (activeStart?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0) } ?: 0), System.currentTimeMillis())
    @Synchronized fun open(context: Context, assistantId: String): BodyRepository {
        require(BodyRules.id(assistantId)) { "body_owner_invalid" }
        val appContext = context.applicationContext
        install(appContext)
        val observer = OrbisBodyDeviceObserver.get(appContext)
        return repositories.getOrPut(appContext.filesDir.canonicalPath + "/" + assistantId) {
            BodyRepository(
                storage = AndroidActivityStorage(appContext.filesDir, assistantId, "body"),
                now = ::clock,
                deviceTimeline = { observer.snapshot() },
            )
        }
    }

    /**
     * Resolves an already-existing body repository under the [OrbisBody] monitor and releases that
     * monitor BEFORE callers invoke [BodyRepository] methods, keeping lock ordering strictly
     * `BodyRepository -> OrbisBody` (never the reverse) to prevent deadlocks with [clock].
     */
    internal fun resolveExisting(key: String, openMissing: () -> BodyRepository?): BodyRepository? =
        synchronized(this) {
            repositories[key] ?: openMissing()
        }

    internal fun registerRepositoryForTest(key: String, repo: BodyRepository) {
        synchronized(this) { repositories[key] = repo }
    }

    internal fun removeRepositoryForTest(key: String) {
        synchronized(this) { repositories.remove(key) }
    }

    internal fun dispatchWidgetTouchByKey(
        key: String,
        eventName: String,
        nowMs: Long = System.currentTimeMillis(),
        openMissing: () -> BodyRepository? = { null },
    ): Boolean {
        val repo = resolveExisting(key, openMissing) ?: return false
        return repo.applyExternalTouchEvent(eventName, nowMs)
    }

    internal fun pruneConversationByKey(
        key: String,
        conversationId: String,
        openMissing: () -> BodyRepository? = { null },
    ): Boolean {
        if (!BodyRules.id(conversationId)) return false
        val repo = resolveExisting(key, openMissing) ?: return false
        return repo.pruneConversation(conversationId)
    }

    private fun openIfExists(context: Context, assistantId: String): BodyRepository? {
        if (!BodyRules.id(assistantId)) return null
        val appContext = context.applicationContext
        val key = appContext.filesDir.canonicalPath + "/" + assistantId
        return resolveExisting(key) {
            val storage = AndroidActivityStorage(appContext.filesDir, assistantId, "body")
            if (storage.read() == null) null else open(appContext, assistantId)
        }
    }

    /** Cleans up a deleted conversation's body session slot only if this assistant already has a body store. */
    fun pruneConversationIfExists(context: Context, assistantId: String, conversationId: String): Boolean {
        if (!BodyRules.id(assistantId)) return false
        val appContext = context.applicationContext
        val key = appContext.filesDir.canonicalPath + "/" + assistantId
        return pruneConversationByKey(key, conversationId) { openIfExists(appContext, assistantId) }
    }

    /**
     * Dispatches a throttled desktop widget touch event to the assistant's body layer only if
     * a body store already exists on disk (never initializes a new empty body file).
     */
    fun dispatchWidgetTouchIfExists(
        context: Context,
        assistantId: String,
        eventName: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!BodyRules.id(assistantId)) return false
        val appContext = context.applicationContext
        val key = appContext.filesDir.canonicalPath + "/" + assistantId
        return dispatchWidgetTouchByKey(key, eventName, nowMs) { openIfExists(appContext, assistantId) }
    }
}
