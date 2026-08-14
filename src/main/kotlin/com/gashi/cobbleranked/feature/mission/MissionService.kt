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
    companion object {
        private val zoneLogger = LoggerFactory.getLogger(MissionService::class.java)

        private fun configZone(): ZoneId = try {
            ZoneId.of(com.gashi.cobbleranked.ServiceLocator.config.main.timezone)
        } catch (e: Exception) {
            zoneLogger.warn("Invalid timezone '${com.gashi.cobbleranked.ServiceLocator.config.main.timezone}', using system default")
            ZoneId.systemDefault()
        }
    }

    private val logger = LoggerFactory.getLogger(MissionService::class.java)
    private val dailyResetInProgress = AtomicBoolean(false)
    private val weeklyResetInProgress = AtomicBoolean(false)

    // Start in the past so the first check after a restart always attempts a reset;
    // the repository cutoff (last_reset_at < cutoff) makes re-running safe.
    @Volatile private var lastDailyReset: LocalDate = LocalDate.now(configZone()).minusDays(1)
    @Volatile private var lastWeeklyReset: LocalDate = LocalDate.now(configZone()).minusDays(7)

    private var resetCheckJob: Job? = null

    init {
        startResetCheckTask()
    }

    fun reloadConfig(newConfig: MissionConfig) {
        config = newConfig
    }

    suspend fun recordMatch(
        player: ServerPlayerEntity,
        won: Boolean,
        format: BattleFormat,
        usedPokemon: List<Pokemon>,
        defeatedCount: Int = 0,
        isRanked: Boolean = false
    ) {
        if (!config.enabled) return
        checkAndResetMissions()

        val uuid = player.uuid

        config.resolvedDailyMissions().forEach { mission ->
            updateMissionProgress(uuid, mission, true, won, format, usedPokemon, defeatedCount, player, isRanked)
        }

        config.resolvedWeeklyMissions().forEach { mission ->
            updateMissionProgress(uuid, mission, false, won, format, usedPokemon, defeatedCount, player, isRanked)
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
        player: ServerPlayerEntity,
        isRanked: Boolean
    ) {
        // A mission the match type doesn't apply to is left untouched — including win streaks,
        // so a ranked match can't break a casual streak (or the other way round).
        if (!(mission.matchType ?: config.matchType).accepts(isRanked)) return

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
                notifyCompletion(player, missionId, mission.displayName)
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
            MissionType.WIN_STREAK -> false
        }

        if (counts) {
            val increment = if (mission.type == MissionType.POKEMON_DEFEATED) defeatedCount else 1
            val newProgress = minOf(current.progress + increment, Int.MAX_VALUE)
            val completed = newProgress >= mission.targetValue

            repository.save(current.copy(progress = newProgress, completed = completed))

            if (completed && !current.completed) {
                notifyCompletion(player, missionId, mission.displayName)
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

    private fun notifyCompletion(player: ServerPlayerEntity, missionId: String, missionName: String) {
        if (config.announceCompletion) {
            val missionType = if (missionId.startsWith("daily_"))
                LangService.get("missions_type_daily")
            else
                LangService.get("missions_type_weekly")
            player.sendMessage(LangService.getText("missions_complete_notification",
                "{mission_type}" to missionType,
                "{mission_name}" to missionName))
        }
        if (config.autoClaim) {
            scope.launch { claimMissionReward(player, missionId) }
        }
    }

    suspend fun claimMissionReward(player: ServerPlayerEntity, missionId: String): Boolean {
        if (dailyResetInProgress.get() || weeklyResetInProgress.get()) return false

        val definition = findMissionDefinition(missionId)
        if (definition == null) {
            return false
        }

        if (!repository.tryClaimMission(player.uuid, missionId)) return false

        if (player.isRemoved) return true
        executeRewards(player, definition.rewards)
        return true
    }

    private fun executeRewards(player: ServerPlayerEntity, commands: List<String>) {
        if (player.isRemoved) return
        val safeName = player.name.string.replace(Regex("[;|&$()<>`\\\\]"), "")
        val uuid = player.uuid.toString()

        com.gashi.cobbleranked.ServiceLocator.server?.execute {
            commands.filter { it.isNotBlank() }.forEach { cmd ->
                val processed = cmd.replace("{player}", safeName).replace("{uuid}", uuid)
                try {
                    if (!com.gashi.cobbleranked.integration.bukkit.BukkitBridge.dispatchCommand(processed, player.uuid)) {
                        player.server.commandManager.executeWithPrefix(player.server.commandSource, processed)
                    }
                } catch (e: Exception) {
                    logger.error("Failed to execute reward command: $processed", e)
                }
            }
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

        val zoneId = configZone()
        val today = LocalDate.now(zoneId)

        if (today.isAfter(lastDailyReset)) {
            val resetTime = runCatching { LocalTime.parse(config.dailyResetTime) }.getOrElse {
                logger.warn("Invalid dailyResetTime '${config.dailyResetTime}', defaulting to 00:00")
                LocalTime.MIDNIGHT
            }
            if (LocalTime.now(zoneId).isAfter(resetTime)) {
                resetDailyMissions(today, today.atTime(resetTime).atZone(zoneId).toInstant().toEpochMilli())
            }
        }

        val weeklyResetDay = try {
            DayOfWeek.valueOf(config.weeklyResetDay.uppercase())
        } catch (e: IllegalArgumentException) {
            logger.warn("Invalid weeklyResetDay '${config.weeklyResetDay}', defaulting to MONDAY")
            DayOfWeek.MONDAY
        }
        val currentWeekStart = getWeekStart(LocalDate.now(zoneId), weeklyResetDay)
        val lastWeekStart = getWeekStart(lastWeeklyReset, weeklyResetDay)

        if (currentWeekStart.isAfter(lastWeekStart)) {
            resetWeeklyMissions(currentWeekStart, currentWeekStart.atStartOfDay(zoneId).toInstant().toEpochMilli())
        }
    }

    private fun getWeekStart(date: LocalDate, weekStartDay: DayOfWeek): LocalDate {
        var current = date
        while (current.dayOfWeek != weekStartDay) {
            current = current.minusDays(1)
        }
        return current
    }

    private fun resetDailyMissions(newResetDate: LocalDate, cutoffEpochMs: Long) {
        if (!dailyResetInProgress.compareAndSet(false, true)) return
        scope.launch {
            try {
                repository.resetAllDaily(cutoffEpochMs)
                lastDailyReset = newResetDate
                logger.info("Daily missions reset")
            } catch (e: Exception) {
                logger.error("Failed to reset daily missions", e)
            } finally {
                dailyResetInProgress.set(false)
            }
        }
    }

    private fun resetWeeklyMissions(newResetDate: LocalDate, cutoffEpochMs: Long) {
        if (!weeklyResetInProgress.compareAndSet(false, true)) return
        scope.launch {
            try {
                repository.resetAllWeekly(cutoffEpochMs)
                lastWeeklyReset = newResetDate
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
                delay(300_000)
                checkAndResetMissions()
            }
        }
    }

    fun shutdown() {
        resetCheckJob?.cancel()
    }
}
