package com.gashi.cobbleranked.integration.crossserver

import kotlinx.coroutines.*
import org.slf4j.LoggerFactory
import com.gashi.shaded.jedis.Jedis
import com.gashi.shaded.jedis.JedisPool
import com.gashi.shaded.jedis.JedisPoolConfig
import com.gashi.shaded.jedis.JedisPubSub
import com.gashi.shaded.jedis.params.SetParams
import java.util.concurrent.ConcurrentHashMap

/**
 * Redis connection manager for cross-server communication
 */
class RedisManager(
    private val host: String,
    private val port: Int,
    private val password: String?,
    private val database: Int,
    private val useSsl: Boolean
) {
    private val logger = LoggerFactory.getLogger("CobbleRanked-Redis")

    private var jedisPool: JedisPool? = null
    private var activeSubJedis: Jedis? = null
    private val listeners = ConcurrentHashMap<String, RedisMessageListener>()
    private var subscriberJob: Job? = null
    private var pubSub: JedisPubSub? = null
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
        val poolConfig = JedisPoolConfig().apply {
            maxTotal = 50
            maxIdle = 20
            minIdle = 10
            testOnBorrow = true
            testOnReturn = true
            testWhileIdle = true
        }

        jedisPool = if (!password.isNullOrEmpty()) {
            JedisPool(poolConfig, host, port, 5000, password, database, useSsl)
        } else {
            JedisPool(poolConfig, host, port, 5000, null, database, useSsl)
        }

        jedisPool?.resource?.use { it.ping() }
        logger.info("Redis pool initialized: $host:$port")

        startSubscriber()
        logger.info("Redis manager initialized")
    }

    /**
     * Create a new Jedis connection for pub/sub use.
     */
    private fun createPubSubConnection(): Jedis {
        return if (!password.isNullOrEmpty()) {
            Jedis(host, port, 5000, useSsl).apply {
                auth(password)
                select(database)
            }
        } else {
            Jedis(host, port, 5000, useSsl).apply {
                select(database)
            }
        }
    }

    private fun startSubscriber() {
        subscriberJob = scope.launch {
            var retryDelay = 1000L
            val maxRetryDelay = 30000L

            while (isActive && !shuttingDown) {
                try {
                    pubSub = object : JedisPubSub() {
                        override fun onMessage(channel: String, message: String) {
                            try {
                                val redisMessage = RedisMessage.deserialize(message) ?: return
                                listeners[channel]?.onMessage(channel, redisMessage)
                            } catch (e: Exception) {
                                logger.error("Error processing Redis message on $channel: ${e.message}")
                            }
                        }
                    }

                    val subJedis = createPubSubConnection()
                    activeSubJedis = subJedis
                    retryDelay = 1000L  // Reset on successful connection
                    logger.info("Redis subscriber connecting...")
                    subJedis.subscribe(pubSub, MATCHMAKING_CHANNEL, TRANSFER_CHANNEL, CACHE_INVALIDATION_CHANNEL, SEASON_CHANNEL)
                } catch (e: Exception) {
                    if (!shuttingDown) {
                        logger.error("Redis subscriber disconnected, reconnecting in ${retryDelay}ms: ${e.message}")
                        try { activeSubJedis?.close() } catch (_: Exception) {}
                        activeSubJedis = null
                        delay(retryDelay)
                        retryDelay = (retryDelay * 2).coerceAtMost(maxRetryDelay)
                    }
                }
            }
        }
    }

    // === Listener Registration ===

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

    // === Publishing ===

    fun publishMatchmaking(message: RedisMessage) = publish(MATCHMAKING_CHANNEL, message)
    fun publishTransfer(message: RedisMessage) = publish(TRANSFER_CHANNEL, message)
    fun publishCacheInvalidation(message: RedisMessage) = publish(CACHE_INVALIDATION_CHANNEL, message)
    fun publishSeason(message: RedisMessage) = publish(SEASON_CHANNEL, message)

    private fun publish(channel: String, message: RedisMessage) {
        scope.launch(Dispatchers.IO) {
            try {
                jedisPool?.resource?.use { jedis ->
                    jedis.publish(channel, message.serialize())
                }
            } catch (e: Exception) {
                logger.error("Error publishing to $channel: ${e.message}")
            }
        }
    }

    // === Basic Operations ===

    fun set(key: String, value: String, expirySeconds: Int = 0) {
        try {
            jedisPool?.resource?.use { jedis ->
                if (expirySeconds > 0) {
                    jedis.setex(key, expirySeconds.toLong(), value)
                } else {
                    jedis.set(key, value)
                }
            }
        } catch (e: Exception) {
            logger.error("Error setting key $key: ${e.message}")
        }
    }

    fun get(key: String): String? = try {
        jedisPool?.resource?.use { it.get(key) }
    } catch (e: Exception) {
        logger.error("Error getting key $key: ${e.message}")
        null
    }

    /**
     * Read and delete [key] in one MULTI/EXEC, so only one caller ever gets the value (works on any Redis
     * version, unlike GETDEL). Null when the key is missing or Redis fails: the caller must then do nothing.
     */
    fun take(key: String): String? = try {
        jedisPool?.resource?.use { j ->
            val tx = j.multi()
            val value = tx.get(key)
            tx.del(key)
            tx.exec()
            value.get()
        }
    } catch (e: Exception) {
        logger.error("Error taking key $key: ${e.message}")
        null
    }

    fun delete(key: String) {
        try {
            jedisPool?.resource?.use { it.del(key) }
        } catch (e: Exception) {
            logger.error("Error deleting key $key: ${e.message}")
        }
    }

    fun del(vararg keys: String) {
        try {
            jedisPool?.resource?.use { it.del(*keys) }
        } catch (e: Exception) {
            logger.error("Error deleting keys: ${e.message}")
        }
    }

    fun exists(key: String): Boolean = try {
        jedisPool?.resource?.use { it.exists(key) } ?: false
    } catch (e: Exception) {
        logger.error("Error checking key $key: ${e.message}")
        false
    }

    // === Distributed Lock ===

    fun tryAcquireLock(lockKey: String, serverId: String, ttlSeconds: Int): Boolean = try {
        jedisPool?.resource?.use { jedis ->
            val params = SetParams().nx().ex(ttlSeconds.toLong())
            jedis.set(lockKey, serverId, params) == "OK"
        } ?: false
    } catch (e: Exception) {
        logger.error("Error acquiring lock $lockKey: ${e.message}")
        false
    }

    fun releaseLock(lockKey: String, serverId: String): Boolean = try {
        jedisPool?.resource?.use { jedis ->
            val script = """
                if redis.call("get", KEYS[1]) == ARGV[1] then
                    return redis.call("del", KEYS[1])
                else
                    return 0
                end
            """.trimIndent()
            (jedis.eval(script, 1, lockKey, serverId) as Long) == 1L
        } ?: false
    } catch (e: Exception) {
        logger.error("Error releasing lock $lockKey: ${e.message}")
        false
    }

    fun getLockHolder(lockKey: String): String? = get(lockKey)

    // === Sorted Set Operations ===

    fun zadd(key: String, score: Double, member: String) {
        try {
            jedisPool?.resource?.use { it.zadd(key, score, member) }
        } catch (e: Exception) {
            logger.error("Error zadd $key: ${e.message}")
        }
    }

    fun zrange(key: String, start: Long, stop: Long): Set<String> {
        if (shuttingDown) return emptySet()
        return try {
            jedisPool?.resource?.use { it.zrange(key, start, stop).toSet() } ?: emptySet()
        } catch (e: Exception) {
            if (!shuttingDown) logger.error("Error zrange $key: ${e.message}")
            emptySet()
        }
    }

    fun zrem(key: String, vararg members: String) {
        try {
            jedisPool?.resource?.use { it.zrem(key, *members) }
        } catch (e: Exception) {
            logger.error("Error zrem $key: ${e.message}")
        }
    }

    fun zcard(key: String): Long = try {
        jedisPool?.resource?.use { it.zcard(key) } ?: 0
    } catch (e: Exception) {
        logger.error("Error zcard $key: ${e.message}")
        0
    }

    // === Hash Operations ===

    fun hset(key: String, field: String, value: String) {
        try {
            jedisPool?.resource?.use { it.hset(key, field, value) }
        } catch (e: Exception) {
            logger.error("Error hset $key: ${e.message}")
        }
    }

    fun hget(key: String, field: String): String? = try {
        jedisPool?.resource?.use { it.hget(key, field) }
    } catch (e: Exception) {
        logger.error("Error hget $key: ${e.message}")
        null
    }

    fun hgetAll(key: String): Map<String, String> = try {
        jedisPool?.resource?.use { it.hgetAll(key) } ?: emptyMap()
    } catch (e: Exception) {
        logger.error("Error hgetAll $key: ${e.message}")
        emptyMap()
    }

    fun expire(key: String, seconds: Int) {
        try {
            jedisPool?.resource?.use { it.expire(key, seconds.toLong()) }
        } catch (e: Exception) {
            logger.error("Error expire $key: ${e.message}")
        }
    }

    fun setnx(key: String, value: String, expirySeconds: Int): Boolean = try {
        jedisPool?.resource?.use { jedis ->
            val params = SetParams().nx().ex(expirySeconds.toLong())
            jedis.set(key, value, params) == "OK"
        } ?: false
    } catch (e: Exception) {
        logger.error("Error setnx $key: ${e.message}")
        false
    }

    // === Lifecycle ===

    fun isConnected(): Boolean {
        if (shuttingDown) return false
        val pool = jedisPool ?: return false
        if (pool.isClosed) return false
        return try {
            pool.resource.use { it.ping() == "PONG" }
        } catch (e: Exception) {
            false
        }
    }

    fun ping(): Boolean {
        return try {
            jedisPool?.resource?.use { it.ping() == "PONG" } ?: false
        } catch (e: Exception) {
            logger.error("Redis ping failed: ${e.message}")
            false
        }
    }

    fun close() {
        shuttingDown = true
        if (pubSub?.isSubscribed == true) {
            pubSub?.unsubscribe()
        }
        subscriberJob?.cancel()
        scope.cancel()

        try {
            activeSubJedis?.close()
        } catch (e: Exception) {
            logger.error("Error closing Pub/Sub connection: ${e.message}")
        }

        jedisPool?.let { pool ->
            if (!pool.isClosed) {
                pool.close()
            }
        }
        logger.info("Redis manager closed")
    }
}
