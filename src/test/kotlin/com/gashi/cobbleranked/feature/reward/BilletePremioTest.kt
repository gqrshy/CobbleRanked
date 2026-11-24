package com.gashi.cobbleranked.feature.reward

import com.gashi.cobbleranked.core.model.reward.PendingReward
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BilletePremioTest {

    private val u = UUID.fromString("46a16e1b-b79d-4cd7-9cfe-4e1d14f48de2")

    private fun row(id: String, season: String, type: String, claimed: Boolean = false, cmds: List<String> = emptyList()) =
        PendingReward(id = id, uuid = u, seasonName = season, rewardType = type, commands = cmds, claimed = claimed)

    @Test
    fun seasonNumber() {
        assertEquals(4, BilletePremio.numeroTemporada("Season 4"))
        assertEquals(12, BilletePremio.numeroTemporada(" season 12 "))
        assertNull(BilletePremio.numeroTemporada("Prueba"))
        assertNull(BilletePremio.numeroTemporada("Season 4b"))
        assertNull(BilletePremio.numeroTemporada(null))
    }

    @Test
    fun automaticOnlyFromSeason4AndRealTypes() {
        assertTrue(BilletePremio.cuentaAutomatica(row("season_SINGLES_x_Season 4_$u", "Season 4", "season")))
        assertTrue(BilletePremio.cuentaAutomatica(row("rank_ELITE_Season 5_$u", "Season 5", "rank")))
        assertFalse(BilletePremio.cuentaAutomatica(row("season_SINGLES_x_Season 3_$u", "Season 3", "season")))
        assertFalse(BilletePremio.cuentaAutomatica(row("season_SINGLES_x_Season 4_$u", "Season 4", "season", claimed = true)))
        assertFalse(BilletePremio.cuentaAutomatica(row("prueba_1", "Prueba", "prueba")))
    }

    @Test
    fun titles() {
        assertEquals("Premio ranked · Season 4 · Individual", BilletePremio.titulo(row("season_SINGLES_singles_champion_Season 4_$u", "Season 4", "season")))
        assertEquals("Premio ranked · Season 4 · Dobles", BilletePremio.titulo(row("season_DOUBLES_top10_Season 4_$u", "Season 4", "season")))
        assertEquals("Premio de rango ELITE · Season 4", BilletePremio.titulo(row("rank_ELITE_Season 4_$u", "Season 4", "rank")))
    }

    @Test
    fun prizeLinesFromRealSeason4Commands() {
        val cmds = listOf(
            "/essentials:economy give {player} 500000",
            "crates key give {player} llave_legendarios 1",
            "crates key give {player} llave_objetos_evolutivos 2",
            "ruleta add {player} 1",
            "cosmetics admin grantOffline {uuid} samurai",
        )
        assertEquals(
            listOf("500.000 ₽", "1 llave Legendario", "2 llaves Evolución", "1 ruleta", "Cosmético samurai"),
            BilletePremio.lineasPremio(cmds)
        )
        assertEquals(listOf("1 llave Z"), BilletePremio.lineasPremio(listOf("crates key give {player} llave_z 1")))
        assertEquals(listOf("25.000 ₽"), BilletePremio.lineasPremio(listOf("eco give {player} 25000")))
        assertEquals(listOf("300 SCC vinculados", "50 tokens"), BilletePremio.lineasPremio(listOf("admineconomy add sccvinculado {player} 300", "admineconomy add token {player} 50")))
    }

    @Test
    fun rankRowWithJoinedCommands() {
        val raw = "scdk unavez {player} ranked_evolucion_i herreria givefragment megashard 5 {player} ; essentials:economy give {player} 50000 ; crates key give {player} llave_evento 3 || herreria givefragment megashard"
        // 2.3.16: the ticket text splits the scdk unavez lists (only one is paid) with the /ranked descriptor
        val s = BilletePremio.seccionesPremio(listOf(raw))
        assertEquals(listOf("5 frag. Mega", "50.000 ₽", "3 llaves Evento"), s[0].lineas)
        assertEquals(listOf("1 frag. Mega"), s[1].lineas)
    }

    @Test
    fun unknownCommandsFallBack() {
        // shown with its own command word (never hidden); an empty list falls back to the generic line
        assertEquals(listOf("Premio «say»"), BilletePremio.lineasPremio(listOf("say hola")))
        assertEquals(listOf("Premio de la temporada"), BilletePremio.lineasPremio(emptyList()))
    }

    @Test
    fun claveIsStablePerRow() {
        assertEquals("ranked:season_SINGLES_x_Season 4_$u@1700000000000#abc", BilletePremio.clave("season_SINGLES_x_Season 4_$u", 1700000000000L, "abc"))
        val h = BilletePremio.huella(listOf("eco give {player} 1"))
        assertEquals(16, h.length)
        assertEquals(h, BilletePremio.huella(listOf("eco give {player} 1")))
        assertTrue(h != BilletePremio.huella(listOf("eco give {player} 2")))
        // split commands vs one command holding both joined by a newline (Codex cierre 10)
        assertTrue(BilletePremio.huella(listOf("a", "b")) != BilletePremio.huella(listOf("a\nb")))
        assertTrue(BilletePremio.huella(listOf("a;", "b")) != BilletePremio.huella(listOf("a", ";b")))
    }

    @Test
    fun unaVezShowsFirstAndRepeatApart() {
        // Codex cierre 11: only one of the two lists is paid, the ticket must not add them up
        val s = BilletePremio.seccionesPremio(listOf(
            "scdk unavez {player} ranked_oro eco give {player} 50000 ; crates key give {player} evento 3 || eco give {player} 10000",
            "cosmetics admin grantOffline {uuid} aura_oro"))
        assertEquals(3, s.size)
        assertEquals(null, s[0].condicion)
        assertEquals(listOf("Cosmético aura oro"), s[0].lineas)
        assertEquals(listOf("50.000 ₽", "3 llaves Evento"), s[1].lineas)
        assertEquals(listOf("10.000 ₽"), s[2].lineas)
        val sinRepeticion = BilletePremio.seccionesPremio(listOf("scdk unavez {player} ranked_oro eco give {player} 50000"))
        assertEquals(listOf("Sin premio al repetirlo"), sinRepeticion.last().lineas)
        assertEquals(listOf(null), BilletePremio.seccionesPremio(listOf("eco give {player} 5")).map { it.condicion })
    }
}
