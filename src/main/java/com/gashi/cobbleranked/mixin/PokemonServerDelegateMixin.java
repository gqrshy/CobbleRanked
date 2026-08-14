package com.gashi.cobbleranked.mixin;

import com.cobblemon.mod.common.entity.pokemon.PokemonEntity;
import com.cobblemon.mod.common.entity.pokemon.PokemonServerDelegate;
import com.cobblemon.mod.common.pokemon.Pokemon;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = PokemonServerDelegate.class, remap = false)
public class PokemonServerDelegateMixin {

    @Inject(method = "doDeathDrops", at = @At("HEAD"), cancellable = true)
    private void cobbleranked$cancelBattleCloneDeathDrops(CallbackInfo ci) {
        PokemonServerDelegate self = (PokemonServerDelegate) (Object) this;
        PokemonEntity entity = self.getEntity();
        Pokemon pokemon = entity != null ? entity.getPokemon() : null;
        if (pokemon != null && pokemon.isBattleClone()) {
            ci.cancel();
        }
    }
}
