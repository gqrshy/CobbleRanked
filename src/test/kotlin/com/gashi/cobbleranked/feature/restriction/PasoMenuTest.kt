package com.gashi.cobbleranked.feature.restriction

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 2.4.50 · the room's commands pass the arena profile's command filter (Codex r1 H1: «Salir» was cut there). */
class PasoMenuTest {
    private fun pasa(c: String) = RestrictionService.PASO_MENU.matches(c)

    @Test
    fun salirOfTheRoomPasses() {
        assertTrue(pasa("ranked menu abandonar 3f2a9c1e-0b4d-4c55-9a1e-7d2b6c8e9f01 x3:0a1b2c3d.4e5f6a7b.8c9d0e1f"))
        assertTrue(pasa("cobbleranked:ranked menu abandonar 3f2a9c1e-0b4d-4c55-9a1e-7d2b6c8e9f01"))
    }

    @Test
    fun theStepsStillPass() {
        assertTrue(pasa("ranked menu listo x3:0a1b2c3d.4e5f6a7b.8c9d0e1f"))
        assertTrue(pasa("ranked menu equipo confirmar"))
        assertTrue(pasa("ranked menu lider elegir 3f2a9c1e-0b4d-4c55-9a1e-7d2b6c8e9f01"))
    }

    @Test
    fun otherMenuCommandsStayBlocked() {
        assertFalse(pasa("ranked menu buscar competitivo doubles"))
        assertFalse(pasa("ranked menu abandonar x; tp @a"))
        assertFalse(pasa("spawn"))
    }
}
