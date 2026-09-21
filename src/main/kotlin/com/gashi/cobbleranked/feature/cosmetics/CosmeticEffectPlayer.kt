package com.gashi.cobbleranked.feature.cosmetics

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.CosmeticEffect
import net.minecraft.particle.ParticleEffect
import net.minecraft.registry.Registries
import net.minecraft.server.world.ServerWorld
import net.minecraft.sound.SoundCategory
import net.minecraft.util.Identifier
import net.minecraft.util.math.Vec3d

/**
 * Renders a cosmetic effect (particles + sound) in the world.
 *
 * Server-side spawn on purpose: everyone nearby sees it, which is the whole point — these are sold
 * as a flex in front of the opponent. Purely visual: nothing here touches battle state.
 */
object CosmeticEffectPlayer {

    /** Play [effect] at [pos]. Always marshalled to the server thread; never throws. */
    fun play(world: ServerWorld, pos: Vec3d, effect: CosmeticEffect) {
        ServiceLocator.server?.execute {
            try {
                spawnParticles(world, pos, effect)
                playSound(world, pos, effect)
            } catch (e: Exception) {
                CobbleRankedMod.logger.debug("[Cosmetics] Failed to play effect '${effect.id}': ${e.message}")
            }
        }
    }

    private fun spawnParticles(world: ServerWorld, pos: Vec3d, effect: CosmeticEffect) {
        val id = Identifier.tryParse(effect.particle) ?: return
        val type = Registries.PARTICLE_TYPE.getOrEmpty(id).orElse(null) ?: return
        // Only simple (parameterless) particles are supported — those implement ParticleEffect
        // directly. Anything needing extra data (dust/block/item) is skipped instead of crashing,
        // so a bad config value can never break a battle.
        val particle = type as? ParticleEffect ?: run {
            CobbleRankedMod.logger.warn("[Cosmetics] Particle '${effect.particle}' needs extra data and is not supported (effect '${effect.id}')")
            return
        }
        world.spawnParticles(
            particle,
            pos.x, pos.y + 0.6, pos.z,
            effect.particleCount.coerceIn(1, 500),
            effect.particleSpread, effect.particleSpread, effect.particleSpread,
            effect.particleSpeed
        )
    }

    private fun playSound(world: ServerWorld, pos: Vec3d, effect: CosmeticEffect) {
        if (effect.sound.isBlank()) return
        val id = Identifier.tryParse(effect.sound) ?: return
        val sound = Registries.SOUND_EVENT.getOrEmpty(id).orElse(null) ?: return
        world.playSound(
            null,
            pos.x, pos.y, pos.z,
            sound,
            SoundCategory.PLAYERS,
            effect.soundVolume.coerceIn(0f, 1.5f),
            effect.soundPitch.coerceIn(0.5f, 2.0f)
        )
    }
}
