package com.gashi.cobbleranked.presentation.gui.screen

import com.cobblemon.mod.common.api.pokemon.PokemonSpecies
import com.cobblemon.mod.common.item.PokemonItem
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.feature.validation.TeamValidator
import com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.presentation.gui.DesignSystem
import com.gashi.cobbleranked.presentation.gui.SimpleGui
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.registry.Registries
import net.minecraft.server.network.ServerPlayerEntity
import com.gashi.cobbleranked.presentation.util.SoundUtil
import net.minecraft.text.Text
import net.minecraft.util.Identifier

enum class BlacklistCategory(val displayName: String) {
    POKEMON("Pokemon"),
    MOVES("Moves"),
    HELD_ITEMS("Held Items"),
    ABILITIES("Abilities"),
    CONSUMABLES("Consumables")
}

enum class BlacklistSortMode(val displayName: String) {
    ALPHABETICAL_ASC("A → Z"),
    ALPHABETICAL_DESC("Z → A"),
    DEX_NUMBER_ASC("Dex ↑"),
    DEX_NUMBER_DESC("Dex ↓")
}

class BlacklistGui(
    private val player: ServerPlayerEntity,
    private var format: BattleFormat = BattleFormat.firstEnabledOrFallback(),
    private var category: BlacklistCategory = BlacklistCategory.POKEMON,
    private var page: Int = 1,
    private var sortMode: BlacklistSortMode = BlacklistSortMode.ALPHABETICAL_ASC
) : SimpleGui(LangService.getColored("blacklist_gui_title", "{format_name}" to format.displayName), GuiConfigLoader.getBlacklistGuiConfig().rows) {

    companion object {
        private val SUPPORTED_FORMATS get() = BattleFormat.enabledFormats()
    }

    private val config get() = ServiceLocator.config.battle
    private val guiConfig get() = GuiConfigLoader.getBlacklistGuiConfig()
    private val contentSlots get() = guiConfig.contentSlots
    private val itemsPerPage get() = config.gui.blacklistPageSize.coerceAtMost(contentSlots.size).coerceAtLeast(1)
    private var totalPages = 1

    init {
        loadItems()
    }

    private fun loadItems() {
        clearItems()

        val borderConfig = guiConfig.border
        if (borderConfig.enabled) {
            val borderMaterial = try {
                val id = if (borderConfig.material.contains(":")) {
                    Identifier.of(borderConfig.material.split(":")[0], borderConfig.material.split(":")[1])
                } else {
                    Identifier.of("minecraft", borderConfig.material.lowercase())
                }
                Registries.ITEM.getOrEmpty(id).orElse(Items.GRAY_STAINED_GLASS_PANE)
            } catch (_: Exception) { Items.GRAY_STAINED_GLASS_PANE }
            val borderItem = ItemStack(borderMaterial).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal(borderConfig.displayname))
                borderConfig.customModelData?.let { cmd ->
                    if (cmd > 0) set(DataComponentTypes.CUSTOM_MODEL_DATA, net.minecraft.component.type.CustomModelDataComponent(cmd))
                }
            }
            fillBorder(borderItem)
        }

        when (category) {
            BlacklistCategory.POKEMON -> loadPokemon()
            BlacklistCategory.MOVES -> loadMoves()
            BlacklistCategory.HELD_ITEMS -> loadBannedItems()
            BlacklistCategory.ABILITIES -> loadAbilities()
            BlacklistCategory.CONSUMABLES -> loadConsumables()
        }

        addNavigationButtons()
    }

    private fun loadPokemon() {
        val blacklist = TeamValidator.getBlacklist(format)
        val displayItems = mutableListOf<ItemStack>()

        for ((label, limit) in blacklist.labelLimits) {
            displayItems.add(createLabelLimitItem(label, limit))
        }

        for (label in blacklist.labels) {
            displayItems.add(createBannedLabelItem(label))
        }

        val banned = blacklist.pokemon.toMutableList()

        if (blacklist.labels.isNotEmpty()) {
            val labelBanned = resolvePokemonFromLabels(blacklist.labels)
            banned.addAll(labelBanned)
        }

        ServiceLocator.seasonManager?.currentPreset?.getFormat(format)?.restrictedPokemon?.let { overrides ->
            if (overrides.isNotEmpty()) {
                banned.addAll(overrides)
            }
        }

        val sorted = sortStrings(banned.distinct())
        for (name in sorted) {
            displayItems.add(createPokemonItem(name))
        }

        displayPaginatedItemStacks(displayItems)
    }

    private fun createLabelLimitItem(label: String, limit: Int): ItemStack {
        val labelName = label.replaceFirstChar { it.uppercase() }
        val config = guiConfig.specialItems.labelLimit
        return createItemFromMaterial(config.material, config.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME, LangService.getText("blacklist_label_limit_title",
                "{label}" to labelName, "{limit}" to limit.toString()))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                LangService.getText("blacklist_label_limit_lore_1", "{limit}" to limit.toString()),
                LangService.getText("blacklist_label_limit_lore_2", "{label}" to label),
                Text.empty(),
                LangService.getText("blacklist_label_limit_rule")
            )))
        }
    }

    private fun createBannedLabelItem(label: String): ItemStack {
        val labelName = label.replaceFirstChar { it.uppercase() }
        val config = guiConfig.specialItems.bannedLabel
        return createItemFromMaterial(config.material, config.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME, LangService.getText("blacklist_banned_label_title",
                "{label}" to labelName))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                LangService.getText("blacklist_banned_label_lore_1", "{label}" to label),
                LangService.getText("blacklist_banned_label_lore_2", "{format_name}" to format.displayName),
                Text.empty(),
                LangService.getText("blacklist_banned_label_rule")
            )))
        }
    }

    private fun resolvePokemonFromLabels(labels: List<String>): List<String> {
        val result = mutableListOf<String>()

        getAllSpeciesSafe().forEach { species ->
            if (species.name.isBlank() || species.name.lowercase() == "type") return@forEach

            val hasLabel = species.labels.any { speciesLabel ->
                labels.any { it.equals(speciesLabel, ignoreCase = true) }
            }

            if (hasLabel) {
                result.add(species.name)
            }
        }

        return result
    }

    // Wraps `PokemonSpecies.species` against Cobblemon ABI drift across versions.
    private fun getAllSpeciesSafe(): Collection<com.cobblemon.mod.common.pokemon.Species> {
        return try {
            PokemonSpecies.species
        } catch (e: IncompatibleClassChangeError) {
            getAllSpeciesViaReflection()
        }
    }

    private fun getAllSpeciesViaReflection(): Collection<com.cobblemon.mod.common.pokemon.Species> {
        return try {
            val pokemonSpeciesClass = PokemonSpecies::class.java
            val instanceField = pokemonSpeciesClass.getDeclaredField("INSTANCE")
            instanceField.isAccessible = true
            val instance = instanceField.get(null)

            val speciesByIdentifierField = pokemonSpeciesClass.getDeclaredField("speciesByIdentifier")
            speciesByIdentifierField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val speciesMap = speciesByIdentifierField.get(instance) as? Map<*, *>
            speciesMap?.values?.filterIsInstance<com.cobblemon.mod.common.pokemon.Species>() ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun getByNameSafe(name: String): com.cobblemon.mod.common.pokemon.Species? {
        return try {
            PokemonSpecies.getByName(name)
        } catch (e: IncompatibleClassChangeError) {
            getByNameViaReflection(name)
        }
    }

    private fun getByNameViaReflection(name: String): com.cobblemon.mod.common.pokemon.Species? {
        return try {
            val pokemonSpeciesClass = PokemonSpecies::class.java
            val instanceField = pokemonSpeciesClass.getDeclaredField("INSTANCE")
            instanceField.isAccessible = true
            val instance = instanceField.get(null)

            val getByNameMethod = pokemonSpeciesClass.getDeclaredMethod("getByName", String::class.java)
            getByNameMethod.isAccessible = true
            getByNameMethod.invoke(instance, name) as? com.cobblemon.mod.common.pokemon.Species
        } catch (e: Exception) {
            null
        }
    }

    private fun loadMoves() {
        val blacklist = TeamValidator.getBlacklist(format)
        val banned = sortStrings(blacklist.moves)
        displayPaginatedStrings(banned, DesignSystem.NEGATIVE_RGB)
    }

    private fun loadBannedItems() {
        val blacklist = TeamValidator.getBlacklist(format)
        val banned = sortStrings(blacklist.heldItems)
        displayPaginatedItems(banned)
    }

    private fun loadAbilities() {
        val blacklist = TeamValidator.getBlacklist(format)
        val banned = sortStrings(blacklist.abilities)
        displayPaginatedStrings(banned, DesignSystem.LABEL_RGB)
    }

    private fun loadConsumables() {
        val blacklist = TeamValidator.getBlacklist(format)
        val consumables = blacklist.consumables
        val items = mutableListOf<ItemStack>()

        if (consumables.blockAllHealingItems) {
            val allBlockedConfig = guiConfig.specialItems.consumablesAllBlocked
            items.add(createItemFromMaterial(allBlockedConfig.material, allBlockedConfig.customModelData).apply {
                set(DataComponentTypes.CUSTOM_NAME, LangService.getText("blacklist_consumables_all_blocked_title"))
                set(DataComponentTypes.LORE, LoreComponent(listOf(
                    LangService.getText("blacklist_consumables_all_blocked_desc"),
                    LangService.getText("blacklist_consumables_all_blocked_note")
                )))
            })
        } else {
            consumables.blockedHealingItems.forEach { itemId ->
                items.add(createConsumableItem(itemId, LangService.getText("blacklist_blocked_healing_item")))
            }
        }

        if (consumables.blockStatusHealingItems) {
            consumables.blockedStatusItems.forEach { itemId ->
                items.add(createConsumableItem(itemId, LangService.getText("blacklist_blocked_status_item")))
            }
        }

        if (consumables.blockRevivalItems) {
            consumables.blockedRevivalItems.forEach { itemId ->
                items.add(createConsumableItem(itemId, LangService.getText("blacklist_blocked_revival_item")))
            }
        }

        if (items.isEmpty()) {
            val noRestrictionsConfig = guiConfig.specialItems.consumablesNoRestrictions
            items.add(createItemFromMaterial(noRestrictionsConfig.material, noRestrictionsConfig.customModelData).apply {
                set(DataComponentTypes.CUSTOM_NAME, LangService.getText("blacklist_consumables_no_restrictions_title"))
                set(DataComponentTypes.LORE, LoreComponent(listOf(
                    LangService.getText("blacklist_consumables_no_restrictions_desc"),
                    LangService.getText("blacklist_consumables_no_restrictions_note")
                )))
            })
        }

        displayPaginatedItemStacks(items)
    }

    private fun createConsumableItem(itemId: String, label: Text): ItemStack {
        val item = if (itemId.startsWith("#")) {
            val tagConfig = guiConfig.specialItems.tagItem
            createItemFromMaterial(tagConfig.material, tagConfig.customModelData).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal(itemId).styled { it.withColor(DesignSystem.LABEL_RGB).withItalic(false) })
                set(DataComponentTypes.LORE, LoreComponent(listOf(
                    LangService.getText("blacklist_tag_lore_1"),
                    LangService.getText("blacklist_tag_lore_2")
                )))
            }
        } else {
            createMinecraftItem(itemId)
        }
        val currentLore = item.getOrDefault(DataComponentTypes.LORE, LoreComponent(emptyList()))
        val newLore = currentLore.lines().toMutableList()
        newLore.add(Text.literal(""))
        newLore.add(label)
        item.set(DataComponentTypes.LORE, LoreComponent(newLore))
        return item
    }

    private fun displayPaginatedItemStacks(items: List<ItemStack>) {
        totalPages = ((items.size + itemsPerPage - 1) / itemsPerPage).coerceAtLeast(1)
        page = page.coerceIn(1, totalPages)

        val startIndex = (page - 1) * itemsPerPage
        val pageItems = items.drop(startIndex).take(itemsPerPage)

        pageItems.forEachIndexed { index, itemStack ->
            if (index < contentSlots.size) {
                val slot = contentSlots[index]
                setItem(slot, itemStack)
            }
        }
    }

    private fun displayPaginatedStrings(items: List<String>, color: Int) {
        totalPages = ((items.size + itemsPerPage - 1) / itemsPerPage).coerceAtLeast(1)
        page = page.coerceIn(1, totalPages)

        val startIndex = (page - 1) * itemsPerPage
        val pageItems = items.drop(startIndex).take(itemsPerPage)
        val paperConfig = guiConfig.specialItems.paperItem

        pageItems.forEachIndexed { index, name ->
            if (index < contentSlots.size) {
                val slot = contentSlots[index]
                val item = createItemFromMaterial(paperConfig.material, paperConfig.customModelData).apply {
                    set(DataComponentTypes.CUSTOM_NAME, Text.literal(name).styled { it.withColor(color).withItalic(false) })
                    set(DataComponentTypes.LORE, LoreComponent(listOf(
                        LangService.getText("blacklist_banned_in_format", "{format_name}" to format.displayName)
                    )))
                }
                setItem(slot, item)
            }
        }
    }

    private fun displayPaginatedItems(items: List<String>) {
        totalPages = ((items.size + itemsPerPage - 1) / itemsPerPage).coerceAtLeast(1)
        page = page.coerceIn(1, totalPages)

        val startIndex = (page - 1) * itemsPerPage
        val pageItems = items.drop(startIndex).take(itemsPerPage)
        val tagConfig = guiConfig.specialItems.tagItem

        pageItems.forEachIndexed { index, itemId ->
            if (index < contentSlots.size) {
                val slot = contentSlots[index]
                val item = if (itemId.startsWith("#")) {
                    createItemFromMaterial(tagConfig.material, tagConfig.customModelData).apply {
                        set(DataComponentTypes.CUSTOM_NAME, Text.literal(itemId).styled { it.withColor(DesignSystem.LABEL_RGB).withItalic(false) })
                        set(DataComponentTypes.LORE, LoreComponent(listOf(
                            LangService.getText("blacklist_tag_lore_1"),
                            LangService.getText("blacklist_tag_banned_lore", "{format_name}" to format.displayName)
                        )))
                    }
                } else {
                    createMinecraftItem(itemId)
                }
                setItem(slot, item)
            }
        }
    }

    private fun createPokemonItem(name: String): ItemStack {
        val (speciesName, formName) = parseSpeciesAndForm(name)

        val normalizedSpecies = speciesName.lowercase().replace(Regex("[^a-z0-9]"), "")
        val species = getByNameSafe(normalizedSpecies)

        return if (species != null) {
            val matchingForm = if (formName != null) {
                val normalizedForm = formName.lowercase().replace(Regex("[^a-z0-9]"), "")
                species.forms.find { form ->
                    val nameMatch = form.name.lowercase().replace(Regex("[^a-z0-9]"), "") == normalizedForm
                    val aspectMatch = form.aspects.any {
                        it.lowercase().replace(Regex("[^a-z0-9]"), "") == normalizedForm
                    }
                    nameMatch || aspectMatch
                }
            } else null

            val pokemonItem = if (matchingForm != null) {
                PokemonItem.from(species, matchingForm.aspects.toSet())
            } else {
                PokemonItem.from(species)
            }

            // Forms with no model fall back to the "substitute" item; treat that as missing.
            val hasValidModel = pokemonItem.item != Items.AIR &&
                !Registries.ITEM.getId(pokemonItem.item).toString().contains("substitute")

            if (hasValidModel) {
                pokemonItem.apply {
                    set(DataComponentTypes.LORE, LoreComponent(listOf(
                        LangService.getText("blacklist_banned_in_format", "{format_name}" to format.displayName)
                    )))
                }
            } else {
                val paperConfig = guiConfig.specialItems.paperItem
                createItemFromMaterial(paperConfig.material, paperConfig.customModelData).apply {
                    set(DataComponentTypes.CUSTOM_NAME, Text.literal(name).styled { it.withColor(DesignSystem.NEGATIVE_RGB).withItalic(false) })
                    set(DataComponentTypes.LORE, LoreComponent(listOf(
                        LangService.getText("blacklist_pokemon_no_model"),
                        LangService.getText("blacklist_banned_in_format", "{format_name}" to format.displayName)
                    )))
                }
            }
        } else {
            val notFoundConfig = guiConfig.specialItems.bannedPokemonNotFound
            createItemFromMaterial(notFoundConfig.material, notFoundConfig.customModelData).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal(name).styled { it.withColor(DesignSystem.NEGATIVE_RGB).withItalic(false) })
                set(DataComponentTypes.LORE, LoreComponent(listOf(
                    LangService.getText("blacklist_pokemon_not_found"),
                    LangService.getText("blacklist_banned_in_format", "{format_name}" to format.displayName)
                )))
            }
        }
    }

    // "Type: Null"'s dash is NOT a form separator; special-cased first.
    private fun parseSpeciesAndForm(entry: String): Pair<String, String?> {
        val normalized = entry.lowercase().replace(" ", "")
        if (normalized.startsWith("type:") || normalized == "typenull") {
            return Pair(entry, null)
        }

        val fullNormalized = entry.lowercase().replace(Regex("[^a-z0-9]"), "")
        if (getByNameSafe(fullNormalized) != null) {
            return Pair(entry, null)
        }

        if (entry.contains("-")) {
            val firstDash = entry.indexOf('-')
            val speciesPart = entry.substring(0, firstDash)
            val formPart = entry.substring(firstDash + 1)

            val speciesNormalized = speciesPart.lowercase().replace(Regex("[^a-z0-9]"), "")
            if (getByNameSafe(speciesNormalized) != null) {
                return Pair(speciesPart, formPart)
            }
        }

        return Pair(entry, null)
    }

    private fun createMinecraftItem(itemId: String): ItemStack {
        val notFoundConfig = guiConfig.specialItems.bannedPokemonNotFound
        return try {
            val id = if (itemId.contains(":")) Identifier.of(itemId) else Identifier.of("minecraft", itemId)
            val entry = Registries.ITEM.getOrEmpty(id)
            if (entry.isPresent) {
                ItemStack(entry.get()).apply {
                    set(DataComponentTypes.LORE, LoreComponent(listOf(
                        LangService.getText("blacklist_banned_in_format", "{format_name}" to format.displayName)
                    )))
                }
            } else {
                createItemFromMaterial(notFoundConfig.material, notFoundConfig.customModelData).apply {
                    set(DataComponentTypes.CUSTOM_NAME, Text.literal(itemId).styled { it.withColor(DesignSystem.NEGATIVE_RGB).withItalic(false) })
                }
            }
        } catch (e: Exception) {
            createItemFromMaterial(notFoundConfig.material, notFoundConfig.customModelData).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal(itemId).styled { it.withColor(DesignSystem.NEGATIVE_RGB).withItalic(false) })
            }
        }
    }

    private fun sortStrings(list: List<String>): List<String> {
        return when (sortMode) {
            BlacklistSortMode.ALPHABETICAL_ASC -> list.sortedBy { it.lowercase() }
            BlacklistSortMode.ALPHABETICAL_DESC -> list.sortedByDescending { it.lowercase() }
            BlacklistSortMode.DEX_NUMBER_ASC -> list.sortedBy { getDexNumber(it) }
            BlacklistSortMode.DEX_NUMBER_DESC -> list.sortedByDescending { getDexNumber(it) }
        }
    }

    private fun getDexNumber(name: String): Int {
        val (speciesName, _) = parseSpeciesAndForm(name)
        val normalized = speciesName.lowercase().replace(Regex("[^a-z0-9]"), "")
        return getByNameSafe(normalized)?.nationalPokedexNumber ?: 9999
    }

    private fun addNavigationButtons() {
        val buttons = guiConfig.buttons

        setItem(buttons.categorySelector.slot, createCategoryButton()) {
            nextCategory()
        }

        setItem(buttons.formatToggle.slot, createFormatButton()) {
            nextFormat()
        }

        setItem(buttons.sort.slot, createSortButton()) {
            nextSortMode()
        }

        if (totalPages > 1) {
            addPrevPageButton()
            addNextPageButton()
        }

        setItem(buttons.back.slot, createItemFromMaterial(buttons.back.material, buttons.back.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME, LangService.getText("gui_back_button"))
        }) {
            allowClose()
            close(player)
            RankedGui(player).open()
        }
    }

    private fun addPrevPageButton() {
        val buttonConfig = guiConfig.buttons.prevPage
        if (!buttonConfig.enabled) return

        val item = createItemFromMaterial(buttonConfig.material, buttonConfig.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME, LangService.getText("blacklist_prev_page"))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                LangService.getText("blacklist_page_info",
                    "{gui_page_current}" to page.toString(), "{gui_page_total}" to totalPages.toString()),
                Text.empty(),
                if (page > 1) LangService.getText("blacklist_click_prev")
                else LangService.getText("blacklist_first_page")
            )))
        }

        setItem(buttonConfig.slot, item) {
            if (page > 1) {
                page--
                SoundUtil.playPageTurn(player)
                loadItems()
            }
        }
    }

    private fun addNextPageButton() {
        val buttonConfig = guiConfig.buttons.nextPage
        if (!buttonConfig.enabled) return

        val item = createItemFromMaterial(buttonConfig.material, buttonConfig.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME, LangService.getText("blacklist_next_page"))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                LangService.getText("blacklist_page_info",
                    "{gui_page_current}" to page.toString(), "{gui_page_total}" to totalPages.toString()),
                Text.empty(),
                if (page < totalPages) LangService.getText("blacklist_click_next")
                else LangService.getText("blacklist_last_page")
            )))
        }

        setItem(buttonConfig.slot, item) {
            if (page < totalPages) {
                page++
                SoundUtil.playPageTurn(player)
                loadItems()
            }
        }
    }

    private fun getCategoryDisplayName(cat: BlacklistCategory): String {
        return when (cat) {
            BlacklistCategory.POKEMON -> LangService.getRaw("blacklist_category_pokemon")
            BlacklistCategory.MOVES -> LangService.getRaw("blacklist_category_moves")
            BlacklistCategory.HELD_ITEMS -> LangService.getRaw("blacklist_category_held_items")
            BlacklistCategory.ABILITIES -> LangService.getRaw("blacklist_category_abilities")
            BlacklistCategory.CONSUMABLES -> LangService.getRaw("blacklist_category_consumables")
        }
    }

    private fun getSortModeDisplayName(mode: BlacklistSortMode): String {
        return when (mode) {
            BlacklistSortMode.ALPHABETICAL_ASC -> LangService.getRaw("sort_mode_alphabetical_asc_name")
            BlacklistSortMode.ALPHABETICAL_DESC -> LangService.getRaw("sort_mode_alphabetical_desc_name")
            BlacklistSortMode.DEX_NUMBER_ASC -> LangService.getRaw("sort_mode_dex_number_asc_name")
            BlacklistSortMode.DEX_NUMBER_DESC -> LangService.getRaw("sort_mode_dex_number_desc_name")
        }
    }

    private fun createCategoryButton(): ItemStack {
        val iconConfig = when (category) {
            BlacklistCategory.POKEMON -> guiConfig.categoryIcons.pokemon
            BlacklistCategory.MOVES -> guiConfig.categoryIcons.moves
            BlacklistCategory.HELD_ITEMS -> guiConfig.categoryIcons.heldItems
            BlacklistCategory.ABILITIES -> guiConfig.categoryIcons.abilities
            BlacklistCategory.CONSUMABLES -> guiConfig.categoryIcons.consumables
        }
        val item = createItemFromMaterial(iconConfig.material, iconConfig.customModelData)
        item.set(DataComponentTypes.CUSTOM_NAME,
            LangService.getText("blacklist_category_title", "{category}" to getCategoryDisplayName(category)))

        val lore = BlacklistCategory.entries.map { cat ->
            val prefix = if (cat == category) LangService.getText("gui_selector_current") else LangService.getText("gui_selector_other")
            Text.empty().append(prefix).append(LangService.parseText(getCategoryDisplayName(cat)))
        } + listOf(Text.empty(), LangService.getText("blacklist_click_switch"))

        item.set(DataComponentTypes.LORE, LoreComponent(lore))
        return item
    }

    private fun createFormatButton(): ItemStack {
        val config = guiConfig.buttons.formatToggle
        return createItemFromMaterial(config.material, config.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME,
                LangService.getText("blacklist_format_toggle", "{battle_format}" to format.displayName))
            val lore = SUPPORTED_FORMATS.map { f ->
                val prefix = if (f == format) LangService.getText("gui_selector_current") else LangService.getText("gui_selector_other")
                Text.empty().append(prefix).append(Text.literal(f.displayName).styled { it.withColor(DesignSystem.HINT_RGB).withItalic(false) })
            } + listOf(Text.empty(), LangService.getText("blacklist_click_switch"))
            set(DataComponentTypes.LORE, LoreComponent(lore))
        }
    }

    private fun createSortButton(): ItemStack {
        val config = guiConfig.buttons.sort
        return createItemFromMaterial(config.material, config.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME,
                LangService.getText("blacklist_sort_title", "{gui_sort_mode}" to getSortModeDisplayName(sortMode)))
            val lore = BlacklistSortMode.entries.map { mode ->
                val prefix = if (mode == sortMode) LangService.getText("gui_selector_current") else LangService.getText("gui_selector_other")
                Text.empty().append(prefix).append(Text.literal(getSortModeDisplayName(mode)).styled { it.withColor(DesignSystem.HINT_RGB).withItalic(false) })
            } + listOf(Text.empty(), LangService.getText("blacklist_click_switch"))
            set(DataComponentTypes.LORE, LoreComponent(lore))
        }
    }

    private fun nextCategory() {
        val categories = BlacklistCategory.entries
        val index = categories.indexOf(category)
        category = categories[(index + 1) % categories.size]
        page = 1
        SoundUtil.playButtonClick(player)
        loadItems()
    }

    private fun nextFormat() {
        val formats = SUPPORTED_FORMATS
        if (formats.isEmpty()) return
        val index = formats.indexOf(format).coerceAtLeast(0)
        val newFormat = formats[(index + 1) % formats.size]
        SoundUtil.playButtonClick(player)
        allowClose()
        close(player)
        BlacklistGui(player, newFormat, category, 1, sortMode).open()
    }

    private fun nextSortMode() {
        val modes = BlacklistSortMode.entries
        val index = modes.indexOf(sortMode)
        sortMode = modes[(index + 1) % modes.size]
        SoundUtil.playButtonClick(player)
        loadItems()
    }

    fun open() {
        open(player)
    }
}
