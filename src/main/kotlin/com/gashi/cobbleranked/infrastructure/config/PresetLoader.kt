package com.gashi.cobbleranked.infrastructure.config

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.gashi.cobbleranked.infrastructure.config.model.SeasonPreset
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.*

object PresetLoader {
    private val logger = LoggerFactory.getLogger("CobbleRanked-PresetLoader")
    private val cache = ConcurrentHashMap<String, SeasonPreset>()
    private lateinit var presetsPath: Path

    private val yaml = Yaml(
        configuration = YamlConfiguration(
            strictMode = true,
            encodeDefaults = false
        )
    )

    fun initialize(basePath: Path) {
        presetsPath = basePath / "season_presets"
        presetsPath.createDirectories()
        createDefaultPresetIfNotExists()
    }

    fun load(presetName: String): SeasonPreset {
        cache[presetName]?.let { return it }

        val preset = loadFromFile(presetName)
        cache[presetName] = preset
        return preset
    }

    fun reload(presetName: String): SeasonPreset {
        cache.remove(presetName)
        return load(presetName)
    }

    fun reloadAll() {
        cache.clear()
    }

    fun getLoadedPresets(): Set<String> = cache.keys.toSet()

    private fun loadFromFile(presetName: String): SeasonPreset {
        val fileName = if (presetName.endsWith(".yml") || presetName.endsWith(".yaml")) {
            presetName
        } else {
            "$presetName.yml"
        }

        val presetFile = presetsPath / fileName

        return if (presetFile.exists()) {
            checkForDeprecatedPresetFormat(presetFile, presetName)
            try {
                yaml.decodeFromString(SeasonPreset.serializer(), presetFile.readText()).also {
                    logger.info("Loaded preset: $presetName")
                }
            } catch (e: Exception) {
                logger.error("Failed to load preset $presetName: ${e.message}", e)
                logger.warn("Backing up malformed preset and recreating with defaults...")
                try {
                    val backupFile = presetsPath / "$presetName.yml.bak"
                    java.nio.file.Files.move(presetFile, backupFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    val recreated = SeasonPreset.default()
                    savePreset(presetName, recreated)
                    logger.info("Recreated preset $presetName with default values (backup: $backupFile)")
                    recreated
                } catch (backupError: Exception) {
                    logger.error("Failed to backup/recreate preset: ${backupError.message}")
                    SeasonPreset.default()
                }
            }
        } else {
            logger.warn("Preset file not found: $fileName, using default")
            SeasonPreset.default()
        }
    }

    /**
     * Check for deprecated preset format.
     * Detects old nested format structure (formats.SINGLES, formats.DOUBLES, etc.)
     * and old mechanics structure (megaEvolution, zMoves).
     */
    private fun checkForDeprecatedPresetFormat(presetFile: Path, presetName: String) {
        try {
            val content = presetFile.readText()
            val hasOldFormat = content.contains("formats:") &&
                (content.contains("SINGLES:") || content.contains("DOUBLES:") || content.contains("TRIPLES:"))
            val hasOldMechanics = content.contains("mechanics:") &&
                (content.contains("megaEvolution:") || content.contains("zMoves:"))
            if (hasOldFormat || hasOldMechanics) {
                logger.warn("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━")
                logger.warn("DEPRECATED PRESET FORMAT DETECTED: $presetName")
                logger.warn("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━")
                logger.warn("As of v2.0.13, season presets use a flattened structure:")
                logger.warn("  OLD: formats.SINGLES.mechanics.megaEvolution")
                logger.warn("  NEW: singles.megaEvolution")
                logger.warn("Please delete ${presetName}.yml and let it regenerate.")
                logger.warn("━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━")
            }
        } catch (_: Exception) {}
    }

    /**
     * Copy preset from JAR resources.
     */
    private fun copyFromResources(presetName: String, targetFile: Path): Boolean {
        return try {
            val cleanName = if (presetName.endsWith(".yml") || presetName.endsWith(".yaml")) {
                presetName
            } else {
                "$presetName.yml"
            }
            val resourcePath = "/assets/cobbleranked/config/season_presets/$cleanName"
            val inputStream = PresetLoader::class.java.getResourceAsStream(resourcePath)
            if (inputStream != null) {
                inputStream.use { stream ->
                    targetFile.writeText(stream.bufferedReader().readText())
                }
                logger.info("Created preset from template: $cleanName")
                true
            } else {
                false
            }
        } catch (e: Exception) {
            logger.warn("Failed to copy preset resource $presetName: ${e.message}")
            false
        }
    }

    private fun createDefaultPresetIfNotExists() {
        // Create all default presets from resources
        val presets = listOf("default", "vgc", "smogon", "vgc_smogon", "national_dex")

        for (presetName in presets) {
            val targetFile = presetsPath / "$presetName.yml"
            if (!targetFile.exists()) {
                copyFromResources(presetName, targetFile)
            }
        }
    }

    fun savePreset(presetName: String, preset: SeasonPreset) {
        val fileName = if (presetName.endsWith(".yml") || presetName.endsWith(".yaml")) {
            presetName
        } else {
            "$presetName.yml"
        }

        val presetFile = presetsPath / fileName
        val header = buildPresetHeader(presetName)
        try {
            presetFile.writeText(header + yaml.encodeToString(SeasonPreset.serializer(), preset))
            cache[presetName] = preset
        } catch (e: Exception) {
            logger.error("Failed to save preset $presetName: ${e.message}", e)
        }
    }

    private fun buildPresetHeader(presetName: String): String {
        return """
            # ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
            #  CobbleRanked Reloaded - Season Preset: $presetName
            # ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
            # To use this preset, set "preset: $presetName" in season.yaml
            # ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
            # Documentation: https://www.gashistudios.site/docs/cobbleranked/configuration/config#format-settings-season-presets
            # ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

        """.trimIndent()
    }

    fun listAvailablePresets(): List<String> {
        return try {
            presetsPath.listDirectoryEntries("*.yml")
                .map { it.fileName.toString().removeSuffix(".yml") }
                .plus(
                    presetsPath.listDirectoryEntries("*.yaml")
                        .map { it.fileName.toString().removeSuffix(".yaml") }
                )
                .distinct()
                .sorted()
        } catch (e: Exception) {
            logger.error("Failed to list available presets: ${e.message}", e)
            emptyList()
        }
    }
}
