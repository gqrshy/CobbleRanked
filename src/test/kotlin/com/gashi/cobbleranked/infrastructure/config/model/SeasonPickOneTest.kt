package com.gashi.cobbleranked.infrastructure.config.model

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SeasonPickOneTest {

    private val pool = listOf("amoonguss", "hitmontop", "whimsicott", "gardevoir", "gyarados", "excadrill", "scizor")
        .map { "pokegiveother {player} $it shiny" }

    private fun reward(commands: List<String>, pickOne: List<String> = emptyList()) =
        SeasonRankReward(id = "t", rankRange = "4-5", displayName = "T", commands = commands, pickOne = pickOne)

    @Test
    fun noPoolKeepsCommandsAsIs() {
        val r = reward(listOf("eco give {player} 15000"))
        assertEquals(listOf("eco give {player} 15000"), r.resolveCommands(Random(1)))
        assertTrue(r.hasRewards())
    }

    @Test
    fun poolAddsExactlyOneEntryAfterTheFixedCommands() {
        val r = reward(listOf("eco give {player} 15000"), pool)
        repeat(50) { seed ->
            val c = r.resolveCommands(Random(seed))
            assertEquals(2, c.size)
            assertEquals("eco give {player} 15000", c[0])
            assertTrue(c[1] in pool)
        }
    }

    @Test
    fun drawIsUniformOverThePool() {
        val r = reward(emptyList(), pool)
        val rnd = Random(42)
        val counts = pool.associateWith { 0 }.toMutableMap()
        val n = 70_000
        repeat(n) { val c = r.resolveCommands(rnd).single(); counts[c] = counts.getValue(c) + 1 }
        val expected = n / pool.size
        counts.values.forEach { assertTrue(it in (expected * 0.95).toInt()..(expected * 1.05).toInt(), "count $it vs $expected") }
    }

    @Test
    fun blankPoolEntriesAreIgnoredAndEmptyMeansNothing() {
        assertFalse(reward(emptyList(), listOf("", "  ")).hasRewards())
        assertEquals(emptyList(), reward(emptyList(), listOf("", " ")).resolveCommands())
        assertTrue(reward(emptyList(), listOf("", "pokegiveother {player} scizor")).hasRewards())
        assertEquals(listOf("pokegiveother {player} scizor"), reward(emptyList(), listOf("", "pokegiveother {player} scizor")).resolveCommands())
    }
}
