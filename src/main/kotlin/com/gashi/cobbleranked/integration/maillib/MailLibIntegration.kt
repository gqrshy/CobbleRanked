package com.gashi.cobbleranked.integration.maillib

import com.gashi.cobbleranked.CobbleRankedMod
import com.gashi.cobbleranked.core.model.BattleFormat
import com.gashi.maillib.api.v1.MailLib
import com.gashi.maillib.api.v1.MailRequest
import com.gashi.maillib.api.v1.MailService
import java.util.UUID
import java.util.concurrent.CompletableFuture

object MailLibIntegration {

    var isAvailable: Boolean = false
        private set

    private var service: MailService? = null

    private fun convertColorCodes(text: String): String =
        text.replace("&([0-9a-fA-Fk-oK-OrR])".toRegex()) { "§${it.groupValues[1]}" }

    fun initialize(): Boolean {
        return try {
            val svc = MailLib.instance()
            if (svc == null) {
                isAvailable = false
                CobbleRankedMod.logger.error("[MailLib] MailLib is not installed (or failed before API registration)!")
                CobbleRankedMod.logger.error("[MailLib] Season/rank rewards will NOT be delivered. Install maillib and restart.")
                return false
            }

            val runtimeVersion = svc.apiVersion()
            if (runtimeVersion < MailLib.API_VERSION) {
                isAvailable = false
                CobbleRankedMod.logger.error("[MailLib] maillib jar is TOO OLD: provides API v$runtimeVersion, CobbleRanked needs v${MailLib.API_VERSION}.")
                CobbleRankedMod.logger.error("[MailLib] Update the maillib jar on this server. Rewards will NOT be delivered until then.")
                return false
            }

            service = svc
            isAvailable = svc.isReady()

            if (isAvailable) {
                CobbleRankedMod.logger.info("[MailLib] Integration enabled (API v$runtimeVersion) - rewards will be sent via mailbox")
            } else {
                CobbleRankedMod.logger.error("[MailLib] MailLib is installed but not ready (database connection failed?).")
                CobbleRankedMod.logger.error("[MailLib] Check config/maillib/ database settings. Season/rank rewards will NOT be delivered!")
            }
            isAvailable
        } catch (e: Throwable) {
            CobbleRankedMod.logger.error("[MailLib] Failed to initialize MailLib integration: ${e.message}", e)
            CobbleRankedMod.logger.error("[MailLib] Season/rank rewards will NOT be delivered!")
            false
        }
    }

    fun sendSeasonReward(
        recipientUuid: UUID,
        format: BattleFormat,
        rank: Int,
        seasonName: String,
        commands: List<String>,
        sender: String,
        title: String,
        message: String
    ): CompletableFuture<Boolean> {
        val svc = service
        if (!isAvailable || svc == null) {
            CobbleRankedMod.logger.error("[MailLib] Cannot send season reward - MailLib not available!")
            return CompletableFuture.completedFuture(false)
        }

        return try {
            val convertedCommands = commands.map { cmd ->
                cmd.replace("{player}", "%maillib_player%")
                    .replace("{uuid}", "%maillib_player_uuid%")
            }

            val finalTitle = convertColorCodes(title
                .replace("{season}", seasonName)
                .replace("{format}", format.name)
                .replace("{rank}", rank.toString()))

            val finalMessage = convertColorCodes(message
                .replace("{season}", seasonName)
                .replace("{format}", format.name)
                .replace("{rank}", rank.toString()))

            svc.sendMail(
                MailRequest.builder(recipientUuid, convertColorCodes(sender), finalTitle)
                    .message(finalMessage)
                    .commands(convertedCommands)
                    .expirationDays(30)
                    .build()
            )
        } catch (e: Throwable) {
            CobbleRankedMod.logger.error("[MailLib] Failed to send season reward to $recipientUuid", e)
            CompletableFuture.completedFuture(false)
        }
    }

    fun sendRankReward(
        recipientUuid: UUID,
        tier: String,
        seasonName: String,
        commands: List<String>,
        sender: String,
        title: String,
        message: String
    ): CompletableFuture<Boolean> {
        val svc = service
        if (!isAvailable || svc == null) {
            CobbleRankedMod.logger.error("[MailLib] Cannot send rank reward - MailLib not available!")
            return CompletableFuture.completedFuture(false)
        }

        return try {
            val convertedCommands = commands.map { cmd ->
                cmd.replace("{player}", "%maillib_player%")
                    .replace("{uuid}", "%maillib_player_uuid%")
            }

            val finalTitle = convertColorCodes(title
                .replace("{tier}", tier)
                .replace("{season}", seasonName))

            val finalMessage = convertColorCodes(message
                .replace("{tier}", tier)
                .replace("{season}", seasonName))

            svc.sendMail(
                MailRequest.builder(recipientUuid, convertColorCodes(sender), finalTitle)
                    .message(finalMessage)
                    .commands(convertedCommands)
                    .expirationDays(30)
                    .build()
            )
        } catch (e: Throwable) {
            CobbleRankedMod.logger.error("[MailLib] Failed to send rank reward to $recipientUuid", e)
            CompletableFuture.completedFuture(false)
        }
    }
}
