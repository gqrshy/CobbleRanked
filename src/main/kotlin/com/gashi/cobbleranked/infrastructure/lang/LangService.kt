package com.gashi.cobbleranked.infrastructure.lang

import com.gashi.shaded.jankson.Jankson
import com.gashi.shaded.jankson.JsonArray
import com.gashi.shaded.jankson.JsonObject
import com.gashi.shaded.jankson.JsonPrimitive
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.text.Text
import org.slf4j.LoggerFactory
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.io.path.*

/**
 * Language/translation service using Jankson for JSON5 support.
 * Supports multiple languages with fallback to English.
 */
object LangService {
    private val logger = LoggerFactory.getLogger(LangService::class.java)
    private val jankson = Jankson.builder().build()

    private var language = "en-Us"
    private val messages = mutableMapOf<String, String>()
    private val fallbackMessages = mutableMapOf<String, String>()

    private val supportedLanguages = listOf("en-Us", "ja-Jp", "fr-Fr", "pt-Br", "ru-Ru")

    /**
     * Initialize the language service.
     */
    fun initialize(language: String = "en-Us") {
        // Normalize language code to match file naming convention (e.g., "ja-jp" -> "ja-Jp")
        val normalizedLang = normalizeLanguageCode(language)
        this.language = normalizedLang
        loadLanguage(normalizedLang, messages)

        if (normalizedLang != "en-Us") {
            loadLanguage("en-Us", fallbackMessages)
        }

        logger.info("Language service initialized: $normalizedLang (${messages.size} messages)")
    }

    /**
     * Normalize language code to match file naming convention.
     * Converts "ja-jp" to "ja-Jp", "en-us" to "en-Us", etc.
     */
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

        // Load from JAR (try json5 first, then json)
        var jarMessages = loadFromJar(resourcePathJson5)
        var usedResourcePath = resourcePathJson5
        if (jarMessages.isEmpty()) {
            jarMessages = loadFromJar(resourcePathJson)
            usedResourcePath = resourcePathJson
        }

        // Load json5 config, fallback to json
        val configMessages = when {
            configPathJson5.exists() -> parseJson5(configPathJson5.readText(StandardCharsets.UTF_8))
            configPathJson.exists() -> parseJson5(configPathJson.readText(StandardCharsets.UTF_8))
            else -> emptyMap()
        }

        // Merge: JAR as base, config overlays
        target.clear()
        target.putAll(jarMessages)
        target.putAll(configMessages)

        // Create config if missing (prefer json5)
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
        // FabricLoader method
        try {
            val container = FabricLoader.getInstance().getModContainer("cobbleranked")
            if (container.isPresent) {
                val pathOpt = container.get().findPath(resourcePath)
                if (pathOpt.isPresent) {
                    return Files.readString(pathOpt.get(), StandardCharsets.UTF_8)
                }
            }
        } catch (_: Exception) { }

        // ClassLoader method
        return LangService::class.java.classLoader.getResourceAsStream(resourcePath)
            ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }
    }

    /**
     * Parse JSON5 content using Jankson.
     */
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

    /**
     * Flatten JSON object to key-value pairs.
     * Supports nested objects with dot notation.
     */
    private fun flattenJson(obj: JsonObject, prefix: String, result: MutableMap<String, String>) {
        for ((key, value) in obj.entries) {
            val fullKey = if (prefix.isEmpty()) key else "$prefix.$key"
            when (value) {
                is JsonPrimitive -> {
                    val strValue = value.asString()
                    if (strValue != null) {
                        result[fullKey] = strValue
                    }
                }
                is JsonArray -> {
                    // Join array elements with newlines
                    val strings = value.mapNotNull { (it as? JsonPrimitive)?.asString() }
                    result[fullKey] = strings.joinToString("\n")
                }
                is JsonObject -> {
                    // Recursively flatten nested objects
                    flattenJson(value, fullKey, result)
                }
            }
        }
    }

    /**
     * Get a message by key with optional replacements.
     */
    fun get(key: String, vararg replacements: Pair<String, String>): String {
        var message = messages[key] ?: fallbackMessages[key] ?: return key

        // Apply prefix placeholders
        message = message
            .replace("{prefix}", messages["prefix"] ?: fallbackMessages["prefix"] ?: "[Ranked] ")
            .replace("{prefix_success}", messages["prefix_success"] ?: fallbackMessages["prefix_success"] ?: "[✓] ")
            .replace("{prefix_error}", messages["prefix_error"] ?: fallbackMessages["prefix_error"] ?: "[✗] ")
            .replace("{prefix_warning}", messages["prefix_warning"] ?: fallbackMessages["prefix_warning"] ?: "[⚠] ")

        // Apply custom replacements
        for ((placeholder, value) in replacements) {
            message = message.replace(placeholder, value)
        }

        return message
    }

    /**
     * Get message as Text with color code parsing.
     */
    fun getText(key: String, vararg replacements: Pair<String, String>): Text {
        return Text.literal(get(key, *replacements).replace("&", "§"))
    }

    /**
     * Get raw message without color code conversion.
     */
    fun getRaw(key: String, vararg replacements: Pair<String, String>): String {
        return get(key, *replacements)
    }

    /**
     * Get message with color codes converted to section symbols.
     */
    fun getColored(key: String, vararg replacements: Pair<String, String>): String {
        return get(key, *replacements).replace("&", "§")
    }

    /**
     * Get message list (for multi-line messages).
     */
    fun getList(key: String, vararg replacements: Pair<String, String>): List<String> {
        val message = get(key, *replacements)
        return message.split("\n")
    }

    /**
     * Get message list as Text objects with color code parsing.
     */
    fun getTextList(key: String, vararg replacements: Pair<String, String>): List<Text> {
        return getList(key, *replacements).map { Text.literal(it.replace("&", "§")) }
    }

    /**
     * Check if a key exists in the loaded messages.
     */
    fun hasKey(key: String) = messages.containsKey(key) || fallbackMessages.containsKey(key)

    /**
     * Get the current language code.
     */
    fun getCurrentLanguage() = language

    /**
     * Get list of supported languages.
     */
    fun getSupportedLanguages() = supportedLanguages.toList()

    /**
     * Get total number of loaded messages.
     */
    fun getMessageCount() = messages.size

    /**
     * Reload the language service with a new language.
     */
    fun reload(language: String = this.language) {
        messages.clear()
        fallbackMessages.clear()
        initialize(language)
    }
}
