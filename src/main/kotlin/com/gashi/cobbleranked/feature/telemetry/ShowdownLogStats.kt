package com.gashi.cobbleranked.feature.telemetry

/**
 * 2.4.0 · Pure counter over the Showdown protocol of one battle (anti win-trade plan v2, §3.2).
 *
 * Input: Cobblemon's `PokemonBattle.battleLog` entries (each one may hold several protocol lines, e.g.
 * "update\n|\n|t:|…\n|move|…"); lines sent TO Showdown start with '>' and are ignored. Counts are per
 * ACTION of a side: every `|move|` that is not called by another move opens an action, and the action
 * has an effect when any of its targets (or the user, for self-boosts and heals) got damage, a status, a
 * stat change or another effect; a spread move that hits one foe and is immune on the other is ONE action
 * WITH effect. `|cant|` is a lost action. Switches: before turn 1 = leads (ignored); replacing a fainted
 * Pokémon or `|drag|` = forced; a switch inside its own side's move action = pivot (U-turn…); anything else
 * = voluntary (a voluntary switch is also an action of its side). Faint replacements are tracked per
 * POSITION (p1a, p1b…), so in doubles a partner's U-turn before the hole is filled stays a pivot.
 * Action boundaries follow the protocol: the empty `|` line opens the residual phase (poison, weather,
 * Leech Seed… before `|upkeep|`), so residual effects never land on the last move; `-activate|X|confusion`
 * opens X's next attempt. `dmgPct` = sum of the % of HP the side's direct move damage took from each foe Pokémon,
 * divided by the foe team size (0-100). Residual damage (`[from]` poison, weather, items) never counts.
 *
 * `|split|pN` is followed by the secret line (exact HP) and the public one (%): only the public one is read,
 * so nothing is counted twice. No `|win|`/`|tie|` = protocol cut = `parcial`.
 *
 * 2.4.3 · Who CHOSE an action and who DEALT a hit are kept apart:
 * - attempts: `|move|` (not called), a voluntary switch, `|cant|` (the `[of]` Pokémon when present: Damp names
 *   the holder first and the attacker in `[of]`), and a confusion self-hit (`-activate|X|confusion` followed by
 *   `-damage|X|…|[from] confusion` with no `|move|`) = a lost action of X;
 * - effects of the current action: a forced switch of a foe (`|drag|`: Roar, Whirlwind, Dragon Tail) and
 *   `|swap|` (Ally Switch) count; a block (`-activate` of Protect-likes, Safeguard, Misty/Electric/Psychic
 *   Terrain) and a stat change of magnitude 0 do not;
 * - forced switches also include the Pokémon that leaves by Eject Button / Eject Pack (`-enditem`) or by
 *   Emergency Exit / Wimp Out (`-activate|X|ability: …`): its replacement is neither an action nor voluntary;
 * - hit author: a move copied by Dancer (`|move|…|[from]ability: Dancer`) deals its damage for the dancer's
 *   side, and a Future Sight / Doom Desire that lands in the residual phase (`-end|X|move: Future Sight` then
 *   `-damage|X`) for the side opposite X. Neither adds an attempt.
 */
object ShowdownLogStats {

    data class Side(
        var actions: Int = 0,
        var noEffect: Int = 0,
        var cant: Int = 0,
        var voluntarySwitches: Int = 0,
        var forcedSwitches: Int = 0,
        var pivots: Int = 0,
        var dmgDealtRaw: Double = 0.0,
        var foeTeamSize: Int = 0
    ) {
        val dmgPct: Int get() = if (foeTeamSize <= 0) 0 else (dmgDealtRaw / foeTeamSize).coerceIn(0.0, 100.0).toInt()
    }

    data class Result(
        /** Player uuid (Showdown name = uuid in Cobblemon) -> counts. Keys are the side id when the name is unknown. */
        val sides: Map<String, Side>,
        val turns: Int,
        val partial: Boolean,
        val winnerName: String?
    ) {
        fun toJson(): String = buildString {
            append("{\"v\":1,\"parcial\":").append(partial).append(",\"turnos\":").append(turns).append(",\"p\":{")
            sides.entries.sortedBy { it.key }.forEachIndexed { i, (k, s) ->
                if (i > 0) append(',')
                append('"').append(k.filter { it.isLetterOrDigit() || it == '-' }).append("\":{")
                append("\"acciones\":").append(s.actions)
                append(",\"sinEfecto\":").append(s.noEffect)
                append(",\"cant\":").append(s.cant)
                append(",\"cambiosVol\":").append(s.voluntarySwitches)
                append(",\"cambiosForz\":").append(s.forcedSwitches)
                append(",\"pivotes\":").append(s.pivots)
                append(",\"dmgPct\":").append(s.dmgPct)
                append('}')
            }
            append("}}")
        }
    }

    /** Lines inside an action that mean "something happened to a target or the user". */
    private val EFFECT_TAGS = setOf(
        "-damage", "-status", "-boost", "-unboost", "-setboost", "-clearboost", "-clearallboost",
        "-clearnegativeboost", "-clearpositiveboost", "-invertboost", "-swapboost", "-copyboost",
        "-start", "-end", "-sidestart", "-sideend", "-fieldstart", "-fieldend", "-weather", "-heal", "-sethp",
        "-curestatus", "-cureteam", "-activate", "-item", "-enditem", "-transform", "-singleturn",
        "-singlemove", "-formechange", "-swapsideconditions", "-terastallize", "faint", "-prepare", "-mustrecharge",
        "-ability", "-endability", "swap"
    )

    /** `-activate|target|move: Protect` = the move was blocked, not an effect. */
    private val PROTECTS = listOf(
        "Protect", "Detect", "King's Shield", "Spiky Shield", "Baneful Bunker", "Silk Trap", "Burning Bulwark",
        "Obstruct", "Max Guard", "Mat Block", "Quick Guard", "Wide Guard", "Crafty Shield",
        // 2.4.3 · status / priority prevented by a side condition or a terrain: blocked, not an effect.
        "Safeguard", "Misty Terrain", "Electric Terrain", "Psychic Terrain"
    )

    /** Items / abilities whose holder leaves the field without its side choosing a switch. */
    private val FORCED_OUT_ITEMS = setOf("Eject Button", "Eject Pack")
    private val FORCED_OUT_ABILITIES = setOf("ability: Emergency Exit", "ability: Wimp Out")
    private val DELAYED_MOVES = setOf("move: Future Sight", "move: Doom Desire")

    private val ACTION_ENDERS =setOf("turn", "upkeep", "win", "tie", "cant")

    private class Pending(val side: String, val slot: String) {
        var effect = false
    }

    fun parse(log: List<String>): Result {
        val sides = LinkedHashMap<String, Side>()           // p1, p2 …
        val names = HashMap<String, String>()               // p1 -> uuid
        val teamSize = HashMap<String, Int>()
        val hp = HashMap<String, Double>()                  // pokemon key -> % hp
        val pendingReplace = HashMap<String, Int>()         // position (p1a) -> fainted, not yet replaced
        var turn = 0
        var sawEnd = false
        var winner: String? = null
        var current: Pending? = null
        var skipNext = false
        /** Side whose Pokémon dealt the hit being read, when it is not the side of the current action. */
        var hitAuthor: String? = null
        /** Position whose confusion just activated: a self-hit before its `|move|` = lost action. */
        var confusedPos: String? = null

        fun side(id: String) = sides.getOrPut(id) { Side() }
        fun close() {
            hitAuthor = null
            val c = current ?: return
            if (!c.effect) side(c.side).noEffect++
            current = null
        }

        for (entry in log) {
            for (raw in entry.split('\n')) {
                if (skipNext) { skipNext = false; continue }
                val line = raw.trimEnd('\r')
                if (!line.startsWith("|")) continue
                val parts = line.split('|')
                if (parts.size < 2) continue
                val tag = parts[1]
                when (tag) {
                    "split" -> { skipNext = true }
                    "player" -> if (parts.size > 3 && parts[3].isNotBlank()) names[parts[2]] = parts[3]
                    "teamsize" -> if (parts.size > 3) parts[3].toIntOrNull()?.let { teamSize[parts[2]] = it }
                    "" -> { close(); confusedPos = null }               // residual phase / new block
                    "turn" -> { close(); confusedPos = null; turn = parts.getOrNull(2)?.toIntOrNull() ?: turn }
                    "win" -> { close(); sawEnd = true; winner = parts.getOrNull(2) }
                    "tie" -> { close(); sawEnd = true }
                    "move" -> {
                        val actor = parts.getOrNull(2) ?: continue
                        confusedPos = null
                        val from = parts.drop(4).any { it.startsWith("[from]") }
                        if (from && current != null) {
                            // Called or copied by another move: same action, but a copy (Dancer) hits for its own side.
                            hitAuthor = sideOf(actor)?.takeIf { it != current?.side }
                            continue
                        }
                        close()
                        val s = sideOf(actor) ?: continue
                        side(s).actions++
                        current = Pending(s, slotOf(actor))
                    }
                    "cant" -> {
                        close()
                        confusedPos = null
                        val of = parts.drop(3).firstOrNull { it.startsWith("[of]") }?.removePrefix("[of]")?.trim()
                        val s = sideOf(of ?: parts.getOrNull(2) ?: "") ?: continue
                        side(s).actions++
                        side(s).cant++
                    }
                    "switch", "drag" -> {
                        val who = parts.getOrNull(2) ?: continue
                        val s = sideOf(who) ?: continue
                        parts.getOrNull(4)?.let { hp[pokeKey(who)] = condPct(it) ?: 100.0 }
                        if (turn == 0) continue                      // leads
                        val c = current
                        val pos = slotOf(who)
                        when {
                            tag == "drag" -> { side(s).forcedSwitches++; if (c != null && c.side != s) c.effect = true }
                            (pendingReplace[pos] ?: 0) > 0 -> { side(s).forcedSwitches++; pendingReplace.remove(pos) }
                            c != null && c.side == s && c.slot == pos -> { side(s).pivots++; c.effect = true }
                            else -> { close(); side(s).actions++; side(s).voluntarySwitches++ }
                        }
                    }
                    else -> {
                        val target = parts.getOrNull(2) ?: ""
                        val tSide = sideOf(target)
                        val fromTag = parts.drop(3).firstOrNull { it.startsWith("[from]") }
                        val hasFrom = fromTag != null
                        // Confusion self-hit: the attempt of the confused Pokémon is lost (no |move| follows).
                        if (tag == "-damage" && confusedPos != null && fromTag?.removePrefix("[from]")?.trim() == "confusion" &&
                            slotOf(target) == confusedPos && tSide != null) {
                            side(tSide).actions++; side(tSide).cant++
                            confusedPos = null
                            parts.getOrNull(3)?.let { condPct(it) }?.let { hp[pokeKey(target)] = it }
                            continue
                        }
                        // A delayed move lands in the residual phase: its hit belongs to the side opposite the target.
                        if (tag == "-end" && parts.getOrNull(3) in DELAYED_MOVES && tSide != null) {
                            hitAuthor = sides.keys.plus(teamSize.keys).firstOrNull { it != tSide && it.length == 2 }
                            continue
                        }
                        val c = current
                        val author = hitAuthor ?: c?.side
                        if (tag == "-damage" || tag == "-heal" || tag == "-sethp") {
                            val pct = parts.getOrNull(3)?.let { condPct(it) }
                            val key = pokeKey(target)
                            val before = hp[key]
                            if (pct != null) hp[key] = pct
                            if (tag == "-damage" && author != null && !hasFrom && tSide != null && tSide != author && pct != null) {
                                side(author).dmgDealtRaw += ((before ?: 100.0) - pct).coerceAtLeast(0.0)
                            }
                            if (c == null && tag == "-damage") hitAuthor = null     // a residual delayed hit is one line
                        }
                        if (tag == "faint" && tSide != null) pendingReplace[slotOf(target)] = 1
                        if (tSide != null && ((tag == "-enditem" && parts.getOrNull(3) in FORCED_OUT_ITEMS) ||
                                (tag == "-activate" && parts.getOrNull(3) in FORCED_OUT_ABILITIES))) {
                            pendingReplace[slotOf(target)] = 1
                        }
                        if (tag == "-activate" && parts.getOrNull(3) == "confusion") { close(); confusedPos = slotOf(target); continue }
                        val blocked = tag == "-activate" && parts.getOrNull(3)?.let { p -> PROTECTS.any { p.endsWith(it) } } == true
                        val zeroBoost = (tag == "-boost" || tag == "-unboost") && parts.getOrNull(4)?.trim() == "0"
                        // A hit dealt for another side (Dancer copy) is not an effect of the current action.
                        val foreign = hitAuthor != null && c != null && hitAuthor != c.side
                        if (c != null && tag in EFFECT_TAGS && !blocked && !zeroBoost && !foreign &&
                            !(hasFrom && tSide == c.side && tag == "-damage")) {
                            c.effect = true
                        }
                        if (tag in ACTION_ENDERS) { close(); confusedPos = null }
                    }
                }
            }
        }
        close()
        // Foe team size: the other side's teamsize (two-sided battles only).
        val ids = sides.keys.toList()
        for (id in ids) {
            val foe = (teamSize.keys + sides.keys).firstOrNull { it != id && it.length == 2 } ?: continue
            side(id).foeTeamSize = teamSize[foe] ?: 0
        }
        val keyed = LinkedHashMap<String, Side>()
        sides.forEach { (id, s) -> keyed[names[id] ?: id] = s }
        return Result(keyed, turn, partial = !sawEnd, winnerName = winner)
    }

    /** "p1a: uuid" -> "p1"; null when it is not a Pokémon reference. */
    internal fun sideOf(ref: String): String? {
        val m = Regex("^(p\\d)[a-z]?:").find(ref) ?: return null
        return m.groupValues[1]
    }

    private fun slotOf(ref: String): String = ref.substringBefore(':')

    private fun pokeKey(ref: String): String {
        val s = sideOf(ref) ?: return ref
        return s + ":" + ref.substringAfter(':').trim()
    }

    /** "14/100" -> 14.0, "19/139" -> 13.67, "0 fnt" -> 0.0, "120/142 par" -> 84.5. */
    internal fun condPct(cond: String): Double? {
        val c = cond.trim()
        if (c.startsWith("0 ") || c == "0") return 0.0
        val frac = c.substringBefore(' ')
        val n = frac.substringBefore('/').toDoubleOrNull() ?: return null
        val d = frac.substringAfter('/', "").toDoubleOrNull() ?: return null
        if (d <= 0) return null
        return n / d * 100.0
    }
}
