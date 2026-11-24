package com.gashi.cobbleranked.feature.telemetry

import com.gashi.cobbleranked.core.model.match.EndReason
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MatchSnapshotTest {

    private val p1 = UUID.fromString("ffffffff-0000-4000-8000-000000000001")
    private val p2 = UUID.fromString("00000000-0000-4000-8000-000000000002")
    private val battle = UUID.randomUUID()

    @AfterTest
    fun reset() { MatchSnapshot.failEveryRead = false }

    private fun snap(
        reason: EndReason,
        winner: UUID? = p1,
        loser: UUID? = p2,
        battleId: UUID? = battle,
        views: Map<UUID, MatchSnapshot.ActorView> = mapOf(
            p1 to MatchSnapshot.ActorView(3, 6, 40, listOf("Garchomp", "Mr. Mime")),
            p2 to MatchSnapshot.ActorView(0, 4, 0, listOf("Pikachu"))
        ),
        actorThrows: Boolean = false
    ) = MatchSnapshot.build(
        matchId = UUID.randomUUID(), players = listOf(p1, p2), winner = winner, loser = loser,
        endReason = reason.name, endedAt = 2_000L,
        battleId = { battleId }, seasonStarted = { "Season 5" }, format = { "SINGLES" }, type = { "RANKED" },
        region = { "kanto" }, startedAt = { 1_000L }, seasonEndScheduled = { 9_000L }, turns = { 12 },
        actor = { u -> if (actorThrows) error("boom") else views[u] }, rank = { u -> if (u == p1) 1 else null },
        elo = { u -> if (u == p1) 1500 else null }, top10Elo = { 1200 }, battleLog = { listOf("|turn|1") }
    )

    @Test
    fun everyEndReasonProducesARow() {
        for (r in EndReason.values()) {
            val s = snap(r, winner = if (r == EndReason.DRAW) null else p1, loser = if (r == EndReason.DRAW) null else p2)
            assertNotNull(s, "$r")
            assertEquals(r.name, s.endReason)
            assertTrue(s.hadBattle)
            assertEquals(12, s.turns)
        }
    }

    @Test
    fun pairIsOrderedByUuidWhoeverWon() {
        val s = snap(EndReason.BATTLE_END)!!
        assertEquals(p2.toString(), s.a.uuid)
        assertEquals(p1.toString(), s.b.uuid)
        assertEquals(p1.toString(), s.winnerUuid)
        assertEquals(3, s.b.alive); assertEquals(6, s.b.teamSize); assertEquals(40, s.b.hpPct)
        assertEquals("[\"garchomp\",\"mrmime\"]", s.b.team)
        assertEquals(1, s.b.rank); assertNull(s.a.rank)
        assertEquals(1500, s.b.elo); assertNull(s.a.elo, "unknown is null, never 0")
    }

    @Test
    fun drawHasNoWinner() {
        assertNull(snap(EndReason.DRAW, winner = null, loser = null)!!.winnerUuid)
        assertNull(snap(EndReason.TIMEOUT, winner = p1, loser = p1)!!.winnerUuid, "winner == loser is no winner")
    }

    @Test
    fun closeWithoutBattleBlanksCombatFields() {
        val s = snap(EndReason.DISCONNECT, battleId = null)!!
        assertFalse(s.hadBattle)
        assertNull(s.battleId); assertNull(s.turns); assertNull(s.battleLogRef)
        assertNull(s.a.alive); assertNull(s.b.hpPct); assertNull(s.b.team)
        assertEquals(1, s.b.rank, "rank still comes from the cache")
    }

    @Test
    fun fleeWithTeamsOfDifferentSize() {
        val s = snap(EndReason.FORFEIT, winner = p2, loser = p1)!!
        assertEquals(4, s.a.teamSize); assertEquals(6, s.b.teamSize)
        assertEquals(p2.toString(), s.winnerUuid)
    }

    @Test
    fun failingReadOnlyBlanksThatField() {
        val s = snap(EndReason.BATTLE_END, actorThrows = true)!!
        assertNull(s.a.alive); assertNull(s.b.alive)
        assertEquals(12, s.turns)
    }

    @Test
    fun everyReadFailingStillNeverThrows() {
        MatchSnapshot.failEveryRead = true
        val s = snap(EndReason.BATTLE_END)!!
        assertNull(s.battleId); assertFalse(s.hadBattle); assertNull(s.format); assertNull(s.seasonStarted)
        assertNull(s.top10Elo); assertNull(s.a.rank)
        assertEquals(EndReason.BATTLE_END.name, s.endReason)
    }

    @Test
    fun onlyTwoDistinctPlayers() {
        val one = MatchSnapshot.build(
            UUID.randomUUID(), listOf(p1, p1), p1, null, "BATTLE_END", 1, { null }, { null }, { null }, { null },
            { null }, { null }, { null }, { null }, { null }, { null }, { null }, { null }, { null }
        )
        assertNull(one)
    }
}
