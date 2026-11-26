package com.gashi.cobbleranked.presentation.gui.screen

import com.cobblemon.mod.common.Cobblemon
import com.cobblemon.mod.common.item.PokemonItem
import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.core.model.match.Match
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader
import com.gashi.cobbleranked.presentation.gui.SimpleGui
import com.gashi.cobbleranked.presentation.gui.createGuiItem
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.component.type.ProfileComponent
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.server.network.ServerPlayerEntity
import com.gashi.cobbleranked.presentation.util.SoundUtil
import net.minecraft.sound.SoundEvents
import net.minecraft.text.Text
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class TeamSelectionGui(
    private val player: ServerPlayerEntity,
    private val opponent: ServerPlayerEntity,
    private val match: Match,
    private val onReady: (List<Pokemon>) -> Unit
) : SimpleGui(LangService.getColored("team_selection_title", "{battle_format}" to match.format.displayName), GuiConfigLoader.getTeamSelectionGuiConfig().rows) {

    private val config get() = ServiceLocator.config.battle
    private val guiConfig get() = GuiConfigLoader.getTeamSelectionGuiConfig()
    // FIX: use the preset's selectCount (e.g. 6) instead of the hardcoded BattleFormat enum
    // default (SINGLES=3, DOUBLES=4). The enum default was overriding the configured team size,
    // so players could only pick 3/4 Pokémon despite teamSize/selectCount: 6 in the preset.
    private val requiredCount = match.format.getEffectiveSelectCount()
    private val selectedPokemon = mutableListOf<UUID>()
    private val selectionOrder = mutableMapOf<UUID, Int>()
    private var isReady = false

    private var timeoutJob: Job? = null
    private val timeoutSeconds get() = config.timers.teamSelectionSeconds
    private var remainingSeconds = ServiceLocator.config.battle.timers.teamSelectionSeconds

    companion object {
        /** Live team selections, for the FancyMenu screen (RankedMenu) and /ranked menu. */
        private val activas = ConcurrentHashMap<UUID, TeamSelectionGui>()
        fun activa(uuid: UUID): TeamSelectionGui? = activas[uuid]

        private val readyStates = ConcurrentHashMap<UUID, Boolean>()
        private val selections = ConcurrentHashMap<UUID, List<Pokemon>>()

        fun markReady(uuid: UUID, team: List<Pokemon>) {
            readyStates[uuid] = true
            selections[uuid] = team
        }

        fun isReady(uuid: UUID): Boolean = readyStates[uuid] == true

        fun getSelection(uuid: UUID): List<Pokemon>? = selections[uuid]

        fun clearState(uuid: UUID) {
            readyStates.remove(uuid)
            selections.remove(uuid)
        }
    }

    // Player slots (left side) and opponent slots (right side)
    private val playerSlots get() = guiConfig.playerSlots.toIntArray()
    private val opponentSlots get() = guiConfig.opponentSlots.toIntArray()

    init {
        activas[player.uuid] = this
        loadItems()
        startTimeout()
    }

    // ---- FancyMenu view (RankedMenu): same selection state, drawn by the client's FancyMenu screen ----
    @Volatile internal var enMenu = false
    internal val formatoMenu get() = match.format
    internal val segundosMenu get() = remainingSeconds
    internal val totalMenu get() = timeoutSeconds
    internal val elegidosMenu: List<UUID> get() = selectedPokemon.toList()
    internal val requeridosMenu get() = requiredCount
    internal val listoMenu get() = isReady
    internal val rivalMenu get() = opponent

    /** Toggle one of the player's own party Pokémon, found by UUID (same rules as the chest click). */
    internal fun elegirDesdeMenu(uuid: UUID) {
        val pokemon = getPartyPokemon(player).firstOrNull { it.uuid == uuid } ?: return
        toggleSelection(pokemon)
        loadItems()
    }

    internal fun confirmarDesdeMenu() {
        if (!isReady && selectedPokemon.size == requiredCount) confirmSelection()
    }

    /** 2.4.46 · x3 screen: confirm the team in the order the player arranged (first [requiredCount] lead). */
    internal fun elegirEnOrden(lista: List<UUID>) {
        if (isReady) return
        val party = getPartyPokemon(player)
        selectedPokemon.clear()
        selectionOrder.clear()
        lista.filter { u -> party.any { it.uuid == u } }.distinct().take(requiredCount).forEachIndexed { i, u ->
            selectedPokemon.add(u)
            selectionOrder[u] = i + 1
        }
        confirmSelection()
    }

    /** 2.4.46 · The player's party in party order (for the x3 card list). */
    internal val equipoMenu: List<Pokemon> get() = getPartyPokemon(player)

    override fun canPlayerClose(player: ServerPlayerEntity): Boolean = isReady

    fun loadItems() {
        clearItems()
        updateTimerDisplay()

        val playerPokemon = getPartyPokemon(player)
        val opponentPokemon = getPartyPokemon(opponent)

        // Player's Pokemon (selectable)
        playerPokemon.forEachIndexed { index, pokemon ->
            if (index < playerSlots.size) {
                val slot = playerSlots[index]
                val isSelected = selectedPokemon.contains(pokemon.uuid)
                setItem(slot, createPokemonItem(pokemon, isSelected, true)) {
                    toggleSelection(pokemon)
                    loadItems()
                }
            }
        }

        // Opponent's Pokemon (view only)
        opponentPokemon.forEachIndexed { index, pokemon ->
            if (index < opponentSlots.size) {
                val slot = opponentSlots[index]
                setItem(slot, createPokemonItem(pokemon, false, false)) { }
            }
        }

        // Player head
        setItem(guiConfig.buttons.playerHead.slot, createPlayerHead(player, true)) { }

        // Opponent head
        setItem(guiConfig.buttons.opponentHead.slot, createPlayerHead(opponent, false)) { }

        // Info display
        setItem(guiConfig.buttons.info.slot, createInfoItem()) { }

        // Ready button
        setItem(guiConfig.buttons.confirm.slot, createReadyButton()) {
            if (!isReady && selectedPokemon.size == requiredCount) {
                confirmSelection()
            }
        }
        if (enMenu && !player.isRemoved) com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.equipo(player, this, false)
    }

    private fun createPokemonItem(pokemon: Pokemon, isSelected: Boolean, isOwn: Boolean): ItemStack {
        val item = PokemonItem.from(pokemon)

        // Get level cap from season preset
        val levelCap = ServiceLocator.seasonManager?.currentPreset?.getFormat(match.format)?.levelCap ?: 0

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

        val lore = mutableListOf<Text>()
        lore.add(LangService.getText("team_selection_level", "{pokemon_level}" to displayLevel.toString()))
        lore.add(LangService.getText("team_selection_hp",
            "{pokemon_hp_current}" to displayCurrentHp.toString(),
            "{pokemon_hp_max}" to displayMaxHp.toString()))

        if (pokemon.shiny) {
            lore.add(LangService.getText("team_selection_shiny"))
        }

        if (isOwn) {
            lore.add(Text.literal(""))
            if (isSelected) {
                val order = selectionOrder[pokemon.uuid] ?: 0
                lore.add(LangService.getText("team_selection_selected", "{selection_order}" to order.toString()))
                lore.add(LangService.getText("team_selection_click_deselect"))
            } else {
                lore.add(LangService.getText("team_selection_click_select"))
            }
        }

        item.set(DataComponentTypes.LORE, LoreComponent(lore))
        return item
    }

    private fun createPlayerHead(target: ServerPlayerEntity, isOwn: Boolean): ItemStack {
        val stack = ItemStack(Items.PLAYER_HEAD)
        stack.set(DataComponentTypes.PROFILE, ProfileComponent(target.gameProfile))

        val colorKey = if (isOwn) "team_selection_own_color" else "team_selection_opponent_color"
        val color = LangService.getColored(colorKey)
        stack.set(DataComponentTypes.CUSTOM_NAME, Text.literal("$color${target.name.string}"))

        val labelKey = if (isOwn) "team_selection_your_pokemon" else "team_selection_opponent_pokemon"
        stack.set(DataComponentTypes.LORE, LoreComponent(listOf(LangService.getText(labelKey))))

        return stack
    }

    private fun createInfoItem(): ItemStack {
        val stack = ItemStack(Items.PAPER)
        stack.set(DataComponentTypes.CUSTOM_NAME, LangService.getText("team_selection_info_title"))

        val lore = mutableListOf<Text>()

        // Selection count
        lore.add(LangService.getText("team_selection_selected_count",
            "{gui_selected_count}" to selectedPokemon.size.toString(),
            "{gui_max_selection}" to requiredCount.toString()))
        lore.add(Text.literal(""))

        // Selected Pokemon list
        if (selectedPokemon.isNotEmpty()) {
            lore.add(LangService.getText("team_selection_your_team"))
            val party = getPartyPokemon(player)
            selectedPokemon.forEachIndexed { index, uuid ->
                val pokemon = party.find { it.uuid == uuid }
                pokemon?.let {
                    lore.add(LangService.getText("team_selection_team_item",
                        "{selection_order}" to (index + 1).toString(),
                        "{pokemon_name}" to it.species.name))
                }
            }
        }

        stack.set(DataComponentTypes.LORE, LoreComponent(lore))
        return stack
    }

    private fun createReadyButton(): ItemStack {
        val canConfirm = selectedPokemon.size == requiredCount && !isReady

        val material = if (isReady) guiConfig.readyDisplay.readyMaterial
        else if (canConfirm) guiConfig.readyDisplay.canConfirmMaterial
        else guiConfig.readyDisplay.notReadyMaterial

        val stack = createGuiItem(material)

        val titleKey = when {
            isReady -> "team_selection_waiting"
            canConfirm -> "team_selection_confirm"
            else -> "team_selection_need_more"
        }
        val title = if (titleKey == "team_selection_need_more") {
            LangService.getColored(titleKey, "{required_count}" to requiredCount.toString())
        } else {
            LangService.getColored(titleKey)
        }
        stack.set(DataComponentTypes.CUSTOM_NAME, Text.literal(title))

        val lore = mutableListOf<Text>()
        when {
            isReady -> lore.add(LangService.getText("team_selection_locked"))
            canConfirm -> lore.add(LangService.getText("team_selection_click_confirm"))
            else -> lore.add(LangService.getText("team_selection_need_count",
                "{remaining_count}" to (requiredCount - selectedPokemon.size).toString()))
        }
        stack.set(DataComponentTypes.LORE, LoreComponent(lore))

        return stack
    }

    private fun toggleSelection(pokemon: Pokemon) {
        if (isReady) {
            player.sendMessage(LangService.getText("team_selection_already_confirmed"))
            return
        }

        val uuid = pokemon.uuid
        if (selectedPokemon.contains(uuid)) {
            // Deselect
            selectedPokemon.remove(uuid)
            selectionOrder.remove(uuid)
            reorderSelections()
            SoundUtil.playPokemonDeselect(player)
        } else if (selectedPokemon.size < requiredCount) {
            // Select
            selectedPokemon.add(uuid)
            selectionOrder[uuid] = selectedPokemon.size
            SoundUtil.playPokemonSelect(player)
        } else {
            player.sendMessage(LangService.getText("team_selection_max_pokemon",
                "{max_count}" to requiredCount.toString()))
            SoundUtil.playError(player)
        }
    }

    private fun reorderSelections() {
        val ordered = selectionOrder.entries.sortedBy { it.value }
        selectionOrder.clear()
        ordered.forEachIndexed { index, entry ->
            selectionOrder[entry.key] = index + 1
        }
    }

    private fun confirmSelection() {
        if (selectedPokemon.size != requiredCount) return

        // Build the team FIRST and only commit if it still resolves to a full team. If the party
        // changed since selection, some UUIDs no longer resolve → a short team; reset and let the
        // player reselect instead of marking ready==true with a bad team stored.
        val party = getPartyPokemon(player)
        val team = selectedPokemon.mapNotNull { uuid ->
            party.find { it.uuid == uuid }
        }
        if (team.size != requiredCount) {
            selectedPokemon.clear()
            selectionOrder.clear()
            loadItems()
            return
        }

        isReady = true
        cancelTimeout()
        markReady(player.uuid, team)
        player.sendMessage(LangService.getText("team_selection_confirmed"))
        SoundUtil.playTeamConfirm(player)

        loadItems()
        onReady(team)
    }

    private fun autoSelect() {
        if (isReady) return

        val party = getPartyPokemon(player)
        selectedPokemon.clear()
        selectionOrder.clear()

        party.shuffled().take(requiredCount).forEachIndexed { index, pokemon ->
            selectedPokemon.add(pokemon.uuid)
            selectionOrder[pokemon.uuid] = index + 1
        }

        player.sendMessage(LangService.getText("team_selection_auto_select"))

        // Force-ready even if the party can't fill requiredCount. confirmSelection() no-ops when
        // size != requiredCount, which would leave an AFK player with a too-small party un-ready
        // FOREVER (the timeout coroutine already exited) — stalling the match and the opponent for
        // the full wait and trapping the player in an un-closable GUI. The auto path must always
        // resolve; a short/empty team is caught quickly downstream by StartHandler validation.
        val team = selectedPokemon.mapNotNull { uuid -> party.find { it.uuid == uuid } }
        isReady = true
        markReady(player.uuid, team)
        loadItems()
        onReady(team)
    }

    private fun startTimeout() {
        timeoutJob = guiScope.launch {
            while (remainingSeconds > 0 && !isReady) {
                delay(1000)
                remainingSeconds--

                ServiceLocator.server?.execute {
                    if (player.isRemoved) return@execute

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

            if (!isReady) {
                ServiceLocator.server?.execute {
                    if (!player.isRemoved) autoSelect()
                }
            }
        }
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

    private fun cancelTimeout() {
        timeoutJob?.cancel()
        timeoutJob = null
    }

    fun cleanup() {
        isReady = true
        cancelTimeout()
        clearState(player.uuid)
        activas.remove(player.uuid, this)
        // Dismiss the screen so a cancel or a slow next-phase open never leaves the player stuck on
        // a stale team-selection screen (allowClose() stops onClosed from re-opening it).
        allowClose()
        ServiceLocator.server?.execute {
            if (!player.isRemoved) {
                player.closeHandledScreen()
                if (enMenu) com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.cerrarPaso(player)
            }
        }
    }

    private fun getPartyPokemon(target: ServerPlayerEntity): List<Pokemon> {
        return Cobblemon.storage.getParty(target).toList()
    }

    /** 2.4.46 · x3 fallback: the mod could not show the step screen, so the chest opens instead. */
    internal fun abrirCofre() { enMenu = false; open(player) }

    fun open() {
        if (com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.usarPantallas(player)) {
            enMenu = true
            com.gashi.cobbleranked.presentation.fancymenu.RankedMenu.equipo(player, this, true)
            return
        }
        open(player)
    }
}
