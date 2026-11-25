package com.gashi.cobbleranked.feature.reward

import com.google.gson.Gson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 2.4.30 · Notes on this server's disk of what [EntregaPremios] has not told the database yet: one JSON object per
 * line. Small by nature (a handful of entries while the database is unreachable), so every change rewrites the whole
 * file through a temporary one and an atomic move.
 *
 * 2.4.31 · The list in memory is the truth for this process; the file carries it over a restart. [anotar] keeps a note
 * only if the disk took it (the caller then takes another way out); [anotarSiempre] and [quitar] change the memory
 * whatever the disk says (a failing disk only matters if the server also restarts before it recovers).
 */
class DiarioEntregas(private val archivo: Path, private val aviso: (String, Throwable?) -> Unit = { _, _ -> }) {
    /** Gson fills the fields by reflection: every one may come back null from a damaged line. */
    data class Entrada(
        val tipo: String?,
        val id: String?,
        val marca: String?,
        val uuid: String?,
        val nombre: String?,
        val cmds: List<String>?,
        val ts: Long = 0
    )

    private val gson = Gson()
    private val entradas = ArrayList<Entrada>()
    private var cargado = false

    @Synchronized
    fun todas(): List<Entrada> {
        cargar()
        return ArrayList(entradas)
    }

    @Synchronized
    fun contiene(e: Entrada): Boolean {
        cargar()
        return entradas.contains(e)
    }

    /** Any note about the row [id]. */
    @Synchronized
    fun hay(id: String): Boolean {
        cargar()
        return entradas.any { it.id == id }
    }

    /** false = the disk refused it and the note is NOT kept: the caller must not act as if it were noted. */
    @Synchronized
    fun anotar(e: Entrada): Boolean {
        cargar()
        entradas += e
        if (escribir()) return true
        entradas.removeAt(entradas.lastIndex)
        return false
    }

    /**
     * Adds [nuevas] and drops [fuera] in one write of the file (both or neither on disk). In memory it happens
     * whatever the disk says. Returns whether the disk took it.
     */
    @Synchronized
    fun anotarSiempre(nuevas: List<Entrada>, fuera: Entrada? = null): Boolean {
        cargar()
        if (fuera != null) entradas.remove(fuera)
        entradas += nuevas
        return escribir()
    }

    /** Gone from memory at once; from the disk if it takes the write. */
    @Synchronized
    fun quitar(e: Entrada): Boolean {
        cargar()
        return if (entradas.remove(e)) escribir() else true
    }

    /** Writes the memory to disk again (a stop gives notes kept in memory only a last chance). */
    @Synchronized
    fun reescribir(): Boolean {
        cargar()
        return escribir()
    }

    private fun cargar() {
        if (cargado) return
        cargado = true
        if (!Files.exists(archivo)) return
        var rotas = 0
        try {
            for (linea in Files.readAllLines(archivo, Charsets.UTF_8)) {
                if (linea.isBlank()) continue
                val e = try { gson.fromJson(linea, Entrada::class.java) } catch (t: Throwable) { null }
                if (e?.tipo == null || e.id == null) rotas++ else entradas += e
            }
        } catch (t: Throwable) {
            rotas++
            aviso("notes file $archivo could not be read", t)
        }
        if (rotas > 0) {
            // The damaged original is kept aside: the next write would drop what could not be read.
            val copia = archivo.resolveSibling(archivo.fileName.toString() + ".roto-" + System.currentTimeMillis())
            try { Files.copy(archivo, copia) } catch (_: Throwable) {}
            aviso("notes file $archivo had $rotas unreadable line(s); original kept as $copia", null)
        }
    }

    private fun escribir(): Boolean = try {
        archivo.parent?.let { Files.createDirectories(it) }
        val tmp = archivo.resolveSibling(archivo.fileName.toString() + ".tmp")
        Files.write(tmp, entradas.map { gson.toJson(it) }, Charsets.UTF_8)
        try {
            Files.move(tmp, archivo, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp, archivo, StandardCopyOption.REPLACE_EXISTING)
        }
        true
    } catch (t: Throwable) {
        aviso("notes file $archivo could not be written", t)
        false
    }

    companion object {
        const val INSERTAR = "insertar"
        const val RESTAURAR = "restaurar"
    }
}
