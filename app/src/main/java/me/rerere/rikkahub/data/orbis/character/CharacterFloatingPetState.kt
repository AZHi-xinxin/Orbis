package me.rerere.rikkahub.data.orbis.character

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Device-local state for the widget-integrated draggable floating desktop pet (#36).
 *
 * Intentionally stored under `noBackupFilesDir` (never inside portable character packs or backups)
 * so overlays never auto-launch unexpectedly on a restored device.
 */
@Serializable
data class FloatingPetConfig(
    val active: Boolean = false,
    val owner: String? = null,
    val assistantName: String = "",
    val normalizedX: Float = 0.86f,
    val normalizedY: Float = 0.62f,
    val scale: Float = 1.0f,
    val alpha: Float = 0.96f,
    val snapToEdge: Boolean = true,
    val showGreetingBubbleOnTap: Boolean = true,
    val updatedAt: Long = 0L,
)

internal object FloatingPetPolicy {
    const val BASE_SIZE_DP = 104f
    const val MIN_SCALE = 0.70f
    const val MAX_SCALE = 1.40f
    const val MIN_ALPHA = 0.45f
    const val MAX_ALPHA = 1.00f
    const val MIN_NORM_X = 0.0f
    const val MAX_NORM_X = 1.0f
    const val MIN_NORM_Y = 0.04f
    const val MAX_NORM_Y = 0.94f
    const val EDGE_MARGIN_DP = 6f
    const val DRAG_SLOP_DP = 10f
    const val BUBBLE_AUTO_HIDE_MS = 4_500L

    fun sanitize(config: FloatingPetConfig): FloatingPetConfig {
        val validOwner = config.owner?.takeIf(CharacterRules::owner)
        val cleanName = config.assistantName.filter { !it.isISOControl() }.trim().take(40)
        val safeX = config.normalizedX.takeIf { it.isFinite() }?.coerceIn(MIN_NORM_X, MAX_NORM_X) ?: 0.86f
        val safeY = config.normalizedY.takeIf { it.isFinite() }?.coerceIn(MIN_NORM_Y, MAX_NORM_Y) ?: 0.62f
        val safeScale = config.scale.takeIf { it.isFinite() }?.coerceIn(MIN_SCALE, MAX_SCALE) ?: 1.0f
        val safeAlpha = config.alpha.takeIf { it.isFinite() }?.coerceIn(MIN_ALPHA, MAX_ALPHA) ?: 0.96f
        return config.copy(
            active = config.active && validOwner != null,
            owner = validOwner,
            assistantName = cleanName,
            normalizedX = safeX,
            normalizedY = safeY,
            scale = safeScale,
            alpha = safeAlpha,
            updatedAt = config.updatedAt.coerceAtLeast(0L),
        )
    }

    fun computePixelSize(density: Float, scale: Float): Int {
        val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val safeScale = scale.takeIf { it.isFinite() }?.coerceIn(MIN_SCALE, MAX_SCALE) ?: 1.0f
        val dp = (BASE_SIZE_DP * safeScale).coerceIn(72f, 156f)
        return (dp * safeDensity).roundToInt().coerceAtLeast(48)
    }

    fun clampPosition(
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        petWidth: Int,
        petHeight: Int,
        topInset: Int = 0,
        bottomInset: Int = 0,
        marginPx: Int = 0,
    ): Pair<Int, Int> {
        val minX = marginPx.coerceAtLeast(0)
        val maxX = (screenWidth - petWidth - marginPx).coerceAtLeast(minX)
        val minY = topInset.coerceAtLeast(0)
        val maxY = (screenHeight - petHeight - bottomInset).coerceAtLeast(minY)
        return x.coerceIn(minX, maxX) to y.coerceIn(minY, maxY)
    }

    fun snapX(
        x: Int,
        screenWidth: Int,
        petWidth: Int,
        marginPx: Int,
        snapToEdge: Boolean,
    ): Int {
        val minX = marginPx.coerceAtLeast(0)
        val maxX = (screenWidth - petWidth - marginPx).coerceAtLeast(minX)
        val clamped = x.coerceIn(minX, maxX)
        if (!snapToEdge) return clamped
        val center = clamped + petWidth / 2
        return if (center <= screenWidth / 2) minX else maxX
    }

    fun normalizePosition(
        x: Int,
        y: Int,
        screenWidth: Int,
        screenHeight: Int,
        petWidth: Int,
        petHeight: Int,
    ): Pair<Float, Float> {
        val spanX = (screenWidth - petWidth).coerceAtLeast(1)
        val spanY = (screenHeight - petHeight).coerceAtLeast(1)
        val normX = (x.toFloat() / spanX.toFloat()).coerceIn(MIN_NORM_X, MAX_NORM_X)
        val normY = (y.toFloat() / spanY.toFloat()).coerceIn(MIN_NORM_Y, MAX_NORM_Y)
        return normX to normY
    }

    fun denormalizePosition(
        normX: Float,
        normY: Float,
        screenWidth: Int,
        screenHeight: Int,
        petWidth: Int,
        petHeight: Int,
        topInset: Int = 0,
        bottomInset: Int = 0,
        marginPx: Int = 0,
    ): Pair<Int, Int> {
        val safeX = normX.takeIf { it.isFinite() }?.coerceIn(MIN_NORM_X, MAX_NORM_X) ?: 0.86f
        val safeY = normY.takeIf { it.isFinite() }?.coerceIn(MIN_NORM_Y, MAX_NORM_Y) ?: 0.62f
        val spanX = (screenWidth - petWidth).coerceAtLeast(0)
        val spanY = (screenHeight - petHeight).coerceAtLeast(0)
        val rawX = (safeX * spanX).roundToInt()
        val rawY = (safeY * spanY).roundToInt()
        return clampPosition(rawX, rawY, screenWidth, screenHeight, petWidth, petHeight, topInset, bottomInset, marginPx)
    }

    /** Guards async sprite/greeting callbacks against cross-assistant or stale-generation overwrite (#36). */
    fun shouldApplyAsyncResult(
        expectedOwner: String?,
        expectedGeneration: Long,
        currentOwner: String?,
        currentGeneration: Long,
    ): Boolean = expectedOwner != null &&
        expectedOwner == currentOwner &&
        expectedGeneration > 0L &&
        expectedGeneration == currentGeneration

    /** Reconciles persisted active state with actual live overlay attachment & permission (#36). */
    fun reconcileWithLiveWindow(
        persisted: FloatingPetConfig,
        liveAttachedOwner: String?,
        hasOverlayPermission: Boolean,
    ): FloatingPetConfig {
        val clean = sanitize(persisted)
        if (!clean.active) return clean
        val actuallyLive = hasOverlayPermission && liveAttachedOwner != null && liveAttachedOwner == clean.owner
        return if (actuallyLive) clean else clean.copy(active = false)
    }

    /** Only dock back persisted state on failed service dispatch when NO live overlay window is attached (#36). */
    fun shouldClearPersistedActiveWhenDispatchFails(liveAttachedOwner: String?): Boolean =
        liveAttachedOwner == null
}

internal class CharacterFloatingPetStore(private val file: File) {
    private val lock = Any()

    fun read(): FloatingPetConfig = synchronized(lock) {
        if (!file.exists()) return FloatingPetConfig()
        runCatching {
            FloatingPetPolicy.sanitize(json.decodeFromString<FloatingPetConfig>(file.readText(Charsets.UTF_8)))
        }.getOrDefault(FloatingPetConfig())
    }

    fun popOut(owner: String, assistantName: String, nowMs: Long = System.currentTimeMillis()): FloatingPetConfig =
        update { current ->
            require(CharacterRules.owner(owner)) { "floating_pet_invalid_owner" }
            current.copy(
                active = true,
                owner = owner,
                assistantName = assistantName.ifBlank { "伙伴" },
                updatedAt = nowMs,
            )
        }

    fun dockBack(nowMs: Long = System.currentTimeMillis()): FloatingPetConfig =
        update { current ->
            current.copy(active = false, updatedAt = nowMs)
        }

    fun updateAppearance(
        scale: Float? = null,
        alpha: Float? = null,
        snapToEdge: Boolean? = null,
        showGreetingBubbleOnTap: Boolean? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): FloatingPetConfig = update { current ->
        current.copy(
            scale = scale ?: current.scale,
            alpha = alpha ?: current.alpha,
            snapToEdge = snapToEdge ?: current.snapToEdge,
            showGreetingBubbleOnTap = showGreetingBubbleOnTap ?: current.showGreetingBubbleOnTap,
            updatedAt = nowMs,
        )
    }

    fun savePosition(normalizedX: Float, normalizedY: Float, nowMs: Long = System.currentTimeMillis()): FloatingPetConfig =
        update { current ->
            current.copy(
                normalizedX = normalizedX,
                normalizedY = normalizedY,
                updatedAt = nowMs,
            )
        }

    fun clearIfOwnerMissing(validOwners: Set<String>, nowMs: Long = System.currentTimeMillis()): FloatingPetConfig =
        update { current ->
            if (current.owner != null && current.owner !in validOwners) {
                current.copy(active = false, owner = null, assistantName = "", updatedAt = nowMs)
            } else {
                current
            }
        }

    private fun update(transform: (FloatingPetConfig) -> FloatingPetConfig): FloatingPetConfig = synchronized(lock) {
        val next = FloatingPetPolicy.sanitize(transform(read()))
        writeAtomically(next)
        next
    }

    private fun writeAtomically(config: FloatingPetConfig) {
        val parent = file.parentFile ?: error("floating_pet_storage")
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${file.name}.tmp.${UUID.randomUUID().toString().take(8)}")
        val bytes = json.encodeToString(config).toByteArray(Charsets.UTF_8)
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.flush()
            runCatching { out.fd.sync() }
        }
        if (!tmp.renameTo(file)) {
            if (file.exists() && file.delete() && tmp.renameTo(file)) return
            tmp.delete()
            error("floating_pet_storage_write_failed")
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun forContext(context: Context): CharacterFloatingPetStore {
            val dir = File(context.applicationContext.noBackupFilesDir.canonicalFile, "orbis-character-floating-pet")
            return CharacterFloatingPetStore(File(dir, "state.json"))
        }
    }
}

/** Process-wide live mirror of [CharacterFloatingPetStore] reconciled against real overlay attachment. */
internal object CharacterFloatingPetRuntime {
    private val mutableState = MutableStateFlow<FloatingPetConfig?>(null)
    val state: StateFlow<FloatingPetConfig?> = mutableState.asStateFlow()
    @Volatile
    private var liveAttachedOwner: String? = null

    fun markOverlayAttached(owner: String) {
        liveAttachedOwner = owner.takeIf(CharacterRules::owner)
    }

    fun markOverlayDetached(expectedOwner: String? = null) {
        if (expectedOwner == null || liveAttachedOwner == expectedOwner) {
            liveAttachedOwner = null
        }
    }

    fun currentLiveOwner(): String? = liveAttachedOwner

    fun current(context: Context): FloatingPetConfig {
        val cached = mutableState.value
        val hasOverlay = runCatching { android.provider.Settings.canDrawOverlays(context.applicationContext) }.getOrDefault(false)
        if (cached != null) {
            val reconciled = FloatingPetPolicy.reconcileWithLiveWindow(cached, liveAttachedOwner, hasOverlay)
            if (reconciled != cached) {
                mutableState.value = reconciled
                if (!reconciled.active) {
                    runCatching { CharacterFloatingPetStore.forContext(context).dockBack() }
                }
            }
            return reconciled
        }
        return reload(context)
    }

    fun reload(context: Context): FloatingPetConfig {
        val store = CharacterFloatingPetStore.forContext(context)
        val raw = store.read()
        val hasOverlay = runCatching { android.provider.Settings.canDrawOverlays(context.applicationContext) }.getOrDefault(false)
        val reconciled = FloatingPetPolicy.reconcileWithLiveWindow(raw, liveAttachedOwner, hasOverlay)
        val persisted = if (raw.active && !reconciled.active) {
            runCatching { store.dockBack() }.getOrDefault(reconciled)
        } else {
            reconciled
        }
        mutableState.value = persisted
        return persisted
    }

    fun publish(config: FloatingPetConfig) {
        mutableState.value = FloatingPetPolicy.sanitize(config)
    }

    fun isActiveFor(context: Context, owner: String): Boolean {
        val hasOverlay = runCatching { android.provider.Settings.canDrawOverlays(context.applicationContext) }.getOrDefault(false)
        if (!hasOverlay || liveAttachedOwner != owner) return false
        val cur = current(context)
        return cur.active && cur.owner == owner
    }
}
