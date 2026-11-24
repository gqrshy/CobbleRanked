package com.gashi.cobbleranked.feature.telemetry

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.feature.battle.WinTradeGuard
import com.gashi.cobbleranked.infrastructure.database.sql.SqlDatabase
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource

/**
 * 2.4.0 · Match telemetry runtime (anti win-trade plan v2, §3.1).
 *
 * The match close only ever calls [submit] / [noteV1] / [noteElo] / [stashFacts]: O(1), never throws, never
 * waits. Everything else (protocol analysis, gzip, SQL) runs on ONE daemon thread of its own, with ONE
 * database connection of its own (separate pool of size 1, 1 s to get it). No connection, a slow database
 * or a full queue only lose telemetry rows; the game pool, ELO, rewards and the transfer never see it.
 *
 * Every start builds a fresh [Runtime] (queue, pools, scope, extras, thread). Work items carry the runtime
 * they were admitted to, so a thread or a deferred task of an older start can never touch a newer one.
 * On shutdown admission closes at once, the thread gets 3 s to drain, the rest is dropped, and the pools
 * close on a daemon thread of their own (a stuck JDBC call never holds SERVER_STOPPING).
 *
 * /rankedadmin historial reads through a THIRD pool of size 1 (never the game pool), one query at a time
 * per server ([readHistory] answers «busy» otherwise).
 */
object MatchTelemetry {

    private class Job(val snap: MatchSnapshot, val log: List<String>?, val logCut: Boolean)

    private class Runtime(
        val pool: DataSource,
        val reader: DataSource?,
        val scope: String,
        val mysql: Boolean,
        val serverId: String,
        val version: String,
        val capture: Boolean,
        queueSize: Int
    ) {
        val queue = ArrayBlockingQueue<Job>(queueSize)
        @Volatile var admitting = true
        @Volatile var schemaReady = false
        val extras = ConcurrentHashMap<String, TelemetryStore.Extras>()
        val extrasAt = ConcurrentHashMap<String, Long>()
        /** Battle facts read on the server thread by the Cobblemon end events, picked up by MatchCapture. */
        val facts = ConcurrentHashMap<String, Pair<MatchCapture.BattleFacts, Long>>()
        val pendingCopies = AtomicInteger()
        val readers = Semaphore(1)
        @Volatile var thread: Thread? = null
    }

    private val cfg get() = ServiceLocator.config.battle.antiWinTrade.telemetry

    @Volatile private var rt: Runtime? = null

    private val dropped = AtomicLong()
    private val failed = AtomicLong()
    private val written = AtomicLong()
    @Volatile private var lastWarn = 0L

    /** Most protocol entries copied per match (newest kept); over it log_stats is marked partial. */
    internal const val MAX_LOG_ENTRIES = 20_000
    private const val MAX_PENDING_COPIES = 32
    private const val PURGE_EVERY_MS = 6 * 3_600_000L
    private const val PURGE_RETRY_MS = 10 * 60_000L

    // ---- test-only fault injection (never set in production code) ----
    /** Each write sleeps this long before running (simulates a slow database). */
    @Volatile internal var testWriteDelayMs = 0L
    /** Each write throws (simulates a dead database). */
    @Volatile internal var testWriteFails = false

    /**
     * Name of this server in rows and in `writers`: telemetry.serverId when set, else the id of the queue
     * mode that is actually ENABLED (global queue, then cross-server), else "unknown".
     */
    fun serverName(): String {
        val main = runCatching { ServiceLocator.config.main }.getOrNull() ?: return "unknown"
        val own = runCatching { cfg.serverId }.getOrDefault("")
        return when {
            own.isNotBlank() -> own
            main.globalQueue.enabled && main.globalQueue.serverId.isNotBlank() -> main.globalQueue.serverId
            main.crossServer.enabled && main.crossServer.serverId.isNotBlank() -> main.crossServer.serverId
            else -> "unknown"
        }.take(64)
    }

    fun start(modVersion: String) {
        if (rt != null) return
        val c = runCatching { cfg }.getOrNull() ?: return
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
        val reader = runCatching { db.separatePool("CobbleRanked-historial") }.getOrNull()
        startWith(ds, s, db.isMySql, serverName(), modVersion, c.queueSize.coerceIn(10, 10_000), capture = c.enabled, reader = reader)
    }

    /** Also used by tests with a SQLite data source. */
    internal fun startWith(
        ds: DataSource, scope: String, mysql: Boolean, serverId: String, version: String, queueSize: Int,
        capture: Boolean = true, reader: DataSource? = null
    ) {
        if (rt != null) return
        val r = Runtime(ds, reader, scope, mysql, serverId, version, capture, queueSize)
        rt = r
        r.thread = Thread({ loop(r) }, "CobbleRanked-Telemetria").apply { isDaemon = true; start() }
        CobbleRankedMod.logger.info(
            if (capture) "[Telemetria] arrancando: ámbito=$scope servidor=$serverId versión=$version cola=$queueSize"
            else "[Telemetria] captura desactivada en battle.yaml: solo esquema y latido (ámbito=$scope servidor=$serverId versión=$version)"
        )
    }

    private fun capturing(): Runtime? = rt?.takeIf { it.admitting && it.capture }

    /** True when matches are being captured (MatchCapture skips all work otherwise). */
    fun isCapturing(): Boolean = capturing() != null

    /** True once every table of the scope exists; /rankedadmin historial answers «pendiente» until then. */
    fun isReady(): Boolean = rt?.let { it.admitting && it.schemaReady } == true

    /** Battle facts read by the Cobblemon end event on the server thread (victory, flee). */
    fun stashFacts(matchId: String, facts: MatchCapture.BattleFacts?) = safe {
        val r = capturing() ?: return@safe
        if (facts == null) return@safe
        r.facts[matchId] = facts to System.currentTimeMillis()
    }

    internal fun takeFacts(matchId: String): MatchCapture.BattleFacts? = rt?.facts?.remove(matchId)?.first

    /** v1 verdict of the match (called by BattleCoordinator once WinTradeGuard answered). */
    fun noteV1(matchId: String, season: String?, voided: Boolean, reason: String?) = safe {
        val r = capturing() ?: return@safe
        r.extras.compute(matchId) { _, x -> (x ?: TelemetryStore.Extras()).copy(seasonV1 = season, voidedV1 = voided, voidReasonV1 = reason) }
        r.extrasAt.putIfAbsent(matchId, System.currentTimeMillis())
    }

    /** ELO EndHandler stored (the value written, floor included), delivered after both writes returned. */
    fun noteElo(matchId: String, winner: String, winnerAfter: Int, winnerDelta: Int, loser: String, loserAfter: Int, loserDelta: Int) = safe {
        val r = capturing() ?: return@safe
        r.extras.compute(matchId) { _, x ->
            val e = (x ?: TelemetryStore.Extras())
            e.copy(elo = e.elo + mapOf(winner to (winnerAfter to winnerDelta), loser to (loserAfter to loserDelta)))
        }
        r.extrasAt.putIfAbsent(matchId, System.currentTimeMillis())
    }

    /**
     * Queue the snapshot. A snapshot taken off the server thread (timers) without battle facts gets them
     * here, on the server thread, from the battle if it still exists (else those fields stay NULL). At most
     * [MAX_PENDING_COPIES] such deferred reads can wait at once; beyond that the row is dropped and counted.
     */
    fun submit(snap: MatchSnapshot?) = safe {
        if (snap == null) return@safe
        val r = capturing() ?: return@safe
        if (!snap.needsFacts) { offer(r, snap); return@safe }
        val server = ServiceLocator.server
        if (server == null || server.isOnThread) { offer(r, MatchCapture.completeOnServerThread(snap)); return@safe }
        if (r.pendingCopies.incrementAndGet() > MAX_PENDING_COPIES) {
            r.pendingCopies.decrementAndGet()
            countDrop()
            return@safe
        }
        try {
            server.execute {
                try { safe { if (r.admitting) offer(r, MatchCapture.completeOnServerThread(snap)) } }
                finally { r.pendingCopies.decrementAndGet() }
            }
        } catch (e: Throwable) {
            r.pendingCopies.decrementAndGet()
        }
    }

    /** Test hook: queue without a server. */
    internal fun submitNow(snap: MatchSnapshot, log: List<String>?) {
        val r = capturing() ?: return
        offer(r, snap.copy(battleLog = log, needsFacts = false))
    }

    private fun offer(r: Runtime, snap: MatchSnapshot) {
        if (!r.admitting) return
        val log = snap.battleLog
        val job = Job(snap.copy(battleLog = null), log, snap.logCut)
        while (!r.queue.offer(job)) {
            if (r.queue.poll() != null) countDrop()
        }
    }

    private fun countDrop() {
        val n = dropped.incrementAndGet()
        if (n == 1L || n % 50 == 0L) CobbleRankedMod.logger.warn("[Telemetria] cola llena: descartadas $n filas (las más viejas)")
    }

    private inline fun safe(block: () -> Unit) {
        try { block() } catch (_: Throwable) {}
    }

    private fun loop(r: Runtime) {
        var lastBeat = 0L
        var nextPurge = 0L
        while (rt === r && (r.admitting || r.queue.isNotEmpty())) {
            val j = try { r.queue.poll(1, TimeUnit.SECONDS) } catch (_: InterruptedException) { if (!r.admitting) break else null }
            if (rt !== r) break
            val now = System.currentTimeMillis()
            if (r.admitting) {
                // Writers heartbeat first and on its own: it must not depend on the match tables nor on capture.
                if (now - lastBeat >= 60_000L) {
                    try {
                        withConn(r) { c ->
                            TelemetryStore.createWritersTable(c, r.scope, r.mysql)
                            TelemetryStore.heartbeat(c, r.scope, r.mysql, r.serverId, r.version, now)
                        }
                        lastBeat = now
                    } catch (e: Throwable) {
                        lastBeat = now - 50_000L   // retry in ~10 s
                        warn("latido: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
                if (!r.schemaReady) {
                    try {
                        withConn(r) { c -> TelemetryStore.createSchema(c, r.scope, r.mysql) }
                        r.schemaReady = true
                        CobbleRankedMod.logger.info("[Telemetria] lista: tablas wt_${r.scope}_* comprobadas (captura=${if (r.capture) "sí" else "no"})")
                    } catch (e: Throwable) {
                        warn("esquema pendiente: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
                if (r.schemaReady && now >= nextPurge) {
                    nextPurge = try {
                        purgeOld(r, now)
                        now + PURGE_EVERY_MS
                    } catch (e: Throwable) {
                        warn("purga de registros falló: ${e.message}")
                        now + PURGE_RETRY_MS
                    }
                }
            }
            if (j != null) {
                try {
                    if (!r.schemaReady) throw IllegalStateException("esquema no listo")
                    write(r, j)
                } catch (e: Throwable) {
                    failed.incrementAndGet()
                    warn("fila ${j.snap.matchId} perdida: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
            pruneExtras(r, now)
        }
    }

    private fun write(r: Runtime, j: Job) {
        val s = j.snap
        val x = r.extras.remove(s.matchId) ?: TelemetryStore.Extras()
        r.extrasAt.remove(s.matchId)
        val log = j.log?.takeIf { it.isNotEmpty() }
        val stats = log?.let { runCatching { ShowdownLogStats.parse(it) }.getOrNull() }
            ?.let { if (j.logCut) it.copy(partial = true) else it }
        val packed = if (log != null && runCatching { cfg.storeLog }.getOrDefault(true)) runCatching { TelemetryStore.pack(log) }.getOrNull() else null
        withConn(r) { c ->
            if (testWriteDelayMs > 0) Thread.sleep(testWriteDelayMs)
            if (testWriteFails) throw java.sql.SQLException("injected write failure")
            TelemetryStore.insertMatch(c, r.scope, r.mysql, s, x, stats?.toJson()?.take(8000), System.currentTimeMillis())
            if (packed != null) {
                val p = if (j.logCut) packed.copy(truncated = true) else packed
                TelemetryStore.insertLog(c, r.scope, r.mysql, s.matchId, "COBBLEMON", p, System.currentTimeMillis())
            }
        }
        written.incrementAndGet()
    }

    private fun <T> withConn(r: Runtime, block: (java.sql.Connection) -> T): T = r.pool.connection.use { c -> block(c) }

    /**
     * Retention (plan §3.1): the protocol logs of a season are kept while it runs and for
     * logKeepDaysAfterSeason days after it ENDS. A season's end is taken from the data itself (its last
     * match row in this scope), so late openings, gaps between seasons and seasons shorter than the
     * retention all behave. The running season is never touched. Runs every PURGE_EVERY_MS on the
     * telemetry thread in small batches; a failure retries in PURGE_RETRY_MS.
     */
    private fun purgeOld(r: Runtime, now: Long) {
        val auth = ServiceLocator.seasonManager?.isSeasonAuthority == true
        if (!auth && r.scope == "red") return
        val current = ServiceLocator.seasonManager?.currentSeason?.name
        val keep = runCatching { cfg.logKeepDaysAfterSeason }.getOrDefault(30).coerceAtLeast(1) * 86_400_000L
        val n = withConn(r) { c -> TelemetryStore.purgeEndedSeasons(c, r.scope, current, now - keep) }
        if (n > 0) CobbleRankedMod.logger.info("[Telemetria] purgados $n registros de protocolo de temporadas cerradas hace más de ${keep / 86_400_000L} días")
    }

    private fun pruneExtras(r: Runtime, now: Long) {
        if (r.extrasAt.size >= 64) {
            r.extrasAt.entries.removeIf { e -> (now - e.value > 30 * 60_000L).also { old -> if (old) r.extras.remove(e.key) } }
        }
        if (r.facts.size >= 16) r.facts.entries.removeIf { e -> now - e.value.second > 10 * 60_000L }
    }

    private fun warn(msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastWarn < 60_000L) return
        lastWarn = now
        CobbleRankedMod.logger.warn("[Telemetria] $msg (perdidas=${failed.get()} descartadas=${dropped.get()} escritas=${written.get()})")
    }

    /** Outcome of [readHistory]. */
    sealed class Read<out T> {
        data class Ok<T>(val value: T) : Read<T>()
        object NotReady : Read<Nothing>()
        object Busy : Read<Nothing>()
    }

    /**
     * Run [block] on the history reader pool (size 1, never the game pool), one call at a time per server.
     * Call it off the server thread. NotReady before the schema exists or without a reader pool; Busy when
     * another history query is running.
     */
    fun <T> readHistory(block: (java.sql.Connection, String) -> T): Read<T> {
        val r = rt?.takeIf { it.admitting && it.schemaReady } ?: return Read.NotReady
        val ds = r.reader ?: return Read.NotReady
        if (!r.readers.tryAcquire()) return Read.Busy
        try {
            return Read.Ok(ds.connection.use { c -> block(c, r.scope) })
        } finally {
            r.readers.release()
        }
    }

    /** Close admission, give the worker up to [drainMs] to empty the queue, drop the rest, close the pools off-thread. */
    fun stop(drainMs: Long = 3_000L) {
        val r = rt ?: return
        r.admitting = false
        val t = r.thread
        try { t?.join(drainMs) } catch (_: InterruptedException) {}
        rt = null
        if (t?.isAlive == true) t.interrupt()
        val left = r.queue.size
        r.queue.clear()
        r.extras.clear(); r.extrasAt.clear(); r.facts.clear()
        // Closing Hikari can wait on a stuck JDBC call: never on the calling (server) thread.
        val pools = listOfNotNull(r.pool, r.reader).filterIsInstance<AutoCloseable>()
        if (pools.isNotEmpty()) {
            Thread({ pools.forEach { p -> runCatching { p.close() } } }, "CobbleRanked-Telemetria-cierre")
                .apply { isDaemon = true; start() }
        }
        CobbleRankedMod.logger.info("[Telemetria] parada: escritas=${written.get()} perdidas=${failed.get()} descartadas=${dropped.get()} sin escribir al apagar=$left")
    }

    internal fun stats(): Triple<Long, Long, Long> = Triple(written.get(), failed.get(), dropped.get())

    internal fun resetForTest() {
        stop(0)
        dropped.set(0); failed.set(0); written.set(0)
        testWriteDelayMs = 0; testWriteFails = false
        lastWarn = 0
    }
}
