package com.gashi.cobbleranked.feature.queue

import com.gashi.cobbleranked.core.model.BattleFormat

sealed class QueueResult {
    data class Success(val format: BattleFormat) : QueueResult()
    object AlreadyInQueue : QueueResult()
    object OffSeason : QueueResult()
    data class FleePenalty(val remainingSeconds: Long) : QueueResult()
    data class MatchCooldown(val remainingSeconds: Long) : QueueResult()
    data class QueueJoinCooldown(val remainingSeconds: Int) : QueueResult()
    data class ValidationError(val reason: String) : QueueResult()
    data class BannedItems(val items: List<String>) : QueueResult()
    object FaintedPokemon : QueueResult()
    data class Error(val message: String) : QueueResult()
}
