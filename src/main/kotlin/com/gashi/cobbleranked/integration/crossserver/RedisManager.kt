package com.gashi.cobbleranked.integration.crossserver

import com.gashi.cobbleranked.integration.gashilibs.GashiLibsIntegration
import com.gashi.gashilibs.api.v1.GashiRedis
import com.gashi.gashilibs.api.v1.GashiRedisSubscription
import com.gashi.gashilibs.api.v1.RedisConfig
import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

class RedisManager(
    private val host: String,
    private val port: Int,
    private val password: String?,
    private val database: Int,
    private val useSsl: Boolean
) {
    private val logger = LoggerFactory.getLogger("CobbleRanked-Redis")

    private var redis: GashiRedis? = null
    private var subscription: GashiRedisSubscription? = null
    private val listeners = ConcurrentHashMap<String, RedisMessageListener>()
    private var subscriberJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile private var shuttingDown = false

    companion object {
        private const val CHANNEL_PREFIX = "cobbleranked:"
        const val MATCHMAKING_CHANNEL = "${CHANNEL_PREFIX}matchmaking"
        const val TRANSFER_CHANNEL = "${CHANNEL_PREFIX}transfer"
        const val CACHE_INVALIDATION_CHANNEL = "${CHANNEL_PREFIX}cache_invalidation"
        const val SEASON_CHANNEL = "${CHANNEL_PREFIX}season"

        fun getPlayerLocationKey(playerUuid: String): String = "${CHANNEL_PREFIX}location:$playerUuid"
        fun getPlayerServerKey(playerUuid: String): String = "${CHANNEL_PREFIX}server:$playerUuid"
        fun getQueuePlayerKey(playerUuid: String): String = "${CHANNEL_PREFIX}queue:$playerUuid"
        fun getMatchKey(player1Uuid: String, player2Uuid: String): String =
            "${CHANNEL_PREFIX}match:$player1Uuid:$player2Uuid"
    }

    fun initialize(): Deferred<Unit> = scope.async {
        val config = RedisConfig.builder()
            .host(host)
            .port(port)
            .password(if (password.isNullOrEmpty()) null else password)
            .database(database)
            .useSsl(useSsl)
            .maxPoolSize(50)
            .minIdle(10)
            .timeout(5000)
            .build()

        val client = GashiLibsIntegration.service.redis(config)
        client.ping()
        redis = client
        logger.info("Redis pool initialized: $host:$port")

        startSubscriber()
        logger.info("Redis manager initialized")
    }

    private fun startSubscriber() {
        subscriberJob = scope.launch {
            var retryDelay = 1000L
            val maxRetryDelay = 30000L

            while (isActive && !shuttingDown) {
                try {
                    val client = redis ?: break
                    val sub = client.newSubscription { channel, message ->
                        try {
                            val redisMessage = RedisMessage.deserialize(message) ?: return@newSubscription
                            listeners[channel]?.onMessage(channel, redisMessage)
                        } catch (e: Exception) {
                            logger.error("Error processing Redis message on $channel: ${e.message}")
                        }
                    }
                    subscription = sub
                    retryDelay = 1000L
                    logger.info("Redis subscriber connecting...")
                    sub.runBlocking(MATCHMAKING_CHANNEL, TRANSFER_CHANNEL, CACHE_INVALIDATION_CHANNEL, SEASON_CHANNEL)
                } catch (e: Exception) {
                    if (!shuttingDown) {
                        logger.error("Redis subscriber disconnected, reconnecting in ${retryDelay}ms: ${e.message}")
                        try { subscription?.close() } catch (_: Exception) {}
                        subscription = null
                        delay(retryDelay)
                        retryDelay = (retryDelay * 2).coerceAtMost(maxRetryDelay)
                    }
                }
            }
        }
    }

    fun registerMatchmakingListener(listener: RedisMessageListener) {
        listeners[MATCHMAKING_CHANNEL] = listener
    }

    fun registerTransferListener(listener: RedisMessageListener) {
        listeners[TRANSFER_CHANNEL] = listener
    }

    fun registerCacheInvalidationListener(listener: RedisMessageListener) {
        listeners[CACHE_INVALIDATION_CHANNEL] = listener
    }

    fun registerSeasonListener(listener: RedisMessageListener) {
        listeners[SEASON_CHANNEL] = listener
    }

    fun publishMatchmaking(message: RedisMessage) = publish(MATCHMAKING_CHANNEL, message)
    fun publishTransfer(message: RedisMessage) = publish(TRANSFER_CHANNEL, message)
    fun publishCacheInvalidation(message: RedisMessage) = publish(CACHE_INVALIDATION_CHANNEL, message)
    fun publishSeason(message: RedisMessage) = publish(SEASON_CHANNEL, message)

    private fun publish(channel: String, message: RedisMessage) {
        scope.launch(Dispatchers.IO) {
            try {
                redis?.publish(channel, message.serialize())
            } catch (e: Exception) {
                logger.error("Error publishing to $channel: ${e.message}")
            }
        }
    }

    fun set(key: String, value: String, expirySeconds: Int = 0) {
        try {
            if (expirySeconds > 0) {
                redis?.setex(key, expirySeconds, value)
            } else {
                redis?.set(key, value)
            }
        } catch (e: Exception) {
            logger.error("Error setting key $key: ${e.message}")
        }
    }

    fun get(key: String): String? = try {
        redis?.get(key)
    } catch (e: Exception) {
        logger.error("Error getting key $key: ${e.message}")
        null
    }

    fun delete(key: String) {
        try {
            redis?.del(key)
        } catch (e: Exception) {
            logger.error("Error deleting key $key: ${e.message}")
        }
    }

    fun del(vararg keys: String) {
        try {
            redis?.del(*keys)
        } catch (e: Exception) {
            logger.error("Error deleting keys: ${e.message}")
        }
    }

    fun exists(key: String): Boolean = try {
        redis?.exists(key) ?: false
    } catch (e: Exception) {
        logger.error("Error checking key $key: ${e.message}")
        false
    }

    fun tryAcquireLock(lockKey: String, serverId: String, ttlSeconds: Int): Boolean = try {
        redis?.setIfAbsentWithTtl(lockKey, serverId, ttlSeconds) ?: false
    } catch (e: Exception) {
        logger.error("Error acquiring lock $lockKey: ${e.message}")
        false
    }

    fun releaseLock(lockKey: String, serverId: String): Boolean = try {
        val script = """
            if redis.call("get", KEYS[1]) == ARGV[1] then
                return redis.call("del", KEYS[1])
            else
                return 0
            end
        """.trimIndent()
        (redis?.eval(script, 1, lockKey, serverId) as? Long) == 1L
    } catch (e: Exception) {
        logger.error("Error releasing lock $lockKey: ${e.message}")
        false
    }

    fun getAndDelete(key: String): String? = try {
        val script = """
            local v = redis.call("get", KEYS[1])
            if v then
                redis.call("del", KEYS[1])
            end
            return v
        """.trimIndent()
        redis?.eval(script, 1, key) as? String
    } catch (e: Exception) {
        logger.error("Error getAndDelete $key: ${e.message}")
        null
    }

    fun getLockHolder(lockKey: String): String? = get(lockKey)

    fun zadd(key: String, score: Double, member: String) {
        try {
            redis?.zadd(key, score, member)
        } catch (e: Exception) {
            logger.error("Error zadd $key: ${e.message}")
        }
    }

    fun zrange(key: String, start: Long, stop: Long): Set<String> {
        if (shuttingDown) return emptySet()
        return try {
            redis?.zrange(key, start, stop)?.toCollection(LinkedHashSet()) ?: emptySet()
        } catch (e: Exception) {
            if (!shuttingDown) logger.error("Error zrange $key: ${e.message}")
            emptySet()
        }
    }

    fun zrem(key: String, vararg members: String) {
        try {
            redis?.zrem(key, *members)
        } catch (e: Exception) {
            logger.error("Error zrem $key: ${e.message}")
        }
    }

    fun zcard(key: String): Long = try {
        redis?.zcard(key) ?: 0
    } catch (e: Exception) {
        logger.error("Error zcard $key: ${e.message}")
        0
    }

    fun hset(key: String, field: String, value: String) {
        try {
            redis?.hset(key, field, value)
        } catch (e: Exception) {
            logger.error("Error hset $key: ${e.message}")
        }
    }

    fun hget(key: String, field: String): String? = try {
        redis?.hget(key, field)
    } catch (e: Exception) {
        logger.error("Error hget $key: ${e.message}")
        null
    }

    fun hgetAll(key: String): Map<String, String> = try {
        redis?.hgetAll(key) ?: emptyMap()
    } catch (e: Exception) {
        logger.error("Error hgetAll $key: ${e.message}")
        emptyMap()
    }

    fun expire(key: String, seconds: Int) {
        try {
            redis?.expire(key, seconds)
        } catch (e: Exception) {
            logger.error("Error expire $key: ${e.message}")
        }
    }

    fun setnx(key: String, value: String, expirySeconds: Int): Boolean = try {
        redis?.setIfAbsentWithTtl(key, value, expirySeconds) ?: false
    } catch (e: Exception) {
        logger.error("Error setnx $key: ${e.message}")
        false
    }

    fun isConnected(): Boolean {
        if (shuttingDown) return false
        val client = redis ?: return false
        if (!client.isConnected) return false
        return try {
            client.ping() == "PONG"
        } catch (e: Exception) {
            false
        }
    }

    fun ping(): Boolean {
        return try {
            redis?.ping() == "PONG"
        } catch (e: Exception) {
            logger.error("Redis ping failed: ${e.message}")
            false
        }
    }

    fun close() {
        shuttingDown = true
        try {
            subscription?.close()
        } catch (e: Exception) {
            logger.error("Error closing Pub/Sub subscription: ${e.message}")
        }
        subscription = null
        subscriberJob?.cancel()
        scope.cancel()

        try {
            redis?.close()
        } catch (e: Exception) {
            logger.error("Error closing Redis connection: ${e.message}")
        }
        redis = null
        logger.info("Redis manager closed")
    }
}
