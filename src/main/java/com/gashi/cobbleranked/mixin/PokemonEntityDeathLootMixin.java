package com.gashi.cobbleranked.mixin;

import com.cobblemon.mod.common.entity.pokemon.PokemonEntity;
import com.cobblemon.mod.common.pokemon.Pokemon;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.server.world.ServerWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = PokemonEntity.class, remap = false)
public abstract class PokemonEntityDeathLootMixin {

    @Inject(
        method = "method_16080(Lnet/minecraft/class_3218;Lnet/minecraft/class_1282;)V",
        at = @At("HEAD"),
        cancellable = true,
        remap = false
    )
    private void cobbleranked$cancelBattleCloneLoot(ServerWorld world, DamageSource source, CallbackInfo ci) {
        PokemonEntity self = (PokemonEntity) (Object) this;
        Pokemon pokemon = self.getPokemon();
        if (pokemon != null && pokemon.isBattleClone()) {
            ci.cancel();
        }
    }
}
