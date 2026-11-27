package com.gashi.cobbleranked.presentation.fancymenu

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ComandoDeFondoTest {

    @Test
    fun losComandosDeFondoDelModNoCuentan() {
        // exactly what the PokéNav and the x3 kit sent around Felix's failed clicks on Kanto (27-11)
        for (c in listOf(
            "scnav3 usos ranked:1", "/scnav3 usos ranked:2", "scnav3 datos", "scnav3 abierta 19", "scnav3 hola a9eeb62d 2 3",
            "scvisto pantalla:sc_t3_fidelidad", "scpantallas 207", "cartera nav3 saldos a9eeb62d",
            "x3 ranked abierto fe9b4c7a e8809a74 1", "x3 ranked listo fe9b4c7a e8809a74 1 1",
            "x3 ranked visto fe9b4c7a e8809a74 01f53a20", "x3 builder hola 01902d9c 2", "SCNAV3 USOS ranked:1",
        )) assertTrue(ComandoDeFondo.es(c), c)
    }

    @Test
    fun loQueElJugadorPideSiCuenta() {
        for (c in listOf(
            "ranked menu", "ranked menu buscar competitivo individual x3:fe9b4c7a.e8809a74.01f53a20", "menu", "pokenav",
            "shop menu t3 mod 0962a01f", "cartera menu energia", "x3 ranked fuera fe9b4c7a e8809a74 1", "x3 ranked menu",
            "x3", "cobblebuilder menu", "pc", "", "   ",
        )) assertFalse(ComandoDeFondo.es(c), c)
        assertFalse(ComandoDeFondo.es(null))
    }
}
