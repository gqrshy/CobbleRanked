package com.gashi.cobbleranked.core.model

enum class BattleFormat(
    val displayName: String,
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

    companion object {
        fun fromName(name: String): BattleFormat? =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) }

        /** Get all formats enabled in the current season preset */
        fun enabledFormats(): List<BattleFormat> {
            val preset = com.gashi.cobbleranked.ServiceLocator.seasonManager?.currentPreset
            // Fallback to default preset behavior (Singles only) when season not loaded
            return if (preset != null) preset.enabledFormats() else listOf(SINGLES)
        }
    }

    /** Get team size from current season preset, falling back to the enum default */
    fun getEffectiveTeamSize(): Int {
        val rule = com.gashi.cobbleranked.ServiceLocator.seasonManager?.currentPreset?.getFormat(this)
        return rule?.teamSize ?: teamSize
    }

    /** Get select count from current season preset, falling back to teamSize */
    fun getEffectiveSelectCount(): Int {
        val rule = com.gashi.cobbleranked.ServiceLocator.seasonManager?.currentPreset?.getFormat(this)
        return rule?.selectCount ?: getEffectiveTeamSize()
    }

    /** Check if this format is enabled in the current season preset */
    fun isEnabled(): Boolean {
        val preset = com.gashi.cobbleranked.ServiceLocator.seasonManager?.currentPreset
        // Fallback to default preset behavior (Singles only) when season not loaded
        return when (this) {
            SINGLES -> preset?.getFormat(this)?.enabled ?: true
            else -> preset?.getFormat(this)?.enabled ?: false
        }
    }
}
