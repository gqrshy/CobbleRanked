package com.gashi.cobbleranked.feature.battle

import com.cobblemon.mod.common.Cobblemon
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.core.model.match.MatchState
import com.gashi.cobbleranked.core.model.match.MatchType
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.feature.queue.QueueChecks
import com.gashi.cobbleranked.feature.queue.QueueResult
import com.gashi.cobbleranked.feature.validation.TeamValidator
import com.gashi.cobbleranked.presentation.gui.screen.LeadSelectionGui
import com.gashi.cobbleranked.presentation.gui.screen.MatchReadyGui
import com.gashi.cobbleranked.presentation.gui.screen.TeamSelectionGui
import kotlinx.coroutines.launch
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 2.4.50 · «Salir» of the x3 match room (Felix 27-11): a player leaves a match before the battle (ready check, team or
 * lead step). The match is cancelled at once, the leaver gets the same flee penalty as letting the ready check run out
 * (ranked only), and the rival goes back to the queue.
 *
 * The cancel itself is the lifecycle's own: the step's handler sees the mark and fails, and BattleCoordinator.cancelMatch
 * (positions, restrictions, queue, recent pair, arena) runs as for any cancelled match; at its end it calls [cerrada],
 * which applies the penalty and re-queues the rival once the match has let go of both players.
 */
object AbandonoSala {
    /** matchId → the player who left it from the room. */
    private val marcas = ConcurrentHashMap<UUID, UUID>()

    /**
     * Matches whose ready check passed (both ready) and that are still in Preparing: the teleport and the arena
     * countdown. «Salir» applies there too (Felix 27-11: a «¿Seguro?» left open while the countdown ran was refused).
     */
    private val preparadas = ConcurrentHashMap.newKeySet<UUID>()

    /** BattleCoordinator: both players confirmed the ready check; the arena countdown starts. */
    fun preparada(matchId: UUID) {
        preparadas.add(matchId)
    }

    /** Left during the arena countdown: the lifecycle cancels instead of opening the team step. */
    private fun enCuentaAtras(match: Match): Boolean =
        match.state is MatchState.Preparing && match.id in preparadas

    fun abandonada(matchId: UUID): Boolean = marcas.containsKey(matchId)

    /** The cancel reason shown to both players, or null when the match was not left from the room. */
    fun motivo(match: Match): String? {
        val quien = marcas[match.id] ?: return null
        return "${nombre(quien)} salió de la sala"
    }

    /** The room may offer «Salir» now: the same conditions [abandonar] checks (server thread). */
    fun disponible(u: UUID): Boolean {
        val coord = ServiceLocator.battleCoordinator
        val match = coord.getMatchByPlayer(u) ?: return false
        if (marcas.containsKey(match.id) || coord.isEnding(match.id)) return false
        return when (match.state) {
            is MatchState.Preparing -> MatchReadyGui.getGui(u)?.isClosed() == false || enCuentaAtras(match)
            is MatchState.TeamSelection, is MatchState.LeadSelection -> true
            else -> false
        }
    }

    /**
     * Server thread (the room's marked command). Null = left; else the line to show the player.
     */
    fun abandonar(p: ServerPlayerEntity, matchId: UUID): String? {
        val coord = ServiceLocator.battleCoordinator
        val match = coord.getMatchByPlayer(p.uuid)?.takeIf { it.id == matchId } ?: return "Esa partida ya no está."
        val enSala = when (match.state) {
            is MatchState.Preparing, is MatchState.TeamSelection, is MatchState.LeadSelection -> true
            else -> false
        }
        if (!enSala) return "La partida ya está empezando."
        if (coord.isEnding(match.id)) return "Esa partida ya no está."
        val rival = match.players.firstOrNull { it.uuid != p.uuid }?.uuid
        if (match.state is MatchState.Preparing) {
            // the ready screen is the only thing that ends this step: without it (the 5 s «¡Partida encontrada!» before
            // it opens, or both ready and the arena counting down) there is nothing to leave yet
            val g = MatchReadyGui.getGui(p.uuid)?.takeIf { !it.isClosed() }
            if (g == null) {
                if (!enCuentaAtras(match)) return "Espera a que se abra el siguiente paso."
                // both ready, the arena counting down: the lifecycle sees the mark when the countdown ends and
                // cancels the match before the team step
                if (marcas.putIfAbsent(match.id, p.uuid) != null) return "Ya has salido de esta partida."
                CobbleRankedMod.logger.info("[AbandonoSala] ${p.name.string} left match ${match.id} during the arena countdown")
                return null
            }
            if (marcas.putIfAbsent(match.id, p.uuid) != null) return "Ya has salido de esta partida."
            CobbleRankedMod.logger.info("[AbandonoSala] ${p.name.string} left match ${match.id} at the ready check")
            g.abandonarDesdeMenu()
            rival?.let { MatchReadyGui.getGui(it)?.rivalAbandono(p.name.string) }
            return null
        }
        if (marcas.putIfAbsent(match.id, p.uuid) != null) return "Ya has salido de esta partida."
        CobbleRankedMod.logger.info("[AbandonoSala] ${p.name.string} left match ${match.id} at ${match.state::class.simpleName}")
        // the step's handler sees the mark within a second and fails; its screens close now
        for (u in listOfNotNull(p.uuid, rival)) {
            TeamSelectionGui.activa(u)?.cleanup()
            LeadSelectionGui.getGui(u)?.cleanup()
        }
        return null
    }

    /**
     * BattleCoordinator.cancelMatch, after the match was unregistered (any thread). Takes the mark: the penalty and the
     * re-queue run once per match.
     */
    fun cerrada(match: Match) {
        preparadas.remove(match.id)
        val quien = marcas.remove(match.id) ?: return
        val ranked = match.type == MatchType.RANKED
        val rival = match.players.firstOrNull { it.uuid != quien }?.uuid
        ServiceLocator.modScope.launch {
            if (ranked) castigaHuida(quien, match.format, "AbandonoSala")
            if (rival != null) vuelveACola(rival, match.format, ranked, "Tu rival salió de la sala.")
        }
    }

    /** A match that closed without passing through cancelMatch (disconnect, admin): its mark goes, nothing else. */
    fun olvida(matchId: UUID) {
        marcas.remove(matchId)
        preparadas.remove(matchId)
    }

    /**
     * The flee of a ready check that ran out (MatchReadyGui.handleTimeout, since 2.3): one more flee this season and the
     * queue penalty of its tier.
     */
    suspend fun castigaHuida(uuid: UUID, format: BattleFormat, quien: String) {
        try {
            val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return
            val repo = ServiceLocator.formatStatsRepository
            val stats = repo.find(uuid, format, seasonName) ?: FormatStats(uuid, format, seasonName)
            val newFleeCount = stats.fleeCount + 1
            repo.save(stats.copy(fleeCount = newFleeCount))
            val penaltyConfig = ServiceLocator.config.battle.competitive.fleePenalty
            if (penaltyConfig.enabled) {
                val penaltyMinutes = penaltyConfig.getPenaltyMinutes(newFleeCount)
                if (penaltyMinutes > 0) ServiceLocator.queueManager?.addFleePenalty(uuid, penaltyMinutes * 60L)
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[$quien] Flee count/penalty update failed: ${e.message}", e)
        }
    }

    /**
     * The rival of a player who left: back in the queue of the same format and mode, as MatchReadyGui.requeueAfterCancel
     * does, with the checks of the menu's own queue join (team, fainted Pokémon, banned items). A visitor of the global queue is not queued here: it goes home
     * (GlobalQueueService.onMatchClosed) and is told it can search again there.
     */
    /**
     * Also MatchReadyGui after a ready check the rival let run out (Felix 27-11): the same visitor rule and join
     * checks, with [porque] at the head of every line and [exito] (when given) as the success line.
     */
    suspend fun vuelveACola(uuid: UUID, format: BattleFormat, ranked: Boolean, porque: String, exito: (() -> Text)? = null) {
        var waitedMs = 0L
        while (ServiceLocator.battleCoordinator.isInMatch(uuid) && waitedMs < 10_000L) {
            kotlinx.coroutines.delay(250)
            waitedMs += 250
        }
        kotlinx.coroutines.delay(500)
        val server = ServiceLocator.server ?: return
        val player = jugador(uuid) ?: return
        val visitante = try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { ServiceLocator.globalQueue?.esVisitante(uuid) == true }
        } catch (_: Exception) { true }
        if (visitante) {
            avisa(uuid, "§e[Ranked] §f$porque Al volver a tu región puedes buscar otra partida.")
            return
        }
        if (ServiceLocator.battleCoordinator.isInMatch(uuid) || ServiceLocator.queueManager.isInQueue(uuid)) return
        // The same checks as the menu's own queue join (RankedMenu.entrar): one snapshot on the server thread of the
        // team, fainted Pokémon and banned items (ranked: inventory and cursor; casual: inventory), stats only in ranked
        val snap = try {
            server.submit(java.util.function.Supplier {
                if (player.isRemoved) return@Supplier null
                val party = Cobblemon.storage.getParty(player).toList()
                val validation = TeamValidator.validate(party, format)
                val cursor = player.currentScreenHandler.cursorStack
                val cursorProhibido = ranked && cursor != null && !cursor.isEmpty &&
                    QueueChecks.isItemBanned(cursor, QueueChecks.bannedEntries(format))
                Triple(validation, party.any { it.currentHealth <= 0 },
                    (if (ranked) QueueChecks.allBannedItems(player, format) else QueueChecks.bannedInventoryItems(player, format)) +
                        (if (cursorProhibido) listOf(cursor.name.string) else emptyList()))
            }).get(10, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: Exception) {
            CobbleRankedMod.logger.warn("[AbandonoSala] re-queue snapshot of $uuid failed: ${e.message}"); null
        } ?: run {
            avisa(uuid, "§e[Ranked] §f$porque Puedes volver a buscar partida.")
            return
        }
        val (valid, debilitado, prohibidos) = snap
        val result = if (!valid.isValid) {
            QueueResult.ValidationError(valid.errors.joinToString(" ") { it.reason })
        } else {
            val stats = if (!ranked) null else ServiceLocator.seasonManager?.currentSeason?.name?.let {
                try { ServiceLocator.formatStatsRepository.find(uuid, format, it) } catch (_: Exception) { null }
            }
            if (jugador(uuid) == null) return
            ServiceLocator.queueManager.addToQueue(
                playerUuid = uuid,
                format = format,
                stats = stats,
                hasFaintedPokemon = debilitado,
                bannedItems = prohibidos.distinct(),
                isRanked = ranked
            )
        }
        if (result is QueueResult.Success) {
            if (jugador(uuid) == null) { ServiceLocator.queueManager.removeFromQueue(uuid); return }
            if (exito != null) avisa(uuid, exito()) else avisa(uuid, "§a[Ranked] §f$porque Vuelves a la cola de ${format.displayName}.")
            return
        }
        CobbleRankedMod.logger.info("[AbandonoSala] Re-queue of ${player.name.string} not done: $result")
        val motivoNo = when (result) {
            is QueueResult.FaintedPokemon -> "tienes un Pokémon debilitado: cúralo y vuelve a buscar."
            is QueueResult.BannedItems -> "llevas objetos prohibidos (${result.items.joinToString(", ")}): guárdalos y vuelve a buscar."
            is QueueResult.ValidationError -> "tu equipo ya no vale para la cola (${result.reason}). Revísalo y vuelve a buscar."
            is QueueResult.OffSeason -> "ahora no hay temporada competitiva. Prueba el modo casual."
            else -> "puedes volver a buscar partida."
        }
        avisa(uuid, "§e[Ranked] §f$porque No vuelves a la cola: $motivoNo")
    }

    private fun avisa(uuid: UUID, texto: String) = avisa(uuid, Text.literal(texto))

    private fun avisa(uuid: UUID, texto: Text) {
        ServiceLocator.server?.execute { jugador(uuid)?.sendMessage(texto) }
    }

    private fun jugador(uuid: UUID): ServerPlayerEntity? = ServiceLocator.server?.playerManager?.getPlayer(uuid)

    private fun nombre(uuid: UUID): String =
        jugador(uuid)?.name?.string ?: com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.nombreDe(uuid)
}
