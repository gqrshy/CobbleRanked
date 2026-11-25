package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import com.gashi.cobbleranked.infrastructure.lang.LangService;
import com.gashi.cobbleranked.integration.fabric.InventarioSync;
import net.minecraft.network.packet.c2s.play.ClickSlotC2SPacket;
import net.minecraft.screen.slot.Slot;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Mixin to block equipment slot changes (armor/offhand/trinkets/accessories) when restricted.
 * v2.0.29 parity: Added Accessories mod slot support, blocks in all screen handlers.
 */
@Mixin(ServerPlayNetworkHandler.class)
public class EquipmentSlotClickMixin {

    @Shadow
    public ServerPlayerEntity player;

    // Player inventory armor slots (helmet=5, chest=6, legs=7, boots=8) and offhand (45)
    private static final int HELMET_SLOT = 5;
    private static final int CHESTPLATE_SLOT = 6;
    private static final int LEGGINGS_SLOT = 7;
    private static final int BOOTS_SLOT = 8;
    private static final int OFFHAND_SLOT = 45;

    // Cached Trinkets class for reflection (null if Trinkets not present)
    @Unique
    private static Class<?> trinketSlotClass;
    @Unique
    private static boolean trinketClassChecked = false;

    // Cached Accessories class for reflection (null if Accessories not present) - v2.0.29 parity
    @Unique
    private static Class<?> accessoriesSlotClass;
    @Unique
    private static boolean accessoriesClassChecked = false;

    @Inject(method = "onClickSlot", at = @At("HEAD"), cancellable = true)
    private void cobbleranked$onClickSlot(ClickSlotC2SPacket packet, CallbackInfo ci) {
        if (!RestrictionService.INSTANCE.shouldBlockEquipmentChange(player.getUuid())) {
            return;
        }

        // CRITICAL FIX (audit C4): exempt our own GUIs so reward-claim / queue-button clicks
        // on slots that happen to land on equipment indices (5/6/7/8/45) aren't silently
        // swallowed. Our GUIs never let the player actually change equipment — they only
        // route clicks to mod handlers.
        if (player.currentScreenHandler instanceof com.gashi.cobbleranked.presentation.gui.CobbleRankedManagedScreen) {
            return;
        }

        int slotIndex = packet.getSlot();
        int syncId = packet.getSyncId();

        // Check if this is the player inventory (syncId 0)
        if (syncId == 0) {
            // Block standard equipment slots
            if (isEquipmentSlot(slotIndex)) {
                blockAndSync(ci);
                return;
            }

            // Block trinket slots (if Trinkets mod is present)
            if (isTrinketSlot(slotIndex)) {
                blockAndSync(ci);
                return;
            }

            // Block accessories slots (if Accessories mod is present) - v2.0.29 parity
            if (isAccessoriesSlot(slotIndex)) {
                blockAndSync(ci);
            }
        } else {
            // v2.0.29 parity: block trinket/accessories slots in non-player screens too
            if (isTrinketSlot(slotIndex) || isAccessoriesSlot(slotIndex)) {
                blockAndSync(ci);
            }
        }
    }

    @Unique
    private void blockAndSync(CallbackInfo ci) {
        player.sendMessage(LangService.INSTANCE.getText("restriction_equipment_change_blocked"), false);
        // 2.4.43 · never the creative cursor (InventarioSync)
        InventarioSync.reenviar(player, player.currentScreenHandler);
        ci.cancel();
    }

    @Unique
    private boolean isEquipmentSlot(int slot) {
        return slot == HELMET_SLOT || slot == CHESTPLATE_SLOT ||
               slot == LEGGINGS_SLOT || slot == BOOTS_SLOT ||
               slot == OFFHAND_SLOT;
    }

    /**
     * Check if the slot at the given index is a TrinketSlot (using reflection).
     */
    @Unique
    private boolean isTrinketSlot(int slotIndex) {
        // Lazy-load TrinketSlot class
        if (!trinketClassChecked) {
            trinketClassChecked = true;
            try {
                trinketSlotClass = Class.forName("dev.emi.trinkets.api.TrinketSlot");
            } catch (ClassNotFoundException e) {
                // Trinkets not installed
                trinketSlotClass = null;
            }
        }

        if (trinketSlotClass == null) {
            return false;
        }

        // Get the slot from the screen handler
        if (player.currentScreenHandler == null) {
            return false;
        }
        var slots = player.currentScreenHandler.slots;
        if (slotIndex < 0 || slotIndex >= slots.size()) {
            return false;
        }

        Slot slot = slots.get(slotIndex);
        return trinketSlotClass.isInstance(slot);
    }

    /**
     * Check if the slot at the given index is an AccessoriesSlot (using reflection).
     * v2.0.29 parity: Supports io.wispforest.accessories mod.
     */
    @Unique
    private boolean isAccessoriesSlot(int slotIndex) {
        // Lazy-load AccessoriesSlot class
        if (!accessoriesClassChecked) {
            accessoriesClassChecked = true;
            try {
                accessoriesSlotClass = Class.forName("io.wispforest.accessories.menu.AccessoriesSlot");
            } catch (ClassNotFoundException e) {
                // Accessories not installed
                accessoriesSlotClass = null;
            }
        }

        if (accessoriesSlotClass == null) {
            return false;
        }

        if (player.currentScreenHandler == null) {
            return false;
        }
        var slots = player.currentScreenHandler.slots;
        if (slotIndex < 0 || slotIndex >= slots.size()) {
            return false;
        }

        Slot slot = slots.get(slotIndex);
        return accessoriesSlotClass.isInstance(slot);
    }
}
