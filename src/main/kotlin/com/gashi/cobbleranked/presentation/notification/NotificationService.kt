package com.gashi.cobbleranked.presentation.notification

import com.gashi.cobbleranked.ServiceLocator
import net.minecraft.network.packet.s2c.play.SubtitleS2CPacket
import net.minecraft.network.packet.s2c.play.TitleFadeS2CPacket
import net.minecraft.network.packet.s2c.play.TitleS2CPacket
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundCategory
import net.minecraft.sound.SoundEvent
import net.minecraft.text.Text
import net.minecraft.util.Identifier
import java.util.UUID

object NotificationService {

    fun sendTitle(player: ServerPlayerEntity, title: String, subtitle: String = "", fadeIn: Int = 10, stay: Int = 70, fadeOut: Int = 20) {
        player.networkHandler.sendPacket(TitleFadeS2CPacket(fadeIn, stay, fadeOut))
        player.networkHandler.sendPacket(TitleS2CPacket(Text.literal(title)))
        if (subtitle.isNotEmpty()) {
            player.networkHandler.sendPacket(SubtitleS2CPacket(Text.literal(subtitle)))
        }
    }

    fun sendTitle(uuid: UUID, title: String, subtitle: String = "") {
        getPlayer(uuid)?.let { sendTitle(it, title, subtitle) }
    }

    fun sendChat(player: ServerPlayerEntity, message: String) {
        player.sendMessage(Text.literal(message))
    }

    fun sendChat(uuid: UUID, message: String) {
        getPlayer(uuid)?.sendMessage(Text.literal(message))
    }

    fun sendActionBar(player: ServerPlayerEntity, message: String) {
        player.sendMessage(Text.literal(message), true)
    }

    fun playSound(player: ServerPlayerEntity, soundId: String, volume: Float = 1f, pitch: Float = 1f) {
        val id = Identifier.tryParse(soundId) ?: return
        val soundEvent = SoundEvent.of(id)
        player.playSound(soundEvent, volume, pitch)
    }

    fun broadcastTitle(title: String, subtitle: String = "") {
        ServiceLocator.server?.playerManager?.playerList?.forEach {
            sendTitle(it, title, subtitle)
        }
    }

    fun broadcastChat(message: String) {
        ServiceLocator.server?.playerManager?.playerList?.forEach {
            sendChat(it, message)
        }
    }

    private fun getPlayer(uuid: UUID): ServerPlayerEntity? =
        ServiceLocator.server?.playerManager?.getPlayer(uuid)
}
