package com.gashi.cobbleranked.presentation.gui

import com.gashi.cobbleranked.infrastructure.config.gui.GuiButtonConfig
import com.gashi.cobbleranked.infrastructure.lang.LangService
import net.minecraft.component.DataComponentTypes
import net.minecraft.component.type.LoreComponent
import net.minecraft.item.Item
import net.minecraft.item.ItemStack
import net.minecraft.item.Items
import net.minecraft.registry.Registries
import net.minecraft.util.Identifier

/**
 * Utility extensions for creating GUI items from config.
 */

fun createGuiItem(materialId: String, customModelData: Int? = null): ItemStack {
    return try {
        val identifier = if (":" in materialId) {
            val parts = materialId.split(":")
            Identifier.of(parts[0].lowercase(), parts[1].lowercase())
        } else {
            Identifier.of("minecraft", materialId.lowercase())
        }

        val item: Item = Registries.ITEM.getOrEmpty(identifier).orElse(Items.BARRIER)
        val stack = ItemStack(item)

        if (customModelData != null) {
            stack.set(DataComponentTypes.CUSTOM_MODEL_DATA, net.minecraft.component.type.CustomModelDataComponent(customModelData))
        }

        stack
    } catch (e: Exception) {
        ItemStack(Items.BARRIER)
    }
}

fun SimpleGui.createButtonFromConfig(config: GuiButtonConfig, vararg replacements: Pair<String, String>): ItemStack {
    val stack = createGuiItem(config.material, config.customModelData)
    stack.set(DataComponentTypes.CUSTOM_NAME, LangService.getText(config.displayname, *replacements))

    if (config.lore.isNotEmpty()) {
        val loreLines = config.lore.map { LangService.getText(it, *replacements) }
        stack.set(DataComponentTypes.LORE, LoreComponent(loreLines))
    }

    return stack
}
