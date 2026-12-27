package me.rerere.rikkahub.data.orbis

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.UUID

@Serializable
data class OrbisInstalledGame(
    val id: String, val title: String, val description: String, val html: String,
    val sha256: String, val createdAt: Long, val updatedAt: Long,
    val authorId: String, val authorName: String,
)

@Serializable
data class OrbisMiniGameSession(
    val id: String, val gameId: String, val gameTitle: String, val gameSha256: String,
    val startedAt: Long, val finishedAt: Long? = null, val result: String? = null,
    val moveCount: Int? = null,
    val score: Long? = null, val maxTile: Int? = null, val scoringVersion: String? = null,
    val checkpoint: String? = null, val checkpointRevision: Long = 0,
    val dmCallsUsed: Int = 0,
)

@Serializable
data class OrbisMiniGameState(
    val version: Int = 1,
    val games: List<OrbisInstalledGame> = emptyList(),
    val sessions: List<OrbisMiniGameSession> = emptyList(),
)

data class OrbisDeletedGameSummary(
    val game: OrbisInstalledGame,
    val removedFinishedSessions: Int,
    val removedUnfinishedSessions: Int,
)

/** Source stays app-private. Installing does not execute HTML or grant network/native capabilities. */
class OrbisMiniGameRepository(
    private val storage: OrbisGameStorage,
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private val json = Json { encodeDefaults = true }
    private var expected = false
    private val mutableWriteBlocked = MutableStateFlow(false)
    val writeBlocked = mutableWriteBlocked.asStateFlow()
    private var blocked: Boolean
        get() = mutableWriteBlocked.value
        set(value) { mutableWriteBlocked.value = value }
    private val mutableState = MutableStateFlow(load())
    val state = mutableState.asStateFlow()

    @Synchronized fun readSnapshot(): OrbisMiniGameState {
        check(!blocked) { "game_storage_reload_required" }
        return state.value
    }

    @Synchronized fun reloadFromStorage() {
        blocked = true
        mutableState.value = load()
        blocked = false
    }

    private fun load(): OrbisMiniGameState {
        val raw = storage.read()
        if (raw == null) {
            check(!expected) { "game_storage_missing" }
            return OrbisMiniGameState()
        }
        require(raw.length <= MAX_STORAGE_CHARS) { "game_storage_too_large" }
        return json.decodeFromString<OrbisMiniGameState>(raw).also { validate(it); expected = true }
    }

    private fun validate(value: OrbisMiniGameState) {
        require(value.version == 1) { "unsupported_game_library" }
        require(value.games.map { it.id }.distinct().size == value.games.size) { "duplicate_game" }
        require(value.sessions.map { it.id }.distinct().size == value.sessions.size) { "duplicate_session" }
        value.games.forEach {
            require(validId(it.id) && validId(it.authorId)) { "invalid_game_id" }
            validateSource(it.title, it.description, it.html, it.authorName)
            require(it.sha256 == hash(it.html) && it.createdAt >= 0 && it.updatedAt >= it.createdAt) { "invalid_game_source" }
        }
        value.sessions.forEach {
            require(validId(it.id) && value.games.any { game -> game.id == it.gameId }) { "invalid_game_session" }
            require(it.gameTitle.isNotBlank() && it.gameTitle.length <= 100 && it.gameSha256.matches(Regex("[a-f0-9]{64}"))) { "invalid_game_session" }
            require(it.startedAt >= 0) { "invalid_game_time" }
            validateScore(it.score, it.maxTile, it.scoringVersion)
            require(it.checkpointRevision >= 0)
            require(it.dmCallsUsed in 0..10_000) { "invalid_game_session" }
            it.checkpoint?.let(::validateCheckpoint)
            if (it.finishedAt == null) require(it.score == null && it.maxTile == null && it.scoringVersion == null)
            if (it.finishedAt == null) require(it.result == null && it.moveCount == null) { "unfinished_game_result" }
            else require(it.finishedAt >= it.startedAt && it.result in RESULTS && it.moveCount != null && it.moveCount in 0..1_000_000) { "invalid_game_result" }
        }
    }

    private fun commit(value: OrbisMiniGameState) {
        check(!blocked) { "game_storage_reload_required" }
        val raw = json.encodeToString(value)
        require(raw.length <= MAX_STORAGE_CHARS) { "game_storage_too_large" }
        try { storage.write(raw) } catch (error: Throwable) { blocked = true; throw error }
        expected = true
        mutableState.value = value
    }

    @Synchronized fun install(
        authorId: String, authorName: String, title: String, description: String, html: String,
        gameId: String? = null, expectedSha256: String? = null,
    ): OrbisInstalledGame {
        val before = readSnapshot()
        require(validId(authorId)) { "invalid_author" }
        validateSource(title, description, html, authorName)
        val old = gameId?.let { id -> before.games.find { it.id == id } ?: error("game_not_found") }
        if (old != null) {
            require(old.authorId == authorId) { "game_belongs_to_another_author" }
            require(expectedSha256 == old.sha256) { "game_revision_changed_query_library_first" }
        } else require(expectedSha256 == null) { "new_game_has_no_revision" }
        val time = maxOf(now(), old?.updatedAt ?: 0)
        val game = OrbisInstalledGame(old?.id ?: newId(), title.trim(), description.trim(), html, hash(html),
            old?.createdAt ?: time, time, authorId, authorName)
        require(validId(game.id)) { "invalid_game_id" }
        require(old != null || before.games.none { it.id == game.id }) { "duplicate_game" }
        commit(before.copy(games = if (old == null) before.games + game else before.games.map { if (it.id == old.id) game else it }))
        return game
    }

    @Synchronized fun start(gameId: String): OrbisMiniGameSession {
        val before = readSnapshot()
        val game = before.games.find { it.id == gameId } ?: error("game_not_found")
        val session = OrbisMiniGameSession(newId(), game.id, game.title, game.sha256, now())
        require(validId(session.id) && session.startedAt >= 0 && before.sessions.none { it.id == session.id }) { "invalid_session_id" }
        commit(before.copy(sessions = before.sessions + session))
        return session
    }

    /** Reopening is not a new match. Old sources without a checkpoint require an explicit choice. */
    @Synchronized fun openSession(gameId: String, sessionId: String? = null): OrbisMiniGameSession {
        val before = readSnapshot()
        val game = before.games.single { it.id == gameId }
        // A history entry must resume that exact match, not whichever match happens to be latest.
        val unfinished = if (sessionId == null) {
            before.sessions.lastOrNull { it.gameId == gameId && it.finishedAt == null } ?: return start(gameId)
        } else before.sessions.single { it.id == sessionId && it.gameId == gameId && it.finishedAt == null }
        check(unfinished.gameSha256 == game.sha256) { "game_source_changed_cannot_resume" }
        check(unfinished.checkpoint != null) { "game_checkpoint_unavailable" }
        return unfinished
    }

    @Synchronized fun checkpoint(sessionId: String): OrbisMiniGameSession = readSnapshot().let { before ->
        val session = before.sessions.single { it.id == sessionId }
        check(session.finishedAt == null && before.games.any { it.id == session.gameId && it.sha256 == session.gameSha256 }) {
            "game_session_not_current"
        }
        session
    }

    /** Bound frame can save only its own opaque game state, never another path/session/result. */
    @Synchronized fun saveCheckpoint(sessionId: String, expectedRevision: Long, payload: String): Long {
        validateCheckpoint(payload)
        val before = readSnapshot()
        val old = checkpoint(sessionId)
        if (old.checkpoint == payload) return old.checkpointRevision
        check(old.checkpointRevision == expectedRevision) { "game_checkpoint_changed" }
        check(old.checkpointRevision < Long.MAX_VALUE) { "game_checkpoint_limit" }
        val next = old.copy(checkpoint = payload, checkpointRevision = old.checkpointRevision + 1)
        commit(before.copy(sessions = before.sessions.map { if (it.id == sessionId) next else it }))
        return next.checkpointRevision
    }

    /** Persistently reserves one independent DM call against [sessionId] so exiting & resuming cannot reset quota. */
    @Synchronized fun reserveDmCall(sessionId: String, maxCalls: Int): Int {
        require(maxCalls in 1..10_000) { "dm_budget_exhausted" }
        val before = readSnapshot()
        val old = before.sessions.find { it.id == sessionId } ?: error("game_session_not_found")
        check(old.finishedAt == null && before.games.any { it.id == old.gameId && it.sha256 == old.gameSha256 }) {
            "game_session_not_current"
        }
        check(old.dmCallsUsed < maxCalls) { "dm_budget_exhausted" }
        val nextCount = old.dmCallsUsed + 1
        val next = old.copy(dmCallsUsed = nextCount)
        commit(before.copy(sessions = before.sessions.map { if (it.id == sessionId) next else it }))
        return nextCount
    }

    /** Only the host-created frame's bound session reaches this API, never an arbitrary JS id. */
    @Synchronized fun finish(sessionId: String, result: String, moveCount: Int, score: Long? = null, maxTile: Int? = null, scoringVersion: String? = null): OrbisMiniGameSession {
        val before = readSnapshot()
        require(result in RESULTS && moveCount in 0..1_000_000) { "invalid_game_result" }
        validateScore(score, maxTile, scoringVersion)
        val old = before.sessions.find { it.id == sessionId } ?: error("game_session_not_found")
        if (old.finishedAt != null) {
            require(old.result == result && old.moveCount == moveCount && old.score == score && old.maxTile == maxTile && old.scoringVersion == scoringVersion) { "game_result_already_recorded" }
            return old
        }
        val finished = old.copy(finishedAt = maxOf(now(), old.startedAt), result = result, moveCount = moveCount,
            score = score, maxTile = maxTile, scoringVersion = scoringVersion, checkpoint = null)
        commit(before.copy(sessions = before.sessions.map { if (it.id == old.id) finished else it }))
        return finished
    }

    @Synchronized fun abandon(sessionId: String): OrbisMiniGameSession {
        val old = readSnapshot().sessions.find { it.id == sessionId } ?: error("game_session_not_found")
        return if (old.finishedAt != null) old else finish(sessionId, "abandoned", 0)
    }

    /**
     * Deletes an installed HTML mini-game and all of its associated sessions atomically.
     * - Human UI deletion omits [authorId] and [expectedSha256] (may delete any installed AI game; built-in Gomoku lives separately).
     * - AI deletion must supply both [authorId] (strict ownership check) and [expectedSha256] (stale revision guard).
     */
    @Synchronized fun delete(
        gameId: String,
        authorId: String? = null,
        expectedSha256: String? = null,
    ): OrbisDeletedGameSummary {
        val before = readSnapshot()
        require(validId(gameId)) { "invalid_game_id" }
        if (authorId != null) require(validId(authorId)) { "invalid_author" }
        val target = before.games.find { it.id == gameId } ?: error("game_not_found")
        if (authorId != null) require(target.authorId == authorId) { "game_belongs_to_another_author" }
        if (expectedSha256 != null) require(expectedSha256 == target.sha256) { "game_revision_changed_query_library_first" }
        val removedSessions = before.sessions.filter { it.gameId == target.id }
        val finishedCount = removedSessions.count { it.finishedAt != null }
        val unfinishedCount = removedSessions.size - finishedCount
        val next = before.copy(
            games = before.games.filterNot { it.id == target.id },
            sessions = before.sessions.filterNot { it.gameId == target.id },
        )
        validate(next)
        commit(next)
        return OrbisDeletedGameSummary(
            game = target,
            removedFinishedSessions = finishedCount,
            removedUnfinishedSessions = unfinishedCount,
        )
    }

    companion object {
        fun validateScore(score: Long?, maxTile: Int?, version: String?) {
            require(score == null || score in 0..9_007_199_254_740_991L) { "invalid_game_score" }
            require(maxTile == null || maxTile in 1..1_073_741_824) { "invalid_game_max_tile" }
            require(version == null || version.matches(Regex("[A-Za-z0-9._-]{1,64}"))) { "invalid_scoring_version" }
        }
        const val MAX_CHECKPOINT_CHARS = 64 * 1024
        fun validateCheckpoint(payload: String) {
            require(payload.length in 2..MAX_CHECKPOINT_CHARS) { "game_checkpoint_size" }
            // Bound nesting before invoking the JSON parser, including malformed imported state.
            var depth = 0; var quoted = false; var escaped = false
            payload.forEach { c ->
                if (quoted) {
                    if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
                } else when (c) {
                    '"' -> quoted = true
                    '{', '[' -> { depth++; require(depth <= 32) { "game_checkpoint_depth" } }
                    '}', ']' -> depth--
                }
            }
            require(Json.parseToJsonElement(payload) is kotlinx.serialization.json.JsonObject) { "game_checkpoint_object" }
        }
        const val MAX_HTML_CHARS = 2 * 1024 * 1024
        private const val MAX_STORAGE_CHARS = 32 * 1024 * 1024
        private val RESULTS = setOf("win", "loss", "draw", "completed", "abandoned")
        private fun validId(value: String) = value.matches(Regex("[A-Za-z0-9_-]{1,100}"))
        fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        private fun validateSource(title: String, description: String, html: String, authorName: String) {
            require(title.isNotBlank() && title.length <= 100 && description.length <= 2000 && authorName.length <= 200) { "invalid_game_metadata" }
            require(html.isNotBlank() && html.length <= MAX_HTML_CHARS && '\u0000' !in html) { "invalid_game_html" }
        }
    }
}
