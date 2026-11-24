package com.gashi.cobbleranked.feature.telemetry

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ShowdownLogStatsTest {

    private val A = "00000000-0000-4000-8000-0000000000a1"
    private val B = "00000000-0000-4000-8000-0000000000b2"

    private fun fixture(name: String): List<String> =
        javaClass.getResourceAsStream("/showdown/$name")!!.bufferedReader(Charsets.UTF_8).readLines()

    // ---- real protocol captured on Kanto (SCShowdownNode, 2026-11-24), player uuids anonymised ----

    @Test
    fun realSinglesVictory() {
        val r = ShowdownLogStats.parse(fixture("singles-victoria.log"))
        assertFalse(r.partial)
        assertEquals(31, r.turns)
        assertEquals(B, r.winnerName)
        val a = r.sides.getValue(A); val b = r.sides.getValue(B)
        // Checked by hand against the raw log (independent awk count, 2026-11-24).
        // 2.4.1: a voluntary switch is an action too (15 moves/cant + 8 switches).
        assertEquals(23, a.actions); assertEquals(8, a.voluntarySwitches); assertEquals(3, a.cant)
        assertEquals(31, b.actions); assertEquals(0, b.voluntarySwitches)
        // B: 4 moves into an immune Pokémon (Thunder Fang into Ground x3, Smog into Steel) + 1 miss; A: 1 miss.
        assertEquals(5, b.noEffect); assertEquals(1, a.noEffect)
        assertEquals(5, a.forcedSwitches, "replacements after A's faints")
        // The winner knocked out all 6 of A's Pokémon: most of their HP came from B's moves.
        assertTrue(b.dmgPct in 60..100, "winner dmg ${b.dmgPct}")
        assertTrue(a.dmgPct < b.dmgPct)
    }

    @Test
    fun realForfeitAfterThreeTurns() {
        val r = ShowdownLogStats.parse(fixture("singles-rendicion.log"))
        assertFalse(r.partial, ">forcelose still produces |win|")
        assertEquals(3, r.turns)
        assertEquals(A, r.winnerName)
    }

    @Test
    fun realDoublesSpreadMoveIsOneActionWithEffect() {
        val log = fixture("doubles-area.log")
        val r = ShowdownLogStats.parse(log)
        assertFalse(r.partial)
        assertEquals(10, r.turns)
        // Cut the log right after the Dazzling Gleam spread line and its results: B has that action with effect.
        val i = log.indexOfFirst { it.contains("|Dazzling Gleam|") && it.contains("[spread]") }
        assertTrue(i > 0)
        val j = (i + 1 until log.size).first { k -> log[k].startsWith("|move|") || log[k].startsWith("|turn|") || log[k].startsWith("|upkeep") }
        val before = ShowdownLogStats.parse(log.subList(0, i)).sides.getValue(B)
        val after = ShowdownLogStats.parse(log.subList(0, j)).sides.getValue(B)
        assertEquals(before.actions + 1, after.actions)
        assertEquals(before.noEffect, after.noEffect, "the spread action had an effect: ${log.subList(i, j)}")
        assertTrue(after.dmgDealtRaw > before.dmgDealtRaw)
    }

    @Test
    fun realTriplesForfeitTurnOne() {
        val r = ShowdownLogStats.parse(fixture("triples-rendicion.log"))
        assertFalse(r.partial)
        assertEquals(1, r.turns)
    }

    // ---- synthetic cases ----

    private fun header(teamA: Int = 2, teamB: Int = 2) = listOf(
        "update\n|player|p1|$A||\n|player|p2|$B||\n|teamsize|p1|$teamA\n|teamsize|p2|$teamB\n|gametype|doubles\n|start",
        "|switch|p1a: x1|Garchomp, x1|100/100\n|switch|p1b: x2|Pikachu, x2|100/100\n" +
            "|switch|p2a: y1|Gengar, y1|100/100\n|switch|p2b: y2|Skarmory, y2|100/100\n|turn|1"
    )

    @Test
    fun spreadHittingOneFoeAndImmuneOnTheOtherIsOneActionWithEffect() {
        val log = header() + listOf(
            "|move|p1a: x1|Earthquake|p2a: y1|[spread] p2a,p2b",
            "|-damage|p2a: y1|40/100",
            "|-immune|p2b: y2",
            "|-damage|p1b: x2|50/100",   // ally hit: not damage dealt to the foe
            "|upkeep\n|turn|2\n|win|$A"
        )
        val a = ShowdownLogStats.parse(log).sides.getValue(A)
        assertEquals(1, a.actions)
        assertEquals(0, a.noEffect)
        assertEquals(30, a.dmgPct, "60 % off one of two foe Pokémon = 30")
    }

    @Test
    fun failedOrImmuneOrProtectedMovesAreWithoutEffect() {
        val log = header() + listOf(
            "|move|p1a: x1|Earthquake|p2b: y2", "|-immune|p2b: y2",
            "|move|p1b: x2|Thunder Wave|p2a: y1", "|-fail|p2a: y1",
            "|move|p2a: y1|Shadow Ball|p1a: x1", "|-activate|p1a: x1|move: Protect",
            "|move|p2b: y2|Swords Dance|p2b: y2", "|-boost|p2b: y2|atk|2",
            "|turn|2\n|win|$B"
        )
        val r = ShowdownLogStats.parse(log)
        assertEquals(2, r.sides.getValue(A).actions); assertEquals(2, r.sides.getValue(A).noEffect)
        assertEquals(2, r.sides.getValue(B).actions); assertEquals(1, r.sides.getValue(B).noEffect)
    }

    @Test
    fun residualDamageNeverCounts() {
        val log = header() + listOf(
            "|move|p1a: x1|Toxic|p2a: y1", "|-status|p2a: y1|tox",
            "|upkeep", "|-damage|p2a: y1|88/100 tox|[from] psn",
            "|move|p1a: x1|Tackle|p2a: y1", "|-damage|p2a: y1|80/100 tox",
            "|move|p2a: y1|Brave Bird|p1a: x1", "|-damage|p1a: x1|70/100", "|-damage|p2a: y1|70/100 tox|[from] Recoil",
            "|turn|2\n|win|$A"
        )
        val r = ShowdownLogStats.parse(log)
        assertEquals(4, r.sides.getValue(A).dmgPct, "only Tackle: 8 % / 2 Pokémon")
        assertEquals(15, r.sides.getValue(B).dmgPct, "recoil on itself is not damage dealt")
        assertEquals(0, r.sides.getValue(A).noEffect)
    }

    @Test
    fun switchesAreClassified() {
        val log = header() + listOf(
            "|switch|p1a: x3|Rotom, x3|100/100",                         // voluntary
            "|move|p2a: y1|U-turn|p1a: x3", "|-damage|p1a: x3|80/100",
            "|switch|p2a: y3|Corviknight, y3|100/100",                   // pivot of the same slot
            "|move|p2b: y2|Whirlwind|p1b: x2", "|drag|p1b: x4|Ditto, x4|100/100",   // forced by the foe
            "|turn|2",
            "|move|p2a: y3|Brave Bird|p1a: x3", "|-damage|p1a: x3|0 fnt", "|faint|p1a: x3",
            "|upkeep",
            "|switch|p1a: x1|Garchomp, x1|100/100",                      // replacement after faint: forced
            "|turn|3\n|win|$B"
        )
        val r = ShowdownLogStats.parse(log)
        val a = r.sides.getValue(A); val b = r.sides.getValue(B)
        assertEquals(1, a.voluntarySwitches)
        assertEquals(2, a.forcedSwitches)
        assertEquals(1, b.pivots)
        assertEquals(0, b.voluntarySwitches)
    }

    @Test
    fun cantIsALostAction() {
        val log = header() + listOf("|cant|p1a: x1|slp", "|move|p2a: y1|Tackle|p1a: x1", "|-damage|p1a: x1|90/100", "|turn|2\n|win|$B")
        val a = ShowdownLogStats.parse(log).sides.getValue(A)
        assertEquals(1, a.actions); assertEquals(1, a.cant); assertEquals(0, a.noEffect)
    }

    @Test
    fun cutProtocolIsPartial() {
        val log = header() + listOf("|move|p1a: x1|Tackle|p2a: y1", "|-damage|p2a: y1|90/100")
        val r = ShowdownLogStats.parse(log)
        assertTrue(r.partial)
        assertTrue(r.toJson().contains("\"parcial\":true"))
    }

    @Test
    fun splitSecretLineIsNotCountedTwice() {
        val log = header() + listOf(
            "|move|p1a: x1|Tackle|p2a: y1", "|split|p2", "|-damage|p2a: y1|150/300", "|-damage|p2a: y1|50/100",
            "|turn|2\n|win|$A"
        )
        assertEquals(25, ShowdownLogStats.parse(log).sides.getValue(A).dmgPct)
    }

    @Test
    fun inputLinesAndRequestsAreIgnored() {
        val log = header() + listOf(">p1 move 1", "sideupdate\np1\n|request|{\"active\":[]}", "|turn|2\n|win|$A")
        val r = ShowdownLogStats.parse(log)
        assertEquals(0, r.sides[A]?.actions ?: 0)
    }
}
