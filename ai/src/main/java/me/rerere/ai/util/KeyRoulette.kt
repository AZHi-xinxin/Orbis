package me.rerere.ai.util

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.ApiKeyPoolMode
import me.rerere.ai.ui.StreamChunk
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

interface KeyRoulette {
    fun next(keys: String, providerId: String = ""): String

    /**
     * Ordered primary-to-backup key selection for [me.rerere.ai.provider.ApiKeyPoolMode.ORDERED_FAILOVER].
     * Always prefers the earliest key in user order that is neither in [excludedKeys] nor currently
     * cooling down. On the initial attempt ([excludedKeys] empty), if every key is cooling down,
     * falls back to the key whose cooldown expires soonest so the user is never permanently locked out.
     * On retry attempts ([excludedKeys] non-empty), returns null once no fresh non-cooling backup remains.
     */
    fun nextOrdered(
        keys: String,
        providerId: String = "",
        excludedKeys: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
    ): String? = OrderedKeyFailoverPool.select(keys, providerId, excludedKeys, nowMs)

    fun markQuotaCooldown(
        providerId: String,
        key: String,
        cooldownMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) = OrderedKeyFailoverPool.markCooldown(providerId, key, cooldownMs, nowMs)

    fun clearCooldowns(providerId: String) = OrderedKeyFailoverPool.clear(providerId)

    companion object {
        const val MAX_FAILOVER_ATTEMPTS = 4
        const val RATE_LIMIT_COOLDOWN_MS = 60_000L
        const val QUOTA_EXHAUSTED_COOLDOWN_MS = 300_000L

        fun default(): KeyRoulette = DefaultKeyRoulette()

        /**
         * LRU 轮询，仅将带安装私钥盐的 HMAC-SHA256 摘要持久化到 cacheDir/lru_key_roulette_v2.json，
         * 绝不落盘任何 API Key 原文，并自动擦除旧版明文缓存 lru_key_roulette.json。
         * 通过 providerId 区分同类型的多个 provider 实例，在 next() 调用时传入。
         */
        fun lru(context: Context): KeyRoulette {
            val app = context.applicationContext ?: context
            return LruKeyRoulette(
                cacheDir = app.cacheDir,
                noBackupDir = runCatching { app.noBackupFilesDir }.getOrNull(),
            )
        }

        /** 清理升级前旧版可能残留的明文 cacheDir/lru_key_roulette.json 文件。 */
        fun purgeLegacyPlaintextCache(context: Context) {
            val app = context.applicationContext ?: context
            purgeLegacyPlaintextCacheDir(app.cacheDir)
        }

        fun splitKeys(keys: String): List<String> = splitKey(keys)
    }
}

private val SPLIT_KEY_REGEX = "[\\s,]+".toRegex() // 空格换行和逗号

private fun splitKey(key: String): List<String> {
    return key
        .split(SPLIT_KEY_REGEX)
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinct()
}

private val EXPLICIT_QUOTA_CODES = setOf(
    "insufficient_quota",
    "insufficient_balance",
    "quota_exceeded",
    "rate_limit_exceeded",
    "resource_exhausted",
    "billing_hard_limit_reached",
)

private val EXHAUSTED_QUOTA_CODES = setOf(
    "insufficient_quota",
    "insufficient_balance",
    "quota_exceeded",
    "billing_hard_limit_reached",
)

private val CONFLICTING_NON_QUOTA_CODES = setOf(
    "stiller_gateway_error",
    "invalid_api_key",
    "authentication_error",
    "permission_error",
    "permission_denied",
    "unauthenticated",
    "unauthorized",
    "forbidden",
    "access_denied",
    "invalid_request_error",
    "bad_request",
    "not_found",
    "not_found_error",
    "server_error",
    "internal_error",
    "internal_server_error",
    "service_unavailable",
    "gateway_timeout",
    "context_length_exceeded",
    "model_not_found",
)

internal fun String?.isConflictingNonQuotaCodeOrStatus(): Boolean {
    val norm = this?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return false
    if (norm in CONFLICTING_NON_QUOTA_CODES) return true
    val numeric = norm.toIntOrNull()
    if (numeric != null && numeric in 400..599 && numeric != 402 && numeric != 429) return true
    return false
}

/**
 * Conservative classifier for multi-key failover (#45):
 * ONLY triggers on explicit HTTP 402 (Payment Required / Insufficient Balance) or HTTP 429 (Rate Limit / Quota),
 * or exact structured quota codes in an HTTP 200 / transport-status-less JSON or SSE error envelope.
 * Conflicting auth/client/server codes (e.g. 401/403/invalid_api_key/stiller_gateway_error) ALWAYS take
 * precedence and prevent failover.
 */
fun isKeyFailoverQuotaError(
    httpStatus: Int?,
    code: String? = null,
    errorType: String? = null,
    message: String? = null,
    isStGatewayResponse: Boolean = false,
): Boolean {
    if (isStGatewayResponse) return false
    if (errorType.equals("stiller_gateway_error", ignoreCase = true)) return false
    if (code.isConflictingNonQuotaCodeOrStatus() || errorType.isConflictingNonQuotaCodeOrStatus()) return false
    if (httpStatus != null && httpStatus != 200) {
        return httpStatus == 402 || httpStatus == 429
    }
    val normCode = code?.trim()?.lowercase()
    val normType = errorType?.trim()?.lowercase()
    if (normCode in EXPLICIT_QUOTA_CODES || normType in EXPLICIT_QUOTA_CODES) return true
    return false
}

/**
 * Convenience overload for caught provider exceptions (e.g. [HttpException]).
 */
fun Throwable.isKeyFailoverQuotaFailure(): Boolean {
    val http = this as? HttpException ?: return false
    if (http.blocksKeyFailover) return false
    return isKeyFailoverQuotaError(
        httpStatus = http.httpStatus,
        code = http.code,
        errorType = http.errorType,
        message = http.message,
        isStGatewayResponse = http.isStGatewayResponse,
    )
}

fun resolveKeyFailoverCooldownMs(
    httpStatus: Int?,
    code: String? = null,
    message: String? = null,
    retryAfterSeconds: Long? = null,
    errorType: String? = null,
): Long {
    if (retryAfterSeconds != null && retryAfterSeconds in 1L..600L) {
        return retryAfterSeconds * 1000L
    }
    val normCode = code?.trim()?.lowercase().orEmpty()
    val normType = errorType?.trim()?.lowercase().orEmpty()
    val normMsg = message?.lowercase().orEmpty()
    val looksExhausted = httpStatus == 402 ||
        normCode in EXHAUSTED_QUOTA_CODES ||
        normType in EXHAUSTED_QUOTA_CODES ||
        normMsg.contains("insufficient_quota") ||
        normMsg.contains("insufficient balance") ||
        normMsg.contains("余额不足")
    return if (looksExhausted) KeyRoulette.QUOTA_EXHAUSTED_COOLDOWN_MS else KeyRoulette.RATE_LIMIT_COOLDOWN_MS
}

fun Throwable.resolveKeyFailoverCooldownMs(retryAfterSeconds: Long? = null): Long {
    val http = this as? HttpException
    return resolveKeyFailoverCooldownMs(
        httpStatus = http?.httpStatus,
        code = http?.code,
        message = http?.message ?: message,
        retryAfterSeconds = retryAfterSeconds ?: http?.retryAfterSeconds,
        errorType = http?.errorType,
    )
}

/**
 * Executes a non-streaming provider call with optional ordered primary-to-backup failover (#45).
 * Only switches keys on explicit 402/429 or structured quota failures, capped at [KeyRoulette.MAX_FAILOVER_ATTEMPTS].
 * When [keyPoolMode] is [ApiKeyPoolMode.ORDERED_FAILOVER] and [allowFailover] is false (e.g. known ST
 * gateway), pins [pinnedKey] (or primary key) without rotating via [KeyRoulette.next].
 */
internal suspend fun <T> executeWithOrderedKeyFailover(
    keyPoolMode: ApiKeyPoolMode,
    apiKeys: String,
    providerId: String,
    keyRoulette: KeyRoulette,
    allowFailover: Boolean = true,
    pinnedKey: String? = null,
    nowProvider: () -> Long = System::currentTimeMillis,
    shouldSuppressFailover: suspend (selectedKey: String, error: Throwable) -> Boolean = { _, _ -> false },
    attempt: suspend (selectedKey: String) -> T,
): T {
    if (keyPoolMode != ApiKeyPoolMode.ORDERED_FAILOVER) {
        return attempt(keyRoulette.next(apiKeys, providerId))
    }
    if (!allowFailover) {
        val pinned = pinnedKey ?: KeyRoulette.splitKeys(apiKeys).firstOrNull() ?: apiKeys.trim()
        return attempt(pinned)
    }
    if (KeyRoulette.splitKeys(apiKeys).size <= 1) {
        val single = keyRoulette.nextOrdered(apiKeys, providerId, nowMs = nowProvider())
            ?: keyRoulette.next(apiKeys, providerId)
        return attempt(single)
    }
    val tried = LinkedHashSet<String>()
    var lastError: Throwable? = null
    repeat(KeyRoulette.MAX_FAILOVER_ATTEMPTS) {
        val nowMs = nowProvider()
        val key = keyRoulette.nextOrdered(apiKeys, providerId, excludedKeys = tried, nowMs = nowMs)
            ?: throw (lastError ?: IllegalStateException("No available API key"))
        tried.add(key)
        try {
            return attempt(key)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            if (!error.isKeyFailoverQuotaFailure()) throw error
            if (shouldSuppressFailover(key, error)) throw error
            keyRoulette.markQuotaCooldown(
                providerId = providerId,
                key = key,
                cooldownMs = error.resolveKeyFailoverCooldownMs(),
                nowMs = nowProvider(),
            )
            lastError = error
        }
    }
    throw (lastError ?: IllegalStateException("All API keys exhausted"))
}

/**
 * Streams a provider call with optional ordered primary-to-backup failover (#45).
 * Strictly pre-first-chunk only: once any [StreamChunk] has been emitted downstream, errors are
 * rethrown immediately without retrying or switching keys.
 */
internal fun streamWithOrderedKeyFailover(
    keyPoolMode: ApiKeyPoolMode,
    apiKeys: String,
    providerId: String,
    keyRoulette: KeyRoulette,
    allowFailover: Boolean = true,
    pinnedKey: String? = null,
    nowProvider: () -> Long = System::currentTimeMillis,
    shouldSuppressFailover: suspend (selectedKey: String, error: Throwable) -> Boolean = { _, _ -> false },
    attempt: (selectedKey: String) -> Flow<StreamChunk>,
): Flow<StreamChunk> {
    if (keyPoolMode != ApiKeyPoolMode.ORDERED_FAILOVER) {
        return attempt(keyRoulette.next(apiKeys, providerId))
    }
    if (!allowFailover) {
        val pinned = pinnedKey ?: KeyRoulette.splitKeys(apiKeys).firstOrNull() ?: apiKeys.trim()
        return attempt(pinned)
    }
    if (KeyRoulette.splitKeys(apiKeys).size <= 1) {
        val single = keyRoulette.nextOrdered(apiKeys, providerId, nowMs = nowProvider())
            ?: keyRoulette.next(apiKeys, providerId)
        return attempt(single)
    }
    return flow {
        val tried = LinkedHashSet<String>()
        var lastError: Throwable? = null
        var attempts = 0
        while (attempts < KeyRoulette.MAX_FAILOVER_ATTEMPTS) {
            val nowMs = nowProvider()
            val key = keyRoulette.nextOrdered(apiKeys, providerId, excludedKeys = tried, nowMs = nowMs) ?: break
            tried.add(key)
            attempts++
            var emittedAnyChunk = false
            try {
                attempt(key).collect { chunk ->
                    emittedAnyChunk = true
                    emit(chunk)
                }
                return@flow
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (emittedAnyChunk || !error.isKeyFailoverQuotaFailure()) throw error
                if (shouldSuppressFailover(key, error)) throw error
                keyRoulette.markQuotaCooldown(
                    providerId = providerId,
                    key = key,
                    cooldownMs = error.resolveKeyFailoverCooldownMs(),
                    nowMs = nowProvider(),
                )
                lastError = error
            }
        }
        throw (lastError ?: IllegalStateException("No available API key"))
    }
}

/**
 * Process-local cooldown registry keyed by (providerId, sha256(apiKey)) so raw API keys are never persisted
 * or echoed in diagnostics.
 */
object OrderedKeyFailoverPool {
    private val cooldowns = ConcurrentHashMap<String, ConcurrentHashMap<String, Long>>()

    private fun keyDigest(key: String): String =
        MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    fun select(
        keys: String,
        providerId: String,
        excludedKeys: Set<String> = emptySet(),
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        val ordered = splitKey(keys)
        if (ordered.isEmpty()) return if (excludedKeys.isEmpty()) keys else null
        val candidates = ordered.filterNot { it in excludedKeys }
        if (candidates.isEmpty()) return null
        val providerMap = cooldowns[providerId]
        if (providerMap != null) {
            providerMap.entries.removeIf { (_, until) -> until <= nowMs }
        }
        val ready = candidates.firstOrNull { key ->
            val until = providerMap?.get(keyDigest(key)) ?: 0L
            until <= nowMs
        }
        if (ready != null) return ready
        // If this is a retry within the same turn, stop once all non-cooling backups are exhausted.
        if (excludedKeys.isNotEmpty()) return null
        // First attempt of a new turn with every key cooling down: try whichever expires soonest.
        return candidates.minByOrNull { key -> providerMap?.get(keyDigest(key)) ?: 0L }
    }

    fun markCooldown(
        providerId: String,
        key: String,
        cooldownMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (key.isBlank() || cooldownMs <= 0L) return
        val providerMap = cooldowns.computeIfAbsent(providerId) { ConcurrentHashMap() }
        val targetUntil = nowMs + cooldownMs.coerceAtMost(30 * 60_000L)
        val digest = keyDigest(key)
        providerMap.merge(digest, targetUntil) { old, next -> maxOf(old, next) }
        // Opportunistic prune so map stays bounded
        if (providerMap.size > 64) {
            providerMap.entries.removeIf { (_, until) -> until <= nowMs }
        }
    }

    fun isCoolingDown(providerId: String, key: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val until = cooldowns[providerId]?.get(keyDigest(key)) ?: return false
        return until > nowMs
    }

    fun clear(providerId: String) {
        cooldowns.remove(providerId)
    }

    fun clearAll() {
        cooldowns.clear()
    }
}

private class DefaultKeyRoulette : KeyRoulette {
    override fun next(keys: String, providerId: String): String {
        val keyList = splitKey(keys)
        return if (keyList.isNotEmpty()) {
            keyList.random()
        } else {
            keys
        }
    }
}

private const val LEGACY_PLAINTEXT_LRU_CACHE_FILE = "lru_key_roulette.json"
private const val HASHED_LRU_CACHE_FILE = "lru_key_roulette_v2.json"
private const val LRU_SALT_FILE = "lru_key_roulette_v2.salt"
private const val EXPIRE_DURATION_MS = 24 * 60 * 60 * 1000L // 1 天

// 全局文件锁，防止多个 provider 实例并发读写同一文件
private object LruFileLock

// 文件结构: Map<providerId, Map<hmacSha256Hex, lastUsedTimestamp>>
private typealias LruCache = Map<String, Map<String, Long>>

internal fun purgeLegacyPlaintextCacheDir(cacheDir: File?) {
    if (cacheDir == null) return
    synchronized(LruFileLock) {
        val legacy = File(cacheDir, LEGACY_PLAINTEXT_LRU_CACHE_FILE)
        if (!legacy.exists()) return
        val path = legacy.toPath()
        if (Files.isSymbolicLink(path) || !legacy.isFile) {
            runCatching { legacy.delete() }
            return
        }
        runCatching {
            val length = legacy.length().coerceIn(0L, 4L * 1024 * 1024)
            if (length > 0L) {
                FileOutputStream(legacy, false).use { out ->
                    val zeros = ByteArray(minOf(length, 8192L).toInt())
                    var remaining = length
                    while (remaining > 0L) {
                        val chunk = minOf(remaining, zeros.size.toLong()).toInt()
                        out.write(zeros, 0, chunk)
                        remaining -= chunk
                    }
                    out.fd.sync()
                }
            }
        }
        runCatching { legacy.delete() }
    }
}

internal fun createLruKeyRouletteForDirectories(
    cacheDir: File,
    noBackupDir: File?,
    nowProvider: () -> Long = System::currentTimeMillis,
): KeyRoulette = LruKeyRoulette(cacheDir, noBackupDir, nowProvider)

private class LruKeyRoulette(
    private val cacheDir: File,
    private val noBackupDir: File?,
    private val nowProvider: () -> Long = System::currentTimeMillis,
) : KeyRoulette {

    private val processSalt: ByteArray by lazy {
        ByteArray(32).also { SecureRandom().nextBytes(it) }
    }
    private val memoryOnlyCache = mutableMapOf<String, MutableMap<String, Long>>()

    init {
        purgeLegacyPlaintextCacheDir(cacheDir)
    }

    override fun next(keys: String, providerId: String): String {
        val keyList = splitKey(keys)
        if (keyList.isEmpty()) return keys

        synchronized(LruFileLock) {
            purgeLegacyPlaintextCacheDir(cacheDir)
            val now = nowProvider()
            val persistentSalt = loadOrCreatePersistentSalt()
            val salt = persistentSalt ?: processSalt
            val keyByDigest = linkedMapOf<String, String>()
            val digestOrder = ArrayList<String>(keyList.size)
            for (k in keyList) {
                val digest = hmacKeyDigest(salt, providerId, k)
                if (digest !in keyByDigest) {
                    keyByDigest[digest] = k
                    digestOrder += digest
                }
            }

            if (persistentSalt == null) {
                val providerCache = memoryOnlyCache.getOrPut(providerId) { mutableMapOf() }
                providerCache.entries.removeIf { (digest, lastUsed) ->
                    digest !in keyByDigest || now - lastUsed >= EXPIRE_DURATION_MS
                }
                val selectedDigest = digestOrder.firstOrNull { it !in providerCache }
                    ?: providerCache.minByOrNull { it.value }!!.key
                providerCache[selectedDigest] = now
                memoryOnlyCache.entries.removeIf { (id, cache) ->
                    id != providerId && cache.values.all { now - it >= EXPIRE_DURATION_MS }
                }
                return keyByDigest.getValue(selectedDigest)
            }

            val diskCache = loadCache()
            val allCache = diskCache.mapValues { (_, v) -> v.toMutableMap() }.toMutableMap()
            // Merge in-memory fallback entries (e.g. from prior cache write failures) so rotation never stalls on key 0.
            memoryOnlyCache.forEach { (id, memEntries) ->
                val target = allCache.getOrPut(id) { mutableMapOf() }
                memEntries.forEach { (digest, ts) ->
                    val prev = target[digest]
                    if (prev == null || ts > prev) target[digest] = ts
                }
            }

            // 取本 provider 的记录，过滤掉已过期条目和不在当前 key 列表中的条目
            val providerCache = (allCache[providerId] ?: mutableMapOf())
                .filter { (digest, lastUsed) -> digest in keyByDigest && now - lastUsed < EXPIRE_DURATION_MS }
                .toMutableMap()

            // 优先选从未使用的 key，否则选最久未使用的
            val selectedDigest = digestOrder.firstOrNull { it !in providerCache }
                ?: providerCache.minByOrNull { it.value }!!.key

            providerCache[selectedDigest] = now
            allCache[providerId] = providerCache

            // 清理整个 provider 条目均已过期的记录
            allCache.entries.removeIf { (id, cache) ->
                id != providerId && cache.values.all { now - it >= EXPIRE_DURATION_MS }
            }

            memoryOnlyCache[providerId] = providerCache.toMutableMap()
            memoryOnlyCache.entries.removeIf { (id, cache) ->
                id != providerId && cache.values.all { now - it >= EXPIRE_DURATION_MS }
            }
            if (saveCache(allCache)) {
                memoryOnlyCache.clear()
            }
            return keyByDigest.getValue(selectedDigest)
        }
    }

    private fun loadOrCreatePersistentSalt(): ByteArray? {
        val dir = noBackupDir ?: return null
        return runCatching {
            if (!dir.exists()) dir.mkdirs()
            if (!dir.isDirectory) return@runCatching null
            val saltFile = File(dir, LRU_SALT_FILE)
            if (saltFile.isFile && !Files.isSymbolicLink(saltFile.toPath())) {
                val decoded = decodeHexSalt(saltFile.readText(Charsets.UTF_8).trim())
                if (decoded != null) return@runCatching decoded
            }
            val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
            val hex = fresh.joinToString("") { "%02x".format(it) }
            val tmp = File(dir, "$LRU_SALT_FILE.tmp")
            try {
                FileOutputStream(tmp, false).use { out ->
                    out.write(hex.toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                tmp.setReadable(false, false)
                tmp.setReadable(true, true)
                tmp.setWritable(false, false)
                tmp.setWritable(true, true)
                runCatching {
                    Files.move(tmp.toPath(), saltFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                }.getOrElse {
                    Files.move(tmp.toPath(), saltFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                saltFile.setReadable(false, false)
                saltFile.setReadable(true, true)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
            fresh
        }.getOrNull()
    }

    private fun decodeHexSalt(text: String): ByteArray? {
        if (text.length != 64 || text.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        val out = ByteArray(32)
        for (i in 0 until 32) {
            out[i] = text.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun hmacKeyDigest(salt: ByteArray, providerId: String, key: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        mac.update("orbis-lru-key-v2:".toByteArray(Charsets.UTF_8))
        mac.update(providerId.toByteArray(Charsets.UTF_8))
        mac.update(0)
        val raw = mac.doFinal(key.toByteArray(Charsets.UTF_8))
        return raw.joinToString("") { "%02x".format(it) }
    }

    private fun loadCache(): LruCache {
        return try {
            val file = File(cacheDir, HASHED_LRU_CACHE_FILE)
            if (!file.isFile || Files.isSymbolicLink(file.toPath())) return emptyMap()
            val decoded = Json.decodeFromString<LruCache>(file.readText(Charsets.UTF_8))
            // Only keep well-formed 64-char hex digest keys; ignore any malformed or legacy entries.
            decoded.mapValues { (_, entries) ->
                entries.filterKeys { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun saveCache(cache: LruCache): Boolean {
        return try {
            if (!cacheDir.exists()) cacheDir.mkdirs()
            if (!cacheDir.isDirectory) return false
            val target = File(cacheDir, HASHED_LRU_CACHE_FILE)
            val tmp = File(cacheDir, "$HASHED_LRU_CACHE_FILE.tmp")
            try {
                FileOutputStream(tmp, false).use { out ->
                    out.write(Json.encodeToString(cache).toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                runCatching {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                }.getOrElse {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                true
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        } catch (_: Exception) {
            false
        }
    }
}
