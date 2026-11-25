package com.gashi.cobbleranked.feature.battle

import com.gashi.cobbleranked.feature.telemetry.MatchTelemetry
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 2.4.18 · Telemetry only: the matches some pre-battle step gave up on because a player was gone (ready screen,
 * teleport, countdown, arena spots, team/lead selection, battle start). The step notes it before it returns its
 * failure, so the cancel that follows saves DISCONNECT whatever the order of the disconnect handling.
 * Nothing is noted while capture is off. The close takes (or forgets) the note, so none outlives its match.
 */
object MatchAbsence {
    private val ids = ConcurrentHashMap.newKeySet<UUID>()

    /** Test hook: capture state without a running telemetry writer. */
    @Volatile internal var testCapturing: Boolean? = null

    private fun capturing(): Boolean = testCapturing ?: (MatchTelemetry.capturingGen() != null)

    fun note(matchId: UUID) {
        if (capturing()) ids.add(matchId)
    }

    /** True if a step gave up on [matchId] because a player was gone; the note is removed. */
    fun take(matchId: UUID): Boolean = ids.remove(matchId)

    fun size(): Int = ids.size

    internal fun clearForTest() { ids.clear(); testCapturing = null }
}
