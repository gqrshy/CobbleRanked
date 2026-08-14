package com.gashi.cobbleranked.infrastructure.config.model

import com.gashi.cobbleranked.core.model.BattleFormat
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
    val randomBattle: RandomBattleConfig = RandomBattleConfig()
)

@Serializable
enum class RandbatsStatsMode { OPTIMIZED, OFFICIAL, FLAT }

@Serializable
data class RandomBattleConfig(
    val enabled: Boolean = true,
    val teamSize: Int = 6,
    val setsFile: String = "gen9randombattle.json",
    val localSetsDir: String = "random_battle",
    val optimizeStats: Boolean = true,
    val statsMode: RandbatsStatsMode = RandbatsStatsMode.OPTIMIZED,
    val weighting: RandomWeightingConfig = RandomWeightingConfig(),
    val autoUpdate: RandbatsAutoUpdateConfig = RandbatsAutoUpdateConfig(),
    val autoSets: RandbatsAutoSetsConfig = RandbatsAutoSetsConfig(),
    val maxPP: Boolean = true,
    val skipLeadSelection: Boolean = false
)

@Serializable
enum class RandbatsMovePool { LEVEL_UP, TM, ALL }

// Builds randbats sets straight from a species' own Cobblemon data (learnset/abilities/types),
// so custom species (Fakemon datapacks) can join Random Battle without hand-writing a sets JSON.
@Serializable
data class RandbatsAutoSetsConfig(
    val enabled: Boolean = false,
    val includeAllMissing: Boolean = false,
    val species: List<String> = emptyList(),
    val excludedSpecies: List<String> = emptyList(),
    val level: Int = 100,
    val includeHiddenAbilities: Boolean = false,
    val movePool: RandbatsMovePool = RandbatsMovePool.LEVEL_UP,
    val maxMovePool: Int = 10,
    val items: List<String> = emptyList()
)

@Serializable
data class RandbatsAutoUpdateConfig(
    val enabled: Boolean = false,
    val intervalHours: Int = 24,
    val initialDelayMinutes: Int = 5,
    val sourceUrl: String = "https://data.pkmn.cc/randbats",
    val timeoutSeconds: Int = 30,
    val maxRetries: Int = 3,
    val retryDelaySeconds: Int = 30,
    val battleServerOnly: Boolean = true,
    val backupDir: String = "randbats"
)

@Serializable
data class RandomWeightingConfig(
    val enabled: Boolean = true,
    val multipliers: Map<String, Double> = emptyMap(),
    val exclusions: List<String> = emptyList(),
    val speciesDuplication: DuplicationControlConfig = DuplicationControlConfig(),
    val typeDiversity: TypeDiversityConfig = TypeDiversityConfig(),
    val resistanceDiversity: ResistanceDiversityConfig = ResistanceDiversityConfig()
)

@Serializable
data class DuplicationControlConfig(
    val enabled: Boolean = true,
    val maxSameBaseSpecies: Int = 1
)

@Serializable
data class TypeDiversityConfig(
    val enabled: Boolean = true,
    val maxPerType: Int = 2
)

@Serializable
data class ResistanceDiversityConfig(
    val enabled: Boolean = true,
    val maxWeaknesses: Int = 3,
    val maxDoubleWeaknesses: Int = 1
)

@Serializable
data class TimerConfig(
    val teamSelectionSeconds: Int = 60,
    val leadSelectionSeconds: Int = 30,
    val matchReadySeconds: Int = 17,
    val countdownSeconds: Int = 5,
    val battleTimeWarningSeconds: List<Int> = listOf(300, 60, 30),
    val startDelays: StartDelaysConfig = StartDelaysConfig(),
    val matchTimerDisplay: MatchTimerDisplay = MatchTimerDisplay.ACTION_BAR
)

@Serializable
enum class MatchTimerDisplay {
    ACTION_BAR,
    BOSS_BAR
}

@Serializable
data class StartDelaysConfig(
    val leadGuiCloseMs: Long = 500,
    val titleDisplayMs: Long = 500,
    val crossServerPacketSyncMs: Long = 1000,
    val arclightInitMs: Long = 500,
    val battleMusicMs: Long = 1000,
    val singleServerPaddingMs: Long = 1000
)

@Serializable
data class SoundConfig(
    val enabled: Boolean = true,
    val battle: BattleSounds = BattleSounds(),
    val gui: GuiSounds = GuiSounds(),
    val queue: QueueSounds = QueueSounds(),
    val music: MusicSystemConfig = MusicSystemConfig()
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
    val earlyForfeit: EarlyForfeitConfig = EarlyForfeitConfig(),
    val forfeitBlock: ForfeitBlockConfig = ForfeitBlockConfig(),
    val pendingMatchTimeoutMinutes: Int = 5
)

@Serializable
data class FleePenaltyConfig(
    val enabled: Boolean = true,
    val tiers: List<FleePenaltyTier> = listOf(
        FleePenaltyTier(1, 1, 0),
        FleePenaltyTier(2, 2, 5),
        FleePenaltyTier(3, 3, 30),
        FleePenaltyTier(4, 5, 180),
        FleePenaltyTier(6, 9, 360),
        FleePenaltyTier(10, 999, 1440)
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
data class EarlyForfeitConfig(
    val enabled: Boolean = true,
    val maxTurns: Int = 3,
    val penaltyMultiplier: Double = 3.0
)

@Serializable
data class ForfeitBlockConfig(
    val enabled: Boolean = false,
    val maxTurns: Int = 3
)

@Serializable
data class DailyLimitsConfig(
    val eloGainLimit: Int = 200
)

@Serializable
data class BattleRewardConfig(
    val victoryCommands: List<String> = emptyList(),
    val defeatCommands: List<String> = emptyList(),
    val casualVictoryCommands: List<String> = emptyList(),
    val casualDefeatCommands: List<String> = emptyList(),
    // Per-format overrides keyed by BattleFormat name (SINGLES, RANDOM_DOUBLES, ...).
    val perFormat: Map<String, FormatRewardCommands> = emptyMap()
) {
    private val formatOverrides: Map<String, FormatRewardCommands> by lazy {
        perFormat.mapKeys { it.key.uppercase() }
    }

    fun victoryFor(format: BattleFormat, isRanked: Boolean): List<String> {
        val override = formatOverrides[format.name]
        return if (isRanked) override?.victoryCommands ?: victoryCommands
        else override?.casualVictoryCommands ?: casualVictoryCommands
    }

    fun defeatFor(format: BattleFormat, isRanked: Boolean): List<String> {
        val override = formatOverrides[format.name]
        return if (isRanked) override?.defeatCommands ?: defeatCommands
        else override?.casualDefeatCommands ?: casualDefeatCommands
    }
}

// A null list means "no override" — the generic command list is used for that slot.
@Serializable
data class FormatRewardCommands(
    val victoryCommands: List<String>? = null,
    val defeatCommands: List<String>? = null,
    val casualVictoryCommands: List<String>? = null,
    val casualDefeatCommands: List<String>? = null
)

@Serializable
data class BattleGuiConfig(
    val statsRefreshCooldownMs: Long = 5000,
    val leaderboardPageSize: Int = 25,
    val blacklistPageSize: Int = 45,
    val battleTimerNormalIntervalSeconds: Int = 5,
    val battleTimerCriticalIntervalSeconds: Int = 1,
    val queueActionBarIntervalSeconds: Int = 1,
    val queueCountUseGlobal: Boolean = true,
    val detailedTooltips: Boolean = true,
    val showOpponentDetails: Boolean = false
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
