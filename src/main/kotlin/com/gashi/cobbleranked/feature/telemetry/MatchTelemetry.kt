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
 * The match close only ever calls [prefetch] / [submit] / [noteV1] / [noteElo]: O(1), never throws, never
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
 *
 * 2.4.4 · A close is bound to the start that admitted it ([admit] stamps the snapshot with that start's
 * generation and registers its match id). [submit], [noteV1] and [noteElo] only reach that same start: a
 * close still running across a stop/start is dropped, never handed to the next start's queue.
 *
 * 2.4.3 · Retention runs on a FOURTH pool of size 1 and a thread of its own ([purgeLoop]): a slow or stuck
 * purge statement never delays a row, the writers heartbeat or the schema check.
 */
object MatchTelemetry {

    private class Job(val snap: MatchSnapshot, val log: List<String>?, val logCut: Boolean)

    private class Runtime(
        val gen: Long,
        val pool: DataSource,
        val reader: DataSource?,
        val purgePool: DataSource?,
        val scope: String,
        val mysql: Boolean,
        val serverId: String,
        val version: String,
        val capture: Boolean,
        queueSize: Int,
        /** 2.4.13 · Captured at start: the drain after ServiceLocator.shutdown() never reads the live config. */
        val storeLog: Boolean = true,
        val keepDays: Int = 30
    ) {
        val queue = ArrayBlockingQueue<Job>(queueSize)
        @Volatile var admitting = true
        /** 2.4.15 · End of the drain budget on the monotonic clock (System.nanoTime), set once when admission closes. */
        @Volatile var drainDeadlineNs = 0L
        /** True once [drainDeadlineNs] is set (written after it). */
        @Volatile var draining = false
        @Volatile var schemaReady = false
        val extras = ConcurrentHashMap<String, TelemetryStore.Extras>()
        /** Match ids this start admitted (match id -> admitted at): only they take a v1 verdict or ELO. */
        val admitted = ConcurrentHashMap<String, Long>()
        val extrasAt = ConcurrentHashMap<String, Long>()
        val pendingCopies = AtomicInteger()
        /** Deferred battle reads asked for at the close (prefetch), joined by submit in endMatch's finally. */
        val pending = ConcurrentHashMap<String, Pending>()
        val readers = Semaphore(1)
        @Volatile var thread: Thread? = null
        @Volatile var purgeThread: Thread? = null
        // 2.4.12 · This start's own counters and clocks: a writer that outlives its stop() (stuck in a JDBC call
        // past the drain budget) only ever touches its own, never the next start's.
        val dropped = AtomicLong()
        val failed = AtomicLong()
        val written = AtomicLong()
        @Volatile var lastWarn = 0L
        /** Drops already reported in the log (the writer thread reports them, never the producer). */
        @Volatile var reportedDrops = 0L
        @Volatile var lastDropLog = 0L
        @Volatile var lastPrune = 0L
    }

    /** One deferred read: [done] = the snapshot with its facts (server task ran), [submitted] = endMatch reached finally. */
    private class Pending(val at: Long) {
        var done: MatchSnapshot? = null
        var submitted = false
    }

    /** Where battle reads run: the Minecraft server thread (tests plug a controlled one in). */
    internal interface ServerExec {
        val isOnThread: Boolean
        fun execute(task: Runnable)
    }

    /** Test-only server executor (never set in production code). */
    @Volatile internal var testExecutor: ServerExec? = null

    /**
     * 2.4.17 · The server telemetry started under, kept after ServiceLocator drops it at shutdown: a capture that
     * runs late on a timer thread still learns it is NOT on the server thread (and reads no battle).
     */
    @Volatile private var ownerServer: net.minecraft.server.MinecraftServer? = null

    private fun executor(): ServerExec? = testExecutor ?: (ServiceLocator.server ?: ownerServer)?.let { s ->
        object : ServerExec {
            override val isOnThread get() = s.isOnThread
            override fun execute(task: Runnable) = s.execute(task)
        }
    }

    /** True on the server thread, or when there is no server at all (nothing else could own the battle). */
    fun onServerThread(): Boolean = executor()?.isOnThread ?: true

    private val cfg get() = ServiceLocator.config.battle.antiWinTrade.telemetry

    @Volatile private var rt: Runtime? = null
    /** The last start that ran (kept after stop() so [stats] still reads its counters). */
    @Volatile private var lastRt: Runtime? = null
    private val generations = AtomicLong()

    /** Most protocol entries copied per match (newest kept); over it log_stats is marked partial. */
    internal const val MAX_LOG_ENTRIES = 20_000
    private const val MAX_PENDING_COPIES = 32
    private const val PURGE_EVERY_MS = 6 * 3_600_000L
    private const val PURGE_RETRY_MS = 10 * 60_000L
    private const val PURGE_BATCH = 500
    /** Pause between two purge batches (the purge thread yields the database to everything else). */
    private const val PURGE_PAUSE_MS = 200L

    // ---- test-only fault injection (never set in production code) ----
    /** Each write sleeps this long before running (simulates a slow database). */
    @Volatile internal var testWriteDelayMs = 0L
    /** Each write throws (simulates a dead database). */
    @Volatile internal var testWriteFails = false
    /** Writers heartbeat period (tests shorten it). */
    @Volatile internal var testBeatEveryMs = 0L
    /** Runs before each purge statement on the purge thread (tests stall it). */
    @Volatile internal var testPurgeHook: (() -> Unit)? = null
    /** Runs inside each write, before the SQL (tests hold a writer there across a stop/start). */
    @Volatile internal var testWriteHook: (() -> Unit)? = null

    /** 2.4.18 · Test hook: called with "parse" / "pack" when the writer enters that stage of a row. */
    @Volatile internal var testStageHook: ((String) -> Unit)? = null
    /** Tests: runs between the match row and the protocol log of one write. */
    @Volatile internal var testAfterMatchHook: (() -> Unit)? = null
    /** Tests: runs between creating the writers table and the heartbeat. */
    @Volatile internal var testBeatHook: (() -> Unit)? = null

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
        ServiceLocator.server?.let { ownerServer = it }
        val ds = runCatching { db.separatePool("CobbleRanked-telemetria") }.getOrNull()
        if (ds == null) {
            CobbleRankedMod.logger.info("[Telemetria] sin pool aparte (no es MariaDB): desactivada")
            return
        }
        val reader = runCatching { db.separatePool("CobbleRanked-historial") }.getOrNull()
        val purge = runCatching { db.separatePool("CobbleRanked-purga") }.getOrNull()
        startWith(ds, s, db.isMySql, serverName(), modVersion, c.queueSize.coerceIn(10, 10_000), capture = c.enabled, reader = reader, purge = purge)
    }

    /** Also used by tests with a SQLite data source. */
    internal fun startWith(
        ds: DataSource, scope: String, mysql: Boolean, serverId: String, version: String, queueSize: Int,
        capture: Boolean = true, reader: DataSource? = null, purge: DataSource? = null,
        storeLog: Boolean = runCatching { cfg.storeLog }.getOrDefault(true),
        keepDays: Int = runCatching { cfg.logKeepDaysAfterSeason }.getOrDefault(30)
    ) {
        if (rt != null) return
        val r = Runtime(generations.incrementAndGet(), ds, reader, purge, scope, mysql, serverId, version, capture, queueSize,
            storeLog, keepDays.coerceAtLeast(1))
        rt = r
        lastRt = r
        r.thread = Thread({ loop(r) }, "CobbleRanked-Telemetria").apply { isDaemon = true; start() }
        if (purge != null) {
            r.purgeThread = Thread({ purgeLoop(r) }, "CobbleRanked-Telemetria-purga").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
        } else {
            CobbleRankedMod.logger.warn("[Telemetria] sin pool de purga: los registros de protocolo no se purgarán en este arranque")
        }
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

    /** Generation of the running, capturing start (MatchCapture stamps it on the snapshot before reading anything). */
    fun capturingGen(): Long? = capturing()?.gen

    /** 2.4.17 · serverId of the start [gen] (fixed when it started); "unknown" once it is gone (admit refuses it). */
    internal fun serverIdOf(gen: Long): String = rt?.takeIf { it.gen == gen }?.serverId ?: "unknown"

    /**
     * 2.4.4 · Bind a snapshot captured at the close to its start: accepted only while the start it was stamped
     * with ([MatchSnapshot.gen], fixed before the capture) is still the running one; its match id is then
     * registered for [noteV1]/[noteElo]. Null otherwise (the close goes on without telemetry).
     */
    fun admit(snap: MatchSnapshot?): MatchSnapshot? {
        if (snap == null) return null
        return try {
            val r = capturing()?.takeIf { it.gen == snap.gen } ?: return null
            r.admitted[snap.matchId] = System.currentTimeMillis()
            snap
        } catch (_: Throwable) { null }
    }

    /** Test hook: stamp a hand-built snapshot with the running start and admit it. */
    internal fun testAdmit(snap: MatchSnapshot): MatchSnapshot? = capturingGen()?.let { admit(snap.copy(gen = it)) }

    /** The start [snap] was admitted to, if it is still the running one and still capturing. */
    private fun ownerOf(snap: MatchSnapshot): Runtime? = capturing()?.takeIf { it.gen == snap.gen }

    /** The running start, only if it admitted [matchId]. */
    private fun ownerOf(matchId: String): Runtime? = capturing()?.takeIf { it.admitted.containsKey(matchId) }

    /** v1 verdict of the match (called by BattleCoordinator once WinTradeGuard answered). */
    fun noteV1(matchId: String, season: String?, voided: Boolean, reason: String?) = safe {
        val r = ownerOf(matchId) ?: return@safe
        r.extras.compute(matchId) { _, x -> (x ?: TelemetryStore.Extras()).copy(seasonV1 = season, voidedV1 = voided, voidReasonV1 = reason) }
        r.extrasAt.putIfAbsent(matchId, System.currentTimeMillis())
    }

    /** ELO EndHandler stored (the value written, floor included), delivered after both writes returned. */
    fun noteElo(matchId: String, winner: String, winnerAfter: Int, winnerDelta: Int, loser: String, loserAfter: Int, loserDelta: Int) = safe {
        val r = ownerOf(matchId) ?: return@safe
        r.extras.compute(matchId) { _, x ->
            val e = (x ?: TelemetryStore.Extras())
            e.copy(elo = e.elo + mapOf(winner to (winnerAfter to winnerDelta), loser to (loserAfter to loserDelta)))
        }
        r.extrasAt.putIfAbsent(matchId, System.currentTimeMillis())
    }

    /**
     * 2.4.2 · Called right where a close off the server thread is decided (BattleCoordinator.endMatch, clocks
     * already stopped): asks the server thread to read the battle facts on its next task, so the row describes
     * the battle at its close, not after the verdict and EndHandler. At most [MAX_PENDING_COPIES] reads wait
     * at once; beyond that the row keeps those fields NULL. Never blocks, never throws.
     */
    fun prefetch(snap: MatchSnapshot?) = safe {
        if (snap == null || !snap.needsFacts) return@safe
        val r = ownerOf(snap) ?: return@safe
        val ex = executor() ?: return@safe
        if (r.pendingCopies.incrementAndGet() > MAX_PENDING_COPIES) {
            r.pendingCopies.decrementAndGet()
            return@safe
        }
        val p = Pending(System.currentTimeMillis())
        if (r.pending.putIfAbsent(snap.matchId, p) != null) { r.pendingCopies.decrementAndGet(); return@safe }
        try {
            ex.execute {
                try {
                    safe {
                        // 2.4.12 · Queued before a stop(): its start is gone, so the battle is never read for it.
                        if (!current(r)) return@safe
                        // 2.4.4 · A stopping server runs execute() inline on the CALLER (a timer thread): never read
                        // the battle off the server thread; the row keeps those fields NULL.
                        val done = if (ex.isOnThread) MatchCapture.completeOnServerThread(snap) else snap.copy(needsFacts = false)
                        val offerNow = synchronized(p) { p.done = done; p.submitted }
                        if (offerNow && r.pending.remove(snap.matchId, p)) offer(r, done)
                    }
                } finally { r.pendingCopies.decrementAndGet() }
            }
        } catch (_: Throwable) {
            r.pending.remove(snap.matchId, p)
            r.pendingCopies.decrementAndGet()
        }
    }

    /**
     * Queue the snapshot (endMatch's finally, after the v1 verdict and ELO were noted). A snapshot that needed
     * battle facts takes the ones [prefetch] read at the close, or is queued by that read when it runs later.
     * Without a prefetch (none possible, or over the cap) those fields stay NULL: the battle is never read
     * this late.
     */
    fun submit(snap: MatchSnapshot?) = safe {
        if (snap == null) return@safe
        val r = ownerOf(snap) ?: return@safe
        if (!snap.needsFacts) { offer(r, snap); return@safe }
        val p = r.pending[snap.matchId]
        if (p == null) {
            // No server at all (tests): nothing else owns the battle, read it here. Otherwise facts unknown.
            offer(r, if (executor() == null) MatchCapture.completeOnServerThread(snap) else snap.copy(needsFacts = false))
            return@safe
        }
        val done = synchronized(p) { p.submitted = true; p.done }
        if (done != null && r.pending.remove(snap.matchId, p)) offer(r, done)
    }

    /** Test hook: queue without a server. */
    internal fun submitNow(snap: MatchSnapshot, log: List<String>?) {
        val r = capturing() ?: return
        offer(r, snap.copy(battleLog = log, needsFacts = false))
    }

    /** 2.4.12 · [r] is still the running start (not stopped, not replaced). */
    private fun current(r: Runtime): Boolean = rt === r && r.admitting

    private fun offer(r: Runtime, snap: MatchSnapshot) {
        if (!current(r)) return
        r.admitted.remove(snap.matchId)
        val log = snap.battleLog
        val job = Job(snap.copy(battleLog = null), log, snap.logCut)
        while (!r.queue.offer(job)) {
            if (r.queue.poll() != null) countDrop(r)
        }
    }

    /** Producer side: count only. The writer thread logs it ([reportDrops]): a blocked log never reaches the close. */
    private fun countDrop(r: Runtime) { r.dropped.incrementAndGet() }

    private fun reportDrops(r: Runtime, now: Long) {
        val n = r.dropped.get()
        if (n == r.reportedDrops) return
        if (r.reportedDrops != 0L && now - r.lastDropLog < 60_000L) return
        r.reportedDrops = n; r.lastDropLog = now
        CobbleRankedMod.logger.warn("[Telemetria] cola llena: descartadas $n filas (las más viejas)")
    }

    private inline fun safe(block: () -> Unit) {
        try { block() } catch (_: Throwable) {}
    }

    private fun loop(r: Runtime) {
        var lastBeat = 0L
        // 2.4.17 · Draining stops at the deadline: the rest stays queued for stop() to count and drop.
        while (rt === r && (r.admitting || (r.queue.isNotEmpty() && mayWrite(r)))) {
            val j = try { r.queue.poll(200L, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { if (!r.admitting) break else null }
            if (rt !== r) break
            val now = System.currentTimeMillis()
            if (r.admitting) {
                // Writers heartbeat first and on its own: it must not depend on the match tables nor on capture.
                val every = testBeatEveryMs.takeIf { it > 0 } ?: 60_000L
                if (now - lastBeat >= every) {
                    try {
                        withConn(r, { current(r) }) { c ->
                            TelemetryStore.createWritersTable(c, r.scope, r.mysql)
                            testBeatHook?.invoke()
                            TelemetryStore.heartbeat(c, r.scope, r.mysql, r.serverId, r.version, now)
                        }
                        lastBeat = now
                    } catch (e: Throwable) {
                        lastBeat = now - (every - minOf(every, 10_000L))   // retry in ~10 s
                        warn(r, "latido: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
                if (!r.schemaReady && current(r)) {
                    try {
                        withConn(r, { current(r) }) { c -> TelemetryStore.createSchema(c, r.scope, r.mysql) }
                        r.schemaReady = true
                        CobbleRankedMod.logger.info("[Telemetria] lista: tablas wt_${r.scope}_* comprobadas (captura=${if (r.capture) "sí" else "no"})")
                    } catch (e: Throwable) {
                        warn(r, "esquema pendiente: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            }
            if (j != null) {
                try {
                    if (!r.schemaReady) throw IllegalStateException("esquema no listo")
                    write(r, j)
                } catch (e: Throwable) {
                    r.failed.incrementAndGet()
                    if (rt === r) warn(r, "fila ${j.snap.matchId} perdida: ${e.javaClass.simpleName}: ${e.message}")
                }
                // 2.4.12 · Back from a blocking write: a start that was replaced meanwhile touches nothing shared.
                if (rt !== r) break
            }
            reportDrops(r, now)
            pruneExtras(r, now)
        }
    }

    private fun write(r: Runtime, j: Job) {
        // 2.4.17 · Checked before any parsing or compression (withConn checks again before each statement).
        if (!mayWrite(r)) throw IllegalStateException("plazo de vaciado agotado")
        val s = j.snap
        val x = r.extras.remove(s.matchId) ?: TelemetryStore.Extras()
        r.extrasAt.remove(s.matchId)
        val log = j.log?.takeIf { it.isNotEmpty() }
        testStageHook?.invoke("parse")
        val stats = log?.let { runCatching { ShowdownLogStats.parse(it) }.getOrNull() }
            ?.let { if (j.logCut) it.copy(partial = true) else it }
        // 2.4.18 · Again before the compression and its hash: the parse may have run past the deadline.
        if (!mayWrite(r)) throw IllegalStateException("plazo de vaciado agotado")
        testStageHook?.invoke("pack")
        val packed = if (log != null && r.storeLog) runCatching { TelemetryStore.pack(log) }.getOrNull() else null
        withConn(r, { mayWrite(r) }) { c ->
            testWriteHook?.invoke()
            if (testWriteDelayMs > 0) Thread.sleep(testWriteDelayMs)
            if (testWriteFails) throw java.sql.SQLException("injected write failure")
            TelemetryStore.insertMatch(c, r.scope, r.mysql, s, x, stats?.toJson()?.take(8000), System.currentTimeMillis())
            testAfterMatchHook?.invoke()
            if (packed != null) {
                // Cut at capture: the start of the protocol is gone, so its full sha256 is unknown (NULL), never
                // the hash of the tail passed off as the whole.
                val p = if (j.logCut) packed.copy(truncated = true, sha256 = null) else packed
                TelemetryStore.insertLog(c, r.scope, r.mysql, s.matchId, "COBBLEMON", p, System.currentTimeMillis())
            }
        }
        r.written.incrementAndGet()
    }

    /** 2.4.15 · [open] is checked before the pool is asked, after its wait and before every statement (GatedSql). */
    private fun <T> withConn(r: Runtime, open: () -> Boolean, block: (java.sql.Connection) -> T): T =
        GatedSql.borrow(r.pool, open).use { c -> block(c) }

    /** Match rows: while this start runs, and during the drain until its deadline. */
    private fun mayWrite(r: Runtime): Boolean = rt === r && (!r.draining || System.nanoTime() - r.drainDeadlineNs < 0)

    /** Milliseconds left of the drain budget (0 once it ran out); nanoTime, so a wall-clock change cannot stretch it. */
    private fun drainLeftMs(r: Runtime): Long =
        if (!r.draining) Long.MAX_VALUE
        else java.util.concurrent.TimeUnit.NANOSECONDS.toMillis((r.drainDeadlineNs - System.nanoTime()).coerceAtLeast(0))

    private fun purgeAlive(r: Runtime) = rt === r && r.admitting

    /**
     * 2.4.3 · Retention thread (plan §3.1): one pass at start (once the schema exists) and every
     * PURGE_EVERY_MS, 10 min after a failure. Everything on the purge pool, never the writer's connection:
     * a stuck purge statement only stops the purge.
     */
    private fun purgeLoop(r: Runtime) {
        var next = 0L
        while (purgeAlive(r)) {
            val now = System.currentTimeMillis()
            if (r.schemaReady && now >= next) {
                next = try {
                    val n = purgePass(r)
                    if (n > 0) CobbleRankedMod.logger.info(
                        "[Telemetria] purgados $n registros de protocolo (temporadas cerradas hace más de ${r.keepDays} días)"
                    )
                    System.currentTimeMillis() + PURGE_EVERY_MS
                } catch (_: InterruptedException) {
                    break
                } catch (e: Throwable) {
                    if (purgeAlive(r)) warn(r, "purga de registros falló: ${e.javaClass.simpleName}: ${e.message}")
                    System.currentTimeMillis() + PURGE_RETRY_MS
                }
            }
            try { Thread.sleep(1_000L) } catch (_: InterruptedException) { break }
        }
    }

    /**
     * One retention pass: the protocol logs of a season are kept while it runs and for
     * logKeepDaysAfterSeason days after it CLOSES. The close is a persisted fact: the first time this thread
     * sees the season inactive in `seasons` it records that moment in wt_<scope>_season_closed (read first,
     * time taken after the read: never before the real close, at most PURGE_EVERY_MS after it, so retention
     * only ever runs long). Seasons not recorded as closed are never purged; rows without a season and
     * orphans go by age. Batches of PURGE_BATCH with a pause between them. Returns the rows deleted.
     */
    private fun purgePass(r: Runtime): Int {
        val auth = ServiceLocator.seasonManager?.isSeasonAuthority == true
        if (!auth && r.scope == "red") return 0
        val ds = r.purgePool ?: return 0
        testPurgeHook?.invoke()
        val before = System.currentTimeMillis() - r.keepDays * 86_400_000L
        val alive = { purgeAlive(r) }
        val seasons = GatedSql.borrow(ds, alive).use { c ->
            TelemetryStore.markClosedSeasons(c, r.scope, r.mysql, alive = alive)
            TelemetryStore.seasonsClosedBefore(c, r.scope, before)
        }
        var deleted = 0
        for (season in seasons + listOf<String?>(null)) {
            while (purgeAlive(r)) {
                testPurgeHook?.invoke()
                val n = GatedSql.borrow(ds, alive).use { c -> TelemetryStore.purgeBatch(c, r.scope, season, before, PURGE_BATCH, alive) }
                deleted += n
                if (n < PURGE_BATCH) break
                Thread.sleep(PURGE_PAUSE_MS)
            }
        }
        return deleted
    }

    /** 2.4.3 · Expiry once a minute whatever the volume (a few leftovers expire too). */
    private fun pruneExtras(r: Runtime, now: Long) {
        if (now - r.lastPrune < 60_000L) return
        r.lastPrune = now
        r.extrasAt.entries.removeIf { e -> (now - e.value > 30 * 60_000L).also { old -> if (old) r.extras.remove(e.key) } }
        r.pending.entries.removeIf { e -> now - e.value.at > 10 * 60_000L }
        r.admitted.entries.removeIf { e -> now - e.value > 30 * 60_000L }
        // 2.4.12 · The held-battle cache is shared: only the running start sweeps it.
        if (current(r)) MatchCapture.sweepHeld()
    }

    private fun warn(r: Runtime, msg: String) {
        val now = System.currentTimeMillis()
        if (now - r.lastWarn < 60_000L) return
        r.lastWarn = now
        CobbleRankedMod.logger.warn("[Telemetria] $msg (perdidas=${r.failed.get()} descartadas=${r.dropped.get()} escritas=${r.written.get()})")
    }

    /** Outcome of [readHistory]. */
    sealed class Read<out T> {
        data class Ok<T>(val value: T) : Read<T>()
        object NotReady : Read<Nothing>()
        object Busy : Read<Nothing>()
    }

    /** An admitted history request: [query] runs SQL on the history reader pool. */
    class HistorySession internal constructor(private val ds: DataSource, val scope: String, private val open: () -> Boolean) {
        /** 2.4.14 · Behind the gate: a request admitted before a stop sends no SQL once it stopped. */
        fun <R> query(block: (java.sql.Connection, String) -> R): R = GatedSql.borrow(ds, open).use { c -> block(c, scope) }
    }

    /**
     * 2.4.2 · Admit a whole /rankedadmin historial request first (one at a time per server, on the history
     * reader pool of size 1, never the game pool), then run [block] with it: name resolution and the query
     * both happen inside the admitted slot. Call it off the server thread. NotReady before the schema exists
     * or without a reader pool; Busy when another history request is running.
     */
    fun <T> historySession(block: (HistorySession) -> T): Read<T> {
        val r = rt?.takeIf { it.admitting && it.schemaReady } ?: return Read.NotReady
        val ds = r.reader ?: return Read.NotReady
        if (!r.readers.tryAcquire()) return Read.Busy
        try {
            return Read.Ok(block(HistorySession(ds, r.scope) { current(r) }))
        } finally {
            r.readers.release()
        }
    }

    /** One query in its own admitted slot (tests). */
    fun <T> readHistory(block: (java.sql.Connection, String) -> T): Read<T> = historySession { s -> s.query(block) }

    /**
     * 2.4.13 · First step of the server stop: no new close is admitted and the purge stops; the worker keeps
     * draining what is queued until [stop] (called after ServiceLocator.shutdown()).
     */
    fun closeAdmission(drainMs: Long = 3_000L) {
        val r = rt ?: return
        closeOnce(r, drainMs)
        r.purgeThread?.interrupt()
    }

    /** Closes admission and fixes the drain deadline the first time only (a later stop() never extends it). */
    private fun closeOnce(r: Runtime, drainMs: Long) {
        synchronized(r) {
            if (!r.draining) {
                r.drainDeadlineNs = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(drainMs.coerceAtLeast(0))
                r.draining = true
            }
            r.admitting = false
        }
    }

    /** Close admission, give the worker up to [drainMs] to empty the queue, drop the rest, close the pools off-thread. */
    fun stop(drainMs: Long = 3_000L) {
        val r = rt ?: return
        closeOnce(r, drainMs)
        val t = r.thread
        r.purgeThread?.interrupt()
        // 2.4.14 · Only what is left of the budget fixed by closeAdmission (or by this call).
        val budget = minOf(drainMs, drainLeftMs(r))
        // join(0) waits forever in Java: a zero budget means «do not drain», never «wait without limit».
        if (budget > 0) try { t?.join(budget) } catch (_: InterruptedException) {}
        rt = null
        if (t?.isAlive == true) t.interrupt()
        val left = r.queue.size
        r.queue.clear()
        r.extras.clear(); r.extrasAt.clear(); r.pending.clear(); r.admitted.clear()
        MatchCapture.clearHeld()
        // Closing Hikari can wait on a stuck JDBC call: never on the calling (server) thread.
        val pools = listOfNotNull(r.pool, r.reader, r.purgePool).distinct().filterIsInstance<AutoCloseable>()
        if (pools.isNotEmpty()) {
            Thread({ pools.forEach { p -> runCatching { p.close() } } }, "CobbleRanked-Telemetria-cierre")
                .apply { isDaemon = true; start() }
        }
        CobbleRankedMod.logger.info("[Telemetria] parada: escritas=${r.written.get()} perdidas=${r.failed.get()} descartadas=${r.dropped.get()} sin escribir al apagar=$left")
    }

    /** Counters of the running start, or of the last one after stop() (tests). */
    internal fun stats(): Triple<Long, Long, Long> =
        (rt ?: lastRt)?.let { Triple(it.written.get(), it.failed.get(), it.dropped.get()) } ?: Triple(0L, 0L, 0L)

    internal fun resetForTest() {
        stop(0)
        lastRt = null
        ownerServer = null
        testWriteDelayMs = 0; testWriteFails = false; testExecutor = null; testBeatEveryMs = 0; testPurgeHook = null; testWriteHook = null; testStageHook = null
        testAfterMatchHook = null; testBeatHook = null
        MatchCapture.testBattleReader = null
        MatchCapture.clearHeld()
    }
}
