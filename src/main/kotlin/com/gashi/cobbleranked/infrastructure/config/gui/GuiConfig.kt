package com.gashi.cobbleranked.infrastructure.config.gui

/**
 * GUI configuration data classes.
 * Slot numbers in config files are 1-indexed (user-friendly: 1-54 for 6-row chest).
 * GuiConfigLoader converts them to 0-indexed internally.
 */

// ============================================================
// Common Components
// ============================================================

data class GuiButtonConfig(
    val enabled: Boolean = true,
    val slot: Int = 0,
    val material: String = "PAPER",
    val displayname: String = "",
    val lore: List<String> = emptyList(),
    val customModelData: Int? = null
)

data class FillConfig(
    val enabled: Boolean = false,
    val material: String = "BLACK_STAINED_GLASS_PANE",
    val displayname: String = " "
)

data class BorderConfig(
    val enabled: Boolean = true,
    val material: String = "GRAY_STAINED_GLASS_PANE",
    val displayname: String = " ",
    val customModelData: Int? = null
)

// ============================================================
// RankedGui Config
// ============================================================

data class RankedGuiConfig(
    val title: String = "ranked_gui_title",
    val rows: Int = 6,
    val playerInfoSlot: Int = 4,
    val playerInfoDisplay: GuiButtonConfig = GuiButtonConfig(slot = 4, material = "PLAYER_HEAD", displayname = "player_info_title"),
    val formatSlots: List<Int> = listOf(20, 22, 24),
    val formatButtons: FormatButtonsConfig = FormatButtonsConfig(),
    val buttons: RankedButtonsConfig = RankedButtonsConfig(),
    val blacklistSlot: Int = 37,
    val leaderboardSlot: Int = 40,
    val rewardsSlot: Int = 43,
    val border: BorderConfig = BorderConfig(),
    val fill: FillConfig = FillConfig()
) {
    companion object {
        fun default() = RankedGuiConfig()
    }
}

data class FormatButtonsConfig(
    val singles: GuiButtonConfig = GuiButtonConfig(
        slot = 20,
        material = "minecraft:iron_sword",
        displayname = "ranked_gui_format_title"
    ),
    val doubles: GuiButtonConfig = GuiButtonConfig(
        slot = 22,
        material = "minecraft:diamond_sword",
        displayname = "ranked_gui_format_title"
    ),
    val triples: GuiButtonConfig = GuiButtonConfig(
        slot = 24,
        material = "minecraft:netherite_sword",
        displayname = "ranked_gui_format_title"
    )
)

data class RankedButtonsConfig(
    val blacklist: GuiButtonConfig = GuiButtonConfig(slot = 37, material = "BARRIER", displayname = "ranked_gui_blacklist_button"),
    val leaderboard: GuiButtonConfig = GuiButtonConfig(slot = 39, material = "DIAMOND", displayname = "ranked_gui_leaderboard_button"),
    /**
     * Direct entry to the reward catalog (RewardGui: season top rewards + milestones).
     * Previously this view was only reachable from inside the pending-rewards mailbox, which
     * buried it two clicks deep — players never found it.
     */
    val progression: GuiButtonConfig = GuiButtonConfig(slot = 41, material = "minecraft:experience_bottle", displayname = "ranked_gui_progression_button"),
    val rewards: GuiButtonConfig = GuiButtonConfig(slot = 43, material = "CHEST", displayname = "ranked_gui_rewards_button"),
    /** Cosmetic battle-effect shop (SCC). Disabled automatically when cosmetics are off. */
    val cosmetics: GuiButtonConfig = GuiButtonConfig(slot = 13, material = "minecraft:blaze_powder", displayname = "ranked_gui_cosmetics_button")
)

// ============================================================
// LeaderboardGui Config
// ============================================================

data class LeaderboardGuiConfig(
    val title: String = "leaderboard_title",
    val rows: Int = 6,
    val pyramidSlots: PyramidSlotsConfig = PyramidSlotsConfig(),
    val buttons: LeaderboardButtonsConfig = LeaderboardButtonsConfig(),
    val playerHeadDisplay: GuiButtonConfig = GuiButtonConfig(material = "PLAYER_HEAD"),
    val playerRankDisplay: GuiButtonConfig = GuiButtonConfig(slot = 46, material = "PLAYER_HEAD", displayname = "leaderboard_your_rank"),
    val unrankedDisplay: GuiButtonConfig = GuiButtonConfig(material = "LIGHT_GRAY_STAINED_GLASS_PANE", displayname = "leaderboard_your_rank"),
    val emptySlot: GuiButtonConfig = GuiButtonConfig(material = "LIGHT_GRAY_STAINED_GLASS_PANE", displayname = " "),
    val disabledSlot: GuiButtonConfig = GuiButtonConfig(material = "GRAY_STAINED_GLASS_PANE", displayname = " "),
    val border: BorderConfig = BorderConfig(),
    val fill: FillConfig = FillConfig()
) {
    companion object {
        fun default() = LeaderboardGuiConfig()
    }
}

data class PyramidSlotsConfig(
    val rank1: List<Int> = listOf(13),
    val rank2To4: List<Int> = listOf(21, 22, 23),
    val rank5To9: List<Int> = listOf(29, 30, 31, 32, 33),
    val rank10To16: List<Int> = listOf(37, 38, 39, 40, 41, 42, 43)
) {
    fun getAllSlots(): List<Int> = rank1 + rank2To4 + rank5To9 + rank10To16

    fun getSlotForRank(rank: Int): Int? {
        return when (rank) {
            1 -> rank1.getOrNull(0)
            in 2..4 -> rank2To4.getOrNull(rank - 2)
            in 5..9 -> rank5To9.getOrNull(rank - 5)
            in 10..16 -> rank10To16.getOrNull(rank - 10)
            else -> null
        }
    }
}

data class LeaderboardButtonsConfig(
    val back: GuiButtonConfig = GuiButtonConfig(slot = 45, material = "BARRIER", displayname = "gui_back_button"),
    val playerRank: GuiButtonConfig = GuiButtonConfig(slot = 46, material = "PLAYER_HEAD", displayname = "leaderboard_your_rank"),
    val formatToggle: GuiButtonConfig = GuiButtonConfig(slot = 49, material = "COMPASS", displayname = "leaderboard_format_toggle")
)

// ============================================================
// BlacklistGui Config
// ============================================================

data class BlacklistGuiConfig(
    val title: String = "blacklist_gui_title",
    val rows: Int = 6,
    val contentSlots: List<Int> = listOf(
        10, 11, 12, 13, 14, 15, 16,
        19, 20, 21, 22, 23, 24, 25,
        28, 29, 30, 31, 32, 33, 34
    ),
    val buttons: BlacklistButtonsConfig = BlacklistButtonsConfig(),
    val categoryIcons: CategoryIconsConfig = CategoryIconsConfig(),
    val specialItems: BlacklistSpecialItemsConfig = BlacklistSpecialItemsConfig(),
    val border: BorderConfig = BorderConfig(),
    val fill: FillConfig = FillConfig()
) {
    companion object {
        fun default() = BlacklistGuiConfig()
    }
}

data class BlacklistButtonsConfig(
    val categorySelector: GuiButtonConfig = GuiButtonConfig(slot = 47, material = "ENDER_EYE", displayname = "blacklist_category_selector"),
    val prevPage: GuiButtonConfig = GuiButtonConfig(slot = 48, material = "ARROW", displayname = "gui_prev_page"),
    val formatToggle: GuiButtonConfig = GuiButtonConfig(slot = 49, material = "COMPASS", displayname = "blacklist_format_toggle"),
    val nextPage: GuiButtonConfig = GuiButtonConfig(slot = 50, material = "ARROW", displayname = "gui_next_page"),
    val sort: GuiButtonConfig = GuiButtonConfig(slot = 51, material = "HOPPER", displayname = "blacklist_sort"),
    val back: GuiButtonConfig = GuiButtonConfig(slot = 45, material = "BARRIER", displayname = "gui_back_button")
)

// ============================================================
// RewardGui Config
// ============================================================

data class RewardGuiConfig(
    val title: String = "reward_gui_title",
    val rows: Int = 6,
    val seasonHeaderSlot: Int = 4,
    val seasonSlots: List<Int> = listOf(10, 11, 12, 13, 14, 15, 16),
    val seasonHeaderDisplay: GuiButtonConfig = GuiButtonConfig(material = "NETHER_STAR", displayname = "reward_gui_header_title"),
    val rankHeaderSlot: Int = 18,
    val rankSlots: List<Int> = listOf(19, 20, 21, 22, 24, 25),
    val rankHeaderDisplay: GuiButtonConfig = GuiButtonConfig(material = "NETHER_STAR", displayname = "reward_gui_rank_header"),
    val milestoneHeaderSlot: Int = 22,
    val milestoneSlots: List<Int> = listOf(28, 29, 30, 31, 32, 33, 34, 37, 38, 39, 40, 41, 42, 43),
    val milestoneHeaderDisplay: GuiButtonConfig = GuiButtonConfig(material = "NETHER_STAR", displayname = "reward_gui_header_title"),
    val buttons: RewardButtonsConfig = RewardButtonsConfig(),
    val border: BorderConfig = BorderConfig(),
    val fill: FillConfig = FillConfig()
) {
    companion object {
        fun default() = RewardGuiConfig()
    }
}

data class RewardButtonsConfig(
    val back: GuiButtonConfig = GuiButtonConfig(slot = 45, material = "BARRIER", displayname = "gui_back_button"),
    val formatToggle: GuiButtonConfig = GuiButtonConfig(slot = 49, material = "COMPASS", displayname = "reward_format_toggle"),
    val rankRewards: GuiButtonConfig = GuiButtonConfig(slot = 53, material = "GOLD_INGOT", displayname = "reward_gui_rank_rewards_button")
)

// ============================================================
// CasualGui Config
// ============================================================

data class CasualFormatButtonsConfig(
    val singles: CasualFormatButtonConfig = CasualFormatButtonConfig(material = "WOODEN_SWORD"),
    val doubles: CasualFormatButtonConfig = CasualFormatButtonConfig(material = "STONE_SWORD"),
    val triples: CasualFormatButtonConfig = CasualFormatButtonConfig(material = "IRON_SWORD"),
    val inQueue: CasualFormatButtonConfig = CasualFormatButtonConfig(material = "DIAMOND_SWORD"),
    val inOtherQueue: CasualFormatButtonConfig = CasualFormatButtonConfig(material = "BARRIER")
)

data class CasualFormatButtonConfig(
    val material: String = "WOODEN_SWORD",
    val displayname: String? = null,
    val lore: List<String> = emptyList(),
    val customModelData: Int? = null
)

data class CategoryIconsConfig(
    val pokemon: GuiButtonConfig = GuiButtonConfig(material = "ENDER_EYE", displayname = "blacklist_category_pokemon"),
    val moves: GuiButtonConfig = GuiButtonConfig(material = "BOOK", displayname = "blacklist_category_moves"),
    val heldItems: GuiButtonConfig = GuiButtonConfig(material = "CHEST", displayname = "blacklist_category_held_items"),
    val abilities: GuiButtonConfig = GuiButtonConfig(material = "ENCHANTED_BOOK", displayname = "blacklist_category_abilities"),
    val consumables: GuiButtonConfig = GuiButtonConfig(material = "POTION", displayname = "blacklist_category_consumables")
)

data class BlacklistSpecialItemsConfig(
    val labelLimit: GuiButtonConfig = GuiButtonConfig(material = "YELLOW_STAINED_GLASS_PANE"),
    val bannedLabel: GuiButtonConfig = GuiButtonConfig(material = "BARRIER"),
    val bannedPokemonNotFound: GuiButtonConfig = GuiButtonConfig(material = "BARRIER"),
    val consumablesAllBlocked: GuiButtonConfig = GuiButtonConfig(material = "BARRIER"),
    val consumablesNoRestrictions: GuiButtonConfig = GuiButtonConfig(material = "LIME_CONCRETE"),
    val tagItem: GuiButtonConfig = GuiButtonConfig(material = "NAME_TAG"),
    val paperItem: GuiButtonConfig = GuiButtonConfig(material = "PAPER")
)

data class CasualGuiConfig(
    val title: String = "casual_gui_title",
    val rows: Int = 6,
    val playerInfoSlot: Int = 4,
    val formatSlots: List<Int> = listOf(20, 22, 24),
    val formatButtons: CasualFormatButtonsConfig = CasualFormatButtonsConfig(),
    val missions: GuiButtonConfig = GuiButtonConfig(slot = 40, material = "BOOK", displayname = "gui_missions_button"),
    val missionsSlot: Int = 40,
    val border: BorderConfig = BorderConfig(),
    val fill: FillConfig = FillConfig()
) {
    companion object {
        fun default() = CasualGuiConfig()
    }
}

// ============================================================
// ReadyGui Config
// ============================================================

data class ReadyButtonConfig(
    val notReadyMaterial: String = "RED_CONCRETE",
    val notReadyDisplayname: String = "match_ready_click_ready",
    val notReadyEnchantGlint: Boolean = false,
    val notReadyCustomModelData: Int? = null,
    val readyMaterial: String = "LIME_CONCRETE",
    val readyDisplayname: String = "match_ready_waiting_opponent",
    val readyEnchantGlint: Boolean = true,
    val readyCustomModelData: Int? = null
)

data class TimerDisplayConfig(
    val activeMaterial: String = "LIME_STAINED_GLASS_PANE",
    val activeDisplayname: String = " ",
    val activeEnchantGlint: Boolean = false,
    val activeCustomModelData: Int? = null,
    val expiredMaterial: String = "GRAY_STAINED_GLASS_PANE",
    val expiredDisplayname: String = " ",
    val expiredEnchantGlint: Boolean = false,
    val expiredCustomModelData: Int? = null
)

data class ReadyGuiConfig(
    val title: String = "match_ready_title",
    val rows: Int = 6,
    val timerSlots: List<Int> = listOf(46, 37, 28, 19, 10, 1, 2, 3, 4, 5, 6, 7, 16, 25, 34, 43, 52),
    val readyButtonSlot: Int = 31,
    val readyButton: ReadyButtonConfig = ReadyButtonConfig(),
    val timer: TimerDisplayConfig = TimerDisplayConfig(),
    val border: BorderConfig = BorderConfig(),
    val fill: FillConfig = FillConfig()
) {
    companion object {
        fun default() = ReadyGuiConfig()
    }
}

// ============================================================
// MissionsGui Config
// ============================================================

data class MissionStatusConfig(
    val pending: GuiButtonConfig = GuiButtonConfig(material = "PAPER", displayname = "missions_status_pending"),
    val completed: GuiButtonConfig = GuiButtonConfig(material = "EMERALD", displayname = "missions_status_completed"),
    val claimed: GuiButtonConfig = GuiButtonConfig(material = "LIME_DYE", displayname = "missions_status_claimed")
)

data class MissionsButtonsConfig(
    val back: GuiButtonConfig = GuiButtonConfig(slot = 49, material = "ARROW", displayname = "missions_back_button"),
    val info: GuiButtonConfig = GuiButtonConfig(slot = 53, material = "BOOK", displayname = "missions_info_title"),
    val disabled: GuiButtonConfig = GuiButtonConfig(material = "BARRIER", displayname = "missions_disabled_title")
)

data class MissionsGuiConfig(
    val title: String = "missions_gui_title",
    val rows: Int = 6,
    val dailyHeaderSlot: Int = 4,
    val dailyHeader: GuiButtonConfig = GuiButtonConfig(slot = 4, material = "SUNFLOWER", displayname = "missions_daily_header"),
    val dailyMissionSlots: List<Int> = listOf(10, 11, 12, 13, 14, 15, 16),
    val weeklyHeaderSlot: Int = 22,
    val weeklyHeader: GuiButtonConfig = GuiButtonConfig(slot = 22, material = "NETHER_STAR", displayname = "missions_weekly_header"),
    val weeklyMissionSlots: List<Int> = listOf(28, 29, 30, 31, 32, 33, 34, 37, 38, 39, 40, 41, 42, 43),
    val missionStatus: MissionStatusConfig = MissionStatusConfig(),
    val buttons: MissionsButtonsConfig = MissionsButtonsConfig(),
    val border: BorderConfig = BorderConfig(),
    val fill: FillConfig = FillConfig()
) {
    companion object {
        fun default() = MissionsGuiConfig()
    }
}

// ============================================================
// RankRewardGui Config
// ============================================================

data class RankRewardButtonsConfig(
    val back: GuiButtonConfig = GuiButtonConfig(slot = 49, material = "ARROW", displayname = "gui_back_button"),
    val formatToggle: GuiButtonConfig = GuiButtonConfig(slot = 53, material = "COMPASS", displayname = "rank_reward_format_toggle")
)

data class RankRewardGuiConfig(
    val title: String = "rank_reward_gui_title",
    val rows: Int = 6,
    // Centered 5-wide x 4-row grid (rows 2-5, cols 2-6) = 20 slots for the full tier ladder.
    // 0-indexed. Tiers beyond 20 paginate is not needed; this fits the largest configured ladder.
    val rewardSlots: List<Int> = listOf(
        11, 12, 13, 14, 15,
        20, 21, 22, 23, 24,
        29, 30, 31, 32, 33,
        38, 39, 40, 41, 42
    ),
    val buttons: RankRewardButtonsConfig = RankRewardButtonsConfig(),
    val border: BorderConfig = BorderConfig(),
    val fill: FillConfig = FillConfig()
) {
    companion object {
        fun default() = RankRewardGuiConfig()
    }
}

// ============================================================
// TeamSelectionGui Config
// ============================================================

data class TimerThresholdConfig(
    val percentRemaining: Int,
    val material: String
)

data class TeamSelectionButtonsConfig(
    val playerHead: GuiButtonConfig = GuiButtonConfig(slot = 11, material = "PLAYER_HEAD", displayname = "team_selection_your_pokemon"),
    val opponentHead: GuiButtonConfig = GuiButtonConfig(slot = 15, material = "PLAYER_HEAD", displayname = "team_selection_opponent_pokemon"),
    val info: GuiButtonConfig = GuiButtonConfig(slot = 13, material = "PAPER", displayname = "team_selection_info_title"),
    val confirm: GuiButtonConfig = GuiButtonConfig(slot = 31, material = "LIME_CONCRETE", displayname = "team_selection_confirm")
)

data class ReadyDisplayConfig(
    val readyMaterial: String = "LIME_STAINED_GLASS_PANE",
    val canConfirmMaterial: String = "LIME_CONCRETE",
    val notReadyMaterial: String = "RED_CONCRETE"
)

data class TeamSelectionTimerConfig(
    val expiredMaterial: String = "GRAY_STAINED_GLASS_PANE",
    val activeThresholds: List<TimerThresholdConfig> = listOf(
        TimerThresholdConfig(20, "RED_STAINED_GLASS_PANE"),
        TimerThresholdConfig(35, "ORANGE_STAINED_GLASS_PANE"),
        TimerThresholdConfig(50, "YELLOW_STAINED_GLASS_PANE"),
        TimerThresholdConfig(100, "LIME_STAINED_GLASS_PANE")
    )
)

data class TeamSelectionGuiConfig(
    val title: String = "team_selection_title",
    val rows: Int = 6,
    val timerSlots: List<Int> = listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 45, 46, 47, 48, 49, 50, 51, 52, 53),
    val playerSlots: List<Int> = listOf(19, 20, 28, 29, 37, 38),
    val opponentSlots: List<Int> = listOf(24, 25, 33, 34, 42, 43),
    val buttons: TeamSelectionButtonsConfig = TeamSelectionButtonsConfig(),
    val timer: TeamSelectionTimerConfig = TeamSelectionTimerConfig(),
    val readyDisplay: ReadyDisplayConfig = ReadyDisplayConfig(),
    val border: BorderConfig = BorderConfig(),
    val fill: FillConfig = FillConfig()
) {
    companion object {
        fun default() = TeamSelectionGuiConfig()
    }
}

// ============================================================
// LeadSelectionGui Config
// ============================================================

data class LeadSelectionButtonsConfig(
    val ready: GuiButtonConfig = GuiButtonConfig(slot = 40, material = "LIME_CONCRETE", displayname = "lead_selection_confirm_button"),
    val info: GuiButtonConfig = GuiButtonConfig(slot = 13, material = "PAPER", displayname = "lead_selection_info_title")
)

data class LeadReadyStateConfig(
    val readyMaterial: String = "LIME_CONCRETE",
    val readyEnchantGlint: Boolean = true,
    val canConfirmMaterial: String = "GREEN_CONCRETE",
    val needMoreMaterial: String = "GRAY_CONCRETE"
)

data class LeadSelectionTimerConfig(
    val expiredMaterial: String = "GRAY_STAINED_GLASS_PANE",
    val activeThresholds: List<TimerThresholdConfig> = listOf(
        TimerThresholdConfig(20, "RED_STAINED_GLASS_PANE"),
        TimerThresholdConfig(35, "ORANGE_STAINED_GLASS_PANE"),
        TimerThresholdConfig(50, "YELLOW_STAINED_GLASS_PANE"),
        TimerThresholdConfig(100, "LIME_STAINED_GLASS_PANE")
    )
)

data class LeadSelectionGuiConfig(
    val title: String = "lead_selection_title",
    val rows: Int = 6,
    val timerSlots: List<Int> = listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 45, 46, 47, 48, 49, 50, 51, 52, 53),
    val pokemonSlotPresets: Map<Int, List<Int>> = mapOf(
        1 to listOf(22),
        2 to listOf(21, 23),
        3 to listOf(21, 22, 23),
        4 to listOf(21, 23, 30, 32),
        5 to listOf(20, 22, 24, 30, 32),
        6 to listOf(21, 22, 23, 30, 31, 32)
    ),
    val buttons: LeadSelectionButtonsConfig = LeadSelectionButtonsConfig(),
    val timer: LeadSelectionTimerConfig = LeadSelectionTimerConfig(),
    val readyStates: LeadReadyStateConfig = LeadReadyStateConfig(),
    val border: BorderConfig = BorderConfig(),
    val fill: FillConfig = FillConfig()
) {
    companion object {
        fun default() = LeadSelectionGuiConfig()
    }

    fun getPokemonSlots(teamSize: Int): List<Int> =
        pokemonSlotPresets[teamSize] ?: pokemonSlotPresets[6] ?: listOf(21, 22, 23, 30, 31, 32)
}
