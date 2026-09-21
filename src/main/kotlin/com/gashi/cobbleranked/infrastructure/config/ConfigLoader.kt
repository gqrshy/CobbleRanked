package com.gashi.cobbleranked.infrastructure.config

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.infrastructure.config.model.*
import java.nio.file.Path
import kotlin.io.path.*

object ConfigLoader {
    private val yaml = Yaml(
        configuration = YamlConfiguration(
            strictMode = true,
            encodeDefaults = false
        )
    )

    // Lenient recovery parser: ignores unknown/legacy keys. A single stray or renamed property must
    // NOT collapse an entire config file to hard-coded defaults — for config.yaml that silently drops
    // the database back to local SQLite instead of the configured MySQL/Mongo, which fragments
    // leaderboards and rewards across instances. Known values are still type-checked here; only
    // unrecognized keys are dropped.
    private val lenientYaml = Yaml(
        configuration = YamlConfiguration(
            strictMode = false,
            encodeDefaults = false
        )
    )

    /**
     * Parse [text] strictly; if that fails purely on unknown/legacy keys, retry leniently so the rest
     * of the file (e.g. database.type) still loads. Returns null only if even the lenient parse fails
     * (genuine syntax/type error) — callers then fall back to defaults.
     */
    private fun <T> decodeResilient(
        serializer: kotlinx.serialization.KSerializer<T>,
        text: String,
        fileName: String
    ): T? {
        return try {
            yaml.decodeFromString(serializer, text)
        } catch (strict: Exception) {
            try {
                val recovered = lenientYaml.decodeFromString(serializer, text)
                val banner = "━".repeat(72)
                CobbleRankedMod.logger.warn(banner)
                CobbleRankedMod.logger.warn("[CobbleRanked] CONFIG has unknown/legacy keys — IGNORED them and loaded the rest")
                CobbleRankedMod.logger.warn("[CobbleRanked]   file: $fileName")
                CobbleRankedMod.logger.warn("[CobbleRanked]   detail: ${strict.message}")
                CobbleRankedMod.logger.warn("[CobbleRanked]   ► The file LOADED with its real values (NOT on defaults). Remove the listed key to silence this.")
                CobbleRankedMod.logger.warn(banner)
                recovered
            } catch (_: Exception) {
                null
            }
        }
    }

    fun load(basePath: Path): AppConfig {
        basePath.createDirectories()
        val integrationsPath = basePath / "integrations"

        checkForDeprecatedBattleConfig(basePath / "battle.yaml")
        checkForDeprecatedMatchmakingConfig(basePath / "matchmaking.yaml")
        checkForDeprecatedEloConfig(basePath)
        checkForDeprecatedTimezoneConfigs(basePath)

        return AppConfig(
            main = loadOrCreate(basePath / "config.yaml", MainConfig.serializer(), MainConfig(), "config.yaml"),
            battle = loadOrCreate(basePath / "battle.yaml", BattleConfig.serializer(), BattleConfig(), "battle.yaml"),
            matchmaking = loadOrCreate(basePath / "matchmaking.yaml", MatchmakingConfig.serializer(), MatchmakingConfig(), "matchmaking.yaml"),
            arenas = loadOrCreate(basePath / "arenas.yaml", ArenaConfig.serializer(), ArenaConfig(), "arenas.yaml"),
            season = loadOrCreate(basePath / "season.yaml", SeasonConfig.serializer(), SeasonConfig(), "season.yaml"),
            rewards = loadOrCreate(basePath / "rewards.yaml", RewardConfig.serializer(), RewardConfig(), "rewards.yaml"),
            elo = loadOrCreate(basePath / "elo.yaml", EloConfig.serializer(), EloConfig(), "elo.yaml"),
            missions = loadOrCreate(basePath / "missions.yaml", MissionConfig.serializer(), MissionConfig.default(), "missions.yaml"),
            luckPerms = loadOrCreateBaseOrIntegrations(basePath, integrationsPath, LuckPermsConfig.serializer(), LuckPermsConfig(), "luckperms.yaml"),
            restrictions = loadOrCreate(basePath / "restrictions.yaml", RestrictionConfig.serializer(), RestrictionConfig(), "restrictions.yaml"),
            api = loadOrCreate(basePath / "api.yaml", ApiConfig.serializer(), ApiConfig(), "api.yaml"),
            sounds = loadOrCreate(basePath / "sounds.yaml", SoundConfig.serializer(), SoundConfig(), "sounds.yaml"),
            cosmetics = loadOrCreate(basePath / "cosmetics.yaml", CosmeticsConfig.serializer(), CosmeticsConfig(), "cosmetics.yaml")
        )
    }

    /**
     * Log a boxed deprecated-config warning.
     * Each line is a separate logger.warn() call so the logging framework
     * adds the standard prefix to every line and the box stays aligned.
     */
    private fun logDeprecatedWarning(field: String, configName: String, migrationMessage: String) {
        val innerWidth = 66
        val border = "┌${"─".repeat(innerWidth)}┐"
        val bottom = "└${"─".repeat(innerWidth)}┘"
        fun line(text: String): String = "│${text.padEnd(innerWidth)}│"

        CobbleRankedMod.logger.warn(border)
        CobbleRankedMod.logger.warn(line("  DEPRECATED CONFIG"))
        CobbleRankedMod.logger.warn(line("  Found '$field' in $configName"))
        CobbleRankedMod.logger.warn(line("  $migrationMessage"))
        CobbleRankedMod.logger.warn(line("  Remove this field from $configName to silence this warning."))
        CobbleRankedMod.logger.warn(bottom)
    }

    /**
     * Check for deprecated battle config fields.
     */
    private fun checkForDeprecatedBattleConfig(battlePath: Path) {
        if (!battlePath.exists()) return
        try {
            val content = battlePath.readText()
            listOf("enabledFormats:", "formats:").forEach { field ->
                if (content.contains(field)) {
                    logDeprecatedWarning(field, "battle.yaml", "Format-specific settings have moved to season_presets/")
                }
            }
        } catch (_: Exception) {}
    }

    /**
     * Check for deprecated matchmaking config fields.
     */
    private fun checkForDeprecatedMatchmakingConfig(matchmakingPath: Path) {
        if (!matchmakingPath.exists()) return
        try {
            val content = matchmakingPath.readText()
            listOf("formatRules:", "defaultEloRange:", "expansionDelaySeconds:").forEach { field ->
                if (content.contains(field)) {
                    logDeprecatedWarning(field, "matchmaking.yaml", "Matchmaking rules have moved to season_presets/")
                }
            }
        } catch (_: Exception) {}
    }

    /**
     * Check for deprecated floorElo field in eloDecay section of elo.yaml.
     * floorElo should be at top level of EloConfig, not in EloDecayConfig.
     */
    private fun checkForDeprecatedEloConfig(basePath: Path) {
        val eloPath = basePath / "elo.yaml"
        if (eloPath.exists()) {
            try {
                val content = eloPath.readText()
                // Check if floorElo appears in eloDecay section
                if (content.contains("eloDecay:") && content.contains("floorElo:")) {
                    // Simple heuristic: if floorElo appears after eloDecay tag
                    val eloDecayIndex = content.indexOf("eloDecay:")
                    val floorEloIndex = content.indexOf("floorElo:")
                    if (floorEloIndex > eloDecayIndex) {
                        logDeprecatedWarning("floorElo", "elo.yaml", "Use top-level 'floorElo' in elo.yaml instead (under eloDecay section)")
                    }
                }
            } catch (_: Exception) {}
        }
    }

    /**
     * Check for deprecated timezone fields in battle.yaml and missions.yaml.
     * Timezone is now configured globally in config.yaml.
     */
    private fun checkForDeprecatedTimezoneConfigs(basePath: Path) {
        val battlePath = basePath / "battle.yaml"
        if (battlePath.exists()) {
            try {
                val content = battlePath.readText()
                if (content.contains("resetTimezone:")) {
                    logDeprecatedWarning("resetTimezone", "battle.yaml", "Use the global 'timezone' field in config.yaml instead")
                }
            } catch (_: Exception) {}
        }

        val missionsPath = basePath / "missions.yaml"
        if (missionsPath.exists()) {
            try {
                val content = missionsPath.readText()
                listOf("dailyResetTimezone:", "weeklyResetTimezone:").forEach { field ->
                    if (content.contains(field)) {
                        logDeprecatedWarning(field, "missions.yaml", "Use the global 'timezone' field in config.yaml instead")
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun <T> loadOrCreate(path: Path, serializer: kotlinx.serialization.KSerializer<T>, default: T, resourceName: String): T {
        // Also check for legacy .json files and migrate
        val legacyJsonPath = path.parent?.resolve(path.fileName.toString().replace(".yaml", ".json"))

        return when {
            path.exists() -> {
                decodeResilient(serializer, path.readText(), path.fileName.toString()) ?: run {
                    // Even lenient parsing failed → genuine syntax/type error. SHOUT loud (audit B5):
                    // silently falling back to defaults has burned multiple players.
                    val banner = "━".repeat(72)
                    CobbleRankedMod.logger.error(banner)
                    CobbleRankedMod.logger.error("[CobbleRanked] CONFIG PARSE FAILED — falling back to hard-coded defaults")
                    CobbleRankedMod.logger.error("[CobbleRanked]   file: ${path.fileName}")
                    CobbleRankedMod.logger.error("[CobbleRanked]   ► This is a real syntax/type error (not just an unknown key).")
                    CobbleRankedMod.logger.error("[CobbleRanked]   ► Server is using DEFAULTS until this file is fixed.")
                    CobbleRankedMod.logger.error("[CobbleRanked]   ► Run /rankedadmin reload after fixing.")
                    CobbleRankedMod.logger.error(banner)
                    default
                }
            }
            legacyJsonPath != null && legacyJsonPath.exists() -> {
                try {
                    // Migrate from JSON to YAML
                    val jsonContent = legacyJsonPath.readText()
                    val config = kotlinx.serialization.json.Json {
                        ignoreUnknownKeys = true
                        isLenient = true
                    }.decodeFromString(serializer, jsonContent)
                    save(path, serializer, config)
                    legacyJsonPath.deleteIfExists() // Remove old JSON file
                    config
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("Failed to migrate legacy config ${legacyJsonPath.fileName}: ${e.message}. Using defaults.", e)
                    save(path, serializer, default)
                    default
                }
            }
            else -> {
                // Try to copy from JAR resources (with comments)
                if (copyFromResources(path, resourceName)) {
                    try {
                        yaml.decodeFromString(serializer, path.readText())
                    } catch (e: Exception) {
                        CobbleRankedMod.logger.error("Failed to parse resource config ${path.fileName}: ${e.message}. Using defaults.", e)
                        default
                    }
                } else {
                    // Fallback: generate from default (no comments)
                    save(path, serializer, default)
                    default
                }
            }
        }
    }

    /**
     * Copy default config file from JAR resources.
     * Resources contain helpful comments for server administrators.
     * Supports subdirectory parameter.
     */
    private fun copyFromResources(path: Path, resourceName: String, subdirectory: String = "config"): Boolean {
        return try {
            val resourcePath = "/assets/cobbleranked/$subdirectory/$resourceName"
            val inputStream = ConfigLoader::class.java.getResourceAsStream(resourcePath)
            if (inputStream != null) {
                path.parent?.createDirectories()
                inputStream.use { stream ->
                    path.writeText(stream.bufferedReader().readText())
                }
                CobbleRankedMod.logger.info("Created config from template: $subdirectory/$resourceName")
                true
            } else {
                false
            }
        } catch (e: Exception) {
            CobbleRankedMod.logger.warn("Failed to copy resource $subdirectory/$resourceName: ${e.message}")
            false
        }
    }

    /**
     * Load config from integrations subdirectory, falling back to base directory.
     * Integration configs (like LuckPerms) are stored in integrations/ subdirectory.
     */
    private fun <T> loadOrCreateBaseOrIntegrations(basePath: Path, integrationsPath: Path, serializer: kotlinx.serialization.KSerializer<T>, default: T, resourceName: String): T {
        basePath.createDirectories()
        integrationsPath.createDirectories()

        val integrationsFile = integrationsPath / resourceName

        return when {
            integrationsFile.exists() -> {
                decodeResilient(serializer, integrationsFile.readText(), integrationsFile.fileName.toString()) ?: run {
                    CobbleRankedMod.logger.error("Failed to parse config ${integrationsFile.fileName}: real syntax/type error. Using defaults.")
                    default
                }
            }
            copyFromResources(integrationsFile, resourceName, "integrations") -> {
                try {
                    yaml.decodeFromString(serializer, integrationsFile.readText())
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("Failed to parse resource config ${integrationsFile.fileName}: ${e.message}. Using defaults.", e)
                    default
                }
            }
            else -> {
                // Fallback: check base directory for legacy config
                val legacyFile = basePath / resourceName
                if (legacyFile.exists()) {
                    decodeResilient(serializer, legacyFile.readText(), legacyFile.fileName.toString()) ?: run {
                        CobbleRankedMod.logger.error("Failed to parse legacy config ${legacyFile.fileName}: real syntax/type error. Using defaults.")
                        default
                    }
                } else {
                    save(integrationsFile, serializer, default)
                    default
                }
            }
        }
    }

    fun <T> save(path: Path, serializer: kotlinx.serialization.KSerializer<T>, config: T) {
        path.parent?.createDirectories()
        val header = """
            # ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
            #  CobbleRanked Reloaded - Configuration
            # ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

        """.trimIndent()
        path.writeText(header + yaml.encodeToString(serializer, config))
    }

    fun <T> reload(path: Path, serializer: kotlinx.serialization.KSerializer<T>): T? {
        val result = decodeResilient(serializer, path.readText(), path.fileName.toString())
        if (result == null) {
            com.gashi.cobbleranked.CobbleRankedMod.logger.error("Failed to reload config from $path (real syntax/type error)")
        }
        return result
    }
}
