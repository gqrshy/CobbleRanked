package com.gashi.cobbleranked.feature.music

import com.cobblemon.mod.common.net.messages.client.battle.BattleMusicPacket
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.MusicEntry
import net.minecraft.registry.Registries
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.util.Identifier
import org.slf4j.LoggerFactory

object MusicService {
    private val logger = LoggerFactory.getLogger(MusicService::class.java)

    private var isSupported: Boolean? = null

    private enum class BattleMusicVersion {
        COBBLEMON_1_6_1,
        COBBLEMON_1_7_0,
        COBBLEMON_1_7_1
    }
    private var musicVersion: BattleMusicVersion = BattleMusicVersion.COBBLEMON_1_6_1

    private fun checkSupport(): Boolean {
        isSupported?.let { return it }

        val result = try {
            val constructors = BattleMusicPacket::class.java.declaredConstructors

            logger.info("[MusicService] Detecting BattleMusicPacket constructors...")
            constructors.forEachIndexed { index, constructor ->
                val params = constructor.parameterTypes.joinToString(", ") { it.simpleName }
                logger.info("[MusicService]   Constructor #$index: ($params)")
            }

            val has4ParamConstructor = constructors.any { c ->
                val params = c.parameterTypes
                params.size == 4 &&
                (params[0] == Identifier::class.java || params[0].name == "net.minecraft.resources.ResourceLocation") &&
                params[1] == Float::class.javaPrimitiveType &&
                params[2] == Float::class.javaPrimitiveType &&
                params[3] == Boolean::class.javaPrimitiveType
            }

            if (has4ParamConstructor) {
                logger.info("[MusicService] Cobblemon 1.7.1+ detected - Using BattleMusicPacket (4-param)")
                musicVersion = BattleMusicVersion.COBBLEMON_1_7_1
                true
            } else {
                val has3ParamConstructor = constructors.any { c ->
                    val params = c.parameterTypes
                    params.size == 3 &&
                    (params[0].simpleName == "SoundEvent" || params[0].name.endsWith(".SoundEvent")) &&
                    params[1] == Float::class.javaPrimitiveType &&
                    params[2] == Float::class.javaPrimitiveType
                }

                if (has3ParamConstructor) {
                    logger.info("[MusicService] Cobblemon 1.7.0 detected - Using BattleMusicPacket (3-param)")
                    musicVersion = BattleMusicVersion.COBBLEMON_1_7_0
                    true
                } else {
                    logger.info("[MusicService] Cobblemon 1.6.1 detected - Music feature disabled")
                    musicVersion = BattleMusicVersion.COBBLEMON_1_6_1
                    false
                }
            }
        } catch (e: Exception) {
            logger.warn("[MusicService] BattleMusicPacket detection failed, disabling music feature", e)
            musicVersion = BattleMusicVersion.COBBLEMON_1_6_1
            false
        }

        isSupported = result
        return result
    }

    private fun createBattleMusicPacket(musicId: Identifier?, volume: Float, pitch: Float): BattleMusicPacket {
        return when (musicVersion) {
            BattleMusicVersion.COBBLEMON_1_7_1 -> {
                val constructor = BattleMusicPacket::class.java.declaredConstructors.first { c ->
                    val params = c.parameterTypes
                    params.size == 4 &&
                    (params[0] == Identifier::class.java || params[0].name == "net.minecraft.resources.ResourceLocation") &&
                    params[1] == Float::class.javaPrimitiveType &&
                    params[2] == Float::class.javaPrimitiveType &&
                    params[3] == Boolean::class.javaPrimitiveType
                }
                constructor.newInstance(musicId, volume, pitch, true) as BattleMusicPacket
            }
            BattleMusicVersion.COBBLEMON_1_7_0 -> {
                val soundEvent = if (musicId != null) Registries.SOUND_EVENT.get(musicId) else null
                val constructor = BattleMusicPacket::class.java.declaredConstructors.first { c ->
                    val params = c.parameterTypes
                    params.size == 3 &&
                    (params[0].simpleName == "SoundEvent" || params[0].name.endsWith(".SoundEvent")) &&
                    params[1] == Float::class.javaPrimitiveType &&
                    params[2] == Float::class.javaPrimitiveType
                }
                constructor.newInstance(soundEvent, volume, pitch) as BattleMusicPacket
            }
            else -> throw IllegalStateException("BattleMusicPacket not available")
        }
    }

    fun play(player: ServerPlayerEntity, musicId: String, volume: Float = 1.0f, pitch: Float = 1.0f) {
        if (!ServiceLocator.config.sounds.music.enabled) return
        if (!checkSupport()) return
        if (musicId.isEmpty() || player.isRemoved) return

        try {
            val identifier = Identifier.of(musicId)
            val packet = createBattleMusicPacket(identifier, volume, pitch)
            packet.sendToPlayer(player)
            if (ServiceLocator.config.main.debug.logMusicEvents) {
                logger.info("[MusicService] Play: ${player.name.string} <- $musicId (vol=$volume, pitch=$pitch)")
            }
        } catch (e: Exception) {
            logger.error("[MusicService] Error playing music $musicId", e)
        }
    }

    fun stop(player: ServerPlayerEntity) {
        if (!ServiceLocator.config.sounds.music.enabled) return
        if (!checkSupport() || player.isRemoved) return

        try {
            val packet = createBattleMusicPacket(null, 1.0f, 1.0f)
            packet.sendToPlayer(player)
            if (ServiceLocator.config.main.debug.logMusicEvents) {
                logger.info("[MusicService] Stop: ${player.name.string}")
            }
        } catch (e: Exception) {
            logger.error("[MusicService] Error stopping music", e)
        }
    }

    fun stopAll(player: ServerPlayerEntity) = stop(player)
}
