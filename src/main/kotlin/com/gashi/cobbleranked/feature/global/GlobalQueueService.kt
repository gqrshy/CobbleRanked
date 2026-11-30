package com.gashi.cobbleranked.feature.global

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.feature.battle.PairLimit
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.core.service.MatchPair
import com.gashi.cobbleranked.core.service.QueueEntry
import com.gashi.cobbleranked.feature.queue.BannedInventory
import com.gashi.cobbleranked.feature.queue.QueueResult
import com.gashi.cobbleranked.feature.restriction.RestrictionLevel
import com.gashi.cobbleranked.feature.restriction.RestrictionService
import com.gashi.cobbleranked.infrastructure.config.model.GlobalQueueConfig
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.minecraft.network.packet.s2c.play.SubtitleS2CPacket
import net.minecraft.network.packet.s2c.play.TitleFadeS2CPacket
import net.minecraft.network.packet.s2c.play.TitleS2CPacket
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Global ranked/casual queue shared by the region servers of one [GlobalQueueConfig.group] (Kanto + Kalos).
 *
 * HOW IT WORKS
 * ------------
 * Every server keeps its normal local queue (GUIs, restrictions, banned-item checks are unchanged) and also
 * publishes each queued player to Redis. Every second ONE server (whoever takes a short Redis lock) pairs the
 * whole shared queue with the usual MatchmakingService and announces each pair:
 *  - both players on the same server  -> that server starts a normal local match;
 *  - players on different servers     -> a region is picked AT RANDOM (Felix, 2026-10-16) among the two that
 *    have a free arena; the other player is moved there by the SCRankedProxy Velocity plugin. Once they have
 *    joined (their party is final at play-phase JOIN: CustomCoreSCC downloads it before that) the host starts
 *    a completely normal local match: ready check, arena teleport with position check, teams, battle.
 * After the match (or a cancel) the travelling player is sent back to their region; CustomCoreSCC puts them
 * back where they were when they left it.
 *
 * FAILURE RULES (Codex review, 2026-10-16)
 * ----------------------------------------
 *  - Redis is never touched on the server thread: every write goes through one ordered worker ([io]), so a
 *    slow Redis cannot freeze the region and a leave can never overtake a later re-join of the same player.
 *  - When Redis is unhealthy the server falls back to pairing its local queue (ServiceLocator checks [healthy]).
 *  - Queue entries are fully rewritten every 5 s from the local queue, so anything lost (expired entry, lost
 *    MATCH message, Redis restart) heals by itself; claims expire after [CLAIM_TTL].
 *  - The "where does this player live" record is only deleted when they are back home, and a sweep every 30 s
 *    sends home anyone stranded in a foreign region without a match.
 */
class GlobalQueueService(
    private val server: MinecraftServer,
    private val cfg: GlobalQueueConfig
) {
    private val log = CobbleRankedMod.logger
    val serverId: String = cfg.serverId.trim().lowercase()
    private val prefix = "scranked:${cfg.group}:"

    private val chEvents = prefix + "events"
    private val chProxyTransfer = prefix + "proxy:transfer"
    private val chProxyResult = prefix + "proxy:result"
    private val keyMembers = prefix + "queue"
    private val keyMmLock = prefix + "mmlock"
    private val keyProxyAlive = prefix + "proxy:alive"
    private fun keyEntry(uuid: UUID) = prefix + "entry:" + uuid
    private fun keyClaim(uuid: UUID) = prefix + "claim:" + uuid
    private fun keyServer(id: String) = prefix + "server:" + id
    private fun keyTravel(uuid: UUID) = prefix + "travel:" + uuid

    private val redis = GlobalRedis(
        host = cfg.redisHost,
        port = cfg.redisPort,
        password = readPassword(cfg.redisPasswordFile),
        database = cfg.redisDatabase,
        channels = listOf(chEvents, chProxyResult),
        handler = ::onRedisMessage
    )

    /** One ordered worker for every Redis write coming from game code. */
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CobbleRanked-GlobalQueue-io").apply { isDaemon = true }
    }

    private fun io(block: () -> Unit) {
        try {
            ioExecutor.execute {
                try {
                    block()
                } catch (e: Exception) {
                    log.error("[GlobalQueue] Redis task failed: ${e.message}", e)
                }
            }
        } catch (_: Exception) {
            // Executor already shut down (server stopping).
        }
    }

    /** The shared queue can be trusted; when false the local queue pairs on its own. */
    val healthy: Boolean get() = redis.healthy

    /** Snapshot of the shared queue for GUIs (size per format+type), refreshed every second off-thread. */
    @Volatile private var queueSizes: Map<Pair<BattleFormat, Boolean>, Int> = emptyMap()

    /** Same snapshot, entry by entry: who is searching in any region (for the pair-limit notice). */
    @Volatile var waitingSnapshot: List<QueueEntry> = emptyList()
        private set

    /** Host side: players we are waiting for, by traveller UUID. */
    private val pendingArrivals = ConcurrentHashMap<UUID, PendingArrival>()

    /** Transfer requests we sent to the proxy, by request id. */
    private val outgoing = ConcurrentHashMap<String, Outgoing>()

    /** Last time we asked the proxy to send each player home (avoids double requests from the sweep). */
    private val returning = ConcurrentHashMap<UUID, Long>()
    /** Our player leaving for a cross-region match: keeps them «in ranked» until they go (or it expires). */
    /** [published] is only written and read on [io]: true once the transfer was requested (the trip happened). */
    private class Departure(val matchId: String, val until: Long) { @Volatile var published = false }
    private val departing = ConcurrentHashMap<UUID, Departure>()

    /** Names of our queued players, for rewriting their shared entries. */
    private val names = ConcurrentHashMap<UUID, String>()

    private var loop: Job? = null

    private data class Party(
        val uuid: UUID, val name: String, val server: String, val format: BattleFormat,
        val elo: Int, val ranked: Boolean, val joinedAt: Long
    ) {
        fun toQueueEntry() = QueueEntry(uuid, format, elo, Instant.ofEpochMilli(joinedAt), ranked)
    }

    private data class PendingArrival(
        val matchId: String,
        val traveller: Party,
        val local: Party,
        val pair: MatchPair,
        val deadline: Long,
        @Volatile var arrivedAt: Long = 0L
    )

    private data class Outgoing(val player: UUID, val matchId: String, val goingHome: Boolean)

    init {
        require(serverId.matches(Regex("[a-z0-9_-]+"))) { "globalQueue.serverId must be this server's Velocity name" }
        log.info("[GlobalQueue] Enabled: server '$serverId', group '${cfg.group}'")
        loop = ServiceLocator.modScope.launch(Dispatchers.IO) {
            var tick = 0
            while (isActive) {
                try {
                    if (tick % 5 == 0) io { heartbeat() }
                    if (redis.healthy) {
                        refreshSnapshot()
                        tryMatchmaking()
                    }
                    checkPendingArrivals()
                    if (tick % 30 == 15) sweepStrays()
                } catch (e: Exception) {
                    log.error("[GlobalQueue] Loop error: ${e.message}", e)
                }
                tick++
                delay(1000)
            }
        }
    }

    private fun readPassword(file: String): String? {
        if (file.isBlank()) return null
        return try {
            Files.readString(Path.of(file)).trim().ifEmpty { null }
        } catch (e: Exception) {
            log.error("[GlobalQueue] Cannot read Redis password file $file: ${e.message}")
            null
        }
    }

    fun displayName(id: String): String = when {
        id == serverId && cfg.displayName.isNotBlank() -> cfg.displayName
        else -> id.replaceFirstChar { it.uppercase() }
    }

    // ── Queue membership (called by QueueManager, any thread) ───────────────────────────────────

    fun onQueued(entry: QueueEntry, playerName: String) {
        names[entry.uuid] = playerName
        io { writeEntry(entry, playerName) }
    }

    fun onDequeued(uuid: UUID) {
        names.remove(uuid)
        io {
            redis.srem(keyMembers, uuid.toString())
            redis.del(keyEntry(uuid))
        }
    }

    private fun writeEntry(entry: QueueEntry, playerName: String) {
        redis.hset(
            keyEntry(entry.uuid), mapOf(
                "name" to playerName,
                "server" to serverId,
                "format" to entry.format.name,
                "elo" to entry.elo.toString(),
                "ranked" to entry.isRanked.toString(),
                "joinedAt" to entry.joinedAt.toEpochMilli().toString()
            )
        )
        // Short TTL refreshed by our heartbeat: if this server dies its players drop out of the shared queue.
        redis.expire(keyEntry(entry.uuid), ENTRY_TTL)
        redis.sadd(keyMembers, entry.uuid.toString())
    }

    /** Players queued anywhere in the group, for the queue GUIs. */
    fun queueSize(format: BattleFormat, isRanked: Boolean): Int = queueSizes[format to isRanked] ?: 0

    /** True while this server waits for [uuid] to arrive, or [uuid] is waiting here for a travelling rival. */
    fun isBusy(uuid: UUID): Boolean =
        pendingArrivals.containsKey(uuid) || pendingArrivals.values.any { it.local.uuid == uuid } ||
            departingFor(uuid) != null

    /** The match [uuid] is leaving for, or null; an expired entry is dropped on the way. */
    private fun departingFor(uuid: UUID): String? {
        val d = departing[uuid] ?: return null
        if (d.until > System.currentTimeMillis()) return d.matchId
        departing.remove(uuid, d)
        return null
    }

    // ── Periodic work ────────────────────────────────────────────────────────────────────────────

    /** Runs on [io]: ordered with every join/leave, so it can never resurrect a player who just left. */
    private fun heartbeat() {
        val free = ServiceLocator.arenaManager.getStatistics().available
        redis.setEx(keyServer(serverId), SERVER_TTL, free.toString())
        // Rewrite our queued players' entries in full: heals anything lost while Redis was down.
        for (uuid in ServiceLocator.queueManager.localQueuedPlayers()) {
            val entry = ServiceLocator.queueManager.getQueueEntry(uuid) ?: continue
            writeEntry(entry, names[uuid] ?: "?")
        }
    }

    private fun readParty(uuid: UUID): Party? {
        val h = redis.hgetAll(keyEntry(uuid))
        if (h.isEmpty()) return null
        return try {
            Party(
                uuid = uuid,
                name = h["name"] ?: "?",
                server = h["server"] ?: return null,
                format = BattleFormat.valueOf(h["format"] ?: return null),
                elo = h["elo"]?.toInt() ?: return null,
                ranked = h["ranked"]?.toBoolean() ?: true,
                joinedAt = h["joinedAt"]?.toLong() ?: System.currentTimeMillis()
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun loadQueue(): List<Party> {
        val out = mutableListOf<Party>()
        for (member in redis.smembers(keyMembers)) {
            val uuid = runCatching { UUID.fromString(member) }.getOrNull()
            val party = uuid?.let { readParty(it) }
            if (party == null) {
                redis.srem(keyMembers, member) // expired entry: its server stopped refreshing it
                continue
            }
            out += party
        }
        return out
    }

    private fun refreshSnapshot() {
        val queue = loadQueue()
        queueSizes = queue.groupingBy { it.format to it.ranked }.eachCount()
        waitingSnapshot = queue.map { it.toQueueEntry() }
    }

    private fun tryMatchmaking() {
        if (ServiceLocator.seasonManager?.isPaused() == true) return
        // One pairer at a time across the group; the lock expires by itself if this server stops.
        if (!redis.setNx(keyMmLock, serverId, 3)) return
        val queue = loadQueue().filter { redis.get(keyClaim(it.uuid)) == null }
        if (queue.size < 2) return

        val proxyUp = redis.get(keyProxyAlive) != null
        val freeArenas = queue.map { it.server }.distinct()
            .associateWith { redis.get(keyServer(it))?.toIntOrNull() ?: -1 } // -1 = server not alive

        BattleFormat.enabledFormats().forEach { format ->
            val inFormat = queue.filter { it.format == format && (freeArenas[it.server] ?: -1) >= 0 }
            // Without the proxy nobody can travel: only pair players who share a server.
            val pools = if (proxyUp) listOf(inFormat) else inFormat.groupBy { it.server }.values.toList()
            for (pool in pools) {
                if (pool.size < 2) continue
                val byUuid = pool.associateBy { it.uuid }
                // Only pairs somebody can host: otherwise the same hostless pair would be picked again and again
                // while another one with a free arena keeps waiting.
                fun hasHost(x: QueueEntry, y: QueueEntry) =
                    listOfNotNull(byUuid[x.uuid]?.server, byUuid[y.uuid]?.server).any { (freeArenas[it] ?: 0) > 0 }
                val pair = ServiceLocator.matchmakingService
                    .findMatch(pool.map { it.toQueueEntry() }, format, ::hasHost) ?: continue
                val a = byUuid[pair.player1.uuid] ?: continue
                val b = byUuid[pair.player2.uuid] ?: continue
                val host = listOf(a.server, b.server).distinct().filter { (freeArenas[it] ?: 0) > 0 }.randomOrNull() ?: continue
                announceMatch(a, b, host)
            }
        }
    }

    private fun announceMatch(a: Party, b: Party, host: String) {
        val matchId = UUID.randomUUID().toString()
        if (!redis.setNx(keyClaim(a.uuid), matchId, CLAIM_TTL)) return
        if (!redis.setNx(keyClaim(b.uuid), matchId, CLAIM_TTL)) {
            redis.del(keyClaim(a.uuid))
            return
        }
        redis.srem(keyMembers, a.uuid.toString())
        redis.srem(keyMembers, b.uuid.toString())
        val msg = JsonObject().apply {
            addProperty("type", "MATCH")
            addProperty("matchId", matchId)
            addProperty("host", host)
            add("a", partyJson(a))
            add("b", partyJson(b))
        }
        log.info("[GlobalQueue] Pair ${a.name}@${a.server} vs ${b.name}@${b.server} (${a.format}) -> host $host, match $matchId")
        if (!redis.publish(chEvents, msg.toString())) {
            // Nobody heard it: undo the claims; the next heartbeat puts both back in the shared queue.
            redis.del(keyClaim(a.uuid), keyClaim(b.uuid))
        }
    }

    private fun partyJson(p: Party) = JsonObject().apply {
        addProperty("uuid", p.uuid.toString())
        addProperty("name", p.name)
        addProperty("server", p.server)
        addProperty("format", p.format.name)
        addProperty("elo", p.elo)
        addProperty("ranked", p.ranked)
        addProperty("joinedAt", p.joinedAt)
    }

    private fun parseParty(o: JsonObject) = Party(
        uuid = UUID.fromString(o.get("uuid").asString),
        name = o.get("name").asString,
        server = o.get("server").asString,
        format = BattleFormat.valueOf(o.get("format").asString),
        elo = o.get("elo").asInt,
        ranked = o.get("ranked").asBoolean,
        joinedAt = o.get("joinedAt").asLong
    )

    // ── Redis events (subscriber thread -> server thread) ────────────────────────────────────────

    private fun onRedisMessage(channel: String, raw: String) {
        val msg = JsonParser.parseString(raw).asJsonObject
        when (channel) {
            chEvents -> when (msg.get("type")?.asString) {
                "MATCH" -> server.execute { onMatch(msg) }
                "CANCEL" -> server.execute { onCancel(msg) }
            }
            chProxyResult -> server.execute { onProxyResult(msg) }
        }
    }

    private fun onMatch(msg: JsonObject) {
        val matchId = msg.get("matchId").asString
        val host = msg.get("host").asString
        val a = parseParty(msg.getAsJsonObject("a"))
        val b = parseParty(msg.getAsJsonObject("b"))
        val mine = listOf(a, b).filter { it.server == serverId }
        if (mine.isEmpty()) return

        // A region still on an older version (staggered restarts) may announce a pair at its limit.
        if (PairLimit.isBlocked(a.uuid, b.uuid)) {
            log.info("[GlobalQueue] Match $matchId refused: ${a.name} and ${b.name} used their rewarded matches")
            publishCancel(matchId, "ya jugaron el máximo de partidas entre sí", listOf(a.uuid, b.uuid))
            return
        }

        // All our players leave the local queue together, atomically with local pairing, or none does.
        val offline = mine.firstOrNull { server.playerManager.getPlayer(it.uuid) == null }
        if (offline != null || !ServiceLocator.queueManager.takeForMatch(mine.map { it.uuid })) {
            log.info("[GlobalQueue] A player of match $matchId is no longer available here, cancelling")
            publishCancel(matchId, "un jugador ya no estaba en la cola", listOf(a.uuid, b.uuid))
            return
        }

        val pair = MatchPair(a.toQueueEntry(), b.toQueueEntry())
        if (a.server == b.server) {
            if (host == serverId) startLocal(matchId, pair, listOf(a, b)) // same region: a plain local match
            return
        }

        val traveller = if (a.server == host) b else a
        val local = if (a.server == host) a else b
        if (host == serverId) {
            // We host: wait for the rival to arrive.
            pendingArrivals[traveller.uuid] = PendingArrival(
                matchId, traveller, local, pair,
                deadline = System.currentTimeMillis() + cfg.arrivalTimeoutSeconds * 1000L
            )
            RestrictionService.setLevel(local.uuid, RestrictionLevel.READY_CHECK)
            server.playerManager.getPlayer(local.uuid)?.let {
                matchTitle(it, "§a¡Rival encontrado!", "§f${traveller.name} §7viene desde §e${displayName(traveller.server)}")
                it.sendMessage(Text.literal("§a[Ranked] §fRival encontrado: §e${traveller.name}§f. Viene desde §e${displayName(traveller.server)}§f; el combate empieza cuando llegue."))
            }
        } else if (traveller.server == serverId) {
            // Our player travels to the host region.
            val player = server.playerManager.getPlayer(traveller.uuid) ?: return
            RestrictionService.setLevel(traveller.uuid, RestrictionLevel.READY_CHECK)
            departing[traveller.uuid] = Departure(matchId, System.currentTimeMillis() + DEPART_TTL_MS)
            matchTitle(player, "§a¡Rival encontrado!", "§7Viajando a §e${displayName(host)}§7...")
            player.sendMessage(Text.literal("§a[Ranked] §fRival encontrado: §e${local.name}§f. Te llevamos a §e${displayName(host)}§f para el combate; al terminar volverás aquí."))
            val travel = JsonObject().apply {
                addProperty("matchId", matchId)
                addProperty("origin", serverId)
                addProperty("host", host)
            }.toString()
            // No trip without a way back: the transfer is only requested once the travel record (which the host
            // and the stray sweep use to send them home) is saved. The 2 s pause lets them read the title.
            io {
                if (!redis.setEx(keyTravel(traveller.uuid), TRAVEL_TTL, travel)) {
                    server.execute {
                        cleanupLocal(traveller.uuid)
                        server.playerManager.getPlayer(traveller.uuid)?.sendMessage(
                            Text.literal("§c[Ranked] §fNo se pudo preparar el viaje. Combate cancelado, sin penalización.")
                        )
                    }
                    publishCancel(matchId, "no se pudo preparar el viaje", listOf(a.uuid, b.uuid))
                    return@io
                }
                ServiceLocator.modScope.launch {
                    delay(2000)
                    // Cancelled during the pause (cleanupLocal dropped the departure): stay home.
                    // Checked again on [io], ordered with the cancel's record cleanup below.
                    io {
                        val d = departing[traveller.uuid]
                        if (d != null && departingFor(traveller.uuid) == matchId) {
                            d.published = true
                            sendToServer(traveller.uuid, host, matchId, goingHome = false)
                        }
                    }
                }
            }
        }
    }

    private fun startLocal(matchId: String, pair: MatchPair, players: List<Party>) {
        players.forEach { RestrictionService.clear(it.uuid) }
        val match = ServiceLocator.battleCoordinator.startMatch(pair)
        if (match == null) {
            log.warn("[GlobalQueue] Match $matchId could not start here (no free arena?), returning players to the queue")
            players.forEach { p ->
                server.playerManager.getPlayer(p.uuid)?.sendMessage(Text.literal("§e[Ranked] §fNo había arena libre; vuelves a la cola."))
                requeue(p)
            }
        }
        releaseClaims(players.map { it.uuid })
    }

    private fun onCancel(msg: JsonObject) {
        val matchId = msg.get("matchId").asString
        val reason = msg.get("reason")?.asString ?: ""
        // Players of this match still sitting in our local queue: free their claim so they can pair again.
        msg.getAsJsonArray("players")?.mapNotNull { runCatching { UUID.fromString(it.asString) }.getOrNull() }
            ?.filter { ServiceLocator.queueManager.getQueueEntry(it) != null }
            ?.let { releaseClaims(it) }
        // Host side: stop waiting, put our player back in the queue.
        pendingArrivals.entries.filter { it.value.matchId == matchId }.forEach { (travellerUuid, pending) ->
            pendingArrivals.remove(travellerUuid)
            val local = server.playerManager.getPlayer(pending.local.uuid)
            if (local != null) {
                local.sendMessage(Text.literal("§e[Ranked] §fEl combate se ha cancelado ($reason). Vuelves a la cola, sin penalización."))
                requeue(pending.local)
            } else {
                cleanupLocal(pending.local.uuid)
            }
            // If the traveller made it here anyway, send them home.
            if (server.playerManager.getPlayer(travellerUuid) != null) sendHomeLater(travellerUuid, 0)
        }
        // Traveller side, cancelled during the 2 s pause (no transfer requested yet): free them, no trip.
        departing.entries.filter { it.value.matchId == matchId && outgoing.values.none { o -> o.player == it.key } }
            .forEach { (uuid, d) ->
                server.playerManager.getPlayer(uuid)?.sendMessage(Text.literal("§e[Ranked] §fEl combate se ha cancelado ($reason). Sin penalización."))
                cleanupLocal(uuid)
                // No trip happened: drop the travel record. Once the transfer was requested (even if Velocity
                // already confirmed it) the record stays: the host needs it to send them back. Ordered on [io]
                // with the transfer, which sets [Departure.published] before requesting it.
                io { if (!d.published) redis.del(keyTravel(uuid)) }
            }
        // Traveller side, still here: free them. The travel record stays: if the transfer still completes,
        // the host uses it to send them straight back.
        outgoing.values.filter { it.matchId == matchId && !it.goingHome }.forEach { o ->
            server.playerManager.getPlayer(o.player)?.let {
                it.sendMessage(Text.literal("§e[Ranked] §fEl combate se ha cancelado ($reason). Sin penalización."))
                cleanupLocal(o.player)
            }
        }
    }

    private fun onProxyResult(msg: JsonObject) {
        val id = msg.get("id")?.asString ?: return
        val o = outgoing.remove(id) ?: return
        val status = msg.get("status")?.asString ?: "FAILED"
        if (status == "SUCCESS" || status == "ALREADY_CONNECTED") return
        val detail = msg.get("detail")?.asString ?: ""
        log.warn("[GlobalQueue] Transfer of ${o.player} failed: $status $detail")
        val player = server.playerManager.getPlayer(o.player)
        if (o.goingHome) {
            returning.remove(o.player) // the sweep will try again
            player?.sendMessage(Text.literal("§e[Ranked] §fNo pudimos devolverte a tu región ahora; lo reintentamos en unos segundos."))
            return
        }
        player ?: return // already gone: the transfer worked after all, or they logged out
        cleanupLocal(o.player)
        player.sendMessage(Text.literal("§c[Ranked] §fNo se pudo viajar a la región del combate. Combate cancelado, sin penalización."))
        publishCancel(o.matchId, "no se pudo viajar", listOf(o.player))
    }

    // ── Travelling ───────────────────────────────────────────────────────────────────────────────

    /** Call from [io] or another non-server thread. */
    private fun sendToServer(uuid: UUID, target: String, matchId: String, goingHome: Boolean) {
        val id = UUID.randomUUID().toString()
        outgoing[id] = Outgoing(uuid, matchId, goingHome)
        val sent = redis.publish(chProxyTransfer, JsonObject().apply {
            addProperty("id", id)
            addProperty("player", uuid.toString())
            addProperty("server", target)
            addProperty("from", serverId) // the proxy only obeys the server the player is on right now
            addProperty("ts", System.currentTimeMillis()) // and only fresh requests
        }.toString())
        log.info("[GlobalQueue] Transfer request $id: $uuid -> $target (${if (goingHome) "home" else "match $matchId"})")
        val failure = { status: String -> JsonObject().apply { addProperty("id", id); addProperty("status", status) } }
        if (!sent) {
            server.execute { onProxyResult(failure("FAILED")) }
            return
        }
        // A proxy that never answers must not leave the player stuck.
        ServiceLocator.modScope.launch {
            delay(15_000)
            if (outgoing.containsKey(id)) server.execute {
                if (server.playerManager.getPlayer(uuid) != null) onProxyResult(failure("TIMEOUT")) else outgoing.remove(id)
            }
        }
    }

    /** Called on every play-phase JOIN of this server (server thread). */
    fun onPlayerJoin(player: ServerPlayerEntity) {
        val uuid = player.uuid
        pendingArrivals[uuid]?.let {
            it.arrivedAt = System.currentTimeMillis()
            log.info("[GlobalQueue] ${player.name.string} arrived for match ${it.matchId}")
            return
        }
        io {
            val travel = readTravel(uuid).getOrNull() ?: return@io
            val origin = travel.first
            if (origin == serverId) {
                redis.del(keyTravel(uuid)) // back home: the trip is over
                returning.remove(uuid)
                departing.remove(uuid)
            } else {
                // Here for a match that is no longer waiting for them (cancelled, timed out, reconnect): go home.
                server.execute {
                    if (!ServiceLocator.battleCoordinator.isInMatch(uuid) && !isBusy(uuid)) {
                        player.sendMessage(Text.literal("§e[Ranked] §fEse combate ya no está activo; te devolvemos a §e${displayName(origin)}§f."))
                        sendHomeLater(uuid, 2)
                    }
                }
            }
        }
    }

    /**
     * 2.4.50 · True when this player came from another region for a global-queue match (blocking Redis read: call it off
     * the server thread). A failed read counts as a visitor: never queue here someone who may be sent home.
     */
    fun esVisitante(uuid: UUID): Boolean = readTravel(uuid).fold(
        onSuccess = { t -> t != null && t.first != serverId },
        onFailure = { true }
    )

    /** (origin, matchId) of a player's trip; success(null) when they are not travelling. */
    private fun readTravel(uuid: UUID): Result<Pair<String, String>?> = redis.getChecked(keyTravel(uuid)).map { raw ->
        raw ?: return@map null
        val o = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return@map null
        val origin = o.get("origin")?.asString ?: return@map null
        origin to (o.get("matchId")?.asString ?: "")
    }

    private fun checkPendingArrivals() {
        val now = System.currentTimeMillis()
        for ((travellerUuid, p) in pendingArrivals.entries.toList()) {
            val localOnline = server.playerManager.getPlayer(p.local.uuid) != null
            when {
                !localOnline -> {
                    pendingArrivals.remove(travellerUuid)
                    publishCancel(p.matchId, "${p.local.name} se ha desconectado", listOf(p.local.uuid, travellerUuid))
                    server.execute {
                        cleanupLocal(p.local.uuid)
                        if (server.playerManager.getPlayer(travellerUuid) != null) sendHomeLater(travellerUuid, 2)
                    }
                }
                p.arrivedAt == 0L && now > p.deadline -> {
                    pendingArrivals.remove(travellerUuid)
                    log.warn("[GlobalQueue] ${p.traveller.name} did not arrive for match ${p.matchId}, cancelling")
                    publishCancel(p.matchId, "${p.traveller.name} no llegó a tiempo", listOf(p.local.uuid, travellerUuid))
                    server.execute {
                        server.playerManager.getPlayer(p.local.uuid)?.sendMessage(
                            Text.literal("§e[Ranked] §fTu rival no ha llegado a tiempo. Vuelves a la cola, sin penalización.")
                        )
                        requeue(p.local)
                    }
                }
                // Give CustomCoreSCC a moment to finish its own join teleport before the match takes over.
                // Removed from pendingArrivals inside startCrossRegion, on the server thread, in the same task that
                // registers the match: they never look "free" (and sweepable back home) in between.
                p.arrivedAt != 0L && now - p.arrivedAt >= ARRIVAL_SETTLE_MS -> server.execute {
                    if (pendingArrivals.remove(travellerUuid, p)) startCrossRegion(p)
                }
            }
        }
    }

    private fun startCrossRegion(p: PendingArrival) {
        releaseClaims(listOf(p.local.uuid, p.traveller.uuid))
        val travellerHere = server.playerManager.getPlayer(p.traveller.uuid) != null
        if (!travellerHere || server.playerManager.getPlayer(p.local.uuid) == null) {
            publishCancel(p.matchId, "un jugador se ha desconectado", listOf(p.local.uuid, p.traveller.uuid))
            cleanupLocal(p.local.uuid)
            if (travellerHere) sendHomeLater(p.traveller.uuid, 2)
            return
        }
        RestrictionService.clear(p.local.uuid)
        RestrictionService.clear(p.traveller.uuid)
        val match = ServiceLocator.battleCoordinator.startMatch(p.pair)
        if (match == null) {
            log.warn("[GlobalQueue] Cross-region match ${p.matchId} could not start (no free arena?)")
            server.playerManager.getPlayer(p.local.uuid)?.sendMessage(Text.literal("§e[Ranked] §fNo había arena libre; vuelves a la cola."))
            requeue(p.local)
            server.playerManager.getPlayer(p.traveller.uuid)?.sendMessage(Text.literal("§e[Ranked] §fNo había arena libre; te devolvemos a tu región."))
            sendHomeLater(p.traveller.uuid, 2)
        } else {
            log.info("[GlobalQueue] Cross-region match ${p.matchId} started as local match ${match.id}")
        }
    }

    /** Called by BattleCoordinator whenever a match closes (ended or cancelled). */
    fun onMatchClosed(match: Match) {
        match.players.forEach { sendHomeLater(it.uuid, cfg.returnDelaySeconds) }
    }

    /** Sends [uuid] back to their region if they are a visitor here and not in a match. Safe to call for anyone. */
    private fun sendHomeLater(uuid: UUID, delaySeconds: Int) {
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val (origin, matchId) = readTravel(uuid).getOrNull() ?: return@launch
            if (origin == serverId) return@launch
            delay(delaySeconds * 1000L)
            if (server.playerManager.getPlayer(uuid) == null) return@launch
            if (ServiceLocator.battleCoordinator.isInMatch(uuid) || isBusy(uuid)) return@launch
            val last = returning[uuid]
            if (last != null && System.currentTimeMillis() - last < 20_000) return@launch
            returning[uuid] = System.currentTimeMillis()
            server.execute {
                server.playerManager.getPlayer(uuid)?.sendMessage(Text.literal("§a[Ranked] §fVolviendo a §e${displayName(origin)}§f..."))
            }
            sendToServer(uuid, origin, matchId, goingHome = true)
        }
    }

    /** Every 30 s: anyone stranded in this region after a trip (lost message, failed return) is sent home. */
    private fun sweepStrays() {
        // Expired departures of players who never came back to this server (2.4.25).
        val now = System.currentTimeMillis()
        departing.entries.removeIf { it.value.until < now }
        val online = try {
            server.submit<List<UUID>> { server.playerManager.playerList.map { it.uuid } }.get(2, TimeUnit.SECONDS)
        } catch (_: Exception) {
            return
        }
        for (uuid in online) {
            if (ServiceLocator.battleCoordinator.isInMatch(uuid) || isBusy(uuid)) continue
            sendHomeLater(uuid, 0)
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────────────────────

    private fun publishCancel(matchId: String, reason: String, players: List<UUID>) {
        val payload = JsonObject().apply {
            addProperty("type", "CANCEL")
            addProperty("matchId", matchId)
            addProperty("reason", reason)
            add("players", JsonArray().apply { players.forEach { add(it.toString()) } })
        }.toString()
        io { redis.publish(chEvents, payload) }
    }

    private fun releaseClaims(uuids: List<UUID>) {
        val keys = uuids.map { keyClaim(it) }.toTypedArray()
        io { redis.del(*keys) }
    }

    /** Server thread. */
    private fun cleanupLocal(uuid: UUID) {
        departing.remove(uuid)
        if (RestrictionService.getLevel(uuid) == RestrictionLevel.READY_CHECK) RestrictionService.clear(uuid)
        releaseClaims(listOf(uuid))
    }

    /** Server thread. Puts a player whose match fell through back in the queue, with the same checks as joining by hand. */
    private fun requeue(p: Party) {
        cleanupLocal(p.uuid)
        val player = server.playerManager.getPlayer(p.uuid) ?: return
        val banned = BannedInventory.carried(player, p.format) // inventory read on the server thread
        ServiceLocator.modScope.launch(Dispatchers.IO) {
            val season = ServiceLocator.seasonManager?.currentSeason?.name
                ?: ServiceLocator.seasonRepository.findCurrent()?.name ?: "Unknown"
            val stats = runCatching { ServiceLocator.formatStatsRepository.find(p.uuid, p.format, season) }.getOrNull()
            val result = ServiceLocator.queueManager.addToQueue(
                playerUuid = p.uuid,
                format = p.format,
                stats = stats,
                bannedItems = banned,
                isRanked = p.ranked
            )
            if (result !is QueueResult.Success) {
                log.info("[GlobalQueue] Re-queue of ${p.name} not done: $result")
                server.execute { player.sendMessage(Text.literal("§e[Ranked] §fNo se pudo volver a la cola automáticamente; apúntate de nuevo.")) }
            }
        }
    }

    private fun matchTitle(player: ServerPlayerEntity, title: String, subtitle: String) {
        player.networkHandler.sendPacket(TitleFadeS2CPacket(10, 60, 10))
        player.networkHandler.sendPacket(TitleS2CPacket(Text.literal(title)))
        player.networkHandler.sendPacket(SubtitleS2CPacket(Text.literal(subtitle)))
        com.gashi.cobbleranked.presentation.util.SoundUtil.playMatchFound(player)
    }

    fun shutdown() {
        loop?.cancel()
        ioExecutor.shutdown()
        try {
            ioExecutor.awaitTermination(3, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
        }
        redis.del(keyServer(serverId))
        redis.close()
    }

    private companion object {
        /** 2 s pause + transfer + its 15 s timeout, with margin. */
        private const val DEPART_TTL_MS = 30_000L
        const val ENTRY_TTL = 20L
        const val SERVER_TTL = 15L
        const val CLAIM_TTL = 60L
        const val TRAVEL_TTL = 3 * 3600L
        const val ARRIVAL_SETTLE_MS = 3000L
    }
}
