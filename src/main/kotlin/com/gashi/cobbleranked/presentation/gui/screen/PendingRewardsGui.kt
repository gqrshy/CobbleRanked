package com.gashi.cobbleranked.presentation.gui.screen

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.mission.MilestoneType
import com.gashi.cobbleranked.core.model.player.FormatStats
import com.gashi.cobbleranked.core.model.reward.PendingReward
import com.gashi.cobbleranked.infrastructure.config.model.RankedMilestone
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.SimpleGui
import com.gashi.cobbleranked.presentation.util.SoundUtil
import kotlinx.coroutines.launch
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import java.util.concurrent.ConcurrentHashMap

/**
 * Single mailbox-style GUI for every claimable reward the player still has pending.
 *
 * Three reward families are unified here so the player never needs to leave to a
 * second screen:
 *   - Rank tier rewards  (rows persisted in `pending_rewards`, claimed=false)
 *   - Season placement rewards  (same table, id prefix `season_`)
 *   - Milestone rewards  (still backed by `player_milestones`, claim status read via
 *     MissionRepository; surfaced here as virtual entries so all three claim flows
 *     share the same UX)
 *
 * Layout — 6 rows:
 *   row 1: border + player head + page indicator
 *   rows 2-5: up to 28 reward icons (paginated, 28 per page)
 *   row 6: back / view-progression / prev-page / claim-all / next-page / close
 *
 * Claim semantics:
 *   - rank + season → `RewardManager.claimReward` (atomic SQL UPDATE)
 *   - milestone → `RewardManager.claimMilestone` (atomic via MissionRepository)
 *   - both routes are idempotent — re-clicking after success or in a race is a no-op
 */
class PendingRewardsGui(
    private val player: ServerPlayerEntity,
    private var currentPage: Int = 0
) : SimpleGui(
    LangService.getColored("pending_rewards_gui_title"),
    rows = 6
) {

    /** All in-progress claims keyed by reward-id, to suppress duplicate fires from rapid clicks. */
    private val claimingNow = ConcurrentHashMap.newKeySet<String>()

    /**
     * Backing model for both real and synthetic rewards. A real reward already lives in
     * the pending_rewards table; a synthetic milestone entry is created on the fly from
     * the player's stats vs. config and routes claims through MissionRepository instead.
     */
    private sealed class ClaimItem {
        abstract val key: String
        abstract val displayName: String
        abstract val subtitle: String?
        /**
         * Human-readable lore lines that describe what the reward gives.
         * Sourced from `lore:` field in rewards.yaml when present; otherwise this is
         * an empty list and the GUI falls back to a compact command summary so the
         * player still sees something useful.
         */
        abstract val configLore: List<String>
        abstract val icon: net.minecraft.item.Item

        data class Real(
            val reward: PendingReward,
            override val displayName: String,
            override val subtitle: String?,
            override val configLore: List<String>,
            override val icon: net.minecraft.item.Item
        ) : ClaimItem() {
            override val key: String get() = reward.id
        }

        data class Milestone(
            val format: BattleFormat,
            val milestone: RankedMilestone,
            override val displayName: String,
            override val subtitle: String?,
            override val configLore: List<String>,
            override val icon: net.minecraft.item.Item
        ) : ClaimItem() {
            override val key: String get() = "milestone_${format.name}_${milestone.id}"
        }
    }

    /** Slots dedicated to reward icons (28 inner slots across rows 2-5). */
    private val contentSlots: List<Int> =
        (10..16) + (19..25) + (28..34) + (37..43)

    /** All items currently loaded; refreshed on every loadItems() pass. */
    private var allItems: List<ClaimItem> = emptyList()

    init {
        // Defensive: clear stale restriction so reward-claim clicks aren't silently swallowed
        // by InventoryClickMixin when a previous queue/arena session leaked a restriction.
        cleanupStaleRestrictions()
        loadItems()
    }

    private fun cleanupStaleRestrictions() {
        if (com.gashi.cobbleranked.feature.restriction.StaleRestriction.clearIfStale(player.uuid)) {
            CobbleRankedMod.logger.info("[PendingRewardsGui] Cleared stale restriction for ${player.uuid}")
        }
    }

    private fun loadItems() {
        clearItems()
        fillBorder(borderPane())
        setItem(4, headerItem())

        // Show a placeholder counter immediately; replaced once async load completes.
        setItem(49, paperItem(LangService.getColored("pending_rewards_loading"), LangService.getColored("pending_rewards_loading_lore")))

        guiScope.launch {
            val items = loadAllItemsAsync()
            ServiceLocator.server?.execute {
                allItems = items
                clampPage()
                renderPage()
            }
        }
    }

    /**
     * Build the unified list of claim items (rank rewards + season rewards + claimable
     * milestones). Network/DB work happens here so the GUI thread stays responsive.
     */
    private suspend fun loadAllItemsAsync(): List<ClaimItem> {
        val out = mutableListOf<ClaimItem>()

        // ---- Pending DB rows (rank + season) ----
        val pending = try {
            ServiceLocator.rewardManager?.getPendingRewards(player.uuid).orEmpty()
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[PendingRewardsGui] Failed to load pending rewards: ${e.message}", e)
            emptyList()
        }
        for (reward in pending) {
            val meta = describePersistedReward(reward) ?: continue
            out += ClaimItem.Real(reward, meta.displayName, meta.subtitle, meta.lore, meta.icon)
        }

        // ---- Milestones eligible for claim ----
        try {
            out += loadClaimableMilestonesAsync()
        } catch (e: Exception) {
            CobbleRankedMod.logger.error("[PendingRewardsGui] Failed to load milestones: ${e.message}", e)
        }

        return out
    }

    private suspend fun loadClaimableMilestonesAsync(): List<ClaimItem> {
        val seasonName = ServiceLocator.seasonManager?.currentSeason?.name ?: return emptyList()
        val claimed = ServiceLocator.missionRepository.getClaimedMilestones(player.uuid)
        val result = mutableListOf<ClaimItem>()
        for (format in BattleFormat.enabledFormats().filter { !it.isRandomBattle }) {
            val milestones = ServiceLocator.config.rewards.getMilestonesForFormat(format)
            if (milestones.isEmpty()) continue
            val stats = ServiceLocator.formatStatsRepository.find(player.uuid, format, seasonName)
            for (m in milestones) {
                if (claimed.contains(m.id)) continue
                val current = currentValueFor(stats, m.type)
                if (current < m.requirement) continue
                val meta = describeMilestone(format, m)
                result += ClaimItem.Milestone(format, m, meta.displayName, meta.subtitle, meta.lore, meta.icon)
            }
        }
        return result
    }

    private fun currentValueFor(stats: FormatStats?, type: MilestoneType): Int = when (type) {
        MilestoneType.MATCHES -> stats?.matches ?: 0
        MilestoneType.WINS -> stats?.wins ?: 0
        // FIX: honour rankRewardsUseHighestElo, exactly like RewardManager.claimMilestone(). The
        // display previously used CURRENT elo while the claim check used max(current, highest),
        // so after an ELO dip the GUI would HIDE milestones the player had already legitimately
        // earned (e.g. only the 1200 doubles milestone showing despite a 2000 peak). Keeping both
        // sides consistent means "what you see is what you can claim".
        MilestoneType.ELO -> {
            val cur = stats?.elo ?: FormatStats.DEFAULT_ELO
            val high = stats?.highestElo ?: FormatStats.DEFAULT_ELO
            if (ServiceLocator.config.rewards.rankRewardsUseHighestElo) maxOf(cur, high) else cur
        }
    }

    // ------------------------------------------------------------------
    //  Page math + rendering
    // ------------------------------------------------------------------

    private fun pageCount(): Int =
        if (allItems.isEmpty()) 1 else ((allItems.size - 1) / contentSlots.size) + 1

    private fun clampPage() {
        val maxPage = pageCount() - 1
        if (currentPage < 0) currentPage = 0
        if (currentPage > maxPage) currentPage = maxPage
    }

    private fun renderPage() {
        // Clear only the content area; keep border + already-rendered header in place.
        for (slot in contentSlots) inventory.setStack(slot, ItemStack.EMPTY)
        for ((sIndex, _) in contentSlots.withIndex()) clickHandlers.remove(contentSlots[sIndex])

        val pageStart = currentPage * contentSlots.size
        val pageEnd = (pageStart + contentSlots.size).coerceAtMost(allItems.size)
        val visible = if (pageStart < allItems.size) allItems.subList(pageStart, pageEnd) else emptyList()

        visible.forEachIndexed { idx, item ->
            val slot = contentSlots[idx]
            setItem(slot, rewardItem(item)) { event ->
                onClaimClick(event.slot, item)
            }
        }

        renderFooter(visible.isNotEmpty(), allItems.size)
    }

    private fun renderFooter(hasClaimable: Boolean, totalCount: Int) {
        // Slot 45 — back to RankedGui.
        setItem(45, navItem(Items.ARROW, LangService.getColored("pending_rewards_back"))) {
            SoundUtil.playButtonBack(player)
            allowClose()
            close(player)
            RankedGui(player).open()
        }

        // Slot 46 — view classic RewardGui (progression).
        setItem(46, navItem(Items.ENDER_EYE, LangService.getColored("pending_rewards_view_progression"))) {
            SoundUtil.playButtonClick(player)
            allowClose()
            close(player)
            RewardGui(player).open()
        }

        // Slot 48 — previous page (hidden as gray pane if only one page).
        val maxPage = pageCount() - 1
        if (maxPage > 0 && currentPage > 0) {
            setItem(48, navItem(Items.SPECTRAL_ARROW,
                LangService.getColored("pending_rewards_prev_page", "{page}" to (currentPage).toString()))
            ) {
                SoundUtil.playPageTurn(player)
                currentPage--
                clampPage()
                renderPage()
            }
        } else {
            setItem(48, borderPane())
        }

        // Slot 49 — counter / page indicator.
        val countText = LangService.getColored(
            "pending_rewards_counter_paged",
            "{count}" to totalCount.toString(),
            "{page}" to (currentPage + 1).toString(),
            "{pages}" to pageCount().toString()
        )
        setItem(49, paperItem(countText, LangService.getColored("pending_rewards_counter_lore")))

        // Slot 50 — next page.
        if (maxPage > 0 && currentPage < maxPage) {
            setItem(50, navItem(Items.SPECTRAL_ARROW,
                LangService.getColored("pending_rewards_next_page", "{page}" to (currentPage + 2).toString()))
            ) {
                SoundUtil.playPageTurn(player)
                currentPage++
                clampPage()
                renderPage()
            }
        } else {
            setItem(50, borderPane())
        }

        // Slot 51 — claim all (current page only? no, ALL claimable across pages).
        val claimAllItem = ItemStack(if (totalCount > 0) Items.NETHER_STAR else Items.GRAY_DYE).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(
                if (totalCount > 0) LangService.getColored("pending_rewards_claim_all")
                else LangService.getColored("pending_rewards_claim_all_empty")
            ))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("pending_rewards_claim_all_lore"))
            )))
            if (totalCount > 0) set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true)
        }
        setItem(51, claimAllItem) {
            if (totalCount > 0) onClaimAll(allItems.toList())
            else SoundUtil.playError(player)
        }

        // Slot 53 — close.
        setItem(53, navItem(Items.BARRIER, LangService.getColored("pending_rewards_close"))) {
            SoundUtil.playButtonCancel(player)
            allowClose()
            close(player)
        }
    }

    // ------------------------------------------------------------------
    //  Item builders
    // ------------------------------------------------------------------

    private fun borderPane(): ItemStack =
        ItemStack(Items.GRAY_STAINED_GLASS_PANE).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.empty())
        }

    private fun headerItem(): ItemStack = ItemStack(Items.PLAYER_HEAD).apply {
        set(DataComponentTypes.PROFILE, net.minecraft.component.type.ProfileComponent(player.gameProfile))
        set(DataComponentTypes.CUSTOM_NAME, Text.literal(
            LangService.getColored("pending_rewards_header_title", "{player_name}" to player.name.string)
        ))
        set(DataComponentTypes.LORE, LoreComponent(listOf(
            Text.literal(LangService.getColored("pending_rewards_header_subtitle"))
        )))
    }

    private fun navItem(item: net.minecraft.item.Item, name: String): ItemStack =
        ItemStack(item).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(name))
        }

    private fun paperItem(name: String, lore: String): ItemStack = ItemStack(Items.PAPER).apply {
        set(DataComponentTypes.CUSTOM_NAME, Text.literal(name))
        set(DataComponentTypes.LORE, LoreComponent(listOf(Text.literal(lore))))
    }

    private fun rewardItem(item: ClaimItem): ItemStack {
        val stack = ItemStack(item.icon).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(item.displayName))
            set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true)
        }

        val lore = mutableListOf<Text>()
        lore.add(Text.literal(LangService.getColored("reward_gui_header_separator")))
        item.subtitle?.let { lore.add(Text.literal(it)) }
        if (item.subtitle != null) lore.add(Text.empty())

        lore.add(Text.literal(LangService.getColored("pending_rewards_lore_rewards_header")))

        // Prefer configured `lore:` (human-readable descriptions). Fall back to a compact
        // command summary only when no lore was authored — keeps the GUI useful even for
        // a half-configured reward.
        if (item.configLore.isNotEmpty()) {
            item.configLore.forEach { line ->
                // Filter out separator-style lines (empty or pure ━━━) but keep meaningful blanks
                lore.add(Text.literal(translateColorCodes(line)))
            }
        } else {
            // Fallback: show commands abbreviated.
            val commands = when (item) {
                is ClaimItem.Real -> item.reward.commands
                is ClaimItem.Milestone -> item.milestone.commands
            }
            commands.take(8).forEach { cmd ->
                lore.add(Text.literal("§f• §7${summariseCommand(cmd)}"))
            }
            if (commands.size > 8) {
                lore.add(Text.literal(LangService.getColored("pending_rewards_lore_more",
                    "{count}" to (commands.size - 8).toString())))
            }
        }

        lore.add(Text.empty())
        lore.add(Text.literal(LangService.getColored("pending_rewards_lore_click_claim")))
        lore.add(Text.literal(LangService.getColored("reward_gui_header_separator")))
        stack.set(DataComponentTypes.LORE, LoreComponent(lore))
        return stack
    }

    /** Convert raw `&x` color codes (Minecraft legacy) to actual §-prefixed colors. */
    private fun translateColorCodes(input: String): String = input.replace("&", "§")

    private fun summariseCommand(cmd: String): String {
        val stripped = cmd.trim().removePrefix("/")
        return if (stripped.length > 50) stripped.substring(0, 47) + "..." else stripped
    }

    // ------------------------------------------------------------------
    //  Reward metadata derivation
    // ------------------------------------------------------------------

    private data class RewardMeta(
        val icon: net.minecraft.item.Item,
        val displayName: String,
        val subtitle: String?,
        /** Pre-formatted lore lines from rewards.yaml (already colour-coded). May be empty. */
        val lore: List<String> = emptyList()
    )

    /** Decide which icon + label to use for a row that lives in `pending_rewards`. */
    private fun describePersistedReward(reward: PendingReward): RewardMeta? {
        return when {
            reward.id.startsWith("rank_") -> describeRankReward(reward)
            reward.id.startsWith("season_") -> describeSeasonReward(reward)
            reward.rewardType == com.gashi.cobbleranked.feature.reward.EntregaPremios.TIPO -> RewardMeta(
                icon = Items.CHEST,
                displayName = "§eObjetos guardados",
                subtitle = "§7No cabían en tu inventario",
                lore = reward.commands.mapNotNull { com.gashi.cobbleranked.feature.reward.EntregaPremios.leer(it) }
                    .map { "§f${it.cantidad}× §7${it.item.substringAfter(':').replace('_', ' ')}" }
            )
            else -> describeGenericReward(reward)
        }
    }

    private fun describeRankReward(reward: PendingReward): RewardMeta {
        val tier = extractTierFromRankId(reward.id, reward.seasonName)
        val cfg = ServiceLocator.config.rewards.rankRewards[tier]
        val pretty = ServiceLocator.config.elo.rankTiers
            .firstOrNull { it.name.equals(tier, ignoreCase = true) }?.displayName
            ?: cfg?.tier
            ?: tier
        // RankRewardData has no `lore` field; surface mailMessage so the player sees
        // the configured congratulation text instead of raw commands.
        val lore = cfg?.mailMessage?.takeIf { it.isNotBlank() }?.let { listOf(it) } ?: emptyList()
        return RewardMeta(
            icon = Items.GOLDEN_APPLE,
            displayName = LangService.getColored("pending_rewards_rank_name", "{tier}" to pretty),
            subtitle = LangService.getColored("pending_rewards_rank_subtitle", "{season}" to reward.seasonName),
            lore = lore
        )
    }

    private fun describeSeasonReward(reward: PendingReward): RewardMeta {
        val withoutPrefix = reward.id.removePrefix("season_")
        val format = withoutPrefix.substringBefore("_")
        val afterFormat = withoutPrefix.substringAfter("_")
        val seasonRewardId = afterFormat.substringBefore("_${reward.seasonName}_")
            .ifEmpty { afterFormat.substringBeforeLast("_") }
        val cfg = ServiceLocator.config.rewards.seasonRewards[format]?.find { it.id == seasonRewardId }
        val display = cfg?.displayName ?: seasonRewardId
        return RewardMeta(
            icon = Items.NETHER_STAR,
            displayName = display,
            subtitle = LangService.getColored("pending_rewards_season_subtitle",
                "{format}" to format,
                "{season}" to reward.seasonName),
            lore = cfg?.lore.orEmpty()
        )
    }

    private fun describeGenericReward(reward: PendingReward): RewardMeta {
        return RewardMeta(
            icon = Items.CHEST,
            displayName = LangService.getColored("pending_rewards_generic_name",
                "{type}" to reward.rewardType),
            subtitle = LangService.getColored("pending_rewards_generic_subtitle",
                "{season}" to reward.seasonName)
        )
    }

    /** Synthesised milestone — read from config + player stats, not from pending_rewards. */
    private fun describeMilestone(format: BattleFormat, m: RankedMilestone): RewardMeta {
        // Try to pick an icon from the milestone's own displayItem when it parses as a vanilla item id.
        val icon = try {
            val raw = m.displayItem
            val id = if (":" in raw) {
                val parts = raw.split(":")
                net.minecraft.util.Identifier.of(parts[0].lowercase(), parts[1].lowercase())
            } else {
                net.minecraft.util.Identifier.of("minecraft", raw.lowercase())
            }
            net.minecraft.registry.Registries.ITEM.getOrEmpty(id).orElse(Items.EXPERIENCE_BOTTLE)
        } catch (_: Exception) {
            Items.EXPERIENCE_BOTTLE
        }
        return RewardMeta(
            icon = icon,
            displayName = LangService.getColored("pending_rewards_milestone_name",
                "{name}" to m.displayName),
            subtitle = LangService.getColored("pending_rewards_milestone_subtitle",
                "{format}" to format.displayName,
                "{type}" to m.type.name,
                "{requirement}" to m.requirement.toString()),
            lore = m.lore
        )
    }

    private fun extractTierFromRankId(rewardId: String, seasonName: String): String {
        val withoutPrefix = rewardId.removePrefix("rank_")
        val anchor = "_${seasonName}_"
        val idx = withoutPrefix.indexOf(anchor)
        return if (idx > 0) withoutPrefix.substring(0, idx) else withoutPrefix.substringBefore("_")
    }

    // ------------------------------------------------------------------
    //  Click handling
    // ------------------------------------------------------------------

    private fun onClaimClick(slot: Int, item: ClaimItem) {
        CobbleRankedMod.logger.info("[PendingRewardsGui] Click received: slot=$slot key=${item.key} player=${player.uuid} type=${item::class.simpleName}")
        if (!claimingNow.add(item.key)) {
            CobbleRankedMod.logger.info("[PendingRewardsGui] Click ignored — already claiming ${item.key}")
            SoundUtil.playError(player)
            return
        }
        SoundUtil.playButtonClick(player)
        setItem(slot, claimingPlaceholder())

        // Use ServiceLocator.modScope instead of guiScope so the claim still completes if the
        // player closes the GUI mid-claim (guiScope cancels on close, modScope outlives it).
        ServiceLocator.modScope.launch {
            val claimed = try {
                val result = claimItem(item)
                CobbleRankedMod.logger.info("[PendingRewardsGui] Claim result for ${item.key}: $result")
                result
            } catch (e: Exception) {
                CobbleRankedMod.logger.error("[PendingRewardsGui] Claim threw for ${item.key}: ${e.message}", e)
                false
            } finally {
                claimingNow.remove(item.key)
            }

            ServiceLocator.server?.execute {
                if (claimed) {
                    SoundUtil.playRewardClaim(player)
                    // FIX (audit B7): refresh the WHOLE GUI rather than patching a single slot.
                    // Between the click and the result, pagination may have shifted and `slot`
                    // could now point at a different reward. A full reload is the safe path.
                } else {
                    SoundUtil.playError(player)
                }
                loadItems()
            }
        }
    }

    private suspend fun claimItem(item: ClaimItem): Boolean {
        val rewardManager = ServiceLocator.rewardManager ?: return false
        return when (item) {
            is ClaimItem.Real -> rewardManager.claimReward(player, item.reward.id)
            is ClaimItem.Milestone -> rewardManager.claimMilestone(player, item.format, item.milestone.id)
        }
    }

    private fun onClaimAll(items: List<ClaimItem>) {
        SoundUtil.playButtonConfirm(player)
        // modScope outlives GUI close — bulk claim continues even if player exits.
        ServiceLocator.modScope.launch {
            var ok = 0
            for (item in items) {
                if (!claimingNow.add(item.key)) continue
                val success = try {
                    claimItem(item)
                } catch (e: Exception) {
                    CobbleRankedMod.logger.error("[PendingRewardsGui] Bulk claim failed for ${item.key}: ${e.message}", e)
                    false
                } finally {
                    claimingNow.remove(item.key)
                }
                if (success) ok++
            }
            ServiceLocator.server?.execute {
                if (ok > 0) {
                    SoundUtil.playRewardClaim(player)
                    player.sendMessage(LangService.getText("pending_rewards_claimed_all", "{count}" to ok.toString()))
                } else {
                    SoundUtil.playError(player)
                }
                loadItems()
            }
        }
    }

    private fun claimingPlaceholder(): ItemStack =
        ItemStack(Items.LIGHT_GRAY_DYE).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("pending_rewards_claiming")))
        }

    private fun claimedPlaceholder(): ItemStack =
        ItemStack(Items.LIME_DYE).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("pending_rewards_claimed")))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("pending_rewards_claimed_lore"))
            )))
        }

    fun open() {
        open(player)
    }
}
