package com.gashi.cobbleranked.feature.reward

import com.google.gson.Gson
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 2.4.30 · Notes on this server's disk of what [EntregaPremios] could not tell the database: one JSON object per line.
 * Small by nature (a handful of entries while the database is unreachable), so every change rewrites the whole file
 * through a temporary one and an atomic move.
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

    /** false = kept in memory only (the disk refused the write). */
    @Synchronized
    fun anotar(e: Entrada): Boolean {
        cargar()
        entradas += e
        return escribir()
    }

    @Synchronized
    fun quitar(e: Entrada) {
        cargar()
        if (entradas.remove(e)) escribir()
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
