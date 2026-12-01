package com.gashi.cobbleranked.presentation.fancymenu

import com.cobblemon.mod.common.Cobblemon
import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.model.player.RankTier
import com.gashi.cobbleranked.core.service.DailyEloTracker
import com.gashi.cobbleranked.integration.permission.Permissions
import com.gashi.cobbleranked.presentation.command.RankedCommand
import com.gashi.cobbleranked.presentation.gui.screen.LeadSelectionGui
import com.gashi.cobbleranked.presentation.gui.screen.MatchReadyGui
import com.gashi.cobbleranked.presentation.gui.screen.TeamSelectionGui
import com.gashi.cobbleranked.x3.adaptador.AdaptadorX3
import com.gashi.cobbleranked.x3.comun.Limites
import com.gashi.cobbleranked.x3.fabric.X3Fabric
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.server.network.ServerPlayerEntity
import java.text.Normalizer
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 2.4.46 · PokéNav v3 T6: the ranked screens drawn by the mod from their approved sheets (contract x3, family
 * `ranked`, kit `ranked.json`): `sc_ranked` (Jugar, type t6_ranked_jugar), `sc_ranked_equipo` (the match room: ready
 * check, team order and lead, type t6_ranked_equipo) and `sc_ranked_premios` (rank, season and milestone prizes and
 * the mailbox). The state stays where it was (the step GUIs, the queue, the reward manager); this object only carries
 * it. The buttons that change something (Buscar, Listo, the swap of two cards, Confirmar, the lead, Reclamar) are x3
 * attempts admitted once against the visit that showed them and answered once; tabs and switches only navigate.
 * Without a capable mod nothing here runs: FancyMenu and the chest menus stay as before.
 * Server thread unless said otherwise.
 */
object RankedX3 {

    private const val FAMILIA = "ranked"
    const val JUGAR = "sc_ranked"
    const val SALA = "sc_ranked_equipo"
    const val PREMIOS = "sc_ranked_premios"
    private const val NO_AHORA = "Ahora no se puede: vuelve a abrir el menú."
    private const val HUIDA = "Salir ahora cuenta como huida"
    private const val CANCELA = "Salir cancela la partida"
    private const val TOPE_FILAS = 40

    /** Emblem pieces of the kit (Arte `rango_<slug>`); any other rank falls back to the plain `rango`. */
    private val EMBLEMAS = setOf(
        "alfa", "as", "combatiente", "cria", "dinamax", "elite", "entrenador", "evolucion_i", "evolucion_ii",
        "forma_final", "gigamax", "huevo", "legendario_mayor", "legendario_menor", "legendario", "maestro",
        "mega_evolucion", "mega", "origen", "paradoja", "partner", "pro", "pseudo_legendario", "salvaje", "singular",
        "ultra", "ultraente", "variocolor",
    )
    private val ESPECIE = Regex("[a-z0-9_]{1,40}")
    private val ASPECTO = Regex("[a-z0-9_-]{1,40}")
    private val SIN_FORMA = setOf("shiny", "male", "female")
    private val TOPE_DIA = Regex("ranked_victoria\\s+(\\d+)")
    private val DINERO = Regex("economy give \\{player\\} (\\d+)")
    private val MADRID = ZoneId.of("Europe/Madrid")

    @Volatile private var x3: X3Fabric? = null
    @Volatile private var fam: AdaptadorX3.Familia? = null

    /** The screen of the family each player's mod shows, and the last snapshot it got. */
    private val vistas = ConcurrentHashMap<UUID, String>()
    private val enviadas = ConcurrentHashMap<UUID, Map<String, String>>()
    /** The route of the last Jugar/Premios screen (for the fallback and the refresh): `[]`, `[premios, tipo]`. */
    private val rutas = ConcurrentHashMap<UUID, List<String>>()
    /** The step GUI the x3 room shows (its own ticks repaint it; a FancyMenu fallback clears it). */
    private val pasoX3 = ConcurrentHashMap<UUID, Any>()
    /** Team order the player arranged on the room, per team selection. */
    private val orden = ConcurrentHashMap<UUID, Pair<TeamSelectionGui, MutableList<UUID>>>()
    /** Stable end of the step's clock (ms epoch) per step GUI: the countdown never republishes for a jitter. */
    private val finPaso = ConcurrentHashMap<UUID, Pair<Any, Long>>()
    /** «Salvaje · 1.184» of both sides of the room, read once per match off the server thread. */
    private val rangosSala = ConcurrentHashMap<UUID, Triple<UUID, String, String>>()
    private val ultimaCarga = ConcurrentHashMap<UUID, Long>()
    /**
     * Claim vouchers of the last Premios snapshot painted: a short id without spaces (the kit refuses an argument with
     * one, and reward keys carry the season name, «Season 5») → the reward key. Stable per key across refreshes.
     */
    private val vales = ConcurrentHashMap<UUID, Map<String, String>>()
    /** Connections whose mod did not draw a ranked screen (a mod without the ranked kit): the routes of before. */
    private val sinKit = ConcurrentHashMap.newKeySet<UUID>()
    /** A room step asked of the mod: the visit before it, and whether the mod mounted it (never shown = fallback). */
    private class Montaje(val gui: Any, val previa: String?) { @Volatile var visto = false }
    private val montajes = ConcurrentHashMap<UUID, Montaje>()
    /** True while the fallback runs: it must never call the adapter. */
    private var enRespaldo = false
    private var ticks = 0

    // ================================================================ life

    /** CobbleRankedMod.onInitialize, once (the adapter registers its own channel, tick, join, quit and stop hooks). */
    fun init() {
        if (x3 != null) return
        val nuevo = X3Fabric(java.util.function.Supplier { ServiceLocator.server }) { CobbleRankedMod.logger.info(it) }
        fam = nuevo.familia(FAMILIA, Limites.porDefecto(), AdaptadorX3.Respaldo { u, vista, fallida -> respaldo(u, vista, fallida) })
        nuevo.activa()
        x3 = nuevo
        ServerTickEvents.END_SERVER_TICK.register {
            ticks++
            if (montajes.isNotEmpty()) vigilaMontajes(ticks % 10 == 0)
            if (ticks % 40 == 0) refresca()
        }
    }

    fun olvida(u: UUID) {
        vistas.remove(u); enviadas.remove(u); rutas.remove(u); pasoX3.remove(u); orden.remove(u)
        finPaso.remove(u); rangosSala.remove(u); ultimaCarga.remove(u); vales.remove(u); sinKit.remove(u)
        montajes.remove(u)
    }

    fun capaz(p: ServerPlayerEntity): Boolean = fam?.capaz(p.uuid) == true && p.uuid !in sinKit

    /**
     * Every tick: a room step counts as shown once the mod mounted its visit. Every 10 ticks: one whose opening died
     * without ever being mounted (the mod drops an opening that lands on an open inventory or another screen, and says
     * nothing more) gets the screen of before, so the ready check never runs out on a player who never saw it.
     */
    private fun vigilaMontajes(revisa: Boolean) {
        val f = fam ?: return
        for ((u, m) in montajes.entries.toList()) {
            if (pasoX3[u] !== m.gui) { montajes.remove(u, m); continue }
            if (m.visto) continue
            val v = f.visita(u)
            if (v != null && v != m.previa) { m.visto = true; continue }
            if (revisa && !f.conPantalla(u)) {
                montajes.remove(u, m)
                respaldo(u, SALA, false)
            }
        }
    }

    /** True while the player's mod shows (or is loading) a screen of this family. */
    fun tieneVisita(u: UUID): Boolean = fam?.conPantalla(u) == true

    private fun jugador(u: UUID): ServerPlayerEntity? = ServiceLocator.server?.playerManager?.getPlayer(u)

    private fun respaldo(u: UUID, vista: String, fallida: Boolean) {
        val p = jugador(u) ?: return
        vistas.remove(u); enviadas.remove(u)
        val gui = pasoX3.remove(u)
        val ruta = rutas.remove(u) ?: emptyList()
        montajes.remove(u)
        // the mod was asked and drew nothing (a mod without the ranked kit): this connection keeps the menus of before,
        // or /ranked would ask it again and again
        if (fallida) sinKit += u
        enRespaldo = true
        try {
            if (vista == SALA) {
                val g = gui ?: pasoDe(u) ?: return
                val fancy = !fallida && Fm.tieneFancyMenu(p)
                when (g) {
                    is MatchReadyGui -> if (g.isClosed()) Unit else if (fancy) RankedMenu.listo(p, g, true) else g.abrirCofre()
                    is TeamSelectionGui -> if (fancy) RankedMenu.equipo(p, g, true) else g.abrirCofre()
                    is LeadSelectionGui -> if (fancy) RankedMenu.lider(p, g, true) else g.abrirCofre()
                }
            } else if (!fallida) {
                RankedCommand.menuOCofre(p, rutaVieja(ruta, p))
            } else if (ServiceLocator.permissionService.hasPermission(p, Permissions.Player.USE)) {
                // the contract: a failed opening gets the chest, never another client screen
                com.gashi.cobbleranked.presentation.gui.screen.RankedGui(p).open()
            }
        } catch (e: RuntimeException) {
            CobbleRankedMod.logger.warn("[RankedX3] fallback for ${p.name.string} failed: ${e.message}")
        } finally {
            enRespaldo = false
        }
    }

    /** The FancyMenu/chest route of an x3 route. */
    private fun rutaVieja(ruta: List<String>, p: ServerPlayerEntity): List<String> = when (ruta.getOrNull(0)) {
        "premios" -> if (ruta.getOrNull(1) == "buzon") listOf("buzon") else listOf("premios", ruta.getOrNull(1) ?: "rango", RankedMenu.clave(RankedMenu.formatoDe(p)))
        else -> emptyList()
    }

    private fun pasoDe(u: UUID): Any? =
        MatchReadyGui.getGui(u)?.takeIf { !it.isClosed() } ?: TeamSelectionGui.activa(u) ?: LeadSelectionGui.getGui(u)

    // ================================================================ painting

    /**
     * [vista] with [m] for this player on the mod: a new opening when his mod shows nothing of the family or another
     * screen of it, else the fresh snapshot (only when it changed). False = the mod does not draw it for him.
     */
    private fun pinta(p: ServerPlayerEntity, vista: String, m: Map<String, String>, abrir: Boolean): Boolean {
        val f = fam ?: return false
        if (enRespaldo) return false
        val u = p.uuid
        val viva = f.conPantalla(u)
        if (!viva && !(abrir && capaz(p))) return false
        if (!viva || vista != vistas[u]) {
            vistas[u] = vista
            enviadas[u] = m
            f.abre(u, vista, m) // false: the fallback already ran
        } else if (m != enviadas[u]) {
            enviadas[u] = m
            f.publica(u, m)
        }
        return true
    }

    /** Every 2 s: dead visits are dropped; a room whose match moved on leaves; Jugar keeps its queue state. */
    private fun refresca() {
        val f = fam ?: return
        for ((u, vista) in vistas.entries.toList()) {
            val p = jugador(u)
            if (p == null || !f.conPantalla(u)) {
                vistas.remove(u); enviadas.remove(u)
                continue
            }
            try {
                when (vista) {
                    SALA -> if (pasoDe(u) == null) {
                        pasoX3.remove(u); orden.remove(u); finPaso.remove(u); rangosSala.remove(u)
                        // the match started (the battle screen covers this one) or was cancelled: back to Jugar
                        if (ServiceLocator.battleCoordinator.isInMatch(u) != true) carga(p, emptyList(), true)
                        // between two steps (both ready, the arena counting down) the last room stays; «Salir» only while
                        // the server still takes it (the countdown yes, the battle starting no)
                        else {
                            val sal = if (com.gashi.cobbleranked.feature.battle.AbandonoSala.disponible(u)) "1" else "0"
                            enviadas[u]?.takeIf { it["sc_rk_salir"] != sal }?.let { pinta(p, SALA, it + ("sc_rk_salir" to sal), false) }
                        }
                    }
                    JUGAR -> colaAlDia(p)
                }
            } catch (e: RuntimeException) {
                CobbleRankedMod.logger.warn("[RankedX3] refresh of ${p.name.string} failed: ${e.message}")
            }
        }
    }

    private fun colaAlDia(p: ServerPlayerEntity) {
        val u = p.uuid
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val enCola = try { ServiceLocator.queueManager.getQueueEntry(u) != null } catch (_: Exception) { return@launch }
            val sancion = ServiceLocator.queueManager.fleePenaltySeconds(u)
            ServiceLocator.server?.execute {
                val antes = enviadas[u] ?: return@execute
                if (vistas[u] != JUGAR || p.isRemoved) return@execute
                // the flee penalty shown counts down, and once it is over the line goes back to «Si huyes…»
                if (antes["sc_rk_huir"].orEmpty().startsWith(HUIR)) {
                    if (sancion <= 0) return@execute carga(p, emptyList(), false, forzar = true)
                    val h = huyendo(sancion)
                    if (antes["sc_rk_huir"] != h) {
                        pinta(p, JUGAR, antes + ("sc_rk_huir" to h) + ("sc_rk_cola" to if (enCola) "1" else "0"), false)
                        return@execute
                    }
                }
                val v = if (enCola) "1" else "0"
                if (antes["sc_rk_cola"] != v) pinta(p, JUGAR, antes + ("sc_rk_cola" to v), false)
            }
        }
    }

    // ================================================================ routes

    /**
     * Plain `/ranked`, `/ranked menu` and unmarked `/ranked menu premios|buzon|<format> …` of a capable
     * player: the x3 screen.
     * False = not for x3 (no capable mod, a match step waiting, no permission, another route): the routes of today.
     */
    fun abreRuta(p: ServerPlayerEntity, args: List<String>): Boolean {
        if (fam == null || enRespaldo || !capaz(p)) return false
        if (RankedMenu.tienePaso(p.uuid)) return false
        if (!ServiceLocator.permissionService.hasPermission(p, Permissions.Player.USE)) return false
        val a = args.map { it.lowercase(Locale.ROOT) }
        val ruta = when (a.getOrNull(0)) {
            null, "", "inicio" -> { a.getOrNull(1)?.let { fijaFormato(p, it) }; emptyList() }
            "premios" -> { a.getOrNull(2)?.let { fijaFormato(p, it) }; listOf("premios", tipoPremios(a.getOrNull(1))) }
            "buzon" -> if (a.size <= 2 && a.getOrNull(1)?.toIntOrNull() != null || a.size == 1) listOf("premios", "buzon") else return false
            // the kit's queue button only shows «En cola…»: leaving is this chat command, named in the join answer
            // 2.4.57 · only the bare leave goes to Jugar: «salir casual/competitivo» come from a queue screen, whose handler reopens it
            "salir" -> if (a.size > 1) return false else { saleDeCola(p); emptyList() }
            // 2.4.55 · the old /ranked menu <format> (chat history, FancyMenu sc_ranked tabs): Jugar on that format
            else -> if (deKit(a[0]) in RankedMenu.formatos()) { fijaFormato(p, a[0]); emptyList() } else return false
        }
        carga(p, ruta, true)
        return true
    }

    /** Same as RankedMenu.salir (the chest and FancyMenu leave): out of any queue, with its sound and music. */
    private fun saleDeCola(p: ServerPlayerEntity) {
        val qm = ServiceLocator.queueManager
        if (!qm.isInQueue(p.uuid)) return p.sendMessage(net.minecraft.text.Text.literal("§7No estás en ninguna cola."))
        qm.removeFromQueue(p.uuid)
        com.gashi.cobbleranked.presentation.util.SoundUtil.playQueueLeave(p)
        com.gashi.cobbleranked.feature.queue.QueueChecks.stopQueueMusic(p)
        p.sendMessage(net.minecraft.text.Text.literal("§aHas salido de la cola."))
    }

    private fun tipoPremios(s: String?) = if (s in listOf("rango", "temporada", "hitos", "buzon")) s!! else "rango"

    private fun fijaFormato(p: ServerPlayerEntity, s: String) {
        deKit(s)?.takeIf { it in RankedMenu.formatos() }?.let { RankedMenu.formatoElegido[p.uuid] = it }
    }

    /** individual|dobles|triples (kit) ⇄ the format. */
    private fun kit(f: BattleFormat) = when (f) {
        BattleFormat.SINGLES -> "individual"
        BattleFormat.DOUBLES -> "dobles"
        BattleFormat.TRIPLES -> "triples"
        else -> RankedMenu.clave(f)
    }

    private fun deKit(s: String): BattleFormat? = RankedMenu.formato(when (s.lowercase(Locale.ROOT)) {
        "individual" -> "singles"; "dobles" -> "doubles"; else -> s
    })

    /**
     * Reads the data of a Jugar (`[]`) or Premios (`[premios, tipo]`) screen off the server thread and paints it; a
     * reply after the player moved on is dropped. When the mod cannot draw it any more, the route of today runs.
     */
    private fun carga(p: ServerPlayerEntity, ruta: List<String>, abrir: Boolean, forzar: Boolean = false) {
        val u = p.uuid
        val ahora = System.currentTimeMillis()
        if (!forzar && ahora - (ultimaCarga.put(u, ahora) ?: 0L) < 300) return
        val f = RankedMenu.formatoDe(p)
        val n = RankedMenu.navegar(u)
        rutas[u] = ruta
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            PremioRk.precargarSuspendido()
            val nuevos = HashMap<String, String>()
            val m = try {
                if (ruta.getOrNull(0) == "premios") datosPremios(u, ruta[1], f, nuevos) else datosJugar(u, f)
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[RankedX3] load of $ruta failed: ${e.message}", e); null
            }
            RankedMenu.luego(p, n) {
                val vista = if (ruta.getOrNull(0) == "premios") PREMIOS else JUGAR
                // a failed read or a mod that cannot draw it: the route of today, only when the player asked to open
                val pintada = m != null && pinta(p, vista, m, abrir)
                if (pintada && vista == PREMIOS) vales[u] = nuevos
                if (!pintada && abrir && !tieneVisita(u)) RankedCommand.menuOCofre(p, rutaVieja(ruta, p))
            }
        }
    }

    // ================================================================ data (IO thread)

    private suspend fun comunes(u: UUID, f: BattleFormat, season: String?): MutableMap<String, String> {
        val m = HashMap<String, String>()
        val sm = ServiceLocator.seasonManager
        val fuera = sm == null || sm.isOffSeason()
        m["sc_rk_fmt"] = kit(f)
        m["sc_rk_tnom"] = if (fuera) "Fuera de temporada" else Fm.texto(RankedMenu.temporada(season), 400)
        m["sc_rk_tfin"] = if (fuera) "" else sm?.scheduledEndMillis(season)?.toString() ?: ""
        val pendientes = try { RankedMenu.cargarPendientes(u, season).size } catch (_: Exception) { -1 }
        m["sc_rk_nbuzon"] = if (pendientes < 0) "" else pendientes.toString()
        m["sc_rk_reglas"] = reglas()
        return m
    }

    private fun reglas(): String {
        val limite = ServiceLocator.config.battle.dailyLimits.eloGainLimit
        val fp = ServiceLocator.config.battle.competitive.fleePenalty
        val mins = fp.tiers.map { it.penaltyMinutes }.filter { it > 0 }.distinct()
        val huir = if (!fp.enabled || mins.isEmpty()) "Salir de un combate cuenta como derrota."
            else "Salir de un combate cuenta como huida: ${enLista(mins.map { it.toString() })} min sin jugar."
        return listOf(
            "ELO^ranked^Ganas ELO al vencer y lo pierdes al perder. Hoy puedes ganar ${Fm.num(limite)} como mucho.",
            "Premios^premios^Cada rango tiene su premio: se reclama en Premios.",
            "Huir^aviso_triangulo^$huir",
        ).joinToString("~")
    }

    private const val HUIR = "Sin jugar por huir"
    private fun huyendo(segundos: Long) = "$HUIR: ${(segundos + 59) / 60} min"

    private fun enLista(l: List<String>) = if (l.size <= 1) l.joinToString("") else l.dropLast(1).joinToString(", ") + " o " + l.last()

    private suspend fun datosJugar(u: UUID, f: BattleFormat): Map<String, String> {
        val season = RankedMenu.temporadaActual()
        val m = comunes(u, f, season)
        val stats = season?.let { ServiceLocator.formatStatsRepository.find(u, f, it) }
        val elo = stats?.elo ?: FormatStats.DEFAULT_ELO
        val tier = RankTier.fromElo(elo)
        val next = RankTier.entries.firstOrNull { it.minElo > elo }
        m["sc_rk_rango"] = Fm.texto(tier.displayName, 400)
        m["sc_rk_emb"] = emblema(tier)
        m["sc_rk_elo"] = "${Fm.num(elo)} ELO"
        if (next != null) {
            val tramo = (next.minElo - tier.minElo).coerceAtLeast(1)
            m["sc_rk_pct"] = ((elo - tier.minElo).coerceIn(0, tramo) * 100 / tramo).toString()
            m["sc_rk_falta"] = "Faltan ${Fm.num(next.minElo - elo)} para subir"
        } else {
            m["sc_rk_pct"] = "100"
            m["sc_rk_falta"] = "Rango máximo"
        }
        val wins = stats?.wins ?: 0
        val losses = ((stats?.matches ?: 0) - wins).coerceAtLeast(0)
        m["sc_rk_vd"] = "${Fm.num(wins)} ${if (wins == 1) "victoria" else "victorias"} · ${Fm.num(losses)} ${if (losses == 1) "derrota" else "derrotas"}"
        m["sc_rk_racha"] = (stats?.currentStreak ?: 0).coerceAtLeast(0).toString()
        m["sc_rk_eh"] = DailyEloTracker.gainedToday(u, f).coerceAtLeast(0).toString()
        m["sc_rk_et"] = ServiceLocator.config.battle.dailyLimits.eloGainLimit.toString()
        m["sc_rk_pv"] = porVictoria(u)
        val fp = ServiceLocator.config.battle.competitive.fleePenalty
        val sancion = ServiceLocator.queueManager.fleePenaltySeconds(u)
        m["sc_rk_huir"] = when {
            sancion > 0 -> huyendo(sancion)
            !fp.enabled -> ""
            else -> fp.getPenaltyMinutes((stats?.fleeCount ?: 0) + 1).takeIf { it > 0 }?.let { "Si huyes: $it min sin jugar" } ?: ""
        }
        m["sc_rk_cola"] = if (ServiceLocator.queueManager.getQueueEntry(u) != null) "1" else "0"
        return m
    }

    /** «Por victoria: 3.125 ₽ · hoy 2 de 5» from the live victory commands and SCDiariasKits' daily count. */
    private suspend fun porVictoria(u: UUID): String {
        val cmds = ServiceLocator.config.battle.rewards.victoryCommands.joinToString("\n")
        val dinero = DINERO.find(cmds)?.groupValues?.get(1)?.toLongOrNull() ?: return ""
        val tope = TOPE_DIA.find(cmds)?.groupValues?.get(1)?.toIntOrNull()
        val base = "Por victoria: ${Fm.num(dinero)} ₽"
        if (tope == null) return base
        val hoy = victoriasHoy(u) ?: return "$base · hasta $tope al día"
        return "$base · hoy ${hoy.coerceAtMost(tope)} de $tope"
    }

    private suspend fun victoriasHoy(u: UUID): Int? {
        val db = ServiceLocator.database as? com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase ?: return null
        return try {
            db.withConnection { con ->
                con.prepareStatement("SELECT n FROM sccoins.scdk_premio_dia WHERE uuid = ? AND clave = 'ranked_victoria' AND dia = ?").use { ps ->
                    ps.setString(1, u.toString())
                    ps.setLong(2, LocalDate.now(MADRID).toEpochDay())
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                }
            }
        } catch (_: Exception) { null }
    }

    private fun emblema(t: RankTier): String {
        val s = Normalizer.normalize(t.displayName.replace(Regex("[§&][0-9a-fk-orx]", RegexOption.IGNORE_CASE), ""), Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "").lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_')
        return if (s in EMBLEMAS) "rango_$s" else "rango"
    }

    private fun objetos(m: MutableMap<String, String>, c: String, cmds: List<String>, hechas: Set<String>?) {
        val l = RankedMenu.premiosAhora(cmds, hechas)
        for (j in 1..2) {
            val o = l.getOrNull(j - 1)
            m["${c}o${j}k"] = o?.item?.let { Fm.id(it, "") } ?: ""
            m["${c}o${j}c"] = o?.nbt ?: ""
            m["${c}o${j}n"] = o?.largo() ?: ""
        }
    }

    private fun lugar(r: String): String {
        val p = r.split('-').map { it.trim() }
        return if (p.all { it.toIntOrNull() != null }) p.joinToString(" - ") { "$it.º" } else Fm.limpio(r)
    }

    /** The button id of a reward key: «v» + 10 hex of its SHA-1, no spaces, the same for the same key. */
    private fun vale(key: String): String {
        val h = java.security.MessageDigest.getInstance("SHA-1").digest(key.toByteArray(Charsets.UTF_8))
        return "v" + h.take(5).joinToString("") { "%02x".format(it) }
    }

    private suspend fun datosPremios(u: UUID, tipo: String, f: BattleFormat, vs: MutableMap<String, String>): Map<String, String> {
        fun valeDe(key: String) = vale(key).also { vs[it] = key }
        val season = RankedMenu.temporadaActual()
        val m = comunes(u, f, season)
        val cfg = ServiceLocator.config.rewards
        val stats = season?.let { ServiceLocator.formatStatsRepository.find(u, f, it) }
        val hechas = RankedMenu.cobradas(u)
        m["sc_rk_p_tipo"] = tipo
        m["sc_rk_p_fmt"] = kit(f)
        val filas = ArrayList<MutableMap<String, String>>()
        when (tipo) {
            "rango" -> {
                m["sc_rkp_tit"] = "Premios por rango"
                val elo = stats?.elo ?: FormatStats.DEFAULT_ELO
                val eloPremio = if (cfg.rankRewardsUseHighestElo) maxOf(stats?.highestElo ?: elo, elo) else elo
                val mio = RankTier.fromElo(elo)
                val pendientes = ServiceLocator.rewardRepository.findPendingRewards(u).map { it.id }.toSet()
                for (t in RankTier.entries) {
                    val r = HashMap<String, String>()
                    val cmds = cfg.rankRewards[t.name]?.commands.orEmpty()
                    val id = "rank_${t.name}_${season}_$u"
                    r["emb"] = emblema(t); r["nom"] = Fm.texto(t.displayName, 400); r["elo"] = "${Fm.num(t.minElo)} ELO"
                    r["tu"] = if (t == mio) "1" else "0"
                    objetos(r, "", cmds, hechas)
                    val reclamado = season != null && cmds.isNotEmpty() && ServiceLocator.rewardRepository.isClaimed(u, id)
                    when {
                        reclamado -> r["est"] = "reclamado"
                        id in pendientes -> { r["est"] = "reclamar"; r["id"] = valeDe(id) }
                        eloPremio >= t.minElo -> r["est"] = "reclamado"
                        else -> { r["est"] = "bloqueado"; r["falta"] = "Faltan ${Fm.num(t.minElo - eloPremio)}" }
                    }
                    filas += r
                }
            }
            "temporada" -> {
                m["sc_rkp_tit"] = "Premios de temporada"
                cfg.getSeasonRewardsForFormat(f).forEachIndexed { i, s ->
                    val r = HashMap<String, String>()
                    r["emb"] = when (i) { 0 -> "medalla_oro"; 1 -> "medalla_plata"; 2 -> "medalla_bronce"; else -> "rango" }
                    r["nom"] = Fm.texto(s.displayName, 400); r["elo"] = lugar(s.rankRange)
                    objetos(r, "", s.commands, null)
                    r["est"] = "bloqueado"; r["falta"] = "Al acabar"
                    filas += r
                }
            }
            "hitos" -> {
                m["sc_rkp_tit"] = "Hitos"
                val hechos = ServiceLocator.missionRepository.getClaimedMilestones(u)
                for (h in cfg.getMilestonesForFormat(f)) {
                    val r = HashMap<String, String>()
                    val actual = RankedMenu.valorHito(stats, h.type)
                    r["emb"] = "premios"; r["nom"] = Fm.texto(h.displayName, 400)
                    r["elo"] = "${Fm.num(h.requirement)} ${RankedMenu.unidadHito(h.type, h.requirement)}"
                    objetos(r, "", h.commands, hechas)
                    when {
                        h.id in hechos -> r["est"] = "reclamado"
                        season != null && actual >= h.requirement -> { r["est"] = "reclamar"; r["id"] = valeDe("milestone_${f.name}_${h.id}") }
                        else -> { r["est"] = "bloqueado"; r["falta"] = "Faltan ${Fm.num(h.requirement - actual)}" }
                    }
                    filas += r
                }
            }
            else -> {
                m["sc_rkp_tit"] = "Buzón"
                for (p in RankedMenu.cargarPendientes(u, season)) {
                    val r = HashMap<String, String>()
                    val d = RankedMenu.describe(p, hechas)
                    val cmds = when (p) {
                        is RankedMenu.Pendiente.Fila -> p.reward.commands
                        is RankedMenu.Pendiente.Hito -> p.m.commands
                    }
                    val rango = (p as? RankedMenu.Pendiente.Fila)?.reward?.takeIf { it.id.startsWith("rank_") }
                        ?.let { com.gashi.cobbleranked.feature.reward.BilletePremio.claveRango(it) }
                        ?.let { n -> RankTier.entries.firstOrNull { it.name.equals(n, true) } }
                    r["emb"] = rango?.let { emblema(it) } ?: "premios"
                    r["nom"] = Fm.texto(d.titulo, 400); r["elo"] = ""
                    objetos(r, "", cmds, hechas)
                    r["est"] = "reclamar"; r["id"] = valeDe(p.key)
                    filas += r
                }
            }
        }
        filas.take(TOPE_FILAS).forEachIndexed { k, r ->
            m["sc_rkp${k}_hay"] = "1"
            for ((c, v) in r) m["sc_rkp${k}_$c"] = v
        }
        m["sc_rkp${filas.size.coerceAtMost(TOPE_FILAS)}_hay"] = "0"
        // the season bands at the right (always the format's first three) and the player's place
        cfg.getSeasonRewardsForFormat(f).take(3).forEachIndexed { i, s ->
            m["sc_rks${i}_t"] = lugar(s.rankRange)
            m["sc_rks${i}_pre"] = RankedMenu.premiosAhora(s.commands).take(2).joinToString(" · ") { it.corto() }
                .ifEmpty { Fm.texto(s.displayName, 400) }
        }
        val puesto = season?.let {
            try { ServiceLocator.formatStatsRepository.findTopByFormat(f, it, 100).indexOfFirst { s -> s.uuid == u } } catch (_: Exception) { -1 }
        } ?: -1
        m["sc_rk_puesto"] = if (puesto >= 0) "Tu puesto: ${puesto + 1}.º" else ""
        return m
    }

    // ================================================================ the room (match steps)

    /**
     * RankedMenu.listo/equipo/lider come here first. True = the x3 room shows (or owns) this step for the player;
     * false = paint FancyMenu as before.
     */
    fun paso(p: ServerPlayerEntity, gui: Any, abrir: Boolean): Boolean {
        val f = fam ?: return false
        if (enRespaldo) return false
        val u = p.uuid
        val nuestro = pasoX3[u] === gui
        if (!abrir && !nuestro) return false
        if (abrir && !capaz(p)) return false
        val m = sala(p, gui) ?: return false
        // the room already mounted (step 1 → 2 on the same screen) counts as shown; a new opening only once mounted
        val previa = f.visita(u)
        val yaMontada = previa != null && vistas[u] == SALA
        if (abrir) {
            pasoX3[u] = gui
            RankedMenu.navegar(u) // a late Jugar/Premios reply must not replace the room
            cargaRangos(p, gui)
        }
        if (!pinta(p, SALA, m, abrir)) {
            if (abrir) { pasoX3.remove(u); return false } // the mod cannot draw it: FancyMenu as before
            return true // his screen closed (Esc): nothing until /ranked brings it back (reabrirPaso → open)
        }
        if (abrir && pasoX3[u] === gui) montajes[u] = Montaje(gui, previa).also { it.visto = yaMontada }
        return true
    }

    private fun repintaSala(p: ServerPlayerEntity) {
        val g = pasoX3[p.uuid] ?: return
        val m = sala(p, g) ?: return
        pinta(p, SALA, m, false)
    }

    private fun fin(u: UUID, gui: Any, segundos: Int): String {
        val ahora = System.currentTimeMillis()
        val nuevo = ahora + segundos.coerceAtLeast(0) * 1000L
        val previo = finPaso[u]?.takeIf { it.first === gui }?.second
        val v = if (previo != null && kotlin.math.abs(previo - nuevo) < 1500) previo else nuevo
        finPaso[u] = gui to v
        return v.toString()
    }

    private fun carta(m: MutableMap<String, String>, c: String, p: Pokemon?, nivel: Int, oculto: Boolean = false, lider: Boolean = false) {
        if (oculto) { m[c + "oculto"] = "1"; return }
        if (p == null) return
        val esp = p.species.resourceIdentifier.path.takeIf { ESPECIE.matches(it) } ?: return
        m[c + "esp"] = esp
        m[c + "asp"] = p.aspects.firstOrNull { it !in SIN_FORMA && ASPECTO.matches(it) } ?: ""
        m[c + "shiny"] = if (p.shiny) "1" else "0"
        m[c + "nom"] = Fm.texto(p.getDisplayName().string, 400)
        m[c + "nv"] = "Nv. ${if (nivel > 0) nivel else p.level}"
        m[c + "lider"] = if (lider) "1" else "0"
        m[c + "no"] = "0"
    }

    private fun sala(p: ServerPlayerEntity, gui: Any): Map<String, String>? {
        val u = p.uuid
        val m = HashMap<String, String>()
        val fmt: BattleFormat
        val rival: UUID
        when (gui) {
            is MatchReadyGui -> {
                if (gui.isClosed()) return null
                fmt = gui.formatoMenu; rival = gui.opponentUuid
                val cap = nivelCap(fmt)
                m["sc_rk_paso"] = "1"
                m["sc_rk_fin"] = fin(u, gui, gui.segundosMenu)
                Cobblemon.storage.getParty(p).toList().take(6).forEachIndexed { i, x -> carta(m, "sc_rkt${i}_", x, cap) }
                val n = (jugador(rival)?.let { Cobblemon.storage.getParty(it).toList().size } ?: 6).coerceIn(1, 6)
                for (i in 0 until n) carta(m, "sc_rkr${i}_", null, 0, oculto = true)
                m["sc_rk_riv_listo"] = if (MatchReadyGui.getGui(rival)?.isPlayerReady() == true) "1" else "0"
                m["sc_rk_listo"] = if (gui.isPlayerReady()) "1" else "0"
                m["sc_rk_aviso"] = if (gui.rankedMenu) HUIDA else CANCELA
            }
            is TeamSelectionGui -> {
                fmt = gui.formatoMenu
                val rp = gui.rivalMenu
                rival = rp.uuid
                val cap = nivelCap(fmt)
                m["sc_rk_paso"] = "2"
                m["sc_rk_fin"] = fin(u, gui, gui.segundosMenu)
                ordenDe(u, gui).take(6).forEachIndexed { i, x -> carta(m, "sc_rkt${i}_", x, cap) }
                Cobblemon.storage.getParty(rp).toList().take(6).forEachIndexed { i, x -> carta(m, "sc_rkr${i}_", x, cap) }
                m["sc_rk_riv_listo"] = if (TeamSelectionGui.isReady(rival)) "1" else "0"
                m["sc_rk_listo"] = if (gui.listoMenu) "1" else "0"
                m["sc_rk_aviso"] = avisoSalir(u)
            }
            is LeadSelectionGui -> {
                fmt = gui.formatoMenu; rival = gui.rivalMenu
                val cap = nivelCap(fmt)
                val lideres = gui.getLeadPokemons().map { it.uuid }.toSet()
                m["sc_rk_paso"] = "3"
                m["sc_rk_fin"] = fin(u, gui, gui.segundosMenu)
                gui.equipoMenu.take(6).forEachIndexed { i, x -> carta(m, "sc_rkt${i}_", x, cap, lider = x.uuid in lideres) }
                // the rival as step 2 showed him (his party), never the team he confirmed nor its order
                jugador(rival)?.let { Cobblemon.storage.getParty(it).toList() }?.take(6)?.forEachIndexed { i, x -> carta(m, "sc_rkr${i}_", x, cap) }
                m["sc_rk_riv_listo"] = if (LeadSelectionGui.isReady(rival)) "1" else "0"
                m["sc_rk_listo"] = if (gui.isReady()) "1" else "0"
                m["sc_rk_aviso"] = avisoSalir(u)
            }
            else -> return null
        }
        m["sc_rk_pasos"] = "1"
        // the match this room belongs to: «Salir» names it, so a stale dialog never leaves the next match
        m["sc_rk_mid"] = ServiceLocator.battleCoordinator.getMatchByPlayer(u)?.id?.toString() ?: "-"
        // «Salir» is drawn only while the server takes it (the mod's «si»; an older plugin sends nothing = no button)
        m["sc_rk_salir"] = if (com.gashi.cobbleranked.feature.battle.AbandonoSala.disponible(u)) "1" else "0"
        // 2.4.50 · the server's clock: the mod counts sc_rk_fin against it, not against the player's own clock. Sent
        // once per step: a new value every second would make every snapshot new and drop a press held across it
        m["sc_rk_ahora"] = enviadas[u]?.takeIf { it["sc_rk_paso"] == m["sc_rk_paso"] && it["sc_rk_mid"] == m["sc_rk_mid"] }
            ?.get("sc_rk_ahora") ?: System.currentTimeMillis().toString()
        m["sc_rk_e_fmtn"] = fmt.displayName
        m["sc_rk_riv_nom"] = Fm.texto(RankedMenu.nombreDe(rival), 400)
        val r = rangosSala[u]?.takeIf { it.first == rival }
        m["sc_rk_yo_rango"] = r?.second ?: ""
        m["sc_rk_riv_rango"] = r?.third ?: ""
        return m
    }

    /** 2.4.50 · The room's «Salir» line: a ranked match counts it as a flee, a casual one only cancels. */
    private fun avisoSalir(u: UUID): String =
        if (ServiceLocator.battleCoordinator.getMatchByPlayer(u)?.type == com.gashi.cobbleranked.core.model.match.MatchType.RANKED) HUIDA else CANCELA

    private fun nivelCap(f: BattleFormat) = ServiceLocator.seasonManager?.currentPreset?.getFormat(f)?.levelCap ?: 0

    /** The player's party in the order he arranged on this team selection (new Pokémon at the end, gone ones out). */
    private fun ordenDe(u: UUID, gui: TeamSelectionGui): List<Pokemon> {
        val party = gui.equipoMenu
        val o = orden[u]?.takeIf { it.first === gui }?.second
            ?: party.map { it.uuid }.toMutableList().also { orden[u] = gui to it }
        o.retainAll(party.map { it.uuid }.toSet())
        party.forEach { if (it.uuid !in o) o += it.uuid }
        return o.mapNotNull { id -> party.firstOrNull { it.uuid == id } }
    }

    /** «Salvaje · 1.184» of both players, once per match, off the server thread. */
    private fun cargaRangos(p: ServerPlayerEntity, gui: Any) {
        val u = p.uuid
        val (rival, f) = when (gui) {
            is MatchReadyGui -> gui.opponentUuid to gui.formatoMenu
            is TeamSelectionGui -> gui.rivalMenu.uuid to gui.formatoMenu
            is LeadSelectionGui -> gui.rivalMenu to gui.formatoMenu
            else -> return
        }
        if (rangosSala[u]?.first == rival) return
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val season = try { RankedMenu.temporadaActual() } catch (_: Exception) { null } ?: return@launch
            fun txt(id: UUID): String {
                val elo = try { kotlinx.coroutines.runBlocking { ServiceLocator.formatStatsRepository.find(id, f, season) }?.elo } catch (_: Exception) { null }
                    ?: FormatStats.DEFAULT_ELO
                return "${Fm.texto(RankTier.fromElo(elo).displayName, 300)} · ${Fm.num(elo)}"
            }
            val t = Triple(rival, txt(u), txt(rival))
            ServiceLocator.server?.execute {
                if (p.isRemoved) return@execute
                rangosSala[u] = t
                if (vistas[u] == SALA) repintaSala(p)
            }
        }
    }

    // ================================================================ the mod's commands

    /**
     * `/ranked menu …` as the mod's screen sends it (raw tokens, before any cut). True when handled here (it carries an
     * x3 mark: never run as the same words without it). False = no mark: the routes of today.
     */
    fun marcado(p: ServerPlayerEntity, tokens: List<String>): Boolean {
        val args = tokens.toTypedArray()
        for (i in 0 until args.size - 1) if (args[i].regionMatches(0, "x3:", 0, 3, ignoreCase = true)) return no(p)
        if (AdaptadorX3.marcaAjena(args)) return no(p)
        val marca = AdaptadorX3.intentoDe(args)
        val deVisita = AdaptadorX3.visitaDe(args) != null
        if (marca == null && !deVisita) return false
        var a = AdaptadorX3.sinMarca(args).toList()
        if (a.firstOrNull().equals("menu", true)) a = a.drop(1)
        val l = a.map { it.lowercase(Locale.ROOT) }
        val que = l.getOrNull(0) ?: ""
        val f = fam
        val u = p.uuid
        if (f == null || !f.capaz(u)) return no(p)
        if (marca != null) {
            val ins = f.admite(u, marca, a.joinToString(" ")) ?: return no(p)
            intento(p, ins, l)
            return true
        }
        // navigation inside the visit (tabs, format switches): it changes nothing but what is shown
        if (f.visita(u) == null) return no(p)
        if (!ServiceLocator.permissionService.hasPermission(p, Permissions.Player.USE)) return no(p)
        when (que) {
            "", "inicio" -> carga(p, emptyList(), false)
            "cola" -> { l.getOrNull(2)?.let { fijaFormato(p, it) }; carga(p, emptyList(), false) }
            "premios" -> { l.getOrNull(2)?.let { fijaFormato(p, it) }; carga(p, listOf("premios", tipoPremios(l.getOrNull(1))), false) }
            "buzon" -> carga(p, listOf("premios", "buzon"), false)
            // 2.4.53 · the red «Salir de la cola» button of Jugar (mod 1.21.9+) sends this with a visit mark; without
            // this branch it fell to no() and the player stayed queued (and got matched) while being told to reopen
            "salir" -> { saleDeCola(p); carga(p, emptyList(), false, forzar = true) }
            // the screens the kit has not got: FancyMenu's, or for a client without FancyMenu its own chest (the
            // history has no chest: the chat list of /ranked history)
            "top" -> if (Fm.tieneFancyMenu(p)) RankedCommand.menuOCofre(p, listOf("top", viejo(l.getOrNull(1), p), pag(l.getOrNull(2))))
                else com.gashi.cobbleranked.presentation.gui.screen.LeaderboardGui(p, formatoKit(l.getOrNull(1), p)).open()
            "historial" -> if (Fm.tieneFancyMenu(p)) RankedCommand.menuOCofre(p, listOf("historial", pag(l.getOrNull(1))))
                else RankedCommand.historialEnChat(p)
            "negra" -> if (Fm.tieneFancyMenu(p)) RankedCommand.menuOCofre(p, listOf("negra", l.getOrNull(1) ?: "pokemon", viejo(l.getOrNull(2), p), pag(l.getOrNull(3))))
                else com.gashi.cobbleranked.presentation.gui.screen.BlacklistGui(p, formatoKit(l.getOrNull(2), p)).open()
            "t3" -> RankedCommand.menuOCofre(p, a)
            else -> return no(p)
        }
        return true
    }

    private fun formatoKit(s: String?, p: ServerPlayerEntity) = s?.let { deKit(it) }?.takeIf { it in RankedMenu.formatos() } ?: RankedMenu.formatoDe(p)
    private fun viejo(s: String?, p: ServerPlayerEntity) = RankedMenu.clave(formatoKit(s, p))
    private fun pag(s: String?) = ((s?.toIntOrNull() ?: 1) - 1).coerceAtLeast(0).toString()

    private fun no(p: ServerPlayerEntity): Boolean {
        p.sendMessage(net.minecraft.text.Text.literal(NO_AHORA).styled { it.withColor(0xFF7777) })
        return true
    }

    private fun intento(p: ServerPlayerEntity, ins: AdaptadorX3.Intento, l: List<String>) {
        val u = p.uuid
        val que = l.getOrNull(0) ?: ""
        val sub = l.getOrNull(1) ?: ""
        when (que) {
            "buscar" -> {
                val modo = if (sub == "casual") "casual" else "competitivo"
                if (modo == "competitivo" && !ServiceLocator.permissionService.hasPermission(p, Permissions.Player.USE))
                    return responde(ins, false, "No tienes permiso para el modo competitivo.")
                val f = l.getOrNull(2)?.let { deKit(it) }
                RankedMenu.buscar(p, modo, f) { ok, t ->
                    val enCola = ServiceLocator.queueManager.isInQueue(u)
                    responde(ins, ok, if (ok && enCola) "$t Para salir de la cola: /ranked menu salir" else t)
                    if (vistas[u] == JUGAR) carga(p, emptyList(), false, forzar = true)
                }
            }
            "listo" -> {
                val g = MatchReadyGui.getGui(u)?.takeIf { !it.isClosed() } ?: return responde(ins, false, "Esa partida ya no está.")
                g.listoDesdeMenu()
                // confirming second closes the check at once (both ready): that is success too
                when {
                    g.isPlayerReady() -> responde(ins, true, "Listo: esperando al rival.")
                    g.isClosed() -> responde(ins, true, "¡Los dos listos!")
                    else -> responde(ins, false, "No se pudo marcar listo.")
                }
                repintaSala(p)
            }
            "equipo" -> {
                val g = TeamSelectionGui.activa(u) ?: return responde(ins, false, "Esa partida ya no está.")
                when (sub) {
                    "mover" -> {
                        if (g.listoMenu) return responde(ins, false, "Tu equipo ya está confirmado.")
                        val o = ordenDe(u, g).map { it.uuid }.toMutableList()
                        val i = (l.getOrNull(2)?.toIntOrNull() ?: 0) - 1
                        val j = (l.getOrNull(3)?.toIntOrNull() ?: 0) - 1
                        if (i !in o.indices || j !in o.indices || i == j) return responde(ins, false, "No se pudo cambiar el orden.")
                        java.util.Collections.swap(o, i, j)
                        orden[u] = g to o
                        responde(ins, true, "Orden cambiado.")
                        repintaSala(p)
                    }
                    "confirmar" -> {
                        if (g.listoMenu) return responde(ins, true, "Equipo confirmado: esperando al rival.")
                        g.elegirEnOrden(ordenDe(u, g).map { it.uuid })
                        responde(ins, g.listoMenu, if (g.listoMenu) "Equipo confirmado: esperando al rival." else "No se pudo confirmar el equipo.")
                        repintaSala(p)
                    }
                    else -> responde(ins, false, "Ahora no se puede.")
                }
            }
            "lider" -> {
                val g = LeadSelectionGui.getGui(u) ?: return responde(ins, false, "Esa partida ya no está.")
                when (sub) {
                    "elegir" -> {
                        if (g.isReady()) return responde(ins, false, "Ya has confirmado tu líder.")
                        val x = g.equipoMenu.getOrNull((l.getOrNull(2)?.toIntOrNull() ?: 0) - 1)
                            ?: return responde(ins, false, "Ese Pokémon no está en tu equipo.")
                        val antes = g.getLeadPokemons().map { it.uuid }
                        g.elegirDesdeMenu(x.uuid)
                        val ahora = g.getLeadPokemons().map { it.uuid }
                        when {
                            ahora == antes -> responde(ins, false, "Ya tienes tus líderes: toca uno para quitarlo y elige otro.")
                            x.uuid in ahora -> responde(ins, true, "Líder elegido.")
                            else -> responde(ins, true, "Líder quitado.")
                        }
                        repintaSala(p)
                    }
                    "confirmar" -> {
                        g.confirmarDesdeMenu()
                        responde(ins, g.isReady(), if (g.isReady()) "Líder confirmado: ¡a combatir!" else "Elige primero a tu líder.")
                        repintaSala(p)
                    }
                    else -> responde(ins, false, "Ahora no se puede.")
                }
            }
            // 2.4.50 · «Salir» of the room (after its «¿Seguro?»): the match is cancelled; ranked = a flee
            "abandonar" -> {
                val match = ServiceLocator.battleCoordinator.getMatchByPlayer(u)
                val ranked = match?.type == com.gashi.cobbleranked.core.model.match.MatchType.RANKED
                if (match == null || match.id.toString() != sub) return responde(ins, false, "Esa partida ya no está.")
                val no = com.gashi.cobbleranked.feature.battle.AbandonoSala.abandonar(p, match.id)
                if (no != null) return responde(ins, false, no)
                responde(ins, true, if (ranked) "Has salido de la partida. Cuenta como huida." else "Has salido de la partida.")
            }
            "premios" -> {
                if (sub != "reclamar") return responde(ins, false, "Ahora no se puede.")
                val id = l.getOrNull(2) ?: return responde(ins, false, "Ese premio ya no está pendiente.")
                // the voucher of the last Premios snapshot painted for him → its key; the claim re-reads his own
                // pending list and matches that key exactly
                val key = vales[u]?.get(id) ?: return responde(ins, false, "Ese premio ya no está pendiente.")
                val ruta = rutas[u] ?: listOf("premios", "rango")
                val hecho = RankedMenu.reclamarClave(p, key) { ok, lineas ->
                    // the one answer first (always, even when the player moved on), then the row turns «Reclamado»
                    responde(ins, ok, lineas.joinToString(" "))
                    if (vistas[u] == PREMIOS) carga(p, ruta, false, forzar = true)
                }
                if (!hecho) responde(ins, false, "Ya estás reclamando otro premio.")
            }
            else -> responde(ins, false, "Ahora no se puede.")
        }
    }

    /** Main thread, once: into the visit that admitted the click, by chat when it ended. */
    private fun responde(ins: AdaptadorX3.Intento, ok: Boolean, texto: String?) {
        val f = fam
        val t = if (texto.isNullOrBlank()) (if (ok) "Hecho." else "No se pudo hacer.") else texto
        val q = jugador(ins.jugador())
        if (f == null) {
            q?.let { RankedMenu.avisoEnChat(it, ok, listOf(t)) }
            return
        }
        if (q != null) f.responde(ins, if (ok) "entregado" else "error", t)
        else x3?.adaptador()?.debe(ins.jugador(), (if (ok) "§a" else "§c") + t, true)
    }
}
