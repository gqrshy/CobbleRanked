package com.gashi.cobbleranked.feature.telemetry

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.feature.battle.WinTradeGuard
import com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/**
 * 2.4.0 · Match telemetry runtime (anti win-trade plan v2, §3.1).
 *
 * The match close only ever calls [submit] / [noteV1] / [noteElo]: O(1), never throws, never waits.
 * Everything else (protocol analysis, gzip, SQL) runs on ONE daemon thread of its own, with ONE
 * database connection of its own (separate pool of size 1, 1 s to get it). No connection, a slow
 * database or a full queue only lose telemetry rows; the game pool, ELO, rewards and the transfer
 * never see it. On shutdown the thread gets 3 s to drain, then whatever is left is dropped.
 */
object MatchTelemetry {

    private class Job(val snap: MatchSnapshot, val log: List<String>?, val at: Long)

    private val cfg get() = ServiceLocator.config.battle.antiWinTrade.telemetry

    @Volatile private var queue: ArrayBlockingQueue<Job>? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var running = false
    /** Bumped when a worker is abandoned, so an old thread still finishing a slow write never keeps looping. */
    @Volatile private var generation = 0
    @Volatile private var pool: DataSource? = null
    @Volatile private var scope: String? = null
    @Volatile private var mysql = true
    @Volatile private var serverId = "unknown"
    @Volatile private var version = "?"

    private val extras = ConcurrentHashMap<String, TelemetryStore.Extras>()
    private val extrasAt = ConcurrentHashMap<String, Long>()
    private val dropped = AtomicLong()
    private val failed = AtomicLong()
    private val written = AtomicLong()
    @Volatile private var lastWarn = 0L

    // ---- test-only fault injection (never set in production code) ----
    /** Each write sleeps this long before running (simulates a slow database). */
    @Volatile internal var testWriteDelayMs = 0L
    /** Each write throws (simulates a dead database). */
    @Volatile internal var testWriteFails = false

    /** Region / server name stored in rows and in `writers`. */
    fun serverName(): String {
        val main = runCatching { ServiceLocator.config.main }.getOrNull() ?: return "unknown"
        return main.globalQueue.serverId.ifBlank { main.crossServer.serverId }.ifBlank { "unknown" }
    }

    fun start(modVersion: String) {
        if (running) return
        val c = runCatching { cfg }.getOrNull() ?: return
        if (!c.enabled) {
            CobbleRankedMod.logger.info("[Telemetria] desactivada en battle.yaml")
            return
        }
        val s = WinTradeGuard.logScope() ?: run {
            CobbleRankedMod.logger.warn("[Telemetria] ámbito no válido: desactivada")
            return
        }
        val db = ServiceLocator.database as? SqlDatabase ?: run {
            CobbleRankedMod.logger.info("[Telemetria] la base de datos no es SQL: desactivada")
            return
        }
        val ds = runCatching { db.separatePool("CobbleRanked-telemetria") }.getOrNull()
        if (ds == null) {
            CobbleRankedMod.logger.info("[Telemetria] sin pool aparte (no es MariaDB): desactivada")
            return
        }
        startWith(ds, s, db.isMySql, serverName(), modVersion, c.queueSize.coerceIn(10, 10_000))
    }

    /** Also used by tests with a SQLite data source. */
    internal fun startWith(ds: DataSource, scope: String, mysql: Boolean, serverId: String, version: String, queueSize: Int) {
        this.pool = ds
        this.scope = scope
        this.mysql = mysql
        this.serverId = serverId
        this.version = version
        queue = ArrayBlockingQueue(queueSize)
        running = true
        val gen = ++generation
        worker = Thread({ loop(gen) }, "CobbleRanked-Telemetria").apply { isDaemon = true; start() }
        CobbleRankedMod.logger.info("[Telemetria] activa: ámbito=$scope servidor=$serverId versión=$version cola=$queueSize")
    }

    /** v1 verdict of the match (called by BattleCoordinator once WinTradeGuard answered). */
    fun noteV1(matchId: String, season: String?, voided: Boolean, reason: String?) = safe {
        if (!running) return@safe
        extras.compute(matchId) { _, x -> (x ?: TelemetryStore.Extras()).copy(seasonV1 = season, voidedV1 = voided, voidReasonV1 = reason) }
        extrasAt.putIfAbsent(matchId, System.currentTimeMillis())
    }

    /** ELO EndHandler applied, delivered after both writes returned. */
    fun noteElo(matchId: String, winner: String, winnerAfter: Int, winnerDelta: Int, loser: String, loserAfter: Int, loserDelta: Int) = safe {
        if (!running) return@safe
        extras.compute(matchId) { _, x ->
            val e = (x ?: TelemetryStore.Extras())
            e.copy(elo = e.elo + mapOf(winner to (winnerAfter to winnerDelta), loser to (loserAfter to loserDelta)))
        }
        extrasAt.putIfAbsent(matchId, System.currentTimeMillis())
    }

    /**
     * Queue the snapshot. The battle log is copied on the server thread (Cobblemon appends to it there)
     * right before queueing; called from the end of the match close, when the battle is over.
     */
    fun submit(snap: MatchSnapshot?) = safe {
        if (snap == null || !running) return@safe
        val server = ServiceLocator.server
        val task = Runnable { safe { offer(Job(snap, copyLog(snap), System.currentTimeMillis())) } }
        if (server != null && !server.isOnThread) server.execute(task) else task.run()
    }

    /** Test hook: queue without a server. */
    internal fun submitNow(snap: MatchSnapshot, log: List<String>?) = offer(Job(snap, log, System.currentTimeMillis()))

    private fun copyLog(s: MatchSnapshot): List<String>? =
        if (runCatching { cfg.storeLog }.getOrDefault(true)) runCatching { s.battleLogRef?.toList() }.getOrNull() else null

    private fun offer(j: Job) {
        if (!running) return
        val q = queue ?: return
        while (!q.offer(j)) {
            if (q.poll() != null) {
                val n = dropped.incrementAndGet()
                if (n == 1L || n % 50 == 0L) CobbleRankedMod.logger.warn("[Telemetria] cola llena: descartadas $n filas (las más viejas)")
            }
        }
    }

    private inline fun safe(block: () -> Unit) {
        try { block() } catch (_: Throwable) {}
    }

    private fun loop(gen: Int) {
        var lastBeat = 0L
        var schemaReady = false
        var purged = false
        while (gen == generation && (running || queue?.isEmpty() == false)) {
            val j = try { queue?.poll(1, TimeUnit.SECONDS) } catch (_: InterruptedException) { if (!running) break else null }
            val now = System.currentTimeMillis()
            try {
                if (!schemaReady) {
                    withConn { c -> TelemetryStore.createSchema(c, scope!!, mysql) }
                    schemaReady = true
                }
                if (!purged && running) {
                    purged = true
                    runCatching { purgeOld() }.onFailure { warn("purga de registros falló: ${it.message}") }
                }
                if (now - lastBeat >= 60_000L && running) {
                    withConn { c -> TelemetryStore.heartbeat(c, scope!!, mysql, serverId, version, now) }
                    lastBeat = now
                }
                if (j != null) write(j)
            } catch (e: Throwable) {
                if (j != null) failed.incrementAndGet()
                warn("${if (j != null) "fila ${j.snap.matchId} perdida" else "mantenimiento"}: ${e.javaClass.simpleName}: ${e.message}")
            }
            pruneExtras(now)
        }
    }

    private fun write(j: Job) {
        val s = j.snap
        val x = extras.remove(s.matchId) ?: TelemetryStore.Extras()
        extrasAt.remove(s.matchId)
        val stats = j.log?.takeIf { it.isNotEmpty() }?.let { runCatching { ShowdownLogStats.parse(it) }.getOrNull() }
        val packed = j.log?.takeIf { it.isNotEmpty() }?.let { runCatching { TelemetryStore.pack(it) }.getOrNull() }
        withConn { c ->
            if (testWriteDelayMs > 0) Thread.sleep(testWriteDelayMs)
            if (testWriteFails) throw java.sql.SQLException("injected write failure")
            TelemetryStore.insertMatch(c, scope!!, mysql, s, x, stats?.toJson()?.take(8000), System.currentTimeMillis())
            if (packed != null) TelemetryStore.insertLog(c, scope!!, mysql, s.matchId, "COBBLEMON", packed, System.currentTimeMillis())
        }
        written.incrementAndGet()
    }

    private fun <T> withConn(block: (java.sql.Connection) -> T): T {
        val ds = pool ?: error("sin pool")
        return ds.connection.use { c -> block(c) }
    }

    /** Keep the running season's logs plus [logKeepDaysAfterSeason] days into the next one. */
    private fun purgeOld() {
        val auth = ServiceLocator.seasonManager?.isSeasonAuthority == true
        if (!auth && scope == "red") return
        val season = ServiceLocator.seasonManager?.currentSeason ?: return
        val start = season.startDate.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        val keep = runCatching { cfg.logKeepDaysAfterSeason }.getOrDefault(30).coerceAtLeast(1) * 86_400_000L
        if (System.currentTimeMillis() < start + keep) return
        val n = withConn { c -> TelemetryStore.purgeLogs(c, scope!!, mysql, start) }
        if (n > 0) CobbleRankedMod.logger.info("[Telemetria] purgados $n registros de protocolo anteriores a ${season.startDate}")
    }

    private fun pruneExtras(now: Long) {
        if (extrasAt.size < 64) return
        extrasAt.entries.removeIf { e -> (now - e.value > 30 * 60_000L).also { old -> if (old) extras.remove(e.key) } }
    }

    private fun warn(msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastWarn < 60_000L) return
        lastWarn = now
        CobbleRankedMod.logger.warn("[Telemetria] $msg (perdidas=${failed.get()} descartadas=${dropped.get()} escritas=${written.get()})")
    }

    /** Give the worker up to [drainMs] to empty the queue, then drop the rest and close the pool. */
    fun stop(drainMs: Long = 3_000L) {
        if (!running) return
        running = false
        val t = worker
        try { t?.join(drainMs) } catch (_: InterruptedException) {}
        generation++
        if (t?.isAlive == true) t.interrupt()
        val left = queue?.size ?: 0
        queue?.clear()
        (pool as? AutoCloseable)?.let { runCatching { it.close() } }
        pool = null
        worker = null
        CobbleRankedMod.logger.info("[Telemetria] parada: escritas=${written.get()} perdidas=${failed.get()} descartadas=${dropped.get()} sin escribir al apagar=$left")
    }

    internal fun stats(): Triple<Long, Long, Long> = Triple(written.get(), failed.get(), dropped.get())

    internal fun resetForTest() {
        stop(0)
        extras.clear(); extrasAt.clear()
        dropped.set(0); failed.set(0); written.set(0)
        testWriteDelayMs = 0; testWriteFails = false
        lastWarn = 0
    }
}
