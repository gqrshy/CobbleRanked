package com.gashi.cobbleranked.infrastructure.lang

import blue.endless.jankson.Jankson
import blue.endless.jankson.JsonArray
import blue.endless.jankson.JsonObject
import blue.endless.jankson.JsonPrimitive
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.text.Text
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.io.path.*

object LangService {
    private val logger = LoggerFactory.getLogger(LangService::class.java)
    private val jankson = Jankson.builder().build()

    private var language = "en-Us"
    private val messages = mutableMapOf<String, String>()
    private val fallbackMessages = mutableMapOf<String, String>()

    private val supportedLanguages = listOf("en-Us", "ja-Jp", "fr-Fr", "pt-Br", "ru-Ru")

    fun initialize(language: String = "en-Us") {
        val normalizedLang = normalizeLanguageCode(language)
        this.language = normalizedLang
        loadLanguage(normalizedLang, messages)

        // English fallback so untranslated keys render as English instead of the raw key.
        if (normalizedLang != "en-Us") {
            loadLanguage("en-Us", fallbackMessages)
        }

        logger.info("Language service initialized: $normalizedLang (${messages.size} messages)")
    }

    private fun normalizeLanguageCode(lang: String): String {
        val parts = lang.split("-")
        return if (parts.size == 2) {
            "${parts[0].lowercase()}-${parts[1].lowercase().replaceFirstChar { it.uppercase() }}"
        } else {
            lang
        }
    }

    private fun loadLanguage(lang: String, target: MutableMap<String, String>) {
        val configPathJson5 = Path("config/cobbleranked/language/$lang.json5")
        val configPathJson = Path("config/cobbleranked/language/$lang.json")
        val resourcePathJson5 = "assets/cobbleranked/language/$lang.json5"
        val resourcePathJson = "assets/cobbleranked/language/$lang.json"

        var jarMessages = loadFromJar(resourcePathJson5)
        var usedResourcePath = resourcePathJson5
        if (jarMessages.isEmpty()) {
            jarMessages = loadFromJar(resourcePathJson)
            usedResourcePath = resourcePathJson
        }

        val configMessages = when {
            configPathJson5.exists() -> parseJson5(configPathJson5.readText(StandardCharsets.UTF_8))
            configPathJson.exists() -> parseJson5(configPathJson.readText(StandardCharsets.UTF_8))
            else -> emptyMap()
        }

        // Config keys overlay JAR keys so server owners can override bundled translations.
        target.clear()
        target.putAll(jarMessages)
        target.putAll(configMessages)

        if (!configPathJson5.exists() && !configPathJson.exists() && jarMessages.isNotEmpty()) {
            try {
                configPathJson5.parent?.createDirectories()
                val jarContent = loadJarContent(usedResourcePath)
                if (jarContent != null) {
                    configPathJson5.writeText(jarContent, StandardCharsets.UTF_8)
                    logger.info("Created language config: $configPathJson5")
                }
            } catch (e: Exception) {
                logger.warn("Failed to create language config: ${e.message}")
            }
        }

        if (configMessages.isNotEmpty() && jarMessages.isNotEmpty()) {
            val existingPath = when {
                configPathJson5.exists() -> configPathJson5
                configPathJson.exists() -> configPathJson
                else -> null
            }
            if (existingPath != null) {
                mergeNewLanguageKeys(existingPath, jarMessages, configMessages.keys)
            }
        }
    }

    private fun mergeNewLanguageKeys(path: java.nio.file.Path, jarMessages: Map<String, String>, existingKeys: Set<String>) {
        val missing = jarMessages.filterKeys { it !in existingKeys }
        if (missing.isEmpty()) return
        try {
            val raw = path.readText(StandardCharsets.UTF_8)
            val closeIdx = raw.lastIndexOf('}')
            if (closeIdx <= 0) return
            val before = raw.substring(0, closeIdx).trimEnd()
            val needsComma = before.isNotEmpty() && !before.endsWith(",") && !before.endsWith("{")
            val entries = missing.entries.joinToString("\n") { (k, v) ->
                "  \"${k.replace("\"", "\\\"")}\": \"${v.replace("\\", "\\\\").replace("\"", "\\\"")}\","
            }
            val merged = before +
                (if (needsComma) "," else "") +
                "\n  // Added by a newer mod version - translate as needed\n" +
                entries + "\n}" + raw.substring(closeIdx + 1)
            path.writeText(merged, StandardCharsets.UTF_8)
            logger.info("Merged ${missing.size} new language key(s) into $path")
        } catch (e: Exception) {
            logger.warn("Failed to merge new language keys into $path: ${e.message}")
        }
    }

    private fun loadFromJar(resourcePath: String): Map<String, String> {
        return try {
            val content = loadJarContent(resourcePath) ?: return emptyMap()
            parseJson5(content)
        } catch (e: Exception) {
            logger.warn("Failed to load language from JAR: $resourcePath - ${e.message}")
            emptyMap()
        }
    }

    private fun loadJarContent(resourcePath: String): String? {
        try {
            val container = FabricLoader.getInstance().getModContainer("cobbleranked")
            if (container.isPresent) {
                val pathOpt = container.get().findPath(resourcePath)
                if (pathOpt.isPresent) {
                    return Files.readString(pathOpt.get(), StandardCharsets.UTF_8)
                }
            }
        } catch (_: Exception) { }

        return LangService::class.java.classLoader.getResourceAsStream(resourcePath)
            ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }
    }

    private fun parseJson5(content: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        try {
            val jsonObj = jankson.load(content)
            flattenJson(jsonObj, "", result)
        } catch (e: Exception) {
            logger.error("Failed to parse language JSON5: ${e.message}")
        }
        return result
    }

    private fun flattenJson(obj: JsonObject, prefix: String, result: MutableMap<String, String>) {
        for ((key, value) in obj.entries) {
            val fullKey = if (prefix.isEmpty()) key else "$prefix.$key"
            when (value) {
                is JsonPrimitive -> {
                    result[fullKey] = value.asString()
                }
                is JsonArray -> {
                    val strings = value.mapNotNull { (it as? JsonPrimitive)?.asString() }
                    result[fullKey] = strings.joinToString("\n")
                }
                is JsonObject -> {
                    flattenJson(value, fullKey, result)
                }
            }
        }
    }

    fun get(key: String, vararg replacements: Pair<String, String>): String {
        var message = messages[key] ?: fallbackMessages[key] ?: return key

        message = message
            .replace("{prefix}", messages["prefix"] ?: fallbackMessages["prefix"] ?: "[Ranked] ")
            .replace("{prefix_success}", messages["prefix_success"] ?: fallbackMessages["prefix_success"] ?: "[✓] ")
            .replace("{prefix_error}", messages["prefix_error"] ?: fallbackMessages["prefix_error"] ?: "[✗] ")
            .replace("{prefix_warning}", messages["prefix_warning"] ?: fallbackMessages["prefix_warning"] ?: "[⚠] ")

        for ((placeholder, value) in replacements) {
            message = message.replace(placeholder, value)
        }

        return message
    }

    fun getText(key: String, vararg replacements: Pair<String, String>): Text {
        return parseText(get(key, *replacements))
    }

    // MiniMessage if '<' present, otherwise legacy '&' → '§' (only valid Minecraft color/format codes).
    private val LEGACY_CODE = Regex("&([0-9a-fk-orA-FK-OR])")

    fun parseText(raw: String): Text {
        val legacy = raw.replace(LEGACY_CODE, "§$1")
        return if (legacy.indexOf('<') >= 0)
            MiniMessageConverter.parse(legacy)
        else
            Text.literal(legacy)
    }

    fun getRaw(key: String, vararg replacements: Pair<String, String>): String {
        return get(key, *replacements)
    }

    fun getColored(key: String, vararg replacements: Pair<String, String>): String {
        return get(key, *replacements).replace(LEGACY_CODE, "§$1")
    }

    fun getList(key: String, vararg replacements: Pair<String, String>): List<String> {
        val message = get(key, *replacements)
        return message.split("\n")
    }

    fun getTextList(key: String, vararg replacements: Pair<String, String>): List<Text> {
        return getList(key, *replacements).map { parseText(it) }
    }

    fun hasKey(key: String) = messages.containsKey(key) || fallbackMessages.containsKey(key)

    fun getCurrentLanguage() = language

    fun getSupportedLanguages() = supportedLanguages.toList()

    fun getMessageCount() = messages.size

    fun reload(language: String = this.language) {
        messages.clear()
        fallbackMessages.clear()
        initialize(language)
    }
}
