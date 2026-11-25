package com.gashi.cobbleranked.feature.mission

import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.mission.*
import com.gashi.cobbleranked.core.repository.MissionRepository
import com.gashi.cobbleranked.infrastructure.config.model.MissionConfig
import com.gashi.cobbleranked.infrastructure.lang.LangService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.minecraft.server.network.ServerPlayerEntity
import org.slf4j.LoggerFactory
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.DayOfWeek
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class MissionService(
    private val repository: MissionRepository,
    @Volatile private var config: MissionConfig,
    private val scope: CoroutineScope
) {
    private val logger = LoggerFactory.getLogger(MissionService::class.java)
    private val dailyResetInProgress = AtomicBoolean(false)
    private val weeklyResetInProgress = AtomicBoolean(false)

    @Volatile private var lastDailyReset: LocalDate = LocalDate.now()
    @Volatile private var lastWeeklyReset: LocalDate = LocalDate.now()

    private var resetCheckJob: Job? = null

    init {
        startResetCheckTask()
    }

    /**
     * Reload mission configuration at runtime.
     */
    fun reloadConfig(newConfig: MissionConfig) {
        config = newConfig
    }

    suspend fun recordMatch(
        player: ServerPlayerEntity,
        won: Boolean,
        format: BattleFormat,
        usedPokemon: List<Pokemon>,
        defeatedCount: Int = 0
    ) {
        if (!config.enabled) return
        checkAndResetMissions()

        val uuid = player.uuid

        config.resolvedDailyMissions().forEach { mission ->
            updateMissionProgress(uuid, mission, true, won, format, usedPokemon, defeatedCount, player)
        }

        config.resolvedWeeklyMissions().forEach { mission ->
            updateMissionProgress(uuid, mission, false, won, format, usedPokemon, defeatedCount, player)
        }
    }

    private suspend fun updateMissionProgress(
        uuid: UUID,
        mission: MissionDefinition,
        isDaily: Boolean,
        won: Boolean,
        format: BattleFormat,
        usedPokemon: List<Pokemon>,
        defeatedCount: Int,
        player: ServerPlayerEntity
    ) {
        val missionId = if (isDaily) "daily_${mission.id}" else "weekly_${mission.id}"
        val current = repository.find(uuid, missionId) ?: PlayerMission(
            uuid = uuid,
            missionId = missionId,
            progress = 0,
            completed = false,
            claimed = false,
            currentStreak = 0,
            lastResetAt = Instant.now()
        )

        if (current.completed) return

        if (mission.type == MissionType.WIN_STREAK) {
            val newStreak = if (won) current.currentStreak + 1 else 0
            val newProgress = maxOf(current.progress, newStreak)
            val completed = newProgress >= mission.targetValue

            repository.save(current.copy(
                progress = newProgress,
                completed = completed,
                currentStreak = newStreak
            ))

            if (completed && !current.completed) {
                notifyCompletion(player, mission.displayName)
            }
            return
        }

        val counts = when (mission.type) {
            MissionType.MATCH_COUNT -> if (mission.parameters.requireWin) won else true
            MissionType.WIN_COUNT -> won
            MissionType.POKEMON_TYPE_USAGE -> {
                if (!won) return
                val types = mission.parameters.pokemonTypes.map { it.lowercase() }
                types.isEmpty() || usedPokemon.any { pokemon ->
                    val pokemonTypes = listOfNotNull(
                        pokemon.primaryType.name.lowercase(),
                        pokemon.secondaryType?.name?.lowercase()
                    )
                    pokemonTypes.any { it in types }
                }
            }
            MissionType.FORMAT_PARTICIPATION -> {
                if (!won) return
                mission.parameters.format?.equals(format.name, ignoreCase = true) ?: false
            }
            MissionType.POKEMON_DEFEATED -> defeatedCount >= mission.parameters.minDefeated
            MissionType.GENERATION_USAGE -> {
                if (!won) return
                val gens = mission.parameters.generations
                gens.isEmpty() || usedPokemon.any { pokemon ->
                    val gen = getGeneration(pokemon.species.nationalPokedexNumber)
                    gen in gens
                }
            }
            MissionType.EVOLUTION_STAGE -> {
                if (!won) return
                val stage = mission.parameters.evolutionStage?.uppercase() ?: "ANY"
                stage == "ANY" || usedPokemon.any { pokemon ->
                    val species = pokemon.species
                    val hasPreEvo = species.preEvolution != null
                    val hasEvo = species.evolutions.isNotEmpty()
                    when (stage) {
                        "FIRST" -> !hasPreEvo && hasEvo
                        "MIDDLE" -> hasPreEvo && hasEvo
                        "FINAL" -> hasPreEvo && !hasEvo
                        "SINGLE" -> !hasPreEvo && !hasEvo
                        else -> false
                    }
                }
            }
            MissionType.WIN_STREAK -> false // handled above
        }

        if (counts) {
            val increment = if (mission.type == MissionType.POKEMON_DEFEATED) defeatedCount else 1
            val newProgress = minOf(current.progress + increment, Int.MAX_VALUE)
            val completed = newProgress >= mission.targetValue

            repository.save(current.copy(progress = newProgress, completed = completed))

            if (completed && !current.completed) {
                notifyCompletion(player, mission.displayName)
            }
        }
    }

    private fun getGeneration(dexNumber: Int): Int = when (dexNumber) {
        in 1..151 -> 1
        in 152..251 -> 2
        in 252..386 -> 3
        in 387..493 -> 4
        in 494..649 -> 5
        in 650..721 -> 6
        in 722..809 -> 7
        in 810..905 -> 8
        in 906..1025 -> 9
        else -> 0
    }

    private fun notifyCompletion(player: ServerPlayerEntity, missionName: String) {
        if (config.announceCompletion) {
            player.sendMessage(LangService.getText("missions_complete_notification", "{mission_name}" to missionName))
        }
        if (config.autoClaim) {
            scope.launch { /* auto-claim could be added here */ }
        }
    }

    suspend fun claimMissionReward(player: ServerPlayerEntity, missionId: String): Boolean {
        if (dailyResetInProgress.get() || weeklyResetInProgress.get()) return false

        // 2.4.33 · in creative mode `give` deletes what does not fit: nothing is claimed
        if (player.abilities.creativeMode) {
            com.gashi.cobbleranked.ServiceLocator.server?.execute {
                if (!player.isRemoved) player.sendMessage(com.gashi.cobbleranked.feature.reward.EntregaPremios.SIN_CREATIVO)
            }
            return false
        }

        val definition = findMissionDefinition(missionId)
        val entrega = com.gashi.cobbleranked.feature.reward.EntregaPremios

        // 2.4.36 · the prize is noted on disk as a mailbox row BEFORE the claim (payout servers): a stop after the claim
        // and before the delivery leaves the note, and the next start puts the prize in the mailbox
        // 2.4.37 · the claim stores the reservation's proof with itself: a note is only ever inserted for a stored claim
        val reserva = definition?.let { entrega.reservarCobro(player.uuid, player.name.string, it.rewards) }
        // 2.4.33/2.4.36 · not cancellable: a menu closed while the database writes the claim must not skip the delivery
        // below (everything after this call runs without suspending)
        if (!entrega.reclamarReservado(reserva) { repository.tryClaimMission(player.uuid, missionId, reserva?.ficha) }) return false

        // 2.4.33 · claimed: the commands are run (or queued in the mailbox) whatever happens to the player now
        if (definition == null) {
            logger.error("Mission $missionId of ${player.name.string} (${player.uuid}) claimed but its definition is gone: nothing to deliver")
            return true
        }
        executeRewards(player, missionId, definition.rewards, reserva)
        return true
    }

    private fun executeRewards(antes: ServerPlayerEntity, missionId: String, commands: List<String>, reserva: com.gashi.cobbleranked.feature.reward.EntregaPremios.Reserva?) {
        val entrega = com.gashi.cobbleranked.feature.reward.EntregaPremios
        val server = com.gashi.cobbleranked.ServiceLocator.server
        if (server == null) {
            // the note (if any) stays: the pass over the notes or the next start puts it in the mailbox
            reserva?.let { entrega.soltarReserva(it) }
            logger.error("Mission $missionId of ${antes.name.string} (${antes.uuid}) claimed with no server to deliver it: $commands")
            return
        }
        fun ejecutar(player: ServerPlayerEntity) {
            val safeName = player.name.string.replace(Regex("[;|&$()<>`\\\\]"), "")
            val uuid = player.uuid.toString()
            commands.filter { it.isNotBlank() }.forEach { cmd ->
                val processed = cmd.replace("{player}", safeName).replace("{uuid}", uuid)
                try {
                    com.gashi.cobbleranked.integration.arclight.CommandExecutor.execute(player.server, processed)
                } catch (e: Exception) {
                    logger.error("Failed to execute reward command: $processed", e)
                }
            }
        }
        server.execute {
            // 2.4.36 · reserved: paid now to a receiver (its note leaves the disk first) or left as the mailbox row
            if (reserva != null) {
                entrega.pagarReserva(reserva, "mision") { ejecutar(it) }
                return@execute
            }
            val cmds = commands.filter { it.isNotBlank() }
            // 2.4.33 · a player who cannot take the items now (gone, dead, creative) gets the commands as a mailbox row
            val player = entrega.receptor(antes.uuid) ?: run {
                val ok = try { entrega.aplazarPremio(antes.uuid, antes.name.string, "mision:$missionId", cmds) } catch (e: Exception) {
                    logger.error("Mission $missionId of ${antes.name.string} (${antes.uuid}) could not be queued: $cmds", e); false
                }
                if (!ok) logger.error("Mission $missionId of ${antes.name.string} (${antes.uuid}) claimed but NOT delivered: $cmds")
                return@execute
            }
            // 2.4.27 · what the commands leave on the floor goes to the mailbox (EntregaPremios)
            entrega.entregando(player, "mision") { ejecutar(player) }
        }
    }

    private fun findMissionDefinition(missionId: String): MissionDefinition? {
        val isDaily = missionId.startsWith("daily_")
        val rawId = missionId.removePrefix("daily_").removePrefix("weekly_")
        return if (isDaily) {
            config.resolvedDailyMissions().find { it.id == rawId || it.id == missionId }
        } else {
            config.resolvedWeeklyMissions().find { it.id == rawId || it.id == missionId }
        }
    }

    suspend fun getProgress(uuid: UUID, missionId: String): PlayerMission? =
        repository.find(uuid, missionId)

    suspend fun getAllProgress(uuid: UUID): List<PlayerMission> =
        repository.findAllByPlayer(uuid)

    suspend fun isMilestoneClaimed(uuid: UUID, milestoneId: String): Boolean =
        repository.isMilestoneClaimed(uuid, milestoneId)

    suspend fun getClaimedMilestones(uuid: UUID): Set<String> =
        repository.getClaimedMilestones(uuid)

    fun checkAndResetMissions() {
        if (!config.enabled) return

        val zoneId = ZoneId.of(ServiceLocator.config.main.timezone)
        val today = LocalDate.now(zoneId)

        if (today.isAfter(lastDailyReset)) {
            val resetTime = LocalTime.parse(config.dailyResetTime)
            if (LocalTime.now(zoneId).isAfter(resetTime)) {
                resetDailyMissions(today)
            }
        }

        val weeklyResetDay = DayOfWeek.valueOf(config.weeklyResetDay.uppercase())
        val currentWeekStart = getWeekStart(LocalDate.now(zoneId), weeklyResetDay)
        val lastWeekStart = getWeekStart(lastWeeklyReset, weeklyResetDay)

        if (currentWeekStart.isAfter(lastWeekStart)) {
            resetWeeklyMissions(currentWeekStart)
        }
    }

    private fun getWeekStart(date: LocalDate, weekStartDay: DayOfWeek): LocalDate {
        var current = date
        while (current.dayOfWeek != weekStartDay) {
            current = current.minusDays(1)
        }
        return current
    }

    private fun resetDailyMissions(newResetDate: LocalDate) {
        if (!dailyResetInProgress.compareAndSet(false, true)) return
        scope.launch {
            try {
                repository.resetAllDaily()
                lastDailyReset = newResetDate  // Only update after successful reset
                logger.info("Daily missions reset")
            } catch (e: Exception) {
                logger.error("Failed to reset daily missions", e)
            } finally {
                dailyResetInProgress.set(false)
            }
        }
    }

    private fun resetWeeklyMissions(newResetDate: LocalDate) {
        if (!weeklyResetInProgress.compareAndSet(false, true)) return
        scope.launch {
            try {
                repository.resetAllWeekly()
                lastWeeklyReset = newResetDate  // Only update after successful reset
                logger.info("Weekly missions reset")
            } catch (e: Exception) {
                logger.error("Failed to reset weekly missions", e)
            } finally {
                weeklyResetInProgress.set(false)
            }
        }
    }

    private fun startResetCheckTask() {
        resetCheckJob = scope.launch {
            while (isActive) {
                delay(300_000) // 5 minutes
                checkAndResetMissions()
            }
        }
    }

    fun shutdown() {
        resetCheckJob?.cancel()
    }
}
