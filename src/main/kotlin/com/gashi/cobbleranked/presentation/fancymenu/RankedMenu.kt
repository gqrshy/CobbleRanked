package com.gashi.cobbleranked.presentation.fancymenu

import com.cobblemon.mod.common.Cobblemon
import com.cobblemon.mod.common.api.pokemon.PokemonSpecies
import com.cobblemon.mod.common.pokemon.Pokemon
import com.cobblemon.mod.common.pokemon.Species
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.feature.reward.BilletePremio
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.mission.MilestoneType
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.model.player.RankTier
import com.gashi.cobbleranked.core.model.reward.PendingReward
import com.gashi.cobbleranked.feature.queue.QueueChecks
import com.gashi.cobbleranked.feature.queue.QueueResult
import com.gashi.cobbleranked.feature.validation.TeamValidator
import com.gashi.cobbleranked.feature.validation.ValidationErrorType
import com.gashi.cobbleranked.infrastructure.config.model.RankedMilestone
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.integration.permission.Permissions
import com.gashi.cobbleranked.presentation.gui.screen.LeadSelectionGui
import com.gashi.cobbleranked.presentation.gui.screen.MatchReadyGui
import com.gashi.cobbleranked.presentation.gui.screen.TeamSelectionGui
import com.gashi.cobbleranked.presentation.util.SoundUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.minecraft.registry.Registries
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.util.Identifier
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The ranked screens of the network's FancyMenu menu (design: Codex lot 3 «ranked_*», approved by Felix 15-10). The
 * screens live in the launcher (menus-fancymenu/familias/ranked.js); this pushes their variables (prefix sc_rk_) and
 * opens them. Every action re-reads the live state on the server: queue rules are the chest menu's (RankedGui/
 * CasualGui), rewards are claimed through RewardManager's atomic claims, and nothing is ever addressed by list position.
 *
 * <pre>
 *   /ranked menu [inicio [formato]]                    hub (or the active match step: ready / team / lead)
 *   /ranked menu cola &lt;competitivo|casual&gt;            queue screen
 *   /ranked menu buscar &lt;modo&gt; &lt;formato&gt; | salir &lt;modo&gt; | motivo &lt;modo&gt; &lt;formato&gt;
 *   /ranked menu listo | equipo [elegir &lt;uuid&gt;|confirmar] | lider [elegir &lt;uuid&gt;|confirmar]
 *   /ranked menu top &lt;formato&gt; &lt;pág&gt; | historial &lt;pág&gt; | premios &lt;tipo&gt; &lt;formato&gt; &lt;pág&gt;
 *   /ranked menu buzon &lt;pág&gt; | buzon reclamar &lt;vale&gt; | buzon todo &lt;vale&gt;
 *   /ranked menu negra &lt;categoría&gt; &lt;formato&gt; &lt;pág&gt;
 * </pre>
 */
object RankedMenu {

    private const val CHANNEL_ELO = 224
    private const val CHANNEL_LISTO = 192
    private const val CHANNEL_EQUIPO = 196
    private const val CHANNEL_LIDER = 216
    private val BOLAS = listOf("cobblemon:poke_ball", "cobblemon:great_ball", "cobblemon:ultra_ball",
        "cobblemon:master_ball", "cobblemon:beast_ball", "cobblemon:cherish_ball")
    private val FECHA = DateTimeFormatter.ofPattern("dd/MM HH:mm")
    private val ASPECTO = Regex("[a-z0-9_-]{1,40}")

    internal val formatoElegido = ConcurrentHashMap<UUID, BattleFormat>()
    /** Players on the queue screen: their search clock is refreshed every second. value = mode (competitivo|casual). */
    private val viendoCola = ConcurrentHashMap<UUID, String>()
    /**
     * Navigation counter: a database reply that arrives after the player moved on is dropped. 2.3.30 · ONE counter
     * shared with RankedExtra (shop and missions): a step in either moves it, so a reply of one never covers a screen
     * of the other (Codex cierre 27).
     */
    internal val navCompartida = ConcurrentHashMap<UUID, AtomicLong>()
    private val nav: ConcurrentHashMap<UUID, AtomicLong> get() = navCompartida
    /** Mailbox vouchers on screen: voucher → reward key, per player (rebuilt on every mailbox push). */
    private val vales = ConcurrentHashMap<UUID, Map<String, String>>()
    private val valeTodo = ConcurrentHashMap<UUID, String>()
    internal val reclamando = ConcurrentHashMap.newKeySet<UUID>()
    private val azar = SecureRandom()
    @Volatile private var registrado = false
    private val tickLibre = java.util.concurrent.atomic.AtomicBoolean(true)
    private val ultimaConsulta = ConcurrentHashMap<UUID, Long>()

    fun init() {
        if (registrado) return
        registrado = true
        var ticks = 0
        // Search clock of the players on the queue screen, once a second. Queue sizes can be a Redis read in
        // cross-server mode: they are taken off the server thread; Fm only sends what changed.
        ServerTickEvents.END_SERVER_TICK.register { server ->
            if (++ticks % 20 != 0 || viendoCola.isEmpty() || !tickLibre.compareAndSet(true, false)) return@register
            val mirando = viendoCola.entries.map { it.key to it.value }
            ServiceLocator.modScope.launch(Dispatchers.IO) {
                val vistos = mirando.mapNotNull { (uuid, modo) ->
                    val entry = try { ServiceLocator.queueManager.getQueueEntry(uuid) } catch (_: Exception) { null }
                    if (entry == null) { viendoCola.remove(uuid, modo); null } else Triple(uuid, modo, entry)
                }
                val tamanos = try {
                    vistos.map { it.third.format to it.third.isRanked }.distinct()
                        .associateWith { (f, r) -> ServiceLocator.queueManager.getQueueSize(f, r) }
                } catch (_: Exception) { emptyMap() }
                server.execute {
                    tickLibre.set(true)
                    for ((uuid, modo, entry) in vistos) {
                        val p = server.playerManager.getPlayer(uuid) ?: continue
                        if (viendoCola[uuid] != modo) continue
                        val fm = Fm(p)
                        val t = reloj(entry.joinedAt)
                        fm.set("sc_rk_q_estado", "Buscando $t")
                        val k = COLA_FORMATOS.indexOf(entry.format)
                        if (k >= 0 && entry.isRanked == (modo == "competitivo")) {
                            fm.set("sc_rk_q${k}_t", "Buscando... $t")
                            tamanos[entry.format to entry.isRanked]?.let { fm.set("sc_rk_q${k}_n", "Cola: $it") }
                        }
                    }
                }
            }
        }
    }

    fun olvidar(uuid: UUID) {
        RankedExtra.olvidar(uuid)
        viendoCola.remove(uuid); nav.remove(uuid); ultimaConsulta.remove(uuid); vales.remove(uuid); valeTodo.remove(uuid); formatoElegido.remove(uuid)
    }

    internal fun navegar(u: UUID): Long = nav.computeIfAbsent(u) { AtomicLong() }.incrementAndGet()
    internal fun vigente(u: UUID, n: Long) = nav[u]?.get() == n

    /** On the server thread, for a player still online and still on the same navigation step. */
    internal fun luego(player: ServerPlayerEntity, n: Long, f: () -> Unit) {
        ServiceLocator.server?.execute {
            if (!player.isRemoved && vigente(player.uuid, n)) f()
        }
    }

    // ================================================================ command entry

    fun comando(player: ServerPlayerEntity, args: List<String>) {
        val a = args.map { it.lowercase(Locale.ROOT) }
        val sub = a.getOrNull(0) ?: ""
        RankedExtra.conoce(player.uuid)
        // Same permissions as the chest menus: /ranked needs USE, /casual needs CASUAL_USE; the match steps belong to
        // whichever queue found the match.
        val casual = (sub in listOf("cola", "buscar", "salir", "motivo") && a.getOrNull(1) == "casual") || sub in listOf("listo", "equipo", "lider", "misiones")
        val pm = ServiceLocator.permissionService
        if (!pm.hasPermission(player, Permissions.Player.USE) && !(casual && pm.hasPermission(player, Permissions.Player.CASUAL_USE))) {
            Fm(player).aviso(false, "No tienes permiso para usar el modo competitivo.", "sc_ranked")
            return
        }
        // 2.2.0 · leaving the v3 shop for another screen: a v3 list still being read must not open over it
        if (sub != "cosmeticos" && sub != "t3") RankedExtra.deja(player.uuid)
        // Screens that read the database: at most one request every 300 ms per player.
        if (sub in listOf("", "inicio", "top", "historial", "premios", "buzon", "ver")) {
            val ahora = System.currentTimeMillis()
            if (ahora - (ultimaConsulta.put(player.uuid, ahora) ?: 0L) < 300) return
        }
        if (sub != "cola" && sub != "buscar" && sub != "salir" && sub != "motivo") viendoCola.remove(player.uuid)
        when (sub) {
            "", "inicio" -> inicio(player, a.getOrNull(1)?.let { formato(it) })
            "cola" -> cola(player, modo(a.getOrNull(1)))
            "buscar" -> buscar(player, modo(a.getOrNull(1)), a.getOrNull(2)?.let { formato(it) })
            "salir" -> salir(player, modo(a.getOrNull(1)))
            "motivo" -> motivo(player, modo(a.getOrNull(1)), a.getOrNull(2)?.let { formato(it) })
            "listo" -> listoClick(player)
            "equipo" -> equipoAccion(player, a.getOrNull(1), args.getOrNull(2))
            "lider" -> liderAccion(player, a.getOrNull(1), args.getOrNull(2))
            // 2.3.10 · with an explicit season the format is any competitive one (a past season may have had Doubles on)
            "top" -> { val temp = a.getOrNull(3)?.let { it.toIntOrNull() ?: -1 }
                top(player, (if (temp != null && temp != 0) a.getOrNull(1)?.let { formato(it) } else null) ?: formatoVisto(a.getOrNull(1), player), pagina(a, 2), temp) }
            "historial" -> historial(player, pagina(a, 1))
            "premios" -> premios(player, a.getOrNull(1) ?: "rango", formatoVisto(a.getOrNull(2), player), pagina(a, 3))
            "ver" -> ver(player, a.getOrNull(1) ?: "rango", formatoVisto(a.getOrNull(2), player), pagina(a, 3), pagina(a, 4))
            "buzon" -> when (a.getOrNull(1)) {
                "reclamar" -> reclamar(player, args.getOrNull(2))
                "todo" -> reclamarTodo(player, args.getOrNull(2))
                else -> buzon(player, pagina(a, 1))
            }
            "cosmeticos" -> RankedExtra.cosmeticos(player, a, args)
            // 2.2.0 · everything the PokéNav v3 shop screen (sc_t3_ranked) sends
            "t3" -> RankedExtra.t3(player, args.drop(1))
            "misiones" -> RankedExtra.misiones(player, a, args)
            "negra" -> negra(player, a.getOrNull(1) ?: "pokemon", formatoVisto(a.getOrNull(2), player), pagina(a, 3))
            else -> inicio(player, null)
        }
    }

    private fun pagina(a: List<String>, i: Int) = a.getOrNull(i)?.toIntOrNull()?.coerceIn(0, 999) ?: 0
    private fun modo(s: String?) = if (s == "casual") "casual" else "competitivo"
    internal fun formatos() = BattleFormat.enabledFormats().filter { !it.isRandomBattle }
    internal fun formato(s: String): BattleFormat? = BattleFormat.fromName(s)?.takeIf { !it.isRandomBattle }
    internal fun formatoVisto(s: String?, p: ServerPlayerEntity): BattleFormat = s?.let { formato(it) }?.takeIf { it in formatos() } ?: formatoDe(p)
    internal fun formatoDe(p: ServerPlayerEntity): BattleFormat =
        formatoElegido[p.uuid]?.takeIf { it in formatos() } ?: formatos().firstOrNull() ?: BattleFormat.SINGLES
    internal fun clave(f: BattleFormat) = f.name.lowercase(Locale.ROOT)
    internal fun temporada(nombre: String?) = (nombre ?: "-").replace(Regex("^Season ", RegexOption.IGNORE_CASE), "Temporada ")
    internal suspend fun temporadaActual(): String? =
        ServiceLocator.seasonManager?.currentSeason?.name ?: ServiceLocator.seasonRepository.findCurrent()?.name
    private fun reloj(desde: Instant): String {
        val s = Duration.between(desde, Instant.now()).seconds.coerceAtLeast(0)
        return "%02d:%02d".format(s / 60, s % 60)
    }
    internal fun nombreDe(uuid: UUID?): String {
        if (uuid == null) return "-"
        val s = ServiceLocator.server ?: return "-"
        return s.playerManager.getPlayer(uuid)?.name?.string
            ?: s.userCache?.getByUuid(uuid)?.orElse(null)?.name ?: "-"
    }

    /** 2.3.11 · Names of players gone from usercache (past seasons): resolved off the server thread, kept per boot. */
    private val nombresResueltos = ConcurrentHashMap<UUID, String>()

    /** Lookups running now (one per UUID; they finish in the background and fill [nombresResueltos]). */
    private val buscandoNombre = ConcurrentHashMap<UUID, kotlinx.coroutines.Job>()

    /**
     * Off the server thread. usercache keeps ~1000 recent players, so a past season's top has players it no longer
     * knows: premium (version 4) UUIDs are looked up in Mojang's session service, in parallel, waiting at most
     * [ESPERA_NOMBRES_MS] for the rows on screen; slower lookups go on in the background and show on the next open.
     * Anything else, or a failed lookup, shows the short UUID instead of «-».
     */
    private suspend fun resolverNombres(uuids: Collection<UUID>) {
        val s = ServiceLocator.server ?: return
        if (nombresResueltos.size > 4000) nombresResueltos.clear()
        if (fallosNombre.size > 4000) fallosNombre.clear()
        val ahora = System.currentTimeMillis()
        val trabajos = uuids.distinct().mapNotNull { u ->
            if (nombresResueltos.containsKey(u)) return@mapNotNull null
            if (runCatching { s.userCache?.getByUuid(u)?.orElse(null)?.name }.getOrNull() != null) return@mapNotNull null
            // offline-mode (v3) UUIDs have no Mojang profile: short UUID, never looked up
            if (u.version() != 4) return@mapNotNull null
            // a failed lookup is retried after a short pause (Mojang may be back), never on every open
            if ((fallosNombre[u] ?: 0L) > ahora - REINTENTO_NOMBRE_MS) return@mapNotNull null
            buscandoNombre.computeIfAbsent(u) {
                // 2.3.20 · Mojang lookups run on their own 2 threads server-wide, never on the pool MariaDB uses
                ServiceLocator.modScope.launch(HILOS_MOJANG) {
                    try {
                        val n = runCatching { s.sessionService.fetchProfile(u, true)?.profile()?.name }.getOrNull()
                        if (!n.isNullOrBlank()) { nombresResueltos[u] = n; fallosNombre.remove(u) }
                        else fallosNombre[u] = System.currentTimeMillis()
                    } finally { buscandoNombre.remove(u) }
                }
            }
        }
        if (trabajos.isNotEmpty()) kotlinx.coroutines.withTimeoutOrNull(ESPERA_NOMBRES_MS) { trabajos.forEach { it.join() } }
    }
    private const val ESPERA_NOMBRES_MS = 1500L
    private val HILOS_MOJANG = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread(r, "cobbleranked-mojang").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    /** UUID → when its last Mojang lookup failed (retried after [REINTENTO_NOMBRE_MS]). */
    private val fallosNombre = ConcurrentHashMap<UUID, Long>()
    private const val REINTENTO_NOMBRE_MS = 5 * 60_000L

    /** Server thread: online/usercache name, else the one [resolverNombres] found, else the short UUID. */
    private fun nombreTop(uuid: UUID): String =
        nombreDe(uuid).takeIf { it != "-" } ?: nombresResueltos[uuid] ?: uuid.toString().take(8)
    internal fun paginas(total: Int, por: Int) = ((total + por - 1) / por).coerceAtLeast(1)
    private fun paginador(fm: Fm, p: String, pag: Int, n: Int) {
        fm.set("${p}_varias", n > 1)
        fm.set("${p}_pagtxt", "${pag + 1}/$n")
        fm.set("${p}_ant", ((pag - 1 + n) % n).toString())
        fm.set("${p}_sig", ((pag + 1) % n).toString())
    }
    internal fun bola(tier: RankTier): String {
        val total = RankTier.entries.size.coerceAtLeast(1)
        val i = if (total <= BOLAS.size) tier.ordinal else ((tier.ordinal.toDouble() / (total - 1).coerceAtLeast(1)) * (BOLAS.size - 1)).toInt()
        return BOLAS[i.coerceIn(0, BOLAS.size - 1)]
    }
    internal fun modelo(species: Species?, aspectos: Collection<String> = emptyList()): String {
        if (species == null) return "[]"
        val a = aspectos.filter { ASPECTO.matches(it) }.joinToString(",") { "\"$it\"" }
        return "[cobblemon:pokemon_item={species:\"${species.resourceIdentifier}\",aspects:[$a]}]"
    }
    internal fun modelo(p: Pokemon) = modelo(p.species, p.aspects)
    internal fun claveEspecie(species: Species?) =
        if (species == null) "-" else "${species.resourceIdentifier.namespace}.species.${species.resourceIdentifier.path}.name"
    private fun especie(nombre: String): Species? = try {
        PokemonSpecies.getByName(nombre.lowercase(Locale.ROOT).replace(" ", "").replace("-", ""))
            ?: PokemonSpecies.getByName(nombre.lowercase(Locale.ROOT))
    } catch (_: Throwable) { null }

    /** Timer bar width and tint (lime > 50 %, yellow > 25 %, red below). */
    internal fun temporizador(fm: Fm, p: String, quedan: Int, total: Int, canal: Int) {
        val f = if (total <= 0) 0.0 else quedan.coerceAtLeast(0).toDouble() / total
        var w = Math.round(canal * f).toInt()
        if (w in 1..9) w = 10
        fm.set("${p}_bar", w.toString())
        fm.set("${p}_col", if (f > 0.5) "lima" else if (f > 0.25) "amarillo" else "rojo")
    }

    // ================================================================ hub

    fun inicio(player: ServerPlayerEntity, pedido: BattleFormat?) {
        if (pasoActivo(player)) return
        pedido?.takeIf { it in formatos() }?.let { formatoElegido[player.uuid] = it }
        val fmt = formatoDe(player)
        val n = navegar(player.uuid)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            try {
                val season = temporadaActual()
                val stats = season?.let { ServiceLocator.formatStatsRepository.find(player.uuid, fmt, it) }
                val pendientes = try { contarPendientes(player.uuid, season) } catch (_: Exception) { -1 }
                val combates = try { ServiceLocator.usageStatsRepository?.countMatchesByPlayer(player.uuidAsString) ?: 0 } catch (_: Exception) { 0 }
                val puesto = season?.let { try { ServiceLocator.formatStatsRepository.findTopByFormat(fmt, it, 16).indexOfFirst { s -> s.uuid == player.uuid } } catch (_: Exception) { -1 } } ?: -1
                luego(player, n) { pushInicio(player, fmt, season, stats, pendientes, combates, puesto) }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[RankedMenu] hub load failed: ${e.message}", e)
                luego(player, n) { Fm(player).aviso(false, "No se han podido cargar tus datos. Prueba otra vez.", "sc_ranked") }
            }
        }
    }

    private fun pushInicio(player: ServerPlayerEntity, fmt: BattleFormat, season: String?, stats: FormatStats?, pendientes: Int, combates: Int, puesto: Int) {
        val fm = Fm(player)
        val sm = ServiceLocator.seasonManager
        val fuera = sm == null || sm.isOffSeason()
        fm.set("sc_rk_fmt", clave(fmt))
        if (fuera) {
            fm.set("sc_rk_temp", "Fuera de temporada")
            fm.set("sc_rk_quedan", sm?.getNextSeasonInfo()?.let { "Próxima: ${temporada(it.name)}" } ?: "Sin temporada activa")
        } else {
            val d = sm!!.getRemainingDays()
            fm.set("sc_rk_temp", Fm.corta("${temporada(season)} · $d d", 104, true))
            fm.set("sc_rk_quedan", if (d <= 0) "Termina hoy" else if (d == 1) "Queda 1 día" else "Quedan $d días")
        }
        val elo = stats?.elo ?: FormatStats.DEFAULT_ELO
        val wins = stats?.wins ?: 0
        val matches = stats?.matches ?: 0
        val tier = RankTier.fromElo(elo)
        val next = RankTier.entries.firstOrNull { it.minElo > elo }
        fm.set("sc_rk_tier_item", bola(tier))
        fm.set("sc_rk_tier", Fm.texto(tier.displayName, 178, true))
        fm.set("sc_rk_elo", "${Fm.num(elo)} ELO")
        val pct = if (matches > 0) wins * 100 / matches else 0
        fm.set("sc_rk_record", "$wins V / ${matches - wins} D · $pct %")
        if (next != null) {
            fm.set("sc_rk_next", Fm.texto("${Fm.texto(next.displayName, 200)}: ${Fm.num(next.minElo)}", 230))
            fm.set("sc_rk_falta", "Faltan ${Fm.num(next.minElo - elo)} ELO")
            val tramo = (next.minElo - tier.minElo).coerceAtLeast(1)
            var w = Math.round(CHANNEL_ELO * ((elo - tier.minElo).coerceIn(0, tramo).toDouble() / tramo)).toInt()
            if (w in 1..9) w = 10
            fm.set("sc_rk_bar", w.toString())
        } else {
            fm.set("sc_rk_next", "Rango máximo")
            fm.set("sc_rk_falta", "Has llegado a lo más alto")
            fm.set("sc_rk_bar", CHANNEL_ELO.toString())
        }
        val entry = ServiceLocator.queueManager.getQueueEntry(player.uuid)
        fm.set("sc_rk_d_cola", if (entry != null) "En cola: ${entry.format.displayName}" else "Buscar rival")
        fm.set("sc_rk_d_buzon", when {
            pendientes < 0 -> "Tus premios"
            pendientes == 0 -> "Nada pendiente"
            pendientes == 1 -> "1 por reclamar"
            else -> "$pendientes por reclamar"
        })
        fm.set("sc_rk_d_top", if (puesto >= 0) "Tu puesto: ${puesto + 1}" else "Top 16")
        fm.set("sc_rk_d_hist", when (val c = combates.coerceAtMost(10)) { 0 -> "Sin combates"; 1 -> "1 combate"; else -> "$c combates" })
        fm.abrir("sc_ranked")
    }

    private fun enPaso(player: ServerPlayerEntity) = MatchReadyGui.getGui(player.uuid)?.isClosed() == false ||
        TeamSelectionGui.activa(player.uuid) != null || LeadSelectionGui.getGui(player.uuid) != null

    /** Ready check / team / lead step in progress → that screen instead of the hub. */
    /**
     * 2.3.4 · True while the player has a match step waiting on them (ready check, team or lead selection). Read-only
     * and thread-safe (concurrent maps + atomic state): the command filter asks it before the command runs.
     */
    /**
     * 2.3.28 · A ranked match holds the player: a match step on screen, or a match in progress between steps and in
     * the battle. Results of the shop, missions and prize claims go to the chat instead of a screen (Codex cierre 25).
     */
    fun enPartida(u: UUID): Boolean =
        tienePaso(u) || ServiceLocator.battleStateManager?.isInMatch(u) == true

    /** Chat form of a result notice (lines joined), green or red. */
    fun avisoEnChat(p: ServerPlayerEntity, ok: Boolean, lineas: List<String>) =
        p.sendMessage(net.minecraft.text.Text.literal(lineas.joinToString(" ")).styled { it.withColor(if (ok) 0x55FF55 else 0xFF7777) })

    fun tienePaso(u: UUID): Boolean =
        MatchReadyGui.getGui(u)?.let { !it.isClosed() } == true || TeamSelectionGui.activa(u) != null || LeadSelectionGui.getGui(u) != null

    /**
     * 2.3.4 · Plain /ranked, /ranked menu and /casual bring back the active match step after the player closed it
     * (Esc, or another plugin's window such as the Hide and Seek results), in whatever form that player uses: the
     * FancyMenu screen or the chest. Server thread. Returns false when there is no step to bring back.
     */
    fun reabrirPaso(player: ServerPlayerEntity): Boolean {
        if (!tienePaso(player.uuid)) return false
        // 2.3.23 · like any navigation: screens of Ranked and of its shop still on their way must not cover the step
        navegar(player.uuid)
        RankedExtra.pasoReabierto(player.uuid)
        MatchReadyGui.getGui(player.uuid)?.takeIf { !it.isClosed() }?.let { it.open(); return true }
        TeamSelectionGui.activa(player.uuid)?.let { it.open(); return true }
        LeadSelectionGui.getGui(player.uuid)?.let { it.open(); return true }
        return false
    }

    internal fun pasoActivo(player: ServerPlayerEntity): Boolean {
        MatchReadyGui.getGui(player.uuid)?.takeIf { !it.isClosed() }?.let { navegar(player.uuid); listo(player, it, true); return true }
        TeamSelectionGui.activa(player.uuid)?.let { navegar(player.uuid); equipo(player, it, true); return true }
        LeadSelectionGui.getGui(player.uuid)?.let { navegar(player.uuid); lider(player, it, true); return true }
        return false
    }

    // ================================================================ queue

    private val COLA_FORMATOS = listOf(BattleFormat.SINGLES, BattleFormat.DOUBLES, BattleFormat.TRIPLES)

    fun cola(player: ServerPlayerEntity, modo: String, abrir: Boolean = true) {
        if (modo == "casual" && !ServiceLocator.permissionService.hasPermission(player, Permissions.Player.CASUAL_USE)) {
            Fm(player).aviso(false, "No tienes permiso para el modo casual.", "sc_ranked_cola")
            return
        }
        if (pasoActivo(player)) return
        val n = navegar(player.uuid)
        val ranked = modo == "competitivo"
        // Queue state can be a Redis read in cross-server mode (and its lock is held across them): off the server thread.
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val entry = try { ServiceLocator.queueManager.getQueueEntry(player.uuid) } catch (_: Exception) { null }
            val tamanos = COLA_FORMATOS.associateWith { f -> try { ServiceLocator.queueManager.getQueueSize(f, ranked) } catch (_: Exception) { 0 } }
            luego(player, n) { pushCola(player, modo, abrir, entry, tamanos) }
        }
    }

    private fun pushCola(player: ServerPlayerEntity, modo: String, abrir: Boolean,
                         entry: com.gashi.cobbleranked.core.service.QueueEntry?, tamanos: Map<BattleFormat, Int>) {
        val fm = Fm(player)
        val ranked = modo == "competitivo"
        val party = Cobblemon.storage.getParty(player).toList()
        val fuera = ranked && ServiceLocator.seasonManager?.isRankedEnabled() != true
        fm.set("sc_rk_q_modo", modo)
        fm.set("sc_rk_q_estado", when {
            entry != null -> "Buscando ${reloj(entry.joinedAt)}"
            ServiceLocator.battleCoordinator.isInMatch(player.uuid) -> "En partida"
            else -> "Sin cola"
        })
        COLA_FORMATOS.forEachIndexed { k, f ->
            val c = "sc_rk_q${k}_"
            val tamano = tamanos[f] ?: 0
            val st = when {
                !f.isEnabled() || fuera -> "off"
                entry != null && entry.format == f && entry.isRanked == ranked -> "buscando"
                entry != null -> "bloq"
                else -> problema(party, f)?.let { fm.set(c + "eq", it); "invalido" } ?: "libre"
            }
            fm.set(c + "st", st)
            fm.set(c + "n", if (st == "buscando") "Cola: $tamano" else "En cola: $tamano")
            if (st != "invalido") fm.set(c + "eq", "Equipo: ${party.size} válidos")
            if (st == "buscando") fm.set(c + "t", "Buscando... ${reloj(entry!!.joinedAt)}")
        }
        if (entry != null) viendoCola[player.uuid] = modo else viendoCola.remove(player.uuid)
        if (abrir) fm.abrir(if (ranked) "sc_ranked_cola" else "sc_ranked_casual")
    }

    /** Short reason why the party cannot queue for [f] (null = it can). Same rules as the join itself. */
    private fun problema(party: List<Pokemon>, f: BattleFormat): String? {
        if (party.size < f.getEffectiveTeamSize()) return "Te faltan Pokémon"
        if (party.any { it.currentHealth <= 0 }) return "Tienes un Pokémon debilitado"
        val r = try { TeamValidator.validate(party, f) } catch (_: Exception) { return null }
        if (r.isValid) return null
        return when (r.errors.firstOrNull()?.type) {
            ValidationErrorType.INSUFFICIENT_POKEMON -> "Te faltan Pokémon"
            ValidationErrorType.BLACKLISTED_SPECIES, ValidationErrorType.BLACKLISTED_LABEL -> "Llevas un Pokémon prohibido"
            ValidationErrorType.BLACKLISTED_MOVE -> "Hay un movimiento prohibido"
            ValidationErrorType.BLACKLISTED_ABILITY -> "Hay una habilidad prohibida"
            ValidationErrorType.BLACKLISTED_ITEM -> "Hay un objeto prohibido"
            ValidationErrorType.LABEL_LIMIT_EXCEEDED -> "Demasiados de un tipo limitado"
            ValidationErrorType.DUPLICATE_SPECIES -> "Especie repetida"
            ValidationErrorType.DUPLICATE_ITEM -> "Objeto repetido"
            else -> "Tu equipo no es válido"
        }
    }

    private fun volverCola(modo: String) = if (modo == "casual") "sc_ranked_casual" else "sc_ranked_cola"

    private fun motivo(player: ServerPlayerEntity, modo: String, f: BattleFormat?) {
        if (f == null) return cola(player, modo)
        val party = Cobblemon.storage.getParty(player).toList()
        val lineas = mutableListOf<String>()
        if (party.size < f.getEffectiveTeamSize()) lineas.add("Necesitas ${f.getEffectiveTeamSize()} Pokémon en el equipo y llevas ${party.size}.")
        if (party.any { it.currentHealth <= 0 }) lineas.add("Tienes un Pokémon debilitado: cúralo antes de entrar.")
        try { TeamValidator.validate(party, f).errors.mapTo(lineas) { it.reason } } catch (_: Exception) {}
        cola(player, modo, false)
        Fm(player).aviso(lineas.isEmpty(), lineas.ifEmpty { listOf("Tu equipo ya es válido para ${f.displayName}.") }, volverCola(modo))
    }

    private fun salir(player: ServerPlayerEntity, modo: String) {
        if (ServiceLocator.queueManager.isInQueue(player.uuid)) {
            ServiceLocator.queueManager.removeFromQueue(player.uuid)
            SoundUtil.playQueueLeave(player)
            QueueChecks.stopQueueMusic(player)
        }
        cola(player, modo)
    }

    /** Join the queue of [f] (or leave it when already searching there), exactly like the chest menus. */
    internal fun buscar(player: ServerPlayerEntity, modo: String, f: BattleFormat?, fin: ((Boolean, String) -> Unit)? = null) {
        val ranked = modo == "competitivo"
        if (!ranked && !ServiceLocator.permissionService.hasPermission(player, Permissions.Player.CASUAL_USE)) {
            fin?.let { return it(false, "No tienes permiso para el modo casual.") }
            return cola(player, modo)
        }
        if (f == null || !f.isEnabled() || f.isRandomBattle) {
            fin?.let { return it(false, "Ese formato no está disponible esta temporada.") }
            cola(player, modo, false)
            return Fm(player).aviso(false, "Ese formato no está disponible esta temporada.", volverCola(modo))
        }
        val qm = ServiceLocator.queueManager
        val entry = qm.getQueueEntry(player.uuid)
        if (entry != null) {
            if (entry.format == f && entry.isRanked == ranked) {
                fin?.let { return it(true, "Ya estás buscando rival en ${f.displayName}.") }
                return salir(player, modo)
            }
            fin?.let { return it(false, "Ya estás buscando partida en ${entry.format.displayName}. Sal de esa cola primero.") }
            cola(player, modo, false)
            return Fm(player).aviso(false, "Ya estás buscando partida en ${entry.format.displayName}. Sal de esa cola primero.", volverCola(modo))
        }
        if (ServiceLocator.battleCoordinator.isInMatch(player.uuid)) {
            fin?.let { return it(false, "Ya estás en una partida.") }
            cola(player, modo, false)
            return Fm(player).aviso(false, "Ya estás en una partida.", volverCola(modo))
        }
        val n = navegar(player.uuid)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val season = temporadaActual() ?: "Unknown"
            val stats = if (!ranked) null else try {
                ServiceLocator.formatStatsRepository.find(player.uuid, f, season)
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[RankedMenu] stats for queue join failed: ${e.message}", e); null
            }
            // Party, inventory and cursor are read on the server thread (snapshot); the queue join itself runs here,
            // off the server thread, like the chest menus do (it can talk to Redis in cross-server mode).
            val server = ServiceLocator.server ?: return@launch
            val snap = try {
                server.submit(java.util.function.Supplier {
                    if (player.isRemoved) return@Supplier null
                    val party = Cobblemon.storage.getParty(player).toList()
                    val validation = TeamValidator.validate(party, f)
                    val cursor = player.currentScreenHandler.cursorStack
                    val cursorProhibido = ranked && cursor != null && !cursor.isEmpty &&
                        QueueChecks.isItemBanned(cursor, QueueChecks.bannedEntries(f))
                    Triple(validation, party.any { it.currentHealth <= 0 },
                        (if (ranked) QueueChecks.allBannedItems(player, f) else QueueChecks.bannedInventoryItems(player, f)) +
                            (if (cursorProhibido) listOf(cursor.name.string) else emptyList()))
                }).get(10, java.util.concurrent.TimeUnit.SECONDS)
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[RankedMenu] queue snapshot failed: ${e.message}", e); null
            } ?: run {
                if (fin != null) server.execute { fin(false, "No se ha podido entrar en la cola. Prueba otra vez.") }
                return@launch
            }
            val (validation, debilitado, prohibidos) = snap
            val result = if (!validation.isValid) {
                QueueResult.ValidationError(validation.errors.joinToString("\n") { it.reason })
            } else {
                if (ranked) try { ServiceLocator.seasonManager?.trySyncIfOffSeason() } catch (_: Exception) {}
                // The player may have left while the season sync ran: never queue an offline player.
                if (player.isRemoved || server.playerManager.getPlayer(player.uuid) == null) return@launch
                qm.addToQueue(player.uuid, f, stats, debilitado, prohibidos.distinct(), ranked)
            }
            if (result is QueueResult.Success && (player.isRemoved || server.playerManager.getPlayer(player.uuid) == null)) {
                qm.removeFromQueue(player.uuid)
                return@launch
            }
            server.execute {
                if (player.isRemoved) return@execute
                if (result is QueueResult.Success) {
                    SoundUtil.playQueueJoin(player)
                    if (ranked) {
                        QueueChecks.playQueueMusic(player)
                        QueueChecks.broadcastQueueJoin(player, f, stats)
                    }
                    if (fin != null) fin(true, "Buscando rival en ${f.displayName}.")
                    else if (vigente(player.uuid, n)) cola(player, modo)
                    return@execute
                }
                SoundUtil.playError(player)
                if (fin == null && !vigente(player.uuid, n)) return@execute // a match screen (or another menu) came first
                val texto = when (result) {
                    is QueueResult.AlreadyInQueue -> "Ya estás en una cola."
                    is QueueResult.FleePenalty -> "Abandonaste una partida: espera ${result.remainingSeconds} s para volver a la cola."
                    is QueueResult.MatchCooldown -> "Acabas de jugar: espera ${result.remainingSeconds} s."
                    is QueueResult.QueueJoinCooldown -> "Espera ${result.remainingSeconds} s antes de volver a entrar."
                    is QueueResult.OffSeason -> "Ahora no hay temporada competitiva. Prueba el modo casual."
                    is QueueResult.FaintedPokemon -> "Tienes un Pokémon debilitado: cúralo antes de entrar."
                    is QueueResult.BannedItems -> "Llevas objetos prohibidos: ${result.items.joinToString(", ")}"
                    is QueueResult.ValidationError -> result.reason
                    is QueueResult.Error -> "No se ha podido entrar en la cola: ${result.message}"
                    else -> "No se ha podido entrar en la cola."
                }
                if (fin != null) return@execute fin(false, texto.replace("\n", " "))
                cola(player, modo, false)
                Fm(player).aviso(false, texto.split("\n"), volverCola(modo))
            }
        }
    }

    // ================================================================ match steps (opened by the GUIs themselves)

    /** True when this player gets the FancyMenu match screens instead of the chest ones. */
    fun usarPantallas(player: ServerPlayerEntity): Boolean =
        Fm.pantallasDePartida() && (Fm.tieneFancyMenu(player) || RankedX3.capaz(player))

    /** 2.4.46 · A step ended: the x3 screen follows by itself (RankedX3 tick); the FancyMenu one is closed. */
    fun cerrarPaso(player: ServerPlayerEntity) {
        if (RankedX3.tieneVisita(player.uuid)) return
        Fm(player).cerrar()
    }

    /**
     * 2.4.49 · A step GUI ended and another step follows (ready, team; the lead step still closes: the battle follows). The chest/FancyMenu step is closed as before. An x3 room is no
     * handled screen: a close packet shuts whatever screen the client shows, so the mod's room closed right under the
     * next step (team → lead: the lead screen never showed and the leads were picked by timeout). The room follows by
     * itself (RankedX3 tick: next step, battle, or back to Jugar).
     */
    fun cerrarPasoGui(player: ServerPlayerEntity, enMenu: Boolean) {
        if (enMenu && RankedX3.tieneVisita(player.uuid)) return
        player.closeHandledScreen()
        if (enMenu) Fm(player).cerrar()
    }

    fun listo(player: ServerPlayerEntity, gui: MatchReadyGui, abrir: Boolean) {
        if (RankedX3.paso(player, gui, abrir)) return
        if (abrir) navegar(player.uuid) // a late hub/top/mailbox reply must not replace the match screen
        val fm = Fm(player)
        val f = gui.formatoMenu
        val quedan = gui.segundosMenu
        fm.set("sc_rk_r_fmt", f.displayName)
        fm.set("sc_rk_r_tiempo", "Tiempo para confirmar: $quedan s")
        temporizador(fm, "sc_rk_r", quedan, gui.totalMenu, CHANNEL_LISTO)
        if (abrir) {
            val rival = nombreDe(gui.opponentUuid)
            fm.set("sc_rk_r_yo", player.name.string)
            fm.set("sc_rk_r_yo_nbt", Fm.cabeza(player.name.string))
            fm.set("sc_rk_r_rival", rival)
            fm.set("sc_rk_r_rival_nbt", Fm.cabeza(rival))
            val n = f.getEffectiveSelectCount()
            fm.set("sc_rk_r_desc", "${f.displayName} · $n contra $n")
        }
        fm.set("sc_rk_r_listo", gui.isPlayerReady())
        if (abrir) fm.abrir("sc_ranked_listo")
    }

    private fun listoClick(player: ServerPlayerEntity) {
        val gui = MatchReadyGui.getGui(player.uuid)?.takeIf { !it.isClosed() } ?: return inicio(player, null)
        gui.listoDesdeMenu()
        listo(player, gui, false)
    }

    fun equipo(player: ServerPlayerEntity, gui: TeamSelectionGui, abrir: Boolean) {
        if (RankedX3.paso(player, gui, abrir)) return
        if (abrir) navegar(player.uuid)
        val fm = Fm(player)
        val f = gui.formatoMenu
        val quedan = gui.segundosMenu
        fm.set("sc_rk_e_fmt", f.displayName)
        fm.set("sc_rk_e_cnt", "Elegidos ${gui.elegidosMenu.size}/${gui.requeridosMenu}")
        fm.set("sc_rk_e_tiempo", "%02d:%02d".format(quedan / 60, quedan % 60))
        temporizador(fm, "sc_rk_e", quedan, gui.totalMenu, CHANNEL_EQUIPO)
        fm.set("sc_rk_e_btn", if (gui.listoMenu) "listo" else if (gui.elegidosMenu.size == gui.requeridosMenu) "ok" else "no")
        val propios = Cobblemon.storage.getParty(player).toList()
        propios.take(6).forEachIndexed { k, p ->
            val c = "sc_rk_eo${k}_"
            fm.set(c + "sel", p.uuid in gui.elegidosMenu)
            if (abrir) {
                fm.set(c + "hay", true); fm.set(c + "nbt", modelo(p)); fm.set(c + "clave", claveEspecie(p.species)); fm.set(c + "id", p.uuid.toString())
            }
        }
        if (abrir) {
            for (k in propios.size until 6) fm.set("sc_rk_eo${k}_hay", false)
            val rival = gui.rivalMenu
            val ajenos = Cobblemon.storage.getParty(rival).toList()
            ajenos.take(6).forEachIndexed { k, p ->
                val c = "sc_rk_er${k}_"
                fm.set(c + "hay", true); fm.set(c + "nbt", modelo(p)); fm.set(c + "clave", claveEspecie(p.species))
            }
            for (k in ajenos.size until 6) fm.set("sc_rk_er${k}_hay", false)
            fm.set("sc_rk_e_yo", Fm.texto("${player.name.string} · tu equipo", 220, true))
            fm.set("sc_rk_e_yo_nbt", Fm.cabeza(player.name.string))
            fm.set("sc_rk_e_rival", Fm.texto("${rival.name.string} · rival", 220, true))
            fm.set("sc_rk_e_rival_nbt", Fm.cabeza(rival.name.string))
            fm.abrir("sc_ranked_equipo")
        }
    }

    private fun equipoAccion(player: ServerPlayerEntity, accion: String?, id: String?) {
        val gui = TeamSelectionGui.activa(player.uuid) ?: return inicio(player, null)
        when (accion) {
            "elegir" -> id?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let { gui.elegirDesdeMenu(it) }
            "confirmar" -> gui.confirmarDesdeMenu()
            else -> return equipo(player, gui, true)
        }
        equipo(player, gui, false)
    }

    fun lider(player: ServerPlayerEntity, gui: LeadSelectionGui, abrir: Boolean) {
        if (RankedX3.paso(player, gui, abrir)) return
        if (abrir) navegar(player.uuid)
        val fm = Fm(player)
        val f = gui.formatoMenu
        val quedan = gui.segundosMenu
        val max = gui.maxMenu
        val lideres = gui.getLeadPokemons().map { it.uuid }
        fm.set("sc_rk_l_fmt", f.displayName)
        fm.set("sc_rk_l_cnt", if (max == 1) "Elegido ${lideres.size}/1" else "Elegidos ${lideres.size}/$max")
        fm.set("sc_rk_l_tiempo", "%02d:%02d".format(quedan / 60, quedan % 60))
        temporizador(fm, "sc_rk_l", quedan, gui.totalMenu, CHANNEL_LIDER)
        fm.set("sc_rk_l_btn", if (gui.isReady()) "listo" else if (lideres.size >= max) "ok" else "no")
        val equipo = gui.equipoMenu
        equipo.take(6).forEachIndexed { k, p ->
            val c = "sc_rk_l${k}_"
            val pos = lideres.indexOf(p.uuid)
            fm.set(c + "sel", pos >= 0)
            fm.set(c + "etq", if (pos < 0) "-" else if (max == 1) "Elegido" else "Líder ${pos + 1}")
            if (abrir) {
                fm.set(c + "hay", true); fm.set(c + "nbt", modelo(p)); fm.set(c + "clave", claveEspecie(p.species))
                fm.set(c + "id", p.uuid.toString())
                val cap = ServiceLocator.seasonManager?.currentPreset?.getFormat(f)?.levelCap ?: 0
                fm.set(c + "nivel", "Nv. ${if (cap > 0) cap else p.level}")
            }
        }
        if (abrir) {
            for (k in equipo.size until 6) fm.set("sc_rk_l${k}_hay", false)
            fm.abrir("sc_ranked_lider")
        }
    }

    private fun liderAccion(player: ServerPlayerEntity, accion: String?, id: String?) {
        val gui = LeadSelectionGui.getGui(player.uuid) ?: return inicio(player, null)
        when (accion) {
            "elegir" -> id?.let { runCatching { UUID.fromString(it) }.getOrNull() }?.let { gui.elegirDesdeMenu(it) }
            "confirmar" -> gui.confirmarDesdeMenu()
            else -> return lider(player, gui, true)
        }
        lider(player, gui, false)
    }

    // ================================================================ leaderboard

    // 2.3.0 · [pedidaTemp] = season number to show (null = current, or the last ended one off-season). Every season in
    // the `seasons` table can be browsed (Felix 23-11: players could not see past seasons).
    /** 2.3.20 · What the leaderboard screen established for the chosen season (header and body read the same one). */
    private enum class EstadoTop { NO_EXISTE, ERROR, SIN_TEMPORADA, VACIA, FILAS }

    private fun top(player: ServerPlayerEntity, f: BattleFormat, pedida: Int, pedidaTemp: Int? = null) {
        if (!ServiceLocator.permissionService.hasPermission(player, Permissions.Player.USE)) return
        val n = navegar(player.uuid)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            // 2.3.23 · the seasons table read is the ONE source: the requested season, the default one and «Resultado
            // final» all come from it (a season closes in the DB before its rewards are paid, while this region's memory
            // still names it). Memory and one guarded extra read are used only when that read failed (Codex cierres 18-20).
            var historialOk = true
            val temporadas = try { ServiceLocator.seasonRepository.findHistory(100) } catch (_: Exception) { historialOk = false; emptyList() }
            val historia = temporadas.map { it.name }
            val pedidaValida = pedidaTemp?.takeIf { it != 0 } // 0 = omitted; negative or not a number = «No encontrada»
            val enHistoria = pedidaValida?.let { p -> temporadas.firstOrNull { BilletePremio.numeroTemporada(it.name) == p } }
            var ultimaOk = true
            fun numDe(s: com.gashi.cobbleranked.core.model.season.Season) = BilletePremio.numeroTemporada(s.name)
            // default season (when nothing valid was requested) and whether it is closed
            val (porDefecto, defectoCerrada) = when {
                enHistoria != null -> null to false
                // 2.3.25 · this network names every season «Season N» (seasons table checked 24-11: Season 1-5), so the
                // NUMBER orders them (an early closure keeps its place). Free names (the mod's «Sample Season» default)
                // count only when no numbered season exists at all, newest by id; the selector stays for numbered ones.
                historialOk -> {
                    val numeradas = temporadas.filter { numDe(it) != null }
                    if (numeradas.isNotEmpty()) numeradas.filter { it.isActive }.maxByOrNull { numDe(it) ?: -1 }?.let { it.name to false }
                        // off-season: the highest CLOSED season (another region may already have opened the next one)
                        ?: (numeradas.filter { !it.isActive }.maxByOrNull { numDe(it) ?: -1 }?.name to true)
                    else temporadas.filter { it.isActive }.maxByOrNull { it.id }?.let { it.name to false }
                        ?: (temporadas.maxByOrNull { it.id }?.name to true)
                }
                else -> {
                    val sm = ServiceLocator.seasonManager
                    val enMemoria = sm?.takeIf { !it.isOffSeason() }?.currentSeason?.name
                    if (enMemoria != null) enMemoria to false
                    else (try { ServiceLocator.seasonRepository.findLastEnded()?.name } catch (_: Exception) { ultimaOk = false; null }) to true
                }
            }
            val nombres = historia
                .plus(listOfNotNull(porDefecto))
                .mapNotNull { nm -> BilletePremio.numeroTemporada(nm)?.let { it to nm } }
                .toMap()
            val nums = nombres.keys.sorted()
            val noExiste = historialOk && pedidaValida != null && nombres[pedidaValida] == null
            val sinHistorial = !historialOk && pedidaValida != null && nombres[pedidaValida] == null
            val season = pedidaValida?.let { nombres[it] } ?: porDefecto
            val num = BilletePremio.numeroTemporada(season)
            // «Resultado final» = the season shown is closed, by the same read that chose it
            val pasada = season != null && (temporadas.firstOrNull { it.name == season }?.let { !it.isActive } ?: defectoCerrada)
            // an unknown season shows an empty table (selector stays on the default season to get out of it)
            val filas = if (sinHistorial) null else if (noExiste) emptyList() else season?.let { try { ServiceLocator.formatStatsRepository.findTopByFormat(f, it, 16) } catch (_: Exception) { null } }
            // 2.3.20 · ONE state for the header and the body, from the same reads (Codex cierre 17)
            val estado = when {
                noExiste -> EstadoTop.NO_EXISTE
                sinHistorial -> EstadoTop.ERROR
                season == null -> if (historialOk && ultimaOk) EstadoTop.SIN_TEMPORADA else EstadoTop.ERROR
                filas == null -> EstadoTop.ERROR
                filas.isEmpty() -> EstadoTop.VACIA
                else -> EstadoTop.FILAS
            }
            // names of the rows on the page shown (bounded wait; see resolverNombres)
            filas?.takeIf { it.isNotEmpty() }?.let { l ->
                val pg = pedida.coerceIn(0, paginas(l.size, 8) - 1)
                resolverNombres(l.drop(pg * 8).take(8).map { it.uuid })
            }
            luego(player, n) {
                val fm = Fm(player)
                fm.set("sc_rk_t_fmt", clave(f))
                // season selector: ◀ older | Temporada N | newer ▶ (numbers carried by tabs and paginator)
                // 2.3.20 · on a failed history read the requested number stays on screen (tabs and arrows keep it)
                val numVisto = if (sinHistorial) pedidaValida else num
                val i = if (sinHistorial) -1 else num?.let { nums.indexOf(it) } ?: -1
                fm.set("sc_rk_t_tnum", (numVisto ?: 0).toString())
                fm.set("sc_rk_t_temp", Fm.texto(if (noExiste || sinHistorial) "Temporada $pedidaValida" else temporada(season), 150, true))
                // 2.3.25 · an unknown season always offers the way back: the left arrow opens the default season
                fm.set("sc_rk_t_hay_tant", i > 0 || (noExiste && num != null))
                fm.set("sc_rk_t_hay_tsig", i >= 0 && i < nums.size - 1)
                fm.set("sc_rk_t_tant", (if (noExiste) num ?: 0 else if (i > 0) nums[i - 1] else numVisto ?: 0).toString())
                fm.set("sc_rk_t_tsig", (if (i >= 0 && i < nums.size - 1) nums[i + 1] else numVisto ?: 0).toString())
                val lista = filas.orEmpty()
                val yo = lista.indexOfFirst { it.uuid == player.uuid }
                // the header says what the query of the chosen season established, nothing else
                fm.set("sc_rk_t_puesto", when (estado) {
                    EstadoTop.NO_EXISTE -> "-"
                    EstadoTop.ERROR -> "No disponible"
                    EstadoTop.SIN_TEMPORADA -> "Sin temporada"
                    EstadoTop.VACIA -> "Sin partidas"
                    EstadoTop.FILAS -> if (yo >= 0) (yo + 1).toString() else "Fuera del top 16"
                })
                fm.set("sc_rk_t_hay_nota", noExiste || (pasada && lista.isNotEmpty()))
                if (noExiste) fm.set("sc_rk_t_nota", Fm.texto("No encontrada", 96)) else
                if (pasada && lista.isNotEmpty()) fm.set("sc_rk_t_nota", Fm.texto("Resultado final", 96))
                fm.set("sc_rk_t_vacio", lista.isEmpty())
                if (lista.isEmpty()) {
                    fm.set("sc_rk_t_msg", when (estado) {
                        EstadoTop.NO_EXISTE -> "Esa temporada no existe"
                        EstadoTop.ERROR -> "Clasificación no disponible"
                        EstadoTop.SIN_TEMPORADA -> "Aún no hay temporadas"
                        else -> if (pasada) "Nadie jugó este formato" else "Aún no hay nadie clasificado"
                    })
                    fm.set("sc_rk_t_msg2", when (estado) {
                        EstadoTop.NO_EXISTE -> if (num != null) "Usa la flecha para volver" else "Elige otra en el menú"
                        EstadoTop.ERROR -> "Vuelve a intentarlo en un rato"
                        EstadoTop.SIN_TEMPORADA -> "La clasificación empieza con la primera"
                        else -> if (pasada) "en la ${temporada(season)}" else "Juega combates competitivos para entrar"
                    })
                }
                val np = paginas(lista.size, 8)
                val pag = pedida.coerceIn(0, np - 1)
                for (k in 0 until 8) {
                    val c = "sc_rk_t${k}_"
                    val i = pag * 8 + k
                    val s = lista.getOrNull(i)
                    fm.set(c + "hay", s != null)
                    if (s == null) continue
                    val nombre = nombreTop(s.uuid)
                    fm.set(c + "med", when (i) { 0 -> "gold"; 1 -> "silver"; 2 -> "bronze"; else -> "normal" })
                    fm.set(c + "pos", (i + 1).toString())
                    // 2.3.26 · no resolved name (short UUID shown): generic head, never a profile lookup of the
                    // UUID text as if it were another account's name (Codex cierre 24)
                    fm.set(c + "nbt", if (nombre == s.uuid.toString().take(8)) "[]" else Fm.cabeza(nombre))
                    fm.set(c + "nombre", Fm.texto(nombre, 174, true))
                    fm.set(c + "elo", Fm.num(s.elo))
                    fm.set(c + "v", s.wins.toString())
                    fm.set(c + "d", (s.matches - s.wins).toString())
                    fm.set(c + "pct", "${if (s.matches > 0) s.wins * 100 / s.matches else 0} %")
                    fm.set(c + "yo", s.uuid == player.uuid)
                }
                paginador(fm, "sc_rk_t", pag, np)
                fm.abrir("sc_ranked_top")
            }
        }
    }

    // ================================================================ match history (BattleRecord, read only)

    private fun historial(player: ServerPlayerEntity, pedida: Int) {
        if (!ServiceLocator.permissionService.hasPermission(player, Permissions.Player.HISTORY_VIEW)) {
            return Fm(player).aviso(false, "No tienes permiso para ver el historial.", "sc_ranked")
        }
        val n = navegar(player.uuid)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val registros = try { ServiceLocator.usageStatsRepository?.findRecentMatchesByPlayer(player.uuidAsString, 10).orEmpty() } catch (_: Exception) { emptyList() }
            val zona = try { ZoneId.of(ServiceLocator.seasonManager?.getTimezone() ?: "Europe/Madrid") } catch (_: Exception) { ZoneId.of("Europe/Madrid") }
            luego(player, n) {
                val fm = Fm(player)
                fm.set("sc_rk_yo", Fm.texto(player.name.string, 104, true))
                fm.set("sc_rk_yo_nbt", Fm.cabeza(player.name.string))
                fm.set("sc_rk_h_vacio", registros.isEmpty())
                val np = paginas(registros.size, 6)
                val pag = pedida.coerceIn(0, np - 1)
                for (k in 0 until 6) {
                    val c = "sc_rk_h${k}_"
                    val r = registros.getOrNull(pag * 6 + k)
                    fm.set(c + "hay", r != null)
                    if (r == null) continue
                    fm.set(c + "fecha", Instant.ofEpochMilli(r.timestamp).atZone(zona).format(FECHA))
                    fm.set(c + "fmt", BattleFormat.fromName(r.format)?.displayName ?: Fm.texto(r.format, 80))
                    fm.set(c + "win", r.isWinner)
                    fm.set(c + "rival", Fm.texto(nombreDe(runCatching { UUID.fromString(r.opponentUuid) }.getOrNull()), 106))
                    for (j in 0 until 3) {
                        val sp = r.pokemon.getOrNull(j)?.let { especie(it.species) }
                        fm.set("${c}p${j}_hay", sp != null)
                        if (sp != null) fm.set("${c}p$j", modelo(sp))
                    }
                }
                paginador(fm, "sc_rk_h", pag, np)
                fm.abrir("sc_ranked_historial")
            }
        }
    }

    // ================================================================ reward catalogue

    /** [partes] = what the card lists (2.1.8: from the commands, one per reward, never cut mid-reward); [idx] = its
     *  position in the whole list (rank ordinal / season or milestone index), for the sheet `/ranked menu ver`. */
    private class Tarjeta(val item: String, val nombre: String, val partes: List<String>, val st: String, val estado: String,
                          val vez: String = "no", val idx: Int = 0)

    private fun premios(player: ServerPlayerEntity, tipoPedido: String, f: BattleFormat, pedida: Int) {
        val tipo = if (tipoPedido in listOf("rango", "temporada", "hitos")) tipoPedido else "rango"
        formatoElegido[player.uuid] = f
        val n = navegar(player.uuid)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            PremioRk.precargarSuspendido() // 2.3.20 · suspends on the one catalogue load (no IO thread held)
            try {
                val cfg = ServiceLocator.config.rewards
                val season = temporadaActual()
                val stats = season?.let { ServiceLocator.formatStatsRepository.find(player.uuid, f, it) }
                val tarjetas: List<Tarjeta>
                val np: Int
                val pag: Int
                when (tipo) {
                    "rango" -> {
                        val tiers = RankTier.entries
                        np = paginas(tiers.size, 6); pag = pedida.coerceIn(0, np - 1)
                        val elo = if (cfg.rankRewardsUseHighestElo) maxOf(stats?.highestElo ?: 1000, stats?.elo ?: 1000) else (stats?.elo ?: 1000)
                        val pendientes = ServiceLocator.rewardRepository.findPendingRewards(player.uuid).map { it.id }.toSet()
                        // 2.1.6 · rework row 42: a rank pays whole the first time per account, smaller after (scdk unavez)
                        val hechas = cobradas(player.uuid)
                        tarjetas = tiers.drop(pag * 6).take(6).map { t ->
                            val cmds = cfg.rankRewards[t.name]?.commands.orEmpty()
                            val id = "rank_${t.name}_${season}_${player.uuid}"
                            val reclamado = season != null && cmds.isNotEmpty() && ServiceLocator.rewardRepository.isClaimed(player.uuid, id)
                            val nombre = Fm.texto(t.displayName, 400)
                            val uv = unaVez(cmds)
                            val vez = when { uv == null || hechas == null -> "no"; uv.clave in hechas -> "repetida"; else -> "primera" }
                            val ahora = premiosAhora(cmds, hechas).map { it.corto() }
                            val partes = if (cmds.isEmpty()) listOf("${Fm.num(t.minElo)} ELO", "sin premio")
                                else ahora.ifEmpty { listOf("Sin premio al repetirlo") }
                            val i = t.ordinal
                            when {
                                reclamado -> Tarjeta(bola(t), nombre, partes, "hecho", "Reclamado", vez, i)
                                id in pendientes -> Tarjeta(bola(t), nombre, partes, "buzon", "Disponible en buzón", vez, i)
                                elo >= t.minElo -> Tarjeta(bola(t), nombre, partes, "hecho", "Alcanzado", vez, i)
                                else -> Tarjeta(bola(t), nombre, partes, "falta", "Llega a ${Fm.num(t.minElo)} ELO", vez, i)
                            }
                        }
                    }
                    "temporada" -> {
                        val lista = cfg.getSeasonRewardsForFormat(f)
                        np = paginas(lista.size, 6); pag = pedida.coerceIn(0, np - 1)
                        tarjetas = lista.withIndex().drop(pag * 6).take(6).map { (i, r) ->
                            Tarjeta(Fm.id(r.displayItem, "minecraft:nether_star"), Fm.texto(r.displayName, 400),
                                listOf(Fm.limpio("#${r.rankRange}")) + partesDe(r.commands, r.lore, r.pool()), "falta", "Al cerrar la temporada", idx = i)
                        }
                    }
                    else -> {
                        val lista = cfg.getMilestonesForFormat(f)
                        np = paginas(lista.size, 6); pag = pedida.coerceIn(0, np - 1)
                        val hechos = ServiceLocator.missionRepository.getClaimedMilestones(player.uuid)
                        tarjetas = lista.withIndex().drop(pag * 6).take(6).map { (i, m) ->
                            val actual = valorHito(stats, m.type)
                            val unidad = unidadHito(m.type, m.requirement)
                            val partes = listOf("${Fm.num(m.requirement)} $unidad") + partesDe(m.commands, m.lore)
                            val item = Fm.id(m.displayItem, "minecraft:emerald")
                            val nombre = Fm.texto(m.displayName, 400)
                            when {
                                m.id in hechos -> Tarjeta(item, nombre, partes, "hecho", "Reclamado", idx = i)
                                season != null && actual >= m.requirement -> Tarjeta(item, nombre, partes, "buzon", "Disponible en buzón", idx = i)
                                else -> Tarjeta(item, nombre, partes, "falta",
                                    "Faltan ${Fm.num(m.requirement - actual)} ${unidadHito(m.type, m.requirement - actual)}", idx = i)
                            }
                        }
                    }
                }
                luego(player, n) {
                    val fm = Fm(player)
                    fm.set("sc_rk_fmt", clave(f))
                    fm.set("sc_rk_p_tipo", tipo)
                    fm.set("sc_rk_p_fmt", clave(f))
                    fm.set("sc_rk_p_fmtn", f.displayName)
                    fm.set("sc_rk_p_vacio", tarjetas.isEmpty())
                    for (k in 0 until 6) {
                        val c = "sc_rk_p${k}_"
                        val t = tarjetas.getOrNull(k)
                        fm.set(c + "hay", t != null)
                        if (t == null) continue
                        // 2.1.8 · Felix 19-10 (NORMAS rules 12 and 15): nothing cut with «…»; a long name takes the second
                        // line when the card has no first-time line; whatever does not fit opens the sheet (whole card)
                        val (n1, n2) = if (t.vez == "no") Fm.dosLineas(t.nombre, 124) else Fm.corta(t.nombre, 124) to ""
                        val (l1, l2) = dosLineasPartes(t.partes, 154)
                        fm.set(c + "item", t.item); fm.set(c + "nombre", n1); fm.set(c + "nombre2", n2.ifEmpty { "-" })
                        fm.set(c + "c1", l1); fm.set(c + "c2", l2)
                        fm.set(c + "st", t.st); fm.set(c + "estado", t.estado)
                        fm.set(c + "vez", t.vez) // primera | repetida | no (only 2.1.6+ sends it: older jars show the card as before)
                        fm.set(c + "i", t.idx.toString())
                    }
                    paginador(fm, "sc_rk_p", pag, np)
                    fm.abrir("sc_ranked_premios")
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[RankedMenu] rewards load failed: ${e.message}", e)
                luego(player, n) { Fm(player).aviso(false, "No se han podido cargar los premios.", "sc_ranked") }
            }
        }
    }

    /** Rewards of a season/milestone entry from its commands (live truth); its hand-written lore only if none parse.
     *  2.1.11: a season entry's `pickOne` pool goes first as «1 Pokémon variocolor de 7» (the sheet lists each one). */
    private fun partesDe(cmds: List<String>, lore: List<String>, pool: List<String> = emptyList()): List<String> {
        val p = listOfNotNull(resumenPool(pool)) + PremioRk.de(cmds).map { it.corto() }
        if (p.isNotEmpty()) return p
        return resumenLore(lore).split(" · ").filter { it.isNotBlank() }.ifEmpty { listOf("Sin premio") }
    }

    /** «1 Pokémon variocolor de 7» / «1 Pokémon de 7» / «1 premio de 7» for a `pickOne` pool; null when empty. */
    private fun resumenPool(pool: List<String>): String? {
        if (pool.isEmpty()) return null
        val ps = PremioRk.de(pool)
        val n = pool.size
        return when {
            ps.size == n && ps.all { it.poke } ->
                if (ps.all { it.nbt.contains("\"shiny\"") }) "1 Pokémon variocolor de $n" else "1 Pokémon de $n"
            else -> "1 premio de $n"
        }
    }

    private class CasillaRk(val p: PremioRk, val tag: String, val tc: String)

    /**
     * 2.1.8 · `/ranked menu ver <rango|temporada|hitos> <formato> <índice> [pág]`: everything one card gives, each reward
     * with its real item or 3D Pokémon (sc_ficha, familias/ficha.js), whatever the player's progress. Rank cards with a
     * first-time prize show both lists with the exact amounts («Primera vez» / «Al repetir»). Looked up again in the
     * live config by type, format and index. Read only: it gives nothing and spends nothing.
     */
    private fun ver(player: ServerPlayerEntity, tipoPedido: String, f: BattleFormat, idx: Int, pedida: Int) {
        val tipo = if (tipoPedido in listOf("rango", "temporada", "hitos")) tipoPedido else "rango"
        val n = navegar(player.uuid)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            PremioRk.precargarSuspendido() // 2.3.20 · suspends on the one catalogue load (no IO thread held)
            try {
                val cfg = ServiceLocator.config.rewards
                val todo = mutableListOf<CasillaRk>()
                val nombre: String
                val pie: String
                when (tipo) {
                    "rango" -> {
                        val t = RankTier.entries.getOrNull(idx)
                        if (t == null) { luego(player, n) { Fm(player).aviso(false, "Ese rango ya no existe.", "sc_ranked") }; return@launch }
                        nombre = Fm.texto(t.displayName, 200)
                        val cmds = cfg.rankRewards[t.name]?.commands.orEmpty()
                        val uv = unaVez(cmds)
                        if (uv == null) {
                            PremioRk.de(cmds).forEach { todo += CasillaRk(it, "Incluido", "v") }
                            pie = if (cmds.isEmpty()) "Este rango no da premio" else "Al llegar a ${Fm.num(t.minElo)} ELO, va a tu buzón"
                        } else {
                            val hechas = cobradas(player.uuid)
                            val ya = hechas != null && uv.clave in hechas
                            PremioRk.de(uv.primera).forEach { todo += CasillaRk(it, "Primera vez", if (ya) "s" else "v") }
                            PremioRk.de(uv.despues).forEach { todo += CasillaRk(it, "Al repetir", if (ya) "v" else "s") }
                            PremioRk.de(uv.resto).forEach { todo += CasillaRk(it, "Siempre", "v") }
                            pie = when {
                                hechas == null -> "La primera vez por cuenta da «Primera vez»; luego «Al repetir»"
                                ya -> "Ya lo cobraste una vez: ahora te da «Al repetir»"
                                else -> "Es tu primera vez: te da lo de «Primera vez»"
                            }
                        }
                    }
                    "temporada" -> {
                        val r = cfg.getSeasonRewardsForFormat(f).getOrNull(idx)
                        if (r == null) { luego(player, n) { Fm(player).aviso(false, "Ese premio ya no existe.", "sc_ranked") }; return@launch }
                        nombre = Fm.texto(r.displayName, 200)
                        // 2.1.11 · pickOne: every possible prize with «1 de N» (drawn uniformly when the season closes)
                        val pool = r.pool()
                        PremioRk.de(pool).forEach { todo += CasillaRk(it, "1 de ${pool.size}", "v") }
                        PremioRk.de(r.commands).forEach { todo += CasillaRk(it, "Incluido", "v") }
                        pie = if (pool.isEmpty()) "Para el puesto #${r.rankRange} al cerrar la temporada"
                        else "Al cerrar la temporada te toca 1 de estos ${pool.size} al azar"
                    }
                    else -> {
                        val m = cfg.getMilestonesForFormat(f).getOrNull(idx)
                        if (m == null) { luego(player, n) { Fm(player).aviso(false, "Ese hito ya no existe.", "sc_ranked") }; return@launch }
                        nombre = Fm.texto(m.displayName, 200)
                        PremioRk.de(m.commands).forEach { todo += CasillaRk(it, "Incluido", "v") }
                        pie = "Con ${Fm.num(m.requirement)} ${unidadHito(m.type, m.requirement)} en ${f.displayName}, va a tu buzón"
                    }
                }
                val volverPag = idx / 6
                luego(player, n) {
                    val fm = Fm(player)
                    if (!PantallasVersion.ok(player.commandTags, "sc_ficha")) {
                        // old screen set: the whole list in chat (Fm.aviso keeps only 8 lines; nothing capped or paged)
                        (listOf("$nombre:") + todo.map { "${it.p.largo()} (${it.tag})" }).forEach {
                            player.sendMessage(net.minecraft.text.Text.literal(Fm.limpio(it)), false)
                        }
                        return@luego
                    }
                    val total = ((todo.size + 7) / 8).coerceAtLeast(1)
                    val pag = pedida.coerceIn(0, total - 1)
                    fm.set("sc_fi_titulo", "Premios Ranked")
                    fm.set("sc_fi_sub", Fm.corta("$nombre · lo que te da", 235))
                    fm.set("sc_fi_et", Fm.corta(nombre, 120))
                    fm.set("sc_fi_val", if (todo.size == 1) "1 premio" else "${todo.size} premios")
                    for (k in 0 until 8) {
                        val c = "sc_fi${k}_"
                        val x = todo.getOrNull(pag * 8 + k)
                        fm.set(c + "hay", x != null)
                        if (x == null) continue
                        val (a, b) = Fm.dosLineas(x.p.corto(), 116)
                        fm.set(c + "key", x.p.item); fm.set(c + "nbt", x.p.nbt.ifEmpty { "[]" }); fm.set(c + "poke", x.p.poke)
                        fm.set(c + "n1", a); fm.set(c + "n2", b.ifEmpty { "-" }); fm.set(c + "nom", x.p.largo())
                        fm.set(c + "tag", x.tag); fm.set(c + "tc", x.tc)
                        fm.set(c + "meta", MetaPremio.de(x.p.item, x.p.nbt, x.p.largo()))
                    }
                    fm.set("sc_fi_vacio", todo.isEmpty())
                    fm.set("sc_fi_pie", Fm.corta(Fm.limpio(pie), 312))
                    fm.set("sc_fi_volver", "-")
                    fm.set("sc_fi_vcmd", "/ranked menu premios $tipo ${clave(f)} $volverPag")
                    fm.set("sc_fi_cmd", "/ranked menu ver $tipo ${clave(f)} $idx")
                    fm.set("sc_fi_ant", (pag - 1).coerceAtLeast(0).toString())
                    fm.set("sc_fi_sig", (pag + 1).coerceAtMost(total - 1).toString())
                    fm.set("sc_fi_antok", pag > 0)
                    fm.set("sc_fi_sigok", pag < total - 1)
                    fm.set("sc_fi_pagtxt", "${pag + 1}/$total")
                    fm.set("sc_fi_varias", total > 1)
                    fm.abrir("sc_ficha")
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[RankedMenu] reward sheet failed: ${e.message}", e)
                luego(player, n) { Fm(player).aviso(false, "No se ha podido abrir el premio.", "sc_ranked_premios") }
            }
        }
    }

    internal fun valorHito(stats: FormatStats?, t: MilestoneType): Int = when (t) {
        MilestoneType.MATCHES -> stats?.matches ?: 0
        MilestoneType.WINS -> stats?.wins ?: 0
        MilestoneType.ELO -> {
            val cur = stats?.elo ?: FormatStats.DEFAULT_ELO
            if (ServiceLocator.config.rewards.rankRewardsUseHighestElo) maxOf(cur, stats?.highestElo ?: FormatStats.DEFAULT_ELO) else cur
        }
    }

    internal fun unidadHito(t: MilestoneType, n: Int) = when (t) {
        MilestoneType.WINS -> if (n == 1) "victoria" else "victorias"
        MilestoneType.MATCHES -> if (n == 1) "combate" else "combates"
        MilestoneType.ELO -> "ELO"
    }

    /** "• 1250 SCC" / "Recompensa: 32 Caramelos Raros" lines of a reward's lore, joined with " · ". */
    private fun resumenLore(lore: List<String>): String = lore.map { Fm.texto(it, 400) }.mapNotNull { l ->
        when {
            l.startsWith("•") -> l.removePrefix("•").trim()
            l.contains("Recompensa:", true) && !l.endsWith(":") -> l.substringAfter(":").trim()
            else -> null
        }
    }.filter { it.isNotBlank() }.joinToString(" · ")

    /**
     * 2.1.8 · Every reward of a list of commands as real items (PremioRk), what this player gets NOW: with a «scdk
     * unavez» entry, its first list until the account collected it once and its later list after; the other commands of
     * the list (e.g. the exclusive cosmetic of the legendary ranks) always run. 2.1.7 and older said «Premio especial»
     * for any list with more than the «scdk unavez» line.
     */
    internal fun premiosAhora(cmds: List<String>, hechas: Set<String>? = null): List<PremioRk> {
        val uv = unaVez(cmds) ?: return PremioRk.de(cmds)
        val usa = if (hechas != null && uv.clave in hechas) uv.despues else uv.primera
        return PremioRk.de(usa) + PremioRk.de(uv.resto)
    }

    /** What a list of reward commands gives, in words («50.000 ₽ · 3 llaves Evento»). */
    fun resumenComandos(cmds: List<String>, hechas: Set<String>? = null): String {
        val p = premiosAhora(cmds, hechas)
        if (p.isEmpty()) return if (unaVez(cmds) != null) "Sin premio al repetirlo" else "Sin premio"
        return p.joinToString(" · ") { it.corto() }
    }

    /**
     * Parts split into two lines of at most [max] units, never cut in the middle of a reward (NORMAS rule 15). If they
     * do not fit, the second line ends with «y N más (pulsa)»: the card opens the sheet with all of them.
     */
    private fun dosLineasPartes(partes: List<String>, max: Int, resto: String = "pulsa"): Pair<String, String> {
        val sep = " · "
        fun cabe(l: List<String>, extra: String = "") = Fm.ancho(l.joinToString(sep) + extra) <= max
        val l1 = mutableListOf<String>()
        var i = 0
        while (i < partes.size && cabe(l1 + partes[i])) { l1 += partes[i]; i++ }
        if (l1.isEmpty() && partes.isNotEmpty()) { l1 += Fm.corta(partes[0], max); i = 1 }
        val quedan = partes.drop(i)
        if (quedan.isEmpty()) return l1.joinToString(sep) to ""
        if (cabe(quedan)) return l1.joinToString(sep) to quedan.joinToString(sep)
        val l2 = mutableListOf<String>()
        var j = 0
        while (j < quedan.size && cabe(l2 + quedan[j], "$sep y ${quedan.size - j - 1} más ($resto)")) { l2 += quedan[j]; j++ }
        val mas = "y ${quedan.size - j} más ($resto)"
        return l1.joinToString(sep) to (if (l2.isEmpty()) mas else l2.joinToString(sep) + sep + mas)
    }

    // ================================================================ first time per account (rework row 42)

    /**
     * A rank entry of rewards.yaml after ranked_rework.py: «scdk unavez {player} ranked_<tier> <first> || <later>».
     * 2.1.8: the entry may come with other commands in the same list ([resto], always run).
     * 2.3.14: one parser, shared with the Buzón ticket text ([BilletePremio.unaVez]).
     */
    internal fun unaVez(cmds: List<String>): BilletePremio.UnaVez? = BilletePremio.unaVez(cmds)

    /** SCDiariasKits' first-time table on the same MariaDB («database.table»); -Dcobbleranked.primeraVez overrides it. */
    private val TABLA_PRIMERA_VEZ = System.getProperty("cobbleranked.primeraVez", "sccoins.scdk_primera_vez")
        .takeIf { it.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)?")) } ?: "sccoins.scdk_primera_vez"
    @Volatile private var avisoPrimeraVez = false

    /** «ranked_*» keys this account already collected once in the whole network; null when they cannot be read. */
    internal suspend fun cobradas(uuid: UUID): Set<String>? {
        val db = ServiceLocator.database as? com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase ?: return null
        return try {
            db.withConnection { con ->
                con.prepareStatement("SELECT clave FROM $TABLA_PRIMERA_VEZ WHERE uuid = ? AND clave LIKE 'ranked%'").use { ps ->
                    ps.setString(1, uuid.toString())
                    ps.executeQuery().use { rs -> buildSet { while (rs.next()) add(rs.getString(1).lowercase(Locale.ROOT)) } }
                }
            }
        } catch (e: Exception) {
            if (!avisoPrimeraVez) { avisoPrimeraVez = true; CobbleRankedMod.logger.warn("[RankedMenu] no se puede leer $TABLA_PRIMERA_VEZ: ${e.message}") }
            null
        }
    }

    /** Console dry run (nobody online needed): logs the rank cards of [nombre] as the screen would get them. */
    fun pruebaRangos(uuid: UUID, nombre: String) {
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            PremioRk.precargarSuspendido() // 2.3.20 · suspends on the one catalogue load (no IO thread held)
            val hechas = cobradas(uuid)
            CobbleRankedMod.logger.info("[RankedMenu prueba] $nombre: ya cobrados una vez = ${hechas ?: "no se pudo leer"}")
            for (t in RankTier.entries) {
                val cmds = ServiceLocator.config.rewards.rankRewards[t.name]?.commands.orEmpty()
                val uv = unaVez(cmds)
                val vez = when { uv == null || hechas == null -> "no"; uv.clave in hechas -> "repetida"; else -> "primera" }
                CobbleRankedMod.logger.info("[RankedMenu prueba]   ${t.displayName}: vez=$vez · ${if (cmds.isEmpty()) "sin premio" else resumenComandos(cmds, hechas)}")
            }
        }
    }

    private fun nombreLlave(k: String) = when (k) {
        "evento" -> "Evento"; "objetos_evolutivos" -> "Evolución"; "z" -> "Z"; "megapiedra" -> "Megapiedra"
        "temporada" -> "Temporada"; "legendarios" -> "Legendario"; "pokemon_shiny" -> "Shiny"
        "legendarios_shiny" -> "Leg. Shiny"; "muebles" -> "Peluches"
        else -> k.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    // ================================================================ mailbox

    internal sealed class Pendiente(val key: String) {
        class Fila(val reward: PendingReward) : Pendiente(reward.id)
        class Hito(val format: BattleFormat, val m: RankedMilestone) : Pendiente("milestone_${format.name}_${m.id}")
    }

    /** Same list as the chest mailbox (PendingRewardsGui): pending DB rows + milestones reached and not claimed. */
    internal suspend fun cargarPendientes(uuid: UUID, season: String?): List<Pendiente> {
        val out = mutableListOf<Pendiente>()
        ServiceLocator.rewardManager.getPendingRewards(uuid).forEach { out += Pendiente.Fila(it) }
        if (season != null) {
            val hechos = ServiceLocator.missionRepository.getClaimedMilestones(uuid)
            for (f in formatos()) {
                val ms = ServiceLocator.config.rewards.getMilestonesForFormat(f)
                if (ms.isEmpty()) continue
                val stats = ServiceLocator.formatStatsRepository.find(uuid, f, season)
                for (m in ms) if (m.id !in hechos && valorHito(stats, m.type) >= m.requirement) out += Pendiente.Hito(f, m)
            }
        }
        return out
    }

    private suspend fun contarPendientes(uuid: UUID, season: String?) = cargarPendientes(uuid, season).size

    private fun vale(): String = (1..10).map { "abcdefghjkmnpqrstuvwxyz23456789"[azar.nextInt(31)] }.joinToString("")

    /**
     * [resultado] (2.3.29, Codex cierre 26): the answer of a claim that already ran. Its destination is decided when
     * it is published: over the reloaded Buzón when the player is still on that step and free; in the chat, once,
     * when a match (step or battle) holds the player, a newer step took over, or the reload failed.
     */
    private fun buzon(player: ServerPlayerEntity, pedida: Int, despues: ((Fm) -> Unit)? = null, desde: Long? = null, resultado: Pair<Boolean, List<String>>? = null) {
        // 2.3.30 · a claim's answer keeps the step taken at its click ([desde]): a later screen is never covered
        if (resultado != null && desde != null) return buzonConResultado(player, desde, resultado)
        val n = navegar(player.uuid)
        if (resultado != null) return buzonConResultado(player, n, resultado)
        buzonCargar(player, n, pedida, despues)
    }

    private fun buzonConResultado(player: ServerPlayerEntity, n: Long, resultado: Pair<Boolean, List<String>>) {
        if (player.isRemoved) return
        if (enPartida(player.uuid) || !vigente(player.uuid, n)) return avisoEnChat(player, resultado.first, resultado.second)
        buzonCargar(player, n, 0, { fm -> fm.aviso(resultado.first, resultado.second, "sc_ranked_buzon") }) {
            avisoEnChat(player, resultado.first, resultado.second)
        }
    }

    private fun buzonCargar(player: ServerPlayerEntity, n: Long, pedida: Int, despues: ((Fm) -> Unit)?, sinPantalla: (() -> Unit)? = null) {
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            PremioRk.precargarSuspendido() // 2.3.20 · suspends on the one catalogue load (no IO thread held)
            val lista = try { cargarPendientes(player.uuid, temporadaActual()) } catch (e: Exception) {
                CobbleRankedMod.logger.error("[RankedMenu] mailbox load failed: ${e.message}", e); null
            }
            val hechas = cobradas(player.uuid)
            ServiceLocator.server?.execute {
                if (player.isRemoved) return@execute
                if (sinPantalla != null && (!vigente(player.uuid, n) || enPartida(player.uuid) || lista == null)) return@execute sinPantalla()
                if (!vigente(player.uuid, n)) return@execute
                val fm = Fm(player)
                if (lista == null) return@execute fm.aviso(false, "No se ha podido abrir el buzón. Prueba otra vez.", "sc_ranked")
                val np = paginas(lista.size, 3)
                val pag = pedida.coerceIn(0, np - 1)
                val mapa = HashMap<String, String>()
                fm.set("sc_rk_b_total", lista.size.toString())
                fm.set("sc_rk_b_vacio", lista.isEmpty())
                for (k in 0 until 3) {
                    val c = "sc_rk_b${k}_"
                    val p = lista.getOrNull(pag * 3 + k)
                    fm.set(c + "hay", p != null)
                    if (p == null) continue
                    val v = vale()
                    mapa[v] = p.key
                    val (titulo, origen, contenido, item) = describe(p, hechas)
                    fm.set(c + "tok", v); fm.set(c + "titulo", Fm.texto(titulo, 250, true)); fm.set(c + "origen", Fm.texto(origen, 104))
                    // 2.1.8 · two lines, never cut mid-reward (Felix 19-10); anything left over is on the icon's hover
                    val partes = contenido.split(" · ").map { Fm.corta(Fm.limpio(it), 340) }.filter { it.isNotBlank() }
                    val (l1, l2) = dosLineasPartes(partes, 350, "pasa el ratón")
                    fm.set(c + "cont", l1); fm.set(c + "cont2", l2.ifEmpty { "-" }); fm.set(c + "item", item)
                    fm.set(c + "tip", Fm.limpio(partes.joinToString(" · ")))
                }
                vales[player.uuid] = mapa
                val todo = vale()
                valeTodo[player.uuid] = todo
                fm.set("sc_rk_b_tok", todo)
                paginador(fm, "sc_rk_b", pag, np)
                if (despues != null) despues(fm) else fm.abrir("sc_ranked_buzon")
            }
        }
    }

    internal data class Desc(val titulo: String, val origen: String, val contenido: String, val item: String)

    internal fun describe(p: Pendiente, hechas: Set<String>? = null): Desc = when (p) {
        is Pendiente.Hito -> Desc(p.m.displayName, "${p.format.displayName} · ${Fm.num(p.m.requirement)} ${unidadHito(p.m.type, p.m.requirement)}",
            partesDe(p.m.commands, p.m.lore).joinToString(" · "), Fm.id(p.m.displayItem, "minecraft:emerald"))
        is Pendiente.Fila -> {
            val r = p.reward
            when {
                r.id.startsWith("rank_") -> {
                    val nombre = BilletePremio.claveRango(r) ?: ""
                    val tier = RankTier.entries.firstOrNull { it.name.equals(nombre, true) }
                    Desc("Rango ${tier?.displayName ?: nombre}", "${temporada(r.seasonName)} · rango", resumenComandos(r.commands, hechas),
                        tier?.let { bola(it) } ?: "cobblemon:poke_ball")
                }
                r.id.startsWith("season_") -> {
                    val sin = r.id.removePrefix("season_")
                    val f = sin.substringBefore("_")
                    val resto = sin.substringAfter("_")
                    val bracket = resto.substringBefore("_${r.seasonName}_").ifEmpty { resto.substringBeforeLast("_") }
                    val cfg = ServiceLocator.config.rewards.seasonRewards[f]?.find { it.id == bracket }
                    Desc(cfg?.displayName ?: "Premio de temporada", "${temporada(r.seasonName)} · #${cfg?.rankRange ?: "?"}",
                        resumenComandos(r.commands),
                        Fm.id(cfg?.displayItem, "minecraft:nether_star"))
                }
                com.gashi.cobbleranked.feature.reward.EntregaPremios.esSobrante(r.id) ->
                    Desc("Objetos guardados", "No cabían en tu inventario", resumenComandos(r.commands), "minecraft:chest")
                r.id.startsWith(com.gashi.cobbleranked.feature.reward.EntregaPremios.PREFIJO_APLAZADO) ->
                    Desc("Premio pendiente", "No pudiste recibirlo en su momento", resumenComandos(r.commands), "minecraft:chest")
                else -> Desc("Premio ${r.rewardType}", temporada(r.seasonName), resumenComandos(r.commands), "minecraft:chest")
            }
        }
    }

    /** Claims one reward; [fallos] counts deliveries whose commands did not all run (reported on the server thread,
     *  before any later server-thread task, so the result window reads it after every delivery). */
    private suspend fun reclamarUno(player: ServerPlayerEntity, p: Pendiente, fallos: java.util.concurrent.atomic.AtomicInteger): Boolean {
        val entrega: (Boolean) -> Unit = { ok -> if (!ok) fallos.incrementAndGet() }
        return when (p) {
            is Pendiente.Fila -> ServiceLocator.rewardManager.claimReward(player, p.reward.id, avisar = false, alEntregar = entrega)
            is Pendiente.Hito -> ServiceLocator.rewardManager.claimMilestone(player, p.format, p.m.id, avisar = false, alEntregar = entrega)
        }
    }
    private const val FALLO_ENTREGA = "Parte del premio no se ha podido entregar: avisa al staff."
    private const val SOLO_EN_PAGO = "Los premios de ranked se cobran en Kanto o Kalos."

    /** A real prize row on a server that may not pay it (Pruebas): still pending, only refused here. */
    // 2.3.19: milestones too (claimed_milestones is shared with production)
    private fun bloqueadaAqui(p: Pendiente): Boolean {
        // 2.4.27 · a stored overflow row is paid on the scope that stored it, payout server or not
        if (p is Pendiente.Fila && com.gashi.cobbleranked.feature.reward.EntregaPremios.esSobrante(p.reward.id))
            return !com.gashi.cobbleranked.feature.reward.EntregaPremios.cobrableAqui(p.reward.id)
        return !com.gashi.cobbleranked.feature.battle.WinTradeGuard.esServidorDePago() &&
            (p is Pendiente.Hito || (p is Pendiente.Fila && !p.reward.id.startsWith(com.gashi.cobbleranked.feature.reward.BilletePremio.PREFIJO_PRUEBA)))
    }

    /** One reward: the voucher names it, the server re-reads the player's own pending list and claims atomically. */
    private fun reclamar(player: ServerPlayerEntity, vale: String?) {
        if (vale == null) return buzon(player, 0)
        val key = vales[player.uuid]?.get(vale) ?: return buzon(player, 0)
        vales.computeIfPresent(player.uuid) { _, m -> m - vale } // one use
        var n0 = 0L // 2.3.30 · the click is the step its answer belongs to (Codex cierre 27)
        reclamarClave(player, key, { n0 = navegar(player.uuid) }) { ok, lineas ->
            // 2.3.29 · one result, its destination decided when published (Codex cierre 26)
            buzon(player, 0, desde = n0, resultado = ok to lineas)
        }
    }

    /**
     * 2.4.46 · The one claim path of a single reward (FancyMenu Buzón and the x3 Premios screen): re-reads the player's
     * own pending list, claims [key] atomically and hands the result lines to [fin] on the server thread (player still
     * online). [antes] runs once the claim is accepted (not while another claim of this player is running). Returns
     * false when another claim of this player is still running (nothing done, [fin] not called).
     */
    internal fun reclamarClave(player: ServerPlayerEntity, key: String, antes: () -> Unit = {}, fin: (Boolean, List<String>) -> Unit): Boolean {
        if (!reclamando.add(player.uuid)) return false
        antes()
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            PremioRk.precargarSuspendido() // 2.3.20 · suspends on the one catalogue load (no IO thread held)
            var ok = false
            var error = false
            var bloqueada = false
            var titulo = ""
            val fallos = java.util.concurrent.atomic.AtomicInteger()
            try {
                val p = cargarPendientes(player.uuid, temporadaActual()).firstOrNull { it.key == key }
                if (p != null && bloqueadaAqui(p)) bloqueada = true
                else if (p != null) {
                    titulo = describe(p).titulo
                    ok = reclamarUno(player, p, fallos)
                }
            } catch (e: Exception) {
                error = true
                CobbleRankedMod.logger.error("[RankedMenu] claim $key failed: ${e.message}", e)
            } finally {
                reclamando.remove(player.uuid)
            }
            ServiceLocator.server?.execute {
                if (player.isRemoved) return@execute
                if (ok) SoundUtil.playRewardClaim(player) else SoundUtil.playError(player)
                val r = when {
                    ok && fallos.get() > 0 -> false to listOf("Premio reclamado: $titulo", FALLO_ENTREGA)
                    ok -> true to listOf("Premio reclamado:", titulo)
                    bloqueada -> false to listOf(SOLO_EN_PAGO)
                    error -> false to listOf("No se ha podido reclamar ahora. Prueba otra vez.")
                    else -> false to listOf("Ese premio ya no está pendiente.")
                }
                fin(r.first, r.second)
            }
        }
        return true
    }

    /** Every pending reward, across all pages (same as the chest's «Reclamar todo»). */
    private fun reclamarTodo(player: ServerPlayerEntity, vale: String?) {
        if (vale == null || valeTodo.remove(player.uuid, vale).not()) return buzon(player, 0)
        if (!reclamando.add(player.uuid)) return
        val n0 = navegar(player.uuid) // 2.3.30 · the click is the step its answer belongs to (Codex cierre 27)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            PremioRk.precargarSuspendido() // 2.3.20 · suspends on the one catalogue load (no IO thread held)
            var hechos = 0
            var error = false
            var total = 0
            var bloqueadas = 0
            val fallos = java.util.concurrent.atomic.AtomicInteger()
            try {
                val todas = cargarPendientes(player.uuid, temporadaActual())
                val lista = todas.filterNot { bloqueadaAqui(it) }
                bloqueadas = todas.size - lista.size
                total = lista.size
                for (p in lista) if (try { reclamarUno(player, p, fallos) } catch (e: Exception) {
                        CobbleRankedMod.logger.error("[RankedMenu] bulk claim ${p.key} failed: ${e.message}", e); false
                    }) hechos++
            } catch (e: Exception) {
                error = true
                CobbleRankedMod.logger.error("[RankedMenu] bulk claim failed: ${e.message}", e)
            } finally {
                reclamando.remove(player.uuid)
            }
            ServiceLocator.server?.execute {
                if (player.isRemoved) return@execute
                if (hechos > 0) SoundUtil.playRewardClaim(player) else SoundUtil.playError(player)
                // 2.3.29 · one result, its destination decided when published (Codex cierre 26)
                buzon(player, 0, desde = n0, resultado = when {
                    hechos > 0 -> (fallos.get() == 0 && hechos == total) to (listOf(if (hechos == 1) "Has reclamado 1 premio." else "Has reclamado $hechos premios.") +
                        (if (hechos < total) listOf("${total - hechos} no se han podido reclamar.") else emptyList()) +
                        (if (fallos.get() > 0) listOf(FALLO_ENTREGA) else emptyList()) +
                        (if (bloqueadas > 0) listOf(SOLO_EN_PAGO) else emptyList()))
                    error || total > 0 -> false to listOf("No se han podido reclamar los premios ahora. Prueba otra vez.")
                    bloqueadas > 0 -> false to listOf(SOLO_EN_PAGO)
                    else -> false to listOf("No había premios por reclamar.")
                })
            }
        }
    }

    // ================================================================ blacklist

    private class Prohibido(val tipo: String, val item: String, val nbt: String, val clave: String?, val nombre: String, val estado: String)

    private val ETIQUETAS = mapOf("legendary" to "Legendarios", "mythical" to "Singulares", "ultra_beast" to "Ultraentes",
        "paradox" to "Paradoja", "restricted" to "Restringidos", "sub_legendary" to "Sublegendarios")

    /** Config move/ability name → the id part of its Cobblemon translation key (letters and digits only). */
    private fun idLimpio(s: String) = s.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }

    /**
     * Resolves a blacklist entry to its species and, when the entry names one, its form.
     * "Deoxys" → (Deoxys, null); "DeoxysAttack", "Deoxys-Attack", "Zamazenta-crowned" → (species, that form).
     * Entries whose form is not a known form name keep the raw form text, so the card still says which form.
     */
    private class EntradaPoke(val sp: Species, val forma: com.cobblemon.mod.common.pokemon.FormData?, val resto: String)

    private fun especieYForma(entrada: String): EntradaPoke? {
        especie(entrada)?.let { return EntradaPoke(it, null, "") }
        val clave = entrada.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
        val todas = try { PokemonSpecies.species } catch (_: Throwable) { return null }
        val sp = todas.filter { s -> clave.startsWith(s.name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")) }
            .maxByOrNull { it.name.length } ?: return null
        val resto = clave.removePrefix(sp.name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), ""))
        if (resto.isEmpty()) return EntradaPoke(sp, null, "")
        val forma = sp.forms.firstOrNull { it.name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "") == resto }
            ?: sp.forms.firstOrNull { f -> f.aspects.any { it.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "") == resto } }
            ?: sp.forms.firstOrNull { resto.startsWith(it.name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")) }
            ?: if (resto in FORMAS_BASE) sp.standardForm else null
        return EntradaPoke(sp, forma, if (forma == null) resto else "")
    }

    private val FORMAS_BASE = setOf("normal", "standard", "default", "base", "incarnate", "altered", "ordinary", "land", "avaricious", "hero")

    /** Spanish name of a form, per species when the official name differs (Landorus Normal = Avatar). */
    private fun nombreForma(sp: Species, forma: String): String {
        val s = sp.name.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
        val f = forma.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
        FORMAS_ES["$s/$f"]?.let { return it }
        FORMAS_ES["*/$f"]?.let { return it }
        return forma.replace('-', ' ').replaceFirstChar { it.uppercase() }
    }

    private val FORMAS_ES = mapOf(
        "landorus/normal" to "Avatar", "tornadus/normal" to "Avatar", "thundurus/normal" to "Avatar", "enamorus/normal" to "Avatar",
        "*/therian" to "Tótem", "*/attack" to "Ataque", "*/defense" to "Defensa", "*/speed" to "Velocidad",
        "*/white" to "Blanco", "*/black" to "Negro", "zacian/crowned" to "Espada Suprema", "zamazenta/crowned" to "Escudo Supremo",
        "*/ice" to "Jinete Glacial", "*/shadow" to "Jinete Espectral", "*/duskmane" to "Melena Crepuscular", "*/duskfusion" to "Melena Crepuscular",
        "*/dawnfusion" to "Alas del Alba", "*/icerider" to "Jinete Glacial", "*/shadowrider" to "Jinete Espectral",
        "*/dawnwings" to "Alas del Alba", "*/ultra" to "Ultra", "*/origin" to "Origen", "*/bloodmoon" to "Luna Carmesí",
        "*/normal" to "Normal", "*/primal" to "Primigenia", "*/eternamax" to "Dinamax Infinito",
    )

    private fun etiqueta(l: String) = ETIQUETAS[l.lowercase(Locale.ROOT)] ?: l.replace('_', ' ').replaceFirstChar { it.uppercase() }

    private fun objeto(id: String, estado: String = "Prohibido"): Prohibido {
        if (id.startsWith("#")) return Prohibido("item", "minecraft:name_tag", "", null, "Grupo ${Fm.texto(id.removePrefix("#").substringAfter(':'), 80)}", estado)
        val ident = Identifier.tryParse(if (':' in id) id else "cobblemon:$id")
        val item = ident?.let { Registries.ITEM.getOrEmpty(it).orElse(null) }
        return if (item == null) Prohibido("item", "minecraft:barrier", "", null, Fm.texto(id.substringAfter(':'), 96), estado)
        else Prohibido("item", ident.toString(), "", item.translationKey, "", estado)
    }

    private fun negra(player: ServerPlayerEntity, catPedida: String, f: BattleFormat, pedida: Int) {
        val cats = listOf("pokemon", "movimientos", "objetos", "habilidades", "consumibles")
        val cat = if (catPedida in cats) catPedida else "pokemon"
        formatoElegido[player.uuid] = f
        navegar(player.uuid)
        val bl = TeamValidator.getBlacklist(f)
        val lista = mutableListOf<Prohibido>()
        val titulo: String
        when (cat) {
            "pokemon" -> {
                bl.labelLimits.forEach { (l, max) -> lista += Prohibido("item", "minecraft:nether_star", "", null, etiqueta(l), "Máximo $max") }
                bl.labels.forEach { l -> lista += Prohibido("item", "minecraft:barrier", "", null, etiqueta(l), "Prohibidos") }
                // 2.4.46: restricted species are a team limit (TeamValidator.validateRestrictedCount), not a ban.
                // Up to 2.4.45 they were listed as «Prohibido» and the limit itself was never shown (Season 5 doubles).
                val cfg = ServiceLocator.seasonManager?.currentPreset?.getFormat(f)
                val restringidos = if ((cfg?.restrictedCount ?: 0) > 0) cfg?.restrictedPokemon.orEmpty() else emptyList()
                if (restringidos.isNotEmpty())
                    lista += Prohibido("item", "minecraft:nether_star", "", null, "Restringidos por equipo", "Máximo ${cfg!!.restrictedCount}")
                val nombres = LinkedHashSet<String>()
                nombres.addAll(bl.pokemon)
                if (bl.labels.isNotEmpty()) try {
                    PokemonSpecies.species.filter { s -> s.labels.any { sl -> bl.labels.any { it.equals(sl, true) } } }.forEach { nombres.add(it.name) }
                } catch (_: Throwable) {}
                // A species or form already banned is not listed again as restricted (the ban wins in TeamValidator);
                // restricted cards go first, right after their limit card.
                fun claveDe(nombre: String, ef: EntradaPoke?) = ef?.let { "${it.sp.resourceIdentifier}/${it.forma?.name ?: it.resto}" } ?: nombre.lowercase()
                val prohibidas = nombres.map { it to especieYForma(it) }
                val especiesProhibidas = prohibidas.mapNotNull { (_, ef) -> ef?.takeIf { it.forma == null && it.resto.isEmpty() }?.sp?.resourceIdentifier }.toSet()
                val vistos = HashSet<String>()
                fun tarjetas(fuente: List<Pair<String, EntradaPoke?>>, estado: String) = fuente
                    .filter { (nombre, ef) -> vistos.add(claveDe(nombre, ef)) }
                    .sortedBy { it.second?.sp?.nationalPokedexNumber ?: 9999 }
                    .forEach { (nombre, ef) ->
                        lista += when {
                            ef == null -> Prohibido("item", "minecraft:barrier", "", null, Fm.texto(nombre, 96), estado)
                            ef.forma != null -> Prohibido("poke", "", modelo(ef.sp, ef.forma.aspects), claveEspecie(ef.sp), "",
                                Fm.texto("Forma ${nombreForma(ef.sp, ef.forma.name)}", 110))
                            ef.resto.isNotEmpty() -> Prohibido("poke", "", modelo(ef.sp), claveEspecie(ef.sp), "",
                                Fm.texto("Forma ${nombreForma(ef.sp, ef.resto)}", 110))
                            else -> Prohibido("poke", "", modelo(ef.sp), claveEspecie(ef.sp), "", estado)
                        }
                    }
                val clavesProhibidas = prohibidas.map { (n, ef) -> claveDe(n, ef) }.toSet()
                val limitadas = restringidos.map { it to especieYForma(it) }
                    .filter { (n, ef) -> ef?.sp?.resourceIdentifier !in especiesProhibidas && claveDe(n, ef) !in clavesProhibidas }
                tarjetas(limitadas, "Restringido")
                tarjetas(prohibidas, "Prohibido")
                titulo = if (limitadas.isNotEmpty()) "Pokémon prohibidos y restringidos" else "Pokémon prohibidos"
            }
            "movimientos" -> {
                titulo = "Movimientos prohibidos"
                bl.moves.sorted().forEach { lista += Prohibido("item", "minecraft:book", "", "cobblemon.move.${idLimpio(it)}", "", "Prohibido") }
            }
            "objetos" -> {
                // 2.4.46: format switches (gimmicks off, item clause) were enforced but never shown.
                val cfg = ServiceLocator.seasonManager?.currentPreset?.getFormat(f)
                val clausula = cfg?.itemClause
                // The queue validates the whole party (up to 6), not teamSize: show any limit below 6.
                val conClausula = clausula != null && clausula in 1 until 6
                titulo = if (conClausula) "Objetos prohibidos y límites" else "Objetos prohibidos"
                if (cfg != null) {
                    if (conClausula)
                        lista += Prohibido("item", "minecraft:bundle", "", null, "Mismo objeto en el equipo", "Máximo $clausula")
                    fun gimmick(apagado: Boolean, icono: String, nombre: String) {
                        if (apagado) lista += objeto(icono).let { Prohibido("item", it.item, "", null, nombre, "Prohibido") }
                    }
                    gimmick(!cfg.megaEvolution, "genesisforms:key_stone", "Megaevolución")
                    gimmick(!cfg.zMoves, "genesisforms:z_ring", "Movimientos Z y cristales Z")
                    gimmick(!cfg.dynamax, "genesisforms:dynamax_band", "Dinamax")
                    gimmick(!cfg.terastallize, "genesisforms:tera_orb", "Teracristalización")
                }
                bl.heldItems.sorted().forEach { lista += objeto(it) }
            }
            "habilidades" -> {
                titulo = "Habilidades prohibidas"
                bl.abilities.sorted().forEach { lista += Prohibido("item", "minecraft:enchanted_book", "", "cobblemon.ability.${idLimpio(it)}", "", "Prohibida") }
            }
            else -> {
                titulo = "Consumibles prohibidos"
                // 2.4.46: exactly the items the queue refuses (BannedInventory, tags expanded to their items), not the
                // one or two sample ids of the config; Max Revive, battle items and PP restorers were never listed.
                val c = bl.consumables
                val entradas = bl.inventoryItems + com.gashi.cobbleranked.feature.queue.BannedInventory.healingEntries(c) +
                    com.gashi.cobbleranked.feature.queue.BannedInventory.statusEntries(c) +
                    com.gashi.cobbleranked.feature.queue.BannedInventory.revivalEntries(c) +
                    com.gashi.cobbleranked.feature.queue.BannedInventory.battleItemEntries(c)
                com.gashi.cobbleranked.feature.queue.BannedInventory.expandToItemIds(entradas).forEach { lista += objeto(it) }
            }
        }
        val fm = Fm(player)
        fm.set("sc_rk_fmt", clave(f))
        fm.set("sc_rk_n_cat", cat); fm.set("sc_rk_n_fmt", clave(f)); fm.set("sc_rk_n_fmtn", f.displayName); fm.set("sc_rk_n_tit", titulo)
        fm.set("sc_rk_n_vacio", lista.isEmpty())
        val np = paginas(lista.size, 6)
        val pag = pedida.coerceIn(0, np - 1)
        for (k in 0 until 6) {
            val c = "sc_rk_n${k}_"
            val e = lista.getOrNull(pag * 6 + k)
            fm.set(c + "hay", e != null)
            if (e == null) continue
            // 2.4.55 · the mod's fallback screen (kit ranked_v) draws one item and one name per row: a poke row names its
            // model item, and «clave» always holds this row's name (key or plain text) so a stale value never shows.
            // FancyMenu's screen draws poke rows with its own model item and reads «nombre» while loc=0: unchanged.
            fm.set(c + "tipo", e.tipo); fm.set(c + "item", if (e.tipo == "poke") "cobblemon:pokemon_model" else e.item); fm.set(c + "nbt", e.nbt)
            fm.set(c + "loc", e.clave != null)
            fm.set(c + "clave", e.clave ?: e.nombre)
            if (e.clave == null) fm.set(c + "nombre", e.nombre)
            fm.set(c + "estado", e.estado)
        }
        paginador(fm, "sc_rk_n", pag, np)
        fm.abrir("sc_ranked_lista_negra")
    }
}
