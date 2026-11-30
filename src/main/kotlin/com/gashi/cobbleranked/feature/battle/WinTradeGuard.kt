package com.gashi.cobbleranked.feature.battle

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.infrastructure.config.model.AntiWinTradeConfig
import com.gashi.cobbleranked.infrastructure.database.sql.MySqlDialect
import com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import java.sql.Connection
import java.util.Optional
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Anti win-trading (Felix 2026-11-20).
 *
 * Two players farming each other (one lets the other win) used to collect ELO, the per-victory
 * money/key/candies and mission progress on every match: two real cases in Season 4, 11-0 in two
 * days and 8-0 in 1.5 h, with the loser sitting on the 1000 ELO floor so feeding cost him nothing.
 *
 * Rules, checked when a match ends, before any ELO or reward. Ranked, casual and random all count
 * (casual pays the same victory commands as ranked):
 *  - A pair may play [AntiWinTradeConfig.maxMatchesPerPair] rewarded matches in a rolling
 *    [AntiWinTradeConfig.windowHours] window (any format). Later ones are VOIDED: no ELO, stats,
 *    missions or reward commands for either player.
 *  - Two accounts on the same IP (captured at battle start) are voided from the first match.
 *  - The match that reaches the limit warns both players that it was the last rewarded one.
 *  - [AntiWinTradeConfig.seasonRewardRetainAt] voided matches in a season cost the season reward
 *    (SeasonManager skips the player; he is told on his next join).
 *
 * Storage (shared MariaDB): tables are per SCOPE (`wt_<scope>_*`), the global-queue group by
 * default, so Pruebas ("pruebas") never marks production players ("red"). Season retention always
 * reads [AntiWinTradeConfig.retentionScope] ("red"), whichever server runs the distribution.
 *
 * One transaction per match: it locks the pair row (two regions can never decide the same pair at
 * once) and holds a shared lock on the active season row, which the season-close CAS must wait
 * for, so a void is either committed before the close (and seen by the distribution that follows)
 * or booked seasonless. Database down or slow: the match is paid (honest players first), except
 * a same-IP match, which is decided without the database.
 */
object WinTradeGuard {

    enum class Reason { NONE, REPEAT, SAME_IP }

    data class Verdict(
        val voided: Boolean,
        val reason: Reason,
        /** Matches this pair has played in the window, this one included (0 = unknown). */
        val pairMatches: Int,
        /** True when this match was the last one with rewards for the pair in the window. */
        val lastRewarded: Boolean,
        /** Voided matches of each player this season, this one included. */
        val seasonFlags: Map<UUID, Int> = emptyMap(),
        /** Milliseconds until the pair gets rewards again (only when voided for REPEAT). */
        val msUntilReset: Long = 0
    ) {
        companion object {
            val ALLOW = Verdict(false, Reason.NONE, 0, false)
        }
    }

    /** Which season a match is booked in. */
    sealed interface Booking {
        /** A ranked match: the season it started in (seasonless if that season is no longer active). */
        data class InSeason(val name: String) : Booking
        /** Casual/random: whatever season is active in the DB right now, or none. */
        data object ActiveSeason : Booking
        /** Never counts toward any season (e.g. a ranked match created without a season). */
        data object NoSeason : Booking
    }

    private val cfg get() = ServiceLocator.config.battle.antiWinTrade

    private val SCOPE_RX = Regex("[a-z0-9_]{1,16}")

    /** Valid real scope, or null. Names starting with "zz" are reserved for the self-test. */
    private fun cleanScope(s: String?): String? =
        s?.lowercase()?.takeIf { SCOPE_RX.matches(it) && !it.startsWith("zz") }

    /**
     * Scope this server writes to and reads pair history from: the explicit scope, else the
     * global-queue group (also when the queue is disabled), else "red". An explicit but invalid
     * scope disables the guard (null) instead of silently writing into another scope.
     */
    internal fun logScope(): String? {
        val explicit = cfg.scope
        if (explicit.isNotBlank()) {
            return cleanScope(explicit) ?: run {
                CobbleRankedMod.logger.warn("[WinTrade] Invalid antiWinTrade.scope '$explicit': guard disabled")
                null
            }
        }
        val group = ServiceLocator.config.main.globalQueue.group
        if (group.isBlank()) return "red"
        return cleanScope(group) ?: run {
            CobbleRankedMod.logger.warn("[WinTrade] globalQueue.group '$group' is not a valid scope; set antiWinTrade.scope. Guard disabled")
            null
        }
    }

    /** Scope whose marks decide season retention (production's, on every server). */
    internal fun retentionScope(): String = cleanScope(cfg.retentionScope) ?: "red"

    /** Only the server writing to the retention scope (production) may freeze a retention list. */
    /**
     * [seasonAuthority] = the caller's own season-authority flag (SeasonManager passes it, as it
     * may run before it is published in ServiceLocator); null = ask the published one.
     */
    /** 2.3.0 · True on the production payout servers only (never Pruebas, which shares the database). */
    fun esServidorDePago(): Boolean = isRetentionAuthority() && logScope() == "red"

    private fun isRetentionAuthority(seasonAuthority: Boolean? = null): Boolean =
        (seasonAuthority ?: (ServiceLocator.seasonManager?.isSeasonAuthority == true)) &&
            logScope() == retentionScope()

    private fun logT(scope: String) = "wt_${scope}_log"
    private fun pairT(scope: String) = "wt_${scope}_pair"
    private fun retainedT(scope: String) = "wt_${scope}_retained"
    private fun snapT(scope: String) = "wt_${scope}_snapshot"
    private fun snapDoneT(scope: String) = "wt_${scope}_snapshot_done"

    /** Last known IP per player, filled on join: fallback when a match had no start capture. */
    private val lastIp = ConcurrentHashMap<UUID, String>()

    private val schemaReady = ConcurrentHashMap.newKeySet<String>()

    fun rememberIp(player: ServerPlayerEntity) {
        val ip = try { player.ip } catch (_: Exception) { null }
        if (!ip.isNullOrBlank()) lastIp[player.uuid] = ip
    }

    /** IPs captured when the battle starts, per match (dropped after evaluation or after 3 h). */
    private data class MatchIps(val ips: Map<UUID, String>, val at: Long)
    private val matchIps = ConcurrentHashMap<UUID, MatchIps>()

    fun captureMatchIps(matchId: UUID, players: List<ServerPlayerEntity>) {
        val now = System.currentTimeMillis()
        matchIps.entries.removeIf { now - it.value.at > 3 * 3_600_000L }
        val ips = players.mapNotNull { p ->
            val ip = try { p.ip } catch (_: Exception) { null }
            if (ip.isNullOrBlank()) null else p.uuid to ip
        }.toMap()
        matchIps[matchId] = MatchIps(ips, now)
    }

    private fun fallbackIp(uuid: UUID): String? {
        val live = ServiceLocator.server?.playerManager?.getPlayer(uuid)?.let { p ->
            try { p.ip } catch (_: Exception) { null }
        }
        return live?.takeIf { it.isNotBlank() } ?: lastIp[uuid]
    }

    /** Pure rule, unit-tested: [priorPairMatches] = matches of the pair in the window BEFORE this one. */
    fun decide(priorPairMatches: Int, sameIp: Boolean, maxMatchesPerPair: Int): Verdict {
        val n = priorPairMatches + 1
        return when {
            sameIp -> Verdict(true, Reason.SAME_IP, n, false)
            maxMatchesPerPair > 0 && n > maxMatchesPerPair -> Verdict(true, Reason.REPEAT, n, false)
            else -> Verdict(false, Reason.NONE, n, maxMatchesPerPair > 0 && n == maxMatchesPerPair)
        }
    }

    /**
     * Time until the pair may play a rewarded match again: when the matches still inside the window
     * (the earlier ones in [priorTimes] plus this one, played [now]) drop to max - 1.
     */
    internal fun msUntilRewarded(priorTimes: List<Long>, now: Long, windowMs: Long, max: Int): Long {
        if (max <= 0) return 0
        val all = priorTimes.sorted() + now
        val mustExpire = all.size - (max - 1)
        if (mustExpire <= 0) return 0
        return (all[mustExpire - 1] + windowMs - now).coerceAtLeast(0)
    }

    /**
     * Matches of every pair inside the rolling window, for the queue ([PairLimit]). Same rows the
     * verdict counts (voided ones too). Null = no answer in time: the caller keeps what it had.
     * Empty when the repeat rule is off.
     */
    internal suspend fun recentPairMatches(): List<PairLimit.Played>? {
        val c = cfg
        if (!c.enabled || c.maxMatchesPerPair <= 0) return emptyList()
        val scope = logScope() ?: return emptyList()
        val db = sqlDb() ?: return emptyList()
        ensureSchema(db, scope)
        val since = System.currentTimeMillis() - c.windowHours.coerceAtLeast(1) * 3_600_000L
        return awaitOrCancel(PAIR_READ_TIMEOUT_MS + 500L) {
            boundedRead(db, PAIR_READ_TIMEOUT_MS) { conn ->
                conn.listWithin(
                    "SELECT uuid_a, uuid_b, created_at FROM ${logT(scope)} WHERE created_at > ?",
                    PAIR_READ_TIMEOUT_MS / 1000, since
                ) { rs -> PairLimit.Played(rs.getString("uuid_a"), rs.getString("uuid_b"), rs.getLong("created_at")) }
            }
        }
    }

    private const val PAIR_READ_TIMEOUT_MS = 3_000

    private fun sqlDb(): SqlDatabase? = ServiceLocator.database as? SqlDatabase

    private fun isMySql(db: SqlDatabase) = db.dialect is MySqlDialect

    private fun insertIgnore(db: SqlDatabase): String = if (isMySql(db)) "INSERT IGNORE INTO" else "INSERT OR IGNORE INTO"

    // One migration at a time: concurrent logins / match ends wait for it instead of each taking a
    // pooled connection to repeat the same DDL.
    private val schemaLock = kotlinx.coroutines.sync.Mutex()
    private const val SCHEMA_NETWORK_TIMEOUT_MS = 15_000
    private const val SCHEMA_STATEMENT_TIMEOUT_S = 10

    private suspend fun ensureSchema(db: SqlDatabase, scope: String) {
        if (scope in schemaReady) return
        schemaLock.withLock {
            if (scope in schemaReady) return
            createSchema(db, scope)
            schemaReady += scope
        }
    }

    /** One DDL statement, refused once the caller was cancelled (no new locks after a give-up). */
    private fun ddl(st: java.sql.Statement, job: kotlinx.coroutines.Job?, sql: String) {
        if (job != null && !job.isActive) throw kotlinx.coroutines.CancellationException("win-trade schema migration cancelled")
        st.execute(sql)
    }

    private suspend fun createSchema(db: SqlDatabase, scope: String) {
        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        boundedRead(db, SCHEMA_NETWORK_TIMEOUT_MS) { conn ->
            conn.createStatement().use { st ->
                st.queryTimeout = SCHEMA_STATEMENT_TIMEOUT_S
                ddl(st, job, 
                    """
                    CREATE TABLE IF NOT EXISTS ${logT(scope)} (
                        match_id VARCHAR(64) PRIMARY KEY,
                        season_name VARCHAR(64) NOT NULL,
                        uuid_a VARCHAR(36) NOT NULL,
                        uuid_b VARCHAR(36) NOT NULL,
                        winner_uuid VARCHAR(36) NOT NULL,
                        format VARCHAR(32) NOT NULL,
                        created_at BIGINT NOT NULL,
                        voided INT NOT NULL DEFAULT 0,
                        reason VARCHAR(16) NOT NULL DEFAULT ''
                    )
                    """.trimIndent()
                )
                // Plain CREATE INDEX (MySQL 8.4 has no IF NOT EXISTS). Only "already exists" is
                // ignored; any other error (timeout, lost connection) fails the migration so it is
                // retried later instead of marking the schema ready without its indexes.
                for (indexSql in listOf(
                    "CREATE INDEX idx_${scope}_wt_pair ON ${logT(scope)}(uuid_a, uuid_b, created_at)",
                    "CREATE INDEX idx_${scope}_wt_season ON ${logT(scope)}(season_name, voided)",
                    "CREATE INDEX idx_${scope}_wt_created ON ${logT(scope)}(created_at)"
                )) {
                    try { ddl(st, job, indexSql) } catch (e: java.sql.SQLException) {
                        if (!isIndexAlreadyThere(e)) throw e
                    }
                }
                ddl(st, job, 
                    "CREATE TABLE IF NOT EXISTS ${pairT(scope)} (uuid_a VARCHAR(36) NOT NULL, uuid_b VARCHAR(36) NOT NULL, " +
                        "PRIMARY KEY (uuid_a, uuid_b))"
                )
                ddl(st, job, 
                    """
                    CREATE TABLE IF NOT EXISTS ${retainedT(scope)} (
                        season_name VARCHAR(64) NOT NULL,
                        uuid VARCHAR(36) NOT NULL,
                        format VARCHAR(32) NOT NULL,
                        lost_rank INT NOT NULL,
                        flags INT NOT NULL,
                        created_at BIGINT NOT NULL,
                        notified INT NOT NULL DEFAULT 0,
                        PRIMARY KEY (season_name, uuid, format)
                    )
                    """.trimIndent()
                )
                ddl(st, job, 
                    "CREATE TABLE IF NOT EXISTS ${snapT(scope)} (season_name VARCHAR(64) NOT NULL, uuid VARCHAR(36) NOT NULL, " +
                        "flags INT NOT NULL, PRIMARY KEY (season_name, uuid))"
                )
                ddl(st, job, 
                    "CREATE TABLE IF NOT EXISTS ${snapDoneT(scope)} (season_name VARCHAR(64) PRIMARY KEY, " +
                        "threshold INT NOT NULL, created_at BIGINT NOT NULL)"
                )
            }
        }
    }

    /** MySQL/MariaDB 1061 "Duplicate key name", or SQLite "index ... already exists". */
    private fun isIndexAlreadyThere(e: java.sql.SQLException): Boolean =
        e.errorCode == 1061 ||
            (e.message ?: "").let { it.contains("already exists", true) || it.contains("Duplicate key name", true) }

    /** Run [block] in one transaction on a pooled connection (rolled back on any error). */
    private suspend fun <T> tx(db: SqlDatabase, block: (Connection) -> T): T = db.withConnectionCancellable { conn ->
        // A cancelled caller (abandoned evaluation) must not start taking locks once the pool
        // finally hands it a connection.
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        val oldAuto = conn.autoCommit
        // A hung COMMIT or socket must not hold this pooled connection (and the season-close CAS
        // waiting on its locks) for long: the driver aborts after 10 s and the tx rolls back.
        val oldNet = try { conn.networkTimeout } catch (_: Exception) { null }
        try { conn.setNetworkTimeout(Runnable::run, TX_NETWORK_TIMEOUT_MS) } catch (_: Exception) {}
        conn.autoCommit = false
        // Set when the transaction could not be closed cleanly (rollback failed): the connection is
        // thrown away and autoCommit is NOT restored, since setAutoCommit(true) commits whatever the
        // open transaction still holds (an abandoned verdict, a partial retention list).
        var discard = false
        try {
            val r = block(conn)
            try {
                conn.commit()
            } catch (e: java.sql.SQLException) {
                // The server answered COMMIT with an error on a live connection and the rollback
                // went through: nothing was stored. A dead socket (lost reply, network timeout)
                // fails the rollback too, and then the outcome stays unknown.
                val rolledBack = try { conn.rollback(); !conn.isClosed } catch (_: Exception) { false }
                if (rolledBack) throw CommitRolledBack(e)
                discard = true
                throw e
            }
            r
        } catch (e: CommitRolledBack) {
            throw e
        } catch (e: Throwable) {
            if (!discard) {
                discard = try { conn.rollback(); conn.isClosed } catch (_: Exception) { true }
            }
            throw e
        } finally {
            if (discard) {
                db.discard(conn)
            } else {
                try { conn.autoCommit = oldAuto } catch (_: Exception) {}
                if (oldNet != null) try { conn.setNetworkTimeout(Runnable::run, oldNet) } catch (_: Exception) {}
            }
        }
    }

    /** COMMIT failed but the rollback was confirmed: the transaction is known not to be stored. */
    internal class CommitRolledBack(cause: Throwable) : Exception("commit failed, rolled back: ${cause.message}", cause)

    private const val TX_NETWORK_TIMEOUT_MS = 10_000
    private const val STATEMENT_TIMEOUT_S = 5

    private fun Connection.update(sql: String, vararg args: Any?): Int =
        prepareStatement(sql).use { st ->
            st.queryTimeout = STATEMENT_TIMEOUT_S
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.executeUpdate()
        }

    private fun <T> Connection.list(sql: String, vararg args: Any?, map: (java.sql.ResultSet) -> T): List<T> =
        prepareStatement(sql).use { st ->
            st.queryTimeout = STATEMENT_TIMEOUT_S
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
        }

    // Worst case 5 + 2 s of the end handler's 30 s budget; with a healthy DB a few ms.
    private const val EVAL_TIMEOUT_MS = 5_000L
    private const val COMMIT_WAIT_MS = 6_000L

    @Volatile private var warnedNoSql = false

    private class Decided(val verdict: Verdict, val season: String?)

    /**
     * Decide and record the match. Call once per finished match with a winner and a loser.
     * The returned verdict decides the payout; it always matches what was stored (a decision that
     * could not be committed in time is undone and the match is paid).
     */
    suspend fun evaluate(
        matchId: UUID,
        booking: Booking,
        format: BattleFormat,
        winner: UUID,
        loser: UUID
    ): Verdict {
        val c = cfg
        if (!c.enabled) return Verdict.ALLOW
        val ips = matchIps.remove(matchId)?.ips
        val ipW = ips?.get(winner) ?: fallbackIp(winner)
        val ipL = ips?.get(loser) ?: fallbackIp(loser)
        val scope = logScope() ?: return Verdict.ALLOW // invalid scope = guard off
        val sameIp = c.sameIpNeverCounts && ipW != null && ipW == ipL
        // Same IP needs no database: it is voided even when the DB is down or slow.
        val offline = if (sameIp) Verdict(true, Reason.SAME_IP, 0, false) else Verdict.ALLOW
        val db = sqlDb() ?: run {
            if (!warnedNoSql) {
                warnedNoSql = true
                CobbleRankedMod.logger.error("[WinTrade] antiWinTrade needs a SQL database (MariaDB/MySQL/SQLite); with this storage only the same-IP rule applies and season retention is OFF")
            }
            return offline
        }
        val (a, b) = if (winner.toString() < loser.toString()) winner to loser else loser to winner

        // state: PENDING -> COMMITTING (the transaction claims it right before its commit) or
        // PENDING -> ABANDONED (the caller gave up first; the transaction then rolls back).
        val state = AtomicInteger(PENDING)
        val committing = AtomicReference<Verdict?>(null)
        // NonCancellable parent: the mod scope being cancelled (shutdown) never stops this work behind
        // the state's back. It is only ever cancelled here, AFTER this side has claimed ABANDONED
        // through the same atomic state, so a cancel can never race the commit claim.
        val job = ServiceLocator.modScope.async(kotlinx.coroutines.NonCancellable) {
            decideAndStore(db, scope, c, matchId, booking, format, a, b, winner, sameIp, state, committing)
        }
        val decided = try {
            withTimeoutOrNull(EVAL_TIMEOUT_MS) { job.await() } ?: run {
                if (state.compareAndSet(PENDING, ABANDONED)) {
                    // Stop the abandoned work: it must not keep waiting for a connection or take
                    // pair / season locks that make the next matches time out too.
                    job.cancel()
                    CobbleRankedMod.logger.warn("[WinTrade] Match $matchId: evaluation over $EVAL_TIMEOUT_MS ms; ${if (sameIp) "same IP: voided" else "paid"}, nothing stored")
                    return offline
                }
                // Already committing: its outcome is the truth, so wait for it (bounded too: a stuck
                // COMMIT must not eat the end handler budget). Unknown -> stored row, else the
                // decision being committed.
                withTimeoutOrNull(COMMIT_WAIT_MS) { job.await() } ?: run {
                    // A stored row matching the decision being committed IS that decision: keep its
                    // full in-memory data (pair count, reset time, last-rewarded notice).
                    val stored = storedVerdict(db, scope, matchId)?.let { s -> committing.get()?.takeIf { it.voided == s.voided && it.reason == s.reason } ?: s }
                    // The transaction may have settled while the fallback read ran: a finished
                    // outcome beats both the read and the pending decision (a confirmed rollback
                    // stored nothing, so the normal fail-open policy applies).
                    val settled: Verdict? = if (job.isCompleted) {
                        try { job.await().verdict } catch (e: Exception) { if (e.isConfirmedRollback()) offline else null }
                    } else null
                    val chosen = settled ?: stored ?: committing.get() ?: offline
                    val source = when { settled != null -> "settled"; stored != null -> "stored"; else -> "pending" }
                    CobbleRankedMod.logger.warn("[WinTrade] Match $matchId: commit still running after ${COMMIT_WAIT_MS} ms; using $source decision (anulada=${chosen.voided})")
                    return chosen
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            // The caller itself was cancelled (server stopping): the match close will not run, so
            // claim ABANDONED first (the transaction then rolls back and stores no mark) and only
            // then stop the work. Already COMMITTING = the decision is being stored; nothing to undo.
            if (state.compareAndSet(PENDING, ABANDONED)) job.cancel()
            throw e
        } catch (e: Exception) {
            // Usually a rollback (nothing stored). But a COMMIT whose reply was lost may have
            // landed: if this match's row exists, the stored decision is the truth.
            if (e.isConfirmedRollback()) {
                // The server refused the COMMIT and the rollback went through: nothing stored, so
                // the usual fail-open policy applies (paid unless same IP), like any other error.
                CobbleRankedMod.logger.warn("[WinTrade] Match $matchId: commit refused and rolled back (${e.cause?.message}); ${if (sameIp) "same IP: voided" else "paid"}, nothing stored")
                return offline
            }
            if (state.get() == COMMITTING) {
                // The commit outcome is unknown: the stored row if readable, otherwise the decision
                // that was being committed. Never pay a decision that may be stored as a void.
                val stored = storedVerdict(db, scope, matchId)?.let { s -> committing.get()?.takeIf { it.voided == s.voided && it.reason == s.reason } ?: s }
                val chosen = stored ?: committing.get() ?: offline
                CobbleRankedMod.logger.warn("[WinTrade] Match $matchId: commit outcome unknown (${e.message}); using ${if (stored != null) "stored" else "pending"} decision (anulada=${chosen.voided})")
                return chosen
            }
            CobbleRankedMod.logger.warn("[WinTrade] Could not evaluate match $matchId (${e.message}); ${if (sameIp) "same IP: voided" else "paid"}")
            return offline
        }
        var verdict = decided.verdict

        // Notice data only: bounded and optional, never changes the verdict. Only where this
        // server's marks are the ones the season payout counts (production): Pruebas' own marks
        // never decide a retention, so it must not warn about one.
        val season = decided.season
        if (verdict.voided && season != null && scope == retentionScope()) {
            val flags = try {
                awaitOrCancel(2_000) {
                    mapOf(winner to seasonFlags(db, scope, season, winner), loser to seasonFlags(db, scope, season, loser))
                }
            } catch (e: Exception) { null }
            if (flags != null) verdict = verdict.copy(seasonFlags = flags)
        }

        CobbleRankedMod.logger.info(
            "[WinTrade] match=$matchId ambito=$scope temporada=${season ?: "-"} formato=${format.name} ganador=$winner " +
                "partidasPareja=${verdict.pairMatches} mismaIp=$sameIp anulada=${verdict.voided} motivo=${verdict.reason}" +
                if (verdict.voided) " marcasTemporada=${verdict.seasonFlags.values.joinToString("/")}" else ""
        )
        return verdict
    }

    private suspend fun decideAndStore(
        db: SqlDatabase, scope: String, c: AntiWinTradeConfig, matchId: UUID, booking: Booking,
        format: BattleFormat, a: UUID, b: UUID, winner: UUID, sameIp: Boolean, state: AtomicInteger,
        committing: AtomicReference<Verdict?> = AtomicReference(null)
    ): Decided {
        ensureSchema(db, scope)
        val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
        val my = isMySql(db)
        val shareLock = if (my) " LOCK IN SHARE MODE" else ""
        return tx(db) { conn ->
            // The caller may have given up while this waited for the pool: take no lock at all.
            // The caller may give up at any moment: stop before each statement, so an abandoned
            // evaluation never goes on to take the season lock (the tx rolls back on the throw).
            // Both the caller's give-up (ABANDONED) and a cancelled coroutine (server stopping,
            // mod scope cancelled) count.
            fun alive() {
                if (state.get() == ABANDONED) throw IllegalStateException("abandoned")
                if (job != null && !job.isActive) throw kotlinx.coroutines.CancellationException("win-trade evaluation cancelled")
            }
            alive()
            // 1) Serialise every decision of this pair (Kanto and Kalos share the DB).
            //    The upsert itself takes the exclusive row lock (INSERT IGNORE on an existing row only
            //    takes a shared one, and two of those upgrading to FOR UPDATE deadlock).
            if (my) {
                conn.update("INSERT INTO ${pairT(scope)} (uuid_a, uuid_b) VALUES (?, ?) ON DUPLICATE KEY UPDATE uuid_a = uuid_a", a.toString(), b.toString())
            } else {
                conn.update("INSERT OR IGNORE INTO ${pairT(scope)} (uuid_a, uuid_b) VALUES (?, ?)", a.toString(), b.toString())
            }

            alive()
            // 2) The season, share-locked: the season-close CAS (UPDATE ... is_active = FALSE) waits
            //    for this commit, and the distribution only reads after that CAS.
            val season: String? = when (booking) {
                is Booking.InSeason -> conn.list(
                    "SELECT name FROM seasons WHERE name = ? AND is_active = TRUE$shareLock", booking.name
                ) { it.getString("name") }.firstOrNull()
                Booking.ActiveSeason -> conn.list(
                    "SELECT name FROM seasons WHERE is_active = TRUE ORDER BY id DESC LIMIT 1$shareLock"
                ) { it.getString("name") }.firstOrNull()
                Booking.NoSeason -> null
            }

            alive()
            // 3) Re-run of the same match: its stored decision stands.
            val stored = conn.list(
                "SELECT voided, reason, season_name FROM ${logT(scope)} WHERE match_id = ?", matchId.toString()
            ) { rs -> Triple(rs.getInt("voided") == 1, rs.getString("reason"), rs.getString("season_name")) }.firstOrNull()

            val now = System.currentTimeMillis()
            val windowMs = c.windowHours.coerceAtLeast(1) * 3_600_000L
            alive()
            val times = conn.list(
                "SELECT created_at FROM ${logT(scope)} WHERE uuid_a = ? AND uuid_b = ? AND created_at > ? AND match_id <> ? " +
                    "ORDER BY created_at ASC",
                a.toString(), b.toString(), now - windowMs, matchId.toString()
            ) { it.getLong("created_at") }

            var verdict = decide(times.size, sameIp, c.maxMatchesPerPair)
            val bookedSeason: String?
            if (stored != null) {
                val reason = runCatching { Reason.valueOf(stored.second) }.getOrDefault(Reason.NONE)
                verdict = verdict.copy(voided = stored.first, reason = if (stored.first) reason else Reason.NONE, lastRewarded = false)
                bookedSeason = stored.third.ifEmpty { null }
            } else {
                alive()
                conn.update(
                    "INSERT INTO ${logT(scope)} (match_id, season_name, uuid_a, uuid_b, winner_uuid, format, created_at, voided, reason) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    matchId.toString(), season ?: "", a.toString(), b.toString(), winner.toString(), format.name, now,
                    if (verdict.voided) 1 else 0, verdict.reason.name
                )
                bookedSeason = season
            }
            if (verdict.voided && verdict.reason == Reason.REPEAT) {
                verdict = verdict.copy(msUntilReset = msUntilRewarded(times, now, windowMs, c.maxMatchesPerPair))
            }
            // Claim the commit; if the caller already gave up, roll back (nothing kept, match paid).
            alive()
            committing.set(verdict)
            if (!state.compareAndSet(PENDING, COMMITTING)) throw IllegalStateException("abandoned")
            Decided(verdict, bookedSeason)
        }
    }

    /**
     * A forfeit in a voided ranked match still feeds the queue-ban escalation: +1 flee_count in one
     * atomic upsert (no read-modify-write over concurrent stat changes, every storage backend),
     * creating the row if the player had none for this format.
     */
    suspend fun recordVoidedForfeit(uuid: UUID, format: BattleFormat, seasonName: String) {
        ServiceLocator.formatStatsRepository.incrementFleeCount(uuid, format, seasonName)
    }

    /**
     * Run a short read with JDBC limits of its own (statement + socket timeout), so a stuck query
     * is aborted by the driver and gives its pooled connection back instead of only being
     * abandoned by a coroutine timeout.
     */
    private suspend fun <T> boundedRead(db: SqlDatabase, timeoutMs: Int, block: (Connection) -> T): T =
        db.withConnectionCancellable { conn ->
            // A cancelled caller (e.g. an abandoned evaluation running the migration) stops here,
            // before any statement, once the pool hands it a connection.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            val oldNet = try { conn.networkTimeout } catch (_: Exception) { null }
            try { conn.setNetworkTimeout(Runnable::run, timeoutMs) } catch (_: Exception) {}
            try {
                block(conn)
            } finally {
                if (oldNet != null) try { conn.setNetworkTimeout(Runnable::run, oldNet) } catch (_: Exception) {}
            }
        }

    private fun <T> Connection.listWithin(sql: String, timeoutS: Int, vararg args: Any?, map: (java.sql.ResultSet) -> T): List<T> =
        prepareStatement(sql).use { st ->
            st.queryTimeout = timeoutS
            args.forEachIndexed { i, a -> st.setObject(i + 1, a) }
            st.executeQuery().use { rs -> buildList { while (rs.next()) add(map(rs)) } }
        }

    /** Result of reading this match's stored row: found, confirmed absent, or unreadable. */
    private sealed class StoredRow {
        class Found(val verdict: Verdict) : StoredRow()
        object Absent : StoredRow()
        object Unknown : StoredRow()
    }

    /**
     * Run [block] in the mod scope and wait up to [timeoutMs]; when the wait ends without a result
     * the work is cancelled, so it stops waiting for a pool connection (cancellable pool wait) and
     * never competes with other matches' end handling after nobody needs its answer.
     */
    private suspend fun <T> awaitOrCancel(timeoutMs: Long, block: suspend () -> T): T? {
        val work = ServiceLocator.modScope.async { block() }
        return try {
            withTimeoutOrNull(timeoutMs) { work.await() }
        } finally {
            if (!work.isCompleted) work.cancel()
        }
    }

    private suspend fun readStoredRow(db: SqlDatabase, scope: String, matchId: UUID): StoredRow = try {
        val row = awaitOrCancel(STORED_READ_TIMEOUT_MS + 500L) {
            // Wrapped so "read OK, no row" (Absent) is told apart from "no answer in time" (null).
            Optional.ofNullable(
                boundedRead(db, STORED_READ_TIMEOUT_MS) { conn ->
                    conn.listWithin("SELECT voided, reason FROM ${logT(scope)} WHERE match_id = ?", STORED_READ_TIMEOUT_MS / 1000, matchId.toString()) { rs ->
                        val voided = rs.getInt("voided") == 1
                        val reason = runCatching { Reason.valueOf(rs.getString("reason")) }.getOrDefault(Reason.NONE)
                        Verdict(voided, if (voided) reason else Reason.NONE, 0, false)
                    }.firstOrNull()
                }
            )
        }
        when {
            row == null -> StoredRow.Unknown
            row.isPresent -> StoredRow.Found(row.get())
            else -> StoredRow.Absent
        }
    } catch (_: Exception) { StoredRow.Unknown }

    /** The stored decision of [matchId], or null if there is none or it cannot be read in time. */
    private suspend fun storedVerdict(db: SqlDatabase, scope: String, matchId: UUID): Verdict? =
        (readStoredRow(db, scope, matchId) as? StoredRow.Found)?.verdict

    private const val STORED_READ_TIMEOUT_MS = 3_000

    private const val PENDING = 0
    private const val COMMITTING = 1
    private const val ABANDONED = 2

    private fun Throwable.isConfirmedRollback(): Boolean {
        var t: Throwable? = this
        var depth = 0
        while (t != null && depth++ < 8) {
            if (t is CommitRolledBack) return true
            t = t.cause
        }
        return false
    }

    // Notice data only (bounded to the end handler's 2 s wait): JDBC limits so a stuck count frees
    // its pooled connection instead of holding it after the coroutine gave up.
    private suspend fun seasonFlags(db: SqlDatabase, scope: String, seasonName: String, uuid: UUID): Int =
        boundedRead(db, 2_000) { conn ->
            conn.listWithin(
                "SELECT COUNT(*) AS n FROM ${logT(scope)} WHERE season_name = ? AND voided = 1 AND (uuid_a = ? OR uuid_b = ?)",
                2, seasonName, uuid.toString(), uuid.toString()
            ) { it.getInt("n") }.firstOrNull() ?: 0
        }

    private fun countFlagsSql(scope: String) =
        "SELECT u, COUNT(*) AS n FROM (" +
            "SELECT uuid_a AS u FROM ${logT(scope)} WHERE season_name = ? AND voided = 1 " +
            "UNION ALL SELECT uuid_b AS u FROM ${logT(scope)} WHERE season_name = ? AND voided = 1" +
            ") t GROUP BY u"

    /**
     * Players who lose the season-end reward of [seasonName]. For a season that is no longer active
     * the list is computed once and frozen (snapshot), so every distribution / redistribution /
     * reconcile run uses the same list even if the threshold changes. Throws on database errors.
     */
    suspend fun retainedPlayers(seasonName: String, forPayout: Boolean, seasonAuthority: Boolean? = null): Map<UUID, Int> {
        val db = sqlDb() ?: run {
            // Non-SQL storage has no marks (nothing is retained), but the payout gates still hold
            // on every backend: only a closed season, only from the season authority.
            if (forPayout) {
                if (!ServiceLocator.seasonRepository.isClosedByName(seasonName)) throw IllegalStateException("season '$seasonName' is not closed: refusing to pay its rewards")
                if (!isRetentionAuthority(seasonAuthority)) throw IllegalStateException("only the '${retentionScope()}' servers may pay season rewards")
            }
            return emptyMap()
        }
        val scope = retentionScope()
        ensureSchema(db, scope)
        // Closed = at least one row of that name and none of them active (legacy duplicates too).
        val closed = db.queryOne(
            "SELECT COUNT(*) AS n, SUM(CASE WHEN is_active = TRUE THEN 1 ELSE 0 END) AS act FROM seasons WHERE name = ?",
            seasonName
        ) { it.getInt("n") > 0 && it.getInt("act") == 0 } ?: false
        if (forPayout) {
            // Every payout path: only production, only for a closed season, whatever the config.
            if (!closed) throw IllegalStateException("season '$seasonName' is not closed: refusing to pay its rewards")
            if (!isRetentionAuthority(seasonAuthority)) throw IllegalStateException("only the '${retentionScope()}' servers may pay season rewards")
        }
        // A frozen list always wins, whatever the config says now.
        readSnapshot(db, scope, seasonName)?.let { return it }
        val c = cfg
        val threshold = if (c.enabled) c.seasonRewardRetainAt else 0
        if (forPayout) {
            // First authorised payout freezes the list, an empty one too (guard off or threshold 0),
            // so turning retention on later can never shuffle places that were already paid.
            return retainedIn(db, scope, seasonName, threshold)
        }
        if (threshold <= 0) return emptyMap()
        return liveRetained(db, scope, seasonName, threshold)
    }

    private suspend fun liveRetained(db: SqlDatabase, scope: String, seasonName: String, threshold: Int): Map<UUID, Int> =
        db.queryList(countFlagsSql(scope), seasonName, seasonName) { rs ->
            UUID.fromString(rs.getString("u")) to rs.getInt("n")
        }.filter { it.second >= threshold }.toMap()

    private suspend fun readSnapshot(db: SqlDatabase, scope: String, seasonName: String): Map<UUID, Int>? {
        db.queryOne("SELECT season_name FROM ${snapDoneT(scope)} WHERE season_name = ?", seasonName) { it.getString(1) }
            ?: return null
        return db.queryList("SELECT uuid, flags FROM ${snapT(scope)} WHERE season_name = ?", seasonName) { rs ->
            UUID.fromString(rs.getString("uuid")) to rs.getInt("flags")
        }.toMap()
    }

    /**
     * Remember that [uuid] lost the reward of [lostRank] in [format], to tell him on his next join.
     * Throws on database errors: SeasonManager then counts the format as failed, so the startup
     * reconcile / redistribute retries it and the notice is never silently lost.
     */
    suspend fun recordRetention(seasonName: String, uuid: UUID, format: BattleFormat, lostRank: Int, flags: Int) {
        val db = sqlDb() ?: return
        val scope = retentionScope()
        ensureSchema(db, scope)
        val n = db.execute(
            "${insertIgnore(db)} ${retainedT(scope)} (season_name, uuid, format, lost_rank, flags, created_at, notified) " +
                "VALUES (?, ?, ?, ?, ?, ?, 0)",
            seasonName, uuid.toString(), format.name, lostRank, flags, System.currentTimeMillis()
        )
        if (n > 0) CobbleRankedMod.logger.warn("[WinTrade] Season reward RETAINED: $uuid ${format.name} puesto $lostRank ($flags partidas anuladas en $seasonName)")
    }

    /**
     * On join: tell the player about any retained season reward. The row is marked as told only
     * after the message reached a player who is online on this server, so a quick region switch
     * just shows it on the next join instead of losing it.
     */
    private const val JOIN_NOTICE_TIMEOUT_MS = 5_000

    suspend fun notifyRetentionOnJoin(uuid: UUID) {
        // No `enabled` check: a retention frozen while the guard was on still holds after it is
        // turned off, so its pending notice is still sent.
        val db = sqlDb() ?: return
        val server = ServiceLocator.server ?: return
        val scope = retentionScope()
        try {
            ensureSchema(db, scope)
            // JDBC-bounded (statement + socket timeout): a hung DB must not pin pool connections
            // that saves and rewards need, one per joining player.
            val rows = boundedRead(db, JOIN_NOTICE_TIMEOUT_MS) { conn ->
                conn.listWithin(
                    "SELECT season_name, format, lost_rank, flags FROM ${retainedT(scope)} WHERE uuid = ? AND notified = 0",
                    JOIN_NOTICE_TIMEOUT_MS / 1000, uuid.toString()
                ) { rs -> listOf(rs.getString("season_name"), rs.getString("format"), rs.getInt("lost_rank").toString(), rs.getInt("flags").toString()) }
            }
            for (r in rows) {
                val text = WinTradeMessages.retainedOnJoin(r[0], formatName(r[1]), r[2].toInt(), r[3].toInt())
                val sent = CompletableDeferred<Boolean>()
                server.execute {
                    val p = server.playerManager.getPlayer(uuid)
                    if (p != null && !p.isRemoved) { p.sendMessage(text); sent.complete(true) } else sent.complete(false)
                }
                if (withTimeoutOrNull(5_000) { sent.await() } != true) return
                boundedRead(db, JOIN_NOTICE_TIMEOUT_MS) { conn ->
                    conn.prepareStatement(
                        "UPDATE ${retainedT(scope)} SET notified = 1 WHERE season_name = ? AND uuid = ? AND format = ?"
                    ).use { st ->
                        st.queryTimeout = JOIN_NOTICE_TIMEOUT_MS / 1000
                        st.setString(1, r[0]); st.setString(2, uuid.toString()); st.setString(3, r[1])
                        st.executeUpdate()
                    }
                }
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[WinTrade] Could not check retained rewards for $uuid: ${e.message}")
        }
    }

    /** Staff view: voided matches per player in a season (this server's scope), most first. */
    suspend fun topFlagged(seasonName: String, limit: Int): List<Pair<UUID, Int>> {
        val db = sqlDb() ?: return emptyList()
        val scope = logScope() ?: return emptyList()
        ensureSchema(db, scope)
        return db.queryList(countFlagsSql(scope) + " ORDER BY n DESC LIMIT ${limit.coerceIn(1, 100)}", seasonName, seasonName) { rs ->
            UUID.fromString(rs.getString("u")) to rs.getInt("n")
        }
    }

    /** Staff view: one player's voided matches in a season (newest first). */
    suspend fun playerFlags(seasonName: String, uuid: UUID, limit: Int): List<Array<String>> {
        val db = sqlDb() ?: return emptyList()
        val scope = logScope() ?: return emptyList()
        ensureSchema(db, scope)
        return db.queryList(
            "SELECT uuid_a, uuid_b, winner_uuid, format, created_at, reason FROM ${logT(scope)} " +
                "WHERE season_name = ? AND voided = 1 AND (uuid_a = ? OR uuid_b = ?) ORDER BY created_at DESC LIMIT ${limit.coerceIn(1, 100)}",
            seasonName, uuid.toString(), uuid.toString()
        ) { rs ->
            arrayOf(rs.getString("uuid_a"), rs.getString("uuid_b"), rs.getString("winner_uuid"),
                rs.getString("format"), rs.getLong("created_at").toString(), rs.getString("reason"))
        }
    }

    /**
     * Staff self-test against the real database (`/rankedadmin wintrade prueba`), in a throw-away
     * reserved scope `zz<random>` so it never touches real marks: two fake players play 6 matches in the
     * active season; checks the limit, the season count, re-runs, closed seasons, the frozen
     * retention list and the notice row, then drops every row it wrote. Returns the failures.
     */
    suspend fun selfTest(): List<String> {
        val db = sqlDb() ?: return listOf("no SQL database")
        val c = cfg
        // Reserved namespace: real scopes can never start with "zz".
        val scope = "zz" + UUID.randomUUID().toString().replace("-", "").take(8)
        val season = db.queryOne("SELECT name FROM seasons WHERE is_active = TRUE ORDER BY id DESC LIMIT 1") { it.getString("name") }
            ?: return listOf("no hay temporada activa en la BD")
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        val (a, b) = if (p1.toString() < p2.toString()) p1 to p2 else p2 to p1
        val fails = mutableListOf<String>()
        val closedSeason = "WinTradeTest-${System.currentTimeMillis()}"
        suspend fun play(id: UUID, booking: Booking) =
            decideAndStore(db, scope, c, id, booking, BattleFormat.SINGLES, a, b, p1, false, AtomicInteger(PENDING))
        try {
            ensureSchema(db, scope)
            val verdicts = (1..6).map { play(UUID.randomUUID(), Booking.InSeason(season)).verdict }
            val max = c.maxMatchesPerPair
            val expectVoided = (1..6).map { max > 0 && it > max }
            verdicts.forEachIndexed { i, v ->
                if (v.voided != expectVoided[i]) fails += "partida ${i + 1}: anulada=${v.voided}, esperado ${expectVoided[i]}"
                if (v.pairMatches != i + 1) fails += "partida ${i + 1}: partidasPareja=${v.pairMatches}"
            }
            if (max in 1..6 && !verdicts[max - 1].lastRewarded) fails += "la partida $max no avisó de que era la última con premios"
            val voidedCount = expectVoided.count { it }
            val f1 = seasonFlags(db, scope, season, p1)
            if (f1 != voidedCount) fails += "marcas de temporada de p1=$f1, esperado $voidedCount"
            if (voidedCount > 0 && verdicts.last().msUntilReset <= 0) fails += "sin tiempo hasta que vuelva a contar"
            // Re-running the same match keeps one row and its first decision.
            val dup = UUID.randomUUID()
            val first = play(dup, Booking.InSeason(season)).verdict
            val again = play(dup, Booking.InSeason(season)).verdict
            if (first.voided != again.voided) fails += "repetir una partida cambió su decisión"
            val rows = db.queryOne("SELECT COUNT(*) AS n FROM ${logT(scope)} WHERE uuid_a = ?", a.toString()) { it.getInt("n") } ?: -1
            if (rows != 7) fails += "filas=$rows, esperado 7 (repetir una partida no debe duplicar)"
            // A closed (non-active) season never gains a mark.
            val closedMatch = UUID.randomUUID()
            val closed = play(closedMatch, Booking.InSeason(closedSeason))
            if (closed.season != null) fails += "partida de temporada cerrada guardada en '${closed.season}'"
            // Abandoned decisions leave no row.
            val gone = UUID.randomUUID()
            try {
                decideAndStore(db, scope, c, gone, Booking.InSeason(season), BattleFormat.SINGLES, a, b, p1, false, AtomicInteger(ABANDONED))
                fails += "una decisión abandonada no se deshizo"
            } catch (_: IllegalStateException) {}
            val goneRows = db.queryOne("SELECT COUNT(*) AS n FROM ${logT(scope)} WHERE match_id = ?", gone.toString()) { it.getInt("n") } ?: -1
            if (goneRows != 0) fails += "quedó fila de una decisión abandonada"
            // Frozen retention list: computed once for a non-active season, then never changes.
            repeat(5) { i ->
                db.execute(
                    "INSERT INTO ${logT(scope)} (match_id, season_name, uuid_a, uuid_b, winner_uuid, format, created_at, voided, reason) VALUES (?, ?, ?, ?, ?, ?, ?, 1, 'REPEAT')",
                    "t-$closedSeason-$i", closedSeason, a.toString(), b.toString(), p1.toString(), "SINGLES", 1L
                )
            }
            val frozen = retainedIn(db, scope, closedSeason, 5)
            if (p1 !in frozen || p2 !in frozen) fails += "lista de retenidos sin los 2 jugadores con 5 anuladas"
            db.execute("DELETE FROM ${logT(scope)} WHERE season_name = ?", closedSeason)
            val again2 = retainedIn(db, scope, closedSeason, 5)
            if (again2.keys != frozen.keys) fails += "la lista de retenidos cambió tras congelarse"
            db.execute(
                "${insertIgnore(db)} ${retainedT(scope)} (season_name, uuid, format, lost_rank, flags, created_at, notified) VALUES (?, ?, 'SINGLES', 1, 5, 0, 0)",
                closedSeason, p1.toString()
            )
            val dupRet = db.execute(
                "${insertIgnore(db)} ${retainedT(scope)} (season_name, uuid, format, lost_rank, flags, created_at, notified) VALUES (?, ?, 'SINGLES', 1, 5, 0, 0)",
                closedSeason, p1.toString()
            )
            if (dupRet != 0) fails += "el aviso de retención se duplicó"
            val reset = msUntilRewarded(listOf(1_000L, 2_000L, 3_000L), 4_000L, 10_000L, 3)
            if (reset != 8_000L) fails += "tiempo hasta volver a contar=$reset, esperado 8000"
        } catch (e: Exception) {
            fails += "excepción: ${e.message}"
        } finally {
            try {
                db.withConnection { conn ->
                    conn.createStatement().use { st ->
                        listOf(logT(scope), pairT(scope), retainedT(scope), snapT(scope), snapDoneT(scope))
                            .forEach { st.execute("DROP TABLE IF EXISTS $it") }
                    }
                }
                schemaReady -= scope
            } catch (e: Exception) {
                fails += "no se pudo limpiar el ámbito $scope: ${e.message}"
            }
        }
        CobbleRankedMod.logger.info("[WinTrade] autoprueba ${if (fails.isEmpty()) "OK" else "FALLA: " + fails.joinToString("; ")} (ámbito real: ${logScope()}, retención: ${retentionScope()})")
        return fails
    }

    /** Frozen retention list of a non-active season: computed and stored once, then only read. */
    private suspend fun retainedIn(db: SqlDatabase, scope: String, seasonName: String, threshold: Int): Map<UUID, Int> {
        tx(db) { conn ->
            val claimed = conn.update(
                "${insertIgnore(db)} ${snapDoneT(scope)} (season_name, threshold, created_at) VALUES (?, ?, ?)",
                seasonName, threshold, System.currentTimeMillis()
            )
            if (claimed == 1 && threshold > 0) {
                conn.list(countFlagsSql(scope), seasonName, seasonName) { rs -> rs.getString("u") to rs.getInt("n") }
                    .filter { it.second >= threshold }
                    .also { CobbleRankedMod.logger.info("[WinTrade] Retention list of '$seasonName' ($scope) frozen: ${it.size} player(s) at >= $threshold") }
                    .forEach { (u, n) -> conn.update("INSERT INTO ${snapT(scope)} (season_name, uuid, flags) VALUES (?, ?, ?)", seasonName, u, n) }
            }
        }
        return db.queryList("SELECT uuid, flags FROM ${snapT(scope)} WHERE season_name = ?", seasonName) { rs ->
            UUID.fromString(rs.getString("uuid")) to rs.getInt("flags")
        }.toMap()
    }

    internal fun formatName(format: String): String = when (format.uppercase()) {
        "SINGLES" -> "Individual"
        "DOUBLES" -> "Dobles"
        else -> format.lowercase().replaceFirstChar { it.uppercase() }
    }
}

object WinTradeMessages {
    private const val P = "§8[§cRanked§8] "

    fun duration(ms: Long): String {
        val totalMin = ((ms + 59_999) / 60_000).coerceAtLeast(1)
        val h = totalMin / 60
        val m = totalMin % 60
        return when {
            h > 0 && m > 0 -> "$h h $m min"
            h > 0 -> "$h h"
            else -> "$m min"
        }
    }

    fun voided(v: WinTradeGuard.Verdict, self: UUID, maxPerPair: Int, windowHours: Int, retainAt: Int): List<Text> {
        val lines = mutableListOf<Text>()
        lines += Text.literal("$P§c§lPARTIDA SIN PREMIOS")
        when (v.reason) {
            WinTradeGuard.Reason.SAME_IP -> {
                lines += Text.literal("$P§fLas dos cuentas se conectan desde la §emisma IP§f.")
                lines += Text.literal("$P§7Las partidas entre cuentas de la misma conexión no dan ELO, dinero, llaves, caramelos ni misiones (evita multicuentas).")
            }
            else -> {
                lines += Text.literal("$P§fYa habéis jugado §e${v.pairMatches - 1}§f partidas (ranked o casual) entre vosotros en las últimas §e$windowHours h§f (máximo §e$maxPerPair§f con premios).")
                lines += Text.literal("$P§7Esta partida no da ELO, dinero, llaves, caramelos ni misiones a ninguno de los dos.")
                if (v.msUntilReset > 0) {
                    lines += Text.literal("$P§7Entre vosotros vuelve a contar dentro de §f${duration(v.msUntilReset)}§7. Contra otros rivales cuenta con normalidad.")
                } else {
                    lines += Text.literal("$P§7Contra otros rivales cuenta con normalidad.")
                }
            }
        }
        val mine = v.seasonFlags[self] ?: 0
        if (retainAt > 0 && mine > 0) {
            val left = retainAt - mine
            lines += if (left > 0) {
                Text.literal("$P§6Llevas §e$mine§6 partida(s) anulada(s) esta temporada. Con §e$retainAt§6 pierdes el premio de fin de temporada.")
            } else {
                Text.literal("$P§cLlevas §e$mine§c partidas anuladas esta temporada: §lno recibirás el premio de fin de temporada§c.")
            }
        }
        return lines
    }

    fun lastRewarded(maxPerPair: Int, windowHours: Int): Text =
        Text.literal("$P§6Aviso: esta fue vuestra partida §e$maxPerPair§6 entre vosotros en §e$windowHours h§6. " +
            "Las siguientes entre los dos §lno darán ELO ni premios§6; contra otros rivales sí.")

    fun voidedTitle(): Text = Text.literal("§cSin ELO ni premios")

    fun retainedOnJoin(season: String, format: String, lostRank: Int, flags: Int): Text =
        Text.literal("$P§cNo has recibido el premio de §e$season§c ($format, puesto §e#$lostRank§c): " +
            "tuviste §e$flags§c partidas anuladas por jugar repetidamente contra el mismo rival o desde la misma IP (win trade).")
}
