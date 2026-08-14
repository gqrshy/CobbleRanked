package com.gashi.cobbleranked.feature.queue

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.service.MatchPair
import com.gashi.cobbleranked.core.service.MatchmakingService
import com.gashi.cobbleranked.core.service.QueueEntry
import com.gashi.cobbleranked.feature.restriction.RestrictionLevel
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.integration.permission.Permissions
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class QueueManager(
    private val matchmakingService: MatchmakingService
) {
    private val queues = ConcurrentHashMap<BattleFormat, MutableList<QueueEntry>>()
    private val fleePenalties = ConcurrentHashMap<UUID, Instant>()
    private val matchCooldowns = ConcurrentHashMap<UUID, Instant>()
    private val queueJoinCooldowns = ConcurrentHashMap<UUID, Instant>()
    private val lock = ReentrantLock()
    private var lastRedisErrorNotification: Long = 0
    private val NOTIFICATION_COOLDOWN = 300_000L

    private val cooldownConfig get() = ServiceLocator.config.battle.cooldowns

    private var onMatchFound: ((MatchPair) -> Unit)? = null
    private var updateJob: Job? = null
    private var fleeDecayJob: Job? = null

    init {
        startQueueUpdateTask()
        startFleeDecayTask()
    }

    fun setOnMatchFound(callback: (MatchPair) -> Unit) {
        onMatchFound = callback
    }

    suspend fun addToQueue(
        playerUuid: UUID,
        format: BattleFormat,
        stats: FormatStats?,
        hasFaintedPokemon: Boolean = false,
        bannedItems: List<String> = emptyList(),
        isRanked: Boolean = true
    ): QueueResult {
        CobbleRankedMod.logger.debug("[CobbleRanked] addToQueue: player=$playerUuid, format=$format, isRanked=$isRanked")

        val crossServer = ServiceLocator.crossServerManager
        val crossServerEnabled = crossServer?.isEnabled == true

        // ---- Phase 1: local-only checks under lock ----
        val precheck: QueueResult? = lock.withLock {
            val player = ServiceLocator.server?.playerManager?.getPlayer(playerUuid)
            if (player == null) {
                CobbleRankedMod.logger.warn("[CobbleRanked] Rejected queue join: player $playerUuid not found")
                return@withLock QueueResult.Error(LangService.getText("queue_error_player_not_found").string)
            }
            val permission = if (isRanked) Permissions.Player.QUEUE_JOIN else Permissions.Player.CASUAL_USE
            if (!ServiceLocator.permissionService.hasPermission(player, permission)) {
                CobbleRankedMod.logger.info("[CobbleRanked] Rejected queue join: player ${player.name.string} lacks permission '$permission'")
                return@withLock QueueResult.Error(LangService.getText("command_no_permission").string)
            }
            val seasonManager = ServiceLocator.seasonManager
            if (isRanked && (seasonManager?.isOffSeason() == true || seasonManager?.isPaused() == true)) {
                return@withLock if (seasonManager?.isPaused() == true) {
                    QueueResult.Error(LangService.getText("queue_error_season_paused").string)
                } else {
                    QueueResult.OffSeason
                }
            }
            if (ServiceLocator.battleCoordinator.isInMatch(playerUuid)) {
                CobbleRankedMod.logger.warn("[CobbleRanked] Rejected queue join: player $playerUuid is already in a match")
                return@withLock QueueResult.Error(LangService.getText("queue_error_in_match").string)
            }
            val currentRestriction = RestrictionService.getLevel(playerUuid)
            if (currentRestriction == RestrictionLevel.ARENA) {
                CobbleRankedMod.logger.warn("[CobbleRanked] Rejected queue join: player $playerUuid has ARENA restriction")
                return@withLock QueueResult.Error(LangService.getText("queue_error_in_arena").string)
            }
            if (currentRestriction == RestrictionLevel.READY_CHECK) {
                CobbleRankedMod.logger.warn("[CobbleRanked] Rejected queue join: player $playerUuid is in ready check")
                return@withLock QueueResult.Error(LangService.getText("queue_error_in_ready_check").string)
            }
            // Random Battle: reject if the format's dataset isn't loaded yet.
            if (format.isRandomBattle) {
                val sf = com.gashi.cobbleranked.feature.randombattle.RandbatsFiles.forFormat(format)
                if (!com.gashi.cobbleranked.feature.randombattle.RandomBattleDataStore.isReady(sf)) {
                    CobbleRankedMod.logger.warn("[CobbleRanked] Rejected queue join: randbats data '$sf' not loaded for $format")
                    return@withLock QueueResult.Error(LangService.getText("queue_error_random_data_not_ready").string)
                }
            }
            if (crossServerEnabled && crossServer!!.isBattleServer()
                && !ServiceLocator.config.main.crossServer.allowQueueOnBattleServer) {
                return@withLock QueueResult.Error(LangService.getText("queue_error_battle_server").string)
            }
            // Local queue check (single-server only; cross-server checks Redis in Phase 2).
            if (!crossServerEnabled && queues.values.any { queue -> queue.any { it.uuid == playerUuid } }) {
                CobbleRankedMod.logger.warn("[CobbleRanked] Rejected queue join: player $playerUuid already in local queue")
                return@withLock QueueResult.AlreadyInQueue
            }
            val fleePenaltyEnd = fleePenalties[playerUuid]
            if (fleePenaltyEnd != null && Instant.now().isBefore(fleePenaltyEnd)) {
                val remaining = fleePenaltyEnd.epochSecond - Instant.now().epochSecond
                return@withLock QueueResult.FleePenalty(remaining)
            }
            val cooldownEnd = matchCooldowns[playerUuid]
            if (cooldownEnd != null && Instant.now().isBefore(cooldownEnd)) {
                val remaining = cooldownEnd.epochSecond - Instant.now().epochSecond
                return@withLock QueueResult.MatchCooldown(remaining)
            }
            val queueJoinEnd = queueJoinCooldowns[playerUuid]
            if (queueJoinEnd != null && Instant.now().isBefore(queueJoinEnd)) {
                val remaining = (queueJoinEnd.epochSecond - Instant.now().epochSecond).toInt() + 1
                return@withLock QueueResult.QueueJoinCooldown(remaining)
            }
            if (hasFaintedPokemon) return@withLock QueueResult.FaintedPokemon
            if (bannedItems.isNotEmpty()) return@withLock QueueResult.BannedItems(bannedItems)
            null
        }
        if (precheck != null) return precheck

        val entry = QueueEntry(
            uuid = playerUuid,
            format = format,
            elo = stats?.elo ?: FormatStats.startingElo(),
            joinedAt = Instant.now(),
            isRanked = isRanked
        )

        // ---- Phase 2: cross-server Redis (outside lock, on IO dispatcher) ----
        if (crossServerEnabled) {
            val redisResult: QueueResult? = withContext(Dispatchers.IO) {
              try {
                if (!crossServer!!.isRedisAvailable()) {
                    CobbleRankedMod.logger.error("[CobbleRanked] Cross-server mode enabled but Redis is not available!")
                    val now = System.currentTimeMillis()
                    if (now - lastRedisErrorNotification > NOTIFICATION_COOLDOWN) {
                        com.gashi.cobbleranked.presentation.notification.AdminNotification.notifyRedisUnavailable()
                        lastRedisErrorNotification = now
                    }
                    return@withContext QueueResult.Error("Redis connection failed - please contact staff")
                }
                // Cross-server flee penalty check (penalty may have been applied on the battle server).
                val redisFleeExpiry = crossServer.getRedisManager()
                    ?.get("cobbleranked:flee_penalty:$playerUuid")?.toLongOrNull()
                if (redisFleeExpiry != null && redisFleeExpiry > System.currentTimeMillis() / 1000) {
                    val remaining = redisFleeExpiry - System.currentTimeMillis() / 1000
                    CobbleRankedMod.logger.info("[CobbleRanked] Player $playerUuid has cross-server flee penalty, $remaining seconds remaining")
                    return@withContext QueueResult.FleePenalty(remaining)
                }

                if (crossServer.globalQueueManager?.isPlayerInQueue(playerUuid) == true) {
                    CobbleRankedMod.logger.warn("[CobbleRanked] Rejected queue join: player $playerUuid already in global queue")
                    return@withContext QueueResult.AlreadyInQueue
                }
                val playerName = ServiceLocator.server?.playerManager?.getPlayer(playerUuid)?.name?.string ?: "Unknown"
                val globalQueue = crossServer.globalQueueManager
                if (globalQueue != null) {
                    val added = globalQueue.addToQueue(playerUuid, playerName, format, entry.elo, isRanked)
                    if (!added) return@withContext QueueResult.Error("Failed to join global queue")
                }
                null
              } catch (e: Exception) {
                CobbleRankedMod.logger.error("[CobbleRanked] Redis operation failed during queue join: ${e.message}", e)
                QueueResult.Error("Queue operation failed - please try again")
              }
            }
            if (redisResult != null) return redisResult
        }

        // ---- Phase 3: local queue add (for actionbar display) + restriction ----
        return lock.withLock {
            if (queues.values.any { queue -> queue.any { it.uuid == playerUuid } }) {
                return@withLock QueueResult.AlreadyInQueue
            }
            queues.getOrPut(format) { mutableListOf() }.add(entry)
            RestrictionService.setLevel(playerUuid, RestrictionLevel.QUEUE)
            QueueResult.Success(format)
        }
    }

    fun removeFromQueue(uuid: UUID, clearRestriction: Boolean = true, applyQueueJoinCooldown: Boolean = true): Boolean {
        val removed = lock.withLock {
            val r = queues.values.any { it.removeIf { entry -> entry.uuid == uuid } }

            if (r) {
                if (applyQueueJoinCooldown) {
                    val cooldownSeconds = cooldownConfig.queueJoinCooldownSeconds
                    if (cooldownSeconds > 0) {
                        queueJoinCooldowns[uuid] = Instant.now().plusSeconds(cooldownSeconds.toLong())
                    }
                }
                if (clearRestriction) {
                    val currentLevel = RestrictionService.getLevel(uuid)
                    if (currentLevel == RestrictionLevel.QUEUE || currentLevel == RestrictionLevel.NONE) {
                        RestrictionService.clear(uuid)
                    }
                }
            }
            r
        }

        if (removed) {
            val crossServer = ServiceLocator.crossServerManager
            if (crossServer?.isEnabled == true) {
                // Async: callers include the main thread (disconnect handler, GUI clicks); Redis latency must not block it.
                ServiceLocator.modScope.launch {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        if (crossServer.isRedisAvailable()) {
                            crossServer.globalQueueManager?.removeFromQueue(uuid)
                            crossServer.getRedisManager()?.delete("match_ready:$uuid")
                        } else {
                            if (!com.gashi.cobbleranked.CobbleRankedMod.shuttingDown) {
                                com.gashi.cobbleranked.CobbleRankedMod.logger.warn("[CobbleRanked] Redis not available, skipping global queue removal for $uuid")
                            }
                        }
                    }
                }
            }
        }

        return removed
    }

    fun canJoinQueue(uuid: UUID): Boolean {
        if (ServiceLocator.battleStateManager?.isInMatch(uuid) == true) {
            com.gashi.cobbleranked.CobbleRankedMod.logger.debug("[CobbleRanked] canJoinQueue: player=$uuid rejected - in match")
            return false
        }
        val restriction = RestrictionService.getLevel(uuid)
        if (restriction == RestrictionLevel.ARENA) {
            com.gashi.cobbleranked.CobbleRankedMod.logger.debug("[CobbleRanked] canJoinQueue: player=$uuid rejected - ARENA restriction")
            return false
        }
        if (restriction == RestrictionLevel.READY_CHECK) {
            com.gashi.cobbleranked.CobbleRankedMod.logger.debug("[CobbleRanked] canJoinQueue: player=$uuid rejected - READY_CHECK restriction")
            return false
        }
        return true
    }

    fun isInQueue(uuid: UUID): Boolean = lock.withLock {
        val crossServer = ServiceLocator.crossServerManager
        if (crossServer?.isEnabled == true) {
            return crossServer.globalQueueManager?.isPlayerInQueue(uuid) == true
        }
        queues.values.any { list -> list.any { it.uuid == uuid } }
    }

    fun getQueueEntry(uuid: UUID): QueueEntry? = lock.withLock {
        queues.values.flatMap { it }.firstOrNull { it.uuid == uuid }
    }

    fun getQueueSize(format: BattleFormat, isRanked: Boolean): Int = lock.withLock {
        val crossServer = ServiceLocator.crossServerManager
        if (crossServer?.isEnabled == true) {
            return crossServer.globalQueueManager?.getQueueSizeByFormatAndType(format, isRanked)?.toInt() ?: 0
        }
        queues[format]?.count { it.isRanked == isRanked } ?: 0
    }

    fun getQueueSize(format: BattleFormat): Int = lock.withLock {
        val crossServer = ServiceLocator.crossServerManager
        if (crossServer?.isEnabled == true) {
            return crossServer.globalQueueManager?.getQueueSizeByFormat(format)?.toInt() ?: 0
        }
        queues[format]?.size ?: 0
    }

    fun getPlayerFormat(uuid: UUID): BattleFormat? = lock.withLock {
        queues.entries.find { (_, entries) -> entries.any { it.uuid == uuid } }?.key
    }

    fun isInQueueLocal(uuid: UUID): Boolean = lock.withLock {
        queues.values.any { queue -> queue.any { it.uuid == uuid } }
    }

    fun getQueueSizeLocal(format: BattleFormat, isRanked: Boolean): Int = lock.withLock {
        queues[format]?.count { it.isRanked == isRanked } ?: 0
    }

    fun getQueueSizeForDisplay(format: BattleFormat, isRanked: Boolean): Int =
        if (ServiceLocator.config.battle.gui.queueCountUseGlobal) getQueueSize(format, isRanked)
        else getQueueSizeLocal(format, isRanked)

    fun addFleePenalty(uuid: UUID, durationSeconds: Long) {
        val endTime = Instant.now().plusSeconds(durationSeconds)
        fleePenalties[uuid] = endTime
        val crossServer = ServiceLocator.crossServerManager
        if (crossServer?.isEnabled == true) {
            crossServer.getRedisManager()?.set("cobbleranked:flee_penalty:$uuid", endTime.epochSecond.toString(), durationSeconds.toInt())
        }
    }

    fun addMatchCooldown(uuid: UUID, durationSeconds: Long) {
        matchCooldowns[uuid] = Instant.now().plusSeconds(durationSeconds)
    }

    fun clearFleePenalty(uuid: UUID) {
        fleePenalties.remove(uuid)
        val crossServer = ServiceLocator.crossServerManager
        if (crossServer?.isEnabled == true) {
            crossServer.getRedisManager()?.del("cobbleranked:flee_penalty:$uuid")
        }
    }

    fun cleanupExpired() {
        val now = Instant.now()
        val server = ServiceLocator.server

        val expiredFleePenalties = fleePenalties.entries
            .filter { now.isAfter(it.value) }
            .map { it.key }
        expiredFleePenalties.forEach { uuid ->
            fleePenalties.remove(uuid)
            val player = server?.playerManager?.getPlayer(uuid) ?: return@forEach
            player.sendMessage(LangService.getText("flee_penalty_expired"), false)
            com.gashi.cobbleranked.presentation.util.SoundUtil.playFleePenaltyExpired(player)
        }

        matchCooldowns.entries.removeIf { now.isAfter(it.value) }
        queueJoinCooldowns.entries.removeIf { now.isAfter(it.value) }
    }

    fun processMatchmaking() = lock.withLock {
        if (ServiceLocator.seasonManager?.isPaused() == true) return@withLock

        val rbEnabled = ServiceLocator.config.battle.randomBattle.enabled
        val enabledFormats = BattleFormat.enabledFormats()
        val formats = buildList {
            addAll(enabledFormats)
            if (rbEnabled) {
                enabledFormats.forEach { f ->
                    add(when (f) {
                        BattleFormat.SINGLES -> BattleFormat.RANDOM_SINGLES
                        BattleFormat.DOUBLES -> BattleFormat.RANDOM_DOUBLES
                        BattleFormat.TRIPLES -> BattleFormat.RANDOM_TRIPLES
                        else -> return@forEach
                    })
                }
            }
        }
        formats.forEach { format ->
            val queue = queues[format] ?: return@forEach
            matchmakingService.findMatch(queue, format)?.let { pair ->
                if (ServiceLocator.battleCoordinator.isInMatch(pair.player1.uuid) ||
                    ServiceLocator.battleCoordinator.isInMatch(pair.player2.uuid)) {
                    CobbleRankedMod.logger.warn("[QueueManager] Skipping match: player already in match (${pair.player1.uuid} vs ${pair.player2.uuid})")
                    queue.removeAll { it.uuid == pair.player1.uuid || it.uuid == pair.player2.uuid }
                    return@forEach
                }
                queue.removeAll { it.uuid == pair.player1.uuid || it.uuid == pair.player2.uuid }
                onMatchFound?.invoke(pair)
            }
        }
    }

    private fun startQueueUpdateTask() {
        updateJob = ServiceLocator.modScope.launch {
            while (isActive) {
                updateQueueDisplay()
                delay(ServiceLocator.config.battle.gui.queueActionBarIntervalSeconds.coerceAtLeast(1) * 1000L)
            }
        }
    }

    private fun updateQueueDisplay() {
        if (!ServiceLocator.config.battle.announcements.showActionbarWhileQueued) return
        val server = ServiceLocator.server ?: return

        val (entries, queueSizeByFormat) = lock.withLock {
            queues.values.flatten() to queues.mapValues { it.value.size }
        }
        val now = Instant.now()

        entries.forEach { entry ->
            val player = server.playerManager.getPlayer(entry.uuid) ?: return@forEach

            val waitTimeSeconds = Duration.between(entry.joinedAt, now).seconds
            val queueSize = queueSizeByFormat[entry.format] ?: 0

            val message = LangService.getText(
                "queue_status_actionbar",
                "{queue_search_seconds}" to waitTimeSeconds.toString(),
                "{queue_size}" to queueSize.toString()
            )

            player.sendMessage(message, true)
        }
    }

    private fun startFleeDecayTask() {
        val decayConfig = ServiceLocator.config.battle.competitive.fleeDecay
        if (!decayConfig.enabled) return

        fleeDecayJob = ServiceLocator.modScope.launch {
            while (isActive) {
                delay(decayConfig.decayIntervalHours.toLong() * 60 * 60 * 1000)
                runFleeDecay(decayConfig.decayRate)
            }
        }
    }

    private suspend fun runFleeDecay(decayRate: Int) {
        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return
        val repo = ServiceLocator.formatStatsRepository ?: return

        val crossServer = ServiceLocator.crossServerManager
        val redis = crossServer?.getRedisManager()
        val lockKey = "cobbleranked:flee_decay_lock"
        val serverId = crossServer?.serverId ?: "single"

        val hasLock = if (crossServer?.isEnabled == true && redis != null) {
            val ttlSeconds = ServiceLocator.config.battle.competitive.fleeDecay.decayIntervalHours * 1800
            redis.tryAcquireLock(lockKey, serverId, ttlSeconds)
        } else true

        if (!hasLock) {
            CobbleRankedMod.logger.debug("[QueueManager] Flee decay skipped - another server holds the lock")
            return
        }

        try {
            repo.decrementFleeCounts(seasonName, decayRate)
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[QueueManager] Flee decay failed: ${e.message}")
        } finally {
            if (crossServer?.isEnabled == true && redis != null) {
                redis.releaseLock(lockKey, serverId)
            }
        }
    }

    fun shutdown() {
        updateJob?.cancel()
        fleeDecayJob?.cancel()
        lock.withLock {
            queues.values.flatMap { it }.forEach { entry ->
                RestrictionService.clear(entry.uuid)
            }
            queues.clear()
            fleePenalties.clear()
            matchCooldowns.clear()
            queueJoinCooldowns.clear()
        }
    }
}
