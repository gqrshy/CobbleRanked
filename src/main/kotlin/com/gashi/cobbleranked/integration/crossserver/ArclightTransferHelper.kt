package com.gashi.cobbleranked.integration.crossserver

import com.gashi.cobbleranked.util.AsyncExecutor
import net.minecraft.server.network.ServerPlayerEntity
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.UUID

/**
 * Sends Velocity/BungeeCord "Connect" plugin messages via the Bukkit API on Arclight servers.
 * Uses reflection so CobbleRanked does not depend on Arclight or Bukkit at compile time.
 */
object ArclightTransferHelper {
    private val logger = LoggerFactory.getLogger("CobbleRanked-ArclightTransfer")

    private val arclightAvailable: Boolean by lazy { detectArclight() }

    fun isAvailable(): Boolean = arclightAvailable

    private fun detectArclight(): Boolean {
        return try {
            Class.forName("io.izzel.arclight.common.mod.plugin.messaging.ArclightRawPayload")
            logger.info("Arclight runtime detected; cross-server transfers will use Bukkit plugin messaging")
            true
        } catch (_: ClassNotFoundException) {
            false
        }
    }

    fun transferPlayer(player: ServerPlayerEntity, targetServer: String): Boolean {
        return AsyncExecutor.awaitOnMainThread {
            transferOnMainThread(player, targetServer)
        }
    }

    private fun transferOnMainThread(player: ServerPlayerEntity, targetServer: String): Boolean {
        return try {
            val bukkitPlayer = resolveBukkitPlayer(player.uuid) ?: run {
                logger.error("[Transfer/Arclight] No Bukkit player for ${player.name.string} (${player.uuid})")
                return false
            }

            val plugin = resolvePlugin() ?: run {
                logger.error("[Transfer/Arclight] No Bukkit plugin available to send BungeeCord message")
                return false
            }

            ensureOutgoingChannel(plugin)
            val payload = buildConnectPayload(targetServer)

            val sendMethod = bukkitPlayer.javaClass.getMethod(
                "sendPluginMessage",
                Class.forName("org.bukkit.plugin.Plugin"),
                String::class.java,
                ByteArray::class.java
            )
            sendMethod.invoke(bukkitPlayer, plugin, "BungeeCord", payload)

            logger.info("[Transfer/Arclight] Sent BungeeCord Connect: ${player.name.string} -> $targetServer")
            true
        } catch (e: Exception) {
            logger.error("[Transfer/Arclight] Failed to transfer ${player.name.string} -> $targetServer", e)
            false
        }
    }

    private fun resolveBukkitPlayer(uuid: UUID): Any? {
        val bukkitClass = Class.forName("org.bukkit.Bukkit")
        val getPlayer = bukkitClass.getMethod("getPlayer", UUID::class.java)
        return getPlayer.invoke(null, uuid)
    }

    private fun resolvePlugin(): Any? {
        val bukkitClass = Class.forName("org.bukkit.Bukkit")
        val pluginManager = bukkitClass.getMethod("getPluginManager").invoke(null)
        val getPlugin = pluginManager.javaClass.getMethod("getPlugin", String::class.java)

        for (name in PREFERRED_PLUGIN_NAMES) {
            val plugin = getPlugin.invoke(pluginManager, name) ?: continue
            if (isPluginEnabled(plugin)) return plugin
        }

        val getPlugins = pluginManager.javaClass.getMethod("getPlugins")
        val plugins = getPlugins.invoke(pluginManager) as Array<*>
        return plugins.firstOrNull { it != null && isPluginEnabled(it) }
    }

    private fun isPluginEnabled(plugin: Any): Boolean {
        val isEnabled = plugin.javaClass.getMethod("isEnabled")
        return isEnabled.invoke(plugin) as Boolean
    }

    private fun ensureOutgoingChannel(plugin: Any) {
        val bukkitClass = Class.forName("org.bukkit.Bukkit")
        val server = bukkitClass.getMethod("getServer").invoke(null)
        val getMessenger = server.javaClass.getMethod("getMessenger")
        val messenger = getMessenger.invoke(server)
        val messengerClass = messenger.javaClass

        val isRegistered = messengerClass
            .getMethod("isOutgoingChannelRegistered", Class.forName("org.bukkit.plugin.Plugin"), String::class.java)
            .invoke(messenger, plugin, "BungeeCord") as Boolean

        if (!isRegistered) {
            messengerClass
                .getMethod("registerOutgoingPluginChannel", Class.forName("org.bukkit.plugin.Plugin"), String::class.java)
                .invoke(messenger, plugin, "BungeeCord")
            logger.debug("[Transfer/Arclight] Registered outgoing BungeeCord channel for ${pluginName(plugin)}")
        }
    }

    private fun pluginName(plugin: Any): String {
        return plugin.javaClass.getMethod("getName").invoke(plugin) as String
    }

    /**
     * Standard BungeeCord/Spigot Connect payload: DataOutput writeUTF subchannel + server name.
     */
    private fun buildConnectPayload(targetServer: String): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeUTF("Connect")
            out.writeUTF(targetServer)
        }
        return bytes.toByteArray()
    }

    private val PREFERRED_PLUGIN_NAMES = listOf(
        "cobbleranked",
        "CobbleRanked",
        "LuckPerms",
        "luckperms",
        "Essentials",
        "essentials"
    )
}
