package com.gashi.cobbleranked.presentation.gui.screen

import com.cobblemon.mod.common.item.PokemonItem
import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.SimpleGui
import com.gashi.cobbleranked.presentation.gui.createGuiItem
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.server.network.ServerPlayerEntity
import com.gashi.cobbleranked.presentation.util.SoundUtil
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * GUI for selecting lead Pokemon before battle.
 * Singles: 1 lead, Doubles: 2 leads, Triples: 3 leads
 */
class LeadSelectionGui(
    private val player: ServerPlayerEntity,
    private val opponentUuid: UUID,
    private val selectedPokemon: List<Pokemon>,
    private val format: BattleFormat
) : SimpleGui(LangService.getColored("lead_selection_title"), GuiConfigLoader.getLeadSelectionGuiConfig().rows) {

    private val config get() = ServiceLocator.config.battle
    private val guiConfig get() = GuiConfigLoader.getLeadSelectionGuiConfig()
    private val timeoutSeconds get() = config.timers.leadSelectionSeconds
    private val leadPokemons = mutableListOf<Pokemon>()
    // Clamp to the actual team size: if the incoming team is smaller than the format's lead count
    // (short team from a misconfig, or selectCount < leadCount), asking for more leads than the team
    // contains means the Confirm button never enables and only a partial auto-select can proceed.
    private val maxLeads = (when (format) {
        BattleFormat.SINGLES, BattleFormat.RANDOM_SINGLES -> 1
        BattleFormat.DOUBLES, BattleFormat.RANDOM_DOUBLES -> 2
        BattleFormat.TRIPLES, BattleFormat.RANDOM_TRIPLES -> 3
    }).coerceAtMost(selectedPokemon.size).coerceAtLeast(1)

    private var isReady = false
    private var remainingSeconds = ServiceLocator.config.battle.timers.leadSelectionSeconds
    private var timerJob: Job? = null

    // Pokemon slots: dynamic layout based on team size
    private val pokemonSlots get() = guiConfig.getPokemonSlots(selectedPokemon.size)
    private val readySlot get() = guiConfig.buttons.ready.slot
    private val infoSlot get() = guiConfig.buttons.info.slot

    init {
        activeGuis[player.uuid] = this
        loadItems()
        startTimeout()
    }

    // ---- FancyMenu view (RankedMenu): same lead state, drawn by the client's FancyMenu screen ----
    @Volatile internal var enMenu = false
    internal val formatoMenu get() = format
    internal val rivalMenu: UUID get() = opponentUuid
    internal val segundosMenu get() = remainingSeconds
    internal val totalMenu get() = timeoutSeconds
    internal val maxMenu get() = maxLeads
    internal val equipoMenu: List<Pokemon> get() = selectedPokemon

    /** Toggle one Pokémon of the selected team as lead, found by UUID (same rules as the chest click). */
    internal fun elegirDesdeMenu(uuid: UUID) {
        if (isReady) return
        val pokemon = selectedPokemon.firstOrNull { it.uuid == uuid } ?: return
        toggleSelection(pokemon)
        loadItems()
    }

    internal fun confirmarDesdeMenu() {
        if (!isReady && leadPokemons.size >= maxLeads) confirmSelection()
    }

    override fun canPlayerClose(player: ServerPlayerEntity): Boolean = isReady

    private fun loadItems() {
        clearItems()
        updateTimerDisplay()

        // Get level cap from season preset
        val levelCap = ServiceLocator.seasonManager?.currentPreset?.getFormat(format)?.levelCap ?: 0

        // Pokemon slots
        selectedPokemon.take(pokemonSlots.size).forEachIndexed { index, pokemon ->
            val slot = pokemonSlots[index]
            val leadPosition = leadPokemons.indexOfFirst { it.uuid == pokemon.uuid }
            val isSelected = leadPosition >= 0

            // Calculate display stats at level cap
            val (displayLevel, displayCurrentHp, displayMaxHp) = if (levelCap > 0 && pokemon.level != levelCap) {
                val tempPokemon = pokemon.clone()
                tempPokemon.level = levelCap
                tempPokemon.updateAspects()
                val adjustedMaxHp = tempPokemon.maxHealth
                val hpRatio = pokemon.currentHealth.toDouble() / pokemon.maxHealth.toDouble()
                val adjustedCurrentHp = (adjustedMaxHp * hpRatio).toInt().coerceAtLeast(1)
                Triple(levelCap, adjustedCurrentHp, adjustedMaxHp)
            } else {
                Triple(pokemon.level, pokemon.currentHealth, pokemon.maxHealth)
            }

            val item = PokemonItem.from(pokemon).apply {
                val lore = mutableListOf<Text>()
                lore.add(LangService.getText("lead_selection_level", "{pokemon_level}" to displayLevel.toString()))
                lore.add(LangService.getText("lead_selection_hp", "{pokemon_hp_current}" to displayCurrentHp.toString(), "{pokemon_hp_max}" to displayMaxHp.toString()))
                lore.add(Text.empty())

                if (isSelected) {
                    if (maxLeads > 1) {
                        lore.add(LangService.getText("lead_selection_lead_number", "{lead_position}" to (leadPosition + 1).toString()))
                    } else {
                        lore.add(LangService.getText("lead_selection_selected_as_lead"))
                    }
                    set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true)
                } else if (leadPokemons.size < maxLeads) {
                    lore.add(LangService.getText("lead_selection_click_select"))
                } else {
                    lore.add(LangService.getText("lead_selection_max_selected"))
                }

                set(DataComponentTypes.LORE, LoreComponent(lore))
            }

            setItem(slot, item) {
                if (!isReady) {
                    toggleSelection(pokemon)
                    loadItems()
                }
            }
        }

        // Ready button
        val readyButton = when {
            isReady -> createGuiItem(guiConfig.readyStates.readyMaterial).apply {
                set(DataComponentTypes.CUSTOM_NAME, LangService.getText("lead_selection_waiting_opponent"))
                set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, guiConfig.readyStates.readyEnchantGlint)
            }
            leadPokemons.size >= maxLeads -> createGuiItem(guiConfig.readyStates.canConfirmMaterial).apply {
                set(DataComponentTypes.CUSTOM_NAME, LangService.getText("lead_selection_confirm_button"))
                set(DataComponentTypes.LORE, LoreComponent(listOf(
                    LangService.getText("lead_selection_confirm_button_lore")
                )))
            }
            else -> createGuiItem(guiConfig.readyStates.needMoreMaterial).apply {
                set(DataComponentTypes.CUSTOM_NAME, LangService.getText("lead_selection_select_more", "{remaining_count}" to (maxLeads - leadPokemons.size).toString()))
                set(DataComponentTypes.LORE, LoreComponent(listOf(
                    LangService.getText("lead_selection_select_count_to_proceed", "{lead_count}" to maxLeads.toString())
                )))
            }
        }

        setItem(readySlot, readyButton) {
            if (!isReady && leadPokemons.size >= maxLeads) {
                confirmSelection()
            }
        }

        // Info display
        val infoLore = mutableListOf<Text>()
        infoLore.add(LangService.getText("lead_selection_select_lead_count", "{lead_count}" to maxLeads.toString()))
        if (maxLeads > 1) {
            infoLore.add(LangService.getText("lead_selection_order_matters"))
        }
        infoLore.add(Text.empty())
        infoLore.add(LangService.getText("lead_selection_selected_count", "{gui_selected_count}" to leadPokemons.size.toString(), "{gui_max_selection}" to maxLeads.toString()))

        setItem(infoSlot, ItemStack(Items.PAPER).apply {
            set(DataComponentTypes.CUSTOM_NAME, LangService.getText("lead_selection_info_title"))
            set(DataComponentTypes.LORE, LoreComponent(infoLore))
        })
        if (enMenu && !player.isRemoved) com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.lider(player, this, false)
    }

    private fun updateTimerDisplay() {
        val timerSlots = guiConfig.timerSlots
        // Calculate expired slots (gray)
        val totalSlots = timerSlots.size
        val progress = remainingSeconds.toFloat() / timeoutSeconds.toFloat()
        val activeSlots = (totalSlots * progress).toInt()
        val expiredSlots = totalSlots - activeSlots

        // Calculate percentage-based thresholds
        val percentRemaining = (remainingSeconds.toFloat() / timeoutSeconds.toFloat()) * 100

        timerSlots.forEachIndexed { index, slot ->
            val item = if (index < expiredSlots) {
                createGuiItem(guiConfig.timer.expiredMaterial, customModelData = null).apply {
                    set(DataComponentTypes.CUSTOM_NAME, Text.literal(" "))
                }
            } else {
                // Active - color based on configured thresholds
                val threshold = guiConfig.timer.activeThresholds.firstOrNull {
                    percentRemaining <= it.percentRemaining
                } ?: guiConfig.timer.activeThresholds.last()
                createGuiItem(threshold.material, customModelData = null).apply {
                    set(DataComponentTypes.CUSTOM_NAME, Text.literal(" "))
                }
            }
            setItem(slot, item)
        }
    }

    private fun toggleSelection(pokemon: Pokemon) {
        val existing = leadPokemons.indexOfFirst { it.uuid == pokemon.uuid }
        if (existing >= 0) {
            leadPokemons.removeAt(existing)
            SoundUtil.playPokemonDeselect(player)
        } else if (leadPokemons.size < maxLeads) {
            if (maxLeads == 1) leadPokemons.clear()
            leadPokemons.add(pokemon)
            SoundUtil.playPokemonSelect(player)
        }
    }

    private fun confirmSelection() {
        isReady = true
        cancelTimeout()
        markReady(player.uuid, leadPokemons.toList())
        SoundUtil.playTeamConfirm(player)
        player.sendMessage(LangService.getText("lead_selection_confirmed_single"))
        loadItems()
        checkBothReady()
    }

    private fun startTimeout() {
        timerJob = guiScope.launch {
            while (remainingSeconds > 0 && !isReady) {
                delay(1000)
                remainingSeconds--

                ServiceLocator.server?.execute {
                    if (!isReady && !player.isRemoved) {
                        // Update visual timer display
                        loadItems()

                        // Play countdown with increasing pitch
                        val percentRemaining = (remainingSeconds.toFloat() / timeoutSeconds.toFloat()) * 100
                        if (percentRemaining <= 35 && ServiceLocator.config.sounds.enabled) {
                            val progress = (timeoutSeconds - remainingSeconds).toFloat() / timeoutSeconds.toFloat()
                            val pitch = 1.0f + progress * 1.0f  // 1.0 → 2.0
                            player.playSound(SoundEvents.BLOCK_NOTE_BLOCK_PLING.value(), 0.7f, pitch)
                        }
                    }
                }
            }

            if (!isReady) {
                ServiceLocator.server?.execute { handleTimeout() }
            }
        }
    }

    private fun handleTimeout() {
        // Auto-select first N Pokemon
        leadPokemons.clear()
        leadPokemons.addAll(selectedPokemon.shuffled().take(maxLeads))
        player.sendMessage(LangService.getText("lead_selection_timeout_auto_select"))
        isReady = true
        cancelTimeout()
        markReady(player.uuid, leadPokemons.toList())
        loadItems()
        checkBothReady()
    }

    private fun checkBothReady() {
        val opponentGui = activeGuis[opponentUuid]
        if (opponentGui != null && opponentGui.isReady() && isReady) {
            onBothReady()
            opponentGui.onBothReady()
        }
    }

    fun onBothReady() {
        allowClose()
        ServiceLocator.server?.execute {
            player.sendMessage(LangService.getText("lead_selection_both_ready"))
            player.closeHandledScreen()
            if (enMenu) com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.cerrarPaso(player)
        }
    }

    fun isReady(): Boolean = isReady
    fun getLeadPokemons(): List<Pokemon> = leadPokemons.toList()

    private fun cancelTimeout() {
        timerJob?.cancel()
    }

    fun cleanup() {
        isReady = true
        cancelTimeout()
        activeGuis.remove(player.uuid)
        // Dismiss the screen so a cancel or a slow next-phase open never leaves the player stuck on
        // a stale lead-selection screen (allowClose() stops onClosed from re-opening it).
        allowClose()
        ServiceLocator.server?.execute {
            if (!player.isRemoved) {
                // the battle follows the lead step: here the x3 room does close (unlike ready/team, RankedMenu.cerrarPasoGui)
                player.closeHandledScreen()
                if (enMenu) com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.cerrarPaso(player)
            }
        }
    }

    /** 2.4.46 · x3 fallback: the mod could not show the step screen, so the chest opens instead. */
    internal fun abrirCofre() { enMenu = false; open(player) }

    fun open() {
        if (com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.usarPantallas(player)) {
            enMenu = true
            com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.lider(player, this, true)
            return
        }
        open(player)
    }

    companion object {
        private val activeGuis = ConcurrentHashMap<UUID, LeadSelectionGui>()
        private val readyStates = ConcurrentHashMap<UUID, Boolean>()
        private val leadSelections = ConcurrentHashMap<UUID, List<Pokemon>>()

        fun getGui(playerUuid: UUID): LeadSelectionGui? = activeGuis[playerUuid]
        fun removeGui(playerUuid: UUID) = activeGuis.remove(playerUuid)

        fun markReady(uuid: UUID, leads: List<Pokemon>) {
            readyStates[uuid] = true
            leadSelections[uuid] = leads
        }

        fun isReady(uuid: UUID): Boolean = readyStates[uuid] == true

        fun getSelection(uuid: UUID): List<Pokemon>? = leadSelections[uuid]

        fun clearState(uuid: UUID) {
            readyStates.remove(uuid)
            leadSelections.remove(uuid)
        }
    }
}
