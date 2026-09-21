package com.gashi.cobbleranked.presentation.gui.screen

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.feature.cosmetics.CosmeticService
import com.gashi.cobbleranked.feature.cosmetics.PurchaseResult
import com.gashi.cobbleranked.infrastructure.config.model.CosmeticEffect
import com.gashi.cobbleranked.infrastructure.config.model.CosmeticTrigger
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.integration.economy.SccBridge
import com.gashi.cobbleranked.presentation.gui.SimpleGui
import com.gashi.cobbleranked.presentation.gui.createGuiItem
import com.gashi.cobbleranked.presentation.util.SoundUtil
import kotlinx.coroutines.launch
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text

/**
 * Cosmetic display names / lore come from cosmetics.yaml as RAW text with `&` colour codes — they
 * are NOT lang keys, so they must be colourised directly instead of looked up via LangService.
 */
private fun colorRaw(s: String): String = s.replace('&', '§')

/**
 * Cosmetic effect shop. Effects are grouped by trigger; one may be equipped per trigger.
 *
 * Buying goes through [CosmeticBuyConfirmGui] — the DittoParty rule: never charge on a single click.
 */
class CosmeticsGui(
    private val player: ServerPlayerEntity,
    private var trigger: CosmeticTrigger = CosmeticTrigger.KO
) : SimpleGui(LangService.getColored("cosmetics_gui_title"), 6) {

    private val contentSlots: List<Int> = (10..16) + (19..25) + (28..34)
    private var unlocked: Set<String> = emptySet()
    private var equipped: Set<String> = emptySet()

    init {
        loadItems()
        refreshAsync()
    }

    private fun refreshAsync() {
        guiScope.launch {
            unlocked = try { CosmeticService.availableToEquip(player.uuid) } catch (e: Exception) { emptySet() }
            equipped = try { ServiceLocator.cosmeticRepository.findEquipped(player.uuid) } catch (e: Exception) { emptySet() }
            ServiceLocator.server?.execute { if (!player.isRemoved) loadItems() }
        }
    }

    private fun loadItems() {
        clearItems()
        fillBorder(createGuiItem("minecraft:gray_stained_glass_pane").apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(" "))
        })

        // Header: what this is + SCC balance.
        val balance = SccBridge.balance(player.uuid)
        val balanceText = if (balance < 0) LangService.getColored("cosmetics_balance_unknown") else "&b$balance"
        setItem(4, createGuiItem("minecraft:nether_star").apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("cosmetics_gui_header")))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("cosmetics_gui_header_lore")),
                Text.empty(),
                Text.literal(LangService.getColored("cosmetics_balance", "{scc_balance}" to balanceText))
            )))
        })

        // Effects of the selected category.
        val effects = ServiceLocator.config.cosmetics.byTrigger(trigger)
        effects.take(contentSlots.size).forEachIndexed { index, effect ->
            setItem(contentSlots[index], effectItem(effect, balance)) { onEffectClick(effect) }
        }

        // Category toggle.
        setItem(48, createGuiItem("minecraft:compass").apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(
                LangService.getColored("cosmetics_category_toggle", "{category}" to categoryName(trigger))
            ))
            set(DataComponentTypes.LORE, LoreComponent(
                CosmeticTrigger.entries.map { t ->
                    val prefix = if (t == trigger) LangService.getColored("gui_selector_current")
                    else LangService.getColored("gui_selector_other")
                    Text.literal("$prefix${categoryName(t)}")
                } + listOf(Text.empty(), Text.literal(LangService.getColored("cosmetics_category_toggle_click")))
            ))
        }) {
            SoundUtil.playButtonClick(player)
            val all = CosmeticTrigger.entries
            trigger = all[(all.indexOf(trigger) + 1) % all.size]
            loadItems()
        }

        // Unequip current category.
        setItem(50, createGuiItem("minecraft:barrier").apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("cosmetics_unequip")))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("cosmetics_unequip_lore", "{category}" to categoryName(trigger)))
            )))
        }) {
            SoundUtil.playButtonClick(player)
            guiScope.launch {
                CosmeticService.unequip(player.uuid, trigger)
                refreshAsync()
            }
        }

        // Back to the ranked menu.
        setItem(45, createGuiItem("minecraft:arrow").apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("gui_back_button")))
        }) {
            SoundUtil.playButtonClick(player)
            allowClose()
            close(player)
            RankedGui(player).open()
        }
    }

    private fun effectItem(effect: CosmeticEffect, balance: Int): ItemStack {
        val isUnlocked = effect.id in unlocked || effect.priceScc <= 0
        val isEquipped = effect.id in equipped
        val stack = if (isUnlocked) createGuiItem(effect.icon, effect.customModelData)
        else ItemStack(Items.GRAY_DYE)

        stack.set(DataComponentTypes.CUSTOM_NAME, Text.literal(colorRaw(effect.displayName)))
        if (isEquipped) stack.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true)

        val lore = mutableListOf<Text>()
        effect.lore.forEach { lore.add(Text.literal(colorRaw(it))) }
        lore.add(Text.empty())
        when {
            isEquipped -> lore.add(Text.literal(LangService.getColored("cosmetics_state_equipped")))
            isUnlocked -> lore.add(Text.literal(LangService.getColored("cosmetics_state_owned_click_equip")))
            !effect.purchasable -> lore.add(Text.literal(LangService.getColored("cosmetics_state_retired")))
            !SccBridge.available -> lore.add(Text.literal(LangService.getColored("cosmetics_state_shop_unavailable")))
            else -> {
                lore.add(Text.literal(LangService.getColored("cosmetics_price", "{price}" to effect.priceScc.toString())))
                // Tell the player up-front whether they can actually afford it (balance < 0 = unknown).
                if (balance in 0 until effect.priceScc) {
                    lore.add(Text.literal(LangService.getColored("cosmetics_cannot_afford",
                        "{missing}" to (effect.priceScc - balance).toString())))
                } else {
                    lore.add(Text.literal(LangService.getColored("cosmetics_click_to_buy")))
                }
            }
        }
        stack.set(DataComponentTypes.LORE, LoreComponent(lore))
        return stack
    }

    private fun onEffectClick(effect: CosmeticEffect) {
        val isUnlocked = effect.id in unlocked || effect.priceScc <= 0
        if (isUnlocked) {
            SoundUtil.playButtonClick(player)
            guiScope.launch {
                CosmeticService.equip(player.uuid, effect)
                ServiceLocator.server?.execute {
                    if (!player.isRemoved) {
                        player.sendMessage(LangService.getText("cosmetics_equipped",
                            "{effect}" to colorRaw(effect.displayName)))
                    }
                }
                refreshAsync()
            }
            return
        }
        if (!effect.purchasable || !SccBridge.available) {
            SoundUtil.playError(player)
            player.sendMessage(LangService.getText("cosmetics_shop_unavailable"))
            return
        }
        // Never charge on a single click — confirm first.
        SoundUtil.playButtonClick(player)
        allowClose()
        close(player)
        CosmeticBuyConfirmGui(player, effect, trigger).open()
    }

    private fun categoryName(t: CosmeticTrigger): String = LangService.getColored(
        when (t) {
            CosmeticTrigger.KO -> "cosmetics_category_ko"
            CosmeticTrigger.VICTORY -> "cosmetics_category_victory"
            CosmeticTrigger.TRANSFORM -> "cosmetics_category_transform"
            CosmeticTrigger.ENTRANCE -> "cosmetics_category_entrance"
        }
    )

    fun open() = open(player)
}

/**
 * Purchase confirmation — mirrors DittoParty's BuyEventMenu so nobody pays by accident.
 * The SCC charge happens ONLY behind the green confirm button.
 */
class CosmeticBuyConfirmGui(
    private val player: ServerPlayerEntity,
    private val effect: CosmeticEffect,
    private val backTo: CosmeticTrigger
) : SimpleGui(LangService.getColored("cosmetics_confirm_title"), 3) {

    init {
        loadItems()
    }

    private fun loadItems() {
        clearItems()
        fillBorder(createGuiItem("minecraft:gray_stained_glass_pane").apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(" "))
        })

        val balance = SccBridge.balance(player.uuid)
        val balanceText = if (balance < 0) LangService.getColored("cosmetics_balance_unknown") else "&b$balance"

        setItem(13, createGuiItem(effect.icon, effect.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(colorRaw(effect.displayName)))
            set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true)
            set(DataComponentTypes.LORE, LoreComponent(
                effect.lore.map { Text.literal(colorRaw(it)) } + listOf(
                    Text.empty(),
                    Text.literal(LangService.getColored("cosmetics_price", "{price}" to effect.priceScc.toString())),
                    Text.literal(LangService.getColored("cosmetics_balance", "{scc_balance}" to balanceText))
                )
            ))
        })

        setItem(11, createGuiItem("minecraft:lime_concrete").apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("cosmetics_confirm_buy")))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("cosmetics_confirm_buy_lore", "{price}" to effect.priceScc.toString()))
            )))
        }) {
            allowClose()
            close(player)
            buy()
        }

        setItem(15, createGuiItem("minecraft:red_concrete").apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("cosmetics_cancel")))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("cosmetics_cancel_lore"))
            )))
        }) {
            SoundUtil.playButtonClick(player)
            allowClose()
            close(player)
            CosmeticsGui(player, backTo).open()
        }
    }

    private fun buy() {
        guiScope.launch {
            val result = CosmeticService.purchase(player.uuid, effect)
            // Auto-equip a fresh purchase — that is what the player expects to happen.
            if (result is PurchaseResult.Success) CosmeticService.equip(player.uuid, effect)

            ServiceLocator.server?.execute {
                if (player.isRemoved) return@execute
                when (result) {
                    is PurchaseResult.Success -> {
                        SoundUtil.playButtonClick(player)
                        player.sendMessage(LangService.getText("cosmetics_buy_success",
                            "{effect}" to colorRaw(effect.displayName),
                            "{price}" to effect.priceScc.toString()))
                    }
                    is PurchaseResult.AlreadyOwned -> {
                        player.sendMessage(LangService.getText("cosmetics_buy_already_owned"))
                    }
                    is PurchaseResult.Insufficient -> {
                        SoundUtil.playError(player)
                        player.sendMessage(LangService.getText("cosmetics_buy_insufficient",
                            "{price}" to result.price.toString(),
                            "{scc_balance}" to (if (result.balance < 0) "?" else result.balance.toString())))
                    }
                    is PurchaseResult.Unavailable -> {
                        SoundUtil.playError(player)
                        player.sendMessage(LangService.getText("cosmetics_shop_unavailable"))
                    }
                    is PurchaseResult.Failed -> {
                        SoundUtil.playError(player)
                        player.sendMessage(LangService.getText(
                            if (result.refunded) "cosmetics_buy_failed_refunded" else "cosmetics_buy_failed_no_refund",
                            "{price}" to result.price.toString()
                        ))
                    }
                }
                CosmeticsGui(player, backTo).open()
            }
        }
    }

    fun open() = open(player)
}
