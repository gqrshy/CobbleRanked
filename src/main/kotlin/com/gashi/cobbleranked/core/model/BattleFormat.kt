package com.gashi.cobbleranked.core.model

import com.gashi.cobbleranked.infrastructure.lang.LangService

enum class BattleFormat(
    private val defaultDisplayName: String,
    val leadCount: Int,
    val teamSize: Int = leadCount,
    val isRandomBattle: Boolean = false
) {
    SINGLES("Singles", leadCount = 1, teamSize = 3),
    DOUBLES("Doubles", leadCount = 2, teamSize = 4),
    TRIPLES("Triples", leadCount = 3, teamSize = 3),
    RANDOM_SINGLES("Random Singles", leadCount = 1, teamSize = 6, isRandomBattle = true),
    RANDOM_DOUBLES("Random Doubles", leadCount = 2, teamSize = 6, isRandomBattle = true),
    RANDOM_TRIPLES("Random Triples", leadCount = 3, teamSize = 6, isRandomBattle = true);

    val displayName: String
        get() {
            val key = "format_name_${name.lowercase()}"
            val value = LangService.get(key)
            return if (value == key) defaultDisplayName else value
        }

    companion object {
        fun fromName(name: String): BattleFormat? =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) }

        fun availableFormats(): List<BattleFormat> = enabledFormats().filter { f ->
            if (!f.isRandomBattle) true
            else {
                val sf = com.gashi.cobbleranked.feature.randombattle.RandbatsFiles.forFormat(f)
                com.gashi.cobbleranked.feature.randombattle.RandomBattleDataStore.isReady(sf)
            }
        }

        fun enabledFormats(): List<BattleFormat> {
            val preset = com.gashi.cobbleranked.ServiceLocator.seasonManager?.currentPreset
            val base = if (preset != null) preset.enabledFormats() else listOf(SINGLES)
            val rbGlobalEnabled = com.gashi.cobbleranked.ServiceLocator.config.battle.randomBattle.enabled
            if (!rbGlobalEnabled) return base
            return base + base.mapNotNull { f ->
                val rbFormatEnabled = when (f) {
                    SINGLES -> preset?.randomSingles?.enabled ?: true
                    DOUBLES -> preset?.randomDoubles?.enabled ?: true
                    TRIPLES -> preset?.randomTriples?.enabled ?: true
                    else -> false
                }
                if (!rbFormatEnabled) return@mapNotNull null
                when (f) {
                    SINGLES -> RANDOM_SINGLES
                    DOUBLES -> RANDOM_DOUBLES
                    TRIPLES -> RANDOM_TRIPLES
                    else -> null
                }
            }
        }

        fun firstEnabledOrFallback(): BattleFormat = enabledFormats().firstOrNull() ?: SINGLES
    }

    fun getEffectiveTeamSize(): Int {
        val rule = com.gashi.cobbleranked.ServiceLocator.seasonManager?.currentPreset?.getFormat(this)
        return rule?.teamSize ?: teamSize
    }

    fun getEffectiveSelectCount(): Int {
        val rule = com.gashi.cobbleranked.ServiceLocator.seasonManager?.currentPreset?.getFormat(this)
        return rule?.selectCount ?: getEffectiveTeamSize()
    }

    fun isEnabled(): Boolean {
        val preset = com.gashi.cobbleranked.ServiceLocator.seasonManager?.currentPreset
        return when (this) {
            SINGLES -> preset?.getFormat(this)?.enabled ?: true
            else -> preset?.getFormat(this)?.enabled ?: false
        }
    }
}
