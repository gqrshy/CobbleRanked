package com.gashi.cobbleranked.integration.cobblemon

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SpectatorCleanupTest {

    private val andres = UUID.randomUUID()
    private val rival = UUID.randomUUID()
    private val other = UUID.randomUUID()

    @Test
    fun `removes ranked players from every spectated battle and leaves the rest`() {
        val battleA = UUID.randomUUID()
        val battleB = UUID.randomUUID()
        val specA = mutableSetOf(andres, other)
        val specB = mutableSetOf(rival)
        val removed = removeSpectators(listOf(battleA to specA, battleB to specB), listOf(andres, rival))
        assertEquals(setOf(andres to battleA, rival to battleB), removed.toSet())
        assertEquals(setOf(other), specA)
        assertTrue(specB.isEmpty())
    }

    @Test
    fun `nothing to remove when nobody is spectating`() {
        val spec = mutableSetOf(other)
        val removed = removeSpectators(listOf(UUID.randomUUID() to spec), listOf(andres, rival))
        assertTrue(removed.isEmpty())
        assertEquals(setOf(other), spec)
    }
}
