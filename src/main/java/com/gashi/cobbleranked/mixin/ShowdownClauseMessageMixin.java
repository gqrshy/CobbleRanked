package com.gashi.cobbleranked.mixin;

import com.cobblemon.mod.common.api.battles.model.PokemonBattle;
import com.cobblemon.mod.common.battles.interpreter.instructions.UnknownInstruction;
import com.gashi.cobbleranked.integration.cobblemon.BattleMessageTranslator;
import kotlin.Unit;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = UnknownInstruction.class, remap = false)
public class ShowdownClauseMessageMixin {

    @Inject(method = "invoke", at = @At("HEAD"), cancellable = true, remap = false)
    private void cobbleranked$translateClauseMessage(PokemonBattle battle, CallbackInfo ci) {
        try {
            UnknownInstruction self = (UnknownInstruction) (Object) this;
            String raw = self.getBattleMessage().getRawMessage();
            Text translated = BattleMessageTranslator.INSTANCE.translateIfClauseMessage(raw);
            if (translated == null) {
                return;
            }
            battle.dispatchGo(() -> {
                battle.broadcastChatMessage(translated);
                return Unit.INSTANCE;
            });
            ci.cancel();
        } catch (Exception ignored) {
        }
    }
}
