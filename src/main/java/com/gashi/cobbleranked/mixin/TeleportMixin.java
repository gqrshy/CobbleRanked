package com.gashi.cobbleranked.mixin;

import com.gashi.cobbleranked.feature.restriction.RestrictionService;
import com.gashi.cobbleranked.feature.restriction.TeleportGuard;
import net.minecraft.entity.Entity;
import net.minecraft.network.packet.s2c.play.PositionFlag;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.world.TeleportTarget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

/**
 * Blocks player teleportation while a restriction profile forbids it (queue / ready check / arena).
 *
 * WHY IT IS TARGETED AT ServerPlayerEntity AND NOT Entity
 * -------------------------------------------------------
 * The previous version injected into {@code Entity.teleportTo(TeleportTarget)} and then early-returned
 * for anything that was not a player — but {@code ServerPlayerEntity} OVERRIDES {@code teleportTo},
 * so for a player the override runs and the injection never fired. Combined with {@code require = 0},
 * which silences a mixin that fails to apply, the whole thing was dead code: `blockTeleport: true`
 * was set in restrictions.yaml and enforced nothing. Players were being pulled out of arenas
 * mid-battle and the match was left half-dead.
 *
 * Verified against the 1.21.1 mapped jar, the teleport surface of a player is:
 *   teleportTo(TeleportTarget)                                  cross-dimension
 *   teleport(ServerWorld, x, y, z, Set&lt;PositionFlag&gt;, yaw, pitch)  the general API most callers use
 *   requestTeleport(x, y, z)                                    same-world reposition
 * All three are covered here. `require = 1` on purpose: if a future Minecraft or mapping change moves
 * these, the server must fail loudly at boot instead of silently letting players walk out of ranked
 * matches again.
 *
 * Blocking the MOVEMENT rather than the command name is deliberate. A command blacklist only stops
 * the spellings somebody remembered to list, and misses Bukkit-side plugins, portals, pearls and
 * anything added later; the teleport itself is the one choke point they all funnel through.
 */
@Mixin(ServerPlayerEntity.class)
public abstract class TeleportMixin {

    @Inject(method = "teleportTo(Lnet/minecraft/world/TeleportTarget;)Lnet/minecraft/entity/Entity;",
            at = @At("HEAD"), cancellable = true, require = 1)
    private void cobbleranked$blockDimensionTeleport(TeleportTarget target, CallbackInfoReturnable<Entity> cir) {
        if (cobbleranked$denied()) {
            cir.setReturnValue(null);
        }
    }

    @Inject(method = "teleport(Lnet/minecraft/server/world/ServerWorld;DDDLjava/util/Set;FF)Z",
            at = @At("HEAD"), cancellable = true, require = 1)
    private void cobbleranked$blockTeleport(
            ServerWorld world, double x, double y, double z,
            Set<PositionFlag> flags, float yaw, float pitch,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (cobbleranked$denied()) {
            cir.setReturnValue(false);
        }
    }

    @Inject(method = "requestTeleport(DDD)V", at = @At("HEAD"), cancellable = true, require = 1)
    private void cobbleranked$blockRequestTeleport(double x, double y, double z, CallbackInfo ci) {
        if (cobbleranked$denied()) {
            ci.cancel();
        }
    }

    /**
     * The 6-arg convenience overload. Covering it matters: for a SAME-world teleport its body goes
     * straight to {@code networkHandler.requestTeleport(DDDFF)} and never touches any of the methods
     * above, so it was a clean way around the block. Intercepting here rather than in
     * ServerPlayNetworkHandler on purpose — that class also issues legitimate position corrections,
     * and cancelling those would rubber-band players.
     */
    @Inject(method = "teleport(Lnet/minecraft/server/world/ServerWorld;DDDFF)V",
            at = @At("HEAD"), cancellable = true, require = 1)
    private void cobbleranked$blockSimpleTeleport(
            ServerWorld world, double x, double y, double z, float yaw, float pitch, CallbackInfo ci
    ) {
        if (cobbleranked$denied()) {
            ci.cancel();
        }
    }

    /**
     * True when this teleport must be refused. Also tells the player why — silently swallowing the
     * teleport looks like a broken command and generates a support ticket instead of understanding.
     */
    private boolean cobbleranked$denied() {
        try {
            ServerPlayerEntity player = (ServerPlayerEntity) (Object) this;
            java.util.UUID uuid = player.getUuid();

            // Our own arena entry / exit teleports run inside TeleportGuard.allowing {}.
            if (TeleportGuard.INSTANCE.isAllowed(uuid)) {
                return false;
            }
            if (!RestrictionService.INSTANCE.shouldBlockTeleport(uuid)) {
                return false;
            }

            player.sendMessage(
                Text.literal("§c✖ §fNo puedes teletransportarte durante una partida ranked."),
                true
            );
            org.slf4j.LoggerFactory.getLogger("CobbleRanked-Restriction")
                .info("[Teleport] bloqueado teletransporte de {} (nivel {})",
                        uuid, RestrictionService.INSTANCE.getLevel(uuid));
            return true;
        } catch (Exception e) {
            // Never let this guard break a teleport path on an unexpected error: failing open keeps
            // the server usable, and the miss shows up in the log.
            org.slf4j.LoggerFactory.getLogger("CobbleRanked-Restriction")
                .warn("[Teleport] guard fallo, permitiendo el teletransporte: {}", e.toString());
            return false;
        }
    }
}
