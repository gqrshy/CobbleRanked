package com.gashi.cobbleranked.feature.telemetry

import java.util.UUID

/**
 * 2.4.0 · Immutable picture of one finished match, taken at a fixed point of BattleCoordinator.endMatch
 * (anti win-trade plan v2, §3.1). Unknown = null, never 0. Pure: nothing here touches Cobblemon, the
 * database or the server; [build] gets every value through a reader lambda wrapped in its own
 * runCatching, so a failing read only blanks that field and never reaches the match close.
 */
data class MatchSnapshot(
    val matchId: String,
    val battleId: String?,
    val seasonStarted: String?,
    val format: String?,
    val type: String?,
    val region: String?,
    /** 2.4.4 · When the Cobblemon battle was created (null = no battle / unknown). Duration = endedAt - startedAt. */
    val startedAt: Long?,
    val endedAt: Long,
    val seasonEndScheduled: Long?,
    val turns: Int?,
    val endReason: String,
    val hadBattle: Boolean,
    val a: Participant,
    val b: Participant,
    val winnerUuid: String?,
    val top10Elo: Int?,
    /** Immutable copy of Cobblemon's battle log taken on the server thread (null = unknown / not captured). */
    val battleLog: List<String>?,
    /** The copy kept only the newest MatchTelemetry.MAX_LOG_ENTRIES entries. */
    val logCut: Boolean = false,
    /** A battle existed but its facts (turns, actors, log) could not be read on the server thread yet. */
    val needsFacts: Boolean = false,
    /**
     * 2.4.2 · Result as decided by the close path, apart from the reason: WIN (a winner), DRAW (a real draw,
     * e.g. the match clock ran out tied, or Showdown's tie) or NONE (no result could be attributed).
     */
    val outcome: String? = null,
    /** 2.4.4 · When the pair was matched (preparation, team and lead selection come before the battle). */
    val matchedAt: Long? = null,
    /**
     * 2.4.4 · Telemetry start this snapshot was admitted to (MatchTelemetry.admit). submit, noteV1 and noteElo
     * only reach that same start: a close that outlives a stop/start never lands in the next start. 0 = never admitted.
     */
    val gen: Long = 0L
) {
    data class Participant(
        val uuid: String,
        val alive: Int? = null,
        val teamSize: Int? = null,
        val hpPct: Int? = null,
        val team: String? = null,
        val rank: Int? = null,
        val elo: Int? = null
    )

    /** What the snapshot reads from a battle side. Every field optional. */
    data class ActorView(
        val alive: Int?,
        val teamSize: Int?,
        val hpPct: Int?,
        val team: List<String>?
    )

    companion object {
        /** Test-only: makes each reader throw, to prove a failing read never escapes [build]. */
        @Volatile
        internal var failEveryRead = false

        private inline fun <T> field(read: () -> T?): T? =
            runCatching { if (failEveryRead) error("injected read failure") else read() }.getOrNull()

        /**
         * Build the snapshot. Two-player matches only (null otherwise). The pair is ordered by uuid
         * string, as in the v1 tables, so (a, b) is stable whoever won.
         */
        fun build(
            matchId: UUID,
            players: List<UUID>,
            winner: UUID?,
            loser: UUID?,
            endReason: String,
            endedAt: Long,
            battleId: () -> UUID?,
            seasonStarted: () -> String?,
            format: () -> String?,
            type: () -> String?,
            region: () -> String?,
            startedAt: () -> Long?,
            seasonEndScheduled: () -> Long?,
            turns: () -> Int?,
            actor: (UUID) -> ActorView?,
            rank: (UUID) -> Int?,
            elo: (UUID) -> Int?,
            top10Elo: () -> Int?,
            battleLog: () -> List<String>?,
            logCut: Boolean = false,
            needsFacts: Boolean = false,
            draw: Boolean = false,
            matchedAt: () -> Long? = { null }
        ): MatchSnapshot? {
            if (players.size != 2 || players[0] == players[1]) return null
            val (ua, ub) = players.sortedBy { it.toString() }
            val bid = field(battleId)
            val hadBattle = bid != null
            fun part(u: UUID): Participant {
                val view = if (hadBattle) field { actor(u) } else null
                return Participant(
                    uuid = u.toString(),
                    alive = view?.alive,
                    teamSize = view?.teamSize,
                    hpPct = view?.hpPct?.coerceIn(0, 100),
                    team = view?.team?.let { t -> runCatching { teamJson(t) }.getOrNull() },
                    rank = field { rank(u) },
                    elo = field { elo(u) }
                )
            }
            // 2.4.9 · WIN only for a decisive result, the same rule EndHandler rates by (a winner AND a distinct
            // loser, both players of this match); a winner without a loser is applied without ELO, not as a win.
            val win = winner?.takeIf { isDecisive(winner, loser) && (it == ua || it == ub) && (loser == ua || loser == ub) }
            return MatchSnapshot(
                matchId = matchId.toString(),
                battleId = bid?.toString(),
                seasonStarted = field(seasonStarted),
                format = field(format),
                type = field(type),
                region = field(region),
                startedAt = if (hadBattle) field(startedAt) else null,
                matchedAt = field(matchedAt),
                endedAt = endedAt,
                seasonEndScheduled = field(seasonEndScheduled),
                turns = if (hadBattle) field(turns) else null,
                endReason = endReason,
                hadBattle = hadBattle,
                a = part(ua),
                b = part(ub),
                winnerUuid = win?.toString(),
                top10Elo = field(top10Elo),
                battleLog = if (hadBattle) field(battleLog) else null,
                logCut = hadBattle && logCut,
                needsFacts = hadBattle && needsFacts,
                outcome = when {
                    win != null -> "WIN"
                    draw || endReason == "DRAW" -> "DRAW"
                    else -> "NONE"
                }
            )
        }

        /** 2.4.9 · A result with a winner and a distinct loser (EndHandler's rated path; anything else is a no-ELO close). */
        fun isDecisive(winner: UUID?, loser: UUID?): Boolean = winner != null && loser != null && winner != loser

        /** Fill the combat fields of a snapshot taken without them (see MatchCapture.completeOnServerThread). */
        fun withFacts(s: MatchSnapshot, turns: Int?, actor: (UUID) -> ActorView?, log: List<String>?, logCut: Boolean): MatchSnapshot {
            if (!s.hadBattle) return s.copy(needsFacts = false)
            fun fill(p: Participant): Participant {
                val v = runCatching { UUID.fromString(p.uuid) }.getOrNull()?.let { u -> field { actor(u) } } ?: return p
                return p.copy(
                    alive = v.alive, teamSize = v.teamSize, hpPct = v.hpPct?.coerceIn(0, 100),
                    team = v.team?.let { t -> runCatching { teamJson(t) }.getOrNull() }
                )
            }
            return s.copy(turns = turns, a = fill(s.a), b = fill(s.b), battleLog = log, logCut = logCut, needsFacts = false)
        }

        /**
         * ["garchomp","ninetales-alola"] with names reduced to [a-z0-9-], max 6 entries. 2.4.15 · Ids are kept whole
         * (dudunsparce-three-segment, urshifu-rapid-strike-gmax): up to TEAM_ID_MAX chars each, so 6 of them fit the
         * TelemetryStore.TEAM_COL column; a longer id (none in Cobblemon) is left out, never cut.
         */
        internal fun teamJson(team: List<String>): String =
            team.take(6).map(::teamId)
                .filter { it.length <= TEAM_ID_MAX }
                .joinToString(",", "[", "]") { "\"" + it + "\"" }

        /**
         * 2.4.16 · [a-z0-9-] id that keeps forms apart: «!» and «?» (Unown) become words, «%» (Zygarde) «pct», spaces
         * and «_» a dash; «.», «'», «’» and «:» (Mr. Mime, Farfetch’d, Oricorio-Pa'u, Type: Null) are dropped; any
         * other character is written as x + its 4 hex digits. Checked against Cobblemon 1.8.4: 1421 ids, all distinct,
         * longest 25 (E:/tmp/ranked-wt-fase1/catalogo/formas.mjs).
         */
        internal fun teamId(name: String): String = buildString {
            for (ch in name.lowercase()) when {
                ch == '!' -> append("exclamation")
                ch == '?' -> append("question")
                ch == '%' -> append("pct")
                ch == ' ' || ch == '_' -> append('-')
                ch == '.' || ch == '\'' || ch == '\u2019' || ch == ':' -> {}
                ch in 'a'..'z' || ch in '0'..'9' || ch == '-' -> append(ch)
                else -> append('x').append(String.format("%04x", ch.code))
            }
        }

        const val TEAM_ID_MAX = 64
    }
}
