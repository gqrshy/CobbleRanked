package com.gashi.cobbleranked.feature.restriction

import com.cobblemon.mod.common.block.PCBlock
import com.gashi.cobbleranked.infrastructure.lang.LangService
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.event.player.AttackEntityCallback
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import net.fabricmc.fabric.api.event.player.UseEntityCallback
import net.fabricmc.fabric.api.event.player.UseItemCallback
import net.minecraft.block.*
import net.minecraft.entity.player.PlayerEntity
import net.minecraft.entity.EquipmentSlot
import com.cobblemon.mod.common.entity.pokemon.PokemonEntity
import net.minecraft.entity.passive.*
import net.minecraft.entity.vehicle.BoatEntity
import net.minecraft.entity.vehicle.MinecartEntity
import net.minecraft.item.BlockItem
import net.minecraft.item.Equipment
import net.minecraft.item.Items
import net.minecraft.server.network.ServerPlayerEntity
import net.minecraft.util.ActionResult
import net.minecraft.util.TypedActionResult

/**
 * Fabric event listener for player action restrictions.
 */
object ActionRestrictionListener {

    fun register() {
        registerItemEvents()
        registerBlockEvents()
        registerEntityEvents()
        registerCombatEvents()
        registerFlightCheck()
    }

    private fun registerItemEvents() {
        UseItemCallback.EVENT.register { player, world, hand ->
            if (world.isClient || player !is ServerPlayerEntity) {
                return@register TypedActionResult.pass(player.getStackInHand(hand))
            }

            val stack = player.getStackInHand(hand)
            val uuid = player.uuid

            // Item use check
            if (RestrictionService.shouldBlockItemUse(uuid)) {
                return@register TypedActionResult.fail(stack)
            }

            // Equipment change check (armor/equippable items)
            val item = stack.item
            if (item is Equipment) {
                if (RestrictionService.shouldBlockEquipmentChange(uuid)) {
                    return@register TypedActionResult.fail(stack)
                }
            }

            // Projectile check
            if (item == Items.BOW || item == Items.CROSSBOW || item == Items.TRIDENT ||
                item == Items.SNOWBALL || item == Items.EGG) {
                if (RestrictionService.shouldBlockProjectileLaunch(uuid)) {
                    return@register TypedActionResult.fail(stack)
                }
            }

            TypedActionResult.pass(stack)
        }
    }

    private fun registerBlockEvents() {
        PlayerBlockBreakEvents.BEFORE.register { world, player, pos, state, blockEntity ->
            if (player !is ServerPlayerEntity) return@register true

            if (RestrictionService.shouldBlockBlockBreak(player.uuid)) {
                return@register false
            }
            true
        }

        UseBlockCallback.EVENT.register { player, world, hand, hitResult ->
            if (world.isClient || player !is ServerPlayerEntity) {
                return@register ActionResult.PASS
            }

            val uuid = player.uuid
            val stack = player.getStackInHand(hand)

            // Block place check
            if (stack.item is BlockItem) {
                if (RestrictionService.shouldBlockBlockPlace(uuid)) {
                    return@register ActionResult.FAIL
                }
            }

            val block = world.getBlockState(hitResult.blockPos).block

            // PC access check (Cobblemon PC block) - MUST be checked BEFORE other block interactions
            if (block is PCBlock) {
                if (RestrictionService.shouldBlockPcAccess(uuid)) {
                    player.sendMessage(LangService.getText("restriction_pc_blocked"), false)
                    return@register ActionResult.FAIL
                }
            }

            // Container access check
            if (block is ChestBlock || block is BarrelBlock || block is ShulkerBoxBlock ||
                block is EnderChestBlock || block is HopperBlock ||
                block is DispenserBlock || block is DropperBlock) {
                if (RestrictionService.shouldBlockContainerAccess(uuid)) {
                    return@register ActionResult.FAIL
                }
            }

            if (block is CraftingTableBlock || block is AnvilBlock || block is GrindstoneBlock ||
                block is StonecutterBlock || block is SmithingTableBlock || block is LoomBlock ||
                block is BlastFurnaceBlock || block is SmokerBlock || block is BrewingStandBlock ||
                block is AbstractCauldronBlock || block is EnchantingTableBlock || block is AbstractFurnaceBlock) {
                if (RestrictionService.shouldBlockWorkstationAccess(uuid)) {
                    return@register ActionResult.FAIL
                }
            }

            // Block interact check (doors, buttons, levers, etc.)
            if (block is DoorBlock || block is TrapdoorBlock || block is FenceGateBlock ||
                block is ButtonBlock || block is LeverBlock) {
                if (RestrictionService.shouldBlockBlockInteract(uuid)) {
                    return@register ActionResult.FAIL
                }
            }

            ActionResult.PASS
        }
    }

    private fun registerEntityEvents() {
        UseEntityCallback.EVENT.register { player, world, hand, entity, hitResult ->
            if (world.isClient || player !is ServerPlayerEntity) {
                return@register ActionResult.PASS
            }

            val uuid = player.uuid

            if (entity is PokemonEntity) {
                // ANTI-DUPE: battle-clone entities are NEVER interactable, no matter who clicks or
                // when. After a forfeit the clone lingers a few seconds with restrictions already
                // cleared — interacting with it could extract its held item while the original
                // party Pokémon kept the real one (item duplication).
                if (com.gashi.cobbleranked.feature.battle.BattleCloneRegistry.isClone(entity.pokemon.uuid)) {
                    return@register ActionResult.FAIL
                }
                if (RestrictionService.isRestricted(uuid)) {
                    return@register ActionResult.FAIL
                }
            }

            // Mount check
            if (entity is AbstractHorseEntity || entity is BoatEntity ||
                entity is MinecartEntity || entity is PigEntity || entity is StriderEntity) {
                if (RestrictionService.shouldBlockEntityMount(uuid)) {
                    return@register ActionResult.FAIL
                }
            }

            // Entity interact check
            if (RestrictionService.shouldBlockEntityInteract(uuid)) {
                return@register ActionResult.FAIL
            }

            ActionResult.PASS
        }
    }

    private fun registerCombatEvents() {
        AttackEntityCallback.EVENT.register { player, world, hand, entity, hitResult ->
            if (world.isClient || player !is ServerPlayerEntity) {
                return@register ActionResult.PASS
            }

            val uuid = player.uuid

            // ANTI-DUPE: attacking a lingering battle-clone entity could kill it and drop its held
            // item — same duplication vector as interacting with it. Always blocked.
            if (entity is PokemonEntity &&
                com.gashi.cobbleranked.feature.battle.BattleCloneRegistry.isClone(entity.pokemon.uuid)
            ) {
                return@register ActionResult.FAIL
            }

            // PvP check (2.4.19: attacker or target in any ranked phase, see PvpGuard)
            if (entity is PlayerEntity) {
                if (RestrictionService.shouldBlockPvp(uuid) || PvpGuard.blocks(entity.uuid, uuid)) {
                    PvpGuard.tell(player)
                    return@register ActionResult.FAIL
                }
            } else {
                // PvE check
                if (RestrictionService.shouldBlockPve(uuid) || RestrictionService.shouldBlockEntityDamage(uuid)) {
                    return@register ActionResult.FAIL
                }
            }

            ActionResult.PASS
        }

        // 2.4.19 · Every damage path, not only melee: arrows, tridents, thrown potions, pets.
        // 2.4.20 · Plus damage a player may cause without being named (poison ticks, explosions, lightning).
        ServerLivingEntityEvents.ALLOW_DAMAGE.register { entity, source, _ ->
            if (entity !is ServerPlayerEntity) return@register true
            val attacker = PvpGuard.playerBehind(source)
            val unattributed = source.attacker == null && PvpGuard.isUnattributedType(source)
            if (!PvpGuard.cancels(entity.uuid, attacker, unattributed)) return@register true
            if (attacker != null) entity.server.playerManager.getPlayer(attacker)?.let { PvpGuard.tell(it) }
            false
        }
    }

    private fun registerFlightCheck() {
        ServerTickEvents.END_SERVER_TICK.register { server ->
            server.playerManager.playerList.forEach { player ->
                if (player.abilities.flying && RestrictionService.shouldBlockFlight(player.uuid)) {
                    player.abilities.flying = false
                    player.sendAbilitiesUpdate()
                }
            }
        }
    }
}
