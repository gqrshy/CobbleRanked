package com.gashi.cobbleranked.presentation.fancymenu

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CosmeticoScTest {

    private val dir: Path = Files.createTempDirectory(Path.of(System.getProperty("java.io.tmpdir")), "sccos")

    private val items = setOf("minecraft:netherite_sword", "minecraft:crossbow", "minecraft:mace", "minecraft:player_head",
        "minecraft:heart_of_the_sea", "minecraft:netherite_pickaxe", "minecraft:diamond")

    private fun conf(carpeta: String, id: String, cuerpo: String) {
        val d = dir.resolve("cosmetics").resolve(carpeta); Files.createDirectories(d)
        Files.writeString(d.resolve("$id.conf"), cuerpo)
    }

    private fun catalogo(): CosmeticoSc {
        Files.writeString(dir.resolve("cmd_registry.conf"), """
            registry {
                "hat/samurai_samurai_helmet1"=11452
                "tool/pokepack1_zacian_behemoth_sword"=11182
                "wings/ec_red_dragon_animated_set_v1_wing"=11236
                "hat/con_cero"=5000
                "tool/casino_set_crossbow"=11001
                "tool/casino_set_hammer"=11002
                "balloon/globo_grande"=11003
                "wstick/baston"=11004
                "hat/renombrado"=11005
            }
        """.trimIndent())
        Files.writeString(dir.resolve("overrides.conf"), """
            # comment
            cosmetics {
                hats {
                    # Auto-registrado.
                    "renombrado" {
                        "_registered"=true
                        displayName = "Nombre del override"
                        lore=[]
                    }
                    "samurai_samurai_helmet1" {
                        lore=[]
                        price=100
                    }
                }
                wings {
                    "ec_red_dragon_animated_set_v1_wing" { displayName = "" }
                }
            }
        """.trimIndent())
        conf("wings", "ec_red_dragon_animated_set_v1_wing", "displayName = \"Alas del Dragón Rojo\"\nmaterial = leather_horse_armor\n")
        conf("hats", "samurai_samurai_helmet1", "displayName = \"Kabuto del Shogun · Dorado\"\nmaterial = leather_horse_armor\n")
        conf("tools", "pokepack1_zacian_behemoth_sword", "displayName = \"Espada Real de Zacian\"\nmaterial = netherite_sword\n")
        conf("hats", "con_cmd", "displayName = \"Gorro\"\nmaterial = auto\ncustomModelData = 777\n")
        conf("hats", "con_cero", "displayName = \"Cero\"\ncustomModelData = 0\n")
        conf("tools", "casino_set_crossbow", "displayName = \"Ballesta\"\n")
        conf("tools", "casino_set_hammer", "displayName = \"Martillo\"\nmaterial = auto\n")
        conf("balloons", "globo_grande", "displayName = \"Globo\"\nbigHead = true\n")
        conf("walking_sticks", "baston", "displayName = \"Bastón\"\nmaterial = diamond\n")
        conf("hats", "renombrado", "displayName = \"Nombre del conf\"\n")
        conf("hats", "material_raro", "displayName = \"Raro\"\nmaterial = no_existe\n")
        return CosmeticoSc(dir) { it in items }
    }

    @AfterTest
    fun limpia() { PremioRk.catalogo = null; dir.toFile().deleteRecursively() }

    @Test
    fun infoNeverReadsTheDiskBeforeTheSnapshot() {
        val c = catalogo()
        assertNull(c.info("samurai_samurai_helmet1")) // no snapshot yet: memory only
        c.asegurar()
        assertEquals("Kabuto del Shogun · Dorado", c.info("samurai_samurai_helmet1")?.nombre)
    }

    @Test
    fun mirrorsTheSccosmeticsRules() {
        val c = catalogo(); c.asegurar()
        assertEquals(CosmeticoSc.Info("minecraft:heart_of_the_sea", 11236, "Alas del Dragón Rojo"), c.info("ec_red_dragon_animated_set_v1_wing"))
        assertEquals(CosmeticoSc.Info("minecraft:heart_of_the_sea", 11452, "Kabuto del Shogun · Dorado"), c.info("samurai_samurai_helmet1"))
        assertEquals(CosmeticoSc.Info("minecraft:netherite_sword", 11182, "Espada Real de Zacian"), c.info("pokepack1_zacian_behemoth_sword"))
        assertEquals(777, c.info("con_cmd")?.cmd)                                // explicit CMD > 0 wins
        assertEquals(5000, c.info("con_cero")?.cmd)                              // 0 = automatic → registry
        assertEquals("minecraft:crossbow", c.info("casino_set_crossbow")?.item)  // tool keyword detection
        assertEquals("minecraft:mace", c.info("casino_set_hammer")?.item)
        assertEquals("minecraft:player_head", c.info("globo_grande")?.item)      // bigHead balloon
        assertEquals("minecraft:diamond", c.info("baston")?.item)                // explicit material kept
        assertEquals("minecraft:heart_of_the_sea", c.info("material_raro")?.item) // unknown material
        assertEquals("Nombre del override", c.info("renombrado")?.nombre)        // overrides.conf displayName
        assertNull(c.info("no_existe"))
        assertNull(c.info("../../etc/passwd"))
    }

    @Test
    fun rewardCommandBecomesTheCosmeticTile() {
        PremioRk.catalogo = catalogo()
        PremioRk.precargar()
        val p = PremioRk.de("cosmetics admin grantOffline {uuid} ec_red_dragon_animated_set_v1_wing")!!
        assertEquals("minecraft:heart_of_the_sea", p.item)
        assertEquals("[custom_model_data=11236]", p.nbt)
        assertEquals("Alas del Dragón Rojo", p.corto())
        assertEquals("Cosmético: Alas del Dragón Rojo", p.largo())
        val q = PremioRk.de("/cosmetics admin grant {player} samurai_samurai_helmet1")!!
        assertEquals("Kabuto del Shogun · Dorado", q.corto())
        val r = PremioRk.de("cosmetics admin grantOffline {uuid} desconocido_x")!!
        assertEquals("Cosmético desconocido x", r.corto())
        assertTrue(r.nbt.isEmpty())
    }
}
