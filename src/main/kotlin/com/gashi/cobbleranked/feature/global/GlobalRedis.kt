package com.gashi.cobbleranked.feature.global

import com.gashi.shaded.jedis.Jedis
import com.gashi.shaded.jedis.JedisPool
import com.gashi.shaded.jedis.JedisPoolConfig
import com.gashi.shaded.jedis.JedisPubSub
import com.gashi.shaded.jedis.params.SetParams
import org.slf4j.LoggerFactory

/**
 * Small Redis client for the global queue: a connection pool for commands and one subscriber thread that
 * reconnects by itself (a Redis restart must not leave a region deaf until the next server restart).
 * Every call swallows and logs connection errors and returns a neutral value: the global queue then simply
 * stops pairing across regions, it never breaks local play.
 */
class GlobalRedis(
    private val host: String,
    private val port: Int,
    private val password: String?,
    private val database: Int,
    private val channels: List<String>,
    // Not called "onMessage": inside the JedisPubSub below that name resolves to the override itself, which
    // recursed until StackOverflowError (found on Pruebas, 2026-10-16).
    private val handler: (channel: String, message: String) -> Unit
) {
    private val logger = LoggerFactory.getLogger("CobbleRanked-GlobalRedis")
    private val pool = JedisPool(JedisPoolConfig().apply {
        maxTotal = 8
        setMaxWait(java.time.Duration.ofSeconds(2)) // never wait forever for a connection
    }, host, port, 3000, password, database)

    @Volatile private var running = true
    @Volatile private var subscriber: JedisPubSub? = null
    @Volatile var subscribed = false
        private set

    private val thread = Thread({ subscribeLoop() }, "CobbleRanked-GlobalQueue-sub").apply {
        isDaemon = true
        start()
    }

    /**
     * The subscription uses its OWN connection, never one from [pool]: a connection left in subscribe mode
     * and handed back to the pool makes every later command fail ("only (P)SUBSCRIBE ... allowed").
     */
    private fun subscribeLoop() {
        while (running) {
            var jedis: Jedis? = null
            try {
                jedis = Jedis(host, port, 3000)
                if (password != null) jedis.auth(password)
                if (database != 0) jedis.select(database)
                val sub = object : JedisPubSub() {
                    override fun onSubscribe(channel: String?, subscribedChannels: Int) {
                        subscribed = true
                    }

                    override fun onMessage(channel: String, message: String) {
                        try {
                            handler(channel, message)
                        } catch (e: Throwable) {
                            logger.error("[GlobalQueue] Error handling message on $channel: ${e.message}", e)
                        }
                    }
                }
                subscriber = sub
                jedis.subscribe(sub, *channels.toTypedArray())
            } catch (e: Throwable) {
                if (!running) return
                logger.warn("[GlobalQueue] Redis subscription lost (${e.message}), retrying in 5 s")
            } finally {
                try {
                    jedis?.close()
                } catch (_: Exception) {
                }
            }
            subscribed = false
            try {
                Thread.sleep(5000)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    @Volatile private var lastOk = 0L
    @Volatile private var lastFailure = 0L

    /** Redis answered recently and the subscription is up: the global queue may be trusted. */
    val healthy: Boolean
        get() = subscribed && lastOk >= lastFailure && System.currentTimeMillis() - lastOk < 15_000

    private inline fun <T> call(default: T, block: (Jedis) -> T): T = try {
        pool.resource.use(block).also { lastOk = System.currentTimeMillis() }
    } catch (e: Exception) {
        lastFailure = System.currentTimeMillis()
        logger.warn("[GlobalQueue] Redis command failed: ${e.message}")
        default
    }

    /** Like [get], but tells "no such key" (success with null) apart from a failed command (failure). */
    fun getChecked(key: String): Result<String?> = try {
        Result.success(pool.resource.use { it.get(key) }).also { lastOk = System.currentTimeMillis() }
    } catch (e: Exception) {
        lastFailure = System.currentTimeMillis()
        Result.failure(e)
    }

    fun publish(channel: String, message: String): Boolean = call(false) { it.publish(channel, message); true }
    fun get(key: String): String? = call(null) { it.get(key) }
    fun setEx(key: String, seconds: Long, value: String): Boolean = call(false) { it.setex(key, seconds, value); true }
    fun del(vararg keys: String) {
        if (keys.isEmpty()) return
        call(Unit) { it.del(*keys); Unit }
    }

    /** SET key value NX EX seconds — true only for the caller that created the key. */
    fun setNx(key: String, value: String, seconds: Long): Boolean =
        call(false) { it.set(key, value, SetParams().nx().ex(seconds)) == "OK" }

    fun hset(key: String, values: Map<String, String>) = call(Unit) { it.hset(key, values); Unit }
    fun hgetAll(key: String): Map<String, String> = call(emptyMap()) { it.hgetAll(key) }
    fun expire(key: String, seconds: Long) = call(Unit) { it.expire(key, seconds); Unit }
    fun sadd(key: String, member: String) = call(Unit) { it.sadd(key, member); Unit }
    fun srem(key: String, member: String): Long = call(0L) { it.srem(key, member) }
    fun smembers(key: String): Set<String> = call(emptySet()) { it.smembers(key) }

    fun close() {
        running = false
        try {
            subscriber?.takeIf { it.isSubscribed }?.unsubscribe()
        } catch (_: Exception) {
        }
        thread.interrupt()
        pool.close()
    }
}
