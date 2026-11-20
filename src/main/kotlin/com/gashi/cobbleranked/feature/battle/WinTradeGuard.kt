package com.gashi.cobbleranked.feature.battle

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.infrastructure.database.sql.MySqlDialect
import com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Anti win-trading for ranked (Felix 2026-11-20).
 *
 * Two players farming each other (one lets the other win) used to collect ELO, the per-victory
 * money/key/candies and mission progress on every match: two real cases this season, 11-0 in two
 * days and 8-0 in 1.5 h, with the loser sitting on the 1000 ELO floor so feeding cost him nothing.
 *
 * Rules, checked when a match ends (before any ELO or reward is applied). Ranked, casual and random
 * matches all count: casual pays the same victory commands (money, key) as ranked.
 *  - The same pair may play [AntiWinTradeConfig.maxMatchesPerPair] ranked matches with rewards in a
 *    rolling [AntiWinTradeConfig.windowHours] window (any format). From the next one on, the match is
 *    VOIDED: no ELO, no victory/defeat commands, no missions, no stats, for both players.
 *  - Two accounts on the same IP never count (multi-accounts): voided from the first match.
 *  - The match that reaches the limit warns both players that it was the last one with rewards.
 *  - A player with [AntiWinTradeConfig.seasonRewardRetainAt] voided matches in a season loses the
 *    season-end reward (SeasonManager skips him; he is told on his next join).
 *
 * Every decision is stored in `wintrade_log` (shared MariaDB, so Kanto and Kalos count together).
 * If the database cannot be read the match is rated normally (fail open): an outage must never
 * take rewards from honest players.
 */
object WinTradeGuard {

    enum class Reason { NONE, REPEAT, SAME_IP }

    data class Verdict(
        val voided: Boolean,
        val reason: Reason,
        /** Ranked matches this pair has played in the window, this one included. */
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

    private val cfg get() = ServiceLocator.config.battle.antiWinTrade

    /** Last known IP per player, filled on join: a player who disconnected mid-match has no live IP. */
    private val lastIp = ConcurrentHashMap<UUID, String>()

    @Volatile private var schemaReady = false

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

    private fun ipOf(matchId: UUID, uuid: UUID): String? {
        matchIps[matchId]?.ips?.get(uuid)?.let { return it }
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

    private fun sqlDb(): SqlDatabase? = ServiceLocator.database as? SqlDatabase

    /** Keep the first row on a re-run (idempotent insert), in both dialects. */
    private fun insertIgnore(db: SqlDatabase): String =
        if (db.dialect is MySqlDialect) "INSERT IGNORE INTO" else "INSERT OR IGNORE INTO"

    private suspend fun ensureSchema(db: SqlDatabase) {
        if (schemaReady) return
        db.withConnection { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS wintrade_log (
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
                st.execute("CREATE INDEX IF NOT EXISTS idx_wintrade_pair ON wintrade_log(uuid_a, uuid_b, created_at)")
                st.execute("CREATE INDEX IF NOT EXISTS idx_wintrade_season ON wintrade_log(season_name, voided)")
                st.execute(
                    """
                    CREATE TABLE IF NOT EXISTS wintrade_retained (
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
            }
        }
        schemaReady = true
    }

    /**
     * Decide and record the match. Call once per finished match with a winner and a loser.
     *
     * [seasonName] = the season a ranked match is rated in; null = book it in the season active in
     * the shared DB right now (casual/random, or a ranked match whose season already closed), or in
     * no season when none is active (the pair limit and the IP rule still apply).
     *
     * One verdict decides both the payout and the stored row: the read phase is bounded by
     * [EVAL_TIMEOUT_MS] and writes nothing, so a timeout pays the match and leaves no trace; once a
     * verdict exists it is honoured even if storing it is slow or fails.
     */
    suspend fun evaluate(
        matchId: UUID,
        seasonName: String?,
        format: BattleFormat,
        winner: UUID,
        loser: UUID
    ): Verdict {
        val c = cfg
        if (!c.enabled) return Verdict.ALLOW
        val db = sqlDb() ?: return Verdict.ALLOW
        val ips = matchIps.remove(matchId)?.ips
        val ipW = ips?.get(winner) ?: ipOf(matchId, winner)
        val ipL = ips?.get(loser) ?: ipOf(matchId, loser)
        val sameIp = c.sameIpNeverCounts && ipW != null && ipW == ipL
        val (a, b) = if (winner.toString() < loser.toString()) winner to loser else loser to winner

        // 1) Read phase (no writes). await() is cancellable even when JDBC is not.
        val read = ServiceLocator.modScope.async { readPhase(db, c, matchId, seasonName, a, b, sameIp) }
        val decided = try {
            withTimeoutOrNull(EVAL_TIMEOUT_MS) { read.await() }
        } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[WinTrade] Could not evaluate match $matchId, rating it normally: ${e.message}")
            return Verdict.ALLOW
        }
        if (decided == null) {
            read.cancel()
            CobbleRankedMod.logger.warn("[WinTrade] Evaluation of match $matchId took over $EVAL_TIMEOUT_MS ms, rating it normally (nothing stored)")
            return Verdict.ALLOW
        }
        var verdict = decided.verdict

        // 2) Store it, tied to the season row (INSERT ... SELECT FROM seasons WHERE is_active): the
        //    season-close CAS on that row serialises with this insert, so a void lands either before
        //    the close (and the distribution, which runs after the close, sees it) or not in that
        //    season at all. The verdict above is final whatever happens here.
        if (!decided.alreadyStored) {
            val store = ServiceLocator.modScope.async {
                storeVerdict(db, matchId, decided.season, a, b, winner, format, verdict)
            }
            try {
                withTimeoutOrNull(STORE_TIMEOUT_MS) { store.await() }
                    ?: CobbleRankedMod.logger.warn("[WinTrade] Storing match $matchId is slow; verdict applied anyway")
            } catch (e: Exception) {
                CobbleRankedMod.logger.warn("[WinTrade] Could not store match $matchId (verdict applied anyway): ${e.message}")
            }
        }

        // 3) Notice data only: bounded, optional.
        val season = decided.season
        if (verdict.voided && season != null) {
            val flags = try {
                withTimeoutOrNull(2_000) {
                    ServiceLocator.modScope.async {
                        mapOf(winner to seasonFlags(db, season, winner), loser to seasonFlags(db, season, loser))
                    }.await()
                }
            } catch (e: Exception) { null }
            if (flags != null) verdict = verdict.copy(seasonFlags = flags)
        }

        CobbleRankedMod.logger.info(
            "[WinTrade] match=$matchId temporada=${season ?: "-"} formato=${format.name} ganador=$winner perdedor=$loser " +
                "partidasPareja=${verdict.pairMatches} mismaIp=$sameIp anulada=${verdict.voided} motivo=${verdict.reason}" +
                if (verdict.voided) " marcasTemporada=${verdict.seasonFlags.values.joinToString("/")}" else ""
        )
        return verdict
    }

    // Worst case 4 + 3 + 2 s of the end handler's 30 s budget; with a healthy DB a few ms.
    private const val EVAL_TIMEOUT_MS = 4_000L
    private const val STORE_TIMEOUT_MS = 3_000L

    private class Decided(val verdict: Verdict, val season: String?, val alreadyStored: Boolean)

    private suspend fun readPhase(
        db: SqlDatabase,
        c: com.gashi.cobbleranked.infrastructure.config.model.AntiWinTradeConfig,
        matchId: UUID,
        seasonName: String?,
        a: UUID,
        b: UUID,
        sameIp: Boolean
    ): Decided {
        ensureSchema(db)
        val season = seasonName ?: db.queryOne(
            "SELECT name FROM seasons WHERE is_active = TRUE ORDER BY id DESC LIMIT 1"
        ) { it.getString("name") }

        // Re-run of the same match: its first, stored decision stands.
        val stored = db.queryOne(
            "SELECT voided, reason FROM wintrade_log WHERE match_id = ?", matchId.toString()
        ) { rs -> (rs.getInt("voided") == 1) to rs.getString("reason") }

        val now = System.currentTimeMillis()
        val windowMs = c.windowHours.coerceAtLeast(1) * 3_600_000L
        // A pair can never be in two matches at once (each player is in one match), so this
        // count cannot race with another insert for the same pair.
        val times = db.queryList(
            "SELECT created_at FROM wintrade_log WHERE uuid_a = ? AND uuid_b = ? AND created_at > ? AND match_id <> ? " +
                "ORDER BY created_at ASC",
            a.toString(), b.toString(), now - windowMs, matchId.toString()
        ) { it.getLong("created_at") }

        var verdict = decide(times.size, sameIp, c.maxMatchesPerPair)
        if (stored != null) {
            val reason = runCatching { Reason.valueOf(stored.second) }.getOrDefault(Reason.NONE)
            verdict = verdict.copy(voided = stored.first, reason = if (stored.first) reason else Reason.NONE, lastRewarded = false)
        }
        if (verdict.voided && verdict.reason == Reason.REPEAT) {
            verdict = verdict.copy(msUntilReset = msUntilRewarded(times, now, windowMs, c.maxMatchesPerPair))
        }
        return Decided(verdict, season, stored != null)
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

    private suspend fun storeVerdict(
        db: SqlDatabase, matchId: UUID, season: String?, a: UUID, b: UUID, winner: UUID,
        format: BattleFormat, v: Verdict
    ) {
        val now = System.currentTimeMillis()
        val cols = "(match_id, season_name, uuid_a, uuid_b, winner_uuid, format, created_at, voided, reason)"
        val args = arrayOf<Any?>(matchId.toString(), season ?: "", a.toString(), b.toString(), winner.toString(),
            format.name, now, if (v.voided) 1 else 0, v.reason.name)
        val inserted = if (season != null) {
            db.execute(
                "${insertIgnore(db)} wintrade_log $cols SELECT ?, ?, ?, ?, ?, ?, ?, ?, ? FROM seasons " +
                    "WHERE name = ? AND is_active = TRUE",
                *args, season
            )
        } else 0
        if (inserted == 0) {
            // No active season (or it closed a moment ago): keep the pair history without a season,
            // so the pair limit still holds but no season count changes.
            args[1] = ""
            db.execute("${insertIgnore(db)} wintrade_log $cols VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", *args)
        }
    }

    private suspend fun seasonFlags(db: SqlDatabase, seasonName: String, uuid: UUID): Int =
        db.queryOne(
            "SELECT COUNT(*) AS n FROM wintrade_log WHERE season_name = ? AND voided = 1 AND (uuid_a = ? OR uuid_b = ?)",
            seasonName, uuid.toString(), uuid.toString()
        ) { it.getInt("n") } ?: 0

    /**
     * Players who lose the season-end reward: at least [AntiWinTradeConfig.seasonRewardRetainAt]
     * voided matches in [seasonName]. Throws on database errors so the caller can decide; an empty
     * set when the guard is off.
     */
    suspend fun retainedPlayers(seasonName: String): Map<UUID, Int> {
        val c = cfg
        if (!c.enabled || c.seasonRewardRetainAt <= 0) return emptyMap()
        val db = sqlDb() ?: return emptyMap()
        ensureSchema(db)
        val rows = db.queryList(
            "SELECT u, COUNT(*) AS n FROM (" +
                "SELECT uuid_a AS u FROM wintrade_log WHERE season_name = ? AND voided = 1 " +
                "UNION ALL SELECT uuid_b AS u FROM wintrade_log WHERE season_name = ? AND voided = 1" +
                ") t GROUP BY u",
            seasonName, seasonName
        ) { rs -> UUID.fromString(rs.getString("u")) to rs.getInt("n") }
        return rows.filter { it.second >= c.seasonRewardRetainAt }.toMap()
    }

    /** Remember that [uuid] lost the reward of [lostRank] in [format], to tell him on his next join. */
    /**
     * Throws on database errors: SeasonManager then counts the format as failed, so the startup
     * reconcile / redistribute retries it and the notice is never silently lost.
     */
    suspend fun recordRetention(seasonName: String, uuid: UUID, format: BattleFormat, lostRank: Int, flags: Int) {
        val db = sqlDb() ?: return
        ensureSchema(db)
        db.execute(
            "${insertIgnore(db)} wintrade_retained (season_name, uuid, format, lost_rank, flags, created_at, notified) " +
                "VALUES (?, ?, ?, ?, ?, ?, 0)",
            seasonName, uuid.toString(), format.name, lostRank, flags, System.currentTimeMillis()
        )
        CobbleRankedMod.logger.warn("[WinTrade] Season reward RETAINED: $uuid ${format.name} puesto $lostRank ($flags partidas anuladas en $seasonName)")
    }

    /**
     * On join: tell the player about any retained season reward. The row is marked as told only
     * after the message reached a player who is online on this server, so a quick region switch
     * just shows it on the next join instead of losing it.
     */
    suspend fun notifyRetentionOnJoin(uuid: UUID) {
        if (!cfg.enabled) return
        val db = sqlDb() ?: return
        val server = ServiceLocator.server ?: return
        try {
            ensureSchema(db)
            val rows = db.queryList(
                "SELECT season_name, format, lost_rank, flags FROM wintrade_retained WHERE uuid = ? AND notified = 0",
                uuid.toString()
            ) { rs -> listOf(rs.getString("season_name"), rs.getString("format"), rs.getInt("lost_rank").toString(), rs.getInt("flags").toString()) }
            for (r in rows) {
                val text = WinTradeMessages.retainedOnJoin(r[0], formatName(r[1]), r[2].toInt(), r[3].toInt())
                val sent = kotlinx.coroutines.CompletableDeferred<Boolean>()
                server.execute {
                    val p = server.playerManager.getPlayer(uuid)
                    if (p != null && !p.isRemoved) { p.sendMessage(text); sent.complete(true) } else sent.complete(false)
                }
                if (withTimeoutOrNull(5_000) { sent.await() } != true) return
                db.execute(
                    "UPDATE wintrade_retained SET notified = 1 WHERE season_name = ? AND uuid = ? AND format = ?",
                    r[0], uuid.toString(), r[1]
                )
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[WinTrade] Could not check retained rewards for $uuid: ${e.message}")
        }
    }

    /** Staff view: voided matches per player in a season, most first. */
    suspend fun topFlagged(seasonName: String, limit: Int): List<Pair<UUID, Int>> {
        val db = sqlDb() ?: return emptyList()
        ensureSchema(db)
        return db.queryList(
            "SELECT u, COUNT(*) AS n FROM (" +
                "SELECT uuid_a AS u FROM wintrade_log WHERE season_name = ? AND voided = 1 " +
                "UNION ALL SELECT uuid_b AS u FROM wintrade_log WHERE season_name = ? AND voided = 1" +
                ") t GROUP BY u ORDER BY n DESC LIMIT $limit",
            seasonName, seasonName
        ) { rs -> UUID.fromString(rs.getString("u")) to rs.getInt("n") }
    }

    /** Staff view: one player's voided matches in a season (newest first). */
    suspend fun playerFlags(seasonName: String, uuid: UUID, limit: Int): List<Array<String>> {
        val db = sqlDb() ?: return emptyList()
        ensureSchema(db)
        return db.queryList(
            "SELECT uuid_a, uuid_b, winner_uuid, format, created_at, reason FROM wintrade_log " +
                "WHERE season_name = ? AND voided = 1 AND (uuid_a = ? OR uuid_b = ?) ORDER BY created_at DESC LIMIT $limit",
            seasonName, uuid.toString(), uuid.toString()
        ) { rs ->
            arrayOf(rs.getString("uuid_a"), rs.getString("uuid_b"), rs.getString("winner_uuid"),
                rs.getString("format"), rs.getLong("created_at").toString(), rs.getString("reason"))
        }
    }

    /**
     * Staff self-test against the real database (`/rankedadmin wintrade prueba`): two fake players
     * play 6 matches in a throw-away season; checks the 3-match limit, the season count, retention
     * and the once-only join notice, then deletes every row it wrote. Returns the failures (empty = OK).
     */
    suspend fun selfTest(): List<String> {
        val db = sqlDb() ?: return listOf("no SQL database")
        ensureSchema(db)
        // The real active season: marks are only stored against an active season row.
        val season = db.queryOne("SELECT name FROM seasons WHERE is_active = TRUE ORDER BY id DESC LIMIT 1") { it.getString("name") }
            ?: return listOf("no hay temporada activa en la BD")
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        val fails = mutableListOf<String>()
        val saved = cfg
        try {
            val verdicts = (1..6).map { evaluate(UUID.randomUUID(), season, BattleFormat.SINGLES, p1, p2) }
            val expectVoided = if (saved.maxMatchesPerPair > 0) (1..6).map { it > saved.maxMatchesPerPair } else List(6) { false }
            verdicts.forEachIndexed { i, v ->
                if (v.voided != expectVoided[i]) fails += "partida ${i + 1}: anulada=${v.voided}, esperado ${expectVoided[i]}"
                if (v.pairMatches != i + 1) fails += "partida ${i + 1}: partidasPareja=${v.pairMatches}"
            }
            if (saved.maxMatchesPerPair in 1..6 && !verdicts[saved.maxMatchesPerPair - 1].lastRewarded) {
                fails += "la partida ${saved.maxMatchesPerPair} no avisó de que era la última con premios"
            }
            val voidedCount = expectVoided.count { it }
            val f1 = seasonFlags(db, season, p1)
            if (f1 != voidedCount) fails += "marcas de temporada de p1=$f1, esperado $voidedCount"
            if (voidedCount > 0 && verdicts.last().msUntilReset <= 0) fails += "sin tiempo hasta que vuelva a contar"
            // The same match id evaluated twice must not add a second row.
            val dup = UUID.randomUUID()
            evaluate(dup, season, BattleFormat.SINGLES, p1, p2)
            evaluate(dup, season, BattleFormat.SINGLES, p1, p2)
            val rows = db.queryOne("SELECT COUNT(*) AS n FROM wintrade_log WHERE uuid_a IN (?, ?)", p1.toString(), p2.toString()) { it.getInt("n") } ?: -1
            if (rows != 7) fails += "filas en wintrade_log=$rows, esperado 7 (repetir una partida no debe duplicar)"
            // A season that is not the active one never gains a mark (stored with no season).
            val closedMatch = UUID.randomUUID()
            evaluate(closedMatch, "WinTradeTest-cerrada", BattleFormat.SINGLES, p1, p2)
            val closedSeason = db.queryOne("SELECT season_name FROM wintrade_log WHERE match_id = ?", closedMatch.toString()) { it.getString("season_name") }
            if (closedSeason != "") fails += "partida de temporada cerrada guardada en '$closedSeason', esperado sin temporada"
            if (seasonFlags(db, "WinTradeTest-cerrada", p1) != 0) fails += "la temporada cerrada ganó marcas"
            val reset = msUntilRewarded(listOf(1_000L, 2_000L, 3_000L), 4_000L, 10_000L, 3)
            if (reset != 8_000L) fails += "tiempo hasta volver a contar=$reset, esperado 8000"
            val retained = retainedPlayers(season)
            val shouldRetain = saved.seasonRewardRetainAt in 1..seasonFlags(db, season, p1)
            if ((p1 in retained) != shouldRetain) fails += "retención p1=${p1 in retained}, esperado $shouldRetain"
            recordRetention(season, p1, BattleFormat.SINGLES, 1, 5)
            recordRetention(season, p1, BattleFormat.SINGLES, 1, 5)
            val claim1 = db.execute("UPDATE wintrade_retained SET notified = 1 WHERE season_name = ? AND uuid = ? AND notified = 0", season, p1.toString())
            val claim2 = db.execute("UPDATE wintrade_retained SET notified = 1 WHERE season_name = ? AND uuid = ? AND notified = 0", season, p1.toString())
            if (claim1 != 1 || claim2 != 0) fails += "aviso de retención reclamado $claim1/$claim2, esperado 1/0"
        } catch (e: Exception) {
            fails += "excepción: ${e.message}"
        } finally {
            try {
                db.execute("DELETE FROM wintrade_log WHERE uuid_a IN (?, ?) OR uuid_b IN (?, ?)", p1.toString(), p2.toString(), p1.toString(), p2.toString())
                db.execute("DELETE FROM wintrade_retained WHERE uuid IN (?, ?)", p1.toString(), p2.toString())
            } catch (e: Exception) {
                fails += "no se pudo limpiar $season: ${e.message}"
            }
        }
        CobbleRankedMod.logger.info("[WinTrade] autoprueba ${if (fails.isEmpty()) "OK" else "FALLA: " + fails.joinToString("; ")}")
        return fails
    }

    internal fun formatName(format: String): String = when (format.uppercase()) {
        "SINGLES" -> "Individual"
        "DOUBLES" -> "Dobles"
        else -> format.lowercase().replaceFirstChar { it.uppercase() }
    }
}

/** Player-facing texts (Spanish, remaining time, never a clock time). */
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
