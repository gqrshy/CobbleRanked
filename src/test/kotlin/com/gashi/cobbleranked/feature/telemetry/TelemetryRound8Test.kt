package com.gashi.cobbleranked.feature.telemetry

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 2.4.9 · Fixes after the Codex closing review 7 (E:/tmp/ranked-wt-fase1/codex-cierre7). */
class TelemetryRound8Test {

    private val p1 = UUID.fromString("ffffffff-0000-4000-8000-000000000001")
    private val p2 = UUID.fromString("00000000-0000-4000-8000-000000000002")
    private val other = UUID.fromString("00000000-0000-4000-8000-0000000000c3")

    private fun snap(winner: UUID?, loser: UUID?, reason: String = "DISCONNECT") = MatchSnapshot.build(
        matchId = UUID.randomUUID(), players = listOf(p1, p2), winner = winner, loser = loser,
        endReason = reason, endedAt = 2_000L,
        battleId = { UUID.randomUUID() }, seasonStarted = { "S5" }, format = { "SINGLES" }, type = { "RANKED" },
        region = { "kanto" }, startedAt = { 1_000L }, seasonEndScheduled = { null }, turns = { 3 },
        actor = { null }, rank = { null }, elo = { null }, top10Elo = { null }, battleLog = { null }
    )!!

    // H97 · a winner without a loser is a no-ELO close in EndHandler: never stored as a WIN.
    @Test
    fun winnerWithoutLoserIsNotAWin() {
        val s = snap(p1, null)
        assertNull(s.winnerUuid)
        assertEquals("NONE", s.outcome)
    }

    @Test
    fun onlyADecisiveResultIsAWin() {
        assertEquals("WIN", snap(p1, p2).outcome)
        assertEquals(p1.toString(), snap(p1, p2).winnerUuid)
        assertEquals("NONE", snap(p1, p1).outcome)
        assertEquals("NONE", snap(null, p2).outcome)
        assertEquals("NONE", snap(p1, other).outcome, "loser outside the match")
        assertEquals("DRAW", snap(p1, null, "DRAW").outcome)
        assertTrue(MatchSnapshot.isDecisive(p1, p2))
        assertFalse(MatchSnapshot.isDecisive(p1, null))
        assertFalse(MatchSnapshot.isDecisive(null, p2))
        assertFalse(MatchSnapshot.isDecisive(p1, p1))
    }

    // H96 · the battle is kept from its creation, so a close after Cobblemon removed it can still read it.
    @Test
    fun heldBattleOutlivesTheRegistryUntilRetired() {
        var now = 0L
        val h = HeldBattles<String>(maxHeld = 10, retireMs = 100, maxAgeMs = 10_000, clock = { now })
        val id = UUID.randomUUID()
        assertTrue(h.hold(id, "battle"))
        now = 5_000
        assertEquals("battle", h.get(id))
        h.retire(id)
        now = 5_099
        assertEquals("battle", h.get(id), "still readable for the close's deferred read")
        now = 5_100
        assertNull(h.get(id))
        h.retire(null)
        assertEquals(0, h.size())
    }

    @Test
    fun neverRetiredEntriesExpireAndTheCapHolds() {
        var now = 0L
        val h = HeldBattles<String>(maxHeld = 2, retireMs = 100, maxAgeMs = 1_000, clock = { now })
        assertTrue(h.hold(UUID.randomUUID(), "a"))
        assertTrue(h.hold(UUID.randomUUID(), "b"))
        assertFalse(h.hold(UUID.randomUUID(), "c"), "cap reached")
        now = 1_000
        assertTrue(h.hold(UUID.randomUUID(), "d"), "expired entries are swept first")
        assertEquals(1, h.size())
    }

    @Test
    fun retireNeverExtends() {
        var now = 0L
        val h = HeldBattles<String>(maxHeld = 10, retireMs = 5_000, maxAgeMs = 1_000, clock = { now })
        val id = UUID.randomUUID()
        h.hold(id, "x")
        h.retire(id)
        now = 1_000
        assertNull(h.get(id))
    }
}
