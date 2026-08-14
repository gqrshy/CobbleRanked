package com.gashi.cobbleranked.presentation.util

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.SoundEntry
import net.minecraft.registry.Registries
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundCategory
import net.minecraft.util.Identifier

object SoundUtil {
    private val config get() = ServiceLocator.config.sounds
    private val isEnabled get() = config.enabled

    fun playSound(player: ServerPlayerEntity, entry: SoundEntry) {
        if (player.isRemoved) return
        if (!isEnabled) return

        try {
            val identifier = Identifier.of(entry.sound)
            val soundEvent = Registries.SOUND_EVENT.getOrEmpty(identifier)

            if (soundEvent.isPresent) {
                player.world.playSound(
                    null,
                    player.x,
                    player.y,
                    player.z,
                    soundEvent.get(),
                    SoundCategory.PLAYERS,
                    entry.volume,
                    entry.pitch
                )
            }
        } catch (_: Exception) {
        }
    }

    // GUI
    fun playButtonClick(player: ServerPlayerEntity) = playSound(player, config.gui.buttonClick)
    fun playPageTurn(player: ServerPlayerEntity) = playSound(player, config.gui.pageTurn)
    fun playPokemonSelect(player: ServerPlayerEntity) = playSound(player, config.gui.pokemonSelect)
    fun playPokemonDeselect(player: ServerPlayerEntity) = playSound(player, config.gui.pokemonDeselect)
    fun playTeamConfirm(player: ServerPlayerEntity) = playSound(player, config.gui.teamConfirm)
    fun playError(player: ServerPlayerEntity) = playSound(player, config.gui.error)
    fun playRewardClaim(player: ServerPlayerEntity) = playSound(player, config.gui.rewardClaim)
    fun playLeaderboardOpen(player: ServerPlayerEntity) = playSound(player, config.gui.leaderboardOpen)
    fun playBlacklistView(player: ServerPlayerEntity) = playSound(player, config.gui.blacklistView)

    fun playQueueJoin(player: ServerPlayerEntity) = playSound(player, config.queue.join)
    fun playQueueLeave(player: ServerPlayerEntity) = playSound(player, config.queue.leave)
    fun playMatchFound(player: ServerPlayerEntity) = playSound(player, config.queue.matchFound)
    fun playMatchAccept(player: ServerPlayerEntity) = playSound(player, config.queue.matchAccept)
    fun playOpponentReady(player: ServerPlayerEntity) = playSound(player, config.queue.opponentReady)
    fun playFleePenaltyExpired(player: ServerPlayerEntity) = playSound(player, config.queue.fleePenaltyExpired)

    fun playBattleWin(player: ServerPlayerEntity) = playSound(player, config.battle.win)
    fun playBattleLose(player: ServerPlayerEntity) = playSound(player, config.battle.lose)
}
