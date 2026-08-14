package com.gashi.cobbleranked.api.event

import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.core.model.match.MatchResult
import com.gashi.cobbleranked.core.model.player.RankTier
import net.fabricmc.fabric.api.event.Event
import net.fabricmc.fabric.api.event.EventFactory
import java.util.UUID

object CobbleRankedEvents {

    val MATCH_FOUND: Event<MatchFoundCallback> = EventFactory.createArrayBacked(
        MatchFoundCallback::class.java
    ) { callbacks ->
        MatchFoundCallback { match ->
            callbacks.forEach { it.onMatchFound(match) }
        }
    }

    val MATCH_ENDED: Event<MatchEndedCallback> = EventFactory.createArrayBacked(
        MatchEndedCallback::class.java
    ) { callbacks ->
        MatchEndedCallback { match, result ->
            callbacks.forEach { it.onMatchEnded(match, result) }
        }
    }

    val RANK_CHANGED: Event<RankChangedCallback> = EventFactory.createArrayBacked(
        RankChangedCallback::class.java
    ) { callbacks ->
        RankChangedCallback { uuid, oldTier, newTier, format ->
            callbacks.forEach { it.onRankChanged(uuid, oldTier, newTier, format) }
        }
    }
}

fun interface MatchFoundCallback {
    fun onMatchFound(match: Match)
}

fun interface MatchEndedCallback {
    fun onMatchEnded(match: Match, result: MatchResult)
}

fun interface RankChangedCallback {
    fun onRankChanged(uuid: UUID, oldTier: RankTier, newTier: RankTier, format: BattleFormat)
}
