package com.gashi.cobbleranked.infrastructure.config.model

import kotlinx.serialization.Serializable

/**
 * When a cosmetic effect fires. Each value maps to a real Cobblemon event hook.
 */
@Serializable
enum class CosmeticTrigger {
    /** A rival Pokémon fainted because of you — CobblemonEvents.BATTLE_FAINTED. */
    KO,

    /** You won the ranked match — CobblemonEvents.BATTLE_VICTORY. */
    VICTORY,

    /** You mega-evolved / terastallized / used a Z-move — MEGA_EVOLUTION, TERASTALLIZATION, ZPOWER_USED. */
    TRANSFORM,

    /** The battle started — CobblemonEvents.BATTLE_STARTED_POST. */
    ENTRANCE
}

/**
 * A single purchasable cosmetic effect.
 *
 * Cosmetic ONLY: particles + sound. Nothing here may touch battle state, ELO or rewards — a ranked
 * ladder where advantage is purchasable is worthless (and violates Mojang's commercial guidelines).
 */
@Serializable
data class CosmeticEffect(
    val id: String,
    val trigger: CosmeticTrigger,
    /** Shown in the shop GUI. Supports & colour codes. */
    val displayName: String,
    /** SCC price. 0 = free (e.g. a default effect everyone owns). */
    val priceScc: Int = 0,
    /** Shop icon. */
    val icon: String = "minecraft:blaze_powder",
    val customModelData: Int? = null,
    val lore: List<String> = emptyList(),
    /** Particle id, e.g. "minecraft:flame", "minecraft:soul", "minecraft:heart". */
    val particle: String = "minecraft:flame",
    val particleCount: Int = 40,
    /** Random spread (blocks) around the origin. */
    val particleSpread: Double = 0.6,
    val particleSpeed: Double = 0.05,
    /** Optional sound id, e.g. "minecraft:entity.lightning_bolt.thunder". Blank = no sound. */
    val sound: String = "",
    val soundVolume: Float = 1.0f,
    val soundPitch: Float = 1.0f,
    /** Set false to retire an effect (owners keep it, it just leaves the shop). */
    val purchasable: Boolean = true,
    /**
     * Optional LuckPerms node that grants this effect for free (e.g. a donor rank perk).
     * Blank = SCC purchase only.
     */
    val permission: String = "",
    /** Free-text tag, e.g. "S3". Used only for display/rotation bookkeeping. */
    val season: String = ""
)

@Serializable
data class CosmeticsConfig(
    val enabled: Boolean = true,
    val effects: List<CosmeticEffect> = defaultEffects()
) {
    fun byId(id: String): CosmeticEffect? = effects.firstOrNull { it.id.equals(id, ignoreCase = true) }
    fun byTrigger(trigger: CosmeticTrigger): List<CosmeticEffect> = effects.filter { it.trigger == trigger }
}

private fun defaultEffects(): List<CosmeticEffect> = listOf(
    // ---------------- K.O. ----------------
    CosmeticEffect(
        id = "ko_flames", trigger = CosmeticTrigger.KO,
        displayName = "&c&lLlamarada", priceScc = 300,
        icon = "minecraft:blaze_powder",
        lore = listOf("&7Una explosión de llamas al", "&7debilitar un Pokémon rival."),
        particle = "minecraft:flame", particleCount = 60, particleSpread = 0.7,
        sound = "minecraft:entity.blaze.shoot", soundPitch = 0.8f
    ),
    CosmeticEffect(
        id = "ko_souls", trigger = CosmeticTrigger.KO,
        displayName = "&8&lAlmas", priceScc = 375,
        icon = "minecraft:soul_lantern",
        lore = listOf("&7El alma del rival se escapa..."),
        particle = "minecraft:soul", particleCount = 50, particleSpread = 0.6,
        sound = "minecraft:particle.soul_escape", soundPitch = 0.7f
    ),
    CosmeticEffect(
        id = "ko_thunder", trigger = CosmeticTrigger.KO,
        displayName = "&e&lTrueno", priceScc = 450,
        icon = "minecraft:lightning_rod",
        lore = listOf("&7Un rayo cosmético fulmina", "&7al Pokémon debilitado."),
        particle = "minecraft:electric_spark", particleCount = 80, particleSpread = 0.8,
        sound = "minecraft:entity.lightning_bolt.thunder", soundVolume = 0.5f, soundPitch = 1.2f
    ),
    CosmeticEffect(
        id = "ko_hearts", trigger = CosmeticTrigger.KO,
        displayName = "&d&lSin Rencor", priceScc = 180,
        icon = "minecraft:poppy",
        lore = listOf("&7Derrótalo con cariño."),
        particle = "minecraft:heart", particleCount = 25, particleSpread = 0.5,
        sound = "minecraft:entity.cat.purr"
    ),

    // ---------------- VICTORY ----------------
    CosmeticEffect(
        id = "win_fireworks", trigger = CosmeticTrigger.VICTORY,
        displayName = "&6&lFuegos Artificiales", priceScc = 375,
        icon = "minecraft:firework_rocket",
        lore = listOf("&7Celebra la victoria a lo grande."),
        particle = "minecraft:firework", particleCount = 120, particleSpread = 1.2,
        sound = "minecraft:entity.firework_rocket.large_blast", soundVolume = 0.8f
    ),
    CosmeticEffect(
        id = "win_totem", trigger = CosmeticTrigger.VICTORY,
        displayName = "&a&lAura de Campeón", priceScc = 525,
        icon = "minecraft:totem_of_undying",
        lore = listOf("&7Un aura dorada envuelve", "&7al ganador."),
        particle = "minecraft:totem_of_undying", particleCount = 150, particleSpread = 1.0,
        sound = "minecraft:item.totem.use", soundVolume = 0.6f
    ),

    // ---------------- TRANSFORM (mega / tera / Z) ----------------
    CosmeticEffect(
        id = "tf_endrod", trigger = CosmeticTrigger.TRANSFORM,
        displayName = "&b&lDestello Estelar", priceScc = 450,
        icon = "minecraft:end_rod",
        lore = listOf("&7Al mega-evolucionar,", "&7teracristalizar o usar Movimiento Z."),
        particle = "minecraft:end_rod", particleCount = 100, particleSpread = 1.0,
        sound = "minecraft:block.beacon.activate", soundVolume = 0.7f, soundPitch = 1.4f
    ),
    CosmeticEffect(
        id = "tf_dragon", trigger = CosmeticTrigger.TRANSFORM,
        displayName = "&5&lAliento Dracónico", priceScc = 600,
        icon = "minecraft:dragon_breath",
        lore = listOf("&7Poder ancestral al transformarte."),
        particle = "minecraft:dragon_breath", particleCount = 120, particleSpread = 1.1,
        sound = "minecraft:entity.ender_dragon.growl", soundVolume = 0.4f, soundPitch = 1.6f
    ),

    // ---------------- ENTRANCE ----------------
    CosmeticEffect(
        id = "in_portal", trigger = CosmeticTrigger.ENTRANCE,
        displayName = "&5&lEntrada Dimensional", priceScc = 300,
        icon = "minecraft:ender_pearl",
        lore = listOf("&7Apareces entre partículas", "&7del End al empezar el combate."),
        particle = "minecraft:portal", particleCount = 100, particleSpread = 1.0,
        sound = "minecraft:entity.enderman.teleport"
    ),
    CosmeticEffect(
        id = "in_cloud", trigger = CosmeticTrigger.ENTRANCE,
        displayName = "&f&lNiebla de Batalla", priceScc = 180,
        icon = "minecraft:white_wool",
        lore = listOf("&7Una nube envuelve la arena", "&7cuando empieza tu combate."),
        particle = "minecraft:cloud", particleCount = 80, particleSpread = 1.2,
        sound = "minecraft:block.snow.break", soundPitch = 0.6f
    )
)
