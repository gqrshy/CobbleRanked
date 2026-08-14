package com.gashi.cobbleranked.infrastructure.config.gui

import blue.endless.jankson.Jankson
import blue.endless.jankson.JsonArray
import blue.endless.jankson.JsonNull
import blue.endless.jankson.JsonObject
import blue.endless.jankson.JsonPrimitive
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import com.charleskorn.kaml.YamlTaggedNode
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object GuiConfigLoader {
    private val logger = LoggerFactory.getLogger(GuiConfigLoader::class.java)
    private val jankson = Jankson.builder().build()
    private val yaml = Yaml(configuration = YamlConfiguration(strictMode = false, encodeDefaults = false))
    private val configDir = File("config/cobbleranked/gui")

    private var rankedGuiConfig: RankedGuiConfig? = null
    private var leaderboardGuiConfig: LeaderboardGuiConfig? = null
    private var blacklistGuiConfig: BlacklistGuiConfig? = null
    private var rewardGuiConfig: RewardGuiConfig? = null
    private var rankRewardGuiConfig: RankRewardGuiConfig? = null
    private var casualGuiConfig: CasualGuiConfig? = null
    private var readyGuiConfig: ReadyGuiConfig? = null
    private var missionsGuiConfig: MissionsGuiConfig? = null
    private var teamSelectionGuiConfig: TeamSelectionGuiConfig? = null
    private var leadSelectionGuiConfig: LeadSelectionGuiConfig? = null

    init {
        ensureConfigDir()
    }

    private fun ensureConfigDir() {
        if (!configDir.exists()) {
            configDir.mkdirs()
            logger.info("Created GUI config directory: ${configDir.absolutePath}")
        }
    }

    fun getRankedGuiConfig(): RankedGuiConfig {
        return rankedGuiConfig ?: loadRankedGuiConfig().also { rankedGuiConfig = it }
    }

    fun getLeaderboardGuiConfig(): LeaderboardGuiConfig {
        return leaderboardGuiConfig ?: loadLeaderboardGuiConfig().also { leaderboardGuiConfig = it }
    }

    fun getBlacklistGuiConfig(): BlacklistGuiConfig {
        return blacklistGuiConfig ?: loadBlacklistGuiConfig().also { blacklistGuiConfig = it }
    }

    fun getRewardGuiConfig(): RewardGuiConfig {
        return rewardGuiConfig ?: loadRewardGuiConfig().also { rewardGuiConfig = it }
    }

    fun getCasualGuiConfig(): CasualGuiConfig {
        return casualGuiConfig ?: loadCasualGuiConfig().also { casualGuiConfig = it }
    }

    fun getRankRewardGuiConfig(): RankRewardGuiConfig {
        return rankRewardGuiConfig ?: loadRankRewardGuiConfig().also { rankRewardGuiConfig = it }
    }

    fun getReadyGuiConfig(): ReadyGuiConfig {
        return readyGuiConfig ?: loadReadyGuiConfig().also { readyGuiConfig = it }
    }

    fun getMissionsGuiConfig(): MissionsGuiConfig {
        return missionsGuiConfig ?: loadMissionsGuiConfig().also { missionsGuiConfig = it }
    }

    fun getTeamSelectionGuiConfig(): TeamSelectionGuiConfig {
        return teamSelectionGuiConfig ?: loadTeamSelectionGuiConfig().also { teamSelectionGuiConfig = it }
    }

    fun getLeadSelectionGuiConfig(): LeadSelectionGuiConfig {
        return leadSelectionGuiConfig ?: loadLeadSelectionGuiConfig().also { leadSelectionGuiConfig = it }
    }

    fun reloadAll() {
        logger.info("Reloading all GUI configurations...")
        rankedGuiConfig = null
        leaderboardGuiConfig = null
        blacklistGuiConfig = null
        rewardGuiConfig = null
        rankRewardGuiConfig = null
        casualGuiConfig = null
        readyGuiConfig = null
        missionsGuiConfig = null
        teamSelectionGuiConfig = null
        leadSelectionGuiConfig = null
    }

    fun extractAllConfigs() {
        logger.info("Extracting default GUI configurations...")
        ensureConfigFile("ranked_gui.yaml")
        ensureConfigFile("leaderboard_gui.yaml")
        ensureConfigFile("blacklist_gui.yaml")
        ensureConfigFile("reward_gui.yaml")
        ensureConfigFile("rank_reward_gui.yaml")
        ensureConfigFile("casual_gui.yaml")
        ensureConfigFile("ready_gui.yaml")
        ensureConfigFile("missions_gui.yaml")
        ensureConfigFile("team_selection_gui.yaml")
        ensureConfigFile("lead_selection_gui.yaml")
        logger.info("GUI configuration extraction complete")
    }

    private fun loadRankedGuiConfig(): RankedGuiConfig {
        val file = ensureConfigFile("ranked_gui.yaml")
        return try {
            val json = loadYamlAsJson(file)
            parseRankedGuiConfig(json)
        } catch (e: Exception) {
            logger.error("Failed to load ranked_gui.yaml: ${e.message}")
            RankedGuiConfig.default()
        }
    }

    private fun loadLeaderboardGuiConfig(): LeaderboardGuiConfig {
        val file = ensureConfigFile("leaderboard_gui.yaml")
        return try {
            val json = loadYamlAsJson(file)
            parseLeaderboardGuiConfig(json)
        } catch (e: Exception) {
            logger.error("Failed to load leaderboard_gui.yaml: ${e.message}")
            LeaderboardGuiConfig.default()
        }
    }

    private fun loadBlacklistGuiConfig(): BlacklistGuiConfig {
        val file = ensureConfigFile("blacklist_gui.yaml")
        return try {
            val json = loadYamlAsJson(file)
            parseBlacklistGuiConfig(json)
        } catch (e: Exception) {
            logger.error("Failed to load blacklist_gui.yaml: ${e.message}")
            BlacklistGuiConfig.default()
        }
    }

    private fun loadRewardGuiConfig(): RewardGuiConfig {
        val file = ensureConfigFile("reward_gui.yaml")
        return try {
            val json = loadYamlAsJson(file)
            parseRewardGuiConfig(json)
        } catch (e: Exception) {
            logger.error("Failed to load reward_gui.yaml: ${e.message}")
            RewardGuiConfig.default()
        }
    }

    private fun loadCasualGuiConfig(): CasualGuiConfig {
        val file = ensureConfigFile("casual_gui.yaml")
        return try {
            val json = loadYamlAsJson(file)
            parseCasualGuiConfig(json)
        } catch (e: Exception) {
            logger.error("Failed to load casual_gui.yaml: ${e.message}")
            CasualGuiConfig.default()
        }
    }

    private fun loadReadyGuiConfig(): ReadyGuiConfig {
        val file = ensureConfigFile("ready_gui.yaml")
        return try {
            val json = loadYamlAsJson(file)
            parseReadyGuiConfig(json)
        } catch (e: Exception) {
            logger.error("Failed to load ready_gui.yaml: ${e.message}")
            ReadyGuiConfig.default()
        }
    }

    private fun loadMissionsGuiConfig(): MissionsGuiConfig {
        val file = ensureConfigFile("missions_gui.yaml")
        return try {
            val json = loadYamlAsJson(file)
            parseMissionsGuiConfig(json)
        } catch (e: Exception) {
            logger.error("Failed to load missions_gui.yaml: ${e.message}")
            MissionsGuiConfig.default()
        }
    }

    private fun loadRankRewardGuiConfig(): RankRewardGuiConfig {
        val file = ensureConfigFile("rank_reward_gui.yaml")
        return try {
            val json = loadYamlAsJson(file)
            parseRankRewardGuiConfig(json)
        } catch (e: Exception) {
            logger.error("Failed to load rank_reward_gui.yaml: ${e.message}")
            RankRewardGuiConfig.default()
        }
    }

    private fun loadTeamSelectionGuiConfig(): TeamSelectionGuiConfig {
        val file = ensureConfigFile("team_selection_gui.yaml")
        return try {
            val json = loadYamlAsJson(file)
            parseTeamSelectionGuiConfig(json)
        } catch (e: Exception) {
            logger.error("Failed to load team_selection_gui.yaml: ${e.message}")
            TeamSelectionGuiConfig.default()
        }
    }

    private fun loadLeadSelectionGuiConfig(): LeadSelectionGuiConfig {
        val file = ensureConfigFile("lead_selection_gui.yaml")
        return try {
            val json = loadYamlAsJson(file)
            parseLeadSelectionGuiConfig(json)
        } catch (e: Exception) {
            logger.error("Failed to load lead_selection_gui.yaml: ${e.message}")
            LeadSelectionGuiConfig.default()
        }
    }

    private fun ensureConfigFile(fileName: String): File {
        val file = File(configDir, fileName)
        if (!file.exists()) {
            copyDefaultConfig(fileName, file)
        }
        return file
    }

    private fun copyDefaultConfig(fileName: String, target: File) {
        try {
            val resourcePath = "/assets/cobbleranked/gui/$fileName"
            val inputStream = GuiConfigLoader::class.java.getResourceAsStream(resourcePath)
            if (inputStream != null) {
                Files.copy(inputStream, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                logger.info("Created default config: $fileName")
            } else {
                logger.warn("Default config not found in resources: $fileName")
                target.createNewFile()
            }
        } catch (e: Exception) {
            logger.error("Failed to copy default config $fileName: ${e.message}")
        }
    }

    private fun loadYamlAsJson(file: File): JsonObject {
        val node = yaml.parseToYamlNode(file.readText())
        return yamlNodeToJankson(node) as? JsonObject ?: JsonObject()
    }

    private fun yamlNodeToJankson(node: YamlNode): blue.endless.jankson.JsonElement = when (node) {
        is YamlMap -> JsonObject().apply {
            node.entries.forEach { (key, value) -> put(key.content, yamlNodeToJankson(value)) }
        }
        is YamlList -> JsonArray().apply {
            node.items.forEach { add(yamlNodeToJankson(it)) }
        }
        is YamlScalar -> {
            val content = node.content
            when {
                content.equals("true", ignoreCase = true) -> JsonPrimitive(true)
                content.equals("false", ignoreCase = true) -> JsonPrimitive(false)
                content.toLongOrNull() != null -> JsonPrimitive(content.toLong())
                content.toDoubleOrNull() != null -> JsonPrimitive(content.toDouble())
                else -> JsonPrimitive(content)
            }
        }
        is YamlNull -> JsonNull.INSTANCE
        is YamlTaggedNode -> yamlNodeToJankson(node.innerNode)
    }

    private fun parseRankedGuiConfig(json: JsonObject): RankedGuiConfig {
        val buttonsJson = json.getObject("buttons")
        return RankedGuiConfig(
            title = json.getString("title") ?: "ranked_gui_title",
            rows = json.getInt("rows") ?: 6,
            playerInfoSlot = (json.getInt("player_info_slot") ?: 5) - 1,
            playerInfoDisplay = parseButton(json.getObject("player_info_display"),
                GuiButtonConfig(slot = 4, material = "PLAYER_HEAD", displayname = "player_info_title")),
            formatSlots = json.getIntArray("format_slots")?.map { it - 1 } ?: listOf(20, 22, 24),
            formatButtons = parseFormatButtonsConfig(json.getObject("format_buttons")),
            buttons = RankedButtonsConfig(
                blacklist = parseButton(buttonsJson?.getObject("blacklist"),
                    GuiButtonConfig(slot = 37, material = "BARRIER", displayname = "ranked_gui_blacklist_button")),
                leaderboard = parseButton(buttonsJson?.getObject("leaderboard"),
                    GuiButtonConfig(slot = 40, material = "cobblemon:kings_rock", displayname = "ranked_gui_leaderboard_button")),
                rewards = parseButton(buttonsJson?.getObject("rewards"),
                    GuiButtonConfig(slot = 43, material = "CHEST", displayname = "ranked_gui_rewards_button"))
            ),
            border = parseBorderConfig(json.getObject("border")),
            fill = parseFillConfig(json.getObject("fill"))
        )
    }

    private fun parseFormatButtonsConfig(json: JsonObject?): FormatButtonsConfig {
        if (json == null) return FormatButtonsConfig()
        return FormatButtonsConfig(
            singles = parseButton(json.getObject("singles"),
                GuiButtonConfig(slot = 20, material = "minecraft:iron_sword", displayname = "ranked_gui_format_title")),
            doubles = parseButton(json.getObject("doubles"),
                GuiButtonConfig(slot = 22, material = "minecraft:diamond_sword", displayname = "ranked_gui_format_title")),
            triples = parseButton(json.getObject("triples"),
                GuiButtonConfig(slot = 24, material = "minecraft:netherite_sword", displayname = "ranked_gui_format_title")),
            randomSingles = parseButton(json.getObject("random_singles"),
                GuiButtonConfig(slot = 30, material = "cobblemon:verdant_ball", displayname = "ranked_gui_format_title")),
            randomDoubles = parseButton(json.getObject("random_doubles"),
                GuiButtonConfig(slot = 32, material = "cobblemon:azure_ball", displayname = "ranked_gui_format_title")),
            randomTriples = parseButton(json.getObject("random_triples"),
                GuiButtonConfig(slot = 34, material = "cobblemon:premier_ball", displayname = "ranked_gui_format_title"))
        )
    }

    private fun parseLeaderboardGuiConfig(json: JsonObject): LeaderboardGuiConfig {
        val buttonsJson = json.getObject("buttons")
        return LeaderboardGuiConfig(
            title = json.getString("title") ?: "leaderboard_title",
            rows = json.getInt("rows") ?: 6,
            pyramidSlots = parsePyramidSlots(json.getObject("pyramid_slots")),
            buttons = LeaderboardButtonsConfig(
                back = parseButton(buttonsJson?.getObject("back"),
                    GuiButtonConfig(slot = 45, material = "ARROW", displayname = "gui_back_button")),
                playerRank = parseButton(buttonsJson?.getObject("player_rank"),
                    GuiButtonConfig(slot = 46, material = "PLAYER_HEAD", displayname = "leaderboard_your_rank")),
                formatToggle = parseButton(buttonsJson?.getObject("format_toggle"),
                    GuiButtonConfig(slot = 49, material = "COMPASS", displayname = "leaderboard_format_toggle"))
            ),
            playerHeadDisplay = parseButton(json.getObject("player_head_display"),
                GuiButtonConfig(material = "PLAYER_HEAD")),
            playerRankDisplay = parseButton(json.getObject("player_rank_display"),
                GuiButtonConfig(slot = 46, material = "PLAYER_HEAD", displayname = "leaderboard_your_rank")),
            unrankedDisplay = parseButton(json.getObject("unranked_display"),
                GuiButtonConfig(material = "LIGHT_GRAY_STAINED_GLASS_PANE", displayname = "leaderboard_your_rank")),
            emptySlot = parseButton(json.getObject("empty_slot"),
                GuiButtonConfig(material = "LIGHT_GRAY_STAINED_GLASS_PANE", displayname = " ")),
            disabledSlot = parseButton(json.getObject("disabled_slot"),
                GuiButtonConfig(material = "GRAY_STAINED_GLASS_PANE", displayname = " ")),
            border = parseBorderConfig(json.getObject("border")),
            fill = parseFillConfig(json.getObject("fill"))
        )
    }

    private fun parseBlacklistGuiConfig(json: JsonObject): BlacklistGuiConfig {
        val buttonsJson = json.getObject("buttons")
        return BlacklistGuiConfig(
            title = json.getString("title") ?: "blacklist_gui_title",
            rows = json.getInt("rows") ?: 6,
            contentSlots = json.getIntArray("content_slots")?.map { it - 1 } ?: listOf(
                10, 11, 12, 13, 14, 15, 16,
                19, 20, 21, 22, 23, 24, 25,
                28, 29, 30, 31, 32, 33, 34
            ),
            buttons = BlacklistButtonsConfig(
                categorySelector = parseButton(buttonsJson?.getObject("category_selector"),
                    GuiButtonConfig(slot = 47, material = "ENDER_EYE", displayname = "blacklist_category_selector")),
                prevPage = parseButton(buttonsJson?.getObject("prev_page"),
                    GuiButtonConfig(slot = 48, material = "ARROW", displayname = "gui_prev_page")),
                formatToggle = parseButton(buttonsJson?.getObject("format_toggle"),
                    GuiButtonConfig(slot = 49, material = "COMPASS", displayname = "blacklist_format_toggle")),
                nextPage = parseButton(buttonsJson?.getObject("next_page"),
                    GuiButtonConfig(slot = 50, material = "ARROW", displayname = "gui_next_page")),
                sort = parseButton(buttonsJson?.getObject("sort"),
                    GuiButtonConfig(slot = 51, material = "HOPPER", displayname = "blacklist_sort")),
                back = parseButton(buttonsJson?.getObject("back"),
                    GuiButtonConfig(slot = 45, material = "ARROW", displayname = "gui_back_button"))
            ),
            categoryIcons = parseCategoryIconsConfig(json.getObject("category_icons")),
            specialItems = parseBlacklistSpecialItemsConfig(json.getObject("special_items")),
            border = parseBorderConfig(json.getObject("border")),
            fill = parseFillConfig(json.getObject("fill"))
        )
    }

    private fun parseRewardGuiConfig(json: JsonObject): RewardGuiConfig {
        val buttonsJson = json.getObject("buttons")
        return RewardGuiConfig(
            title = json.getString("title") ?: "reward_gui_title",
            rows = json.getInt("rows") ?: 6,
            seasonHeaderSlot = (json.getInt("season_header_slot") ?: 5) - 1,
            seasonSlots = json.getIntArray("season_slots")?.map { it - 1 } ?: listOf(10, 11, 12, 13, 14, 15, 16),
            seasonHeaderDisplay = parseButton(json.getObject("season_header_display"),
                GuiButtonConfig(material = "NETHER_STAR", displayname = "reward_gui_header_title")),
            milestoneHeaderSlot = (json.getInt("milestone_header_slot") ?: 23) - 1,
            milestoneSlots = json.getIntArray("milestone_slots")?.map { it - 1 } ?: listOf(
                28, 29, 30, 31, 32, 33, 34, 37, 38, 39, 40, 41, 42, 43
            ),
            milestoneHeaderDisplay = parseButton(json.getObject("milestone_header_display"),
                GuiButtonConfig(material = "NETHER_STAR", displayname = "reward_gui_header_title")),
            buttons = RewardButtonsConfig(
                back = parseButton(buttonsJson?.getObject("back"),
                    GuiButtonConfig(slot = 45, material = "ARROW", displayname = "gui_back_button")),
                formatToggle = parseButton(buttonsJson?.getObject("format_toggle"),
                    GuiButtonConfig(slot = 49, material = "COMPASS", displayname = "reward_format_toggle")),
                rankRewards = parseButton(buttonsJson?.getObject("rank_rewards"),
                    GuiButtonConfig(slot = 53, material = "GOLD_INGOT", displayname = "reward_gui_rank_rewards_button"))
            ),
            border = parseBorderConfig(json.getObject("border")),
            fill = parseFillConfig(json.getObject("fill"))
        )
    }

    private fun parseCasualGuiConfig(json: JsonObject): CasualGuiConfig {
        return CasualGuiConfig(
            title = json.getString("title") ?: "casual_gui_title",
            rows = json.getInt("rows") ?: 6,
            playerInfoSlot = (json.getInt("player_info_slot") ?: 5) - 1,
            formatSlots = json.getIntArray("format_slots")?.map { it - 1 } ?: listOf(20, 22, 24),
            formatButtons = parseCasualFormatButtonsConfig(json.getObject("format_buttons")),
            missions = parseButton(json.getObject("missions"),
                GuiButtonConfig(slot = 40, material = "BOOK", displayname = "gui_missions_button")),
            border = parseBorderConfig(json.getObject("border")),
            fill = parseFillConfig(json.getObject("fill"))
        )
    }

    private fun parseReadyGuiConfig(json: JsonObject): ReadyGuiConfig {
        val timerSlots = json.getIntArray("timer_slots")?.map { it - 1 }
            ?: listOf(45, 36, 27, 18, 9, 0, 1, 2, 3, 4, 5, 6, 15, 24, 33, 42, 51)
        val readyButtonSlot = (json.getInt("ready_button_slot") ?: 31) - 1
        return ReadyGuiConfig(
            title = json.getString("title") ?: "match_ready_title",
            rows = json.getInt("rows") ?: 6,
            timerSlots = timerSlots,
            readyButtonSlot = readyButtonSlot,
            readyButton = parseReadyButtonConfig(json.getObject("ready_button")),
            timer = parseTimerDisplayConfig(json.getObject("timer")),
            border = parseBorderConfig(json.getObject("border")),
            fill = parseFillConfig(json.getObject("fill"))
        )
    }

    private fun parseReadyButtonConfig(json: JsonObject?): ReadyButtonConfig {
        if (json == null) return ReadyButtonConfig()
        return ReadyButtonConfig(
            notReadyMaterial = json.getString("not_ready_material") ?: "RED_CONCRETE",
            notReadyDisplayname = json.getString("not_ready_displayname") ?: "match_ready_click_ready",
            notReadyEnchantGlint = json.getBoolean("not_ready_enchant_glint") ?: false,
            notReadyCustomModelData = json.getInt("not_ready_custom_model_data"),
            readyMaterial = json.getString("ready_material") ?: "LIME_CONCRETE",
            readyDisplayname = json.getString("ready_displayname") ?: "match_ready_waiting_opponent",
            readyEnchantGlint = json.getBoolean("ready_enchant_glint") ?: true,
            readyCustomModelData = json.getInt("ready_custom_model_data")
        )
    }

    private fun parseTimerDisplayConfig(json: JsonObject?): TimerDisplayConfig {
        if (json == null) return TimerDisplayConfig()
        return TimerDisplayConfig(
            activeMaterial = json.getString("active_material") ?: "LIME_STAINED_GLASS_PANE",
            activeDisplayname = json.getString("active_displayname") ?: " ",
            activeEnchantGlint = json.getBoolean("active_enchant_glint") ?: false,
            activeCustomModelData = json.getInt("active_custom_model_data"),
            expiredMaterial = json.getString("expired_material") ?: "GRAY_STAINED_GLASS_PANE",
            expiredDisplayname = json.getString("expired_displayname") ?: " ",
            expiredEnchantGlint = json.getBoolean("expired_enchant_glint") ?: false,
            expiredCustomModelData = json.getInt("expired_custom_model_data")
        )
    }

    private fun parseMissionsGuiConfig(json: JsonObject): MissionsGuiConfig {
        val buttonsJson = json.getObject("buttons")
        val dailyMissionSlots = json.getIntArray("daily_mission_slots")?.map { it - 1 }
            ?: listOf(10, 11, 12, 13, 14, 15, 16)
        val weeklyMissionSlots = json.getIntArray("weekly_mission_slots")?.map { it - 1 }
            ?: listOf(28, 29, 30, 31, 32, 33, 34, 37, 38, 39, 40, 41, 42, 43)
        return MissionsGuiConfig(
            title = json.getString("title") ?: "missions_gui_title",
            rows = json.getInt("rows") ?: 6,
            dailyHeaderSlot = (json.getInt("daily_header_slot") ?: 5) - 1,
            dailyHeader = parseButton(json.getObject("daily_header"),
                GuiButtonConfig(slot = 4, material = "SUNFLOWER", displayname = "missions_daily_header")),
            dailyMissionSlots = dailyMissionSlots,
            weeklyHeaderSlot = (json.getInt("weekly_header_slot") ?: 23) - 1,
            weeklyHeader = parseButton(json.getObject("weekly_header"),
                GuiButtonConfig(slot = 22, material = "NETHER_STAR", displayname = "missions_weekly_header")),
            weeklyMissionSlots = weeklyMissionSlots,
            missionStatus = parseMissionStatusConfig(json.getObject("mission_status")),
            buttons = parseMissionsButtonsConfig(buttonsJson),
            border = parseBorderConfig(json.getObject("border")),
            fill = parseFillConfig(json.getObject("fill"))
        )
    }

    private fun parseMissionStatusConfig(json: JsonObject?): MissionStatusConfig {
        if (json == null) return MissionStatusConfig()
        return MissionStatusConfig(
            pending = parseButton(json.getObject("pending"),
                GuiButtonConfig(material = "PAPER", displayname = "missions_status_pending")),
            completed = parseButton(json.getObject("completed"),
                GuiButtonConfig(material = "EMERALD", displayname = "missions_status_completed")),
            claimed = parseButton(json.getObject("claimed"),
                GuiButtonConfig(material = "LIME_DYE", displayname = "missions_status_claimed"))
        )
    }

    private fun parseMissionsButtonsConfig(json: JsonObject?): MissionsButtonsConfig {
        if (json == null) return MissionsButtonsConfig()
        return MissionsButtonsConfig(
            back = parseButton(json.getObject("back"),
                GuiButtonConfig(slot = 49, material = "ARROW", displayname = "missions_back_button")),
            info = parseButton(json.getObject("info"),
                GuiButtonConfig(slot = 53, material = "BOOK", displayname = "missions_info_title")),
            disabled = parseButton(json.getObject("disabled"),
                GuiButtonConfig(material = "BARRIER", displayname = "missions_disabled_title"))
        )
    }

    private fun parseRankRewardGuiConfig(json: JsonObject): RankRewardGuiConfig {
        val buttonsJson = json.getObject("buttons")
        val rewardSlots = json.getIntArray("reward_slots")?.map { it - 1 }
            ?: listOf(20, 22, 24, 29, 31, 33)
        return RankRewardGuiConfig(
            title = json.getString("title") ?: "rank_reward_gui_title",
            rows = json.getInt("rows") ?: 6,
            rewardSlots = rewardSlots,
            buttons = RankRewardButtonsConfig(
                back = parseButton(buttonsJson?.getObject("back"),
                    GuiButtonConfig(slot = 45, material = "ARROW", displayname = "gui_back_button")),
                formatToggle = parseButton(buttonsJson?.getObject("format_toggle"),
                    GuiButtonConfig(slot = 49, material = "COMPASS", displayname = "rank_reward_format_toggle"))
            ),
            border = parseBorderConfig(json.getObject("border")),
            fill = parseFillConfig(json.getObject("fill"))
        )
    }

    private fun parseTeamSelectionGuiConfig(json: JsonObject): TeamSelectionGuiConfig {
        val buttonsJson = json.getObject("buttons")
        return TeamSelectionGuiConfig(
            title = json.getString("title") ?: "team_selection_title",
            rows = json.getInt("rows") ?: 6,
            timerSlots = json.getIntArray("timer_slots")?.map { it - 1 }
                ?: listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 45, 46, 47, 48, 49, 50, 51, 52, 53),
            playerSlots = json.getIntArray("player_slots")?.map { it - 1 }
                ?: listOf(19, 20, 28, 29, 37, 38),
            opponentSlots = json.getIntArray("opponent_slots")?.map { it - 1 }
                ?: listOf(24, 25, 33, 34, 42, 43),
            buttons = parseTeamSelectionButtonsConfig(buttonsJson),
            timer = parseTeamSelectionTimerConfig(json.getObject("timer")),
            readyDisplay = parseReadyDisplayConfig(json.getObject("ready_display")),
            border = parseBorderConfig(json.getObject("border")),
            fill = parseFillConfig(json.getObject("fill"))
        )
    }

    private fun parseTeamSelectionButtonsConfig(json: JsonObject?): TeamSelectionButtonsConfig {
        if (json == null) return TeamSelectionButtonsConfig()
        return TeamSelectionButtonsConfig(
            playerHead = parseButton(json.getObject("player_head"),
                GuiButtonConfig(slot = 11, material = "PLAYER_HEAD", displayname = "team_selection_your_pokemon")),
            opponentHead = parseButton(json.getObject("opponent_head"),
                GuiButtonConfig(slot = 15, material = "PLAYER_HEAD", displayname = "team_selection_opponent_pokemon")),
            info = parseButton(json.getObject("info"),
                GuiButtonConfig(slot = 13, material = "PAPER", displayname = "team_selection_info_title")),
            confirm = parseButton(json.getObject("confirm"),
                GuiButtonConfig(slot = 31, material = "LIME_CONCRETE", displayname = "team_selection_confirm"))
        )
    }

    private fun parseTeamSelectionTimerConfig(json: JsonObject?): TeamSelectionTimerConfig {
        if (json == null) return TeamSelectionTimerConfig()
        return TeamSelectionTimerConfig(
            expiredMaterial = json.getString("expired_material") ?: "GRAY_STAINED_GLASS_PANE",
            activeThresholds = parseTimerThresholds(json.getArray("active_thresholds"))
        )
    }

    private fun parseReadyDisplayConfig(json: JsonObject?): ReadyDisplayConfig {
        if (json == null) return ReadyDisplayConfig()
        return ReadyDisplayConfig(
            readyMaterial = json.getString("ready_material") ?: "LIME_STAINED_GLASS_PANE",
            canConfirmMaterial = json.getString("can_confirm_material") ?: "LIME_CONCRETE",
            notReadyMaterial = json.getString("not_ready_material") ?: "RED_CONCRETE"
        )
    }

    private fun parseLeadSelectionGuiConfig(json: JsonObject): LeadSelectionGuiConfig {
        val buttonsJson = json.getObject("buttons")
        return LeadSelectionGuiConfig(
            title = json.getString("title") ?: "lead_selection_title",
            rows = json.getInt("rows") ?: 6,
            timerSlots = json.getIntArray("timer_slots")?.map { it - 1 }
                ?: listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 45, 46, 47, 48, 49, 50, 51, 52, 53),
            pokemonSlotPresets = parsePokemonSlotPresets(json.getObject("pokemon_slot_presets")),
            buttons = parseLeadSelectionButtonsConfig(buttonsJson),
            timer = parseLeadSelectionTimerConfig(json.getObject("timer")),
            readyStates = parseLeadReadyStateConfig(json.getObject("ready_states")),
            border = parseBorderConfig(json.getObject("border")),
            fill = parseFillConfig(json.getObject("fill"))
        )
    }

    private fun parseLeadSelectionButtonsConfig(json: JsonObject?): LeadSelectionButtonsConfig {
        if (json == null) return LeadSelectionButtonsConfig()
        return LeadSelectionButtonsConfig(
            ready = parseButton(json.getObject("ready"),
                GuiButtonConfig(slot = 40, material = "LIME_CONCRETE", displayname = "lead_selection_confirm_button")),
            info = parseButton(json.getObject("info"),
                GuiButtonConfig(slot = 13, material = "PAPER", displayname = "lead_selection_info_title"))
        )
    }

    private fun parseLeadSelectionTimerConfig(json: JsonObject?): LeadSelectionTimerConfig {
        if (json == null) return LeadSelectionTimerConfig()
        return LeadSelectionTimerConfig(
            expiredMaterial = json.getString("expired_material") ?: "GRAY_STAINED_GLASS_PANE",
            activeThresholds = parseTimerThresholds(json.getArray("active_thresholds"))
        )
    }

    private fun parseLeadReadyStateConfig(json: JsonObject?): LeadReadyStateConfig {
        if (json == null) return LeadReadyStateConfig()
        return LeadReadyStateConfig(
            readyMaterial = json.getString("ready_material") ?: "LIME_CONCRETE",
            readyEnchantGlint = json.getBoolean("ready_enchant_glint") ?: true,
            canConfirmMaterial = json.getString("can_confirm_material") ?: "GREEN_CONCRETE",
            needMoreMaterial = json.getString("need_more_material") ?: "GRAY_CONCRETE"
        )
    }

    private fun parseTimerThresholds(array: JsonArray?): List<TimerThresholdConfig> {
        val defaults = listOf(
            TimerThresholdConfig(20, "RED_STAINED_GLASS_PANE"),
            TimerThresholdConfig(35, "ORANGE_STAINED_GLASS_PANE"),
            TimerThresholdConfig(50, "YELLOW_STAINED_GLASS_PANE"),
            TimerThresholdConfig(100, "LIME_STAINED_GLASS_PANE")
        )
        if (array == null) return defaults
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val percent = obj.getInt("percent_remaining") ?: return@mapNotNull null
            val material = obj.getString("material") ?: return@mapNotNull null
            TimerThresholdConfig(percent, material)
        }.ifEmpty { defaults }
    }

    private fun parsePokemonSlotPresets(json: JsonObject?): Map<Int, List<Int>> {
        if (json == null) return mapOf(
            1 to listOf(22),
            2 to listOf(21, 23),
            3 to listOf(21, 22, 23),
            4 to listOf(21, 23, 30, 32),
            5 to listOf(20, 22, 24, 30, 32),
            6 to listOf(21, 22, 23, 30, 31, 32)
        )
        val result = mutableMapOf<Int, List<Int>>()
        for (key in json.keys) {
            val slots = (json.get(key) as? JsonArray)?.mapNotNull { element ->
                val primitive = element as? JsonPrimitive ?: return@mapNotNull null
                when (val value = primitive.value) {
                    is Number -> value.toInt()
                    is String -> value.toIntOrNull()
                    else -> null
                }
            }?.map { it - 1 } ?: continue
            val teamSize = key.toIntOrNull() ?: continue
            result[teamSize] = slots
        }
        return result.ifEmpty {
            mapOf(
                1 to listOf(22),
                2 to listOf(21, 23),
                3 to listOf(21, 22, 23),
                4 to listOf(21, 23, 30, 32),
                5 to listOf(20, 22, 24, 30, 32),
                6 to listOf(21, 22, 23, 30, 31, 32)
            )
        }
    }

    private fun parseBorderConfig(json: JsonObject?): BorderConfig {
        if (json == null) return BorderConfig()
        return BorderConfig(
            enabled = json.getBoolean("enabled") ?: true,
            material = json.getString("material") ?: "GRAY_STAINED_GLASS_PANE",
            displayname = json.getString("displayname") ?: " ",
            customModelData = json.getInt("custom_model_data")
        )
    }

    private fun parseCasualFormatButtonsConfig(json: JsonObject?): CasualFormatButtonsConfig {
        if (json == null) return CasualFormatButtonsConfig()
        return CasualFormatButtonsConfig(
            singles = parseCasualFormatButton(json.getObject("singles"),
                CasualFormatButtonConfig(material = "WOODEN_SWORD")),
            doubles = parseCasualFormatButton(json.getObject("doubles"),
                CasualFormatButtonConfig(material = "STONE_SWORD")),
            triples = parseCasualFormatButton(json.getObject("triples"),
                CasualFormatButtonConfig(material = "IRON_SWORD")),
            randomSingles = parseCasualFormatButton(json.getObject("random_singles"),
                CasualFormatButtonConfig(material = "cobblemon:verdant_ball")),
            randomDoubles = parseCasualFormatButton(json.getObject("random_doubles"),
                CasualFormatButtonConfig(material = "cobblemon:azure_ball")),
            randomTriples = parseCasualFormatButton(json.getObject("random_triples"),
                CasualFormatButtonConfig(material = "cobblemon:premier_ball")),
            inQueue = parseCasualFormatButton(json.getObject("in_queue"),
                CasualFormatButtonConfig(material = "DIAMOND_SWORD")),
            inOtherQueue = parseCasualFormatButton(json.getObject("in_other_queue"),
                CasualFormatButtonConfig(material = "BARRIER"))
        )
    }

    private fun parseCasualFormatButton(json: JsonObject?, default: CasualFormatButtonConfig): CasualFormatButtonConfig {
        if (json == null) return default
        val slot = json.getInt("slot")?.minus(1)
        return CasualFormatButtonConfig(
            slot = slot ?: default.slot,
            material = json.getString("material") ?: default.material,
            displayname = json.getString("displayname") ?: default.displayname,
            lore = json.getStringArray("lore") ?: default.lore,
            customModelData = json.getInt("custom_model_data")
        )
    }

    private fun parseCategoryIconsConfig(json: JsonObject?): CategoryIconsConfig {
        if (json == null) return CategoryIconsConfig()
        return CategoryIconsConfig(
            pokemon = parseButton(json.getObject("pokemon"),
                GuiButtonConfig(material = "ENDER_EYE", displayname = "blacklist_category_pokemon")),
            moves = parseButton(json.getObject("moves"),
                GuiButtonConfig(material = "BOOK", displayname = "blacklist_category_moves")),
            heldItems = parseButton(json.getObject("held_items"),
                GuiButtonConfig(material = "CHEST", displayname = "blacklist_category_held_items")),
            abilities = parseButton(json.getObject("abilities"),
                GuiButtonConfig(material = "ENCHANTED_BOOK", displayname = "blacklist_category_abilities")),
            consumables = parseButton(json.getObject("consumables"),
                GuiButtonConfig(material = "POTION", displayname = "blacklist_category_consumables"))
        )
    }

    private fun parseBlacklistSpecialItemsConfig(json: JsonObject?): BlacklistSpecialItemsConfig {
        if (json == null) return BlacklistSpecialItemsConfig()
        return BlacklistSpecialItemsConfig(
            labelLimit = parseButton(json.getObject("label_limit"),
                GuiButtonConfig(material = "YELLOW_STAINED_GLASS_PANE")),
            bannedLabel = parseButton(json.getObject("banned_label"),
                GuiButtonConfig(material = "BARRIER")),
            bannedPokemonNotFound = parseButton(json.getObject("banned_pokemon_not_found"),
                GuiButtonConfig(material = "BARRIER")),
            consumablesAllBlocked = parseButton(json.getObject("consumables_all_blocked"),
                GuiButtonConfig(material = "BARRIER")),
            consumablesNoRestrictions = parseButton(json.getObject("consumables_no_restrictions"),
                GuiButtonConfig(material = "LIME_CONCRETE")),
            tagItem = parseButton(json.getObject("tag_item"),
                GuiButtonConfig(material = "NAME_TAG")),
            paperItem = parseButton(json.getObject("paper_item"),
                GuiButtonConfig(material = "PAPER"))
        )
    }

    private fun parsePyramidSlots(json: JsonObject?): PyramidSlotsConfig {
        if (json == null) return PyramidSlotsConfig()
        return PyramidSlotsConfig(
            rank1 = json.getIntArray("rank_1")?.map { it - 1 } ?: listOf(13),
            rank2To4 = json.getIntArray("rank_2_4")?.map { it - 1 } ?: listOf(21, 22, 23),
            rank5To9 = json.getIntArray("rank_5_9")?.map { it - 1 } ?: listOf(29, 30, 31, 32, 33),
            rank10To16 = json.getIntArray("rank_10_16")?.map { it - 1 } ?: listOf(37, 38, 39, 40, 41, 42, 43)
        )
    }

    private fun parseButton(json: JsonObject?, default: GuiButtonConfig): GuiButtonConfig {
        if (json == null) return default
        return GuiButtonConfig(
            enabled = json.getBoolean("enabled") ?: default.enabled,
            slot = (json.getInt("slot") ?: (default.slot + 1)) - 1,
            material = json.getString("material") ?: default.material,
            displayname = json.getString("displayname") ?: default.displayname,
            lore = json.getStringArray("lore") ?: default.lore,
            customModelData = json.getInt("custom_model_data")
        )
    }

    private fun parseFillConfig(json: JsonObject?): FillConfig {
        if (json == null) return FillConfig()
        return FillConfig(
            enabled = json.getBoolean("enabled") ?: false,
            material = json.getString("material") ?: "BLACK_STAINED_GLASS_PANE",
            displayname = json.getString("displayname") ?: " "
        )
    }

    private fun JsonObject.getString(key: String): String? {
        val primitive = get(key) as? JsonPrimitive ?: return null
        return primitive.value?.toString()
    }

    private fun JsonObject.getInt(key: String): Int? {
        val primitive = get(key) as? JsonPrimitive ?: return null
        return when (val value = primitive.value) {
            is Number -> value.toInt()
            is String -> value.toIntOrNull()
            else -> null
        }
    }

    private fun JsonObject.getBoolean(key: String): Boolean? {
        val primitive = get(key) as? JsonPrimitive ?: return null
        return when (val value = primitive.value) {
            is Boolean -> value
            is String -> value.equals("true", ignoreCase = true)
            else -> null
        }
    }

    private fun JsonObject.getObject(key: String): JsonObject? {
        return get(key) as? JsonObject
    }

    private fun JsonObject.getArray(key: String): JsonArray? {
        return get(key) as? JsonArray
    }

    private fun JsonObject.getIntArray(key: String): List<Int>? {
        val array = get(key) as? JsonArray ?: return null
        return array.mapNotNull { element ->
            val primitive = element as? JsonPrimitive ?: return@mapNotNull null
            when (val value = primitive.value) {
                is Number -> value.toInt()
                is String -> value.toIntOrNull()
                else -> null
            }
        }.takeIf { it.isNotEmpty() }
    }

    private fun JsonObject.getStringArray(key: String): List<String>? {
        val array = get(key) as? JsonArray ?: return null
        return array.mapNotNull { element ->
            val primitive = element as? JsonPrimitive ?: return@mapNotNull null
            primitive.value?.toString()
        }
    }
}
