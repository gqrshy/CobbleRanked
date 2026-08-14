package com.gashi.cobbleranked.integration.crossserver

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.infrastructure.config.model.FormatMatchmaking
import org.slf4j.LoggerFactory
import java.util.*

class GlobalQueueManager(
    private val redis: RedisManager,
    private val serverId: String
) {
    private val logger = LoggerFactory.getLogger("CobbleRanked-GlobalQueue")

    companion object {
        private const val QUEUE_KEY_PREFIX = "cobbleranked:queue"
        private const val LOCK_KEY = "cobbleranked:matchmaking_lock"
        private const val PLAYER_DATA_PREFIX = "cobbleranked:player:"
        private const val BATTLE_STATE_PREFIX = "cobbleranked:battle_state:"
        private const val MATCHING_PREFIX = "cobbleranked:matching:"
        private const val MATCHING_TTL_SECONDS = 900
        private const val LOCK_TIMEOUT_SECONDS = 30

        private fun getQueueKey(format: BattleFormat): String =
            "$QUEUE_KEY_PREFIX:${format.name.lowercase()}"
    }

    data class QueueEntry(
        val playerUuid: UUID,
        val playerName: String,
        val serverId: String,
        val joinTime: Long,
        val format: BattleFormat,
        val elo: Int = 1500,
        val isRanked: Boolean = true
    ) {
        fun toRedisMember(): String = "$playerUuid:$serverId:${if (isRanked) "RANKED" else "CASUAL"}"

        companion object {
            fun fromRedisMember(
                member: String,
                playerName: String,
                joinTime: Long,
                format: BattleFormat
            ): QueueEntry {
                val parts = member.split(":", limit = 3)
                require(parts.size >= 2) { "Invalid member format: $member" }
                val isRanked = parts.getOrNull(2) != "CASUAL"
                return QueueEntry(
                    playerUuid = UUID.fromString(parts[0]),
                    playerName = playerName,
                    serverId = parts[1],
                    joinTime = joinTime,
                    format = format,
                    isRanked = isRanked
                )
            }
        }
    }

    data class MatchPair(
        val player1: QueueEntry,
        val player2: QueueEntry
    )

    fun addToQueue(
        playerUuid: UUID,
        playerName: String,
        format: BattleFormat,
        elo: Int = 1500,
        isRanked: Boolean = true
    ): Boolean {
        return try {
            redis.del("match_ready:$playerUuid")
            redis.del("$BATTLE_STATE_PREFIX$playerUuid")
            redis.del("$MATCHING_PREFIX$playerUuid")

            for (f in BattleFormat.entries) {
                val queueKey = getQueueKey(f)
                val members = redis.zrange(queueKey, 0, -1)
                members.firstOrNull { it.startsWith("$playerUuid:") }?.let {
                    redis.zrem(queueKey, it)
                }
            }

            val joinTime = System.currentTimeMillis()
            val entry = QueueEntry(playerUuid, playerName, serverId, joinTime, format, elo, isRanked)
            val playerKey = "$PLAYER_DATA_PREFIX$playerUuid"

            redis.hset(playerKey, "name", playerName)
            redis.hset(playerKey, "server", serverId)
            redis.hset(playerKey, "joinTime", joinTime.toString())
            redis.hset(playerKey, "format", format.name)
            redis.hset(playerKey, "elo", elo.toString())
            redis.hset(playerKey, "isRanked", isRanked.toString())
            redis.expire(playerKey, 3600)

            redis.zadd(getQueueKey(format), joinTime.toDouble(), entry.toRedisMember())
            logger.info("Added $playerName to queue (format: ${format.displayName}, elo: $elo, ranked: $isRanked)")
            true
        } catch (e: Exception) {
            logger.error("Failed to add $playerName to queue: ${e.message}")
            false
        }
    }

    fun removeFromQueue(playerUuid: UUID): Boolean {
        return try {
            var found = false
            for (format in BattleFormat.entries) {
                val queueKey = getQueueKey(format)
                val members = redis.zrange(queueKey, 0, -1)
                members.firstOrNull { it.startsWith("$playerUuid:") }?.let {
                    redis.zrem(queueKey, it)
                    found = true
                }
            }
            if (found) {
                redis.del("$PLAYER_DATA_PREFIX$playerUuid")
                redis.del("$MATCHING_PREFIX$playerUuid")
            }
            found
        } catch (e: Exception) {
            logger.error("Failed to remove $playerUuid from queue: ${e.message}")
            false
        }
    }

    fun getQueueSize(): Long {
        return try {
            BattleFormat.entries.sumOf { redis.zcard(getQueueKey(it)) }
        } catch (e: Exception) {
            logger.error("Failed to get queue size: ${e.message}")
            0
        }
    }

    fun getQueueSizeByFormat(format: BattleFormat): Long {
        return try {
            redis.zcard(getQueueKey(format))
        } catch (e: Exception) {
            logger.error("Failed to get queue size for ${format.name}: ${e.message}")
            0
        }
    }

    fun getQueueSizeByFormatAndType(format: BattleFormat, isRanked: Boolean): Long {
        val suffix = if (isRanked) "RANKED" else "CASUAL"
        return try {
            redis.zrange(getQueueKey(format), 0, -1)
                .count { it.endsWith(":$suffix") }
                .toLong()
        } catch (e: Exception) {
            logger.error("Failed to get queue size for ${format.name} ($suffix): ${e.message}")
            0
        }
    }

    fun isPlayerInQueue(playerUuid: UUID): Boolean {
        return try {
            BattleFormat.entries.any { format ->
                redis.zrange(getQueueKey(format), 0, -1).any { it.startsWith("$playerUuid:") }
            }
        } catch (e: Exception) {
            logger.error("Failed to check queue status: ${e.message}")
            false
        }
    }

    fun getPlayerFormat(playerUuid: UUID): BattleFormat? {
        return try {
            BattleFormat.entries.firstOrNull { format ->
                redis.zrange(getQueueKey(format), 0, -1).any { it.startsWith("$playerUuid:") }
            }
        } catch (e: Exception) {
            logger.error("Failed to get player format: ${e.message}")
            null
        }
    }

    fun tryMatchPlayers(): Optional<MatchPair> {
        if (!acquireLock()) return Optional.empty()

        try {
            for (format in BattleFormat.entries) {
                val queueKey = getQueueKey(format)
                val members = redis.zrange(queueKey, 0, -1)

                val entries = members.mapNotNull { member ->
                    try {
                        getQueueEntry(member)?.takeIf {
                            !redis.exists("$MATCHING_PREFIX${it.playerUuid}")
                        }
                    } catch (e: Exception) {
                        redis.zrem(queueKey, member)
                        null
                    }
                }

                val validEntries = entries.filter { entry ->
                    val hasReadyStatus = redis.get("match_ready:${entry.playerUuid}") == "true"
                    if (hasReadyStatus) {
                        redis.del("match_ready:${entry.playerUuid}")
                        logger.debug("Cleared stale ready status for ${entry.playerName}")
                        false
                    } else {
                        true
                    }
                }

                val rankedPlayers = validEntries.filter { it.isRanked }.sortedBy { it.joinTime }
                val casualPlayers = validEntries.filter { !it.isRanked }.sortedBy { it.joinTime }

                findMatch(rankedPlayers)?.let { return Optional.of(it) }

                findMatch(casualPlayers)?.let { return Optional.of(it) }
            }

            return Optional.empty()
        } catch (e: Exception) {
            logger.error("Error during matchmaking: ${e.message}")
            return Optional.empty()
        } finally {
            releaseLock()
        }
    }

    private fun findMatch(players: List<QueueEntry>): MatchPair? {
        if (players.size < 2) return null

        for (i in players.indices) {
            for (j in i + 1 until players.size) {
                val p1 = players[i]
                val p2 = players[j]

                if (isPlayerInBattle(p1.playerUuid)) {
                    logger.debug("Skipping ${p1.playerName} - in battle state")
                    continue
                }
                if (isPlayerInBattle(p2.playerUuid)) {
                    logger.debug("Skipping ${p2.playerName} - in battle state")
                    continue
                }

                if (!isEloCompatible(p1, p2)) continue

                redis.set("$MATCHING_PREFIX${p1.playerUuid}", "1", MATCHING_TTL_SECONDS)
                redis.set("$MATCHING_PREFIX${p2.playerUuid}", "1", MATCHING_TTL_SECONDS)

                logger.info("Matched: ${p1.playerName} (${p1.elo}) vs ${p2.playerName} (${p2.elo}) (${p1.format.displayName})")
                return MatchPair(p1, p2)
            }
        }
        return null
    }

    private fun getMatchmakingConfig(format: BattleFormat): FormatMatchmaking {
        return ServiceLocator.seasonManager?.currentPreset
            ?.getFormat(format)?.matchmaking
            ?: FormatMatchmaking()
    }

    private fun isEloCompatible(entry1: QueueEntry, entry2: QueueEntry): Boolean {
        val matchmakingConfig = getMatchmakingConfig(entry1.format)

        if (!matchmakingConfig.enforceEloRange) return true

        val eloDiff = Math.abs(entry1.elo - entry2.elo)

        if (eloDiff <= matchmakingConfig.immediateMatchRange) return true

        val now = System.currentTimeMillis()
        val waitTime1 = (now - entry1.joinTime) / 1000
        val waitTime2 = (now - entry2.joinTime) / 1000
        val maxWait = maxOf(waitTime1, waitTime2)

        val expandedRange = matchmakingConfig.getExpandedRange(maxWait)
        return eloDiff <= expandedRange
    }

    private fun getQueueEntry(member: String): QueueEntry? {
        val parts = member.split(":", limit = 3)
        if (parts.size < 2) return null

        val uuid = UUID.fromString(parts[0])
        val playerKey = "$PLAYER_DATA_PREFIX$uuid"

        val data = redis.hgetAll(playerKey)
        if (data.isEmpty()) return null

        val playerName = data["name"] ?: return null
        val joinTimeStr = data["joinTime"] ?: return null
        val formatStr = data["format"]
        val eloStr = data["elo"]
        val isRankedStr = data["isRanked"]

        val format = try {
            if (formatStr != null) BattleFormat.valueOf(formatStr) else BattleFormat.SINGLES
        } catch (e: IllegalArgumentException) {
            BattleFormat.SINGLES
        }

        val elo = eloStr?.toIntOrNull() ?: 1500
        val isRanked = isRankedStr == null || isRankedStr == "true"

        return QueueEntry(
            playerUuid = uuid,
            playerName = playerName,
            serverId = parts[1],
            joinTime = joinTimeStr.toLong(),
            format = format,
            elo = elo,
            isRanked = isRanked
        )
    }

    @Volatile
    private var currentLockValue: String? = null

    private fun acquireLock(): Boolean {
        return try {
            val value = "$serverId:${System.currentTimeMillis()}"
            val acquired = redis.setnx(LOCK_KEY, value, LOCK_TIMEOUT_SECONDS)
            if (acquired) currentLockValue = value
            acquired
        } catch (e: Exception) {
            logger.error("Failed to acquire lock: ${e.message}")
            false
        }
    }

    private fun releaseLock() {
        try {
            currentLockValue?.let { redis.releaseLock(LOCK_KEY, it) }
            currentLockValue = null
        } catch (e: Exception) {
            logger.error("Failed to release lock: ${e.message}")
        }
    }

    fun setPlayerInBattleState(playerUuid: UUID) {
        try {
            redis.set("$BATTLE_STATE_PREFIX$playerUuid", "active", 300)
        } catch (e: Exception) {
            logger.error("Failed to set battle state for $playerUuid: ${e.message}")
        }
    }

    fun clearPlayerBattleState(playerUuid: UUID) {
        try {
            redis.del("$BATTLE_STATE_PREFIX$playerUuid")
        } catch (e: Exception) {
            logger.error("Failed to clear battle state for $playerUuid: ${e.message}")
        }
    }

    fun isPlayerInBattle(playerUuid: UUID): Boolean {
        return try {
            redis.exists("$BATTLE_STATE_PREFIX$playerUuid")
        } catch (e: Exception) {
            false
        }
    }

    fun cleanupStaleEntries() {
        try {
            var removed = 0
            for (format in BattleFormat.entries) {
                val queueKey = getQueueKey(format)
                val members = redis.zrange(queueKey, 0, -1)

                for (member in members) {
                    val parts = member.split(":")
                    if (parts.size >= 2 && parts[1] == serverId) {
                        redis.zrem(queueKey, member)
                        redis.del("$PLAYER_DATA_PREFIX${parts[0]}")
                        removed++
                    }
                }
            }
            if (removed > 0) {
                logger.info("Cleaned up $removed stale entries")
            }
        } catch (e: Exception) {
            logger.error("Failed to cleanup stale entries: ${e.message}")
        }
    }

    fun clearQueue() {
        try {
            BattleFormat.entries.forEach { redis.del(getQueueKey(it)) }
            logger.info("Cleared global queue")
        } catch (e: Exception) {
            logger.error("Failed to clear queue: ${e.message}")
        }
    }
}
