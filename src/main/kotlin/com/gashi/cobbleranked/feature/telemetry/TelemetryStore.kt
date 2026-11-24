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
                "${p}_alive INT NULL, ${p}_team_size INT NULL, ${p}_hp_pct INT NULL, ${p}_team VARCHAR(255) NULL, " +
                    "${p}_rank INT NULL, ${p}_elo INT NULL, ${p}_elo_after INT NULL, ${p}_delta INT NULL"
            st.execute(
                "CREATE TABLE IF NOT EXISTS ${matchT(scope)} (" +
                    (if (mysql) "seq BIGINT NOT NULL AUTO_INCREMENT, " else "seq INTEGER NULL, ") +
                    "match_id VARCHAR(64) NOT NULL PRIMARY KEY, battle_id VARCHAR(36) NULL, " +
                    "season_started VARCHAR(64) NULL, season_v1 VARCHAR(64) NULL, format VARCHAR(32) NULL, " +
                    "type VARCHAR(16) NULL, region VARCHAR(32) NULL, started_at BIGINT NULL, ended_at BIGINT NOT NULL, " +
                    "season_end_scheduled BIGINT NULL, turns INT NULL, end_reason VARCHAR(16) NOT NULL, " +
                    "had_battle TINYINT NOT NULL, uuid_a VARCHAR(36) NOT NULL, uuid_b VARCHAR(36) NOT NULL, " +
                    "winner_uuid VARCHAR(36) NULL, ${participant("a")}, ${participant("b")}, top10_elo INT NULL, " +
                    "voided_v1 TINYINT NULL, void_reason_v1 VARCHAR(16) NULL, log_stats TEXT NULL, " +
                    "created_at BIGINT NOT NULL, outcome VARCHAR(8) NULL" +
                    (if (mysql) ", UNIQUE KEY uq_${scope}_wtm_seq (seq)" else "") +
                    ")"
            )
            index(st, "CREATE INDEX idx_${scope}_wtm_pair ON ${matchT(scope)}(uuid_a, uuid_b, ended_at)")
            index(st, "CREATE INDEX idx_${scope}_wtm_end ON ${matchT(scope)}(ended_at)")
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
     * (unknown when the protocol was cut at capture). Safe to re-run: each change only when still missing.
     */
    private fun migrate(conn: Connection, scope: String, mysql: Boolean) {
        val md = conn.metaData
        fun column(table: String, col: String): java.sql.ResultSet? {
            for (t in listOf(table, table.uppercase())) {
                val rs = md.getColumns(conn.catalog, null, t, null)
                while (rs.next()) if (rs.getString("COLUMN_NAME").equals(col, true)) return rs
                rs.close()
            }
            return null
        }
        conn.createStatement().use { st ->
            st.queryTimeout = 10
            val out = column(matchT(scope), "outcome")
            if (out == null) st.execute("ALTER TABLE ${matchT(scope)} ADD COLUMN outcome VARCHAR(8) NULL") else out.close()
            if (mysql) {
                val sha = column(logT(scope), "sha256")
                val notNull = sha?.let { rs -> (rs.getString("IS_NULLABLE") == "NO").also { rs.close() } } == true
                if (notNull) st.execute("ALTER TABLE ${logT(scope)} MODIFY sha256 CHAR(64) NULL")
            }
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
    fun markClosedSeasons(conn: Connection, scope: String, mysql: Boolean, clock: () -> Long = System::currentTimeMillis): Int {
        val closed = conn.prepareStatement("SELECT name FROM seasons WHERE is_active = 0").use { st ->
            st.queryTimeout = 30
            st.executeQuery().use { rs -> val l = ArrayList<String>(); while (rs.next()) rs.getString(1)?.let { l += it }; l }
        }
        if (closed.isEmpty()) return 0
        val seen = clock()
        val verb = if (mysql) "INSERT IGNORE INTO" else "INSERT OR IGNORE INTO"
        var n = 0
        conn.prepareStatement("$verb ${seasonClosedT(scope)} (season_name, closed_at) VALUES (?, ?)").use { st ->
            st.queryTimeout = 30
            for (name in closed) {
                st.setString(1, name.take(64)); st.setLong(2, seen)
                n += st.executeUpdate()
            }
        }
        return n
    }

    /** Step 2: seasons recorded as closed before [before] (their logs are past retention). */
    fun seasonsClosedBefore(conn: Connection, scope: String, before: Long): List<String> =
        conn.prepareStatement("SELECT season_name FROM ${seasonClosedT(scope)} WHERE closed_at < ? ORDER BY closed_at").use { st ->
            st.queryTimeout = 30
            st.setLong(1, before)
            st.executeQuery().use { rs -> val l = ArrayList<String>(); while (rs.next()) l += rs.getString(1); l }
        }

    /**
     * Step 3: delete at most [batch] protocol logs of [season] (by match_id: works on MariaDB and SQLite);
     * [season] null = logs whose match row has no season or is missing, older than [olderThan]. Returns the
     * rows deleted (< batch = nothing left).
     */
    fun purgeBatch(conn: Connection, scope: String, season: String?, olderThan: Long, batch: Int): Int {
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
        if (ids.isEmpty()) return 0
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
            "top10_elo", "voided_v1", "void_reason_v1", "log_stats", "created_at", "outcome"
        )
        val ea = x.elo[s.a.uuid]
        val eb = x.elo[s.b.uuid]
        val vals: List<Any?> = listOf(
            s.matchId, s.battleId, s.seasonStarted, x.seasonV1, s.format, s.type, s.region, s.startedAt, s.endedAt,
            s.seasonEndScheduled, s.turns, s.endReason.take(16), if (s.hadBattle) 1 else 0, s.a.uuid, s.b.uuid, s.winnerUuid,
            s.a.alive, s.a.teamSize, s.a.hpPct, s.a.team, s.a.rank, s.a.elo, ea?.first, ea?.second,
            s.b.alive, s.b.teamSize, s.b.hpPct, s.b.team, s.b.rank, s.b.elo, eb?.first, eb?.second,
            s.top10Elo, x.voidedV1?.let { if (it) 1 else 0 }, x.voidReasonV1?.take(16), logStats, now, s.outcome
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
        val sql = "SELECT m.match_id, m.ended_at, m.started_at, m.format, m.type, m.end_reason, m.turns, m.had_battle, m.uuid_a, m.uuid_b, " +
            "m.winner_uuid, m.a_hp_pct, m.b_hp_pct, m.a_delta, m.b_delta, m.voided_v1, m.outcome, " +
            "(SELECT s.score FROM ${scoreT(scope)} s WHERE s.match_id = m.match_id ORDER BY s.rules_version DESC LIMIT 1) AS score " +
            "FROM $m m WHERE " +
            (if (rival != null) "m.uuid_a = ? AND m.uuid_b = ?" else "(m.uuid_a = ? OR m.uuid_b = ?)") +
            " ORDER BY m.ended_at DESC LIMIT ?"
        return conn.prepareStatement(sql).use { st ->
            st.queryTimeout = STATEMENT_TIMEOUT_S
            var i = 1
            if (rival != null) {
                // The pair is stored ordered by uuid string (uuid_a < uuid_b), as in MatchSnapshot.build.
                val (x, y) = listOf(uuid, rival).sorted()
                st.setString(i++, x); st.setString(i++, y)
            } else { st.setString(i++, uuid); st.setString(i++, uuid) }
            st.setInt(i, n.coerceIn(1, 50))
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
