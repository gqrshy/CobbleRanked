package com.gashi.cobbleranked.infrastructure.database.sql.repository

import com.gashi.cobbleranked.core.model.reward.PendingReward
import com.gashi.cobbleranked.core.repository.RewardRepository
import com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase
import java.sql.ResultSet
import java.util.UUID

class SqlRewardRepository(private val db: SqlDatabase) : RewardRepository {

    override suspend fun findSeasonRewardIds(uuid: UUID, formatName: String, seasonName: String): List<String> {
        // Filter the format prefix in Kotlin rather than with SQL LIKE: '_' is a LIKE wildcard and
        // the ids are full of underscores, so a LIKE pattern here would be subtly wrong.
        val prefix = "season_${formatName}_"
        return db.queryList(
            "SELECT id FROM pending_rewards WHERE uuid = ? AND season_name = ? AND reward_type = 'season'",
            uuid.toString(), seasonName
        ) { it.getString("id") }
            .filterNotNull()
            .filter { it.startsWith(prefix) }
    }

    override suspend fun findPendingRewards(uuid: UUID): List<PendingReward> =
        db.queryList(
            "SELECT * FROM pending_rewards WHERE uuid = ? AND claimed = FALSE",
            uuid.toString()
        ) { it.toPendingReward() }

    override suspend fun addPendingRewardKeepingCommands(reward: PendingReward): Boolean {
        val sql = db.dialect.upsertPreserving(
            "pending_rewards",
            listOf("id", "uuid", "season_name", "reward_type", "commands", "claimed", "created_at"),
            "id",
            preserveOnConflict = setOf("claimed", "created_at", "commands")
        )
        return db.execute(
            sql,
            reward.id,
            reward.uuid.toString(),
            reward.seasonName,
            reward.rewardType,
            joinCommands(reward.commands),
            reward.claimed,
            reward.createdAt
        ) > 0
    }

    override suspend fun addPendingReward(reward: PendingReward): Boolean {
        // CRITICAL: preserve `claimed` on conflict. A plain upsert (INSERT OR REPLACE /
        // ON DUPLICATE KEY UPDATE claimed=VALUES(claimed)) would reset an already-claimed reward
        // back to claimed=false, letting the player claim it a second time when distribution
        // re-runs (multiple instances, admin redistribute, season carryover). Re-queuing an
        // UNCLAIMED row still refreshes its command list; a CLAIMED row is left fully intact.
        val sql = db.dialect.upsertPreserving(
            "pending_rewards",
            listOf("id", "uuid", "season_name", "reward_type", "commands", "claimed", "created_at"),
            "id",
            // Preserve BOTH claimed (never re-arm a claimed reward) and created_at (anchor the expiry
            // clock at the ORIGINAL queue time so a redistribute doesn't silently push it forward).
            preserveOnConflict = setOf("claimed", "created_at")
        )
        return db.execute(
            sql,
            reward.id,
            reward.uuid.toString(),
            reward.seasonName,
            reward.rewardType,
            joinCommands(reward.commands),
            reward.claimed,
            reward.createdAt
        ) > 0
    }

    // FIX (audit B6): commands previously joined with `;` corrupted anything containing
    // a semicolon (`tellraw @s {"text":"hi;bye"}` etc.). Use U+0001 SOH which never appears
    // in real Minecraft commands. We still SPLIT on both `` AND `;` so existing rows
    // written by older versions still parse.
    // 2.3.15 (Codex cierre 12): a row with ONE command had no SOH at all, so it was read back with the legacy `;`
    // split: a rank prize «scdk unavez {player} ranked_x <first> ; ... || <later>» (one command, SCDiariasKits pays one
    // list) ran as separate commands and paid the first-time and repeat lists outside their condition (seen live).
    // Rows are now written versioned: a leading SOH marks the format even for one command. Older rows without SOH
    // keep the legacy split, except that a «scdk unavez» command is kept whole (it runs to the end of the row).
    private fun joinCommands(cmds: List<String>): String = cmds.joinToString("") { "" + it }
    internal fun splitCommands(raw: String?): List<String> = partirComandos(raw)

    companion object {
        /** Parameters: uuid, length and value of the stored-stack prefix, length and value of the match-prize prefix. */
        internal const val SQL_BORRAR_JUGADOR =
            "DELETE FROM pending_rewards WHERE uuid = ? AND SUBSTR(id, 1, ?) <> ? AND SUBSTR(id, 1, ?) <> ?"

        /** Pure (tested): SOH-separated rows as written; legacy `;` rows with any «scdk unavez» tail kept whole. */
        internal fun partirComandos(raw: String?): List<String> {
            if (raw.isNullOrEmpty()) return emptyList()
            if ('' in raw) return raw.split('').filter { it.isNotEmpty() }
            val m = Regex("""(?i)(^|;)\s*/?scdk\s+unavez\s""").find(raw)
            val cabeza = if (m == null) raw else raw.substring(0, m.range.first)
            val cola = m?.let { raw.substring(it.range.first).removePrefix(";").trim() }
            return cabeza.split(';').filter { it.isNotEmpty() } + listOfNotNull(cola?.takeIf { it.isNotEmpty() })
        }
    }

    override suspend fun markClaimed(rewardId: String): Boolean =
        db.execute("UPDATE pending_rewards SET claimed = TRUE WHERE id = ?", rewardId) > 0

    override suspend fun isClaimed(uuid: UUID, rewardId: String): Boolean =
        db.queryOne(
            "SELECT 1 FROM pending_rewards WHERE id = ? AND uuid = ?",
            rewardId, uuid.toString()
        ) { true } ?: false

    override suspend fun wasDelivered(uuid: UUID, rewardId: String): Boolean =
        db.queryOne(
            "SELECT 1 FROM pending_rewards WHERE id = ? AND uuid = ? AND claimed = TRUE",
            rewardId, uuid.toString()
        ) { true } ?: false

    // 2.4.32 · rows that hold the player's own items (stored stacks) or a match prize he left before receiving are
    // not rank/season prizes: a staff reset must never delete them, nothing rebuilds them (Codex cierre 12)
    override suspend fun deleteAllForPlayer(uuid: UUID): Int =
        db.execute(
            SQL_BORRAR_JUGADOR,
            uuid.toString(),
            com.gashi.cobbleranked.feature.reward.EntregaPremios.PREFIJO.length, com.gashi.cobbleranked.feature.reward.EntregaPremios.PREFIJO,
            com.gashi.cobbleranked.feature.reward.EntregaPremios.PREFIJO_APLAZADO.length, com.gashi.cobbleranked.feature.reward.EntregaPremios.PREFIJO_APLAZADO
        )

    override suspend fun deleteExpired(maxAgeMillis: Long): Int {
        val cutoff = System.currentTimeMillis() - maxAgeMillis
        return db.execute(
            "DELETE FROM pending_rewards WHERE claimed = FALSE AND created_at > 0 AND created_at < ?",
            cutoff
        )
    }

    override suspend fun tryClaimAndGetCommands(rewardId: String): List<String>? {
        // First, atomically update: only succeeds if not already claimed
        val rowsAffected = db.execute(
            "UPDATE pending_rewards SET claimed = TRUE WHERE id = ? AND claimed = FALSE",
            rewardId
        )
        if (rowsAffected == 0) return null

        // If update succeeded, fetch the commands
        return db.queryOne(
            "SELECT commands FROM pending_rewards WHERE id = ?",
            rewardId
        ) { splitCommands(it.getString("commands")) }
    }

    override suspend fun findUnclaimedBySeason(seasonName: String): List<PendingReward> =
        db.queryList(
            "SELECT * FROM pending_rewards WHERE season_name = ? AND claimed = FALSE ORDER BY created_at",
            seasonName
        ) { it.toPendingReward() }

    // 2.3.15 · bounded (Buzón ticket re-reads hold a shared lock around it): a query MariaDB never answers fails in 10 s
    override suspend fun findById(rewardId: String): PendingReward? =
        db.queryOneConPlazo(10, "SELECT * FROM pending_rewards WHERE id = ?", rewardId) { it.toPendingReward() }

    /**
     * 2.3.15 · Rewrites unclaimed legacy rows that hold one «scdk unavez» command and no SOH into the versioned format
     * (SOH in front). Older builds (2.2.x, still live in the other region during a staggered restart) split on SOH when
     * present, so they then read the command whole too instead of paying both lists. Compare-and-set per row: a row
     * claimed or changed meanwhile is left alone. Idempotent.
     */
    override suspend fun normalizarUnaVez(): Int {
        val filas = db.queryList(
            "SELECT id, commands FROM pending_rewards WHERE claimed = FALSE AND commands LIKE ?", "%scdk unavez%"
        ) { it.getString("id") to it.getString("commands") }
        var n = 0
        for ((id, raw) in filas) {
            if (raw == null || '\u0001' in raw) continue
            val partes = partirComandos(raw)
            if (partes.size != 1 || !partes[0].trim().removePrefix("/").startsWith("scdk unavez", ignoreCase = true)) continue
            n += db.execute(
                "UPDATE pending_rewards SET commands = ? WHERE id = ? AND claimed = FALSE AND BINARY commands = BINARY ?",
                joinCommands(partes), id, raw
            )
        }
        return n
    }

    private val binario get() = if (db.dialect === com.gashi.cobbleranked.infrastructure.database.sql.MySqlDialect) "BINARY commands = BINARY ?" else "commands = ?"

    override suspend fun leerSobrante(rewardId: String, owner: UUID): RewardRepository.Sobrante? =
        db.queryOne(
            "SELECT commands, created_at FROM pending_rewards WHERE id = ? AND uuid = ? AND claimed = FALSE",
            rewardId, owner.toString()
        ) { val raw = it.getString("commands") ?: ""; RewardRepository.Sobrante(raw, splitCommands(raw), it.getLong("created_at")) }

    override suspend fun estadoFila(rewardId: String): RewardRepository.EstadoFila? =
        db.queryOne("SELECT claimed, reward_type FROM pending_rewards WHERE id = ?", rewardId) {
            RewardRepository.EstadoFila(it.getBoolean("claimed"), it.getString("reward_type"))
        }

    override suspend fun canjearSobrante(rewardId: String, owner: UUID, leida: RewardRepository.Sobrante, marca: String): Int =
        db.execute(
            "UPDATE pending_rewards SET claimed = TRUE, reward_type = ? WHERE id = ? AND uuid = ? AND claimed = FALSE AND $binario AND created_at = ?",
            marca, rewardId, owner.toString(), leida.raw, leida.creado
        )

    override suspend fun revertirSobrante(rewardId: String, marca: String, tipo: String): Int =
        db.execute(
            "UPDATE pending_rewards SET claimed = FALSE, reward_type = ? WHERE id = ? AND claimed = TRUE AND reward_type = ?",
            tipo, rewardId, marca
        )

    override suspend fun insertarSobrante(reward: PendingReward) {
        val columnas = "(id, uuid, season_name, reward_type, commands, claimed, created_at) VALUES (?, ?, ?, ?, ?, ?, ?)"
        val sql = if (db.dialect === com.gashi.cobbleranked.infrastructure.database.sql.MySqlDialect) {
            "INSERT INTO pending_rewards $columnas ON DUPLICATE KEY UPDATE id = id"
        } else {
            "INSERT INTO pending_rewards $columnas ON CONFLICT(id) DO NOTHING"
        }
        db.execute(sql, reward.id, reward.uuid.toString(), reward.seasonName, reward.rewardType, joinCommands(reward.commands), false, reward.createdAt)
    }

    override val fichasDeCobro: Boolean get() = true

    override suspend fun hayFicha(ficha: String): Boolean =
        db.queryOneConPlazo(5, "SELECT 1 FROM entrega_fichas WHERE ficha = ?", ficha) { true } ?: false

    override suspend fun purgarFichas(antesDe: Long): Int =
        db.execute("DELETE FROM entrega_fichas WHERE creado < ?", antesDe)

    override suspend fun tryClaimForOwnerAndGetCommands(rewardId: String, owner: UUID, emision: Long?, huella: String?, ficha: String?): List<String>? {
        // 2.3.26 · /ranked path (no ticket): a requeue that refreshed the row's commands between the read and the
        // compare-and-set made the claim say «already claimed» while the prize was still pending. One more attempt
        // reads the refreshed row (same id, owner and issue time) and claims that (Codex cierre 24). Tickets keep
        // their single attempt: their fingerprint must match the prize printed on them.
        // 2.3.28 · the retry is bound to the SAME issue (created_at of the first read): a reset + requeue in between
        // re-issues the prize, and that new issue is never claimed by the click on the old one (Codex cierre 25).
        val leido = LongArray(1)
        val primero = intentarCanje(rewardId, owner, emision, huella, leido, ficha)
        if (primero != null || huella != null || emision != null || leido[0] == 0L) return primero
        return intentarCanje(rewardId, owner, leido[0], null, null, ficha)
    }

    private suspend fun intentarCanje(rewardId: String, owner: UUID, emision: Long?, huella: String?, leido: LongArray?, ficha: String?): List<String>? {
        // [emision] (Buzón ticket) = the row's created_at when the ticket was issued: a ticket of a reset prize can
        // never claim the re-issued row.
        val porEmision = if (emision != null) " AND created_at = ?" else ""
        val extra: Array<Any?> = if (emision != null) arrayOf(emision) else emptyArray()
        // Read first, then claim only if the row still holds exactly what was read (compare-and-set): a reset +
        // requeue between the two statements can never make this claim run another row's commands. A row with no
        // runnable command is not claimed at all (empty list back, row left pending for an admin).
        val leida = db.queryOne(
            "SELECT commands, created_at FROM pending_rewards WHERE id = ? AND uuid = ? AND claimed = FALSE$porEmision",
            rewardId, owner.toString(), *extra
        ) { (it.getString("commands") ?: "") to it.getLong("created_at") } ?: return null
        val raw = leida.first
        val creadoLeido = leida.second
        leido?.set(0, creadoLeido)
        val cmds = splitCommands(raw)
        if (cmds.none { it.trim().removePrefix("/").isNotBlank() }) return emptyList()
        // [huella] (Buzón ticket): the prize shown on the ticket must be the one stored now
        if (huella != null && com.gashi.cobbleranked.feature.reward.BilletePremio.huella(cmds) != huella) return null
        // byte-for-byte compare on MariaDB (utf8mb4_general_ci would match a case/accent-only change); SQLite = is binary
        val sql = "UPDATE pending_rewards SET claimed = TRUE WHERE id = ? AND uuid = ? AND claimed = FALSE AND " +
            (if (db.dialect === com.gashi.cobbleranked.infrastructure.database.sql.MySqlDialect) "BINARY commands = BINARY ?" else "commands = ?") +
            " AND created_at = ?" // the issue read above, on every path: a reset + requeue in between never matches
        val rowsAffected = if (ficha == null) {
            db.execute(sql, rewardId, owner.toString(), raw, creadoLeido)
        } else {
            // 2.4.37 · claim and its proof in one transaction: a note left by a stop is inserted only if this was stored
            db.enTransaccion { conn ->
                val n = conn.prepareStatement(sql).use { st ->
                    st.setString(1, rewardId)
                    st.setString(2, owner.toString())
                    st.setString(3, raw)
                    st.setLong(4, creadoLeido)
                    st.executeUpdate()
                }
                if (n > 0) db.anotarFicha(conn, ficha, owner.toString())
                n
            }
        }
        return if (rowsAffected == 0) null else cmds
    }

    private fun ResultSet.toPendingReward(): PendingReward {
        val createdAtRaw = try { getLong("created_at") } catch (_: Exception) { 0L }
        return PendingReward(
            id = getString("id"),
            uuid = UUID.fromString(getString("uuid")),
            seasonName = getString("season_name") ?: "",
            rewardType = getString("reward_type"),
            commands = splitCommands(getString("commands")),
            claimed = getBoolean("claimed"),
            createdAt = if (createdAtRaw > 0L) createdAtRaw else System.currentTimeMillis()
        )
    }
}
