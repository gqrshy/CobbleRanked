package com.gashi.cobbleranked.feature.queue

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.service.MatchPair
import com.gashi.cobbleranked.core.service.MatchmakingService
import com.gashi.cobbleranked.core.service.QueueEntry
import com.gashi.cobbleranked.feature.battle.PairLimit
import com.gashi.cobbleranked.feature.restriction.RestrictionLevel
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import com.gashi.cobbleranked.infrastructure.lang.LangService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    // Last time we broadcast a "someone is searching ranked X" chat alert, per format (anti-spam).
    private val lastQueueAnnouncement = ConcurrentHashMap<BattleFormat, Long>()
    private val lock = ReentrantLock()
    private var lastRedisErrorNotification: Long = 0
    private val NOTIFICATION_COOLDOWN = 300_000L // 5 minutes

    private val cooldownConfig get() = ServiceLocator.config.battle.cooldowns

    // Returns true if the match was actually started (players should leave the queue),
    // false if it could not start (e.g. no arena available) so they stay queued and retry.
    private var onMatchFound: ((MatchPair) -> Boolean)? = null
    private var updateJob: Job? = null
    private var fleeDecayJob: Job? = null
    private var pairLimitJob: Job? = null
    // Search (player + join time) already told why some rivals are skipped.
    private val pairLimitNoticed = ConcurrentHashMap<UUID, Instant>()

    init {
        startPairLimitTask()
        startQueueUpdateTask()
        startFleeDecayTask()
    }

    fun setOnMatchFound(callback: (MatchPair) -> Boolean) {
        onMatchFound = callback
    }

    fun addToQueue(
        playerUuid: UUID,
        format: BattleFormat,
        stats: FormatStats?,
        hasFaintedPokemon: Boolean = false,
        bannedItems: List<String> = emptyList(),
        isRanked: Boolean = true
    ): QueueResult = lock.withLock {
        CobbleRankedMod.logger.debug("[CobbleRanked] addToQueue: player=$playerUuid, format=$format, isRanked=$isRanked")

        // Check for off-season or paused season (only for ranked - casual always allowed)
        val seasonManager = ServiceLocator.seasonManager
        if (isRanked && (seasonManager?.isOffSeason() == true || seasonManager?.isPaused() == true)) {
            return if (seasonManager?.isPaused() == true) {
                QueueResult.Error(LangService.getText("queue_error_season_paused").string)
            } else {
                QueueResult.OffSeason
            }
        }

        if (ServiceLocator.battleCoordinator.isInMatch(playerUuid)) {
            CobbleRankedMod.logger.warn("[CobbleRanked] Rejected queue join: player $playerUuid is already in a match")
            return QueueResult.Error(LangService.getText("queue_error_in_match").string)
        }

        val currentRestriction = RestrictionService.getLevel(playerUuid)
        if (currentRestriction == RestrictionLevel.ARENA) {
            CobbleRankedMod.logger.warn("[CobbleRanked] Rejected queue join: player $playerUuid has ARENA restriction")
            return QueueResult.Error(LangService.getText("queue_error_in_arena").string)
        }

        if (currentRestriction == RestrictionLevel.READY_CHECK) {
            CobbleRankedMod.logger.warn("[CobbleRanked] Rejected queue join: player $playerUuid is in ready check")
            return QueueResult.Error(LangService.getText("queue_error_in_ready_check").string)
        }

        // Global queue: already matched and waiting for a rival travelling from another region.
        if (ServiceLocator.globalQueue?.isBusy(playerUuid) == true) {
            return QueueResult.Error(LangService.getText("queue_error_in_ready_check").string)
        }

        val crossServer = ServiceLocator.crossServerManager
        if (crossServer?.isEnabled == true && crossServer.isBattleServer()
            && !ServiceLocator.config.main.crossServer.allowQueueOnBattleServer) {
            return QueueResult.Error(LangService.getText("queue_error_battle_server").string)
        }

        // Cross-server: Check global queue
        if (crossServer?.isEnabled == true) {
            if (!crossServer.isRedisAvailable()) {
                CobbleRankedMod.logger.error("[CobbleRanked] Cross-server mode enabled but Redis is not available!")
                val now = System.currentTimeMillis()
                if (now - lastRedisErrorNotification > NOTIFICATION_COOLDOWN) {
                    com.gashi.cobbleranked.presentation.notification.AdminNotification.notifyRedisUnavailable()
                    lastRedisErrorNotification = now
                }
                return QueueResult.Error("Redis connection failed - please contact staff")
            }

            if (crossServer.globalQueueManager?.isPlayerInQueue(playerUuid) == true) {
                CobbleRankedMod.logger.warn("[CobbleRanked] Rejected queue join: player $playerUuid already in global queue")
                return QueueResult.AlreadyInQueue
            }
        } else if (isInQueue(playerUuid)) {
            CobbleRankedMod.logger.warn("[CobbleRanked] Rejected queue join: player $playerUuid already in local queue")
            return QueueResult.AlreadyInQueue
        }

        val fleePenaltyEnd = fleePenalties[playerUuid]
        if (fleePenaltyEnd != null && Instant.now().isBefore(fleePenaltyEnd)) {
            val remaining = fleePenaltyEnd.epochSecond - Instant.now().epochSecond
            return QueueResult.FleePenalty(remaining)
        }

        val cooldownEnd = matchCooldowns[playerUuid]
        if (cooldownEnd != null && Instant.now().isBefore(cooldownEnd)) {
            val remaining = cooldownEnd.epochSecond - Instant.now().epochSecond
            return QueueResult.MatchCooldown(remaining)
        }

        // Check queue join cooldown (anti-spam)
        val queueJoinEnd = queueJoinCooldowns[playerUuid]
        if (queueJoinEnd != null && Instant.now().isBefore(queueJoinEnd)) {
            val remaining = (queueJoinEnd.epochSecond - Instant.now().epochSecond).toInt() + 1
            return QueueResult.QueueJoinCooldown(remaining)
        }

        if (hasFaintedPokemon) {
            return QueueResult.FaintedPokemon
        }

        if (bannedItems.isNotEmpty()) {
            return QueueResult.BannedItems(bannedItems)
        }

        val entry = QueueEntry(
            uuid = playerUuid,
            format = format,
            elo = stats?.elo ?: FormatStats.DEFAULT_ELO,
            joinedAt = Instant.now(),
            isRanked = isRanked
        )

        // Cross-server mode: Add to global queue via Redis
        if (crossServer?.isEnabled == true) {
            val playerName = ServiceLocator.server?.playerManager?.getPlayer(playerUuid)?.name?.string ?: "Unknown"
            val globalQueue = crossServer.globalQueueManager
            if (globalQueue != null) {
                val added = globalQueue.addToQueue(playerUuid, playerName, format, entry.elo, isRanked)
                if (!added) {
                    return QueueResult.Error("Failed to join global queue")
                }
            }
            // Also track locally for actionbar display
            queues.getOrPut(format) { mutableListOf() }.add(entry)
        } else {
            // Single-server mode: Use local queue only
            queues.getOrPut(format) { mutableListOf() }.add(entry)
            // Global queue (Kanto + Kalos): also publish the entry so any region can pair it.
            ServiceLocator.globalQueue?.onQueued(
                entry,
                ServiceLocator.server?.playerManager?.getPlayer(playerUuid)?.name?.string ?: "?"
            )
        }

        RestrictionService.setLevel(playerUuid, RestrictionLevel.QUEUE)

        // Instant chat alert when a RANKED player becomes the only one waiting in this format, so
        // potential opponents can hop in and cut the wait. The cooldown inside prevents spam if
        // several players queue at once.
        if (isRanked) {
            val annCfg = ServiceLocator.config.matchmaking.queueAnnouncements
            val rankedWaiting = queues[format]?.count { it.isRanked } ?: 0
            if (annCfg.announceOnJoin && rankedWaiting == 1) announceQueueSearching(format)
        }

        QueueResult.Success(format)
    }

    /**
     * Broadcast a (optionally clickable) chat alert that someone is searching for a ranked match
     * in [format]. Rate-limited per format by the configured reminder interval.
     */
    private fun announceQueueSearching(format: BattleFormat) {
        val cfg = ServiceLocator.config.matchmaking.queueAnnouncements
        if (!cfg.enabled) return
        val now = System.currentTimeMillis()
        val cooldownMs = cfg.reminderIntervalMinutes.coerceAtLeast(1) * 60_000L
        if (now - (lastQueueAnnouncement[format] ?: 0L) < cooldownMs) return
        lastQueueAnnouncement[format] = now

        val server = ServiceLocator.server ?: return
        server.execute {
            val base = LangService.getText("queue_announce_searching", "{battle_format}" to format.displayName)
            val message = if (cfg.clickable) {
                base.copy().styled { style ->
                    style.withClickEvent(net.minecraft.text.ClickEvent(net.minecraft.text.ClickEvent.Action.RUN_COMMAND, cfg.command))
                }
            } else {
                base
            }
            server.playerManager.playerList.forEach { player ->
                // Don't ping players already in a battle; everyone else (idle or queued) sees it.
                if (!ServiceLocator.battleCoordinator.isInMatch(player.uuid)) {
                    player.sendMessage(message)
                }
            }
        }
    }

    /**
     * Periodic reminder: if a ranked format still has someone waiting (longer than the configured
     * minimum), re-broadcast the alert. The per-format cooldown spaces these to the reminder
     * interval. Called once per second from the queue update task.
     */
    private fun maybeAnnounceQueueReminders() {
        val cfg = ServiceLocator.config.matchmaking.queueAnnouncements
        if (!cfg.enabled || cfg.reminderIntervalMinutes <= 0) return
        val nowMs = System.currentTimeMillis()
        val minWaitMs = cfg.minWaitSeconds.coerceAtLeast(0) * 1000L
        val formatsWaiting = lock.withLock {
            queues.entries.mapNotNull { (format, list) ->
                val ranked = list.filter { it.isRanked }
                if (ranked.isEmpty()) return@mapNotNull null
                val oldestWaitMs = ranked.maxOf { nowMs - it.joinedAt.toEpochMilli() }
                if (oldestWaitMs >= minWaitMs) format else null
            }
        }
        formatsWaiting.forEach { announceQueueSearching(it) }
    }

    fun removeFromQueue(uuid: UUID, clearRestriction: Boolean = true, applyQueueJoinCooldown: Boolean = true): Boolean = lock.withLock {
        val removed = queues.values.any { it.removeIf { entry -> entry.uuid == uuid } }

        // Cross-server mode: Also remove from global queue
        val crossServer = ServiceLocator.crossServerManager
        if (crossServer?.isEnabled == true) {
            if (crossServer.isRedisAvailable()) {
                crossServer.globalQueueManager?.removeFromQueue(uuid)
                crossServer.getRedisManager()?.del("match_ready:$uuid")
            } else {
                com.gashi.cobbleranked.CobbleRankedMod.logger.warn("[CobbleRanked] Redis not available, skipping global queue removal for $uuid")
            }
        }

        if (removed) {
            ServiceLocator.globalQueue?.onDequeued(uuid)
            // Apply queue join cooldown to prevent spam (only when manually leaving, not on match found)
            if (applyQueueJoinCooldown) {
                val cooldownSeconds = cooldownConfig.queueJoinCooldownSeconds
                if (cooldownSeconds > 0) {
                    queueJoinCooldowns[uuid] = Instant.now().plusSeconds(cooldownSeconds.toLong())
                }
            }
            if (clearRestriction) {
                // Clear restriction only if at QUEUE level (don't clear if escalated to ARENA during match)
                val currentLevel = RestrictionService.getLevel(uuid)
                if (currentLevel == RestrictionLevel.QUEUE || currentLevel == RestrictionLevel.NONE) {
                    RestrictionService.clear(uuid)
                }
            }
        }
        removed
    }

    /**
     * Check if a player is eligible to join a queue.
     * Returns false if player is in a match or has ARENA/READY_CHECK restriction.
     */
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
        // Cross-server: Check global queue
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
        val local = queues[format]?.count { it.isRanked == isRanked } ?: 0
        // Global queue: players waiting in every region (the snapshot can lag ~1 s behind a local join).
        ServiceLocator.globalQueue?.let { return maxOf(local, it.queueSize(format, isRanked)) }
        local
    }

    /**
     * Global queue: takes ALL of [uuids] out of the local queue for a match, or none of them. Runs under the
     * same lock as [processMatchmaking], so a local pairing can never grab one of them in between. False if
     * any of them is no longer queued or is already in a match. The QUEUE restriction is kept and no join
     * cooldown is applied (they were matched, not leaving).
     */
    fun takeForMatch(uuids: List<UUID>): Boolean = lock.withLock {
        val all = queues.values.flatten()
        if (uuids.any { u -> all.none { it.uuid == u } }) return false
        if (uuids.any { ServiceLocator.battleCoordinator.isInMatch(it) }) return false
        uuids.forEach { u ->
            queues.values.forEach { list -> list.removeIf { it.uuid == u } }
            ServiceLocator.globalQueue?.onDequeued(u)
        }
        true
    }

    /** UUIDs in this server's local queues (the global queue refreshes their shared entries). */
    fun localQueuedPlayers(): List<UUID> = lock.withLock { queues.values.flatMap { list -> list.map { it.uuid } } }

    fun getQueueSize(format: BattleFormat): Int = lock.withLock {
        // Cross-server: Return global queue size
        val crossServer = ServiceLocator.crossServerManager
        if (crossServer?.isEnabled == true) {
            return crossServer.globalQueueManager?.getQueueSizeByFormat(format)?.toInt() ?: 0
        }
        queues[format]?.size ?: 0
    }

    fun getPlayerFormat(uuid: UUID): BattleFormat? = lock.withLock {
        queues.entries.find { (_, entries) -> entries.any { it.uuid == uuid } }?.key
    }

    fun addFleePenalty(uuid: UUID, durationSeconds: Long) {
        fleePenalties[uuid] = Instant.now().plusSeconds(durationSeconds)
    }

    /** 2.4.46 · Seconds left of the player's flee penalty (0: none), read-only for the mod's ranked screen. */
    fun fleePenaltySeconds(uuid: UUID): Long =
        fleePenalties[uuid]?.let { maxOf(0L, it.epochSecond - Instant.now().epochSecond) } ?: 0L

    fun addMatchCooldown(uuid: UUID, durationSeconds: Long) {
        matchCooldowns[uuid] = Instant.now().plusSeconds(durationSeconds)
    }

    fun clearFleePenalty(uuid: UUID) {
        fleePenalties.remove(uuid)
    }

    /**
     * Clean up expired entries from penalty maps to prevent memory leaks.
     */
    fun cleanupExpired() {
        val now = Instant.now()
        val server = ServiceLocator.server

        // Notify players whose flee penalties expired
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
        // Skip matchmaking while season is paused
        if (ServiceLocator.seasonManager?.isPaused() == true) return@withLock

        BattleFormat.enabledFormats().forEach { format ->
            val queue = queues[format] ?: return@forEach
            matchmakingService.findMatch(queue, format)?.let { pair ->
                // Prevent double-match: skip if either player is already in a match
                if (ServiceLocator.battleCoordinator.isInMatch(pair.player1.uuid) ||
                    ServiceLocator.battleCoordinator.isInMatch(pair.player2.uuid)) {
                    CobbleRankedMod.logger.warn("[QueueManager] Skipping match: player already in match (${pair.player1.uuid} vs ${pair.player2.uuid})")
                    queue.removeAll { it.uuid == pair.player1.uuid || it.uuid == pair.player2.uuid }
                    return@forEach
                }
                // FIX (audit A4/matchmaking): do NOT drop players from the queue until the
                // match has actually been created. startMatch returns false when no arena is
                // free; previously both players were silently removed and never re-queued,
                // which on a single-arena server made "two players never match" look like a
                // matchmaking bug. Keep them queued so the next tick retries once an arena frees.
                val started = onMatchFound?.invoke(pair) ?: false
                if (started) {
                    queue.removeAll { it.uuid == pair.player1.uuid || it.uuid == pair.player2.uuid }
                } else {
                    CobbleRankedMod.logger.debug(
                        "[QueueManager] Match could not start (no arena?) — keeping ${pair.player1.uuid} & ${pair.player2.uuid} queued for retry"
                    )
                }
            }
        }
    }

    private fun startQueueUpdateTask() {
        updateJob = ServiceLocator.modScope.launch {
            while (isActive) {
                updateQueueDisplay()
                delay(1000)
            }
        }
    }

    /** Keeps [PairLimit] fresh; every server needs it, any of them may be pairing the shared queue. */
    private fun startPairLimitTask() {
        pairLimitJob = ServiceLocator.modScope.launch {
            while (isActive) {
                PairLimit.refresh()
                delay(PairLimit.REFRESH_MS)
            }
        }
    }

    /** Once per search, after 30 s: explains why the queue may be waiting with a rival in it. */
    private fun maybeExplainPairLimit() {
        val server = ServiceLocator.server ?: return
        val limit = ServiceLocator.config.battle.antiWinTrade
        val waiting = lock.withLock { queues.values.flatMap { it }.toList() }
        pairLimitNoticed.keys.retainAll(waiting.mapTo(HashSet()) { it.uuid })
        // Rivals may be searching from the other region.
        val rivals = waiting + ServiceLocator.globalQueue?.waitingSnapshot.orEmpty()
        val now = Instant.now()
        waiting.forEach { entry ->
            if (Duration.between(entry.joinedAt, now).seconds < 30) return@forEach
            if (pairLimitNoticed[entry.uuid] == entry.joinedAt) return@forEach
            // Only when someone who would otherwise play is being skipped right now.
            if (!PairLimit.skipsAWaitingRival(entry, rivals) { matchmakingService.isEloCompatible(entry, it) }) return@forEach
            pairLimitNoticed[entry.uuid] = entry.joinedAt
            server.execute {
                server.playerManager.getPlayer(entry.uuid)?.sendMessage(
                    net.minecraft.text.Text.literal(
                        "§a[Ranked] §7No te emparejamos con rivales con los que ya jugaste §e${limit.maxMatchesPerPair}§7 " +
                            "partidas en §e${limit.windowHours} h§7. Buscamos a otro."
                    ), false
                )
            }
        }
    }

    private fun updateQueueDisplay() {
        maybeExplainPairLimit()
        // Runs every second; the reminder has its own enabled-check + cooldown so this is cheap.
        maybeAnnounceQueueReminders()
        if (!ServiceLocator.config.battle.announcements.showActionbarWhileQueued) return
        val server = ServiceLocator.server ?: return

        val entries = lock.withLock { queues.values.flatMap { it }.toList() }

        entries.forEach { entry ->
            val player = server.playerManager.getPlayer(entry.uuid) ?: return@forEach

            val waitTimeSeconds = Duration.between(entry.joinedAt, Instant.now()).seconds
            val queueSize = getQueueSize(entry.format)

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

        // Cross-server: acquire Redis lock so only one server runs the decay per interval
        val crossServer = ServiceLocator.crossServerManager
        val redis = crossServer?.getRedisManager()
        val lockKey = "cobbleranked:flee_decay_lock"
        val serverId = crossServer?.serverId ?: "single"

        val hasLock = if (crossServer?.isEnabled == true && redis != null) {
            // TTL = interval hours * 3600 / 2 (half the interval, ensures it expires before next run)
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
        pairLimitJob?.cancel()
        lock.withLock {
            // Clear restrictions for all queued players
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
