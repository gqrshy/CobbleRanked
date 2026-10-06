package com.gashi.cobbleranked.core.model.match

import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.arena.Arena
import java.time.Instant
import java.util.UUID

data class Match(
    val id: UUID,
    val format: BattleFormat,
    val type: MatchType,
    val arena: Arena,
    val players: List<MatchPlayer>,
    val state: MatchState,
    val startedAt: Instant,
    val endedAt: Instant? = null,
    /** Season active when the match was created; a match that outlives it is not rated. */
    val seasonName: String? = null
)

data class MatchPlayer(
    val uuid: UUID,
    val team: Int,
    val elo: Int = 1000,
    val selectedPokemon: List<UUID> = emptyList()
)

enum class MatchType {
    RANKED,
    CASUAL,
    RANDOM
}
