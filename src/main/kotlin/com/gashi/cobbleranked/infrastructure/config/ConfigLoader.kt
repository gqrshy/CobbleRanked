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
            strictMode = false,
            encodeDefaults = false
        )
    )

    private val lenientJson = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true
        isLenient = true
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
            sounds = loadOrCreate(basePath / "sounds.yaml", SoundConfig.serializer(), SoundConfig(), "sounds.yaml")
        )
    }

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

    private fun checkForDeprecatedEloConfig(basePath: Path) {
        val eloPath = basePath / "elo.yaml"
        if (eloPath.exists()) {
            try {
                val content = eloPath.readText()
                if (content.contains("eloDecay:") && content.contains("floorElo:")) {
                    val eloDecayIndex = content.indexOf("eloDecay:")
                    val floorEloIndex = content.indexOf("floorElo:")
                    if (floorEloIndex > eloDecayIndex) {
                        logDeprecatedWarning("floorElo", "elo.yaml", "Use top-level 'floorElo' in elo.yaml instead (under eloDecay section)")
                    }
                }
            } catch (_: Exception) {}
        }
    }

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

    private fun <T> checkMissingKeys(content: String, serializer: kotlinx.serialization.KSerializer<T>, path: Path) {
        try {
            val descriptor = serializer.descriptor
            for (i in 0 until descriptor.elementsCount) {
                val key = descriptor.getElementName(i)
                val pattern = Regex("^\\s*${Regex.escape(key)}\\s*:", RegexOption.MULTILINE)
                if (!pattern.containsMatchIn(content)) {
                    CobbleRankedMod.logger.info("[Config] '${path.fileName}' is missing key '$key' — using the default value. Add it to customize.")
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun <T> loadOrCreate(path: Path, serializer: kotlinx.serialization.KSerializer<T>, default: T, resourceName: String): T {
        val legacyJsonPath = path.parent?.resolve(path.fileName.toString().replace(".yaml", ".json"))

        return when {
            path.exists() -> {
                try {
                    val content = path.readText()
                    checkMissingKeys(content, serializer, path)
                    yaml.decodeFromString(serializer, content)
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("Failed to parse config ${path.fileName}: ${e.message}. Using defaults.", e)
                    default
                }
            }
            legacyJsonPath != null && legacyJsonPath.exists() -> {
                try {
                    val jsonContent = legacyJsonPath.readText()
                    val config = lenientJson.decodeFromString(serializer, jsonContent)
                    save(path, serializer, config)
                    legacyJsonPath.deleteIfExists()
                    config
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("Failed to migrate legacy config ${legacyJsonPath.fileName}: ${e.message}. Using defaults in memory (file not overwritten to protect user data).", e)
                    default
                }
            }
            else -> {
                if (copyFromResources(path, resourceName)) {
                    try {
                        val content = path.readText()
                        yaml.decodeFromString(serializer, content)
                    } catch (e: Exception) {
                        CobbleRankedMod.logger.error("Failed to parse resource config ${path.fileName}: ${e.message}. Using defaults.", e)
                        default
                    }
                } else {
                    default
                }
            }
        }
    }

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

    private fun <T> loadOrCreateBaseOrIntegrations(basePath: Path, integrationsPath: Path, serializer: kotlinx.serialization.KSerializer<T>, default: T, resourceName: String): T {
        basePath.createDirectories()
        integrationsPath.createDirectories()

        val integrationsFile = integrationsPath / resourceName

        return when {
            integrationsFile.exists() -> {
                try {
                    yaml.decodeFromString(serializer, integrationsFile.readText())
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("Failed to parse config ${integrationsFile.fileName}: ${e.message}. Using defaults.", e)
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
                val legacyFile = basePath / resourceName
                if (legacyFile.exists()) {
                    try {
                        yaml.decodeFromString(serializer, legacyFile.readText())
                    } catch (e: Exception) {
                        CobbleRankedMod.logger.error("Failed to parse legacy config ${legacyFile.fileName}: ${e.message}. Using defaults.", e)
                        default
                    }
                } else {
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
        return try {
            val content = path.readText()
            checkMissingKeys(content, serializer, path)
            yaml.decodeFromString(serializer, content)
        } catch (e: Exception) {
            com.gashi.cobbleranked.CobbleRankedMod.logger.error("Failed to reload config from $path: ${e.message}", e)
            null
        }
    }
}
