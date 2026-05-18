package com.gashi.cobbleranked.integration.placeholder

import net.fabricmc.loader.api.FabricLoader
import net.minecraft.server.MinecraftServer
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import net.minecraft.util.Identifier
import org.slf4j.LoggerFactory

/**
 * Text Placeholder API integration via reflection.
 */
object TextPlaceholderApiIntegration {
    private val logger = LoggerFactory.getLogger(TextPlaceholderApiIntegration::class.java)
    private var registered = false
    private var available = false
    private var detected = false
    private var lastError: String? = null

    fun isAvailable(): Boolean = available

    fun isDetected(): Boolean = detected

    fun getLastError(): String? = lastError

    fun isModLoaded(): Boolean = FabricLoader.getInstance().isModLoaded("placeholder-api")

    fun register(server: MinecraftServer): Boolean {
        if (registered) return true

        return try {
            val classLoader = Thread.currentThread().contextClassLoader
            Class.forName("eu.pb4.placeholders.api.PlaceholderContext", false, classLoader)
            val placeholdersClass = Class.forName("eu.pb4.placeholders.api.Placeholders", false, classLoader)
            val placeholderResultClass = Class.forName("eu.pb4.placeholders.api.PlaceholderResult", false, classLoader)
            val placeholderHandlerClass = Class.forName("eu.pb4.placeholders.api.PlaceholderHandler", false, classLoader)

            detected = true
            logger.info("[TPAPI] Text Placeholder API classes detected")

            val resultValue = placeholderResultClass.getMethod("value", Text::class.java)
            logger.debug("[TPAPI] Found PlaceholderResult.value(Text)")

            val registerMethod = placeholdersClass.getMethod("register", Identifier::class.java, placeholderHandlerClass)
            logger.debug("[TPAPI] Found Placeholders.register method")

            val placeholders = buildPlaceholderList()
            var successCount = 0

            for ((name, resolver) in placeholders) {
                try {
                    val id = Identifier.of("cobbleranked", name)
                    logger.debug("[TPAPI] Creating placeholder: cobbleranked:$name")
                    val handler = java.lang.reflect.Proxy.newProxyInstance(
                        placeholdersClass.classLoader,
                        arrayOf(placeholderHandlerClass)
                    ) { _, method, args ->
                        if (method.name == "onPlaceholderRequest") {
                            try {
                                val ctx = args[0]
                                val playerObj = ctx.javaClass.getMethod("player").invoke(ctx)
                                val serverPlayer = extractPlayer(playerObj)
                                val value = resolver(serverPlayer)
                                logger.debug("[TPAPI] Resolved placeholder '$name' = '$value' for player ${serverPlayer?.name?.string}")
                                resultValue.invoke(null, Text.literal(value))
                            } catch (e: Exception) {
                                logger.warn("[TPAPI] Error resolving placeholder '$name': ${e.javaClass.simpleName}: ${e.message}")
                                resultValue.invoke(null, Text.literal("Error"))
                            }
                        } else {
                            null
                        }
                    }
                    registerMethod.invoke(null, id, handler)
                    logger.debug("[TPAPI] Successfully registered placeholder: cobbleranked:$name")
                    successCount++
                } catch (e: Exception) {
                    logger.warn("[TPAPI] Failed to register placeholder '$name': ${e.javaClass.simpleName}: ${e.message}")
                    if (successCount == 0 && name == placeholders.first().first) {
                        logger.warn("[TPAPI] First placeholder registration failed - full trace:", e)
                    }
                }
            }

            registered = true
            available = successCount > 0
            lastError = if (successCount == 0) "All placeholder registrations failed" else null
            logger.info("[TPAPI] Registered $successCount/${placeholders.size} placeholders with Text Placeholder API")
            successCount > 0
        } catch (e: ClassNotFoundException) {
            detected = false
            available = false
            lastError = "Not installed"
            logger.info("[TPAPI] Text Placeholder API not available (class not found: ${e.message})")
            false
        } catch (e: NoSuchMethodException) {
            detected = true
            available = false
            lastError = "Version mismatch: ${e.message}"
            logger.error("[TPAPI] Text Placeholder API version mismatch (method not found: ${e.message})")
            false
        } catch (e: Exception) {
            detected = true
            available = false
            lastError = "${e.javaClass.simpleName}: ${e.message}"
            logger.error("[TPAPI] Failed to register placeholders: ${e.javaClass.simpleName}: ${e.message}", e)
            false
        }
    }

    /**
     * Extract ServerPlayerEntity from potentially Optional-wrapped player object.
     */
    private fun extractPlayer(playerObj: Any?): ServerPlayerEntity? {
        return when (playerObj) {
            null -> null
            is ServerPlayerEntity -> playerObj
            else -> try {
                val orElseMethod = playerObj.javaClass.getMethod("orElse", Any::class.java)
                orElseMethod.invoke(playerObj, null) as? ServerPlayerEntity
            } catch (e: Exception) {
                logger.debug("[TPAPI] Could not extract player from Optional: ${e.message}")
                null
            }
        }
    }

    private fun buildPlaceholderList(): List<Pair<String, (net.minecraft.server.network.ServerPlayerEntity?) -> String>> {
        val formats = listOf("singles", "doubles", "triples")
        val stats = listOf("elo", "wins", "losses", "games", "winrate", "tier", "rank")
        val seasonFields = listOf("name", "status", "remaining", "remaining_short", "remaining_days", "remaining_hours", "remaining_minutes", "end_date")
        val topFields = listOf("name", "elo", "wins", "losses", "games", "winrate")

        val placeholders = mutableListOf<Pair<String, (net.minecraft.server.network.ServerPlayerEntity?) -> String>>()

        // Format stats: singles_elo, doubles_wins, etc.
        for (format in formats) {
            for (stat in stats) {
                val key = "${format}_$stat"
                placeholders.add(key to { player ->
                    PlaceholderService.resolve("%cobbleranked_$key%", player)
                })
            }
        }

        for (field in seasonFields) {
            val key = "season_$field"
            placeholders.add(key to { _ ->
                PlaceholderService.resolve("%cobbleranked_$key%")
            })
        }

        for (rank in 1..10) {
            for (field in topFields) {
                val key = "top_${rank}_$field"
                placeholders.add(key to { _ ->
                    PlaceholderService.resolve("%cobbleranked_$key%")
                })
            }
        }

        for (format in formats) {
            for (rank in 1..10) {
                for (field in topFields) {
                    val key = "top_${format}_${rank}_$field"
                    placeholders.add(key to { _ ->
                        PlaceholderService.resolve("%cobbleranked_$key%")
                    })
                }
            }
        }

        return placeholders
    }

    private var parseTextMethod: java.lang.reflect.Method? = null
    private var textLiteralMethod: java.lang.reflect.Method? = null
    private var placeholderContextClass: Class<*>? = null

    /**
     * Expand placeholders in a command string using Placeholder API.
     * Returns the expanded string, or original if Placeholder API is not available.
     *
     * Supports placeholders like:
     * - %player_name%, %player_uuid% - Player info
     * - %server_name%, %world_name% - Server info
     * - And any placeholders registered by other mods
     */
    fun expandPlaceholders(text: String, player: ServerPlayerEntity?): String {
        if (!available || player == null) return text

        // Lazy initialization of parseText method
        if (parseTextMethod == null) {
            try {
                val classLoader = Thread.currentThread().contextClassLoader
                placeholderContextClass = Class.forName("eu.pb4.placeholders.api.PlaceholderContext", false, classLoader)
                val placeholdersClass = Class.forName("eu.pb4.placeholders.api.Placeholders", false, classLoader)
                val textClass = Class.forName("net.minecraft.text.Text", false, classLoader)
                parseTextMethod = placeholdersClass.getMethod("parseText", textClass, placeholderContextClass)
                textLiteralMethod = textClass.getMethod("literal", String::class.java)
            } catch (e: Exception) {
                logger.warn("[TPAPI] Failed to initialize parseText method: ${e.message}")
                available = false
                return text
            }
        }

        return try {
            val context = placeholderContextClass!!.getMethod("of", ServerPlayerEntity::class.java).invoke(null, player)

            val textLiteral = textLiteralMethod!!.invoke(null, text)

            val result = parseTextMethod!!.invoke(null, textLiteral, context) as Text

            result.string
        } catch (e: Exception) {
            logger.debug("[TPAPI] Failed to expand placeholders: ${e.message}")
            text
        }
    }
}
