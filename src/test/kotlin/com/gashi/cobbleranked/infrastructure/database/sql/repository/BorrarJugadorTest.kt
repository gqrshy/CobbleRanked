package com.gashi.cobbleranked.infrastructure.database.sql.repository

import com.gashi.cobbleranked.feature.reward.EntregaPremios
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals

class BorrarJugadorTest {
    @Test
    fun `a staff reset keeps stored stacks and match prizes queued while away`() {
        DriverManager.getConnection("jdbc:sqlite::memory:").use { c ->
            c.createStatement().use { it.execute("CREATE TABLE pending_rewards (id VARCHAR(191) PRIMARY KEY, uuid VARCHAR(36))") }
            val yo = "12345678-1234-1234-1234-123456789abc"
            val otro = "87654321-1234-1234-1234-123456789abc"
            val filas = listOf(
                "rank_GOLD_s1_$yo" to yo,
                "season_SINGLES_top_s1_$yo" to yo,
                "sobra_red~12345678_abc_1" to yo,
                "aplazado_12345678_abc_2" to yo,
                "sobrante_raro" to yo, // not the prefix: deleted like any prize
                "rank_GOLD_s1_$otro" to otro
            )
            c.prepareStatement("INSERT INTO pending_rewards (id, uuid) VALUES (?, ?)").use { p ->
                for ((id, u) in filas) { p.setString(1, id); p.setString(2, u); p.executeUpdate() }
            }
            val borradas = c.prepareStatement(SqlRewardRepository.SQL_BORRAR_JUGADOR).use { p ->
                p.setString(1, yo)
                p.setInt(2, EntregaPremios.PREFIJO.length); p.setString(3, EntregaPremios.PREFIJO)
                p.setInt(4, EntregaPremios.PREFIJO_APLAZADO.length); p.setString(5, EntregaPremios.PREFIJO_APLAZADO)
                p.executeUpdate()
            }
            assertEquals(3, borradas)
            val quedan = c.createStatement().use { s ->
                s.executeQuery("SELECT id FROM pending_rewards ORDER BY id").use { r ->
                    generateSequence { if (r.next()) r.getString(1) else null }.toList()
                }
            }
            assertEquals(listOf("aplazado_12345678_abc_2", "rank_GOLD_s1_$otro", "sobra_red~12345678_abc_1"), quedan)
        }
    }
}
