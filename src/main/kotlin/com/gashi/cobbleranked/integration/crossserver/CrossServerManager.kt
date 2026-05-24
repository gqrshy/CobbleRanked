package com.gashi.cobbleranked.integration.crossserver

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.feature.arena.ArenaManager
import com.gashi.cobbleranked.feature.restriction.RestrictionLevel
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import com.gashi.cobbleranked.infrastructure.config.model.CrossServerConfig
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.SimpleGui
import com.gashi.cobbleranked.presentation.gui.screen.MatchReadyGui
import com.gashi.cobbleranked.presentation.notification.AdminNotification
import com.google.gson.JsonObject
import kotlinx.coroutines.*
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import org.slf4j.LoggerFactory
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages cross-server matchmaking and player transfers via Redis.
 */
class CrossServerManager(
    private val server: MinecraftServer,
    private val config: CrossServerConfig
) {
    private val logger = LoggerFactory.getLogger("CobbleRanked-CrossServer")

    val isEnabled: Boolean = config.enabled
    val serverId: String = config.serverId
    val battleServer: String = config.battleServer

    private var redisManager: RedisManager? = null
    var globalQueueManager: GlobalQueueManager? = null
        private set

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val localQueuePlayers = ConcurrentHashMap.newKeySet<UUID>()
    private val arrivedPlayers = ConcurrentHashMap<UUID, Long>()
    private val detectedBattleServers = ConcurrentHashMap<String, Long>()
    private val detectedLobbyServers = ConcurrentHashMap<String, Long>()  // Added in 2.0.29

    private val BATTLE_SERVER_LOCK_KEY = "cobbleranked:battle_server_lock"
    private val BATTLE_SERVER_LOCK_TTL = 86400
    private var isBattleServerElected: Boolean = false

    private var matchmakingJob: Job? = null
    private var heartbeatJob: Job? = null
    private var lobbyMonitoringJob: Job? = null  // Added in 2.0.29

    // Arena monitoring fields (added in 2.0.29)
    private var notifiedNoArenas: Boolean = false
    private var lastNotificationTime: Long = 0
    private val NOTIFICATION_COOLDOWN: Long = 30000  // 30 seconds
    private var lastNoArenaLogTime: Long = 0
    private val LOG_COOLDOWN: Long = 60000  // 1 minute

    init {
        if (isEnabled) {
            logger.info("Cross-server mode ENABLED - Server ID: $serverId")

            redisManager = RedisManager(
                host = config.redis.host,
                port = config.redis.port,
                password = config.redis.password.takeIf { it.isNotBlank() },
                database = config.redis.database,
                useSsl = config.redis.useSsl
            )

            VelocityTransfer.register()
            globalQueueManager = GlobalQueueManager(redisManager!!, serverId)

            scope.launch {
                try {
                    redisManager?.initialize()?.await()
                    logger.info("Redis initialized")
                    globalQueueManager?.cleanupStaleEntries()
                    electAsBattleServer()
                } catch (e: Exception) {
                    logger.error("Failed to initialize Redis: ${e.message}")
                    AdminNotification.notifyRedisUnavailable()
                }
            }

            registerListeners()
            startHeartbeat()

            scope.launch {
                delay(3000)
                if (isBattleServer()) {
                    startMatchmakingTask()
                    logger.info("Battle server - matchmaking task started")
                } else {
                    startLobbyMonitoringTask()
                    logger.info("Lobby server - monitoring task started")
                }
            }
        } else {
            logger.info("Cross-server mode DISABLED")
        }
    }

    private fun registerListeners() {
        redisManager?.registerMatchmakingListener { _, message ->
            handleMatchmakingMessage(message)
        }
        redisManager?.registerTransferListener { _, message ->
            handleTransferMessage(message)
        }
        redisManager?.registerCacheInvalidationListener { _, message ->
            handleCacheInvalidation(message)
        }
        redisManager?.registerSeasonListener { _, message ->
            handleSeasonMessage(message)
        }
    }

    private fun handleMatchmakingMessage(message: RedisMessage) {
        when (message.type) {
            RedisMessageType.QUEUE_JOIN -> { /* Notification only */ }
            RedisMessageType.QUEUE_LEAVE -> { /* Notification only */ }
            RedisMessageType.MATCH_FOUND -> handleMatchFound(message)
            RedisMessageType.MATCH_ENDED -> handleMatchEnded(message)
            RedisMessageType.MATCH_CANCELED -> handleMatchCanceled(message)
            RedisMessageType.PLAYER_READY -> handlePlayerReady(message)
            RedisMessageType.SERVER_HEARTBEAT -> handleServerHeartbeat(message)
            else -> { }
        }
    }

    private fun handleTransferMessage(message: RedisMessage) {
        if (message.type == RedisMessageType.TRANSFER_REQUEST) {
            val playerUuid = message.payload.get("player_uuid").asString
            val targetServer = message.payload.get("target_server").asString
            val uuid = UUID.fromString(playerUuid)
            val player = server.playerManager.getPlayer(uuid) ?: return

            // Only skip when this JVM is the destination (player already on battle node).
            // Do not compare to battleServer config on lobby — that wrongly skips Connect to showdown.
            if (targetServer == serverId) {
                logger.info("[Transfer] ${player.name.string} is already on $serverId, skipping transfer")
                maybeStartPendingMatchAfterLocalArrival(uuid)
                return
            }
            logger.info("[Transfer] Transferring ${player.name.string} to $targetServer")
            VelocityTransfer.transferPlayer(player, targetServer)
        }
    }

    private fun shouldOpenMatchReadyGui(): Boolean =
        !isBattleServer() || config.allowQueueOnBattleServer

    private fun handleCacheInvalidation(message: RedisMessage) {
        if (message.type != RedisMessageType.CACHE_INVALIDATE) return
        val formatName = message.payload.get("format")?.asString ?: return
        logger.info("Cache invalidation received for format: $formatName")

        try {
            val format = BattleFormat.valueOf(formatName)
            com.gashi.cobbleranked.feature.leaderboard.LeaderboardCache.invalidate(format)
        } catch (e: IllegalArgumentException) {
            logger.warn("Invalid format in cache invalidation: $formatName")
        }
    }

    private fun handleSeasonMessage(message: RedisMessage) {
        when (message.type) {
            RedisMessageType.SEASON_ROTATED -> {
                val oldSeasonName = message.payload.get("oldSeasonName")?.asString ?: "Unknown"
                val newSeasonName = message.payload.get("newSeasonName")?.asString ?: "Unknown"
                logger.info("Season rotation: $oldSeasonName -> $newSeasonName")

                // Announce season rotation to all players on this lobby server
                server.playerManager.playerList.forEach { player ->
                    if (newSeasonName == "Off-Season") {
                        // Off-season: send single clear message with mailbox info
                        player.sendMessage(LangService.getText("season_broadcast_ended_mailbox",
                            "{season}" to oldSeasonName
                        ))
                    } else {
                        // Season transition: send transition message only
                        player.sendMessage(LangService.getText("season_broadcast_transition",
                            "{old_season}" to oldSeasonName,
                            "{new_season}" to newSeasonName
                        ))
                    }
                }
                logger.info("Announced season rotation to ${server.playerManager.playerList.size} players")
            }
            RedisMessageType.SEASON_PAUSED -> {
                logger.info("Season paused (received from battle server)")
                ServiceLocator.seasonManager?.setStatePaused()
                server.playerManager.playerList.forEach { player ->
                    player.sendMessage(LangService.getText("season_paused_message"))
                }
            }
            RedisMessageType.SEASON_RESUMED -> {
                logger.info("Season resumed (received from battle server)")
                ServiceLocator.seasonManager?.setStateResumed()
                server.playerManager.playerList.forEach { player ->
                    player.sendMessage(LangService.getText("season_resumed_message"))
                }
            }
            else -> {}
        }
    }

    private fun handleMatchFound(message: RedisMessage) {
        val payload = message.payload
        val player1Uuid = UUID.fromString(payload.get("player1_uuid").asString)
        val player2Uuid = UUID.fromString(payload.get("player2_uuid").asString)
        val player1Server = payload.get("player1_server").asString
        val player2Server = payload.get("player2_server").asString
        val targetServer = payload.get("target_server").asString
        val formatStr = payload.get("format")?.asString ?: "SINGLES"
        val isRanked = payload.get("is_ranked")?.asBoolean ?: true

        logger.info("Match found: $player1Uuid vs $player2Uuid -> $targetServer")

        val format = try {
            BattleFormat.valueOf(formatStr)
        } catch (e: IllegalArgumentException) {
            BattleFormat.SINGLES
        }

        if (isBattleServer()) {
            storePendingMatch(player1Uuid, player2Uuid, player1Server, player2Server, format)
            globalQueueManager?.removeFromQueue(player1Uuid)
            globalQueueManager?.removeFromQueue(player2Uuid)
        }

        val p1 = server.playerManager.getPlayer(player1Uuid)
        val p2 = server.playerManager.getPlayer(player2Uuid)

        // Remove from local queue (not global - battle server handles that)
        p1?.let {
            ServiceLocator.queueManager.removeFromQueue(player1Uuid, clearRestriction = false, applyQueueJoinCooldown = false)
            onPlayerLeaveQueue(player1Uuid, clearRestriction = false)
        }
        p2?.let {
            ServiceLocator.queueManager.removeFromQueue(player2Uuid, clearRestriction = false, applyQueueJoinCooldown = false)
            onPlayerLeaveQueue(player2Uuid, clearRestriction = false)
        }

        if (shouldOpenMatchReadyGui()) {
            openMatchReadyFlow(
                player1Uuid = player1Uuid,
                player2Uuid = player2Uuid,
                localPlayer1 = p1,
                localPlayer2 = p2,
                format = format,
                isRanked = isRanked,
                targetServer = targetServer
            )
        }
    }

    private fun openMatchReadyFlow(
        player1Uuid: UUID,
        player2Uuid: UUID,
        localPlayer1: ServerPlayerEntity?,
        localPlayer2: ServerPlayerEntity?,
        format: BattleFormat,
        isRanked: Boolean,
        targetServer: String
    ) {
        scope.launch {
            server.execute {
                localPlayer1?.let { showMatchFoundTitle(it) }
                localPlayer2?.let { showMatchFoundTitle(it) }
            }

            delay(5000)

            server.execute {
                localPlayer1?.let { SimpleGui.forceClearOpeningState(it.uuid) }
                localPlayer2?.let { SimpleGui.forceClearOpeningState(it.uuid) }

                localPlayer1?.closeHandledScreen()
                localPlayer2?.closeHandledScreen()

                localPlayer1?.let { player ->
                    openMatchReadyGuiForPlayer(player, player1Uuid, player2Uuid, format, isRanked, targetServer)
                }

                localPlayer2?.let { player ->
                    openMatchReadyGuiForPlayer(player, player2Uuid, player1Uuid, format, isRanked, targetServer)
                }
            }
        }
    }

    private fun openMatchReadyGuiForPlayer(
        player: ServerPlayerEntity,
        playerUuid: UUID,
        opponentUuid: UUID,
        format: BattleFormat,
        isRanked: Boolean,
        targetServer: String
    ) {
        val level = RestrictionService.getLevel(playerUuid)
        if (level == RestrictionLevel.ARENA || level == RestrictionLevel.READY_CHECK) {
            logger.warn("Skipping MatchReadyGui for ${player.name.string} - has active restriction: $level")
            redisManager?.del("match_ready:$playerUuid", "match_ready:$opponentUuid")
            return
        }
        if (level == RestrictionLevel.QUEUE) {
            RestrictionService.clear(playerUuid)
        }
        val gui = MatchReadyGui(player, opponentUuid, 17, format, isRanked, targetServer)
        gui.open()
        logger.info("Opened MatchReadyGui for ${player.name.string} on $serverId")
    }

    private fun showMatchFoundTitle(player: ServerPlayerEntity) {
        val titleTimes = net.minecraft.network.packet.s2c.play.TitleFadeS2CPacket(10, 100, 10)
        player.networkHandler.sendPacket(titleTimes)

        val title = LangService.getText("match_found_title")
        player.networkHandler.sendPacket(net.minecraft.network.packet.s2c.play.TitleS2CPacket(title))

        com.gashi.cobbleranked.presentation.util.SoundUtil.playMatchFound(player)
    }

    private fun handleMatchEnded(message: RedisMessage) {
        val payload = message.payload
        val player1Uuid = payload.get("player1_uuid").asString
        val player2Uuid = payload.get("player2_uuid").asString
        val player1Server = payload.get("player1_server").asString
        val player2Server = payload.get("player2_server").asString

        logger.info("Match ended: $player1Uuid vs $player2Uuid (p1_server=$player1Server, p2_server=$player2Server)")

        // Clear queue state on non-battle servers when players return
        if (!isBattleServer()) {
            if (player1Server == serverId) {
                ServiceLocator.queueManager.removeFromQueue(UUID.fromString(player1Uuid), clearRestriction = false, applyQueueJoinCooldown = false)
                logger.info("[MatchEnded] Cleared queue state for player1 returning to $serverId")
            }
            if (player2Server == serverId) {
                ServiceLocator.queueManager.removeFromQueue(UUID.fromString(player2Uuid), clearRestriction = false, applyQueueJoinCooldown = false)
                logger.info("[MatchEnded] Cleared queue state for player2 returning to $serverId")
            }
        }

        if (isBattleServer()) {
            RestrictionService.clear(UUID.fromString(player1Uuid))
            RestrictionService.clear(UUID.fromString(player2Uuid))
        }

        scope.launch {
            delay(5000)
            if (isBattleServer()) {
                val p1ServerValid = shouldReturnToLobby(player1Server)
                val p2ServerValid = shouldReturnToLobby(player2Server)

                if (p1ServerValid) {
                    logger.info("[MatchEnded] Transferring player1 to lobby: $player1Server")
                    publishTransferRequest(player1Uuid, player1Server)
                } else {
                    logger.info(
                        "[MatchEnded] Player1 remains on battle server (origin='$player1Server', already handled locally or queue-on-battle)"
                    )
                }

                if (p2ServerValid) {
                    logger.info("[MatchEnded] Transferring player2 to lobby: $player2Server")
                    publishTransferRequest(player2Uuid, player2Server)
                } else {
                    logger.info(
                        "[MatchEnded] Player2 remains on battle server (origin='$player2Server', already handled locally or queue-on-battle)"
                    )
                }

                redisManager?.del("player_origin:$player1Uuid", "player_origin:$player2Uuid")
            }
        }
    }

    private fun handleMatchCanceled(message: RedisMessage) {
        val disconnectedUuid = message.payload.get("disconnected_uuid").asString
        val opponentUuid = UUID.fromString(message.payload.get("opponent_uuid").asString)
        val disconnectedName = message.payload.get("disconnected_name").asString

        logger.info("Match canceled: $disconnectedName disconnected")

        redisManager?.del("pending_match:$disconnectedUuid", "pending_match:$opponentUuid")

        RestrictionService.clear(UUID.fromString(disconnectedUuid))
        RestrictionService.clear(opponentUuid)

        val opponent = server.playerManager.getPlayer(opponentUuid)
        opponent?.let {
            val opponentGui = MatchReadyGui.getGui(opponentUuid)
            if (opponentGui != null && !opponentGui.isClosed()) {
                val opponentWasReady = opponentGui.isPlayerReady()
                opponentGui.onMatchCanceledByOpponentTimeout(opponentWasReady)
                logger.info("Notified opponent ${it.name.string} about match cancellation via Redis")
            }
        }
    }

    private fun handlePlayerReady(message: RedisMessage) {
        if (isBattleServer() && !config.allowQueueOnBattleServer) return

        val playerUuid = UUID.fromString(message.payload.get("player_uuid").asString)
        val opponentUuid = UUID.fromString(message.payload.get("opponent_uuid").asString)

        val p1Ready = redisManager?.get("match_ready:$playerUuid") == "true"
        val p2Ready = redisManager?.get("match_ready:$opponentUuid") == "true"

        if (!p1Ready || !p2Ready) return

        val localPlayer = server.playerManager.getPlayer(playerUuid)
        val localOpponent = server.playerManager.getPlayer(opponentUuid)

        // Battle node only orchestrates when both players are on this server (queue-on-battle).
        // Otherwise the lobby must handle transfer + GUI callbacks — battle must not win the Redis lock.
        if (isBattleServer()) {
            if (localPlayer == null || localOpponent == null) return
            val lockKey = transferLockKey(playerUuid, opponentUuid)
            if (redisManager?.setnx(lockKey, serverId, 30) != true) return

            logger.info("[CrossServer/Battle] Both ready and both online on $serverId")
            redisManager?.del("match_ready:$playerUuid", "match_ready:$opponentUuid")
            handleBothReadyOnBattleServer(playerUuid, opponentUuid, localPlayer, localOpponent)
            return
        }

        val lockKey = transferLockKey(playerUuid, opponentUuid)
        if (redisManager?.setnx(lockKey, serverId, 30) != true) return

        logger.info("Both ready on lobby $serverId, initiating transfer")
        redisManager?.del("match_ready:$playerUuid", "match_ready:$opponentUuid")
        handleBothReadyFromLobby(playerUuid, opponentUuid)
    }

    private fun transferLockKey(playerA: UUID, playerB: UUID): String {
        val sorted = listOf(playerA, playerB).sortedBy { it.toString() }
        return "transfer_lock:${sorted[0]}:${sorted[1]}"
    }

    private fun handleBothReadyFromLobby(playerUuid: UUID, opponentUuid: UUID) {
        // Use configured Velocity battle name (original behavior). resolveTransferTarget() falls back to
        // serverId when battleServer is empty, which would skip transfer on lobby incorrectly.
        if (battleServer.isBlank()) {
            logger.error("[CrossServer] Cannot transfer: battleServer is not configured on lobby $serverId")
            return
        }
        logger.info("Both ready, initiating transfer to $battleServer")
        publishTransferRequest(playerUuid.toString(), battleServer)
        publishTransferRequest(opponentUuid.toString(), battleServer)
        server.execute {
            MatchReadyGui.getGui(playerUuid)?.onOpponentReady()
            MatchReadyGui.getGui(opponentUuid)?.onOpponentReady()
        }
    }

    private fun handleBothReadyOnBattleServer(
        playerUuid: UUID,
        opponentUuid: UUID,
        localPlayer: ServerPlayerEntity,
        localOpponent: ServerPlayerEntity
    ) {
        server.execute {
            MatchReadyGui.getGui(playerUuid)?.onOpponentReady()
            MatchReadyGui.getGui(opponentUuid)?.onOpponentReady()
        }

        logger.info("[CrossServer/Battle] Both players on $serverId — starting pending match")
        schedulePendingMatchStart(
            playerUuid,
            opponentUuid,
            localPlayer.name.string,
            initialDelayMs = 500L
        )
    }

    private fun maybeStartPendingMatchAfterLocalArrival(arrivedPlayerUuid: UUID) {
        if (!isBattleServer()) return

        val matchKey = "pending_match:$arrivedPlayerUuid"
        if (redisManager?.hget(matchKey, "match_id") == null) return

        val player1Str = redisManager?.hget(matchKey, "player1") ?: return
        val player2Str = redisManager?.hget(matchKey, "player2") ?: return
        val player1Uuid = UUID.fromString(player1Str)
        val player2Uuid = UUID.fromString(player2Str)

        val p1 = server.playerManager.getPlayer(player1Uuid)
        val p2 = server.playerManager.getPlayer(player2Uuid)
        if (p1 != null && p2 != null) {
            val name = server.playerManager.getPlayer(arrivedPlayerUuid)?.name?.string ?: arrivedPlayerUuid.toString()
            schedulePendingMatchStart(player1Uuid, player2Uuid, name, initialDelayMs = 500L)
        }
    }

    private fun handleServerHeartbeat(message: RedisMessage) {
        val remoteServerId = message.payload.get("server_id").asString
        if (remoteServerId == serverId) return

        val isBattle = message.payload.get("is_battle_server")?.asBoolean ?: false
        val isLobby = !isBattle

        if (isBattle) {
            detectedBattleServers[remoteServerId] = System.currentTimeMillis()
            detectedBattleServers.entries.removeIf {
                System.currentTimeMillis() - it.value > 120000
            }
        }

        if (isLobby) {
            detectedLobbyServers[remoteServerId] = System.currentTimeMillis()
            detectedLobbyServers.entries.removeIf {
                System.currentTimeMillis() - it.value > 120000
            }
        }
    }

    // === Queue Management ===

    fun onPlayerJoinQueue(player: ServerPlayerEntity) {
        localQueuePlayers.add(player.uuid)
        // Apply QUEUE restrictions on lobby server
        RestrictionService.setLevel(player.uuid, RestrictionLevel.QUEUE)

        if (isEnabled) {
            val payload = JsonObject().apply {
                addProperty("player_uuid", player.uuid.toString())
                addProperty("player_name", player.name.string)
                addProperty("server_id", serverId)
            }
            redisManager?.publishMatchmaking(RedisMessage(RedisMessageType.QUEUE_JOIN, payload))
        }
    }

    fun onPlayerLeaveQueue(playerUuid: UUID, clearRestriction: Boolean = true) {
        localQueuePlayers.remove(playerUuid)
        // Clear restrictions only if not transitioning to arena
        if (clearRestriction) {
            val currentLevel = RestrictionService.getLevel(playerUuid)
            if (currentLevel == RestrictionLevel.QUEUE || currentLevel == RestrictionLevel.NONE) {
                RestrictionService.clear(playerUuid)
            }
        }

        if (isEnabled) {
            val payload = JsonObject().apply {
                addProperty("player_uuid", playerUuid.toString())
                addProperty("server_id", serverId)
            }
            redisManager?.publishMatchmaking(RedisMessage(RedisMessageType.QUEUE_LEAVE, payload))
        }
    }

    // === Publishing ===

    fun publishMatchFound(
        player1: UUID,
        player2: UUID,
        player1Server: String,
        player2Server: String,
        targetServer: String,
        format: BattleFormat,
        isRanked: Boolean = true
    ) {
        if (!isEnabled) return

        redisManager?.del("match_ready:$player1")
        redisManager?.del("match_ready:$player2")

        val payload = JsonObject().apply {
            addProperty("player1_uuid", player1.toString())
            addProperty("player2_uuid", player2.toString())
            addProperty("player1_server", player1Server)
            addProperty("player2_server", player2Server)
            addProperty("target_server", targetServer)
            addProperty("format", format.name)
            addProperty("is_ranked", isRanked)
        }
        redisManager?.publishMatchmaking(RedisMessage(RedisMessageType.MATCH_FOUND, payload))
    }

    fun publishMatchEnded(player1: UUID, player2: UUID, player1Server: String, player2Server: String) {
        if (!isEnabled) return
        val payload = JsonObject().apply {
            addProperty("player1_uuid", player1.toString())
            addProperty("player2_uuid", player2.toString())
            addProperty("player1_server", player1Server)
            addProperty("player2_server", player2Server)
        }
        redisManager?.publishMatchmaking(RedisMessage(RedisMessageType.MATCH_ENDED, payload))
    }

    fun publishSeasonPaused() {
        if (!isEnabled) return
        redisManager?.publishMatchmaking(RedisMessage(RedisMessageType.SEASON_PAUSED, JsonObject()))
    }

    fun publishSeasonResumed() {
        if (!isEnabled) return
        redisManager?.publishMatchmaking(RedisMessage(RedisMessageType.SEASON_RESUMED, JsonObject()))
    }

    fun publishMatchCanceled(disconnectedPlayer: UUID, opponentPlayer: UUID, disconnectedName: String, reason: String = "disconnect") {
        if (!isEnabled) return
        val payload = JsonObject().apply {
            addProperty("disconnected_uuid", disconnectedPlayer.toString())
            addProperty("disconnected_name", disconnectedName)
            addProperty("opponent_uuid", opponentPlayer.toString())
            addProperty("reason", reason)
        }
        redisManager?.publishMatchmaking(RedisMessage(RedisMessageType.MATCH_CANCELED, payload))
    }

    fun publishPlayerReady(playerUuid: UUID, opponentUuid: UUID) {
        if (!isEnabled) return
        redisManager?.set("match_ready:$playerUuid", "true", 30)
        val payload = JsonObject().apply {
            addProperty("player_uuid", playerUuid.toString())
            addProperty("opponent_uuid", opponentUuid.toString())
        }
        redisManager?.publishMatchmaking(RedisMessage(RedisMessageType.PLAYER_READY, payload))
    }

    private fun publishTransferRequest(playerUuid: String, targetServer: String) {
        if (targetServer.isEmpty()) {
            return
        }
        val payload = JsonObject().apply {
            addProperty("player_uuid", playerUuid)
            addProperty("target_server", targetServer)
        }
        redisManager?.publishTransfer(RedisMessage(RedisMessageType.TRANSFER_REQUEST, payload))
    }

    // === Battle Server ===

    fun isBattleServer(): Boolean {
        if (!isEnabled) return false
        return if (isBattleServerElected) true else (battleServer.isNotEmpty() && serverId == battleServer)
    }

    private suspend fun electAsBattleServer(): Boolean {
        if (battleServer.isNotEmpty()) {
            logger.info("Configured as lobby server, skipping election")
            return false
        }

        delay(1000)

        val currentHolder = redisManager?.getLockHolder(BATTLE_SERVER_LOCK_KEY)
        if (currentHolder == serverId) {
            logger.info("Re-elected as battle server (existing lock)")
            isBattleServerElected = true
            return true
        }

        val acquired = redisManager?.tryAcquireLock(BATTLE_SERVER_LOCK_KEY, serverId, BATTLE_SERVER_LOCK_TTL) ?: false
        if (acquired) {
            logger.info("Elected as battle server")
            isBattleServerElected = true
        } else {
            logger.info("Not elected as battle server (holder: $currentHolder)")
        }
        return acquired
    }

    // === Pending Match Management ===

    private fun storePendingMatch(
        player1: UUID,
        player2: UUID,
        player1Server: String,
        player2Server: String,
        format: BattleFormat
    ) {
        if (!isEnabled || redisManager == null) return

        val matchId = UUID.randomUUID().toString()
        val timeoutSeconds = 1800 // 30 minutes

        listOf(player1 to Pair(player1Server, player2Server), player2 to Pair(player2Server, player1Server))
            .forEach { (uuid, servers) ->
                val key = "pending_match:$uuid"
                redisManager?.apply {
                    hset(key, "match_id", matchId)
                    hset(key, "player1", player1.toString())
                    hset(key, "player2", player2.toString())
                    hset(key, "my_server", servers.first)
                    hset(key, "opponent_server", servers.second)
                    hset(key, "format", format.name)
                    hset(key, "status", "waiting")
                    expire(key, timeoutSeconds)
                }
            }

        logger.info("Stored pending match: $player1 vs $player2")
    }

    fun onPlayerJoinBattleServer(player: ServerPlayerEntity) {
        if (!isBattleServer()) return

        val uuid = player.uuid
        val matchKey = "pending_match:$uuid"

        val matchId = redisManager?.hget(matchKey, "match_id") ?: run {
            logger.info("[CrossServer] ${player.name.string} joined battle server but no pending_match found")
            return
        }
        val player1Str = redisManager?.hget(matchKey, "player1") ?: return
        val player2Str = redisManager?.hget(matchKey, "player2") ?: return
        val formatStr = redisManager?.hget(matchKey, "format") ?: return

        logger.info("[CrossServer] ${player.name.string} arrived with pending match: id=$matchId, p1=$player1Str, p2=$player2Str, format=$formatStr")

        RestrictionService.setLevel(uuid, RestrictionLevel.ARENA)

        schedulePendingMatchStart(
            player1Uuid = UUID.fromString(player1Str),
            player2Uuid = UUID.fromString(player2Str),
            triggeredBy = player.name.string,
            initialDelayMs = 1000L
        )
    }

    private fun schedulePendingMatchStart(
        player1Uuid: UUID,
        player2Uuid: UUID,
        triggeredBy: String,
        initialDelayMs: Long
    ) {
        val player1Str = player1Uuid.toString()
        val player2Str = player2Uuid.toString()
        val matchKey = "pending_match:$player1Str"
        val matchId = redisManager?.hget(matchKey, "match_id")
            ?: redisManager?.hget("pending_match:$player2Str", "match_id")
            ?: return
        val formatStr = redisManager?.hget(matchKey, "format")
            ?: redisManager?.hget("pending_match:$player2Str", "format")
            ?: return

        val format = try {
            BattleFormat.valueOf(formatStr)
        } catch (e: IllegalArgumentException) {
            logger.warn("Invalid format in pending match: $formatStr")
            return
        }

        RestrictionService.setLevel(player1Uuid, RestrictionLevel.ARENA)
        RestrictionService.setLevel(player2Uuid, RestrictionLevel.ARENA)

        logger.info("[CrossServer] Scheduling pending match $matchId (triggered by $triggeredBy)")

        scope.launch {
            delay(initialDelayMs)

            var attempts = 0
            val maxAttempts = 22
            var foundBoth = false

            while (attempts < maxAttempts && !foundBoth) {
                delay(250)
                attempts++

                val p1 = server.playerManager.getPlayer(player1Uuid)
                val p2 = server.playerManager.getPlayer(player2Uuid)

                val p1Status = p1?.name?.string ?: "NOT_FOUND"
                val p2Status = p2?.name?.string ?: "NOT_FOUND"
                logger.info("[CrossServer] Attempt $attempts/$maxAttempts (triggered by $triggeredBy) - P1=$p1Status, P2=$p2Status")

                if (p1 != null && p2 != null) {
                    foundBoth = true
                    logger.info("[CrossServer] Both players found after ${attempts * 250}ms")

                    val lockKey = "match_started:$matchId"
                    val acquired = redisManager?.setnx(lockKey, "true", 300) ?: false

                    if (!acquired) {
                        logger.info("[CrossServer] Match already started by another thread, skipping")
                        return@launch
                    }

                    logger.info("[CrossServer] Acquired match start lock, proceeding...")

                    val origin1 = redisManager?.hget("pending_match:$player1Str", "my_server")
                    val origin2 = redisManager?.hget("pending_match:$player2Str", "my_server")

                    if (!origin1.isNullOrBlank()) {
                        redisManager?.set("player_origin:$player1Str", origin1, 3600)
                    } else {
                        logger.error("[CrossServer] Invalid origin for player1: my_server=$origin1")
                    }

                    if (!origin2.isNullOrBlank()) {
                        redisManager?.set("player_origin:$player2Str", origin2, 3600)
                    } else {
                        logger.error("[CrossServer] Invalid origin for player2: my_server=$origin2")
                    }

                    redisManager?.del("pending_match:$player1Str", "pending_match:$player2Str")

                    startMatchForCrossServerPlayers(p1, p2, format)
                }
            }

            if (!foundBoth) {
                val p1FinalStatus = if (server.playerManager.getPlayer(player1Uuid) != null) "FOUND" else "NOT_FOUND"
                val p2FinalStatus = if (server.playerManager.getPlayer(player2Uuid) != null) "FOUND" else "NOT_FOUND"
                logger.warn("[CrossServer] Failed to find both players after $maxAttempts attempts - P1($player1Uuid)=$p1FinalStatus, P2($player2Uuid)=$p2FinalStatus")
                logger.warn("[CrossServer] Triggered by $triggeredBy")
                redisManager?.del("pending_match:$player1Str", "pending_match:$player2Str")
                RestrictionService.clear(player1Uuid)
                RestrictionService.clear(player2Uuid)
            }
        }
    }

    private suspend fun startMatchForCrossServerPlayers(
        p1: ServerPlayerEntity,
        p2: ServerPlayerEntity,
        format: BattleFormat
    ) {
        try {
            val seasonName = ServiceLocator.getCurrentSeasonName()
            val stats1 = ServiceLocator.formatStatsRepository.find(p1.uuid, format, seasonName)
            val stats2 = ServiceLocator.formatStatsRepository.find(p2.uuid, format, seasonName)

            val elo1 = stats1?.elo ?: com.gashi.cobbleranked.core.model.player.FormatStats.DEFAULT_ELO
            val elo2 = stats2?.elo ?: com.gashi.cobbleranked.core.model.player.FormatStats.DEFAULT_ELO

            val pair = com.gashi.cobbleranked.core.service.MatchPair(
                player1 = com.gashi.cobbleranked.core.service.QueueEntry(
                    uuid = p1.uuid,
                    format = format,
                    elo = elo1,
                    joinedAt = java.time.Instant.now(),
                    isRanked = true
                ),
                player2 = com.gashi.cobbleranked.core.service.QueueEntry(
                    uuid = p2.uuid,
                    format = format,
                    elo = elo2,
                    joinedAt = java.time.Instant.now(),
                    isRanked = true
                )
            )

            server.execute {
                val match = ServiceLocator.battleCoordinator.startMatchDirectly(pair)
                if (match != null) {
                    logger.info("[CrossServer] Match started: ${p1.name.string} vs ${p2.name.string}, ID: ${match.id}")
                } else {
                    logger.error("[CrossServer] Failed to start match (no available arenas)")
                    val origin1 = getPlayerOriginServer(p1.uuid)
                    val origin2 = getPlayerOriginServer(p2.uuid)

                    if (origin1 != null && origin1 != serverId) {
                        logger.info("[CrossServer] Returning ${p1.name.string} to lobby $origin1")
                        VelocityTransfer.transferPlayer(p1, origin1)
                    } else {
                        RestrictionService.clear(p1.uuid)
                    }

                    if (origin2 != null && origin2 != serverId) {
                        logger.info("[CrossServer] Returning ${p2.name.string} to lobby $origin2")
                        VelocityTransfer.transferPlayer(p2, origin2)
                    } else {
                        RestrictionService.clear(p2.uuid)
                    }

                    redisManager?.del("player_origin:${p1.uuid}", "player_origin:${p2.uuid}")
                }
            }
        } catch (e: Exception) {
            logger.error("[CrossServer] Error starting match: ${e.message}", e)
            RestrictionService.clear(p1.uuid)
            RestrictionService.clear(p2.uuid)
            redisManager?.del("player_origin:${p1.uuid}", "player_origin:${p2.uuid}")
        }
    }

    // === Origin Server Tracking ===

    fun getPlayerOriginServer(playerUuid: UUID): String? {
        val origin = redisManager?.get("player_origin:$playerUuid")
        if (!origin.isNullOrBlank() && origin != serverId && origin != battleServer) {
            logger.warn("[CrossServer] Unexpected origin server for $playerUuid: '$origin' (expected serverId='$serverId', battleServer='$battleServer')")
        }
        return origin
    }

    fun setPlayerOriginServer(playerUuid: UUID, originServer: String) {
        redisManager?.set("player_origin:$playerUuid", originServer, 3600)
    }

    // === Periodic Tasks ===

    private fun startMatchmakingTask() {
        matchmakingJob = scope.launch {
            delay(2000)
            while (isActive) {
                try {
                    // Skip matchmaking while season is paused
                    if (ServiceLocator.seasonManager?.isPaused() == true) {
                        delay(2000)
                        continue
                    }

                    val availableArenaCount = getAvailableArenaCount()
                    if (availableArenaCount > 0) {
                        // Reset notification flag when arenas are available
                        notifiedNoArenas = false
                        globalQueueManager?.tryMatchPlayers()?.ifPresent { match ->
                            // Determine target server: use configured battleServer or this server if elected
                            val target = when {
                                battleServer.isNotEmpty() -> battleServer
                                isBattleServerElected -> serverId
                                else -> {
                                    logger.error("[Matchmaking] Cannot determine battle server for transfer!")
                                    return@ifPresent
                                }
                            }
                            publishMatchFound(
                                match.player1.playerUuid,
                                match.player2.playerUuid,
                                match.player1.serverId,
                                match.player2.serverId,
                                target,
                                match.player1.format,
                                match.player1.isRanked
                            )
                        }
                    } else {
                        val now = System.currentTimeMillis()
                        // Only notify if haven't notified recently or cooldown expired
                        if (!notifiedNoArenas || now - lastNotificationTime > NOTIFICATION_COOLDOWN) {
                            val globalQueueSize = globalQueueManager?.getQueueSize() ?: 0L
                            if (globalQueueSize >= 2) {
                                AdminNotification.notifyNoArenas()
                                notifiedNoArenas = true
                                lastNotificationTime = now
                                logger.warn("[Matchmaking] No arenas available but $globalQueueSize players in queue")
                            }
                        }
                        logger.debug("[Matchmaking] No arenas available, skipping matchmaking iteration")
                    }
                } catch (e: Exception) {
                    logger.error("Matchmaking error: ${e.message}")
                    val errorMsg = e.message ?: "Unknown error"
                    AdminNotification.notifyMatchmakingError(errorMsg)
                }
                delay(2000)
            }
        }
    }

    /**
     * Start lobby server monitoring task.
     */
    private fun startLobbyMonitoringTask() {
        lobbyMonitoringJob = scope.launch {
            delay(5000)
            while (isActive) {
                try {
                    val globalQueueSize = globalQueueManager?.getQueueSize() ?: 0L

                    if (globalQueueSize >= 2) {
                        // Read arena stats from Redis
                        val availableArenas = redisManager?.get("available_arenas")?.toIntOrNull()
                        val totalArenas = redisManager?.get("total_arenas")?.toIntOrNull()

                        if (availableArenas == null || availableArenas <= 0) {
                            val now = System.currentTimeMillis()

                            if (!notifiedNoArenas || now - lastNotificationTime > NOTIFICATION_COOLDOWN) {
                                if (totalArenas == null || totalArenas == 0) {
                                    // No arenas configured
                                    AdminNotification.notifyNoArenas()
                                } else {
                                    // All arenas are full
                                    AdminNotification.notifyArenasFull(globalQueueSize)
                                }
                                notifiedNoArenas = true
                                lastNotificationTime = now
                                logger.warn("[LobbyMonitor] $globalQueueSize players waiting but no arenas available (total: $totalArenas, available: $availableArenas)")
                            }
                        } else {
                            notifiedNoArenas = false
                        }
                    }
                } catch (e: Exception) {
                    logger.error("Lobby monitoring error: ${e.message}")
                }
                delay(5000)  // Check every 5 seconds
            }
        }
    }

    /**
     * Get the number of available arenas.
     */
    private fun getAvailableArenaCount(): Int {
        if (!isBattleServer()) {
            val count = getRedisManager()?.get("available_arenas")?.toIntOrNull()
            if (count == null || count < 0) {
                logger.debug("[Matchmaking] Arena count not available in Redis, assuming 0")
                return 0
            }
            return count
        }

        val stats = ServiceLocator.arenaManager.getStatistics()
        getRedisManager()?.set("available_arenas", stats.available.toString(), 5)
        getRedisManager()?.set("total_arenas", stats.total.toString(), 10)

        val now = System.currentTimeMillis()
        when {
            stats.total == 0 && stats.available == 0 -> {
                if (now - lastNoArenaLogTime > LOG_COOLDOWN) {
                    logger.warn("[Matchmaking] No arenas configured on battle server!")
                    lastNoArenaLogTime = now
                }
            }
            stats.available == 0 && stats.inUse > 0 -> {
                if (now - lastNoArenaLogTime > LOG_COOLDOWN) {
                    logger.debug("[Matchmaking] All arenas occupied: ${stats.inUse}/${stats.total}")
                    lastNoArenaLogTime = now
                }
            }
            else -> {
                lastNoArenaLogTime = 0L
            }
        }

        return stats.available
    }

    /**
     * Check if Redis is available.
     */
    fun isRedisAvailable(): Boolean {
        return try {
            redisManager?.ping() ?: false
        } catch (e: Exception) {
            logger.warn("Redis availability check failed: ${e.message}")
            false
        }
    }

    /**
     * Whether the player should be sent back to a lobby via Velocity after a battle on this node.
     * False when they queued on the battle server (origin is this [serverId] or empty).
     */
    fun shouldReturnToLobby(originServer: String): Boolean {
        if (originServer.isBlank()) return false
        return isValidTarget(originServer, detectedLobbyServers.keys)
    }
    /**
     * Check if a target server is valid for proxy transfer (known lobby, not this battle node).
     */
    private fun isValidTarget(serverName: String, knownServers: Set<String>): Boolean {
        if (serverName.isEmpty() || serverName == serverId) {
            return false
        }
        return knownServers.contains(serverName) || !detectedBattleServers.containsKey(serverName)
    }

    /**
     * Handle the case when no arenas are available.
     */
    private fun handleNoArenasAvailable() {
        val now = System.currentTimeMillis()

        if (now - lastNoArenaLogTime >= LOG_COOLDOWN) {
            logger.warn("No arenas available for matchmaking - all arenas are occupied")
            lastNoArenaLogTime = now
        }

        if (now - lastNotificationTime >= NOTIFICATION_COOLDOWN) {
            logger.warn("All arenas occupied for extended period - check for stuck matches")
            lastNotificationTime = now
            notifiedNoArenas = true
        }
    }

    private fun startHeartbeat() {
        heartbeatJob = scope.launch {
            delay(5000)
            var count = 0
            while (isActive) {
                try {
                    sendHeartbeat()
                    count++
                    if (count % 120 == 0 && isBattleServerElected) {
                        redisManager?.tryAcquireLock(BATTLE_SERVER_LOCK_KEY, serverId, BATTLE_SERVER_LOCK_TTL)
                    }
                } catch (e: Exception) {
                    logger.error("Heartbeat error: ${e.message}")
                }
                delay(30000)
            }
        }
    }

    private fun sendHeartbeat() {
        val payload = JsonObject().apply {
            addProperty("server_id", serverId)
            addProperty("player_count", server.currentPlayerCount)
            addProperty("queue_count", localQueuePlayers.size)
            addProperty("is_battle_server", isBattleServer())
        }
        redisManager?.publishMatchmaking(RedisMessage(RedisMessageType.SERVER_HEARTBEAT, payload))
    }

    // === Accessors ===

    fun getRedisManager(): RedisManager? = redisManager

    fun getGlobalQueueSize(format: BattleFormat): Int {
        return redisManager?.zcard("cobbleranked:queue:${format.name.lowercase()}")?.toInt() ?: 0
    }

    fun getGlobalQueueSize(): Int {
        return BattleFormat.entries.filter { !it.isRandomBattle }.sumOf { getGlobalQueueSize(it) }
    }

    // === Shutdown ===

    fun shutdown() {
        // Clear restrictions for all local queued players
        localQueuePlayers.forEach { uuid ->
            RestrictionService.clear(uuid)
        }
        localQueuePlayers.clear()

        if (isBattleServerElected) {
            redisManager?.releaseLock(BATTLE_SERVER_LOCK_KEY, serverId)
            isBattleServerElected = false
        }

        matchmakingJob?.cancel()
        heartbeatJob?.cancel()
        lobbyMonitoringJob?.cancel()  // Added in 2.0.29
        scope.cancel()
        redisManager?.close()
        logger.info("Cross-server manager shut down")
    }
}
