package com.gashi.cobbleranked.feature.reward

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DiarioEntregasTest {
    private fun entrada(id: String, cmds: List<String>? = null) =
        DiarioEntregas.Entrada(if (cmds == null) DiarioEntregas.RESTAURAR else DiarioEntregas.INSERTAR, id, "e:abc.1", "12345678-1234-1234-1234-123456789abc", "Ñandú", cmds, 42)

    @Test
    fun `notes survive a restart with every character of a command`() {
        val dir = Files.createTempDirectory("diario")
        val archivo = dir.resolve("sub").resolve("notas.jsonl")
        val raro = "rksobra 1 minecraft:writable_book {a:'ñ \"x\"'}" + 10.toChar() + "line2" + 1.toChar() + "fin"
        val a = entrada("sobra_red~1", listOf(raro, "rksobra 2 minecraft:stone b64:AAAA"))
        val b = entrada("sobra_red~2")
        val d = DiarioEntregas(archivo)
        assertTrue(d.anotar(a))
        assertTrue(d.anotar(b))
        assertEquals(2, Files.readAllLines(archivo).size) // one line per note, whatever the commands hold
        assertEquals(listOf(a, b), DiarioEntregas(archivo).todas())
    }

    @Test
    fun `a removed note is gone after a restart and the others stay`() {
        val archivo = Files.createTempDirectory("diario").resolve("notas.jsonl")
        val d = DiarioEntregas(archivo)
        val a = entrada("a")
        val b = entrada("b")
        d.anotar(a)
        d.anotar(b)
        d.quitar(a)
        assertEquals(listOf(b), DiarioEntregas(archivo).todas())
    }

    @Test
    fun `a damaged line is skipped, the good ones are kept and the original is copied aside`() {
        val dir = Files.createTempDirectory("diario")
        val archivo = dir.resolve("notas.jsonl")
        val a = entrada("a")
        DiarioEntregas(archivo).anotar(a)
        Files.write(archivo, (Files.readAllLines(archivo) + "{not json" + "{}"))
        val avisos = ArrayList<String>()
        val d = DiarioEntregas(archivo) { m, _ -> avisos += m }
        assertEquals(listOf(a), d.todas())
        assertEquals(1, avisos.size)
        assertTrue(Files.list(dir).use { s -> s.anyMatch { it.fileName.toString().contains(".roto-") } })
    }

    @Test
    fun `claim marks are unique and fit the reward_type column`() {
        val a = EntregaPremios.marcaNueva(5, 1_764_000_000_000)
        assertNotEquals(a, EntregaPremios.marcaNueva(6, 1_764_000_000_000))
        assertNotEquals(a, EntregaPremios.marcaNueva(5, 1_764_000_000_001))
        assertTrue(EntregaPremios.marcaNueva(Long.MIN_VALUE, Long.MAX_VALUE).length <= 32)
        assertTrue(EntregaPremios.marcaNueva(Long.MAX_VALUE, Long.MAX_VALUE).length <= 32)
        assertNotEquals(EntregaPremios.TIPO, a)
    }
}
