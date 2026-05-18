package com.gashi.cobbleranked.integration.crossserver

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.TransferMethod
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
import net.minecraft.network.PacketByteBuf
import net.minecraft.network.codec.PacketCodec
import net.minecraft.network.packet.CustomPayload
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.util.Identifier
import org.slf4j.LoggerFactory
import kotlin.NoWhenBranchMatchedException

/**
 * Handles server transfers via Velocity proxy using multiple methods.
 *
 * Supported transfer methods:
 * - PLUGIN_MESSAGE: Uses BungeeCord plugin messaging channel (recommended)
 * - PROXY_COMMAND: Uses proxy command packet (legacy method)
 */
object VelocityTransfer {
    private val logger = LoggerFactory.getLogger("CobbleRanked-VelocityTransfer")

    private val BUNGEECORD_CHANNEL = Identifier.of("bungeecord", "main")
    private val PROXY_COMMAND_PACKET_ID = "proxycommand:command_packet"

    /**
     * BungeeCord Connect payload for server transfer via plugin message.
     */
    data class BungeeCordConnectPacket(val serverName: String) : CustomPayload {
        companion object {
            val PACKET_ID: CustomPayload.Id<BungeeCordConnectPacket> = CustomPayload.Id(BUNGEECORD_CHANNEL)

            val PACKET_CODEC: PacketCodec<PacketByteBuf, BungeeCordConnectPacket> = PacketCodec.of(
                { value, buf ->
                    // BungeeCord format: write sub-channel "Connect" as UTF, then server name as UTF
                    writeUtf(buf, "Connect")
                    writeUtf(buf, value.serverName)
                },
                { buf ->
                    readUtf(buf) // Skip sub-channel "Connect"
                    BungeeCordConnectPacket(readUtf(buf))
                }
            )
        }

        override fun getId(): CustomPayload.Id<BungeeCordConnectPacket> = PACKET_ID
    }

    /**
     * Proxy command payload for server transfer via command execution.
     */
    data class ProxyCommandPacket(val command: String) : CustomPayload {
        companion object {
            val PACKET_ID: CustomPayload.Id<ProxyCommandPacket> = CustomPayload.Id(
                Identifier.of(PROXY_COMMAND_PACKET_ID)
            )

            val PACKET_CODEC: PacketCodec<PacketByteBuf, ProxyCommandPacket> = PacketCodec.of(
                { value, buf -> buf.writeString(value.command) },
                { buf -> ProxyCommandPacket(buf.readString()) }
            )
        }

        override fun getId(): CustomPayload.Id<ProxyCommandPacket> = PACKET_ID
    }

    /**
     * Register the packet types.
     */
    fun register() {
        // Register proxy command packet
        try {
            PayloadTypeRegistry.playS2C().register(ProxyCommandPacket.PACKET_ID, ProxyCommandPacket.PACKET_CODEC)
            logger.info("Registered proxy command packet: $PROXY_COMMAND_PACKET_ID")
        } catch (e: Exception) {
            logger.debug("Proxy command packet already registered or failed: ${e.message}")
        }

        // Register BungeeCord plugin message packet
        try {
            PayloadTypeRegistry.playS2C().register(BungeeCordConnectPacket.PACKET_ID, BungeeCordConnectPacket.PACKET_CODEC)
            logger.info("Registered BungeeCord plugin messaging channel: $BUNGEECORD_CHANNEL")
        } catch (e: Exception) {
            logger.debug("BungeeCord channel already registered or failed: ${e.message}")
        }
    }

    /**
     * Transfer a player to another server via Velocity.
     * Uses the configured transfer method from CrossServerConfig.
     *
     * @param player The player to transfer
     * @param targetServer The name of the target server as configured in Velocity
     * @return true if the transfer packet was sent successfully
     */
    fun transferPlayer(player: ServerPlayerEntity, targetServer: String): Boolean {
        if (targetServer.isBlank()) {
            logger.error("[Transfer] Cannot transfer player ${player.name.string}: target server is blank!")
            logger.error("[Transfer] This usually indicates a cross-server configuration issue.")
            logger.error("[Transfer] Check your config.yaml crossServer.battleServer setting")
            return false
        }

        val cleanServerName = targetServer.trim().replace(Regex("[^a-zA-Z0-9_-]"), "")

        if (cleanServerName.isEmpty()) {
            logger.error("[Transfer] Cannot transfer player ${player.name.string}: cleaned server name is empty!")
            return false
        }

        val config = ServiceLocator.config.main.crossServer
        logger.info("[Transfer] Transferring ${player.name.string} -> $cleanServerName via ${config.transferMethod}")
        return when (config.transferMethod) {
            TransferMethod.PLUGIN_MESSAGE -> transferViaPluginMessage(player, cleanServerName)
            TransferMethod.PROXY_COMMAND -> transferViaProxyCommand(player, cleanServerName)
        }
    }

    /**
     * Transfer player using BungeeCord plugin messaging channel.
     */
    private fun transferViaPluginMessage(player: ServerPlayerEntity, targetServer: String): Boolean {
        return try {
            ServerPlayNetworking.send(player, BungeeCordConnectPacket(targetServer))
            logger.info("Sent BungeeCord Connect packet: ${player.name.string} -> $targetServer")
            true
        } catch (e: Exception) {
            logger.error("Failed to send BungeeCord Connect packet for ${player.name.string}", e)
            false
        }
    }

    /**
     * Transfer player using proxy command packet.
     */
    private fun transferViaProxyCommand(player: ServerPlayerEntity, targetServer: String): Boolean {
        return try {
            val playerName = player.name.string
            val command = ServiceLocator.config.main.crossServer.buildTransferCommand(playerName, targetServer)
            ServerPlayNetworking.send(player, ProxyCommandPacket(command))
            logger.info("Sent proxy command packet: $playerName -> $targetServer (command: $command)")
            true
        } catch (e: Exception) {
            logger.error("Failed to send proxy command packet for ${player.name.string}", e)
            false
        }
    }

    // Helper methods for UTF string encoding (matching CFR decompilation)

    private fun writeUtf(buf: PacketByteBuf, str: String) {
        val bytes = str.toByteArray(Charsets.UTF_8)
        buf.writeShort(bytes.size)
        buf.writeBytes(bytes)
    }

    private fun readUtf(buf: PacketByteBuf): String {
        val length = buf.readUnsignedShort()
        val bytes = ByteArray(length)
        buf.readBytes(bytes)
        return String(bytes, Charsets.UTF_8)
    }
}
