package com.gashi.cobbleranked.feature.reward

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ComandosRetiradosTest {
    @Test
    fun retiredPermissionsBecomeCosmetics() {
        assertEquals(ComandosRetirados.ALAS, ComandosRetirados.sustituto("lp user {player} permission set sc.cosmetico.ranked_s4_exclusivo true"))
        assertEquals(ComandosRetirados.ALAS, ComandosRetirados.sustituto("/lp user {player} permission set sc.cosmetico.ranked_s4_exclusivo"))
        for (f in listOf("singles", "doubles", "triples"))
            assertEquals(ComandosRetirados.KABUTO, ComandosRetirados.sustituto("lp user {player} permission set sc.titulo.ranked_s4_campeon_$f true"))
        assertEquals(ComandosRetirados.KABUTO, ComandosRetirados.sustituto("  lp  user Steve permission set sc.titulo.ranked_s4_campeon_singles true "))
    }

    @Test
    fun everythingElseIsUntouched() {
        assertNull(ComandosRetirados.sustituto("lp user {player} permission set sc.cosmetico.trayectoria_aura_500 true"))
        assertNull(ComandosRetirados.sustituto("lp user {player} permission set sc.titulo.ranked_s5_campeon_singles true"))
        assertNull(ComandosRetirados.sustituto("lp user {player} permission unset sc.cosmetico.ranked_s4_exclusivo"))
        assertNull(ComandosRetirados.sustituto("admineconomy add scc {player} 1250"))
        assertEquals("ruleta add {player} 10", ComandosRetirados.actual("ruleta add {player} 10"))
    }
}
