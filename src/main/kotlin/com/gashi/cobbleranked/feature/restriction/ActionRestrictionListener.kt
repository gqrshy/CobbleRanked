package com.gashi.cobbleranked.feature.restriction

import com.cobblemon.mod.common.block.PCBlock
import com.gashi.cobbleranked.infrastructure.lang.LangService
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

            if (RestrictionService.shouldBlockItemUse(uuid)) {
                return@register TypedActionResult.fail(stack)
            }

            val item = stack.item
            if (item is Equipment) {
                if (RestrictionService.shouldBlockEquipmentChange(uuid)) {
                    return@register TypedActionResult.fail(stack)
                }
            }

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

            if (stack.item is BlockItem) {
                if (RestrictionService.shouldBlockBlockPlace(uuid)) {
                    return@register ActionResult.FAIL
                }
            }

            val block = world.getBlockState(hitResult.blockPos).block

            if (block is PCBlock) {
                if (RestrictionService.shouldBlockPcAccess(uuid)) {
                    player.sendMessage(LangService.getText("restriction_pc_blocked"), false)
                    return@register ActionResult.FAIL
                }
            }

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
                if (RestrictionService.isRestricted(uuid)) {
                    return@register ActionResult.FAIL
                }
            }

            if (entity is AbstractHorseEntity || entity is BoatEntity ||
                entity is MinecartEntity || entity is PigEntity || entity is StriderEntity) {
                if (RestrictionService.shouldBlockEntityMount(uuid)) {
                    return@register ActionResult.FAIL
                }
            }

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

            if (entity is PlayerEntity) {
                if (RestrictionService.shouldBlockPvp(uuid)) {
                    player.sendMessage(LangService.getText("listener_cannot_pvp"), false)
                    return@register ActionResult.FAIL
                }
            } else {
                if (RestrictionService.shouldBlockPve(uuid) || RestrictionService.shouldBlockEntityDamage(uuid)) {
                    return@register ActionResult.FAIL
                }
            }

            ActionResult.PASS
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
