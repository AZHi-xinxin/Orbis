package me.rerere.rikkahub.data.orbis.integration

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.orbis.cloudtools.cloudReadBounded

/** Non-secret UI state for opt-in single-star summary access. Default is always OFF. */
data class OrbisAtlasSummaryState(
    val loaded: Boolean = false,
    val busy: Boolean = false,
    val enabled: Boolean = false,
    val stored: Boolean = false,
    val unreadable: Boolean = false,
    val error: String? = null,
    val generation: Long = 0,
)

/** Not a data class: never expose the bearer token in toString, logs, or saved state. */
internal class OrbisAtlasSummaryBinding(
    val root: String,
    val deviceId: String,
    val token: String,
    val revision: Long,
) {
    fun aad(): ByteArray =
        "$ATLAS_SUMMARY_KEY_ALIAS\n$root\n$deviceId\n$token".toByteArray(Charsets.UTF_8)

    fun sameGrantAs(other: OrbisAtlasSummaryBinding?): Boolean =
        other != null && root == other.root && deviceId == other.deviceId &&
            token == other.token && revision == other.revision

    override fun toString(): String = "OrbisAtlasSummaryBinding(private)"
}

internal sealed interface OrbisAtlasSummaryLookupResult {
    data class Loaded(val line: String?) : OrbisAtlasSummaryLookupResult
    data class AuthInvalid(val reason: String, val message: String) : OrbisAtlasSummaryLookupResult
    data object Unavailable : OrbisAtlasSummaryLookupResult
}

internal interface OrbisAtlasSummaryPersistence {
    suspend fun hasStored(): Boolean
    suspend fun read(aad: ByteArray): String?
    suspend fun write(aad: ByteArray, value: String)
    suspend fun clear()
}

private const val ATLAS_SUMMARY_KEY_ALIAS = "orbis_integration_st-atlas-summary_v1"

internal class AndroidOrbisAtlasSummaryPersistence(context: Context) : OrbisAtlasSummaryPersistence {
    private val file = AtomicFile(File(context.noBackupFilesDir, "orbis-integration-st-atlas-summary.bin"))

    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun key(create: Boolean): SecretKey {
        val store = keyStore()
        (store.getKey(ATLAS_SUMMARY_KEY_ALIAS, null) as? SecretKey)?.let { return it }
        check(create)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    ATLAS_SUMMARY_KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
        }.generateKey()
    }

    override suspend fun hasStored(): Boolean = withContext(Dispatchers.IO) {
        file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()
    }

    override suspend fun read(aad: ByteArray): String? = withContext(Dispatchers.IO) {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return@withContext null
        val bytes = file.openRead().use { it.cloudReadBounded(4096) }
        try {
            require(bytes.size >= 29 && bytes[0] == 1.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
            cipher.updateAAD(aad)
            val plain = cipher.doFinal(bytes.copyOfRange(13, bytes.size))
            try {
                Charsets.US_ASCII.newDecoder().decode(java.nio.ByteBuffer.wrap(plain)).toString()
            } finally {
                plain.fill(0)
            }
        } finally {
            bytes.fill(0)
        }
    }

    override suspend fun write(aad: ByteArray, value: String) = withContext(Dispatchers.IO) {
        val plain = value.toByteArray(Charsets.US_ASCII)
        require(plain.size == 64)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        cipher.updateAAD(aad)
        val iv = cipher.iv
        require(iv.size == 12)
        val sealed = try {
            byteArrayOf(1) + iv + cipher.doFinal(plain)
        } finally {
            plain.fill(0)
        }
        val output = file.startWrite()
        try {
            output.write(sealed)
            output.fd.sync()
            file.finishWrite(output)
            val stored = file.openRead().use { it.cloudReadBounded(4096) }
            try {
                check(stored.contentEquals(sealed)) { "encrypted_summary_write_failed" }
            } finally {
                stored.fill(0)
            }
        } catch (error: Throwable) {
            file.failWrite(output)
            throw error
        } finally {
            sealed.fill(0)
        }
    }

    override suspend fun clear() = withContext(Dispatchers.IO) {
        file.delete()
        val base = file.baseFile
        check(!base.exists() && !File(base.path + ".bak").exists() && !File(base.path + ".new").exists())
        val store = keyStore()
        if (store.containsAlias(ATLAS_SUMMARY_KEY_ALIAS)) {
            store.deleteEntry(ATLAS_SUMMARY_KEY_ALIAS)
        }
    }
}

/**
 * Opt-in, device-bound summary proof store.
 * Construction and reload are strictly local; network calls happen only on explicit user opt-in
 * or an active foreground star selection when already enabled.
 */
class OrbisAtlasSummaryStore internal constructor(
    private val persistence: OrbisAtlasSummaryPersistence,
    private val transport: AtlasSummaryTransport,
    private val bindingProvider: suspend () -> OrbisAtlasSummaryBinding?,
    scope: CoroutineScope,
) {
    private val mutex = Mutex()
    private val mutableState = MutableStateFlow(OrbisAtlasSummaryState())
    val state = mutableState.asStateFlow()
    private var cachedProof: String? = null
    private var cachedBinding: OrbisAtlasSummaryBinding? = null

    init {
        scope.launch { reload() }
    }

    suspend fun reload() {
        val binding = bindingProvider()
        mutex.withLock { loadLocked(clearError = true, binding = binding) }
    }

    suspend fun clearError() = mutex.withLock {
        if (state.value.error != null) {
            mutableState.value = state.value.copy(error = null)
        }
    }

    /** Explicit human opt-in using an already configured enabled single-key ST provider. */
    suspend fun enableWithProvider(
        providerId: String,
        providers: () -> List<ProviderSetting>,
    ): Boolean {
        val source = try {
            atlasBootstrapSource(providers().singleOrNull { it.id.toString() == providerId })
        } catch (_: Exception) {
            publishError(OrbisAtlasSummaryException("invalid_key").message)
            return false
        }
        val currentBinding = bindingProvider()
        if (currentBinding == null || currentBinding.root != source.root) {
            publishError(OrbisAtlasSummaryException("grant_changed").message)
            return false
        }
        return enableInternal(
            gatewayKey = source.key,
            verifySourceStillValid = {
                val latest = runCatching {
                    atlasBootstrapSource(providers().singleOrNull { it.id.toString() == providerId })
                }.getOrNull()
                latest != null && latest.fingerprint == source.fingerprint
            },
        )
    }

    /** Explicit human opt-in using a manually pasted gateway key (never persisted). */
    suspend fun enableWithKey(gatewayKey: String): Boolean = enableInternal(
        gatewayKey = gatewayKey,
        verifySourceStillValid = { true },
    )

    private suspend fun enableInternal(
        gatewayKey: String,
        verifySourceStillValid: () -> Boolean,
    ): Boolean {
        val initialBinding = bindingProvider()
        val (binding, startGen) = mutex.withLock {
            if (!state.value.loaded) loadLocked(clearError = true, binding = initialBinding)
            if (initialBinding == null || !isAtlasDeviceToken(initialBinding.token)) {
                mutableState.value = state.value.copy(
                    busy = false,
                    error = OrbisAtlasSummaryException(if (initialBinding == null) "grant_changed" else "invalid_token").message,
                )
                return false
            }
            mutableState.value = state.value.copy(busy = true, error = null)
            initialBinding to state.value.generation
        }
        val proof = try {
            transport.authorizeSummary(binding.root, binding.token, gatewayKey)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                val refreshed = runCatching { bindingProvider() }.getOrNull()
                mutex.withLock { loadLocked(clearError = false, binding = refreshed) }
            }
            throw cancelled
        } catch (failure: OrbisAtlasSummaryException) {
            mutex.withLock {
                mutableState.value = state.value.copy(busy = false, error = failure.message)
            }
            return false
        } catch (_: Exception) {
            mutex.withLock {
                mutableState.value = state.value.copy(
                    busy = false,
                    error = OrbisAtlasSummaryException("unavailable").message,
                )
            }
            return false
        }

        return withContext(NonCancellable) {
            val latest = runCatching { bindingProvider() }.getOrNull()
            mutex.withLock {
                try {
                    if (state.value.generation != startGen || !binding.sameGrantAs(latest) || !verifySourceStillValid()) {
                        mutableState.value = state.value.copy(
                            busy = false,
                            error = OrbisAtlasSummaryException("grant_changed").message,
                        )
                        return@withLock false
                    }
                    val aad = binding.aad()
                    persistence.write(aad, proof)
                    val verified = persistence.read(aad)
                    check(verified == proof && ATLAS_HEX64_REGEX.matches(verified))
                    cachedProof = proof
                    cachedBinding = binding
                    mutableState.value = OrbisAtlasSummaryState(
                        loaded = true,
                        busy = false,
                        enabled = true,
                        stored = true,
                        unreadable = false,
                        error = null,
                        generation = state.value.generation + 1,
                    )
                    true
                } catch (_: Exception) {
                    cachedProof = null
                    cachedBinding = null
                    mutableState.value = state.value.copy(
                        busy = false,
                        enabled = false,
                        error = OrbisAtlasSummaryException("storage").message,
                        generation = state.value.generation + 1,
                    )
                    false
                }
            }
        }
    }

    /** Explicit human disable: erases encrypted summary proof and KeyStore alias locally. */
    suspend fun disable(): Boolean = withContext(NonCancellable) {
        mutex.withLock {
            mutableState.value = state.value.copy(busy = true, error = null)
            try {
                persistence.clear()
                cachedProof = null
                cachedBinding = null
                mutableState.value = OrbisAtlasSummaryState(
                    loaded = true,
                    busy = false,
                    enabled = false,
                    stored = false,
                    unreadable = false,
                    error = null,
                    generation = state.value.generation + 1,
                )
                true
            } catch (_: Exception) {
                cachedProof = null
                cachedBinding = null
                mutableState.value = state.value.copy(
                    busy = false,
                    enabled = false,
                    error = OrbisAtlasSummaryException("storage").message,
                    generation = state.value.generation + 1,
                )
                false
            }
        }
    }

    /** Called when device grant starts new registration, revokes, forgets, or changes manually. */
    internal suspend fun clearOnGrantChange() = withContext(NonCancellable) {
        mutex.withLock {
            cachedProof = null
            cachedBinding = null
            val cleared = runCatching { persistence.clear() }.isSuccess
            mutableState.value = OrbisAtlasSummaryState(
                loaded = true,
                busy = false,
                enabled = false,
                stored = !cleared,
                unreadable = !cleared,
                error = if (cleared) null else OrbisAtlasSummaryException("storage").message,
                generation = state.value.generation + 1,
            )
        }
    }

    internal suspend fun fetchSummary(
        expectedRevision: Long,
        starId: String,
    ): OrbisAtlasSummaryLookupResult {
        if (!ATLAS_HEX64_REGEX.matches(starId) || starId == ATLAS_SUMMARY_PROBE_ID) {
            return OrbisAtlasSummaryLookupResult.Unavailable
        }
        val initialBinding = bindingProvider()
        val (binding, proof, gen) = mutex.withLock {
            if (!state.value.loaded) loadLocked(clearError = true, binding = initialBinding)
            if (initialBinding == null || initialBinding.revision != expectedRevision || !isAtlasDeviceToken(initialBinding.token)) {
                return OrbisAtlasSummaryLookupResult.AuthInvalid(
                    "grant_changed",
                    OrbisAtlasSummaryException("grant_changed").message.orEmpty(),
                )
            }
            if (!state.value.enabled || state.value.unreadable) {
                return OrbisAtlasSummaryLookupResult.AuthInvalid(
                    "unauthorized",
                    OrbisAtlasSummaryException("unauthorized").message.orEmpty(),
                )
            }
            val resolvedProof = if (cachedProof != null && initialBinding.sameGrantAs(cachedBinding)) {
                cachedProof
            } else {
                try {
                    persistence.read(initialBinding.aad())?.takeIf { ATLAS_HEX64_REGEX.matches(it) }
                } catch (_: Exception) {
                    cachedProof = null
                    cachedBinding = null
                    mutableState.value = state.value.copy(
                        enabled = false,
                        stored = true,
                        unreadable = true,
                        error = "本机摘要凭据暂时无法读取，请关闭后重新开启。",
                        generation = state.value.generation + 1,
                    )
                    null
                }
            }
            if (resolvedProof == null) {
                return OrbisAtlasSummaryLookupResult.AuthInvalid(
                    "unauthorized",
                    OrbisAtlasSummaryException("unauthorized").message.orEmpty(),
                )
            }
            cachedProof = resolvedProof
            cachedBinding = initialBinding
            Triple(initialBinding, resolvedProof, state.value.generation)
        }

        return try {
            val line = transport.loadSummary(binding.root, binding.token, proof, starId)
            val latest = bindingProvider()
            val stillValid = mutex.withLock {
                state.value.enabled && state.value.generation == gen && binding.sameGrantAs(latest)
            }
            if (!stillValid) OrbisAtlasSummaryLookupResult.Unavailable
            else OrbisAtlasSummaryLookupResult.Loaded(line)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: OrbisAtlasSummaryException) {
            when (failure.reason) {
                "unauthorized", "unsupported" -> {
                    mutex.withLock {
                        if (state.value.generation == gen) {
                            mutableState.value = state.value.copy(error = failure.message)
                        }
                    }
                    OrbisAtlasSummaryLookupResult.AuthInvalid(failure.reason, failure.message.orEmpty())
                }
                else -> OrbisAtlasSummaryLookupResult.Unavailable
            }
        } catch (_: Exception) {
            OrbisAtlasSummaryLookupResult.Unavailable
        }
    }

    /**
     * Optional snapshot-scoped orbital events (`GET /v1/st/atlas/orbit`).
     * Older ST gateways without `/orbit` return null cleanly; never disrupts normal map or summaries.
     */
    internal suspend fun fetchOrbit(
        expectedRevision: Long,
        starIds: List<String>,
    ): String? {
        val initialBinding = bindingProvider()
        val (binding, proof, gen) = mutex.withLock {
            if (!state.value.loaded) loadLocked(clearError = true, binding = initialBinding)
            if (initialBinding == null || initialBinding.revision != expectedRevision || !isAtlasDeviceToken(initialBinding.token)) {
                return null
            }
            if (!state.value.enabled || state.value.unreadable) {
                return null
            }
            val resolvedProof = if (cachedProof != null && initialBinding.sameGrantAs(cachedBinding)) {
                cachedProof
            } else {
                runCatching { persistence.read(initialBinding.aad())?.takeIf { ATLAS_HEX64_REGEX.matches(it) } }.getOrNull()
            } ?: return null
            cachedProof = resolvedProof
            cachedBinding = initialBinding
            Triple(initialBinding, resolvedProof, state.value.generation)
        }
        return try {
            val payload = transport.loadOrbit(binding.root, binding.token, proof, starIds) ?: return null
            val latest = bindingProvider()
            val stillValid = mutex.withLock {
                state.value.enabled && state.value.generation == gen && binding.sameGrantAs(latest)
            }
            if (stillValid) payload else null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun publishError(message: String?) = mutex.withLock {
        mutableState.value = state.value.copy(busy = false, error = message)
    }

    private suspend fun loadLocked(clearError: Boolean, binding: OrbisAtlasSummaryBinding?) {
        val nextGeneration = state.value.generation + 1
        try {
            val stored = persistence.hasStored()
            if (!stored) {
                cachedProof = null
                cachedBinding = null
                mutableState.value = OrbisAtlasSummaryState(
                    loaded = true,
                    busy = false,
                    enabled = false,
                    stored = false,
                    unreadable = false,
                    error = if (clearError) null else state.value.error,
                    generation = nextGeneration,
                )
                return
            }
            if (binding == null || !isAtlasDeviceToken(binding.token)) {
                cachedProof = null
                cachedBinding = null
                mutableState.value = OrbisAtlasSummaryState(
                    loaded = true,
                    busy = false,
                    enabled = false,
                    stored = true,
                    unreadable = false,
                    error = if (clearError) null else state.value.error,
                    generation = nextGeneration,
                )
                return
            }
            val proof = persistence.read(binding.aad())
            if (proof == null || !ATLAS_HEX64_REGEX.matches(proof)) {
                cachedProof = null
                cachedBinding = null
                mutableState.value = OrbisAtlasSummaryState(
                    loaded = true,
                    busy = false,
                    enabled = false,
                    stored = true,
                    unreadable = true,
                    error = "本机摘要凭据已失效，请关闭后重新开启。",
                    generation = nextGeneration,
                )
                return
            }
            cachedProof = proof
            cachedBinding = binding
            mutableState.value = OrbisAtlasSummaryState(
                loaded = true,
                busy = false,
                enabled = true,
                stored = true,
                unreadable = false,
                error = if (clearError) null else state.value.error,
                generation = nextGeneration,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            cachedProof = null
            cachedBinding = null
            mutableState.value = OrbisAtlasSummaryState(
                loaded = true,
                busy = false,
                enabled = false,
                stored = true,
                unreadable = true,
                error = "本机摘要凭据无法读取或与当前授权不匹配，请关闭后重新开启。",
                generation = nextGeneration,
            )
        }
    }
}
