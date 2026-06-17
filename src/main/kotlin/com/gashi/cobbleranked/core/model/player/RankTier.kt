package com.gashi.cobbleranked.core.model.player

import com.gashi.cobbleranked.ServiceLocator

/**
 * Rank tier.
 *
 * Dynamic class (was an enum). Tier names + minElo thresholds come from `elo.yaml`
 * `rankTiers`, falling back to the names declared in `rewards.yaml` `rankRewards`
 * (with auto-distributed minElo) when the user only configured rewards. This means
 * a server admin can list 20 custom tiers in `rewards.yaml` without ALSO having to
 * mirror them in `elo.yaml` — the mod will derive a tier ladder from the rewards keys.
 *
 * The six classic tiers (POKEBALL … CHERISH) are exposed as static fields so legacy
 * UI code (ball-icon mapping, "is this the starting tier?" checks) keeps working when
 * the server has not customised tiers at all.
 *
 * Equality is name-based (case-insensitive) so a tier returned from [fromElo] compares
 * correctly against another instance built from the same name.
 */
class RankTier(
    val name: String,
    val displayName: String,
    val minElo: Int,
    val ordinal: Int
) {

    override fun equals(other: Any?): Boolean =
        other is RankTier && other.name.equals(this.name, ignoreCase = true)

    override fun hashCode(): Int = name.lowercase().hashCode()

    override fun toString(): String = name

    companion object {
        // ----------------------------------------------------------------
        //  Built-in defaults (used when nothing else is configured)
        // ----------------------------------------------------------------
        val POKEBALL = RankTier("POKEBALL", "Poké Ball", 0, 0)
        val GREATBALL = RankTier("GREATBALL", "Great Ball", 1300, 1)
        val ULTRABALL = RankTier("ULTRABALL", "Ultra Ball", 1500, 2)
        val MASTERBALL = RankTier("MASTERBALL", "Master Ball", 1700, 3)
        val BEASTBALL = RankTier("BEASTBALL", "Beast Ball", 1900, 4)
        val CHERISH = RankTier("CHERISH", "Cherish Ball", 2100, 5)

        private val defaultEntries: List<RankTier> = listOf(
            POKEBALL, GREATBALL, ULTRABALL, MASTERBALL, BEASTBALL, CHERISH
        )

        /** Set considered "default / unmodified" — used to detect when `elo.yaml` was left alone. */
        private val DEFAULT_TIER_NAMES = setOf(
            "POKEBALL", "GREATBALL", "ULTRABALL", "MASTERBALL", "BEASTBALL", "CHERISH"
        )

        /**
         * All known tiers.
         *
         * Resolution order:
         *   1. If `elo.yaml.rankTiers` has been customised (more than 6 entries, or names
         *      that differ from the defaults), use it verbatim.
         *   2. Else if `rewards.yaml.rankRewards` declares more tiers than the elo defaults,
         *      synthesise a ladder from those keys with linearly-distributed minElo values.
         *   3. Else fall back to the six built-in tiers.
         *
         * Ordinals are assigned by ascending minElo.
         */
        val entries: List<RankTier>
            get() {
                val eloTiers = try { ServiceLocator.config.elo.rankTiers } catch (_: Throwable) { emptyList() }
                val rewardKeys = try {
                    ServiceLocator.config.rewards.rankRewards.keys.toList()
                } catch (_: Throwable) { emptyList() }

                // 1) Server has explicitly customised elo.yaml rankTiers — trust it.
                val eloIsCustom = eloTiers.isNotEmpty() && (
                    eloTiers.size > defaultEntries.size ||
                        eloTiers.any { it.name.uppercase() !in DEFAULT_TIER_NAMES }
                    )
                if (eloIsCustom) {
                    return eloTiers
                        .sortedBy { it.minElo }
                        .mapIndexed { idx, data ->
                            RankTier(
                                name = data.name,
                                displayName = data.displayName,
                                minElo = data.minElo,
                                ordinal = idx
                            )
                        }
                }

                // 2) rewards.yaml lists more tier names than elo.yaml — derive a ladder from those keys.
                if (rewardKeys.size > eloTiers.size && rewardKeys.size > defaultEntries.size) {
                    val startingElo = try { ServiceLocator.config.elo.startingElo } catch (_: Throwable) { 1000 }
                    return distributeMinElo(rewardKeys, startingElo)
                }

                // 3) Fallback — server hasn't customised anything.
                return if (eloTiers.isEmpty()) defaultEntries else eloTiers
                    .sortedBy { it.minElo }
                    .mapIndexed { idx, data ->
                        RankTier(
                            name = data.name,
                            displayName = data.displayName,
                            minElo = data.minElo,
                            ordinal = idx
                        )
                    }
            }

        /**
         * Resolve the tier a given ELO belongs to. Returns the highest [minElo] tier the
         * player still meets, or the lowest defined tier if their ELO is below all
         * thresholds.
         */
        fun fromElo(elo: Int): RankTier {
            val all = entries
            return all.lastOrNull { elo >= it.minElo }
                ?: all.firstOrNull()
                ?: POKEBALL
        }

        /**
         * Synthesise a tier ladder from an ordered list of tier names. Used when the server
         * has only customised reward keys and not the elo ladder itself.
         *
         * minElo distribution is linear between [startingElo] and a target ceiling:
         *   - first tier  → startingElo
         *   - last tier   → startingElo + (count - 1) * stepSize
         *   - stepSize is chosen to spread the ladder over ~ (count * 100 ELO) of headroom
         *     but never less than 80 ELO per step so jumps remain meaningful.
         *
         * The display name is the raw key (admins can override by adding the tier to
         * `elo.yaml` rankTiers explicitly).
         */
        private fun distributeMinElo(tierNames: List<String>, startingElo: Int): List<RankTier> {
            if (tierNames.isEmpty()) return defaultEntries
            val count = tierNames.size
            // Roughly span ~2000 ELO (1000 → 3000) across however many tiers the server defined,
            // floor stepSize at 80 so tier-ups remain reachable on a normal climb.
            val step = maxOf(80, (2000 / count.coerceAtLeast(1)))
            return tierNames.mapIndexed { idx, raw ->
                RankTier(
                    name = raw,
                    displayName = raw,
                    minElo = startingElo + idx * step,
                    ordinal = idx
                )
            }
        }
    }
}
