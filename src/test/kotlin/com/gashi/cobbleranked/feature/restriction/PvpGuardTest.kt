package com.gashi.cobbleranked.feature.restriction

import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 2.4.19 · PvP is never on for a player in any ranked phase. */
class PvpGuardTest {
    private val ranked = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val third = UUID.randomUUID()

    @AfterTest
    fun reset() = RestrictionService.clearAll()

    @Test
    fun aPlayerInRankedCannotBeHitNorHit() {
        for (level in listOf(RestrictionLevel.QUEUE, RestrictionLevel.READY_CHECK, RestrictionLevel.ARENA)) {
            RestrictionService.setLevel(ranked, level)
            assertTrue(PvpGuard.blocks(ranked, other), "$level: someone outside ranked hits a ranked player")
            assertTrue(PvpGuard.blocks(other, ranked), "$level: a ranked player hits someone outside")
        }
    }

    @Test
    fun playersOutsideRankedAreLeftToTheirToggle() {
        RestrictionService.setLevel(ranked, RestrictionLevel.ARENA)
        assertFalse(PvpGuard.blocks(other, third))
        RestrictionService.setLevel(ranked, RestrictionLevel.NONE)
        assertFalse(PvpGuard.blocks(ranked, other), "after the match the toggle decides again")
    }

    @Test
    fun noAttackerEntityIsNoPlayer() {
        assertTrue(PvpGuard.playerOf(null) == null)
    }
}
