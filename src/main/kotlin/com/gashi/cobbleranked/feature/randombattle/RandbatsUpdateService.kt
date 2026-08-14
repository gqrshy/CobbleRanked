package com.gashi.cobbleranked.feature.randombattle

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.RandbatsAutoUpdateConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.fabricmc.loader.api.FabricLoader
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration

class RandbatsUpdateService(
    private val config: RandbatsAutoUpdateConfig,
    private val scope: CoroutineScope
) {
    private val logger = LoggerFactory.getLogger("CobbleRanked-Randbats")
    private var updateJob: Job? = null

    private val httpClient: HttpClient by lazy {
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(config.timeoutSeconds.toLong()))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build()
    }

    fun collectRequiredSetsFiles(): Set<String> = buildSet {
        add(ServiceLocator.config.battle.randomBattle.setsFile)
        val preset = ServiceLocator.seasonManager?.currentPreset
        preset?.let { p ->
            listOf(p.randomSingles, p.randomDoubles, p.randomTriples)
                .mapNotNull { it.setsFile }
                .forEach(::add)
        }
    }

    suspend fun ensureLoaded(files: Set<String> = collectRequiredSetsFiles()): Boolean = withContext(Dispatchers.IO) {
        var allOk = true
        for (setsFile in files) {
            if (RandomBattleDataStore.isReady(setsFile)) continue
            if (!loadOne(setsFile)) allOk = false
        }
        allOk
    }

    // Single-file load order: local -> backup -> bundled -> fetch.
    private suspend fun loadOne(setsFile: String): Boolean {
        // 1. Local custom file.
        val localTarget = localSetsDir().resolve(setsFile)
        if (Files.exists(localTarget)) {
            try {
                if (RandomBattleDataStore.loadAndResolve(setsFile, Files.readString(localTarget))) {
                    logger.info("[Randbats] Loaded local custom $setsFile")
                    return true
                }
            } catch (e: Exception) {
                logger.warn("[Randbats] Local $setsFile unreadable, falling back: ${e.message}")
            }
        }
        // 2. Backup (previous successful fetch).
        val backupTarget = backupDir().resolve(setsFile)
        if (Files.exists(backupTarget)) {
            try {
                if (RandomBattleDataStore.loadAndResolve(setsFile, Files.readString(backupTarget))) {
                    logger.info("[Randbats] Loaded backup $setsFile")
                    return true
                }
            } catch (e: Exception) {
                logger.warn("[Randbats] Backup $setsFile unreadable, falling back: ${e.message}")
            }
        }
        // 3. Bundled JAR resource.
        val resourcePath = "/assets/cobbleranked/random_battle/$setsFile"
        if (RandomBattleDataStore::class.java.getResourceAsStream(resourcePath) != null) {
            RandomBattleDataStore.initialize(setsFile, resourcePath)
            if (RandomBattleDataStore.isReady(setsFile)) return true
        }
        // 4. Fetch now (only if auto-update enabled).
        if (config.enabled) {
            logger.info("[Randbats] $setsFile not found locally/bundled; fetching now from ${config.sourceUrl}")
            if (fetchOne(setsFile)) return true
        }
        // 5. Auto-generated sets only — a server whose whole pool is custom species needs no JSON at all.
        if (ServiceLocator.config.battle.randomBattle.autoSets.enabled) {
            if (RandomBattleDataStore.loadAndResolve(setsFile, "{}")) {
                logger.info("[Randbats] $setsFile built entirely from auto-generated sets")
                return true
            }
        }
        logger.warn("[Randbats] $setsFile could not be loaded from any source; format will be hidden")
        return false
    }

    private suspend fun fetchOne(setsFile: String): Boolean {
        val url = "${config.sourceUrl.trimEnd('/')}/$setsFile"
        val rawJson = retryingFetch(url) ?: run {
            logger.warn("[Randbats] Fetch failed for $setsFile ($url); staying hidden / keeping previous")
            return false
        }
        return try {
            val loaded = RandomBattleDataStore.loadAndResolve(setsFile, rawJson)
            if (!loaded) {
                logger.error("[Randbats] $setsFile: fetched data parsed to 0 species; not loaded")
                return false
            }
            runCatching { saveBackup(setsFile, rawJson) }
                .onFailure { logger.warn("[Randbats] Backup save failed for $setsFile: ${it.message}") }
            logger.info("[Randbats] $setsFile: fetched and loaded (${RandomBattleDataStore.species(setsFile).size} species)")
            true
        } catch (e: Exception) {
            logger.error("[Randbats] $setsFile: fetch parse failed: ${e.message}")
            false
        }
    }

    suspend fun performUpdate(): Boolean = withContext(Dispatchers.IO) {
        var anyUpdated = false
        for (setsFile in collectRequiredSetsFiles()) {
            // Local custom files take priority (same as loadOne); don't clobber them with fetched data.
            if (Files.exists(localSetsDir().resolve(setsFile))) {
                logger.info("[Randbats] $setsFile has a local custom file; skipping auto-update for it")
                continue
            }
            if (fetchOne(setsFile)) anyUpdated = true
        }
        anyUpdated
    }

    fun start() {
        if (!config.enabled) {
            logger.info("[Randbats] Auto-update disabled")
            return
        }
        if (!shouldThisServerUpdate()) {
            logger.info("[Randbats] Periodic auto-update skipped on this server (not the battle server)")
            return
        }
        val intervalMs = config.intervalHours * 60 * 60 * 1000L
        updateJob = scope.launch {
            delay(config.initialDelayMinutes * 60 * 1000L)
            while (isActive) {
                if (shouldThisServerUpdate()) {
                    try { performUpdate() } catch (e: Exception) {
                        logger.error("[Randbats] Auto-update error: ${e.message}", e)
                    }
                }
                delay(intervalMs)
            }
        }
        logger.info("[Randbats] Auto-update started (every ${config.intervalHours}h from ${config.sourceUrl})")
    }

    fun stop() {
        updateJob?.cancel()
        updateJob = null
    }

    private fun shouldThisServerUpdate(): Boolean {
        val crossServerManager = ServiceLocator.crossServerManager
        if (crossServerManager == null || !crossServerManager.isEnabled) return true
        if (config.battleServerOnly) return crossServerManager.isBattleServer()
        return true
    }

    private fun retryingFetch(url: String): String? {
        val attempts = config.maxRetries.coerceAtLeast(1)
        var lastStatus = -1
        for (attempt in 1..attempts) {
            try {
                val request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(config.timeoutSeconds.toLong()))
                    .GET()
                    .build()
                val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
                lastStatus = response.statusCode()
                if (response.statusCode() == 429) {
                    val retryAfter = response.headers().firstValue("Retry-After").orElse(null)?.toIntOrNull()
                    if (retryAfter != null) {
                        Thread.sleep((retryAfter * 1000L).coerceAtMost(config.retryDelaySeconds * 1000L * 2))
                        continue
                    }
                }
                if (response.statusCode() in 200..299) return response.body()
                logger.warn("[Randbats] GET $url -> ${response.statusCode()}")
            } catch (e: Exception) {
                logger.warn("[Randbats] GET $url attempt $attempt/$attempts failed: ${e.message}")
            }
            if (attempt < attempts) Thread.sleep(config.retryDelaySeconds * 1000L)
        }
        logger.error("[Randbats] GET $url failed after $attempts attempts (last status $lastStatus)")
        return null
    }

    private fun saveBackup(setsFile: String, rawJson: String) {
        val dir = backupDir()
        Files.createDirectories(dir)
        val target = dir.resolve(setsFile)
        val tmp = dir.resolve("$setsFile.tmp")
        Files.writeString(tmp, rawJson)
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun backupDir(): Path =
        FabricLoader.getInstance().configDir.resolve("cobbleranked/${config.backupDir}").toFile().toPath()

    private fun localSetsDir(): Path =
        FabricLoader.getInstance().configDir.resolve("cobbleranked/${ServiceLocator.config.battle.randomBattle.localSetsDir}").toFile().toPath()
}
