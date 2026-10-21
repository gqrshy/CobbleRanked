package com.gashi.cobbleranked.infrastructure.config.model

import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.mission.MilestoneType
import kotlinx.serialization.Serializable

@Serializable
data class RewardConfig(
    val rankRewards: Map<String, RankRewardData> = defaultRankRewards(),
    val seasonRewards: Map<String, List<SeasonRankReward>> = defaultSeasonRewards(),
    val milestones: Map<String, List<RankedMilestone>> = defaultMilestones(),
    val rankRewardsEnabled: Boolean = true,
    val rankRewardsUseHighestElo: Boolean = true,
    /**
     * Days after which an UNCLAIMED pending reward is purged by the sweeper.
     * 0 (default) = NEVER expire. pending_rewards only ever holds high-value season/rank
     * rewards (milestones are tracked separately), so the safe default is to never delete
     * them — a top finisher who is away for a month must not lose their prize.
     */
    val rewardExpiryDays: Int = 0,
    /**
     * Season-end rewards only go to players who, in that format and season, played at least this many
     * matches, won this many and faced this many different opponents (Felix 20-10: a format with few
     * players paid top-25 prizes for 1-3 matches, or for none). Ranks are counted among them.
     */
    val seasonRewardMinMatches: Int = 20,
    val seasonRewardMinWins: Int = 10,
    val seasonRewardMinOpponents: Int = 5
) {
    /**
     * Get season rank rewards for a specific format
     */
    fun getSeasonRewardsForFormat(format: BattleFormat): List<SeasonRankReward> =
        seasonRewards[format.name] ?: emptyList()

    /**
     * Get milestones for a specific format
     */
    fun getMilestonesForFormat(format: BattleFormat): List<RankedMilestone> =
        milestones[format.name] ?: emptyList()
}

/**
 * Ranked milestone reward - rewards based on achievements in a specific format
 */
@Serializable
data class RankedMilestone(
    val id: String,
    val type: MilestoneType,
    val requirement: Int,
    val displayName: String,
    val displayItem: String = "minecraft:emerald",
    val customModelData: Int = 0,
    val lore: List<String> = emptyList(),
    val commands: List<String>
)

@Serializable
data class RankRewardData(
    val tier: String,
    val commands: List<String> = emptyList(),
    val mailSender: String = "Rank Achievement",
    val mailTitle: String = "Reached {tier} Rank!",
    val mailMessage: String = "Congratulations on reaching {tier} rank in Season {season}!"
)

/**
 * Season rank reward - rewards based on leaderboard position at season end
 * @property id Unique identifier for this reward
 * @property rankRange Range of ranks eligible (e.g., "1" for 1st, "2-3" for 2nd-3rd, "4-10" for 4th-10th)
 * @property displayName Display name for the reward
 * @property displayItem Item to display in GUI (e.g., "minecraft:diamond")
 * @property customModelData Custom model data for display item
 * @property lore Description shown in GUI
 * @property commands Commands to execute when claimed ({player}, {rank} placeholders)
 * @property pickOne 2.1.11 · optional list of alternative commands: exactly ONE is drawn uniformly at random when the
 *   reward is queued at season end and stored with [commands] in pending_rewards (so the mailbox shows the exact prize
 *   before claiming, and a re-run of the distribution never draws again). Empty = no draw.
 * @property mailSender Sender name shown in mailbox
 * @property mailTitle Mail title (supports {season}, {format}, {rank} placeholders)
 * @property mailMessage Mail message body (supports {season}, {format}, {rank} placeholders)
 */
@Serializable
data class SeasonRankReward(
    val id: String,
    val rankRange: String,
    val displayName: String,
    val displayItem: String = "minecraft:diamond",
    val customModelData: Int = 0,
    val lore: List<String> = emptyList(),
    val commands: List<String>,
    val pickOne: List<String> = emptyList(),
    val mailSender: String = "Season Rewards",
    val mailTitle: String = "Season {season} - Top #{rank} in {format}",
    val mailMessage: String = "Congratulations! You placed #{rank} on the {format} leaderboard for Season {season}!"
) {
    /** Non-blank entries of [pickOne] (the draw pool). */
    fun pool(): List<String> = pickOne.filter { it.isNotBlank() }

    /** True when claiming this reward gives something: fixed commands or a draw from [pickOne]. */
    fun hasRewards(): Boolean = commands.any { it.isNotBlank() } || pool().isNotEmpty()

    /** The commands stored for one player: the fixed ones plus ONE uniformly drawn entry of [pickOne] (if any). */
    fun resolveCommands(random: kotlin.random.Random = kotlin.random.Random.Default): List<String> {
        val p = pool()
        return if (p.isEmpty()) commands else commands + p[random.nextInt(p.size)]
    }

    /**
     * Check if this reward applies to the given rank
     */
    fun appliesTo(rank: Int): Boolean {
        return try {
            if (rankRange.contains("-")) {
                val (start, end) = rankRange.split("-").map { it.toInt() }
                rank in start..end
            } else {
                rank == rankRange.toInt()
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Get the minimum rank in this range
     */
    fun getMinRank(): Int {
        return try {
            if (rankRange.contains("-")) {
                rankRange.split("-")[0].toInt()
            } else {
                rankRange.toInt()
            }
        } catch (e: Exception) {
            999
        }
    }

    /**
     * Get the maximum rank in this range (the range end, e.g. 100 for "51-100").
     * Used to size the season-end distribution loop so it always covers exactly the
     * ranks that have rewards defined — independent of the archive top-N setting.
     */
    fun getMaxRank(): Int {
        return try {
            if (rankRange.contains("-")) {
                rankRange.split("-")[1].trim().toInt()
            } else {
                rankRange.trim().toInt()
            }
        } catch (e: Exception) {
            getMinRank()
        }
    }
}

private fun defaultRankRewards(): Map<String, RankRewardData> = mapOf(
    "POKEBALL" to RankRewardData("POKEBALL"),
    "GREATBALL" to RankRewardData("GREATBALL"),
    "ULTRABALL" to RankRewardData("ULTRABALL"),
    "MASTERBALL" to RankRewardData("MASTERBALL"),
    "BEASTBALL" to RankRewardData("BEASTBALL"),
    "CHERISH" to RankRewardData("CHERISH")
)

private fun defaultSeasonRewards(): Map<String, List<SeasonRankReward>> = mapOf(
    "SINGLES" to listOf(
        SeasonRankReward(
            id = "singles_champion",
            rankRange = "1",
            displayName = "&6&l★ Singles Champion ★",
            displayItem = "minecraft:nether_star",
            customModelData = 0,
            lore = listOf(
                "&7The undisputed #1 Singles player!",
                "",
                "&eRewards:",
                "&f• &bVictini &7(Mythical Pokemon)",
                "&f• &6$50,000 in-game currency",
                "&f• &dExclusive Champion Title"
            ),
            commands = listOf(
                "pokegiveother {player} victini",
                "eco give {player} 50000",
                "lp user {player} permission set cobbleranked.title.champion true"
            ),
            mailSender = "&6Season Champion",
            mailTitle = "&6&l★ {format} Champion - Season {season} ★",
            mailMessage = "&eCongratulations! You are the #1 {format} player!"
        ),
        SeasonRankReward(
            id = "singles_elite",
            rankRange = "2-3",
            displayName = "&e&lSingles Elite",
            displayItem = "minecraft:diamond",
            customModelData = 0,
            lore = listOf(
                "&7Top 3 Singles player!",
                "",
                "&eRewards:",
                "&f• &bVictini &7(Mythical Pokemon)",
                "&f• &6$25,000 in-game currency",
                "&f• &dElite Title"
            ),
            commands = listOf(
                "pokegiveother {player} victini",
                "eco give {player} 25000",
                "lp user {player} permission set cobbleranked.title.elite true"
            ),
            mailSender = "&eSeason Elite",
            mailTitle = "&e{format} Elite - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}! Amazing achievement!"
        ),
        SeasonRankReward(
            id = "singles_veteran",
            rankRange = "4-5",
            displayName = "&bSingles Veteran",
            displayItem = "minecraft:emerald",
            customModelData = 0,
            lore = listOf(
                "&7Top 5 Singles player!",
                "",
                "&eRewards:",
                "&f• &aRandom Shiny Pokemon",
                "&f• &6$15,000 in-game currency"
            ),
            commands = listOf(
                "pokegive {player} random shiny:true",
                "eco give {player} 15000"
            ),
            mailSender = "&bSeason Veteran",
            mailTitle = "&b{format} Veteran - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}! Great work!"
        ),
        SeasonRankReward(
            id = "singles_expert",
            rankRange = "6-10",
            displayName = "&9Singles Expert",
            displayItem = "minecraft:gold_ingot",
            customModelData = 0,
            lore = listOf(
                "&7Top 10 Singles player!",
                "",
                "&eRewards:",
                "&f• &aRandom Pokemon",
                "&f• &6$10,000 in-game currency"
            ),
            commands = listOf(
                "pokegive {player} random",
                "eco give {player} 10000"
            ),
            mailSender = "&9Season Expert",
            mailTitle = "&9{format} Expert - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}!"
        ),
        SeasonRankReward(
            id = "singles_rising",
            rankRange = "11-25",
            displayName = "&dSingles Rising Star",
            displayItem = "minecraft:iron_ingot",
            customModelData = 0,
            lore = listOf(
                "&7Top 25 Singles player!",
                "",
                "&eRewards:",
                "&f• &65 Rare Candies",
                "&f• &6$5,000 in-game currency"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 5",
                "eco give {player} 5000"
            ),
            mailSender = "&dSeason Rewards",
            mailTitle = "&d{format} Rising Star - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}!"
        ),
        SeasonRankReward(
            id = "singles_competitor",
            rankRange = "26-50",
            displayName = "&aSingles Competitor",
            displayItem = "minecraft:copper_ingot",
            customModelData = 0,
            lore = listOf(
                "&7Top 50 Singles player!",
                "",
                "&eRewards:",
                "&f• &63 Rare Candies",
                "&f• &6$2,500 in-game currency"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 3",
                "eco give {player} 2500"
            ),
            mailSender = "&aSeason Rewards",
            mailTitle = "&a{format} Competitor - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}!"
        ),
        SeasonRankReward(
            id = "singles_participant",
            rankRange = "51-100",
            displayName = "&7Singles Participant",
            displayItem = "minecraft:brick",
            customModelData = 0,
            lore = listOf(
                "&7Top 100 Singles player!",
                "",
                "&eRewards:",
                "&f• &61 Rare Candy",
                "&f• &6$1,000 in-game currency"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 1",
                "eco give {player} 1000"
            ),
            mailSender = "&7Season Rewards",
            mailTitle = "&7{format} Participant - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}!"
        )
    ),
    "DOUBLES" to listOf(
        SeasonRankReward(
            id = "doubles_champion",
            rankRange = "1",
            displayName = "&6&l★ Doubles Champion ★",
            displayItem = "minecraft:nether_star",
            customModelData = 0,
            lore = listOf(
                "&7The undisputed #1 Doubles player!",
                "",
                "&eRewards:",
                "&f• &bVictini &7(Mythical Pokemon)",
                "&f• &6$50,000 in-game currency",
                "&f• &dExclusive Champion Title"
            ),
            commands = listOf(
                "pokegiveother {player} victini",
                "eco give {player} 50000",
                "lp user {player} permission set cobbleranked.title.champion true"
            ),
            mailSender = "&6Season Champion",
            mailTitle = "&6&l★ {format} Champion - Season {season} ★",
            mailMessage = "&eCongratulations! You are the #1 {format} player!"
        ),
        SeasonRankReward(
            id = "doubles_elite",
            rankRange = "2-3",
            displayName = "&e&lDoubles Elite",
            displayItem = "minecraft:diamond",
            customModelData = 0,
            lore = listOf(
                "&7Top 3 Doubles player!",
                "",
                "&eRewards:",
                "&f• &bVictini &7(Mythical Pokemon)",
                "&f• &6$25,000 in-game currency",
                "&f• &dElite Title"
            ),
            commands = listOf(
                "pokegiveother {player} victini",
                "eco give {player} 25000",
                "lp user {player} permission set cobbleranked.title.elite true"
            ),
            mailSender = "&eSeason Elite",
            mailTitle = "&e{format} Elite - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}! Amazing achievement!"
        ),
        SeasonRankReward(
            id = "doubles_veteran",
            rankRange = "4-5",
            displayName = "&bDoubles Veteran",
            displayItem = "minecraft:emerald",
            customModelData = 0,
            lore = listOf(
                "&7Top 5 Doubles player!",
                "",
                "&eRewards:",
                "&f• &aRandom Shiny Pokemon",
                "&f• &6$15,000 in-game currency"
            ),
            commands = listOf(
                "pokegive {player} random shiny:true",
                "eco give {player} 15000"
            ),
            mailSender = "&bSeason Veteran",
            mailTitle = "&b{format} Veteran - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}! Great work!"
        ),
        SeasonRankReward(
            id = "doubles_expert",
            rankRange = "6-10",
            displayName = "&9Doubles Expert",
            displayItem = "minecraft:gold_ingot",
            customModelData = 0,
            lore = listOf(
                "&7Top 10 Doubles player!",
                "",
                "&eRewards:",
                "&f• &aRandom Pokemon",
                "&f• &6$10,000 in-game currency"
            ),
            commands = listOf(
                "pokegive {player} random",
                "eco give {player} 10000"
            ),
            mailSender = "&9Season Expert",
            mailTitle = "&9{format} Expert - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}!"
        ),
        SeasonRankReward(
            id = "doubles_rising",
            rankRange = "11-25",
            displayName = "&dDoubles Rising Star",
            displayItem = "minecraft:iron_ingot",
            customModelData = 0,
            lore = listOf(
                "&7Top 25 Doubles player!",
                "",
                "&eRewards:",
                "&f• &65 Rare Candies",
                "&f• &6$5,000 in-game currency"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 5",
                "eco give {player} 5000"
            ),
            mailSender = "&dSeason Rewards",
            mailTitle = "&d{format} Rising Star - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}!"
        ),
        SeasonRankReward(
            id = "doubles_competitor",
            rankRange = "26-50",
            displayName = "&aDoubles Competitor",
            displayItem = "minecraft:copper_ingot",
            customModelData = 0,
            lore = listOf(
                "&7Top 50 Doubles player!",
                "",
                "&eRewards:",
                "&f• &63 Rare Candies",
                "&f• &6$2,500 in-game currency"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 3",
                "eco give {player} 2500"
            ),
            mailSender = "&aSeason Rewards",
            mailTitle = "&a{format} Competitor - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}!"
        ),
        SeasonRankReward(
            id = "doubles_participant",
            rankRange = "51-100",
            displayName = "&7Doubles Participant",
            displayItem = "minecraft:brick",
            customModelData = 0,
            lore = listOf(
                "&7Top 100 Doubles player!",
                "",
                "&eRewards:",
                "&f• &61 Rare Candy",
                "&f• &6$1,000 in-game currency"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 1",
                "eco give {player} 1000"
            ),
            mailSender = "&7Season Rewards",
            mailTitle = "&7{format} Participant - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}!"
        )
    ),
    "TRIPLES" to listOf(
        SeasonRankReward(
            id = "triples_champion",
            rankRange = "1",
            displayName = "&6&l★ Triples Champion ★",
            displayItem = "minecraft:nether_star",
            customModelData = 0,
            lore = listOf(
                "&7The undisputed #1 Triples player!",
                "",
                "&eRewards:",
                "&f• &bVictini &7(Mythical Pokemon)",
                "&f• &6$50,000 in-game currency",
                "&f• &dExclusive Champion Title"
            ),
            commands = listOf(
                "pokegiveother {player} victini",
                "eco give {player} 50000",
                "lp user {player} permission set cobbleranked.title.champion true"
            ),
            mailSender = "&6Season Champion",
            mailTitle = "&6&l★ {format} Champion - Season {season} ★",
            mailMessage = "&eCongratulations! You are the #1 {format} player!"
        ),
        SeasonRankReward(
            id = "triples_elite",
            rankRange = "2-3",
            displayName = "&e&lTriples Elite",
            displayItem = "minecraft:diamond",
            customModelData = 0,
            lore = listOf(
                "&7Top 3 Triples player!",
                "",
                "&eRewards:",
                "&f• &bVictini &7(Mythical Pokemon)",
                "&f• &6$25,000 in-game currency",
                "&f• &dElite Title"
            ),
            commands = listOf(
                "pokegiveother {player} victini",
                "eco give {player} 25000",
                "lp user {player} permission set cobbleranked.title.elite true"
            ),
            mailSender = "&eSeason Elite",
            mailTitle = "&e{format} Elite - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}! Amazing achievement!"
        ),
        SeasonRankReward(
            id = "triples_veteran",
            rankRange = "4-5",
            displayName = "&bTriples Veteran",
            displayItem = "minecraft:emerald",
            customModelData = 0,
            lore = listOf(
                "&7Top 5 Triples player!",
                "",
                "&eRewards:",
                "&f• &a1 Shiny Pokemon of 7: Amoonguss, Hitmontop,",
                "&a  Whimsicott, Gardevoir, Gyarados, Excadrill, Scizor",
                "&f• &6$15,000 in-game currency"
            ),
            commands = listOf(
                "eco give {player} 15000"
            ),
            pickOne = listOf(
                "pokegiveother {player} amoonguss shiny",
                "pokegiveother {player} hitmontop shiny",
                "pokegiveother {player} whimsicott shiny",
                "pokegiveother {player} gardevoir shiny",
                "pokegiveother {player} gyarados shiny",
                "pokegiveother {player} excadrill shiny",
                "pokegiveother {player} scizor shiny"
            ),
            mailSender = "&bSeason Veteran",
            mailTitle = "&b{format} Veteran - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}! Great work!"
        ),
        SeasonRankReward(
            id = "triples_expert",
            rankRange = "6-10",
            displayName = "&9Triples Expert",
            displayItem = "minecraft:gold_ingot",
            customModelData = 0,
            lore = listOf(
                "&7Top 10 Triples player!",
                "",
                "&eRewards:",
                "&f• &a1 Pokemon of 7: Amoonguss, Hitmontop,",
                "&a  Whimsicott, Gardevoir, Gyarados, Excadrill, Scizor",
                "&f• &6$10,000 in-game currency"
            ),
            commands = listOf(
                "eco give {player} 10000"
            ),
            pickOne = listOf(
                "pokegiveother {player} amoonguss",
                "pokegiveother {player} hitmontop",
                "pokegiveother {player} whimsicott",
                "pokegiveother {player} gardevoir",
                "pokegiveother {player} gyarados",
                "pokegiveother {player} excadrill",
                "pokegiveother {player} scizor"
            ),
            mailSender = "&9Season Expert",
            mailTitle = "&9{format} Expert - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}!"
        ),
        SeasonRankReward(
            id = "triples_rising",
            rankRange = "11-25",
            displayName = "&dTriples Rising Star",
            displayItem = "minecraft:iron_ingot",
            customModelData = 0,
            lore = listOf(
                "&7Top 25 Triples player!",
                "",
                "&eRewards:",
                "&f• &65 Rare Candies",
                "&f• &6$5,000 in-game currency"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 5",
                "eco give {player} 5000"
            ),
            mailSender = "&dSeason Rewards",
            mailTitle = "&d{format} Rising Star - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}!"
        ),
        SeasonRankReward(
            id = "triples_competitor",
            rankRange = "26-50",
            displayName = "&aTriples Competitor",
            displayItem = "minecraft:copper_ingot",
            customModelData = 0,
            lore = listOf(
                "&7Top 50 Triples player!",
                "",
                "&eRewards:",
                "&f• &63 Rare Candies",
                "&f• &6$2,500 in-game currency"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 3",
                "eco give {player} 2500"
            ),
            mailSender = "&aSeason Rewards",
            mailTitle = "&a{format} Competitor - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}!"
        ),
        SeasonRankReward(
            id = "triples_participant",
            rankRange = "51-100",
            displayName = "&7Triples Participant",
            displayItem = "minecraft:brick",
            customModelData = 0,
            lore = listOf(
                "&7Top 100 Triples player!",
                "",
                "&eRewards:",
                "&f• &61 Rare Candy",
                "&f• &6$1,000 in-game currency"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 1",
                "eco give {player} 1000"
            ),
            mailSender = "&7Season Rewards",
            mailTitle = "&7{format} Participant - Season {season}",
            mailMessage = "&7You placed #{rank} in {format}!"
        )
    )
)

private fun defaultMilestones(): Map<String, List<RankedMilestone>> = mapOf(
    "SINGLES" to listOf(
        RankedMilestone(
            id = "singles_5_wins",
            type = MilestoneType.WINS,
            requirement = 5,
            displayName = "&7First Steps",
            displayItem = "minecraft:wooden_sword",
            lore = listOf(
                "&7Win 5 ranked singles matches",
                "",
                "&eReward: &61 Rare Candy"
            ),
            commands = listOf("give {player} cobblemon:rare_candy 1")
        ),
        RankedMilestone(
            id = "singles_10_wins",
            type = MilestoneType.WINS,
            requirement = 10,
            displayName = "&eSingles Rookie",
            displayItem = "minecraft:stone_sword",
            lore = listOf(
                "&7Win 10 ranked singles matches",
                "",
                "&eReward: &62 Rare Candies"
            ),
            commands = listOf("give {player} cobblemon:rare_candy 2")
        ),
        RankedMilestone(
            id = "singles_25_wins",
            type = MilestoneType.WINS,
            requirement = 25,
            displayName = "&bSingles Challenger",
            displayItem = "minecraft:iron_sword",
            lore = listOf(
                "&7Win 25 ranked singles matches",
                "",
                "&eReward: &63 Rare Candies + $1,000"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 3",
                "eco give {player} 1000"
            )
        ),
        RankedMilestone(
            id = "singles_50_wins",
            type = MilestoneType.WINS,
            requirement = 50,
            displayName = "&9Singles Veteran",
            displayItem = "minecraft:golden_sword",
            lore = listOf(
                "&7Win 50 ranked singles matches",
                "",
                "&eReward: &65 Rare Candies + $2,500"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 5",
                "eco give {player} 2500"
            )
        ),
        RankedMilestone(
            id = "singles_100_wins",
            type = MilestoneType.WINS,
            requirement = 100,
            displayName = "&dSingles Master",
            displayItem = "minecraft:diamond_sword",
            lore = listOf(
                "&7Win 100 ranked singles matches",
                "",
                "&eReward: &aRandom Shiny Pokemon + $5,000"
            ),
            commands = listOf(
                "pokegive {player} random shiny:true",
                "eco give {player} 5000"
            )
        ),
        RankedMilestone(
            id = "singles_250_wins",
            type = MilestoneType.WINS,
            requirement = 250,
            displayName = "&5Singles Legend",
            displayItem = "minecraft:netherite_sword",
            lore = listOf(
                "&7Win 250 ranked singles matches",
                "",
                "&eReward: &aRandom Legendary + $10,000"
            ),
            commands = listOf(
                "pokegive {player} random legendary:true",
                "eco give {player} 10000"
            )
        ),
        RankedMilestone(
            id = "singles_500_wins",
            type = MilestoneType.WINS,
            requirement = 500,
            displayName = "&6&l✦ Singles God ✦",
            displayItem = "minecraft:nether_star",
            lore = listOf(
                "&7Win 500 ranked singles matches",
                "",
                "&eReward: &bMew &7(Mythical) + $25,000"
            ),
            commands = listOf(
                "pokegiveother {player} mew",
                "eco give {player} 25000"
            )
        ),
        RankedMilestone(
            id = "singles_1200_elo",
            type = MilestoneType.ELO,
            requirement = 1200,
            displayName = "&7Bronze Tier",
            displayItem = "minecraft:copper_ingot",
            lore = listOf(
                "&7Reach 1200 ELO in singles",
                "",
                "&eReward: &6$500"
            ),
            commands = listOf("eco give {player} 500")
        ),
        RankedMilestone(
            id = "singles_1300_elo",
            type = MilestoneType.ELO,
            requirement = 1300,
            displayName = "&fSilver Tier",
            displayItem = "minecraft:iron_ingot",
            lore = listOf(
                "&7Reach 1300 ELO in singles",
                "",
                "&eReward: &62 Ability Capsules + $1,000"
            ),
            commands = listOf(
                "give {player} cobblemon:ability_capsule 2",
                "eco give {player} 1000"
            )
        ),
        RankedMilestone(
            id = "singles_1400_elo",
            type = MilestoneType.ELO,
            requirement = 1400,
            displayName = "&eGold Tier",
            displayItem = "minecraft:gold_ingot",
            lore = listOf(
                "&7Reach 1400 ELO in singles",
                "",
                "&eReward: &63 Ability Patches + $2,000"
            ),
            commands = listOf(
                "give {player} cobblemon:ability_patch 3",
                "eco give {player} 2000"
            )
        ),
        RankedMilestone(
            id = "singles_1500_elo",
            type = MilestoneType.ELO,
            requirement = 1500,
            displayName = "&bPlatinum Tier",
            displayItem = "minecraft:diamond",
            lore = listOf(
                "&7Reach 1500 ELO in singles",
                "",
                "&eReward: &aRandom Pokemon + $3,000"
            ),
            commands = listOf(
                "pokegive {player} random",
                "eco give {player} 3000"
            )
        ),
        RankedMilestone(
            id = "singles_1600_elo",
            type = MilestoneType.ELO,
            requirement = 1600,
            displayName = "&9Diamond Tier",
            displayItem = "minecraft:diamond_block",
            lore = listOf(
                "&7Reach 1600 ELO in singles",
                "",
                "&eReward: &aRandom Shiny + $5,000"
            ),
            commands = listOf(
                "pokegive {player} random shiny:true",
                "eco give {player} 5000"
            )
        ),
        RankedMilestone(
            id = "singles_1800_elo",
            type = MilestoneType.ELO,
            requirement = 1800,
            displayName = "&dMaster Tier",
            displayItem = "minecraft:netherite_ingot",
            lore = listOf(
                "&7Reach 1800 ELO in singles",
                "",
                "&eReward: &aRandom Legendary + $10,000"
            ),
            commands = listOf(
                "pokegive {player} random legendary:true",
                "eco give {player} 10000"
            )
        ),
        RankedMilestone(
            id = "singles_2000_elo",
            type = MilestoneType.ELO,
            requirement = 2000,
            displayName = "&6&l★ Grandmaster ★",
            displayItem = "minecraft:nether_star",
            lore = listOf(
                "&7Reach 2000 ELO in singles",
                "",
                "&eReward: &bCelebi &7(Mythical) + $25,000"
            ),
            commands = listOf(
                "pokegiveother {player} celebi",
                "eco give {player} 25000"
            )
        )
    ),
    "DOUBLES" to listOf(
        RankedMilestone(
            id = "doubles_5_wins",
            type = MilestoneType.WINS,
            requirement = 5,
            displayName = "&7First Steps",
            displayItem = "minecraft:wooden_sword",
            lore = listOf(
                "&7Win 5 ranked doubles matches",
                "",
                "&eReward: &61 Rare Candy"
            ),
            commands = listOf("give {player} cobblemon:rare_candy 1")
        ),
        RankedMilestone(
            id = "doubles_10_wins",
            type = MilestoneType.WINS,
            requirement = 10,
            displayName = "&eDoubles Rookie",
            displayItem = "minecraft:stone_sword",
            lore = listOf(
                "&7Win 10 ranked doubles matches",
                "",
                "&eReward: &62 Rare Candies"
            ),
            commands = listOf("give {player} cobblemon:rare_candy 2")
        ),
        RankedMilestone(
            id = "doubles_25_wins",
            type = MilestoneType.WINS,
            requirement = 25,
            displayName = "&bDoubles Challenger",
            displayItem = "minecraft:iron_sword",
            lore = listOf(
                "&7Win 25 ranked doubles matches",
                "",
                "&eReward: &63 Rare Candies + $1,000"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 3",
                "eco give {player} 1000"
            )
        ),
        RankedMilestone(
            id = "doubles_50_wins",
            type = MilestoneType.WINS,
            requirement = 50,
            displayName = "&9Doubles Veteran",
            displayItem = "minecraft:golden_sword",
            lore = listOf(
                "&7Win 50 ranked doubles matches",
                "",
                "&eReward: &65 Rare Candies + $2,500"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 5",
                "eco give {player} 2500"
            )
        ),
        RankedMilestone(
            id = "doubles_100_wins",
            type = MilestoneType.WINS,
            requirement = 100,
            displayName = "&dDoubles Master",
            displayItem = "minecraft:diamond_sword",
            lore = listOf(
                "&7Win 100 ranked doubles matches",
                "",
                "&eReward: &aRandom Shiny Pokemon + $5,000"
            ),
            commands = listOf(
                "pokegive {player} random shiny:true",
                "eco give {player} 5000"
            )
        ),
        RankedMilestone(
            id = "doubles_250_wins",
            type = MilestoneType.WINS,
            requirement = 250,
            displayName = "&5Doubles Legend",
            displayItem = "minecraft:netherite_sword",
            lore = listOf(
                "&7Win 250 ranked doubles matches",
                "",
                "&eReward: &aRandom Legendary + $10,000"
            ),
            commands = listOf(
                "pokegive {player} random legendary:true",
                "eco give {player} 10000"
            )
        ),
        RankedMilestone(
            id = "doubles_500_wins",
            type = MilestoneType.WINS,
            requirement = 500,
            displayName = "&6&l✦ Doubles God ✦",
            displayItem = "minecraft:nether_star",
            lore = listOf(
                "&7Win 500 ranked doubles matches",
                "",
                "&eReward: &bJirachi &7(Mythical) + $25,000"
            ),
            commands = listOf(
                "pokegiveother {player} jirachi",
                "eco give {player} 25000"
            )
        ),
        RankedMilestone(
            id = "doubles_1200_elo",
            type = MilestoneType.ELO,
            requirement = 1200,
            displayName = "&7Bronze Tier",
            displayItem = "minecraft:copper_ingot",
            lore = listOf(
                "&7Reach 1200 ELO in doubles",
                "",
                "&eReward: &6$500"
            ),
            commands = listOf("eco give {player} 500")
        ),
        RankedMilestone(
            id = "doubles_1300_elo",
            type = MilestoneType.ELO,
            requirement = 1300,
            displayName = "&fSilver Tier",
            displayItem = "minecraft:iron_ingot",
            lore = listOf(
                "&7Reach 1300 ELO in doubles",
                "",
                "&eReward: &62 Ability Capsules + $1,000"
            ),
            commands = listOf(
                "give {player} cobblemon:ability_capsule 2",
                "eco give {player} 1000"
            )
        ),
        RankedMilestone(
            id = "doubles_1400_elo",
            type = MilestoneType.ELO,
            requirement = 1400,
            displayName = "&eGold Tier",
            displayItem = "minecraft:gold_ingot",
            lore = listOf(
                "&7Reach 1400 ELO in doubles",
                "",
                "&eReward: &63 Ability Patches + $2,000"
            ),
            commands = listOf(
                "give {player} cobblemon:ability_patch 3",
                "eco give {player} 2000"
            )
        ),
        RankedMilestone(
            id = "doubles_1500_elo",
            type = MilestoneType.ELO,
            requirement = 1500,
            displayName = "&bPlatinum Tier",
            displayItem = "minecraft:diamond",
            lore = listOf(
                "&7Reach 1500 ELO in doubles",
                "",
                "&eReward: &aRandom Pokemon + $3,000"
            ),
            commands = listOf(
                "pokegive {player} random",
                "eco give {player} 3000"
            )
        ),
        RankedMilestone(
            id = "doubles_1600_elo",
            type = MilestoneType.ELO,
            requirement = 1600,
            displayName = "&9Diamond Tier",
            displayItem = "minecraft:diamond_block",
            lore = listOf(
                "&7Reach 1600 ELO in doubles",
                "",
                "&eReward: &aRandom Shiny + $5,000"
            ),
            commands = listOf(
                "pokegive {player} random shiny:true",
                "eco give {player} 5000"
            )
        ),
        RankedMilestone(
            id = "doubles_1800_elo",
            type = MilestoneType.ELO,
            requirement = 1800,
            displayName = "&dMaster Tier",
            displayItem = "minecraft:netherite_ingot",
            lore = listOf(
                "&7Reach 1800 ELO in doubles",
                "",
                "&eReward: &aRandom Legendary + $10,000"
            ),
            commands = listOf(
                "pokegive {player} random legendary:true",
                "eco give {player} 10000"
            )
        ),
        RankedMilestone(
            id = "doubles_2000_elo",
            type = MilestoneType.ELO,
            requirement = 2000,
            displayName = "&6&l★ Grandmaster ★",
            displayItem = "minecraft:nether_star",
            lore = listOf(
                "&7Reach 2000 ELO in doubles",
                "",
                "&eReward: &bShaymin &7(Mythical) + $25,000"
            ),
            commands = listOf(
                "pokegiveother {player} shaymin",
                "eco give {player} 25000"
            )
        )
    ),
    "TRIPLES" to listOf(
        RankedMilestone(
            id = "triples_5_wins",
            type = MilestoneType.WINS,
            requirement = 5,
            displayName = "&7First Steps",
            displayItem = "minecraft:wooden_sword",
            lore = listOf(
                "&7Win 5 ranked triples matches",
                "",
                "&eReward: &61 Rare Candy"
            ),
            commands = listOf("give {player} cobblemon:rare_candy 1")
        ),
        RankedMilestone(
            id = "triples_10_wins",
            type = MilestoneType.WINS,
            requirement = 10,
            displayName = "&eTriples Rookie",
            displayItem = "minecraft:stone_sword",
            lore = listOf(
                "&7Win 10 ranked triples matches",
                "",
                "&eReward: &62 Rare Candies"
            ),
            commands = listOf("give {player} cobblemon:rare_candy 2")
        ),
        RankedMilestone(
            id = "triples_25_wins",
            type = MilestoneType.WINS,
            requirement = 25,
            displayName = "&bTriples Challenger",
            displayItem = "minecraft:iron_sword",
            lore = listOf(
                "&7Win 25 ranked triples matches",
                "",
                "&eReward: &63 Rare Candies + $1,000"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 3",
                "eco give {player} 1000"
            )
        ),
        RankedMilestone(
            id = "triples_50_wins",
            type = MilestoneType.WINS,
            requirement = 50,
            displayName = "&9Triples Veteran",
            displayItem = "minecraft:golden_sword",
            lore = listOf(
                "&7Win 50 ranked triples matches",
                "",
                "&eReward: &65 Rare Candies + $2,500"
            ),
            commands = listOf(
                "give {player} cobblemon:rare_candy 5",
                "eco give {player} 2500"
            )
        ),
        RankedMilestone(
            id = "triples_100_wins",
            type = MilestoneType.WINS,
            requirement = 100,
            displayName = "&dTriples Master",
            displayItem = "minecraft:diamond_sword",
            lore = listOf(
                "&7Win 100 ranked triples matches",
                "",
                "&eReward: &aRandom Shiny Pokemon + $5,000"
            ),
            commands = listOf(
                "pokegive {player} random shiny:true",
                "eco give {player} 5000"
            )
        ),
        RankedMilestone(
            id = "triples_250_wins",
            type = MilestoneType.WINS,
            requirement = 250,
            displayName = "&5Triples Legend",
            displayItem = "minecraft:netherite_sword",
            lore = listOf(
                "&7Win 250 ranked triples matches",
                "",
                "&eReward: &aRandom Legendary + $10,000"
            ),
            commands = listOf(
                "pokegive {player} random legendary:true",
                "eco give {player} 10000"
            )
        ),
        RankedMilestone(
            id = "triples_500_wins",
            type = MilestoneType.WINS,
            requirement = 500,
            displayName = "&6&l✦ Triples God ✦",
            displayItem = "minecraft:nether_star",
            lore = listOf(
                "&7Win 500 ranked triples matches",
                "",
                "&eReward: &bManaphy &7(Mythical) + $25,000"
            ),
            commands = listOf(
                "pokegiveother {player} manaphy",
                "eco give {player} 25000"
            )
        ),
        RankedMilestone(
            id = "triples_1200_elo",
            type = MilestoneType.ELO,
            requirement = 1200,
            displayName = "&7Bronze Tier",
            displayItem = "minecraft:copper_ingot",
            lore = listOf(
                "&7Reach 1200 ELO in triples",
                "",
                "&eReward: &6$500"
            ),
            commands = listOf("eco give {player} 500")
        ),
        RankedMilestone(
            id = "triples_1300_elo",
            type = MilestoneType.ELO,
            requirement = 1300,
            displayName = "&fSilver Tier",
            displayItem = "minecraft:iron_ingot",
            lore = listOf(
                "&7Reach 1300 ELO in triples",
                "",
                "&eReward: &62 Ability Capsules + $1,000"
            ),
            commands = listOf(
                "give {player} cobblemon:ability_capsule 2",
                "eco give {player} 1000"
            )
        ),
        RankedMilestone(
            id = "triples_1400_elo",
            type = MilestoneType.ELO,
            requirement = 1400,
            displayName = "&eGold Tier",
            displayItem = "minecraft:gold_ingot",
            lore = listOf(
                "&7Reach 1400 ELO in triples",
                "",
                "&eReward: &63 Ability Patches + $2,000"
            ),
            commands = listOf(
                "give {player} cobblemon:ability_patch 3",
                "eco give {player} 2000"
            )
        ),
        RankedMilestone(
            id = "triples_1500_elo",
            type = MilestoneType.ELO,
            requirement = 1500,
            displayName = "&bPlatinum Tier",
            displayItem = "minecraft:diamond",
            lore = listOf(
                "&7Reach 1500 ELO in triples",
                "",
                "&eReward: &aRandom Pokemon + $3,000"
            ),
            commands = listOf(
                "pokegive {player} random",
                "eco give {player} 3000"
            )
        ),
        RankedMilestone(
            id = "triples_1600_elo",
            type = MilestoneType.ELO,
            requirement = 1600,
            displayName = "&9Diamond Tier",
            displayItem = "minecraft:diamond_block",
            lore = listOf(
                "&7Reach 1600 ELO in triples",
                "",
                "&eReward: &aRandom Shiny + $5,000"
            ),
            commands = listOf(
                "pokegive {player} random shiny:true",
                "eco give {player} 5000"
            )
        ),
        RankedMilestone(
            id = "triples_1800_elo",
            type = MilestoneType.ELO,
            requirement = 1800,
            displayName = "&dMaster Tier",
            displayItem = "minecraft:netherite_ingot",
            lore = listOf(
                "&7Reach 1800 ELO in triples",
                "",
                "&eReward: &aRandom Legendary + $10,000"
            ),
            commands = listOf(
                "pokegive {player} random legendary:true",
                "eco give {player} 10000"
            )
        ),
        RankedMilestone(
            id = "triples_2000_elo",
            type = MilestoneType.ELO,
            requirement = 2000,
            displayName = "&6&l★ Grandmaster ★",
            displayItem = "minecraft:nether_star",
            lore = listOf(
                "&7Reach 2000 ELO in triples",
                "",
                "&eReward: &bDiancie &7(Mythical) + $25,000"
            ),
            commands = listOf(
                "pokegiveother {player} diancie",
                "eco give {player} 25000"
            )
        )
    )
)
