package com.gashi.cobbleranked.mixin;

import com.cobblemon.mod.common.battles.ActiveBattlePokemon;
import com.cobblemon.mod.common.battles.InBattleMove;
import com.cobblemon.mod.common.battles.MoveActionResponse;
import com.cobblemon.mod.common.battles.ShowdownMoveset;
import com.gashi.cobbleranked.ServiceLocator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.UUID;
import java.util.stream.Collectors;

/**
 * FREEZE FIX ("move 0"). Cobblemon builds the Showdown line as:
 *
 * <pre>"move ${moveset.moves.indexOfFirst { it.id == moveName } + 1}"</pre>
 *
 * When the submitted move name is NOT in the moveset the lookup yields -1, and -1 + 1 = 0 —
 * Showdown move slots are 1-indexed, so {@code move 0} is ALWAYS rejected with
 * {@code |error|[Invalid choice] Can't move: Your X doesn't have a move 0}. Cobblemon's
 * ErrorInstruction then leaves the actor in the unrecoverable DEAD STATE (mustChoose=true,
 * request=null): the client's re-choice is silently dropped (setActionResponses returns early on
 * request==null) and the battle is frozen for BOTH players. Measured in production on Kalos:
 * 24/24 [Invalid choice] rejections were this exact line, ~1 per day, each one freezing a ranked
 * match until TurnTimerService's watchdog force-wrote a raw "default" 6s later.
 *
 * MoveActionResponse.isValid rejects the same condition, so the choice should never survive
 * setActionResponses — the write path evidently sees a different moveset than the validation path.
 * Rather than guess at that upstream divergence, this guards the last point where the damage is
 * still reversible: a "move 0" is never a legal intent, only ever a failed lookup, so we swap it
 * for Showdown's "default" (always legal — it auto-resolves a move server-side, exactly what the
 * turn-timeout path already submits). The turn resolves normally instead of freezing, and the WARN
 * carries the data needed to chase the root cause without another deploy.
 *
 * Scoped to tracked (ranked/casual) battles: outside them we leave Cobblemon's behaviour alone.
 */
@Mixin(value = MoveActionResponse.class, remap = false)
public abstract class MoveActionResponseMixin {

    @Inject(method = "toShowdownString", at = @At("RETURN"), cancellable = true)
    private void cobbleranked$rejectMoveZero(
            ActiveBattlePokemon activeBattlePokemon,
            ShowdownMoveset showdownMoveset,
            CallbackInfoReturnable<String> cir
    ) {
        try {
            String out = cir.getReturnValue();
            // "move 0" is emitted bare or followed by a target / gimmick suffix. An index can never
            // render as "0<digit>", but match on the boundary anyway so a future format change
            // cannot make this silently over-match.
            if (out == null || !(out.equals("move 0") || out.startsWith("move 0 "))) {
                return;
            }

            UUID battleId = activeBattlePokemon.getActor().getBattle().getBattleId();
            if (!ServiceLocator.INSTANCE.getBattleStateManager().isTrackedBattle(battleId)) {
                return;
            }

            org.slf4j.LoggerFactory.getLogger("CobbleRanked-TurnTimer").warn(
                "[MoveGuard] Showdown line '{}' would have frozen battle {} (move '{}' is not in the "
                    + "moveset for {} — available: [{}]). Substituting 'default'.",
                out,
                battleId,
                ((MoveActionResponse) (Object) this).getMoveName(),
                cobbleranked$pokemonName(activeBattlePokemon),
                cobbleranked$moveIds(showdownMoveset)
            );

            cir.setReturnValue("default");
        } catch (Exception e) {
            // Never let the guard itself break a battle: on any failure leave Cobblemon's original
            // return value in place — the watchdog dead-state recovery is still behind us.
            org.slf4j.LoggerFactory.getLogger("CobbleRanked-TurnTimer")
                .warn("[MoveGuard] guard failed, leaving original action untouched: {}", e.toString());
        }
    }

    private static String cobbleranked$pokemonName(ActiveBattlePokemon active) {
        try {
            return active.getBattlePokemon() != null
                ? active.getBattlePokemon().getName().getString()
                : "?";
        } catch (Exception e) {
            return "?";
        }
    }

    private static String cobbleranked$moveIds(ShowdownMoveset moveset) {
        try {
            if (moveset == null) {
                return "<null moveset>";
            }
            return moveset.getMoves().stream()
                .map(InBattleMove::getId)
                .collect(Collectors.joining(", "));
        } catch (Exception e) {
            return "?";
        }
    }
}
