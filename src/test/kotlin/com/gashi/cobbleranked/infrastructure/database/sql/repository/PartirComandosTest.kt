package com.gashi.cobbleranked.infrastructure.database.sql.repository

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** 2.3.15 · Codex cierre 12: a one-command «scdk unavez» row must never be split by `;` (it paid both lists live). */
class PartirComandosTest {

    private val soh = '\u0001'
    private val unavez = "scdk unavez {player} ranked_evolucion_i herreria givefragment megashard 5 {player} ; " +
        "essentials:economy give {player} 50000 ; crates key give {player} llave_evento 3 || " +
        "herreria givefragment megashard 1 {player} ; essentials:economy give {player} 5000"

    @Test
    fun legacyOneCommandUnavezRowStaysWhole() {
        assertEquals(listOf(unavez), SqlRewardRepository.partirComandos(unavez))
    }

    @Test
    fun legacyRowWithCommandsBeforeUnavez() {
        assertEquals(listOf("eco give {player} 1", " cosmetics give {player} x", unavez),
            SqlRewardRepository.partirComandos("eco give {player} 1; cosmetics give {player} x;$unavez"))
    }

    @Test
    fun legacySemicolonRowsStillSplit() {
        assertEquals(listOf("eco give {player} 1", "crates key give {player} evento 2"),
            SqlRewardRepository.partirComandos("eco give {player} 1;crates key give {player} evento 2"))
    }

    @Test
    fun versionedRows() {
        // new format: every command led by SOH, even a single one
        assertEquals(listOf(unavez), SqlRewardRepository.partirComandos("$soh$unavez"))
        assertEquals(listOf("tellraw @s {\"text\":\"a;b\"}", "eco give {player} 2"),
            SqlRewardRepository.partirComandos("${soh}tellraw @s {\"text\":\"a;b\"}${soh}eco give {player} 2"))
        // rows written by 2.2.x (SOH between commands, none in front)
        assertEquals(listOf("a;1", "b"), SqlRewardRepository.partirComandos("a;1${soh}b"))
        assertEquals(emptyList<String>(), SqlRewardRepository.partirComandos(null))
        assertEquals(emptyList<String>(), SqlRewardRepository.partirComandos(""))
    }
}
