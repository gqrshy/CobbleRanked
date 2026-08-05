package com.gashi.cobbleranked.presentation.util

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.infrastructure.config.model.SoundEntry
import net.minecraft.registry.Registries
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.sound.SoundCategory
import net.minecraft.util.Identifier

/**
 * Utility for playing sounds from config.
 * Centralizes sound playback to use configurable sounds.
 */
object SoundUtil {
    private val config get() = ServiceLocator.config.sounds
    private val isEnabled get() = config.enabled

    /**
     * Play a configured sound to a player
     */
    fun playSound(player: ServerPlayerEntity, entry: SoundEntry) {
        if (player.isRemoved) return
        if (!isEnabled) return

        // TPS/thread-safety: World.playSound walks the world's player list and writes packets, so it
        // is server-thread work. The battle timers call this from coroutines on Dispatchers.Default
        // — TurnTimerService fires it EVERY SECOND for every actor inside the critical zone — which
        // put concurrent reads of the player list against the tick thread mutating it. Marshal onto
        // the tick thread when we are not already on it; GUI/command callers already are and stay
        // synchronous, so nothing changes for them.
        val server = ServiceLocator.server
        if (server != null && !server.isOnThread) {
            server.execute { playNow(player, entry) }
            return
        }
        playNow(player, entry)
    }

    private fun playNow(player: ServerPlayerEntity, entry: SoundEntry) {
        // Re-checked because this can run a tick later than the call that scheduled it.
        if (player.isRemoved) return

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
            // Silently fail
        }
    }

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  GUI Sound Helper Methods
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    fun playButtonClick(player: ServerPlayerEntity) = playSound(player, config.gui.buttonClick)
    fun playButtonBack(player: ServerPlayerEntity) = playSound(player, config.gui.buttonBack)
    fun playButtonConfirm(player: ServerPlayerEntity) = playSound(player, config.gui.buttonConfirm)
    fun playButtonCancel(player: ServerPlayerEntity) = playSound(player, config.gui.buttonCancel)
    fun playPageTurn(player: ServerPlayerEntity) = playSound(player, config.gui.pageTurn)
    fun playPokemonSelect(player: ServerPlayerEntity) = playSound(player, config.gui.pokemonSelect)
    fun playPokemonDeselect(player: ServerPlayerEntity) = playSound(player, config.gui.pokemonDeselect)
    fun playTeamConfirm(player: ServerPlayerEntity) = playSound(player, config.gui.teamConfirm)
    fun playError(player: ServerPlayerEntity) = playSound(player, config.gui.error)
    fun playRewardClaim(player: ServerPlayerEntity) = playSound(player, config.gui.rewardClaim)
    fun playLeaderboardOpen(player: ServerPlayerEntity) = playSound(player, config.gui.leaderboardOpen)
    fun playBlacklistView(player: ServerPlayerEntity) = playSound(player, config.gui.blacklistView)
    fun playWarning(player: ServerPlayerEntity) = playSound(player, config.gui.warning)

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  Queue Sound Helper Methods
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    fun playQueueJoin(player: ServerPlayerEntity) = playSound(player, config.queue.join)
    fun playQueueLeave(player: ServerPlayerEntity) = playSound(player, config.queue.leave)
    fun playMatchFound(player: ServerPlayerEntity) = playSound(player, config.queue.matchFound)
    fun playMatchAccept(player: ServerPlayerEntity) = playSound(player, config.queue.matchAccept)
    fun playMatchDecline(player: ServerPlayerEntity) = playSound(player, config.queue.matchDecline)
    fun playOpponentReady(player: ServerPlayerEntity) = playSound(player, config.queue.opponentReady)
    fun playRestrictionCleared(player: ServerPlayerEntity) = playSound(player, config.queue.restrictionCleared)
    fun playFleePenaltyExpired(player: ServerPlayerEntity) = playSound(player, config.queue.fleePenaltyExpired)

    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━
    //  Battle Sound Helper Methods
    // ━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━━

    fun playBattleStart(player: ServerPlayerEntity) = playSound(player, config.battle.start)
    fun playBattleWin(player: ServerPlayerEntity) = playSound(player, config.battle.win)
    fun playBattleLose(player: ServerPlayerEntity) = playSound(player, config.battle.lose)
    fun playBattleTimeout(player: ServerPlayerEntity) = playSound(player, config.battle.timeout)
}
