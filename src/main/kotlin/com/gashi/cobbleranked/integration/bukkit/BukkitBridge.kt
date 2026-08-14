package com.gashi.cobbleranked.integration.bukkit

import org.slf4j.LoggerFactory

object BukkitBridge {
    private val logger = LoggerFactory.getLogger("CobbleRanked-BukkitBridge")

    val isArclight: Boolean by lazy {
        try {
            Class.forName("io.izzel.arclight.common.mod.plugin.messaging.ArclightRawPayload")
            logger.info("Arclight runtime detected; Bukkit bridge active")
            true
        } catch (_: ClassNotFoundException) {
            false
        }
    }

    fun initialize() {
        if (!isArclight) return
        registerPapiExpansion()
    }

    private fun registerPapiExpansion() {
        try {
            val bukkitClass = Class.forName("org.bukkit.Bukkit")
            val pluginManager = bukkitClass.getMethod("getPluginManager").invoke(null)
            val isPapiEnabled = pluginManager.javaClass
                .getMethod("isPluginEnabled", String::class.java)
                .invoke(pluginManager, "PlaceholderAPI") as Boolean
            if (!isPapiEnabled) {
                logger.info("PlaceholderAPI not enabled; skipping expansion registration")
                return
            }

            val papiPlugin = pluginManager.javaClass
                .getMethod("getPlugin", String::class.java)
                .invoke(pluginManager, "PlaceholderAPI")
            val pluginClassLoader = papiPlugin.javaClass.classLoader

            val jarUrl = com.gashi.cobbleranked.CobbleRankedMod::class.java
                .protectionDomain.codeSource.location
            val childFirstLoader = object : java.net.URLClassLoader(arrayOf(jarUrl), pluginClassLoader) {
                override fun loadClass(name: String, resolve: Boolean): Class<*> {
                    findLoadedClass(name)?.let { return it }
                    if (name == "com.gashi.cobbleranked.integration.papi.CobbleRankedExpansion") {
                        try {
                            val c = findClass(name)
                            if (resolve) resolveClass(c)
                            return c
                        } catch (_: ClassNotFoundException) { }
                    }
                    return super.loadClass(name, resolve)
                }
            }

            val expansionClass = Class.forName(
                "com.gashi.cobbleranked.integration.papi.CobbleRankedExpansion",
                true,
                childFirstLoader
            )
            val expansion = expansionClass.getDeclaredConstructor().newInstance()
            expansionClass.getMethod("register").invoke(expansion)
            logger.info("PlaceholderAPI expansion registered via child-first classloader: %cobbleranked_*%")
        } catch (e: Exception) {
            logger.error("Failed to register PlaceholderAPI expansion: ${e.message}", e)
        }
    }

    fun dispatchCommand(command: String, playerUuid: java.util.UUID? = null): Boolean {
        if (!isArclight) return false
        val mcServer = com.gashi.cobbleranked.ServiceLocator.server ?: return false
        return try {
            val bukkitClass = Class.forName("org.bukkit.Bukkit")
            val server = bukkitClass.getMethod("getServer").invoke(null)
            val consoleSender = server.javaClass.getMethod("getConsoleSender").invoke(server)
            val commandSenderClass = Class.forName("org.bukkit.command.CommandSender")
            val dispatchMethod = server.javaClass.getMethod("dispatchCommand", commandSenderClass, String::class.java)

            mcServer.execute {
                try {
                    val resolved = if (playerUuid != null) expandPapiPlaceholders(playerUuid, command) else command
                    dispatchMethod.invoke(server, consoleSender, resolved.trim().removePrefix("/"))
                } catch (e: Exception) {
                    logger.error("Failed to dispatch Bukkit command '$command': ${e.message}")
                }
            }
            true
        } catch (e: Exception) {
            logger.error("Failed to schedule Bukkit command '$command': ${e.message}")
            false
        }
    }

    private fun expandPapiPlaceholders(playerUuid: java.util.UUID, text: String): String {
        return try {
            val bukkitClass = Class.forName("org.bukkit.Bukkit")
            val offlinePlayer = bukkitClass
                .getMethod("getOfflinePlayer", java.util.UUID::class.java)
                .invoke(null, playerUuid)
            val papiClass = Class.forName("me.clip.placeholderapi.PlaceholderAPI")
            papiClass.getMethod("setPlaceholders",
                Class.forName("org.bukkit.OfflinePlayer"), String::class.java)
                .invoke(null, offlinePlayer, text) as String
        } catch (_: Throwable) {
            text
        }
    }
}
