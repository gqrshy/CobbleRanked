package com.gashi.cobbleranked.integration.cobblemon

import com.gashi.cobbleranked.infrastructure.lang.LangService
import net.minecraft.text.Text

object BattleMessageTranslator {

    private const val SLEEP_ACTIVATED = "|-message|Sleep Clause Mod activated."
    private const val SLEEP_HINT_PREFIX = "|-hint|Sleep Clause Mod prevents"

    fun translateIfClauseMessage(rawMessage: String): Text? = when {
        rawMessage == SLEEP_ACTIVATED -> LangService.getText("clause_sleep_activated")
        rawMessage.startsWith(SLEEP_HINT_PREFIX) -> LangService.getText("clause_sleep_hint")
        else -> null
    }
}
