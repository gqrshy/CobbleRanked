package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import com.gashi.cobbleranked.infrastructure.lang.LangService;
import net.minecraft.network.packet.c2s.play.CommandExecutionC2SPacket;
import net.minecraft.server.network.ServerPlayNetworkHandler;
import net.minecraft.server.network.ServerPlayerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerPlayNetworkHandler.class)
public class CommandExecutionMixin {

    @Shadow
    public ServerPlayerEntity player;

    @Inject(method = "onCommandExecution", at = @At("HEAD"), cancellable = true)
    private void cobbleranked$onCommandExecution(CommandExecutionC2SPacket packet, CallbackInfo ci) {
        // 2.2.0 · any command of the player drops a Ranked shop list still being read (it would cover the screen this
        // command opens, e.g. another shop's sc_revisa). Before the command runs, so the steps it takes itself count.
        // Ranked's own payment is left out: it moves the step itself, only when it answers (Codex r3 #1).
        com.gashi.cobbleranked.presentation.fancymenu.RankedExtra.INSTANCE.comando(player.getUuid(), packet.command());
        String command = packet.command();
        if (command == null || command.isEmpty()) return;
        if (RestrictionService.INSTANCE.isCommandBlocked(player.getUuid(), command)) {
            player.sendMessage(LangService.INSTANCE.getText("restriction_command_blocked"), false);
            ci.cancel();
        }
    }
}
