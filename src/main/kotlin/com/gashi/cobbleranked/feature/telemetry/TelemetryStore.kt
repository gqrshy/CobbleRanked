package com.gashi.cobbleranked.feature.telemetry

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.sql.Connection
import java.sql.Types
import java.util.zip.GZIPOutputStream

/**
 * 2.4.0 · SQL of the match telemetry (anti win-trade plan v2, §2 tables `match`, `match_log`, `score`,
 * `review`, `writers`). Plain JDBC on a connection the caller owns, parameterized only; table names come
 * from a validated scope (`[a-z0-9_]{1,16}`). Works on MariaDB and on SQLite (tests).
 *
 * The mod writes `match`, `match_log` and `writers`; `score` and `review` are created here so the bot
 * (read-only in phase 1, insert-only from phase 2) finds them, and stay untouched by the mod in phase 1.
 */
object TelemetryStore {

    /** 2.4.15 · a_team / b_team width: 6 ids of up to MatchSnapshot.TEAM_ID_MAX chars plus quotes, commas and brackets. */
    const val TEAM_COL = 512

    private val SCOPE_RX = Regex("[a-z0-9_]{1,16}")
    const val STATEMENT_TIMEOUT_S = 5
    const val LOG_MAX_BYTES = 256 * 1024

    fun matchT(s: String) = "wt_${check(s)}_match"
    fun logT(s: String) = "wt_${check(s)}_match_log"
    fun scoreT(s: String) = "wt_${check(s)}_score"
    fun reviewT(s: String) = "wt_${check(s)}_review"
    fun writersT(s: String) = "wt_${check(s)}_writers"
    fun seasonClosedT(s: String) = "wt_${check(s)}_season_closed"

    private fun check(s: String): String {
        require(SCOPE_RX.matches(s)) { "invalid scope '$s'" }
        return s
    }

    fun createSchema(conn: Connection, scope: String, mysql: Boolean) {
        val autoInc = if (mysql) "BIGINT NOT NULL AUTO_INCREMENT" else "INTEGER"
        val blob = if (mysql) "MEDIUMBLOB" else "BLOB"
        conn.createStatement().use { st ->
            st.queryTimeout = 10
            fun participant(p: String) =
                "${p}_alive INT NULL, ${p}_team_size INT NULL, ${p}_hp_pct INT NULL, ${p}_team VARCHAR($TEAM_COL) NULL, " +
                    "${p}_rank INT NULL, ${p}_elo INT NULL, ${p}_elo_after INT NULL, ${p}_delta INT NULL"
            st.execute(
                "CREATE TABLE IF NOT EXISTS ${matchT(scope)} (" +
                    (if (mysql) "seq BIGINT NOT NULL AUTO_INCREMENT, " else "seq INTEGER NULL, ") +
                    "match_id VARCHAR(64) NOT NULL PRIMARY KEY, battle_id VARCHAR(36) NULL, " +
                    "season_started VARCHAR(64) NULL, season_v1 VARCHAR(64) NULL, format VARCHAR(32) NULL, " +
                    "type VARCHAR(16) NULL, region VARCHAR(64) NULL, started_at BIGINT NULL, ended_at BIGINT NOT NULL, " +
                    "season_end_scheduled BIGINT NULL, turns INT NULL, end_reason VARCHAR(16) NOT NULL, " +
                    "had_battle TINYINT NOT NULL, uuid_a VARCHAR(36) NOT NULL, uuid_b VARCHAR(36) NOT NULL, " +
                    "winner_uuid VARCHAR(36) NULL, ${participant("a")}, ${participant("b")}, top10_elo INT NULL, " +
                    "voided_v1 TINYINT NULL, void_reason_v1 VARCHAR(16) NULL, log_stats TEXT NULL, " +
                    "created_at BIGINT NOT NULL, outcome VARCHAR(8) NULL, matched_at BIGINT NULL" +
                    (if (mysql) ", UNIQUE KEY uq_${scope}_wtm_seq (seq)" else "") +
                    ")"
            )
            index(st, "CREATE INDEX idx_${scope}_wtm_pair ON ${matchT(scope)}(uuid_a, uuid_b, ended_at)")
            index(st, "CREATE INDEX idx_${scope}_wtm_end ON ${matchT(scope)}(ended_at)")
            // 2.4.4 · /rankedadmin historial without a rival reads each side through its own index.
            index(st, "CREATE INDEX idx_${scope}_wtm_ua ON ${matchT(scope)}(uuid_a, ended_at)")
            index(st, "CREATE INDEX idx_${scope}_wtm_ub ON ${matchT(scope)}(uuid_b, ended_at)")
            index(st, "CREATE INDEX idx_${scope}_wtm_season ON ${matchT(scope)}(season_started, format, ended_at)")
            st.execute(
                "CREATE TABLE IF NOT EXISTS ${logT(scope)} (match_id VARCHAR(64) NOT NULL PRIMARY KEY, " +
                    "created_at BIGINT NOT NULL, source VARCHAR(16) NOT NULL, log $blob NOT NULL, " +
                    "truncated TINYINT NOT NULL, sha256 CHAR(64) NULL)"
            )
            index(st, "CREATE INDEX idx_${scope}_wtml_created ON ${logT(scope)}(created_at)")
            st.execute(
                "CREATE TABLE IF NOT EXISTS ${scoreT(scope)} (match_id VARCHAR(64) NOT NULL, rules_version INT NOT NULL, " +
                    "score TINYINT NOT NULL, signals TEXT NULL, scored_at BIGINT NOT NULL, PRIMARY KEY (match_id, rules_version))"
            )
            st.execute(
                "CREATE TABLE IF NOT EXISTS ${reviewT(scope)} (" +
                    (if (mysql) "id $autoInc PRIMARY KEY, " else "id INTEGER PRIMARY KEY AUTOINCREMENT, ") +
                    "interaction_id VARCHAR(64) NOT NULL, scope_season VARCHAR(64) NOT NULL, target VARCHAR(64) NOT NULL, " +
                    "action VARCHAR(16) NOT NULL, expected_version INT NULL, staff_id VARCHAR(48) NOT NULL, " +
                    "staff_name VARCHAR(64) NULL, reason VARCHAR(255) NULL, created_at BIGINT NOT NULL, " +
                    "applied_at BIGINT NULL, result VARCHAR(32) NULL, applied_by VARCHAR(64) NULL" +
                    (if (mysql) ", UNIQUE KEY uq_${scope}_wtr_inter (interaction_id)" else ", UNIQUE (interaction_id)") +
                    ")"
            )
            index(st, "CREATE INDEX idx_${scope}_wtr_pending ON ${reviewT(scope)}(applied_at, id)")
            st.execute(
                "CREATE TABLE IF NOT EXISTS ${writersT(scope)} (server_id VARCHAR(64) NOT NULL PRIMARY KEY, " +
                    "scope VARCHAR(16) NOT NULL, version VARCHAR(32) NOT NULL, heartbeat_at BIGINT NOT NULL)"
            )
            st.execute(
                "CREATE TABLE IF NOT EXISTS ${seasonClosedT(scope)} (season_name VARCHAR(64) NOT NULL PRIMARY KEY, " +
                    "closed_at BIGINT NOT NULL)"
            )
        }
        migrate(conn, scope, mysql)
    }

    /**
     * 2.4.2 · Tables created by 2.4.0/2.4.1 (Pruebas only): add match.outcome, make match_log.sha256 nullable
     * (unknown when the protocol was cut at capture). 2.4.4 · add match.matched_at. Safe to re-run: each change only when still missing.
     */
    private fun migrate(conn: Connection, scope: String, mysql: Boolean) = migrate(conn, scope, mysql) { t, c -> columnInfo(conn, mysql, t, c) }

    /** What the migration needs to know of one existing column. */
    internal class ColInfo(val nullable: Boolean, val size: Int?)

    /**
     * 2.4.16 · One plain, parameterised query per column (information_schema on MariaDB, pragma_table_info on
     * SQLite), so it goes through the telemetry gate like any statement. Driver metadata calls (getColumns) are not
     * used: Connector/J runs several queries inside one of them, past a single gate check.
     */
    internal fun columnInfo(conn: Connection, mysql: Boolean, table: String, col: String): ColInfo? {
        val sql = if (mysql)
            "SELECT IS_NULLABLE, CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS " +
                "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?"
        else
            "SELECT CASE WHEN \"notnull\" = 1 THEN 'NO' ELSE 'YES' END, type FROM pragma_table_info(?) WHERE lower(name) = lower(?)"
        return conn.prepareStatement(sql).use { ps ->
            ps.queryTimeout = 10
            ps.setString(1, table); ps.setString(2, col)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                val nullable = rs.getString(1) == "YES"
                val size = if (mysql) rs.getLong(2).takeUnless { rs.wasNull() }?.toInt()
                    else rs.getString(2)?.let { Regex("""\((\d+)\)""").find(it)?.groupValues?.get(1)?.toInt() }
                ColInfo(nullable, size)
            }
        }
    }

    /** [info] is the column lookup (tests pass their own to check the MariaDB-only steps). */
    internal fun migrate(conn: Connection, scope: String, mysql: Boolean, info: (String, String) -> ColInfo?) {
        conn.createStatement().use { st ->
            st.queryTimeout = 10
            if (info(matchT(scope), "outcome") == null) st.execute("ALTER TABLE ${matchT(scope)} ADD COLUMN outcome VARCHAR(8) NULL")
            // 2.4.4 · started_at is now the battle creation; the matching time moved to its own column.
            if (info(matchT(scope), "matched_at") == null) st.execute("ALTER TABLE ${matchT(scope)} ADD COLUMN matched_at BIGINT NULL")
            if (mysql) {
                if (info(logT(scope), "sha256")?.nullable == false) st.execute("ALTER TABLE ${logT(scope)} MODIFY sha256 CHAR(64) NULL")
                // 2.4.5 · region holds the full server id (writers keeps up to 64 chars).
                if ((info(matchT(scope), "region")?.size ?: 64) < 64) st.execute("ALTER TABLE ${matchT(scope)} MODIFY region VARCHAR(64) NULL")
                // 2.4.15 · Team ids are kept whole: the team columns grow to TEAM_COL.
                for (p in listOf("a", "b")) {
                    if ((info(matchT(scope), "${p}_team")?.size ?: TEAM_COL) < TEAM_COL)
                        st.execute("ALTER TABLE ${matchT(scope)} MODIFY ${p}_team VARCHAR($TEAM_COL) NULL")
                }
            }
        }
        moveOldMatchingTimes(conn, scope)
    }

    /**
     * Rows written before 2.4.4 kept the MATCHING time in started_at: move it to matched_at and leave the battle
     * start unknown (NULL), so no duration is read off the preparation. Every 2.4.4+ row has matched_at. 2.4.5 ·
     * A plain (non-locking) SELECT finds them first; when there are none nothing is written. The old rows are
     * then moved in batches of 500 by primary key, never one UPDATE over the whole table. Safe to re-run.
     */
    internal fun moveOldMatchingTimes(conn: Connection, scope: String) {
        val m = matchT(scope)
        while (true) {
            val ids = conn.prepareStatement("SELECT match_id FROM $m WHERE matched_at IS NULL AND started_at IS NOT NULL LIMIT 500").use { st ->
                st.queryTimeout = 30
                st.executeQuery().use { rs -> val l = ArrayList<String>(); while (rs.next()) l += rs.getString(1); l }
            }
            if (ids.isEmpty()) return
            conn.prepareStatement(
                "UPDATE $m SET matched_at = started_at, started_at = NULL WHERE matched_at IS NULL AND match_id IN (${ids.joinToString(",") { "?" }})"
            ).use { st ->
                st.queryTimeout = 30
                ids.forEachIndexed { i, id -> st.setString(i + 1, id) }
                st.executeUpdate()
            }
            if (ids.size < 500) return
        }
    }

    /** Only the writers table (the heartbeat must work even while the rest of the schema is failing). */
    fun createWritersTable(conn: Connection, scope: String, mysql: Boolean) {
        conn.createStatement().use { st ->
            st.queryTimeout = 10
            st.execute(
                "CREATE TABLE IF NOT EXISTS ${writersT(scope)} (server_id VARCHAR(64) NOT NULL PRIMARY KEY, " +
                    "scope VARCHAR(16) NOT NULL, version VARCHAR(32) NOT NULL, heartbeat_at BIGINT NOT NULL)"
            )
        }
    }

    /**
     * Retention (plan §3.1), step 1: record the close of every season the shared `seasons` table shows as
     * inactive and that is not recorded yet. 2.4.3 · Two statements, never `INSERT … SELECT FROM seasons`:
     * under REPEATABLE READ that form takes shared locks on the `seasons` rows it reads, and the season
     * rotation and the v1 verdict lock those same rows. A plain autocommit SELECT is a consistent read (no
     * locks); the close time comes from [clock] AFTER that read, so it is never earlier than the real close.
     * INSERT IGNORE into the telemetry table only, safe to re-run. Returns the seasons recorded now.
     */
    /** 2.4.13 · [alive] false (stop ordered) = no further DELETE or INSERT is sent. */
    fun markClosedSeasons(
        conn: Connection, scope: String, mysql: Boolean, alive: () -> Boolean = { true },
        clock: () -> Long = System::currentTimeMillis
    ): Int {
        // 2.4.4 · Closed BY NAME, as SqlSeasonRepository.isClosedByName: every row of the name inactive (legacy
        // duplicates exist). A name with any active row is still running: a close recorded for it earlier is
        // dropped, so its clock starts again at the real close.
        val (closed, running) = seasonStates(conn)
        if (!alive()) return 0
        if (running.isNotEmpty()) {
            conn.prepareStatement("DELETE FROM ${seasonClosedT(scope)} WHERE season_name IN (${running.joinToString(",") { "?" }})").use { st ->
                st.queryTimeout = 30
                running.forEachIndexed { i, n -> st.setString(i + 1, n.take(64)) }
                st.executeUpdate()
            }
        }
        if (closed.isEmpty()) return 0
        val seen = clock()
        val verb = if (mysql) "INSERT IGNORE INTO" else "INSERT OR IGNORE INTO"
        var n = 0
        conn.prepareStatement("$verb ${seasonClosedT(scope)} (season_name, closed_at) VALUES (?, ?)").use { st ->
            st.queryTimeout = 30
            for (name in closed) {
                if (!alive()) break
                st.setString(1, name.take(64)); st.setLong(2, seen)
                n += st.executeUpdate()
            }
        }
        return n
    }

    /**
     * (names closed by name, names with an active row), from ONE plain autocommit SELECT on `seasons` (a
     * consistent read, no row locks; the grouping happens here, not in SQL).
     */
    private fun seasonStates(conn: Connection): Pair<List<String>, List<String>> {
        val active = LinkedHashMap<String, Boolean>()
        conn.prepareStatement("SELECT name, is_active FROM seasons").use { st ->
            st.queryTimeout = 30
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    val n = rs.getString(1) ?: continue
                    val a = rs.getBoolean(2)
                    active[n] = (active[n] ?: false) || a
                }
            }
        }
        return active.filterValues { !it }.keys.toList() to active.filterValues { it }.keys.toList()
    }

    /**
     * Step 2: seasons recorded as closed before [before] (their logs are past retention). 2.4.4 · Checked again
     * by name against `seasons` at purge time: a name with an active row (or gone from `seasons`) is never purged here.
     */
    fun seasonsClosedBefore(conn: Connection, scope: String, before: Long): List<String> {
        val recorded = conn.prepareStatement("SELECT season_name FROM ${seasonClosedT(scope)} WHERE closed_at < ? ORDER BY closed_at").use { st ->
            st.queryTimeout = 30
            st.setLong(1, before)
            st.executeQuery().use { rs -> val l = ArrayList<String>(); while (rs.next()) l += rs.getString(1); l }
        }
        if (recorded.isEmpty()) return recorded
        val closed = seasonStates(conn).first.toHashSet()
        return recorded.filter { it in closed }
    }

    /**
     * Step 3: delete at most [batch] protocol logs of [season] (by match_id: works on MariaDB and SQLite);
     * [season] null = logs whose match row has no season or is missing, older than [olderThan]. Returns the
     * rows deleted (< batch = nothing left).
     */
    fun purgeBatch(conn: Connection, scope: String, season: String?, olderThan: Long, batch: Int, alive: () -> Boolean = { true }): Int {
        val select = if (season != null)
            "SELECT l.match_id FROM ${logT(scope)} l JOIN ${matchT(scope)} m ON m.match_id = l.match_id WHERE m.season_started = ? LIMIT $batch"
        else
            "SELECT l.match_id FROM ${logT(scope)} l LEFT JOIN ${matchT(scope)} m ON m.match_id = l.match_id " +
                "WHERE (m.match_id IS NULL OR m.season_started IS NULL) AND l.created_at < ? LIMIT $batch"
        val ids = conn.prepareStatement(select).use { st ->
            st.queryTimeout = 30
            if (season != null) st.setString(1, season) else st.setLong(1, olderThan)
            st.executeQuery().use { rs -> val l = ArrayList<String>(); while (rs.next()) l += rs.getString(1); l }
        }
        // 2.4.13 · Stop ordered while the SELECT ran: nothing is deleted.
        if (ids.isEmpty() || !alive()) return 0
        conn.prepareStatement("DELETE FROM ${logT(scope)} WHERE match_id IN (${ids.joinToString(",") { "?" }})").use { st ->
            st.queryTimeout = 30
            ids.forEachIndexed { i, id -> st.setString(i + 1, id) }
            st.executeUpdate()
        }
        return ids.size
    }

    private fun index(st: java.sql.Statement, sql: String) {
        try { st.execute(sql) } catch (e: java.sql.SQLException) {
            val m = e.message ?: ""
            if (e.errorCode != 1061 && !m.contains("already exists", true) && !m.contains("Duplicate key name", true)) throw e
        }
    }

    /** Values delivered after the snapshot (v1 verdict, ELO confirmed by EndHandler). */
    data class Extras(
        val seasonV1: String? = null,
        val voidedV1: Boolean? = null,
        val voidReasonV1: String? = null,
        val elo: Map<String, Pair<Int, Int>> = emptyMap()   // uuid -> (eloAfter, delta)
    )

    /** INSERT IGNORE of one match row. Returns true when the row is new. */
    fun insertMatch(conn: Connection, scope: String, mysql: Boolean, s: MatchSnapshot, x: Extras, logStats: String?, now: Long): Boolean {
        val cols = listOf(
            "match_id", "battle_id", "season_started", "season_v1", "format", "type", "region", "started_at", "ended_at",
            "season_end_scheduled", "turns", "end_reason", "had_battle", "uuid_a", "uuid_b", "winner_uuid",
            "a_alive", "a_team_size", "a_hp_pct", "a_team", "a_rank", "a_elo", "a_elo_after", "a_delta",
            "b_alive", "b_team_size", "b_hp_pct", "b_team", "b_rank", "b_elo", "b_elo_after", "b_delta",
            "top10_elo", "voided_v1", "void_reason_v1", "log_stats", "created_at", "outcome", "matched_at"
        )
        val ea = x.elo[s.a.uuid]
        val eb = x.elo[s.b.uuid]
        val vals: List<Any?> = listOf(
            s.matchId, s.battleId, s.seasonStarted, x.seasonV1, s.format, s.type, s.region, s.startedAt, s.endedAt,
            s.seasonEndScheduled, s.turns, s.endReason.take(16), if (s.hadBattle) 1 else 0, s.a.uuid, s.b.uuid, s.winnerUuid,
            s.a.alive, s.a.teamSize, s.a.hpPct, s.a.team, s.a.rank, s.a.elo, ea?.first, ea?.second,
            s.b.alive, s.b.teamSize, s.b.hpPct, s.b.team, s.b.rank, s.b.elo, eb?.first, eb?.second,
            s.top10Elo, x.voidedV1?.let { if (it) 1 else 0 }, x.voidReasonV1?.take(16), logStats, now, s.outcome, s.matchedAt
        )
        val verb = if (mysql) "INSERT IGNORE INTO" else "INSERT OR IGNORE INTO"
        val sql = "$verb ${matchT(scope)} (${cols.joinToString(",")}) VALUES (${cols.joinToString(",") { "?" }})"
        return conn.prepareStatement(sql).use { st ->
            st.queryTimeout = STATEMENT_TIMEOUT_S
            vals.forEachIndexed { i, v -> bind(st, i + 1, v) }
            st.executeUpdate() > 0
        }
    }

    /** [sha256] null = unknown (the protocol was cut at capture: the full text was never kept). */
    data class PackedLog(val gz: ByteArray, val truncated: Boolean, val sha256: String?)

    /**
     * Gzip of the full protocol text, at most [LOG_MAX_BYTES] compressed; over that, the oldest lines are
     * dropped (cut from the beginning) until it fits. sha256 is always of the FULL text given here; the caller
     * sets it to null when that text is itself only the tail of the protocol (cut at capture).
     */
    fun pack(lines: List<String>, maxBytes: Int = LOG_MAX_BYTES): PackedLog {
        val full = lines.joinToString("\n")
        val sha = MessageDigest.getInstance("SHA-256").digest(full.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        var text = full
        var truncated = false
        var gz = gzip(text)
        while (gz.size > maxBytes && text.isNotEmpty()) {
            truncated = true
            // Keep the newer half until it fits (log2 steps, never a loop per line).
            text = text.substring(text.length / 2).let { t -> t.substringAfter('\n', t) }
            gz = gzip(text)
        }
        return PackedLog(gz, truncated, sha)
    }

    private fun gzip(s: String): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(s.toByteArray(Charsets.UTF_8)) }
        return bos.toByteArray()
    }

    fun insertLog(conn: Connection, scope: String, mysql: Boolean, matchId: String, source: String, p: PackedLog, now: Long): Boolean {
        val verb = if (mysql) "INSERT IGNORE INTO" else "INSERT OR IGNORE INTO"
        return conn.prepareStatement(
            "$verb ${logT(scope)} (match_id, created_at, source, log, truncated, sha256) VALUES (?,?,?,?,?,?)"
        ).use { st ->
            st.queryTimeout = STATEMENT_TIMEOUT_S
            st.setString(1, matchId); st.setLong(2, now); st.setString(3, source)
            st.setBytes(4, p.gz); st.setInt(5, if (p.truncated) 1 else 0); if (p.sha256 != null) st.setString(6, p.sha256) else st.setNull(6, Types.CHAR)
            st.executeUpdate() > 0
        }
    }

    fun heartbeat(conn: Connection, scope: String, mysql: Boolean, serverId: String, version: String, now: Long) {
        val sql = if (mysql) {
            "INSERT INTO ${writersT(scope)} (server_id, scope, version, heartbeat_at) VALUES (?,?,?,?) " +
                "ON DUPLICATE KEY UPDATE scope = VALUES(scope), version = VALUES(version), heartbeat_at = VALUES(heartbeat_at)"
        } else {
            "INSERT INTO ${writersT(scope)} (server_id, scope, version, heartbeat_at) VALUES (?,?,?,?) " +
                "ON CONFLICT(server_id) DO UPDATE SET scope = excluded.scope, version = excluded.version, heartbeat_at = excluded.heartbeat_at"
        }
        conn.prepareStatement(sql).use { st ->
            st.queryTimeout = STATEMENT_TIMEOUT_S
            st.setString(1, serverId.take(64)); st.setString(2, scope); st.setString(3, version.take(32)); st.setLong(4, now)
            st.executeUpdate()
        }
    }

    /**
     * Purge protocol logs older than [olderThan] (ms), [batch] rows per statement, at most [maxBatches]
     * statements. Returns the rows deleted. The caller computes the cut-off (current season start or
     * last closed season end + keep days, whichever is older).
     */
    fun purgeLogs(conn: Connection, scope: String, mysql: Boolean, olderThan: Long, batch: Int = 2000, maxBatches: Int = 50): Int {
        var total = 0
        repeat(maxBatches) {
            val n = conn.prepareStatement(
                if (mysql) "DELETE FROM ${logT(scope)} WHERE created_at < ? LIMIT $batch"
                else "DELETE FROM ${logT(scope)} WHERE match_id IN (SELECT match_id FROM ${logT(scope)} WHERE created_at < ? LIMIT $batch)"
            ).use { st ->
                st.queryTimeout = 30
                st.setLong(1, olderThan)
                st.executeUpdate()
            }
            total += n
            if (n < batch) return total
        }
        return total
    }

    data class HistRow(
        val matchId: String, val endedAt: Long, val startedAt: Long?, val format: String?, val type: String?,
        val endReason: String, val turns: Int?, val hadBattle: Boolean, val uuidA: String, val uuidB: String, val winner: String?,
        val aHp: Int?, val bHp: Int?, val aDelta: Int?, val bDelta: Int?, val voidedV1: Boolean?, val score: Int?,
        /** WIN / DRAW / NONE as decided by the close; null for rows written before 2.4.2 (ambiguous). */
        val outcome: String? = null
    )

    /** Last [n] matches of [uuid] (optionally only against [rival]), newest first, with the latest bot score. */
    fun history(conn: Connection, scope: String, uuid: String, rival: String?, n: Int): List<HistRow> {
        val m = matchT(scope)
        require(rival == null || rival != uuid) { "rival = player" }
        val cols = "match_id, ended_at, started_at, format, type, end_reason, turns, had_battle, uuid_a, uuid_b, " +
            "winner_uuid, a_hp_pct, b_hp_pct, a_delta, b_delta, voided_v1, outcome"
        // 2.4.4 · Without a rival each side is read through its own (uuid, ended_at) index, at most n rows per
        // side, then merged and cut to n: never an OR that walks the whole table.
        val rows = if (rival != null) "SELECT $cols FROM $m WHERE uuid_a = ? AND uuid_b = ? ORDER BY ended_at DESC LIMIT ?"
            else "SELECT * FROM (SELECT $cols FROM $m WHERE uuid_a = ? ORDER BY ended_at DESC LIMIT ?) ha " +
                "UNION ALL SELECT * FROM (SELECT $cols FROM $m WHERE uuid_b = ? ORDER BY ended_at DESC LIMIT ?) hb"
        val sql = "SELECT u.*, (SELECT s.score FROM ${scoreT(scope)} s WHERE s.match_id = u.match_id ORDER BY s.rules_version DESC LIMIT 1) AS score " +
            "FROM ($rows) u ORDER BY u.ended_at DESC LIMIT ?"
        val lim = n.coerceIn(1, 50)
        return conn.prepareStatement(sql).use { st ->
            st.queryTimeout = STATEMENT_TIMEOUT_S
            var i = 1
            if (rival != null) {
                // The pair is stored ordered by uuid string (uuid_a < uuid_b), as in MatchSnapshot.build.
                val (x, y) = listOf(uuid, rival).sorted()
                st.setString(i++, x); st.setString(i++, y); st.setInt(i++, lim)
            } else { st.setString(i++, uuid); st.setInt(i++, lim); st.setString(i++, uuid); st.setInt(i++, lim) }
            st.setInt(i, lim)
            st.executeQuery().use { rs ->
                fun int(c: String): Int? = rs.getInt(c).let { if (rs.wasNull()) null else it }
                fun long(c: String): Long? = rs.getLong(c).let { if (rs.wasNull()) null else it }
                val out = ArrayList<HistRow>()
                while (rs.next()) out += HistRow(
                    rs.getString("match_id"), rs.getLong("ended_at"), long("started_at"), rs.getString("format"),
                    rs.getString("type"), rs.getString("end_reason"), int("turns"), int("had_battle") == 1, rs.getString("uuid_a"),
                    rs.getString("uuid_b"), rs.getString("winner_uuid"), int("a_hp_pct"), int("b_hp_pct"),
                    int("a_delta"), int("b_delta"), int("voided_v1")?.let { it != 0 }, int("score"), rs.getString("outcome")
                )
                out
            }
        }
    }

    private fun bind(st: java.sql.PreparedStatement, i: Int, v: Any?) {
        when (v) {
            null -> st.setNull(i, Types.NULL)
            is String -> st.setString(i, v)
            is Int -> st.setInt(i, v)
            is Long -> st.setLong(i, v)
            is Boolean -> st.setInt(i, if (v) 1 else 0)
            else -> st.setObject(i, v)
        }
    }
}
