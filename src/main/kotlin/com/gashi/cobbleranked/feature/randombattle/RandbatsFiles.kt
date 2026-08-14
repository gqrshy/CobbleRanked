package com.gashi.cobbleranked.feature.randombattle

import com.gashi.cobbleranked.ServiceLocator
import com.gashi.cobbleranked.core.model.BattleFormat

object RandbatsFiles {
    fun forFormat(format: BattleFormat): String =
        ServiceLocator.seasonManager?.currentPreset?.resolveSetsFile(format)
            ?: ServiceLocator.config.battle.randomBattle.setsFile
}
