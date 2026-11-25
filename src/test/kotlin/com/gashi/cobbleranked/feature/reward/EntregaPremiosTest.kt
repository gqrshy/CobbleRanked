package com.gashi.cobbleranked.feature.reward

import java.util.UUID
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EntregaPremiosTest {
    private val dueno = UUID.fromString("12345678-1234-1234-1234-123456789abc")

    @Test
    fun `each delivery gets its own id inside the column size`() {
        val a = EntregaPremios.idNuevo("red", dueno, 1_764_000_000_000, 5)
        val b = EntregaPremios.idNuevo("red", dueno, 1_764_000_000_000, 6)
        val c = EntregaPremios.idNuevo("red", dueno, 1_764_000_000_001, 5)
        assertNotEquals(a, b)
        assertNotEquals(a, c)
        assertTrue(EntregaPremios.esSobrante(a))
        assertTrue(EntregaPremios.idNuevo("a".repeat(32), dueno, Long.MAX_VALUE, Long.MIN_VALUE).length <= 128)
        assertFalse(a.startsWith(BilletePremio.PREFIJO_PRUEBA))
        assertFalse(a.startsWith("rank_") || a.startsWith("season_"))
    }

    @Test
    fun `an overflow row is paid only on the scope that stored it`() {
        val prod = EntregaPremios.idNuevo("red", dueno, 1, 1)
        val pruebas = EntregaPremios.idNuevo("pruebas", dueno, 1, 1)
        val parecido = EntregaPremios.idNuevo("red_x", dueno, 1, 1)
        assertTrue(EntregaPremios.esDeAmbito(prod, "red"))
        assertFalse(EntregaPremios.esDeAmbito(pruebas, "red"))
        assertFalse(EntregaPremios.esDeAmbito(prod, "pruebas"))
        assertFalse(EntregaPremios.esDeAmbito(parecido, "red"))
        assertFalse(EntregaPremios.esDeAmbito("rank_ORO_Season 3_$dueno", "red"))
    }

    @Test
    fun `a stored stack command round-trips with spaces in its SNBT`() {
        val snbt = """{components:{"minecraft:custom_name":'"Caramelo raro del torneo"'},count:3,id:"cobblemon:rare_candy"}"""
        val g = EntregaPremios.leer(EntregaPremios.comando(3, "cobblemon:rare_candy", snbt))!!
        assertEquals(3, g.cantidad)
        assertEquals("cobblemon:rare_candy", g.item)
        assertEquals(snbt, g.snbt)
    }

    @Test
    fun `real prize commands are never read as stored stacks`() {
        assertNull(EntregaPremios.leer("give {player} cobblemon:rare_candy 3"))
        assertNull(EntregaPremios.leer("rksobra x cobblemon:rare_candy {}"))
        assertNull(EntregaPremios.leer("rksobra 0 cobblemon:rare_candy {}"))
        assertNull(EntregaPremios.leer("rksobra 3 cobblemon:rare_candy"))
        assertNull(EntregaPremios.leer(""))
    }

    @Test
    fun `rows are cut by bytes, not characters, and keep every stack in order`() {
        val ancho = EntregaPremios.comando(1, "minecraft:writable_book", "ñ".repeat(20_000)) // 2 bytes per char
        assertTrue(ancho.length < EntregaPremios.MAX_FILA && EntregaPremios.bytes(ancho) > 40_000)
        val cmds = listOf(ancho, ancho, EntregaPremios.comando(2, "minecraft:stone", "b64:AAAA"), ancho)
        val filas = EntregaPremios.partir(cmds)
        assertEquals(cmds, filas.flatten())
        assertEquals(3, filas.size)
        assertTrue(filas.all { f -> f.sumOf { EntregaPremios.bytes(it) + 1 } <= EntregaPremios.MAX_FILA })
        assertEquals(listOf(listOf("a"), listOf("b")), EntregaPremios.partir(listOf("a", "b"), 2))
        assertTrue(EntregaPremios.partir(emptyList()).isEmpty())
    }

    @Test
    fun `a base64 stack is one line with no separator of the commands column`() {
        val crudo = "line1" + 10.toChar() + "line2" + 1.toChar()
        val cmd = EntregaPremios.comando(1, "minecraft:writable_book", EntregaPremios.B64 + java.util.Base64.getEncoder().encodeToString(crudo.toByteArray()))
        assertFalse(10.toChar() in cmd || 1.toChar() in cmd)
        assertEquals(1, EntregaPremios.leer(cmd)!!.cantidad)
    }

    // 2.4.36 · a menu closed (coroutine cancelled) while the database writes the claim never skips the delivery
    @Test
    fun `a claim written while the caller is cancelled still answers true`() {
        var respuesta: Boolean? = null
        kotlinx.coroutines.runBlocking {
            val trabajo = launch {
                respuesta = EntregaPremios.reclamarReservado(null) {
                    kotlinx.coroutines.delay(100)
                    true
                }
            }
            kotlinx.coroutines.delay(20)
            trabajo.cancel()
            trabajo.join()
        }
        assertEquals(true, respuesta)
    }

    @Test
    fun `a claim that did not happen answers false and an error is rethrown`() {
        val no = kotlinx.coroutines.runBlocking { EntregaPremios.reclamarReservado(null) { false } }
        assertFalse(no)
        val fallo = runCatching { kotlinx.coroutines.runBlocking { EntregaPremios.reclamarReservado(null) { error("db down") } } }
        assertTrue(fallo.exceptionOrNull()?.message == "db down")
    }
}
