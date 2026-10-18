package com.gashi.cobbleranked.presentation.fancymenu

import com.cobblemon.mod.common.Cobblemon
import com.cobblemon.mod.common.api.pokemon.PokemonSpecies
import com.cobblemon.mod.common.pokemon.Pokemon
import com.cobblemon.mod.common.pokemon.Species
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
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

    private val formatoElegido = ConcurrentHashMap<UUID, BattleFormat>()
    /** Players on the queue screen: their search clock is refreshed every second. value = mode (competitivo|casual). */
    private val viendoCola = ConcurrentHashMap<UUID, String>()
    /** Navigation counter: a database reply that arrives after the player moved on is dropped. */
    private val nav = ConcurrentHashMap<UUID, AtomicLong>()
    /** Mailbox vouchers on screen: voucher → reward key, per player (rebuilt on every mailbox push). */
    private val vales = ConcurrentHashMap<UUID, Map<String, String>>()
    private val valeTodo = ConcurrentHashMap<UUID, String>()
    private val reclamando = ConcurrentHashMap.newKeySet<UUID>()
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

    private fun navegar(u: UUID): Long = nav.computeIfAbsent(u) { AtomicLong() }.incrementAndGet()
    private fun vigente(u: UUID, n: Long) = nav[u]?.get() == n

    /** On the server thread, for a player still online and still on the same navigation step. */
    private fun luego(player: ServerPlayerEntity, n: Long, f: () -> Unit) {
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
        // Screens that read the database: at most one request every 300 ms per player.
        if (sub in listOf("", "inicio", "top", "historial", "premios", "buzon")) {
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
            "top" -> top(player, formatoVisto(a.getOrNull(1), player), pagina(a, 2))
            "historial" -> historial(player, pagina(a, 1))
            "premios" -> premios(player, a.getOrNull(1) ?: "rango", formatoVisto(a.getOrNull(2), player), pagina(a, 3))
            "buzon" -> when (a.getOrNull(1)) {
                "reclamar" -> reclamar(player, args.getOrNull(2))
                "todo" -> reclamarTodo(player, args.getOrNull(2))
                else -> buzon(player, pagina(a, 1))
            }
            "cosmeticos" -> RankedExtra.cosmeticos(player, a, args)
            "misiones" -> RankedExtra.misiones(player, a, args)
            "negra" -> negra(player, a.getOrNull(1) ?: "pokemon", formatoVisto(a.getOrNull(2), player), pagina(a, 3))
            else -> inicio(player, null)
        }
    }

    private fun pagina(a: List<String>, i: Int) = a.getOrNull(i)?.toIntOrNull()?.coerceIn(0, 999) ?: 0
    private fun modo(s: String?) = if (s == "casual") "casual" else "competitivo"
    private fun formatos() = BattleFormat.enabledFormats().filter { !it.isRandomBattle }
    private fun formato(s: String): BattleFormat? = BattleFormat.fromName(s)?.takeIf { !it.isRandomBattle }
    private fun formatoVisto(s: String?, p: ServerPlayerEntity): BattleFormat = s?.let { formato(it) }?.takeIf { it in formatos() } ?: formatoDe(p)
    private fun formatoDe(p: ServerPlayerEntity): BattleFormat =
        formatoElegido[p.uuid]?.takeIf { it in formatos() } ?: formatos().firstOrNull() ?: BattleFormat.SINGLES
    private fun clave(f: BattleFormat) = f.name.lowercase(Locale.ROOT)
    private fun temporada(nombre: String?) = (nombre ?: "-").replace(Regex("^Season ", RegexOption.IGNORE_CASE), "Temporada ")
    private suspend fun temporadaActual(): String? =
        ServiceLocator.seasonManager?.currentSeason?.name ?: ServiceLocator.seasonRepository.findCurrent()?.name
    private fun reloj(desde: Instant): String {
        val s = Duration.between(desde, Instant.now()).seconds.coerceAtLeast(0)
        return "%02d:%02d".format(s / 60, s % 60)
    }
    private fun nombreDe(uuid: UUID?): String {
        if (uuid == null) return "-"
        val s = ServiceLocator.server ?: return "-"
        return s.playerManager.getPlayer(uuid)?.name?.string
            ?: s.userCache?.getByUuid(uuid)?.orElse(null)?.name ?: "-"
    }
    private fun paginas(total: Int, por: Int) = ((total + por - 1) / por).coerceAtLeast(1)
    private fun paginador(fm: Fm, p: String, pag: Int, n: Int) {
        fm.set("${p}_varias", n > 1)
        fm.set("${p}_pagtxt", "${pag + 1}/$n")
        fm.set("${p}_ant", ((pag - 1 + n) % n).toString())
        fm.set("${p}_sig", ((pag + 1) % n).toString())
    }
    private fun bola(tier: RankTier): String {
        val total = RankTier.entries.size.coerceAtLeast(1)
        val i = if (total <= BOLAS.size) tier.ordinal else ((tier.ordinal.toDouble() / (total - 1).coerceAtLeast(1)) * (BOLAS.size - 1)).toInt()
        return BOLAS[i.coerceIn(0, BOLAS.size - 1)]
    }
    private fun modelo(species: Species?, aspectos: Collection<String> = emptyList()): String {
        if (species == null) return "[]"
        val a = aspectos.filter { ASPECTO.matches(it) }.joinToString(",") { "\"$it\"" }
        return "[cobblemon:pokemon_item={species:\"${species.resourceIdentifier}\",aspects:[$a]}]"
    }
    private fun modelo(p: Pokemon) = modelo(p.species, p.aspects)
    private fun claveEspecie(species: Species?) =
        if (species == null) "-" else "${species.resourceIdentifier.namespace}.species.${species.resourceIdentifier.path}.name"
    private fun especie(nombre: String): Species? = try {
        PokemonSpecies.getByName(nombre.lowercase(Locale.ROOT).replace(" ", "").replace("-", ""))
            ?: PokemonSpecies.getByName(nombre.lowercase(Locale.ROOT))
    } catch (_: Throwable) { null }

    /** Timer bar width and tint (lime > 50 %, yellow > 25 %, red below). */
    private fun temporizador(fm: Fm, p: String, quedan: Int, total: Int, canal: Int) {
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
    private fun pasoActivo(player: ServerPlayerEntity): Boolean {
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
    private fun buscar(player: ServerPlayerEntity, modo: String, f: BattleFormat?) {
        val ranked = modo == "competitivo"
        if (!ranked && !ServiceLocator.permissionService.hasPermission(player, Permissions.Player.CASUAL_USE)) return cola(player, modo)
        if (f == null || !f.isEnabled() || f.isRandomBattle) {
            cola(player, modo, false)
            return Fm(player).aviso(false, "Ese formato no está disponible esta temporada.", volverCola(modo))
        }
        val qm = ServiceLocator.queueManager
        val entry = qm.getQueueEntry(player.uuid)
        if (entry != null) {
            if (entry.format == f && entry.isRanked == ranked) return salir(player, modo)
            cola(player, modo, false)
            return Fm(player).aviso(false, "Ya estás buscando partida en ${entry.format.displayName}. Sal de esa cola primero.", volverCola(modo))
        }
        if (ServiceLocator.battleCoordinator.isInMatch(player.uuid)) {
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
            } ?: return@launch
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
                    if (vigente(player.uuid, n)) cola(player, modo)
                    return@execute
                }
                SoundUtil.playError(player)
                if (!vigente(player.uuid, n)) return@execute // a match screen (or another menu) came first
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
                cola(player, modo, false)
                Fm(player).aviso(false, texto.split("\n"), volverCola(modo))
            }
        }
    }

    // ================================================================ match steps (opened by the GUIs themselves)

    /** True when this player gets the FancyMenu match screens instead of the chest ones. */
    fun usarPantallas(player: ServerPlayerEntity): Boolean = Fm.pantallasDePartida() && Fm.tieneFancyMenu(player)

    fun listo(player: ServerPlayerEntity, gui: MatchReadyGui, abrir: Boolean) {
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

    private fun top(player: ServerPlayerEntity, f: BattleFormat, pedida: Int) {
        if (!ServiceLocator.permissionService.hasPermission(player, Permissions.Player.USE)) return
        val n = navegar(player.uuid)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val sm = ServiceLocator.seasonManager
            val fuera = sm == null || sm.isOffSeason()
            val season = if (fuera) try { ServiceLocator.seasonRepository.findLastEnded()?.name } catch (_: Exception) { null } else temporadaActual()
            val filas = season?.let { try { ServiceLocator.formatStatsRepository.findTopByFormat(f, it, 16) } catch (_: Exception) { null } }
            luego(player, n) {
                val fm = Fm(player)
                fm.set("sc_rk_t_fmt", clave(f))
                val lista = filas.orEmpty()
                val yo = lista.indexOfFirst { it.uuid == player.uuid }
                fm.set("sc_rk_t_puesto", if (yo >= 0) (yo + 1).toString() else if (fuera && lista.isEmpty()) "Sin temporada" else "Fuera del top 16")
                fm.set("sc_rk_t_hay_nota", fuera && lista.isNotEmpty())
                if (fuera && lista.isNotEmpty()) fm.set("sc_rk_t_nota", Fm.texto("Final de la ${temporada(season)}", 260))
                fm.set("sc_rk_t_vacio", lista.isEmpty())
                if (lista.isEmpty()) {
                    fm.set("sc_rk_t_msg", if (filas == null) "Clasificación no disponible" else if (fuera) "Clasificación no disponible" else "Aún no hay nadie clasificado")
                    fm.set("sc_rk_t_msg2", if (fuera) "fuera de temporada" else "Juega combates competitivos para entrar")
                }
                val np = paginas(lista.size, 8)
                val pag = pedida.coerceIn(0, np - 1)
                for (k in 0 until 8) {
                    val c = "sc_rk_t${k}_"
                    val i = pag * 8 + k
                    val s = lista.getOrNull(i)
                    fm.set(c + "hay", s != null)
                    if (s == null) continue
                    val nombre = nombreDe(s.uuid)
                    fm.set(c + "med", when (i) { 0 -> "gold"; 1 -> "silver"; 2 -> "bronze"; else -> "normal" })
                    fm.set(c + "pos", (i + 1).toString())
                    fm.set(c + "nbt", Fm.cabeza(nombre))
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

    private class Tarjeta(val item: String, val nombre: String, val contenido: String, val st: String, val estado: String,
                          val vez: String = "no")

    private fun premios(player: ServerPlayerEntity, tipoPedido: String, f: BattleFormat, pedida: Int) {
        val tipo = if (tipoPedido in listOf("rango", "temporada", "hitos")) tipoPedido else "rango"
        formatoElegido[player.uuid] = f
        val n = navegar(player.uuid)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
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
                            val nombre = Fm.texto(t.displayName, 124)
                            val uv = unaVez(cmds)
                            val vez = when { uv == null || hechas == null -> "no"; uv.clave in hechas -> "repetida"; else -> "primera" }
                            val contenido = if (cmds.isEmpty()) "${Fm.num(t.minElo)} ELO · sin premio" else resumenComandos(cmds, hechas)
                            when {
                                reclamado -> Tarjeta(bola(t), nombre, contenido, "hecho", "Reclamado", vez)
                                id in pendientes -> Tarjeta(bola(t), nombre, contenido, "buzon", "Disponible en buzón", vez)
                                elo >= t.minElo -> Tarjeta(bola(t), nombre, contenido, "hecho", "Alcanzado", vez)
                                else -> Tarjeta(bola(t), nombre, contenido, "falta", "Llega a ${Fm.num(t.minElo)} ELO", vez)
                            }
                        }
                    }
                    "temporada" -> {
                        val lista = cfg.getSeasonRewardsForFormat(f)
                        np = paginas(lista.size, 6); pag = pedida.coerceIn(0, np - 1)
                        tarjetas = lista.drop(pag * 6).take(6).map { r ->
                            Tarjeta(Fm.id(r.displayItem, "minecraft:nether_star"), Fm.texto(r.displayName, 124),
                                "#${r.rankRange} · ${resumenLore(r.lore).ifBlank { resumenComandos(r.commands) }}", "falta", "Al cerrar la temporada")
                        }
                    }
                    else -> {
                        val lista = cfg.getMilestonesForFormat(f)
                        np = paginas(lista.size, 6); pag = pedida.coerceIn(0, np - 1)
                        val hechos = ServiceLocator.missionRepository.getClaimedMilestones(player.uuid)
                        tarjetas = lista.drop(pag * 6).take(6).map { m ->
                            val actual = valorHito(stats, m.type)
                            val unidad = unidadHito(m.type, m.requirement)
                            val contenido = "${Fm.num(m.requirement)} $unidad · ${resumenLore(m.lore).ifBlank { resumenComandos(m.commands) }}"
                            val item = Fm.id(m.displayItem, "minecraft:emerald")
                            when {
                                m.id in hechos -> Tarjeta(item, Fm.texto(m.displayName, 124), contenido, "hecho", "Reclamado")
                                season != null && actual >= m.requirement -> Tarjeta(item, Fm.texto(m.displayName, 124), contenido, "buzon", "Disponible en buzón")
                                else -> Tarjeta(item, Fm.texto(m.displayName, 124), contenido, "falta",
                                    "Faltan ${Fm.num(m.requirement - actual)} ${unidadHito(m.type, m.requirement - actual)}")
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
                        val (l1, l2) = Fm.dosLineas(Fm.texto(t.contenido, 600), 154)
                        fm.set(c + "item", t.item); fm.set(c + "nombre", t.nombre); fm.set(c + "c1", l1); fm.set(c + "c2", l2)
                        fm.set(c + "st", t.st); fm.set(c + "estado", t.estado)
                        fm.set(c + "vez", t.vez) // primera | repetida | no (only 2.1.6+ sends it: older jars show the card as before)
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

    private fun valorHito(stats: FormatStats?, t: MilestoneType): Int = when (t) {
        MilestoneType.MATCHES -> stats?.matches ?: 0
        MilestoneType.WINS -> stats?.wins ?: 0
        MilestoneType.ELO -> {
            val cur = stats?.elo ?: FormatStats.DEFAULT_ELO
            if (ServiceLocator.config.rewards.rankRewardsUseHighestElo) maxOf(cur, stats?.highestElo ?: FormatStats.DEFAULT_ELO) else cur
        }
    }

    private fun unidadHito(t: MilestoneType, n: Int) = when (t) {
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

    /** What a list of reward commands gives, in words (rank rewards have no description of their own). */
    fun resumenComandos(cmds: List<String>, hechas: Set<String>? = null): String {
        // 2.1.6 · «scdk unavez»: what this player gets now — the first list until the account collected it once
        unaVez(cmds)?.let { uv ->
            val usa = if (hechas != null && uv.clave in hechas) uv.despues else uv.primera
            return if (usa.isEmpty()) "Sin premio al repetirlo" else resumenComandos(usa)
        }
        val partes = cmds.mapNotNull { raw ->
            val c = raw.trim().removePrefix("/").split(Regex("\\s+"))
            val n = c.lastOrNull()?.toLongOrNull()
            val cmd = c.firstOrNull()?.substringAfter(':')?.lowercase(Locale.ROOT) ?: return@mapNotNull null
            when {
                cmd == "economy" && c.getOrNull(1) == "give" && n != null -> "${Fm.num(n)} ₽" // PokéDólares as ₽, like the rest of the PokéNav
                cmd == "admineconomy" && c.getOrNull(2) == "token" && n != null -> "${Fm.num(n)} tokens"
                cmd == "admineconomy" && c.getOrNull(2) == "scc" && n != null -> "${Fm.num(n)} SCC"
                cmd == "ruleta" && n != null -> if (n == 1L) "1 ruleta" else "${Fm.num(n)} ruletas"
                cmd == "crates" && c.getOrNull(1) == "key" && n != null -> {
                    val llave = c.getOrNull(4)?.removePrefix("llave_")?.let { nombreLlave(it) } ?: ""
                    "${Fm.num(n)} ${if (n == 1L) "llave" else "llaves"} $llave".trim()
                }
                cmd == "herreria" && c.getOrNull(1) == "givefragment" -> {
                    val cant = c.getOrNull(3)?.toLongOrNull() ?: n ?: 1
                    "${Fm.num(cant)} frag. ${c.getOrNull(2)?.removeSuffix("shard")?.replaceFirstChar { it.uppercase() } ?: ""}".trim()
                }
                cmd == "give" && c.size >= 3 -> {
                    val cant = c.getOrNull(3)?.toLongOrNull() ?: 1
                    val item = Identifier.tryParse(c[2])?.let { Registries.ITEM.get(it) }
                    val nombre = item?.name?.string?.takeIf { it.isNotBlank() } ?: c[2].substringAfter(':')
                    "${Fm.num(cant)} $nombre"
                }
                else -> null
            }
        }
        return partes.joinToString(" · ").ifBlank { "Premio especial" }
    }

    // ================================================================ first time per account (rework row 42)

    /** A rank entry of rewards.yaml after ranked_rework.py: «scdk unavez {player} ranked_<tier> <first> || <later>». */
    private class UnaVez(val clave: String, val primera: List<String>, val despues: List<String>)

    private fun unaVez(cmds: List<String>): UnaVez? {
        if (cmds.size != 1) return null
        val t = cmds[0].trim().removePrefix("/").split(Regex("\\s+"), limit = 5)
        if (t.size < 5 || !t[0].equals("scdk", true) || !t[1].equals("unavez", true)) return null
        val partes = t[4].split(Regex("\\s*\\|\\|\\s*"), limit = 2)
        fun lista(x: String?) = x?.split(Regex("\\s*;\\s*"))?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        return UnaVez(t[3].lowercase(Locale.ROOT), lista(partes[0]), lista(partes.getOrNull(1)))
    }

    /** SCDiariasKits' first-time table on the same MariaDB («database.table»); -Dcobbleranked.primeraVez overrides it. */
    private val TABLA_PRIMERA_VEZ = System.getProperty("cobbleranked.primeraVez", "sccoins.scdk_primera_vez")
        .takeIf { it.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)?")) } ?: "sccoins.scdk_primera_vez"
    @Volatile private var avisoPrimeraVez = false

    /** «ranked_*» keys this account already collected once in the whole network; null when they cannot be read. */
    private suspend fun cobradas(uuid: UUID): Set<String>? {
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

    private sealed class Pendiente(val key: String) {
        class Fila(val reward: PendingReward) : Pendiente(reward.id)
        class Hito(val format: BattleFormat, val m: RankedMilestone) : Pendiente("milestone_${format.name}_${m.id}")
    }

    /** Same list as the chest mailbox (PendingRewardsGui): pending DB rows + milestones reached and not claimed. */
    private suspend fun cargarPendientes(uuid: UUID, season: String?): List<Pendiente> {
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

    private fun buzon(player: ServerPlayerEntity, pedida: Int, despues: ((Fm) -> Unit)? = null) {
        val n = navegar(player.uuid)
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val lista = try { cargarPendientes(player.uuid, temporadaActual()) } catch (e: Exception) {
                CobbleRankedMod.logger.error("[RankedMenu] mailbox load failed: ${e.message}", e); null
            }
            val hechas = cobradas(player.uuid)
            luego(player, n) {
                val fm = Fm(player)
                if (lista == null) return@luego fm.aviso(false, "No se ha podido abrir el buzón. Prueba otra vez.", "sc_ranked")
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
                    fm.set(c + "cont", Fm.texto(contenido, 350)); fm.set(c + "item", item)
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

    private data class Desc(val titulo: String, val origen: String, val contenido: String, val item: String)

    private fun describe(p: Pendiente, hechas: Set<String>? = null): Desc = when (p) {
        is Pendiente.Hito -> Desc(p.m.displayName, "${p.format.displayName} · ${Fm.num(p.m.requirement)} ${unidadHito(p.m.type, p.m.requirement)}",
            resumenLore(p.m.lore).ifBlank { resumenComandos(p.m.commands) }, Fm.id(p.m.displayItem, "minecraft:emerald"))
        is Pendiente.Fila -> {
            val r = p.reward
            when {
                r.id.startsWith("rank_") -> {
                    val sinPrefijo = r.id.removePrefix("rank_")
                    val i = sinPrefijo.indexOf("_${r.seasonName}_")
                    val nombre = if (i > 0) sinPrefijo.substring(0, i) else sinPrefijo.substringBefore("_")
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
                        cfg?.let { resumenLore(it.lore) }?.ifBlank { null } ?: resumenComandos(r.commands),
                        Fm.id(cfg?.displayItem, "minecraft:nether_star"))
                }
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

    /** One reward: the voucher names it, the server re-reads the player's own pending list and claims atomically. */
    private fun reclamar(player: ServerPlayerEntity, vale: String?) {
        if (vale == null) return buzon(player, 0)
        val key = vales[player.uuid]?.get(vale) ?: return buzon(player, 0)
        vales.computeIfPresent(player.uuid) { _, m -> m - vale } // one use
        if (!reclamando.add(player.uuid)) return
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            var ok = false
            var titulo = ""
            val fallos = java.util.concurrent.atomic.AtomicInteger()
            try {
                val p = cargarPendientes(player.uuid, temporadaActual()).firstOrNull { it.key == key }
                if (p != null) {
                    titulo = describe(p).titulo
                    ok = reclamarUno(player, p, fallos)
                }
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[RankedMenu] claim $key failed: ${e.message}", e)
            } finally {
                reclamando.remove(player.uuid)
            }
            ServiceLocator.server?.execute {
                if (player.isRemoved) return@execute
                if (ok) SoundUtil.playRewardClaim(player) else SoundUtil.playError(player)
                if (enPaso(player)) return@execute // never cover a ready/team/lead screen
                buzon(player, 0) { fm ->
                    if (ok && fallos.get() > 0) fm.aviso(false, listOf("Premio reclamado: $titulo", FALLO_ENTREGA), "sc_ranked_buzon")
                    else if (ok) fm.aviso(true, listOf("Premio reclamado:", titulo), "sc_ranked_buzon")
                    else fm.aviso(false, "Ese premio ya no está pendiente.", "sc_ranked_buzon")
                }
            }
        }
    }

    /** Every pending reward, across all pages (same as the chest's «Reclamar todo»). */
    private fun reclamarTodo(player: ServerPlayerEntity, vale: String?) {
        if (vale == null || valeTodo.remove(player.uuid, vale).not()) return buzon(player, 0)
        if (!reclamando.add(player.uuid)) return
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            var hechos = 0
            var total = 0
            val fallos = java.util.concurrent.atomic.AtomicInteger()
            try {
                val lista = cargarPendientes(player.uuid, temporadaActual())
                total = lista.size
                for (p in lista) if (try { reclamarUno(player, p, fallos) } catch (e: Exception) {
                        CobbleRankedMod.logger.error("[RankedMenu] bulk claim ${p.key} failed: ${e.message}", e); false
                    }) hechos++
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[RankedMenu] bulk claim failed: ${e.message}", e)
            } finally {
                reclamando.remove(player.uuid)
            }
            ServiceLocator.server?.execute {
                if (player.isRemoved) return@execute
                if (hechos > 0) SoundUtil.playRewardClaim(player) else SoundUtil.playError(player)
                if (enPaso(player)) return@execute // never cover a ready/team/lead screen
                buzon(player, 0) { fm ->
                    when {
                        hechos > 0 -> fm.aviso(true, listOf(if (hechos == 1) "Has reclamado 1 premio." else "Has reclamado $hechos premios.") +
                            (if (hechos < total) listOf("${total - hechos} no se han podido reclamar.") else emptyList()) +
                            (if (fallos.get() > 0) listOf(FALLO_ENTREGA) else emptyList()), "sc_ranked_buzon")
                        else -> fm.aviso(false, "No había premios por reclamar.", "sc_ranked_buzon")
                    }
                }
            }
        }
    }

    // ================================================================ blacklist

    private class Prohibido(val tipo: String, val item: String, val nbt: String, val clave: String?, val nombre: String, val estado: String)

    private val ETIQUETAS = mapOf("legendary" to "Legendarios", "mythical" to "Singulares", "ultra_beast" to "Ultraentes",
        "paradox" to "Paradoja", "restricted" to "Restringidos", "sub_legendary" to "Sublegendarios")

    /** Config move/ability name → the id part of its Cobblemon translation key (letters and digits only). */
    private fun idLimpio(s: String) = s.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }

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
                titulo = "Pokémon prohibidos"
                bl.labelLimits.forEach { (l, max) -> lista += Prohibido("item", "minecraft:nether_star", "", null, etiqueta(l), "Máximo $max") }
                bl.labels.forEach { l -> lista += Prohibido("item", "minecraft:barrier", "", null, etiqueta(l), "Prohibidos") }
                val nombres = LinkedHashSet<String>()
                nombres.addAll(bl.pokemon)
                if (bl.labels.isNotEmpty()) try {
                    PokemonSpecies.species.filter { s -> s.labels.any { sl -> bl.labels.any { it.equals(sl, true) } } }.forEach { nombres.add(it.name) }
                } catch (_: Throwable) {}
                ServiceLocator.seasonManager?.currentPreset?.getFormat(f)?.restrictedPokemon?.let { nombres.addAll(it) }
                nombres.map { it to especie(it) }.distinctBy { it.second?.resourceIdentifier?.toString() ?: it.first.lowercase() }
                    .sortedBy { it.second?.nationalPokedexNumber ?: 9999 }
                    .forEach { (nombre, sp) ->
                        lista += if (sp != null) Prohibido("poke", "", modelo(sp), claveEspecie(sp), "", "Prohibido")
                        else Prohibido("item", "minecraft:barrier", "", null, Fm.texto(nombre, 96), "Prohibido")
                    }
            }
            "movimientos" -> {
                titulo = "Movimientos prohibidos"
                bl.moves.sorted().forEach { lista += Prohibido("item", "minecraft:book", "", "cobblemon.move.${idLimpio(it)}", "", "Prohibido") }
            }
            "objetos" -> {
                titulo = "Objetos prohibidos"
                bl.heldItems.sorted().forEach { lista += objeto(it) }
            }
            "habilidades" -> {
                titulo = "Habilidades prohibidas"
                bl.abilities.sorted().forEach { lista += Prohibido("item", "minecraft:enchanted_book", "", "cobblemon.ability.${idLimpio(it)}", "", "Prohibida") }
            }
            else -> {
                titulo = "Consumibles prohibidos"
                val c = bl.consumables
                if (c.blockAllHealingItems) lista += Prohibido("item", "cobblemon:potion", "", null, "Toda curación", "Prohibida")
                else c.blockedHealingItems.forEach { lista += objeto(it) }
                if (c.blockStatusHealingItems) c.blockedStatusItems.forEach { lista += objeto(it) }
                if (c.blockRevivalItems) c.blockedRevivalItems.forEach { lista += objeto(it) }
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
            fm.set(c + "tipo", e.tipo); fm.set(c + "item", e.item); fm.set(c + "nbt", e.nbt)
            fm.set(c + "loc", e.clave != null)
            if (e.clave != null) fm.set(c + "clave", e.clave) else fm.set(c + "nombre", e.nombre)
            fm.set(c + "estado", e.estado)
        }
        paginador(fm, "sc_rk_n", pag, np)
        fm.abrir("sc_ranked_lista_negra")
    }
}
