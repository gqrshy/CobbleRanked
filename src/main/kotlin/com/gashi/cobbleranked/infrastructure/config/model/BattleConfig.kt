package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

@Serializable
data class BattleConfig(
    val timers: TimerConfig = TimerConfig(),
    val cooldowns: CooldownConfig = CooldownConfig(),
    val competitive: CompetitiveConfig = CompetitiveConfig(),
    val dailyLimits: DailyLimitsConfig = DailyLimitsConfig(),
    val rewards: BattleRewardConfig = BattleRewardConfig(),
    val gui: BattleGuiConfig = BattleGuiConfig(),
    val announcements: BattleAnnouncementConfig = BattleAnnouncementConfig(),
    val antiWinTrade: AntiWinTradeConfig = AntiWinTradeConfig()
)

/** Anti win-trading (Felix 2026-11-20); see WinTradeGuard. */
@Serializable
data class AntiWinTradeConfig(
    val enabled: Boolean = true,
    /** Ranked matches with rewards per pair in the window; later ones are voided. 0 = no limit. */
    val maxMatchesPerPair: Int = 3,
    val windowHours: Int = 24,
    /** Two accounts on the same IP never get ELO or rewards against each other. */
    val sameIpNeverCounts: Boolean = true,
    /** Voided matches in a season that cost the season-end reward. 0 = never retain. */
    val seasonRewardRetainAt: Int = 5,
    /** Tables this server writes to (wt_<scope>_*). Empty = the global-queue group ("red" / "pruebas"). */
    val scope: String = "",
    /** Scope whose marks decide season retention, on every server (production's). */
    val retentionScope: String = "red",
    /** 2.4.0 · Anti win-trade v2 phase 1: one row per finished match for the staff bot. */
    val telemetry: TelemetryConfig = TelemetryConfig(),
    /** Phase 4 (not built yet): staff void orders applied by the authority. */
    val staffReview: StaffReviewConfig = StaffReviewConfig(),
    /** Phase 5 (not built yet): season podium held for staff approval. */
    val podium: PodiumConfig = PodiumConfig()
)

@Serializable
data class TelemetryConfig(
    /** false = no match rows; the schema and the writers heartbeat still run. */
    val enabled: Boolean = true,
    /** Name of this server in rows and in writers. Empty = the enabled queue mode's id (global, then cross-server). */
    val serverId: String = "",
    /** Also store the gzip of the Showdown protocol (wt_<scope>_match_log). */
    val storeLog: Boolean = true,
    /** Protocol logs are kept for the running season plus this many days after it closes. */
    val logKeepDaysAfterSeason: Int = 30,
    /** Bounded queue; when full, the oldest pending row is dropped (counted in the log). */
    val queueSize: Int = 500
)

@Serializable
data class StaffReviewConfig(
    val enabled: Boolean = false,
    val pollSeconds: Int = 30
)

@Serializable
data class PodiumConfig(
    val hold: Boolean = false,
    val autoApproveHours: Int = 72
)

@Serializable
data class TimerConfig(
    val teamSelectionSeconds: Int = 60,
    val leadSelectionSeconds: Int = 30,
    val matchReadySeconds: Int = 17,
    val countdownSeconds: Int = 5,
    val battleTimeWarningSeconds: List<Int> = listOf(300, 60, 30)
)

@Serializable
data class SoundConfig(
    val enabled: Boolean = true,
    val battle: BattleSounds = BattleSounds(),
    val gui: GuiSounds = GuiSounds(),
    val queue: QueueSounds = QueueSounds()
)

@Serializable
data class BattleSounds(
    val start: SoundEntry = SoundEntry("minecraft:entity.ender_dragon.growl", 0.9f, 1.2f),
    val win: SoundEntry = SoundEntry("minecraft:entity.player.levelup", 1.0f, 1.0f),
    val lose: SoundEntry = SoundEntry("minecraft:entity.wither.spawn", 0.7f, 0.8f),
    val timeout: SoundEntry = SoundEntry("minecraft:block.note_block.didgeridoo", 0.8f, 0.6f),
    val turnTimer30Percent: SoundEntry = SoundEntry("minecraft:block.note_block.harp", 2.0f, 1.5f),
    val turnTimer20Percent: SoundEntry = SoundEntry("minecraft:block.note_block.pling", 3.0f, 2.0f),
    val battleTime60s: SoundEntry = SoundEntry("minecraft:block.note_block.bell", 2.0f, 1.0f),
    val battleTime30s: SoundEntry = SoundEntry("minecraft:block.anvil.land", 1.0f, 1.2f),
    val battleTime10s: SoundEntry = SoundEntry("minecraft:block.note_block.pling", 3.0f, 2.0f)
)

@Serializable
data class GuiSounds(
    val buttonClick: SoundEntry = SoundEntry("minecraft:ui.button.click", 0.5f, 1.0f),
    val buttonBack: SoundEntry = SoundEntry("minecraft:block.wooden_door.close", 0.6f, 1.1f),
    val buttonConfirm: SoundEntry = SoundEntry("minecraft:block.note_block.pling", 0.7f, 1.5f),
    val buttonCancel: SoundEntry = SoundEntry("minecraft:block.note_block.bass", 0.6f, 0.8f),
    val pageTurn: SoundEntry = SoundEntry("minecraft:item.book.page_turn", 0.5f, 1.0f),
    val pokemonSelect: SoundEntry = SoundEntry("minecraft:entity.experience_orb.pickup", 0.6f, 1.3f),
    val pokemonDeselect: SoundEntry = SoundEntry("minecraft:entity.item.pickup", 0.5f, 0.9f),
    val teamConfirm: SoundEntry = SoundEntry("minecraft:entity.player.levelup", 0.7f, 1.2f),
    val error: SoundEntry = SoundEntry("minecraft:entity.villager.no", 0.8f, 1.0f),
    val warning: SoundEntry = SoundEntry("minecraft:block.note_block.didgeridoo", 0.6f, 0.8f),
    val rewardClaim: SoundEntry = SoundEntry("minecraft:entity.player.levelup", 1.0f, 1.3f),
    val leaderboardOpen: SoundEntry = SoundEntry("minecraft:block.enchantment_table.use", 0.7f, 1.2f),
    val blacklistView: SoundEntry = SoundEntry("minecraft:item.book.page_turn", 0.5f, 1.1f)
)

@Serializable
data class QueueSounds(
    val join: SoundEntry = SoundEntry("minecraft:block.note_block.chime", 0.8f, 1.4f),
    val leave: SoundEntry = SoundEntry("minecraft:block.note_block.hat", 0.6f, 1.0f),
    val matchFound: SoundEntry = SoundEntry("minecraft:entity.ender_dragon.ambient", 0.8f, 1.0f),
    val matchAccept: SoundEntry = SoundEntry("minecraft:block.note_block.bell", 0.9f, 1.3f),
    val matchDecline: SoundEntry = SoundEntry("minecraft:block.anvil.land", 0.7f, 0.7f),
    val readyCountdown: SoundEntry = SoundEntry("minecraft:entity.experience_orb.pickup", 0.7f, 0.7f),
    val opponentReady: SoundEntry = SoundEntry("minecraft:block.note_block.chime", 0.8f, 1.6f),
    val restrictionCleared: SoundEntry = SoundEntry("minecraft:block.note_block.chime", 0.6f, 1.2f),
    val fleePenaltyExpired: SoundEntry = SoundEntry("minecraft:entity.player.levelup", 0.6f, 1.4f)
)

@Serializable
data class SoundEntry(
    val sound: String = "minecraft:block.note_block.pling",
    val volume: Float = 1.0f,
    val pitch: Float = 1.0f
)

@Serializable
data class CooldownConfig(
    val matchCooldownSeconds: Long = 10,
    val queueJoinCooldownSeconds: Int = 3
)

@Serializable
data class CompetitiveConfig(
    val fleePenalty: FleePenaltyConfig = FleePenaltyConfig(),
    val fleeDecay: FleeDecayConfig = FleeDecayConfig(),
    val pendingMatchTimeoutMinutes: Int = 5
)

@Serializable
data class FleePenaltyConfig(
    val enabled: Boolean = true,
    val tiers: List<FleePenaltyTier> = listOf(
        FleePenaltyTier(1, 5, 5),
        FleePenaltyTier(6, 10, 15),
        FleePenaltyTier(11, 999, 30)
    )
) {
    fun getPenaltyMinutes(fleeCount: Int): Int =
        tiers.firstOrNull { fleeCount in it.minFlees..it.maxFlees }?.penaltyMinutes ?: 0
}

@Serializable
data class FleePenaltyTier(
    val minFlees: Int,
    val maxFlees: Int,
    val penaltyMinutes: Int
)

@Serializable
data class FleeDecayConfig(
    val enabled: Boolean = true,
    val decayRate: Int = 1,
    val decayIntervalHours: Int = 24
)

@Serializable
data class DailyLimitsConfig(
    val eloGainLimit: Int = 200,
    @Deprecated(message = "Use global timezone in config.yaml instead", ReplaceWith("ServiceLocator.config.main.timezone"))
    val resetTimezone: String? = null
)

@Serializable
data class BattleRewardConfig(
    val victoryCommands: List<String> = listOf(
        "minecraft:give {player} cobblemon:exp_candy_m 1",
        "minecraft:give {player} cobblemon:rare_candy 1"
    ),
    val defeatCommands: List<String> = listOf(
        "minecraft:give {player} cobblemon:exp_candy_s 1"
    )
)

@Serializable
data class BattleGuiConfig(
    val statsRefreshCooldownMs: Long = 5000,
    val leaderboardPageSize: Int = 25,
    val blacklistPageSize: Int = 45
)

@Serializable
data class BattleAnnouncementConfig(
    val broadcastMatchStart: Boolean = true,
    val broadcastMatchResult: Boolean = true,
    val queueJoin: QueueJoinAnnouncementConfig = QueueJoinAnnouncementConfig(),
    val showActionbarWhileQueued: Boolean = true
)

@Serializable
data class QueueJoinAnnouncementConfig(
    val enabled: Boolean = false,
    val showPlayerName: Boolean = true,
    val showFormat: Boolean = true,
    val showQueueCount: Boolean = true,
    val showTier: Boolean = false,
    val showElo: Boolean = false
)
