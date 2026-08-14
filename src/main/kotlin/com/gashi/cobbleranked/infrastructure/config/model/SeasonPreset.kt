package com.gashi.cobbleranked.infrastructure.config.model

import com.gashi.cobbleranked.core.model.BattleFormat
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

object LenientStringListSerializer : KSerializer<List<String>> {
    private val listSerializer = ListSerializer(String.serializer())
    override val descriptor: SerialDescriptor = listSerializer.descriptor

    override fun serialize(encoder: Encoder, value: List<String>) {
        listSerializer.serialize(encoder, value)
    }

    override fun deserialize(decoder: Decoder): List<String> {
        return try {
            listSerializer.deserialize(decoder)
        } catch (e: Exception) {
            org.slf4j.LoggerFactory.getLogger(LenientStringListSerializer::class.java)
                .warn("Failed to parse string list in config, using empty list: {}", e.message)
            emptyList()
        }
    }
}

object LabelLimitsSerializer : KSerializer<Map<String, Int>> {
    private val mapSerializer = MapSerializer(String.serializer(), Int.serializer())
    override val descriptor: SerialDescriptor = mapSerializer.descriptor

    override fun serialize(encoder: Encoder, value: Map<String, Int>) {
        mapSerializer.serialize(encoder, value)
    }

    override fun deserialize(decoder: Decoder): Map<String, Int> {
        return try {
            mapSerializer.deserialize(decoder)
        } catch (e: Exception) {
            org.slf4j.LoggerFactory.getLogger(LabelLimitsSerializer::class.java)
                .warn("Failed to parse label limits in config, using empty map: {}", e.message)
            emptyMap()
        }
    }
}

@Serializable
data class SeasonPreset(
    val name: String = "Default Season",
    val singles: FormatConfig = FormatConfig.defaultSingles(),
    val doubles: FormatConfig = FormatConfig.defaultDoubles(),
    val triples: FormatConfig = FormatConfig.defaultTriples(),
    val randomSingles: RandomBattleRules = RandomBattleRules(),
    val randomDoubles: RandomBattleRules = RandomBattleRules(),
    val randomTriples: RandomBattleRules = RandomBattleRules()
) {
    companion object {
        fun default() = SeasonPreset()
    }

    fun getFormat(format: BattleFormat): FormatConfig = when (format) {
        BattleFormat.SINGLES, BattleFormat.RANDOM_SINGLES -> singles
        BattleFormat.DOUBLES, BattleFormat.RANDOM_DOUBLES -> doubles
        BattleFormat.TRIPLES, BattleFormat.RANDOM_TRIPLES -> triples
    }

    fun getFormat(formatName: String): FormatConfig =
        when (formatName.uppercase()) {
            "SINGLES", "RANDOM_SINGLES" -> singles
            "DOUBLES", "RANDOM_DOUBLES" -> doubles
            "TRIPLES", "RANDOM_TRIPLES" -> triples
            else -> singles
        }

    fun getRandomRules(format: BattleFormat): RandomBattleRules? = when (format) {
        BattleFormat.RANDOM_SINGLES -> randomSingles
        BattleFormat.RANDOM_DOUBLES -> randomDoubles
        BattleFormat.RANDOM_TRIPLES -> randomTriples
        else -> null
    }

    fun resolveSetsFile(format: BattleFormat): String? = getRandomRules(format)?.setsFile

    fun enabledFormats(): List<BattleFormat> = buildList {
        if (singles.enabled) add(BattleFormat.SINGLES)
        if (doubles.enabled) add(BattleFormat.DOUBLES)
        if (triples.enabled) add(BattleFormat.TRIPLES)
    }
}

@Serializable
data class RandomBattleRules(
    val enabled: Boolean = true,
    val setsFile: String? = null,
    val sleepClause: Boolean = true,
    val megaEvolution: Boolean = false,
    val zMoves: Boolean = false,
    val dynamax: Boolean = false,
    val terastallize: Boolean = true,
    @Serializable(with = LenientStringListSerializer::class)
    val limitedSpecies: List<String> = emptyList(),
    @Serializable(with = LenientStringListSerializer::class)
    val excludedSpecies: List<String> = emptyList()
)

@Serializable
data class FormatConfig(
    val enabled: Boolean = true,
    val teamSize: Int = 3,
    val selectCount: Int = 3,
    val levelCap: Int = 50,
    val turnTimer: Int = 90,
    val matchDuration: Int = 15,
    val playerTimerSeconds: Int = 0,
    val playerTimerIncrement: Int = 0,
    val playerTimerTieBreak: TieBreakSystem = TieBreakSystem.TIME,
    val megaEvolution: Boolean = true,
    val zMoves: Boolean = true,
    val dynamax: Boolean = false,
    val terastallize: Boolean = false,
    val speciesClause: Boolean = true,
    val itemClause: Int? = 1,
    val sleepClause: Boolean = true,
    val limitSleepMoves: Boolean = false,
    val smogonSleepClause: Boolean = false,
    val ohkoClause: Boolean = true,
    val evasionClause: Boolean = true,
    val moveLegality: MoveLegalityMode = MoveLegalityMode.DISABLED,
    val endlessBattleClause: Boolean = true,
    val restrictedCount: Int = 1,
    @Serializable(with = LenientStringListSerializer::class)
    val restrictedPokemon: List<String> = emptyList(),
    val matchmaking: FormatMatchmaking = FormatMatchmaking(),
    val blacklist: BlacklistConfig = BlacklistConfig()
) {
    companion object {
        fun defaultSingles() = FormatConfig(
            enabled = true, teamSize = 3, selectCount = 3, levelCap = 100,
            turnTimer = 90, matchDuration = 15, megaEvolution = true, zMoves = true,
            dynamax = false, terastallize = false, speciesClause = true,
            itemClause = 1, sleepClause = true, ohkoClause = true, evasionClause = true,
            endlessBattleClause = true, restrictedCount = 1
        )

        fun defaultDoubles() = FormatConfig(
            enabled = true, teamSize = 4, selectCount = 4, levelCap = 50,
            turnTimer = 120, matchDuration = 20, megaEvolution = false, zMoves = false,
            dynamax = false, terastallize = true, speciesClause = true,
            itemClause = 1, sleepClause = true, ohkoClause = true, evasionClause = true,
            endlessBattleClause = true, restrictedCount = 2
        )

        fun defaultTriples() = FormatConfig(
            enabled = true, teamSize = 6, selectCount = 6, levelCap = 50,
            turnTimer = 150, matchDuration = 25, megaEvolution = false, zMoves = false,
            dynamax = false, terastallize = false, speciesClause = true,
            itemClause = 1, sleepClause = true, ohkoClause = true, evasionClause = true,
            endlessBattleClause = true, restrictedCount = 2
        )
    }
}

@Serializable
data class FormatMatchmaking(
    val enforceEloRange: Boolean = true,
    val initialRange: Int = 200,
    val expansionDelay: Int = 30,
    val expansionRate: Int = 50,
    val maxMultiplier: Double = 3.0,
    val immediateMatchRange: Int = 100
) {
    fun getExpandedRange(waitTimeSeconds: Long): Int {
        if (expansionDelay <= 0 || waitTimeSeconds < expansionDelay) {
            return initialRange
        }
        val expansions = ((waitTimeSeconds - expansionDelay) / expansionDelay).toInt()
        val expanded = initialRange + expansions * expansionRate
        return expanded.coerceAtMost((initialRange * maxMultiplier).toInt())
    }
}

@Serializable
data class BlacklistConfig(
    val pokemon: List<String> = emptyList(),
    val moves: List<String> = emptyList(),
    val abilities: List<String> = emptyList(),
    @Serializable(with = LenientStringListSerializer::class)
    val heldItems: List<String> = emptyList(),
    @Serializable(with = LenientStringListSerializer::class)
    val labels: List<String> = emptyList(),
    @Serializable(with = LabelLimitsSerializer::class)
    val labelLimits: Map<String, Int> = emptyMap(),
    val inventoryItems: List<String> = emptyList(),
    val consumables: ConsumablesConfig = ConsumablesConfig(),
    val specialFormat: SpecialFormatConfig = SpecialFormatConfig()
)

@Serializable
data class ConsumablesConfig(
    val blockAllHealingItems: Boolean = true,
    val blockedHealingItems: List<String> = emptyList(),
    val blockStatusHealingItems: Boolean = true,
    val blockedStatusItems: List<String> = emptyList(),
    val blockRevivalItems: Boolean = true,
    val blockedRevivalItems: List<String> = emptyList()
)

@Serializable
data class SpecialFormatConfig(
    val enabled: Boolean = false,
    val type: SpecialFormatType = SpecialFormatType.NONE,
    val dexRangeMin: Int = 1,
    val dexRangeMax: Int = 1025
)

@Serializable
enum class SpecialFormatType {
    NONE,
    BABY_CUP,
    LITTLE_CUP,
    MONOTYPE,
    SHINY_ONLY,
    DEX_RANGE,
    NFE
}

@Serializable
enum class TieBreakSystem {
    HEALTH,
    TIME
}

@Serializable
enum class MoveLegalityMode {
    /** Preserve the legacy behavior and do not validate moves against learnsets. */
    DISABLED,

    /** Allow only Cobblemon's current legal learnset entries. */
    CURRENT,

    /** Allow current entries and entries explicitly marked as legacy. */
    CURRENT_AND_LEGACY,

    /** Allow every Cobblemon learnset entry, including special/event moves. */
    ANY
}
