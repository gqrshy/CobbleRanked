package com.gashi.cobbleranked.presentation.gui

import com.gashi.cobbleranked.CobbleRankedMod
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.entity.player.PlayerInventory
import net.minecraft.inventory.SimpleInventory
import net.minecraft.item.ItemStack
import net.minecraft.screen.GenericContainerScreenHandler
import net.minecraft.screen.NamedScreenHandlerFactory
import net.minecraft.screen.ScreenHandler
import net.minecraft.screen.ScreenHandlerType
import net.minecraft.screen.slot.SlotActionType
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.text.Text
import java.util.UUID

open class SimpleGui(
    protected var title: String,
    protected val rows: Int = 6
) {
    protected val size = rows * 9
    protected val inventory = SimpleInventory(size)
    protected val clickHandlers = mutableMapOf<Int, (ClickEvent) -> Unit>()
    protected val guiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var allowClose = false
    // Guards against an infinite open→close→reopen recursion in onClosed (StackOverflowError that
    // crashes the whole server on Arclight, where opening an inventory synchronously closes the
    // previous one and re-fires onClosed). Stays true for the duration of a re-open so the close
    // it triggers is ignored instead of spawning another re-open.
    @Volatile
    private var reopening = false
    private val screenHandlerType: ScreenHandlerType<*> = when (rows) {
        1 -> ScreenHandlerType.GENERIC_9X1
        2 -> ScreenHandlerType.GENERIC_9X2
        3 -> ScreenHandlerType.GENERIC_9X3
        4 -> ScreenHandlerType.GENERIC_9X4
        5 -> ScreenHandlerType.GENERIC_9X5
        else -> ScreenHandlerType.GENERIC_9X6
    }

    protected open fun canPlayerClose(player: ServerPlayerEntity): Boolean = true

    fun setItem(slot: Int, item: ItemStack, onClick: ((ClickEvent) -> Unit)? = null) {
        if (slot in 0 until size) {
            inventory.setStack(slot, item)
            onClick?.let { clickHandlers[slot] = it }
        }
    }

    fun clearItems() {
        for (i in 0 until size) {
            inventory.setStack(i, ItemStack.EMPTY)
        }
        clickHandlers.clear()
    }

    fun fillBorder(item: ItemStack) {
        val borderSlots = (0 until 9) + (size - 9 until size) +
            (9 until size - 9 step 9) + (17 until size - 9 step 9)
        borderSlots.forEach { inventory.setStack(it, item) }
    }

    protected fun createItemFromMaterial(materialId: String, customModelData: Int? = null): ItemStack {
        return try {
            val identifier = if (":" in materialId) {
                val parts = materialId.split(":")
                net.minecraft.util.Identifier.of(parts[0].lowercase(), parts[1].lowercase())
            } else {
                net.minecraft.util.Identifier.of("minecraft", materialId.lowercase())
            }
            val item = net.minecraft.registry.Registries.ITEM.getOrEmpty(identifier).orElse(net.minecraft.item.Items.BARRIER)
            val stack = net.minecraft.item.ItemStack(item)
            if (customModelData != null) {
                stack.set(net.minecraft.component.DataComponentTypes.CUSTOM_MODEL_DATA,
                    net.minecraft.component.type.CustomModelDataComponent(customModelData))
            }
            stack
        } catch (_: Exception) {
            net.minecraft.item.ItemStack(net.minecraft.item.Items.BARRIER)
        }
    }

    fun allowClose() {
        allowClose = true
    }

    open fun open(player: ServerPlayerEntity) {
        allowClose = false
        player.openHandledScreen(object : NamedScreenHandlerFactory {
            override fun createMenu(syncId: Int, playerInventory: PlayerInventory, p: PlayerEntity): ScreenHandler {
                return object : GenericContainerScreenHandler(screenHandlerType, syncId, playerInventory, inventory, rows), CobbleRankedManagedScreen {
                    override fun onSlotClick(slotIndex: Int, button: Int, actionType: SlotActionType, p: PlayerEntity) {
                        if (slotIndex in 0 until inventory.size()) {
                            // Fire handler on every common click family so the player can interact
                            // via left-click, right-click, shift+click (QUICK_MOVE), Q-drop (THROW)
                            // and number-row hot-swap (SWAP). Other action types (CLONE in creative,
                            // PICKUP_ALL, etc.) are ignored to avoid surprising side-effects.
                            val accepted = actionType == SlotActionType.PICKUP ||
                                actionType == SlotActionType.QUICK_MOVE ||
                                actionType == SlotActionType.THROW ||
                                actionType == SlotActionType.SWAP
                            if (clickHandlers.containsKey(slotIndex) && accepted) {
                                val event = ClickEvent(
                                    player = player,
                                    slot = slotIndex,
                                    clickedItem = inventory.getStack(slotIndex),
                                    leftClick = button == 0,
                                    rightClick = button == 1
                                )
                                clickHandlers[slotIndex]?.invoke(event)
                            }
                            return
                        }
                        super.onSlotClick(slotIndex, button, actionType, p)
                    }

                    override fun quickMove(p: PlayerEntity, slotIndex: Int): ItemStack = ItemStack.EMPTY

                    override fun canUse(p: PlayerEntity): Boolean = true

                    override fun onClosed(p: PlayerEntity) {
                        super.onClosed(p)
                        // CRITICAL: this close may have been triggered by our OWN in-progress
                        // re-open (Arclight closes the previous inventory when opening a new one).
                        // Re-opening again here is exactly what caused the infinite recursion /
                        // StackOverflowError that crashed the server. Ignore it, and do NOT cancel
                        // the scope (the re-open in flight will keep the GUI alive).
                        if (reopening) return
                        if (p is ServerPlayerEntity && !allowClose && !canPlayerClose(p) && !p.isRemoved) {
                            // GUI prevented from closing — re-open without cancelling scope (timers must continue)
                            reopening = true
                            p.server.execute {
                                try {
                                    if (!p.isRemoved && !allowClose) open(p)
                                } finally {
                                    reopening = false
                                }
                            }
                        } else {
                            guiScope.cancel()
                        }
                    }
                }
            }

            override fun getDisplayName(): Text = Text.literal(title)
        })
    }

    fun close(player: ServerPlayerEntity) {
        allowClose = true
        player.closeHandledScreen()
    }

    data class ClickEvent(
        val player: ServerPlayerEntity,
        val slot: Int,
        val clickedItem: ItemStack,
        val leftClick: Boolean,
        val rightClick: Boolean
    )

    companion object {
        private val playersOpening = mutableSetOf<UUID>()

        /**
         * Force clear the opening state for a player.
         */
        fun forceClearOpeningState(playerUuid: UUID) {
            playersOpening.remove(playerUuid)
        }
    }
}
