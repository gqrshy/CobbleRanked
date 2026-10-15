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
    val triples: FormatConfig = FormatConfig.defaultTriples()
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

    fun enabledFormats(): List<BattleFormat> = buildList {
        if (singles.enabled) add(BattleFormat.SINGLES)
        if (doubles.enabled) add(BattleFormat.DOUBLES)
        if (triples.enabled) add(BattleFormat.TRIPLES)
    }
}

@Serializable
data class FormatConfig(
    val enabled: Boolean = true,
    val teamSize: Int = 3,
    val selectCount: Int = 3,
    val levelCap: Int = 50,
    val turnTimer: Int = 90,
    val matchDuration: Int = 15,
    // ── Anti-stall: per-player chess-clock (Showdown-style cumulative thinking budget) ──
    // Each player has a TOTAL real-time thinking budget that counts down on their turn and refunds
    // `playerTimerIncrement` seconds after each turn. When a player's budget hits 0 they LOSE
    // (playerTimerTieBreak = TIME), so stalling to drag the shared match clock toward a favorable
    // HP-snapshot tie is strictly self-defeating. NOTE: Cobblemon turns are simultaneous, so both
    // clocks tick concurrently — this is a combined real-time budget, not an alternating chess clock;
    // keep the total generous and increment << turnTimer (else the budget never drains).
    // COMPENSACION (audit #9): hasta ahora onTurnEnd sumaba el incremento 2-3 veces por turno, asi que
    // el presupuesto se auto-inflaba y NUNCA llegaba a 0 — el anti-stall no disparaba jamas. Al hacerlo
    // idempotente, el reloj drena de verdad (~-70s por turno con turnTimer=90/increment=20), y 360s se
    // agotarian en ~5 turnos: perderia por tiempo el que JUEGA, no el que estanca, y castigaria de lleno
    // a los jugadores con lag. Se sube el presupuesto para que el anti-stall siga cubriendo una partida
    // normal larga y solo muerda a quien agota el turno sistematicamente.
    val playerTimer: Int = 900,            // per-player total seconds; 0 = disabled
    val playerTimerIncrement: Int = 20,    // seconds refunded after each turn (must be << turnTimer)
    val playerTimerTieBreak: TieBreakSystem = TieBreakSystem.TIME,
    // Shorter timeout on the forced-switch / post-faint replacement screen (no move decision there),
    // so a KO can't be abused to burn the full turn timer on every faint. 0 = fall back to turnTimer.
    val forcedSwitchTimer: Int = 25,
    // MATCH-timer stall rule (2.0.95): when the overall match timer runs out, a player who used at
    // least this many seconds more of their own clock than the opponent AND at least
    // [matchTimerStallRatio] times as much loses, even if ahead on the board. 0 disables the rule
    // (then: Pokemon left -> % HP -> draw).
    val matchTimerStallMarginSeconds: Int = 60,
    val matchTimerStallRatio: Double = 1.5,
    val megaEvolution: Boolean = true,
    val zMoves: Boolean = true,
    val dynamax: Boolean = false,
    val terastallize: Boolean = false,
    val speciesClause: Boolean = true,
    val itemClause: Int? = 1,
    val ohkoClause: Boolean = true,
    val evasionClause: Boolean = true,
    val endlessBattleClause: Boolean = true,
    val restrictedCount: Int = 1,
    // Consecutive turns a player may let expire before the AFK rule forfeits the match for them.
    val maxConsecutiveAfkTurns: Int = 3,
    // Total auto-resolved turns allowed in one battle (catches "burn one, play one" stalling).
    val maxTotalAfkTurns: Int = 5,
    // Accumulated seconds of expired turns required before an AFK forfeit can trigger. Guards the
    // false positive of a KO chain: three lost forced-switch screens at 25s each is only 75s.
    val afkMinSilenceSeconds: Int = 120,
    @Serializable(with = LenientStringListSerializer::class)
    val restrictedPokemon: List<String> = emptyList(),
    val matchmaking: FormatMatchmaking = FormatMatchmaking(),
    val blacklist: BlacklistConfig = BlacklistConfig()
) {
    /**
     * The per-player budget actually armed for a battle, clamped so it can be REACHED before the
     * match clock kills the game.
     *
     * WHY THIS EXISTS (measured, not theoretical): with the shipped defaults the personal clock was
     * mathematically unreachable, which is why "[PlayerTimer] Player X ran out of time" had never
     * appeared once in any server log in the mod's entire history:
     *
     *     playerTimer 900s, turnTimer 90s, increment 20s  ->  70s net drained per turn
     *     900 / 70  ~= 13 turns  ->  13 x 90s ~= 1170s of wall time needed
     *     matchDuration 15 min   =  900s      ->  the match ALWAYS dies first
     *
     * So the anti-stall rule the server owner had configured was silently inert for the mod's whole
     * lifetime. This clamp keeps the budget at a value the game can actually burn through.
     *
     * The 0.75 factor is not decoration: the personal clock only ticks between onTurnStart and
     * onTurnEnd, while the match clock runs continuously — animations, dispatches and switch
     * screens are wall time the match pays for and the player does not. That gap is what the 25%
     * margin absorbs.
     */
    fun effectivePlayerTimer(): Int {
        if (playerTimer <= 0) return 0
        val net = (turnTimer - playerTimerIncrement).coerceAtLeast(1)
        val wallSecondsNeeded = playerTimer.toDouble() * turnTimer / net
        val budgetWall = 0.75 * matchDuration * 60
        if (wallSecondsNeeded <= budgetWall) return playerTimer
        return (budgetWall * net / turnTimer).toInt().coerceAtLeast(60)
    }

    companion object {
        fun defaultSingles() = FormatConfig(
            enabled = true, teamSize = 3, selectCount = 3, levelCap = 100,
            turnTimer = 90, matchDuration = 15, megaEvolution = true, zMoves = true,
            dynamax = false, terastallize = false, speciesClause = true,
            itemClause = 1, ohkoClause = true, evasionClause = true,
            endlessBattleClause = true, restrictedCount = 1,
            playerTimer = 360, playerTimerIncrement = 20,
            playerTimerTieBreak = TieBreakSystem.TIME, forcedSwitchTimer = 25
        )

        fun defaultDoubles() = FormatConfig(
            enabled = true, teamSize = 4, selectCount = 4, levelCap = 50,
            turnTimer = 120, matchDuration = 20, megaEvolution = false, zMoves = false,
            dynamax = false, terastallize = true, speciesClause = true,
            itemClause = 1, ohkoClause = true, evasionClause = true,
            endlessBattleClause = true, restrictedCount = 2,
            playerTimer = 420, playerTimerIncrement = 25,
            playerTimerTieBreak = TieBreakSystem.TIME, forcedSwitchTimer = 30
        )

        fun defaultTriples() = FormatConfig(
            enabled = false, teamSize = 6, selectCount = 6, levelCap = 50,
            turnTimer = 150, matchDuration = 25, megaEvolution = false, zMoves = false,
            dynamax = false, terastallize = false, speciesClause = true,
            itemClause = 1, ohkoClause = true, evasionClause = true,
            endlessBattleClause = true, restrictedCount = 2,
            playerTimer = 480, playerTimerIncrement = 30,
            playerTimerTieBreak = TieBreakSystem.TIME, forcedSwitchTimer = 35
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
    val blockedRevivalItems: List<String> = emptyList(),
    // X items, Dire Hit, Guard Spec, Ethers and Elixirs (2.0.97). Each block* switch also bans every Cobblemon
    // item of its kind, not just the ids listed next to it: see BannedInventory.
    val blockBattleItems: Boolean = true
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
