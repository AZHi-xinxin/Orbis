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
    @Synchronized private fun clock(): BodyClock = BodyClock(process,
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

    /** Cleans up a deleted conversation's body session slot only if this assistant already has a body store. */
    @Synchronized fun pruneConversationIfExists(context: Context, assistantId: String, conversationId: String): Boolean {
        if (!BodyRules.id(assistantId) || !BodyRules.id(conversationId)) return false
        val appContext = context.applicationContext
        val key = appContext.filesDir.canonicalPath + "/" + assistantId
        val existing = repositories[key]
        if (existing != null) return existing.pruneConversation(conversationId)
        val storage = AndroidActivityStorage(appContext.filesDir, assistantId, "body")
        if (storage.read() == null) return false
        return open(appContext, assistantId).pruneConversation(conversationId)
    }
}
