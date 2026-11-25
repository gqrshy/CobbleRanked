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

    /** 2.4.20 · own arrows and potions still hurt; author-less damage a player may cause never hurts a ranked player. */
    @Test
    fun selfDamageIsAllowedAndUnattributedDamageIsBlockedOnlyInRanked() {
        RestrictionService.setLevel(ranked, RestrictionLevel.QUEUE)
        assertFalse(PvpGuard.blocks(ranked, ranked), "own arrow / own potion")
        assertFalse(PvpGuard.cancels(ranked, ranked, unattributed = false))
        assertTrue(PvpGuard.cancels(ranked, null, unattributed = true), "poison tick / bed explosion / lightning")
        assertFalse(PvpGuard.cancels(ranked, null, unattributed = false), "fall, lava, mobs: untouched")
        assertFalse(PvpGuard.cancels(other, null, unattributed = true), "outside ranked: untouched")
        assertTrue(PvpGuard.cancels(ranked, other, unattributed = false))
    }

    /** 2.4.20 · a host waiting for its cross-region rival keeps READY_CHECK (and the PvP block) when it opens a menu. */
    @Test
    fun aPendingCrossRegionMatchIsNotAStaleRestriction() {
        val no: (UUID) -> Boolean = { false }
        assertFalse(StaleRestriction.isStale(ranked, inQueue = no, inMatch = no, crossRegionPending = { it == ranked }))
        assertTrue(StaleRestriction.isStale(ranked, inQueue = no, inMatch = no, crossRegionPending = no))
        assertFalse(StaleRestriction.isStale(ranked, inQueue = { true }, inMatch = no, crossRegionPending = no))
    }
}
