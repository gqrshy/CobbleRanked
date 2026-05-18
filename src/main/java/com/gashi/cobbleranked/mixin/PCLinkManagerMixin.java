package com.gashi.cobbleranked.mixin;

import com.cobblemon.mod.common.api.storage.pc.PCStore;
import com.cobblemon.mod.common.api.storage.pc.link.PCLink;
import com.cobblemon.mod.common.api.storage.pc.link.PCLinkManager;
import com.gashi.cobbleranked.ServiceLocator;
import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import com.gashi.cobbleranked.infrastructure.lang.LangService;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.UUID;
import kotlin.jvm.functions.Function1;

/**
 * Intercepts PC link creation to block PC access during queue, match preparation, or battle.
 */
@Mixin(value = PCLinkManager.class, remap = false)
public class PCLinkManagerMixin {

    @Inject(
        method = "addLink(Ljava/util/UUID;Lcom/cobblemon/mod/common/api/storage/pc/PCStore;Lkotlin/jvm/functions/Function1;)V",
        at = @At("HEAD"),
        cancellable = true,
        remap = false,
        require = 0
    )
    @SuppressWarnings({"rawtypes", "unchecked"})
    private void cobbleranked$onAddLink(UUID playerID, PCStore pcStore, Function1 condition, CallbackInfo ci) {
        if (shouldBlockPcAccess(playerID)) {
            ci.cancel();
            sendBlockedMessage(playerID);
        }
    }

    @Inject(
        method = "addLink(Lcom/cobblemon/mod/common/api/storage/pc/link/PCLink;)V",
        at = @At("HEAD"),
        cancellable = true,
        remap = false,
        require = 0
    )
    private void cobbleranked$onAddLinkDirect(PCLink pcLink, CallbackInfo ci) {
        if (shouldBlockPcAccess(pcLink.getPlayerID())) {
            ci.cancel();
            sendBlockedMessage(pcLink.getPlayerID());
        }
    }

    private boolean shouldBlockPcAccess(UUID playerID) {
        // Check restriction level
        return RestrictionService.INSTANCE.shouldBlockPcAccess(playerID);
    }

    private void sendBlockedMessage(UUID playerID) {
        ServerPlayerEntity player = getPlayer(playerID);
        if (player != null) {
            player.sendMessage(LangService.INSTANCE.getText("restriction_pc_blocked"), false);
        }
    }

    private ServerPlayerEntity getPlayer(UUID playerID) {
        var server = ServiceLocator.INSTANCE.getServer();
        if (server != null) {
            return server.getPlayerManager().getPlayer(playerID);
        }
        return null;
    }
}
