package com.gashi.cobbleranked.feature.restriction

import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 2.4.19-2.4.21 · PvP is never on for a player in ranked. */
class PvpGuardTest {
    private val ranked = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val third = UUID.randomUUID()
    private val byLevel: (UUID) -> Boolean = RestrictionService::isRestricted

    @AfterTest
    fun reset() = RestrictionService.clearAll()

    @Test
    fun aPlayerInRankedCannotBeHitNorHit() {
        for (level in listOf(RestrictionLevel.QUEUE, RestrictionLevel.READY_CHECK, RestrictionLevel.ARENA)) {
            RestrictionService.setLevel(ranked, level)
            assertTrue(PvpGuard.blocks(ranked, other, byLevel), "$level: someone outside ranked hits a ranked player")
            assertTrue(PvpGuard.blocks(other, ranked, byLevel), "$level: a ranked player hits someone outside")
        }
    }

    @Test
    fun playersOutsideRankedAreLeftToTheirToggle() {
        RestrictionService.setLevel(ranked, RestrictionLevel.ARENA)
        assertFalse(PvpGuard.blocks(other, third, byLevel))
        RestrictionService.setLevel(ranked, RestrictionLevel.NONE)
        assertFalse(PvpGuard.blocks(ranked, other, byLevel), "after the match the toggle decides again")
    }

    @Test
    fun noAttackerEntityIsNoPlayer() {
        assertTrue(PvpGuard.playerOf(null) == null)
    }

    /** 2.4.20 · own arrows and potions still hurt. */
    @Test
    fun selfDamageIsAllowed() {
        RestrictionService.setLevel(ranked, RestrictionLevel.QUEUE)
        assertFalse(PvpGuard.blocks(ranked, ranked, byLevel), "own arrow / own potion")
    }

    /** 2.4.21 · a match being set up counts as ranked even with no restriction level (traveller just arrived, death). */
    @Test
    fun aMatchBeingSetUpCountsAsRankedWithoutARestriction() {
        val settingUp: (UUID) -> Boolean = { it == ranked }
        assertTrue(PvpGuard.blocks(ranked, other, settingUp))
        assertTrue(PvpGuard.blocks(other, ranked, settingUp))
        assertFalse(PvpGuard.blocks(other, third, settingUp))
    }

    /**
     * 2.4.24 · a host waiting for its cross-region rival loses its level when it opens a menu (mailbox items must not
     * be eaten by the drop block), but stays protected: isBusy alone counts as ranked (test above).
     */
    @Test
    fun aRestrictionOutsideQueueAndMatchIsStale() {
        val no: (UUID) -> Boolean = { false }
        assertTrue(StaleRestriction.isStale(ranked, inQueue = no, inMatch = no))
        assertFalse(StaleRestriction.isStale(ranked, inQueue = { true }, inMatch = no))
        assertFalse(StaleRestriction.isStale(ranked, inQueue = no, inMatch = { true }))
    }
}
