package com.gashi.cobbleranked.core.model.match

import java.util.UUID

sealed class MatchState {
    data object Preparing : MatchState()
    data object TeamSelection : MatchState()
    data object LeadSelection : MatchState()
    data object Starting : MatchState()
    data class InProgress(val battleId: UUID) : MatchState()
    data class Ended(val result: MatchResult) : MatchState()
    data object Cancelled : MatchState()
}
