package com.gashi.cobbleranked.core.repository

import com.gashi.cobbleranked.core.model.season.Season

interface SeasonRepository {
    suspend fun findCurrent(): Season?
    suspend fun find(seasonId: Int): Season?
    suspend fun create(season: Season): Int
    suspend fun update(season: Season)
    suspend fun markEnded(seasonId: Int)

    /**
     * Atomically end EVERY active season row with the given name, returning true only if THIS call
     * performed the transition (i.e. at least one row went active->inactive). On a shared database
     * this is a compare-and-swap that lets exactly one instance "win" the season-end so only that
     * instance distributes rewards / writes the archive. Keying on name (not id) makes it robust even
     * if legacy duplicate season rows with the same name exist — they are all closed in one shot.
     */
    suspend fun markEndedIfActiveByName(name: String): Boolean

    /** True when at least one row named [name] exists and none of them is active (legacy duplicates too). */
    suspend fun isClosedByName(name: String): Boolean

    /**
     * True once this season's rewards have been fully distributed.
     *
     * Without this marker the startup reconciliation re-ran distribution on EVERY boot forever
     * (findLastEnded is sticky), recomputing ranks from a live leaderboard — which is how players
     * ended up with a second season prize.
     */
    suspend fun areRewardsDistributed(name: String): Boolean

    /** Mark this season's rewards as distributed so reconciliation never re-runs for it. */
    suspend fun markRewardsDistributed(name: String)
    suspend fun findHistory(limit: Int): List<Season>
    /** Find the most recently ended season (for stats carryover on crash recovery) */
    suspend fun findLastEnded(): Season?
}
