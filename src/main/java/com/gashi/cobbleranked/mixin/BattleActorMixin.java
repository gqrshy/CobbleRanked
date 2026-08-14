package com.gashi.cobbleranked.mixin;

import com.cobblemon.mod.common.api.battles.model.actor.BattleActor;
import com.cobblemon.mod.common.battles.ActiveBattlePokemon;
import com.cobblemon.mod.common.battles.PassActionResponse;
import com.cobblemon.mod.common.battles.ShowdownActionRequest;
import com.cobblemon.mod.common.battles.ShowdownActionResponse;
import com.cobblemon.mod.common.battles.SwitchActionResponse;
import com.cobblemon.mod.common.battles.actor.PlayerBattleActor;
import com.cobblemon.mod.common.battles.pokemon.BattlePokemon;
import com.gashi.cobbleranked.CobbleRankedMod;
import com.gashi.cobbleranked.ServiceLocator;
import com.gashi.cobbleranked.feature.battle.TurnTimerService;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Mixin(value = BattleActor.class, remap = false)
public abstract class BattleActorMixin {

    @Inject(method = "setActionResponses", at = @At("HEAD"))
    private void cobbleranked$clearStaleResponses(List<ShowdownActionResponse> responses, CallbackInfo ci) {
        try {
            BattleActor actor = (BattleActor) (Object) this;
            if (!actor.getResponses().isEmpty()) {
                CobbleRankedMod.INSTANCE.getLogger().warn(
                        "[cobbleranked] Clearing {} stale action response(s) left by a previous partial failure (actor {})",
                        actor.getResponses().size(), actor.getUuid());
                actor.getResponses().clear();
            }
        } catch (Exception ignored) {
        }
    }

    @Inject(method = "setActionResponses", at = @At("HEAD"))
    private void cobbleranked$onActionResponse(List<ShowdownActionResponse> responses, CallbackInfo ci) {
        try {
            BattleActor actor = (BattleActor) (Object) this;

            if (!(actor instanceof PlayerBattleActor)) {
                return;
            }

            UUID actorUuid = actor.getUuid();
            UUID battleId = ServiceLocator.INSTANCE.getBattleStateManager().getBattleIdByPlayer(actorUuid);

            if (battleId == null) {
                return;
            }

            // Only cancel timer for tracked battles (ranked or casual)
            if (!ServiceLocator.INSTANCE.getBattleStateManager().isTrackedBattle(battleId)) {
                return;
            }

            TurnTimerService.INSTANCE.cancelTimer(battleId, actorUuid);
        } catch (Exception ignored) {
        }
    }

    // Fix doubles soft-lock: replace invalid forced pass with switch to first living bench Pokemon.
    @ModifyVariable(method = "setActionResponses", at = @At("HEAD"), argsOnly = true)
    private List<ShowdownActionResponse> cobbleranked$replaceInvalidForcedPass(List<ShowdownActionResponse> responses) {
        try {
            BattleActor actor = (BattleActor) (Object) this;
            if (!(actor instanceof PlayerBattleActor)) {
                return responses;
            }
            ShowdownActionRequest request = actor.getRequest();
            if (request == null || !request.getForceSwitch().contains(true)) {
                return responses;
            }
            UUID battleId = ServiceLocator.INSTANCE.getBattleStateManager().getBattleIdByPlayer(actor.getUuid());
            if (battleId == null || !ServiceLocator.INSTANCE.getBattleStateManager().isTrackedBattle(battleId)) {
                return responses;
            }

            Set<UUID> unavailable = new HashSet<>();
            for (ActiveBattlePokemon active : actor.getSide().getActivePokemon()) {
                BattlePokemon onField = active.getBattlePokemon();
                if (onField != null) unavailable.add(onField.getUuid());
            }
            for (ShowdownActionResponse response : responses) {
                if (response instanceof SwitchActionResponse switchResponse) {
                    unavailable.add(switchResponse.getNewPokemonId());
                }
            }

            List<Boolean> forceSwitch = request.getForceSwitch();
            List<ShowdownActionResponse> fixed = null;
            for (int i = 0; i < responses.size(); i++) {
                if (!(responses.get(i) instanceof PassActionResponse)) continue;
                if (i >= forceSwitch.size() || !forceSwitch.get(i)) continue;
                if (i >= actor.getActivePokemon().size()) continue;

                // Revival Blessing also arrives as forceSwitch; the pass/revive choice is legitimate.
                BattlePokemon slotPokemon = actor.getActivePokemon().get(i).getBattlePokemon();
                UUID slotUuid = slotPokemon != null ? slotPokemon.getUuid() : null;
                boolean reviving = slotUuid != null && request.getSide() != null
                        && request.getSide().getPokemon().stream().anyMatch(p -> p.getReviving() && slotUuid.equals(p.getUuid()));
                if (reviving) continue;

                BattlePokemon bench = null;
                for (BattlePokemon candidate : actor.getPokemonList()) {
                    if (candidate.getHealth() > 0 && !unavailable.contains(candidate.getUuid())) {
                        bench = candidate;
                        break;
                    }
                }
                if (bench == null) continue;

                if (fixed == null) fixed = new ArrayList<>(responses);
                fixed.set(i, new SwitchActionResponse(bench.getUuid()));
                unavailable.add(bench.getUuid());
                CobbleRankedMod.INSTANCE.getLogger().info(
                        "[cobbleranked] Replaced invalid forced pass with switch to {} (slot {}, actor {})",
                        bench.getUuid(), i, actor.getUuid());
            }
            return fixed != null ? fixed : responses;
        } catch (Exception ignored) {
            return responses;
        }
    }
}
