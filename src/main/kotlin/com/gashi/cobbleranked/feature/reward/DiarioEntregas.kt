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
 *
 * 2.4.32 · A file that exists but cannot be read is never overwritten: the read is retried before every write, and
 * until it works nothing is written (what was added meanwhile is merged with the file once it can be read). A write
 * that fails leaves the diary [sucio] until one works, whatever the list holds, so an empty list is written too.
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
        val ts: Long = 0,
        /** reward_type of the row an `insertar` note creates; null (notes before 2.4.32) = a stored-stack row. */
        val fila: String? = null,
        /**
         * 2.4.37 · Proof id of the claim this prize was reserved for (missions, milestones, mailbox rows): the note is
         * inserted only if that claim wrote its proof (`entrega_fichas`), otherwise dropped. null = always inserted
         * (match prizes, stored stacks, notes before 2.4.37).
         */
        val ficha: String? = null
    )

    private val gson = Gson()
    private val entradas = ArrayList<Entrada>()
    private var cargado = false
    private var sucio = false

    /** The disk does not hold what memory holds (a write failed, or the file could not be read yet). */
    @Synchronized
    fun sucio(): Boolean = sucio || !cargado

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
        entradas.remove(e)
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

    /** Writes only when the disk is behind memory ([sucio]), an empty list included. true = the disk is up to date. */
    @Synchronized
    fun reescribirSiSucio(): Boolean = if (sucio()) escribir() else true

    /**
     * Reads the file once. A missing file is an empty diary; a file that exists but cannot be read (or whose existence
     * cannot be told) leaves the diary unloaded: the next call tries again, and [escribir] refuses until it works.
     * Notes added in memory meanwhile are kept after the ones read from the file.
     */
    private fun cargar(): Boolean {
        if (cargado) return true
        val leidas = ArrayList<Entrada>()
        var rotas = 0
        if (!Files.notExists(archivo)) {
            val lineas = try {
                if (!Files.exists(archivo)) throw java.io.IOException("cannot tell whether $archivo exists")
                Files.readAllLines(archivo, Charsets.UTF_8)
            } catch (t: Throwable) {
                aviso("notes file $archivo could not be read (will retry; nothing is written over it meanwhile)", t)
                return false
            }
            for (linea in lineas) {
                if (linea.isBlank()) continue
                val e = try { gson.fromJson(linea, Entrada::class.java) } catch (t: Throwable) { null }
                if (e?.tipo == null || e.id == null) rotas++ else leidas += e
            }
        }
        if (rotas > 0) {
            // The damaged original is kept aside: the next write drops the lines that could not be read.
            val copia = archivo.resolveSibling(archivo.fileName.toString() + ".roto-" + System.currentTimeMillis())
            try { Files.copy(archivo, copia) } catch (_: Throwable) {}
            aviso("notes file $archivo had $rotas unreadable line(s); original kept as $copia", null)
        }
        val nuevas = ArrayList(entradas)
        entradas.clear()
        entradas += leidas
        for (e in nuevas) if (!entradas.contains(e)) entradas += e
        cargado = true
        if (nuevas.isNotEmpty()) sucio = true
        return true
    }

    private fun escribir(): Boolean {
        if (!cargar()) {
            sucio = true
            return false
        }
        val ok = volcar()
        sucio = !ok
        return ok
    }

    private fun volcar(): Boolean = try {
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
