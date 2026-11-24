package com.gashi.cobbleranked.core.model.match

import java.util.UUID

data class MatchResult(
    val winnerUuids: List<UUID>,
    val loserUuids: List<UUID>,
    val reason: EndReason,
    val eloChanges: Map<UUID, Int> = emptyMap(),
    val faintedCounts: Map<UUID, Int> = emptyMap(),  // UUID -> number of opponent's Pokemon this player defeated
    val hpRemaining: Map<UUID, Int> = emptyMap(),    // UUID -> total remaining HP from battle (post-battle actual HP)
    val battleLog: List<String> = emptyList(),  // Showdown protocol messages from Cobblemon
    val turnCount: Int = 0  // Number of turns in the battle
    // 2.4.4 · No new fields here: MatchResult is the public MATCH_ENDED payload and a data class, so a field changes
    // its constructor/copy JVM signatures for integrations compiled against older versions. The draw flag travels
    // as BattleCoordinator.closeMatch(draw = …).
)

enum class EndReason {
    BATTLE_END,
    FORFEIT,
    TIMEOUT,
    DISCONNECT,
    DEATH,
    ADMIN_CANCEL,
    /** Showdown itself declared a tie (`|tie`). No ELO, like every draw. */
    DRAW
}
