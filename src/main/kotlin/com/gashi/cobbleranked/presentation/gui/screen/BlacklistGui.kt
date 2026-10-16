package com.gashi.cobbleranked.presentation.gui.screen

import com.cobblemon.mod.common.api.pokemon.PokemonSpecies
import com.cobblemon.mod.common.item.PokemonItem
import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.cobbleranked.feature.validation.TeamValidator
import com.gashi.cobbleranked.infrastructure.config.gui.GuiConfigLoader
import com.gashi.cobbleranked.infrastructure.lang.LangService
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

/**
 * Blacklist categories
 */
enum class BlacklistCategory(val displayName: String) {
    POKEMON("Pokemon"),
    MOVES("Moves"),
    HELD_ITEMS("Held Items"),
    ABILITIES("Abilities"),
    CONSUMABLES("Consumables")
}

/**
 * Sort modes for blacklist
 */
enum class BlacklistSortMode(val displayName: String) {
    ALPHABETICAL_ASC("A → Z"),
    ALPHABETICAL_DESC("Z → A"),
    DEX_NUMBER_ASC("Dex ↑"),
    DEX_NUMBER_DESC("Dex ↓")
}

/**
 * GUI for displaying blacklisted Pokemon, moves, items, and abilities.
 */
class BlacklistGui(
    private val player: ServerPlayerEntity,
    private var format: BattleFormat = BattleFormat.SINGLES,
    private var category: BlacklistCategory = BlacklistCategory.POKEMON,
    private var page: Int = 1,
    private var sortMode: BlacklistSortMode = BlacklistSortMode.ALPHABETICAL_ASC
) : SimpleGui(LangService.getColored("blacklist_gui_title", "{format_name}" to format.name), GuiConfigLoader.getBlacklistGuiConfig().rows) {

    companion object {
        private val SUPPORTED_FORMATS get() = BattleFormat.enabledFormats()
    }

    private val config get() = ServiceLocator.config.battle
    private val guiConfig get() = GuiConfigLoader.getBlacklistGuiConfig()
    private val contentSlots get() = guiConfig.contentSlots
    private val itemsPerPage get() = config.gui.blacklistPageSize.coerceAtMost(contentSlots.size)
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
        } else {
            fillBorder(ItemStack(Items.GRAY_STAINED_GLASS_PANE).apply { set(DataComponentTypes.CUSTOM_NAME, Text.empty()) })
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

        // Show label limits first (e.g., "Legendary: max 1")
        for ((label, limit) in blacklist.labelLimits) {
            displayItems.add(createLabelLimitItem(label, limit))
        }

        // Show banned labels (e.g., "Restricted: BANNED")
        for (label in blacklist.labels) {
            displayItems.add(createBannedLabelItem(label))
        }

        // Collect banned Pokemon names
        val banned = blacklist.pokemon.toMutableList()

        // Resolve Pokemon from banned labels (using Cobblemon's species labels)
        if (blacklist.labels.isNotEmpty()) {
            val labelBanned = resolvePokemonFromLabels(blacklist.labels)
            banned.addAll(labelBanned)
        }

        // Add any additional restricted Pokemon from season preset config
        ServiceLocator.seasonManager?.currentPreset?.getFormat(format)?.restrictedPokemon?.let { overrides ->
            if (overrides.isNotEmpty()) {
                banned.addAll(overrides)
            }
        }

        // Create Pokemon items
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
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("blacklist_label_limit_title",
                "{label}" to labelName, "{limit}" to limit.toString())))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("blacklist_label_limit_lore_1", "{limit}" to limit.toString())),
                Text.literal(LangService.getColored("blacklist_label_limit_lore_2", "{label}" to label)),
                Text.empty(),
                Text.literal(LangService.getColored("blacklist_label_limit_rule"))
            )))
        }
    }

    private fun createBannedLabelItem(label: String): ItemStack {
        val labelName = label.replaceFirstChar { it.uppercase() }
        val config = guiConfig.specialItems.bannedLabel
        return createItemFromMaterial(config.material, config.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("blacklist_banned_label_title",
                "{label}" to labelName)))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("blacklist_banned_label_lore_1", "{label}" to label)),
                Text.literal(LangService.getColored("blacklist_banned_label_lore_2", "{format_name}" to format.name)),
                Text.empty(),
                Text.literal(LangService.getColored("blacklist_banned_label_rule"))
            )))
        }
    }

    /**
     * Resolve Pokemon names from banned labels by scanning all species.
     */
    private fun resolvePokemonFromLabels(labels: List<String>): List<String> {
        val result = mutableListOf<String>()

        getAllSpeciesSafe().forEach { species ->
            // Skip invalid entries
            if (species.name.isBlank() || species.name.lowercase() == "type") return@forEach

            // Check if species has any banned label
            val hasLabel = species.labels.any { speciesLabel ->
                labels.any { it.equals(speciesLabel, ignoreCase = true) }
            }

            if (hasLabel) {
                result.add(species.name)
            }
        }

        return result
    }

    /**
     * Get all Pokemon species with Cobblemon version compatibility.
     */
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

    /**
     * Get Pokemon species by name with Cobblemon version compatibility.
     */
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
        displayPaginatedStrings(banned, "§d")
    }

    private fun loadBannedItems() {
        val blacklist = TeamValidator.getBlacklist(format)
        val banned = sortStrings(blacklist.heldItems)
        displayPaginatedItems(banned)
    }

    private fun loadAbilities() {
        val blacklist = TeamValidator.getBlacklist(format)
        val banned = sortStrings(blacklist.abilities)
        displayPaginatedStrings(banned, "§b")
    }

    private fun loadConsumables() {
        val blacklist = TeamValidator.getBlacklist(format)
        val consumables = blacklist.consumables
        val items = mutableListOf<ItemStack>()

        if (consumables.blockAllHealingItems) {
            // Show summary item when all healing items are blocked
            val allBlockedConfig = guiConfig.specialItems.consumablesAllBlocked
            items.add(createItemFromMaterial(allBlockedConfig.material, allBlockedConfig.customModelData).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("blacklist_consumables_all_blocked_title")))
                set(DataComponentTypes.LORE, LoreComponent(listOf(
                    Text.literal(LangService.getColored("blacklist_consumables_all_blocked_desc")),
                    Text.literal(LangService.getColored("blacklist_consumables_all_blocked_note"))
                )))
            })
        } else {
            // Show individual blocked healing items
            consumables.blockedHealingItems.forEach { itemId ->
                items.add(createConsumableItem(itemId, LangService.getColored("blacklist_blocked_healing_item")))
            }
        }

        // Show blocked status items
        // Status, revival and battle items: everything the queue really blocks (config list + every Cobblemon
        // item of that kind), one icon per item, so e.g. Max Revive shows up and not only Revive.
        val statusLabel = LangService.getColored("blacklist_blocked_status_item")
        com.gashi.cobbleranked.feature.queue.BannedInventory.expandToItemIds(
            com.gashi.cobbleranked.feature.queue.BannedInventory.statusEntries(consumables)
        ).forEach { items.add(createConsumableItem(it, statusLabel)) }

        val revivalLabel = LangService.getColored("blacklist_blocked_revival_item")
        com.gashi.cobbleranked.feature.queue.BannedInventory.expandToItemIds(
            com.gashi.cobbleranked.feature.queue.BannedInventory.revivalEntries(consumables)
        ).forEach { items.add(createConsumableItem(it, revivalLabel)) }

        val battleLabel = LangService.getColored("blacklist_blocked_battle_item")
        com.gashi.cobbleranked.feature.queue.BannedInventory.expandToItemIds(
            com.gashi.cobbleranked.feature.queue.BannedInventory.battleItemEntries(consumables)
        ).forEach { items.add(createConsumableItem(it, battleLabel)) }

        if (items.isEmpty()) {
            // No restrictions - show info item
            val noRestrictionsConfig = guiConfig.specialItems.consumablesNoRestrictions
            items.add(createItemFromMaterial(noRestrictionsConfig.material, noRestrictionsConfig.customModelData).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("blacklist_consumables_no_restrictions_title")))
                set(DataComponentTypes.LORE, LoreComponent(listOf(
                    Text.literal(LangService.getColored("blacklist_consumables_no_restrictions_desc")),
                    Text.literal(LangService.getColored("blacklist_consumables_no_restrictions_note"))
                )))
            })
        }

        displayPaginatedItemStacks(items)
    }

    private fun createConsumableItem(itemId: String, label: String): ItemStack {
        val item = if (itemId.startsWith("#")) {
            // Tag entry - show as special display item
            val tagConfig = guiConfig.specialItems.tagItem
            createItemFromMaterial(tagConfig.material, tagConfig.customModelData).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal("§e$itemId"))
                set(DataComponentTypes.LORE, LoreComponent(listOf(
                    Text.literal(LangService.getColored("blacklist_tag_lore_1")),
                    Text.literal(LangService.getColored("blacklist_tag_lore_2"))
                )))
            }
        } else {
            createMinecraftItem(itemId)
        }
        val currentLore = item.getOrDefault(DataComponentTypes.LORE, LoreComponent(emptyList()))
        val newLore = currentLore.lines().toMutableList()
        newLore.add(Text.literal(""))
        newLore.add(Text.literal(label))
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

    private fun displayPaginatedStrings(items: List<String>, color: String) {
        totalPages = ((items.size + itemsPerPage - 1) / itemsPerPage).coerceAtLeast(1)
        page = page.coerceIn(1, totalPages)

        val startIndex = (page - 1) * itemsPerPage
        val pageItems = items.drop(startIndex).take(itemsPerPage)
        val paperConfig = guiConfig.specialItems.paperItem

        pageItems.forEachIndexed { index, name ->
            if (index < contentSlots.size) {
                val slot = contentSlots[index]
                val item = createItemFromMaterial(paperConfig.material, paperConfig.customModelData).apply {
                    set(DataComponentTypes.CUSTOM_NAME, Text.literal("$color$name"))
                    set(DataComponentTypes.LORE, LoreComponent(listOf(
                        Text.literal(LangService.getColored("blacklist_banned_in_format", "{format_name}" to format.name))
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
                    // Tag entry - show as special display item
                    createItemFromMaterial(tagConfig.material, tagConfig.customModelData).apply {
                        set(DataComponentTypes.CUSTOM_NAME, Text.literal("§e$itemId"))
                        set(DataComponentTypes.LORE, LoreComponent(listOf(
                            Text.literal(LangService.getColored("blacklist_tag_lore_1")),
                            Text.literal(LangService.getColored("blacklist_tag_banned_lore", "{format_name}" to format.name))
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
        // Parse name for form: "Kyurem-Black" → species="Kyurem", form="Black"
        val (speciesName, formName) = parseSpeciesAndForm(name)

        val normalizedSpecies = speciesName.lowercase().replace(Regex("[^a-z0-9]"), "")
        val species = getByNameSafe(normalizedSpecies)

        return if (species != null) {
            // Find matching form if specified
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

            // Create item with form aspects if available
            val pokemonItem = if (matchingForm != null) {
                PokemonItem.from(species, matchingForm.aspects.toSet())
            } else {
                PokemonItem.from(species)
            }

            val hasValidModel = pokemonItem.item != Items.AIR &&
                !Registries.ITEM.getId(pokemonItem.item).toString().contains("substitute")

            if (hasValidModel) {
                pokemonItem.apply {
                    set(DataComponentTypes.LORE, LoreComponent(listOf(
                        Text.literal(LangService.getColored("blacklist_banned_in_format", "{format_name}" to format.name))
                    )))
                }
            } else {
                val paperConfig = guiConfig.specialItems.paperItem
                createItemFromMaterial(paperConfig.material, paperConfig.customModelData).apply {
                    set(DataComponentTypes.CUSTOM_NAME, Text.literal("§c$name"))
                    set(DataComponentTypes.LORE, LoreComponent(listOf(
                        Text.literal(LangService.getColored("blacklist_pokemon_no_model")),
                        Text.literal(LangService.getColored("blacklist_banned_in_format", "{format_name}" to format.name))
                    )))
                }
            }
        } else {
            val notFoundConfig = guiConfig.specialItems.bannedPokemonNotFound
            createItemFromMaterial(notFoundConfig.material, notFoundConfig.customModelData).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal("§c$name"))
                set(DataComponentTypes.LORE, LoreComponent(listOf(
                    Text.literal(LangService.getColored("blacklist_pokemon_not_found")),
                    Text.literal(LangService.getColored("blacklist_banned_in_format", "{format_name}" to format.name))
                )))
            }
        }
    }

    /**
     * Parse species and form from blacklist entry.
     * Supports: "Kyurem-Black", "Necrozma-Dawn-Wings", "Type: Null"
     */
    private fun parseSpeciesAndForm(entry: String): Pair<String, String?> {
        // Handle special cases like "Type: Null"
        val normalized = entry.lowercase().replace(" ", "")
        if (normalized.startsWith("type:") || normalized == "typenull") {
            return Pair(entry, null)
        }

        // Try to find species first with full entry name
        val fullNormalized = entry.lowercase().replace(Regex("[^a-z0-9]"), "")
        if (getByNameSafe(fullNormalized) != null) {
            return Pair(entry, null)
        }

        // Parse "Species-Form" format (using - as separator)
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
                        Text.literal(LangService.getColored("blacklist_banned_in_format", "{format_name}" to format.name))
                    )))
                }
            } else {
                createItemFromMaterial(notFoundConfig.material, notFoundConfig.customModelData).apply {
                    set(DataComponentTypes.CUSTOM_NAME, Text.literal("§c$itemId"))
                }
            }
        } catch (e: Exception) {
            createItemFromMaterial(notFoundConfig.material, notFoundConfig.customModelData).apply {
                set(DataComponentTypes.CUSTOM_NAME, Text.literal("§c$itemId"))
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
        // Navigation buttons (configurable slots)
        val buttons = guiConfig.buttons

        // Category selector
        setItem(buttons.categorySelector.slot, createCategoryButton()) {
            nextCategory()
        }

        // Format toggle
        setItem(buttons.formatToggle.slot, createFormatButton()) {
            nextFormat()
        }

        // Sort toggle
        setItem(buttons.sort.slot, createSortButton()) {
            nextSortMode()
        }

        // Pagination buttons - only show if more than 1 page
        if (totalPages > 1) {
            addPrevPageButton()
            addNextPageButton()
        }

        // Back button
        setItem(buttons.back.slot, createItemFromMaterial(buttons.back.material, buttons.back.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("gui_back_button")))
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
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("blacklist_prev_page")))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("blacklist_page_info",
                    "{gui_page_current}" to page.toString(), "{gui_page_total}" to totalPages.toString())),
                Text.empty(),
                if (page > 1) Text.literal(LangService.getColored("blacklist_click_prev"))
                else Text.literal(LangService.getColored("blacklist_first_page"))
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
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(LangService.getColored("blacklist_next_page")))
            set(DataComponentTypes.LORE, LoreComponent(listOf(
                Text.literal(LangService.getColored("blacklist_page_info",
                    "{gui_page_current}" to page.toString(), "{gui_page_total}" to totalPages.toString())),
                Text.empty(),
                if (page < totalPages) Text.literal(LangService.getColored("blacklist_click_next"))
                else Text.literal(LangService.getColored("blacklist_last_page"))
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
            BlacklistCategory.POKEMON -> LangService.getColored("blacklist_category_pokemon")
            BlacklistCategory.MOVES -> LangService.getColored("blacklist_category_moves")
            BlacklistCategory.HELD_ITEMS -> LangService.getColored("blacklist_category_held_items")
            BlacklistCategory.ABILITIES -> LangService.getColored("blacklist_category_abilities")
            BlacklistCategory.CONSUMABLES -> LangService.getColored("blacklist_category_consumables")
        }
    }

    private fun getSortModeDisplayName(mode: BlacklistSortMode): String {
        return when (mode) {
            BlacklistSortMode.ALPHABETICAL_ASC -> LangService.getColored("sort_mode_alphabetical_asc_name")
            BlacklistSortMode.ALPHABETICAL_DESC -> LangService.getColored("sort_mode_alphabetical_desc_name")
            BlacklistSortMode.DEX_NUMBER_ASC -> LangService.getColored("sort_mode_dex_number_asc_name")
            BlacklistSortMode.DEX_NUMBER_DESC -> LangService.getColored("sort_mode_dex_number_desc_name")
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
        item.set(DataComponentTypes.CUSTOM_NAME, Text.literal(
            LangService.getColored("blacklist_category_title", "{category}" to getCategoryDisplayName(category))))

        val lore = BlacklistCategory.entries.map { cat ->
            val prefix = if (cat == category) LangService.getColored("gui_selector_current") else LangService.getColored("gui_selector_other")
            Text.literal("$prefix${getCategoryDisplayName(cat)}")
        } + listOf(Text.empty(), Text.literal(LangService.getColored("blacklist_click_switch")))

        item.set(DataComponentTypes.LORE, LoreComponent(lore))
        return item
    }

    private fun createFormatButton(): ItemStack {
        val config = guiConfig.buttons.formatToggle
        return createItemFromMaterial(config.material, config.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(
                LangService.getColored("blacklist_format_toggle", "{battle_format}" to format.name)))
            val lore = SUPPORTED_FORMATS.map { f ->
                val prefix = if (f == format) LangService.getColored("gui_selector_current") else LangService.getColored("gui_selector_other")
                Text.literal("$prefix${f.name}")
            } + listOf(Text.empty(), Text.literal(LangService.getColored("blacklist_click_switch")))
            set(DataComponentTypes.LORE, LoreComponent(lore))
        }
    }

    private fun createSortButton(): ItemStack {
        val config = guiConfig.buttons.sort
        return createItemFromMaterial(config.material, config.customModelData).apply {
            set(DataComponentTypes.CUSTOM_NAME, Text.literal(
                LangService.getColored("blacklist_sort_title", "{gui_sort_mode}" to getSortModeDisplayName(sortMode))))
            val lore = BlacklistSortMode.entries.map { mode ->
                val prefix = if (mode == sortMode) LangService.getColored("gui_selector_current") else LangService.getColored("gui_selector_other")
                Text.literal("$prefix${getSortModeDisplayName(mode)}")
            } + listOf(Text.empty(), Text.literal(LangService.getColored("blacklist_click_switch")))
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
        // Reopen GUI to update title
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
