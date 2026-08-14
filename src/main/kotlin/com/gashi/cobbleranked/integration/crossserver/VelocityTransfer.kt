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

object VelocityTransfer {
    private val logger = LoggerFactory.getLogger("CobbleRanked-VelocityTransfer")

    private val BUNGEECORD_CHANNEL = Identifier.of("bungeecord", "main")
    private val PROXY_COMMAND_PACKET_ID = Identifier.of("proxycommand", "command_packet")

    data class BungeeCordConnectPacket(val serverName: String) : CustomPayload {
        companion object {
            val PACKET_ID: CustomPayload.Id<BungeeCordConnectPacket> = CustomPayload.Id(BUNGEECORD_CHANNEL)

            val PACKET_CODEC: PacketCodec<PacketByteBuf, BungeeCordConnectPacket> = PacketCodec.of(
                { value, buf ->
                    writeUtf(buf, "Connect")
                    writeUtf(buf, value.serverName)
                },
                { buf ->
                    readUtf(buf)
                    BungeeCordConnectPacket(readUtf(buf))
                }
            )
        }

        override fun getId(): CustomPayload.Id<BungeeCordConnectPacket> = PACKET_ID
    }

    data class ProxyCommandPacket(val command: String) : CustomPayload {
        companion object {
            val PACKET_ID: CustomPayload.Id<ProxyCommandPacket> = CustomPayload.Id(PROXY_COMMAND_PACKET_ID)

            val PACKET_CODEC: PacketCodec<PacketByteBuf, ProxyCommandPacket> = PacketCodec.of(
                { value, buf -> buf.writeString(value.command) },
                { buf -> ProxyCommandPacket(buf.readString()) }
            )
        }

        override fun getId(): CustomPayload.Id<ProxyCommandPacket> = PACKET_ID
    }

    fun register() {
        if (ArclightTransferHelper.isAvailable()) {
            return
        }

        try {
            PayloadTypeRegistry.playS2C().register(ProxyCommandPacket.PACKET_ID, ProxyCommandPacket.PACKET_CODEC)
            logger.info("Registered proxy command packet: $PROXY_COMMAND_PACKET_ID")
        } catch (e: Exception) {
            logger.debug("Proxy command packet already registered or failed: ${e.message}")
        }

        try {
            PayloadTypeRegistry.playS2C().register(BungeeCordConnectPacket.PACKET_ID, BungeeCordConnectPacket.PACKET_CODEC)
            logger.info("Registered BungeeCord plugin messaging channel: $BUNGEECORD_CHANNEL")
        } catch (e: Exception) {
            logger.debug("BungeeCord channel already registered or failed: ${e.message}")
        }
    }

    fun transferPlayer(player: ServerPlayerEntity, targetServer: String): Boolean {
        if (targetServer.isBlank()) {
            logger.error("[Transfer] Cannot transfer player ${player.name.string}: target server is blank!")
            logger.error("[Transfer] Check your config.yaml crossServer.battleServer setting")
            return false
        }

        val cleanServerName = targetServer.trim().replace(Regex("[^a-zA-Z0-9_-]"), "")

        if (cleanServerName.isEmpty()) {
            logger.error("[Transfer] Cannot transfer player ${player.name.string}: cleaned server name is empty!")
            return false
        }

        val config = ServiceLocator.config.main.crossServer
        val platform = if (ArclightTransferHelper.isAvailable()) "Arclight/Bukkit" else "Fabric"
        logger.info("[Transfer] Transferring ${player.name.string} -> $cleanServerName via ${config.transferMethod} ($platform)")

        return when (config.transferMethod) {
            TransferMethod.PLUGIN_MESSAGE -> transferViaPluginMessage(player, cleanServerName)
            TransferMethod.PROXY_COMMAND -> transferViaProxyCommand(player, cleanServerName)
        }
    }

    private fun transferViaPluginMessage(player: ServerPlayerEntity, targetServer: String): Boolean {
        if (ArclightTransferHelper.isAvailable()) {
            return ArclightTransferHelper.transferPlayer(player, targetServer)
        }
        return transferViaFabricPluginMessage(player, targetServer)
    }

    private fun transferViaFabricPluginMessage(player: ServerPlayerEntity, targetServer: String): Boolean {
        return try {
            ServerPlayNetworking.send(player, BungeeCordConnectPacket(targetServer))
            logger.info("Sent BungeeCord Connect packet: ${player.name.string} -> $targetServer")
            true
        } catch (e: Exception) {
            logger.error("Failed to send BungeeCord Connect packet for ${player.name.string}", e)
            false
        }
    }

    private fun transferViaProxyCommand(player: ServerPlayerEntity, targetServer: String): Boolean {
        if (ArclightTransferHelper.isAvailable()) {
            logger.warn("[Transfer] PROXY_COMMAND is not supported on Arclight; set transferMethod to PLUGIN_MESSAGE")
            return false
        }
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
