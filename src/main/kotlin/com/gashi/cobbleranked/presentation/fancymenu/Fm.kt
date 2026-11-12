package com.gashi.cobbleranked.presentation.fancymenu

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import net.minecraft.server.network.ServerPlayerEntity
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties

/**
 * Bridge to the network's FancyMenu screens (shipped with the launcher). A Fabric mod cannot use the Bukkit console,
 * so it runs the same console commands the plugins use through the vanilla dispatcher, silently:
 * `execute as <uuid> run fmvariable set <var> false <value>` and `execute as <uuid> run openguiscreen <id> @s`.
 * Everything here must run on the server thread.
 */
class Fm(private val player: ServerPlayerEntity) {
    private val prefijo = "execute as ${player.uuidAsString} run "

    fun set(variable: String, valor: String?) {
        val v = if (valor.isNullOrBlank()) "-" else valor
        // Only what changed (Felix 16-10, laggy menus): FancyMenu keeps every variable on the client.
        // The shared notice window (sc_aviso_*) is written by other plugins too: always sent.
        // 2.1.8 · sc_fi_* (reward sheet) and sc_rv_* are shared with every plugin too: always sent
        if (!variable.startsWith("sc_aviso_") && !variable.startsWith("sc_fi") && !variable.startsWith("sc_rv_")) {
            val cache = enviados.computeIfAbsent(player.uuid) { HashMap() }
            if (cache[variable] == v) return
            cache[variable] = v
        }
        run(prefijo + "fmvariable set " + variable + " false " + v)
    }

    fun set(variable: String, valor: Int) = set(variable, valor.toString())
    fun set(variable: String, valor: Boolean) = set(variable, if (valor) "1" else "0")

    fun abrir(pantalla: String) = run(prefijo + "openguiscreen " + pantalla + " @s")

    fun cerrar() = run(prefijo + "closeguiscreen @s")

    /** Result window shared by every family (sc_aviso): ok/error, lines, and the screen its button returns to. */
    fun aviso(ok: Boolean, lineas: List<String>, volver: String) {
        val limpias = lineas.map { texto(it, 270) }.filter { it.isNotEmpty() }.take(8)
            .ifEmpty { listOf(if (ok) "Hecho." else "No se ha podido completar.") }
        set("sc_aviso_tipo", if (ok) "ok" else "error")
        set("sc_aviso_texto", limpias.joinToString("%n%"))
        set("sc_aviso_volver", volver)
        abrir("sc_aviso")
    }

    fun aviso(ok: Boolean, linea: String, volver: String) = aviso(ok, listOf(linea), volver)

    /**
     * 2.2.0 · this helper as the PokéNav v3 shop template wants it (Tienda3): the same console commands and the same
     * cache as [set], but a write that does not go out is thrown ([EnvioV3]) instead of swallowed.
     */
    fun envio(): Tienda3.Envio =
        EnvioV3({ cmd -> manda(prefijo + cmd) }, enviados.computeIfAbsent(player.uuid) { HashMap() })

    /** Like [run], but says whether the command ran for the player (false: no server, unknown command, no target). */
    private fun manda(cmd: String): Boolean {
        val server = ServiceLocator.server ?: return false
        return try {
            server.commandManager.dispatcher.execute(cmd, server.commandSource.withSilent()) > 0
        } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[RankedMenu] command failed: ${e.message}")
            false
        }
    }

    private fun run(cmd: String) {
        val server = ServiceLocator.server ?: return
        try {
            server.commandManager.executeWithPrefix(server.commandSource.withSilent(), cmd)
        } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[RankedMenu] command failed: ${e.message}")
        }
    }

    companion object {
        /** Last value sent of each variable, per player (server thread only). Cleared on join and quit: another
         *  server of the network may have changed the client's copy meanwhile. */
        private val enviados = java.util.concurrent.ConcurrentHashMap<java.util.UUID, HashMap<String, String>>()

        fun olvidar(uuid: java.util.UUID) { enviados.remove(uuid) }

        /** Characters FancyMenu would read as markdown/placeholders, plus colour codes. */
        private val MARCAS = Regex("[&§][0-9a-fk-orA-FK-OR]|[*_~`#%{}\\[\\]|<>\\\\§&\"]")
        private val ID = Regex("[a-z0-9_.:/-]{1,80}")

        /**
         * Plain text for a FancyMenu text element: colour codes and markdown characters removed, symbols the Minecraft
         * font lacks removed, then cut to [max] GUI units of the regular font (an ellipsis marks the cut).
         */
        fun texto(s: String?, max: Int, negrita: Boolean = false): String {
            if (s == null) return ""
            val b = StringBuilder()
            for (c in s.replace(MARCAS, "")) {
                when {
                    c == '\n' || c == '\r' || c == '\t' -> b.append(' ')
                    c < ' ' -> {}
                    c.code <= 0x024F || c == '·' || c == '…' || c == '¡' || c == '¿' -> b.append(c)
                }
            }
            return corta(b.toString().replace(Regex(" {2,}"), " ").trim(), max, negrita)
        }

        fun corta(t: String, max: Int, negrita: Boolean = false): String {
            if (ancho(t, negrita) <= max) return t
            val lim = max - ancho("…", negrita)
            var w = 0
            val b = StringBuilder()
            for (c in t) {
                val cw = ancho(c, negrita)
                if (w + cw > lim) break
                b.append(c); w += cw
            }
            return b.toString().trim() + "…"
        }

        /** Splits [t] into two lines of at most [max] units each (the second one cut if needed). */
        fun dosLineas(t: String, max: Int): Pair<String, String> {
            if (ancho(t) <= max) return t to ""
            val palabras = t.split(' ')
            for (i in palabras.size - 1 downTo 1) {
                val a = palabras.subList(0, i).joinToString(" ")
                if (ancho(a) <= max) return a to corta(palabras.subList(i, palabras.size).joinToString(" "), max)
            }
            return corta(t, max) to ""
        }

        fun ancho(t: String, negrita: Boolean = false): Int = t.sumOf { ancho(it, negrita) }

        private fun ancho(c: Char, negrita: Boolean): Int = (when (c) {
            'i', '.', ',', ':', ';', '!', '|', '\'', '¡' -> 2
            'l', '`' -> 3
            'I', 't', '[', ']', ' ' -> 4
            'f', 'k', '<', '>', '(', ')', '"', '*', '·' -> 5
            '@', '~' -> 7
            else -> 6
        }) + if (negrita && c != ' ') 1 else 0

        /** 1234567 → "1.234.567". */
        fun num(n: Long): String {
            val s = kotlin.math.abs(n).toString().reversed().chunked(3).joinToString(".").reversed()
            return if (n < 0) "-$s" else s
        }

        fun num(n: Int) = num(n.toLong())

        /** Safe resource id for an item key / component value (anything else becomes the fallback). */
        /** 2.1.8 · Display text safe for an fmvariable value WITHOUT the font filter of [texto] (keeps ₽, «»):
         *  markdown/placeholder characters, quotes and control characters removed. */
        fun limpio(s: String?): String =
            (s ?: "").replace(MARCAS, "").filter { it >= ' ' }.replace(Regex(" {2,}"), " ").trim()

        fun id(s: String?, otro: String): String = if (s != null && ID.matches(s.lowercase())) s.lowercase() else otro

        /** Player-head component for a name ("" when the name is not a valid player name). */
        fun cabeza(nombre: String?): String =
            if (nombre != null && Regex("[A-Za-z0-9_]{1,16}").matches(nombre)) "[profile={name:\"$nombre\"}]" else "[]"

        // ---- toggle: config/cobbleranked/fancymenu.properties (created on first use) ----
        @Volatile private var leido = false
        @Volatile private var activoPartida = true

        /**
         * Whether the match screens (ready check, team and lead selection) open as FancyMenu screens for players who
         * have FancyMenu. Off → everyone keeps the chest screens. Lets the network roll the jar out before the
         * launcher ships the screens.
         */
        fun pantallasDePartida(): Boolean {
            if (!leido) recargar()
            return activoPartida
        }

        fun recargar() {
            val f: Path = Path.of("config/cobbleranked/fancymenu.properties")
            val p = Properties()
            try {
                if (Files.exists(f)) Files.newBufferedReader(f).use { p.load(it) }
                else {
                    Files.createDirectories(f.parent)
                    Files.writeString(f, "# Match screens (ready check, team and lead selection) as FancyMenu screens for players with FancyMenu.\n" +
                        "# false = everyone keeps the chest screens.\ninMatchScreens=true\n")
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.warn("[RankedMenu] fancymenu.properties: ${e.message}")
            }
            activoPartida = p.getProperty("inMatchScreens", "true").trim().equals("true", true)
            leido = true
        }

        /**
         * True when this client did FancyMenu's handshake (FancyMenu's own server-side registry, read by reflection)
         * and its screen set has every ranked screen (2.1.2: an older set gets the chest screens, exactly like a client
         * without FancyMenu; PantallasVersion, Felix 16-10).
         */
        /**
         * 2.2.0 · FancyMenu's handshake alone, whatever the screen set holds: what the PokéNav v3 shop asks for
         * besides its own three screens (RankedExtra.usaV3).
         */
        fun fancy(player: ServerPlayerEntity): Boolean = try {
            val c = Class.forName("de.keksuccino.fancymenu.networking.PacketHandler")
            c.getMethod("isFancyMenuClient", ServerPlayerEntity::class.java).invoke(null, player) as? Boolean ?: false
        } catch (_: Throwable) {
            false
        }

        fun tieneFancyMenu(player: ServerPlayerEntity): Boolean = try {
            val c = Class.forName("de.keksuccino.fancymenu.networking.PacketHandler")
            (c.getMethod("isFancyMenuClient", ServerPlayerEntity::class.java).invoke(null, player) as? Boolean ?: false) &&
                PantallasVersion.ok(player.commandTags, "sc_ranked", "sc_ranked_", "sc_aviso")
        } catch (_: Throwable) {
            false
        }
    }
}
