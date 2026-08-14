package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import com.gashi.cobbleranked.infrastructure.lang.LangService;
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

@Mixin(ServerPlayNetworkHandler.class)
public class EquipmentSlotClickMixin {

    @Shadow
    public ServerPlayerEntity player;

    private static final int HELMET_SLOT = 5;
    private static final int CHESTPLATE_SLOT = 6;
    private static final int LEGGINGS_SLOT = 7;
    private static final int BOOTS_SLOT = 8;
    private static final int OFFHAND_SLOT = 45;

    @Unique
    private static Class<?> trinketSlotClass;
    @Unique
    private static boolean trinketClassChecked = false;

    @Unique
    private static Class<?> accessoriesSlotClass;
    @Unique
    private static boolean accessoriesClassChecked = false;

    @Inject(method = "onClickSlot", at = @At("HEAD"), cancellable = true)
    private void cobbleranked$onClickSlot(ClickSlotC2SPacket packet, CallbackInfo ci) {
        if (!RestrictionService.INSTANCE.shouldBlockEquipmentChange(player.getUuid())) {
            return;
        }

        int slotIndex = packet.getSlot();
        int syncId = packet.getSyncId();

        if (syncId == 0) {
            if (isEquipmentSlot(slotIndex)) {
                blockAndSync(ci);
                return;
            }

            if (isTrinketSlot(slotIndex)) {
                blockAndSync(ci);
                return;
            }

            if (isAccessoriesSlot(slotIndex)) {
                blockAndSync(ci);
            }
        } else {
            if (isTrinketSlot(slotIndex) || isAccessoriesSlot(slotIndex)) {
                blockAndSync(ci);
            }
        }
    }

    @Unique
    private void blockAndSync(CallbackInfo ci) {
        player.sendMessage(LangService.INSTANCE.getText("restriction_equipment_change_blocked"), false);
        player.currentScreenHandler.syncState();
        ci.cancel();
    }

    @Unique
    private boolean isEquipmentSlot(int slot) {
        return slot == HELMET_SLOT || slot == CHESTPLATE_SLOT ||
               slot == LEGGINGS_SLOT || slot == BOOTS_SLOT ||
               slot == OFFHAND_SLOT;
    }

    @Unique
    private boolean isTrinketSlot(int slotIndex) {
        if (!trinketClassChecked) {
            trinketClassChecked = true;
            try {
                trinketSlotClass = Class.forName("dev.emi.trinkets.api.TrinketSlot");
            } catch (ClassNotFoundException e) {
                trinketSlotClass = null;
            }
        }

        if (trinketSlotClass == null) {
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
        return trinketSlotClass.isInstance(slot);
    }

    @Unique
    private boolean isAccessoriesSlot(int slotIndex) {
        if (!accessoriesClassChecked) {
            accessoriesClassChecked = true;
            try {
                accessoriesSlotClass = Class.forName("io.wispforest.accessories.menu.AccessoriesSlot");
            } catch (ClassNotFoundException e) {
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
