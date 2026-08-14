package com.gashi.cobbleranked.presentation.gui

import com.cobblemon.mod.common.api.pokemon.stats.Stat
import com.cobblemon.mod.common.api.pokemon.stats.Stats
import com.cobblemon.mod.common.pokemon.Pokemon
import com.gashi.cobbleranked.infrastructure.lang.LangService
import com.gashi.cobbleranked.infrastructure.lang.MiniMessageConverter
import net.minecraft.text.Text

object PokemonTooltipBuilder {

    private val TYPE_COLORS = mapOf(
        "normal" to 0xB6B58A, "fire" to 0xFF8A3D, "water" to 0x6FA8FF,
        "grass" to 0x83D35A, "electric" to 0xFFD93D, "ice" to 0x9BE7E8,
        "fighting" to 0xD63A32, "poison" to 0xB24AB0, "ground" to 0xE9C96F,
        "flying" to 0xB39BFF, "psychic" to 0xFF5F94, "bug" to 0xB7CC24,
        "rock" to 0xC4AE42, "ghost" to 0x8463B0, "dragon" to 0x8250FF,
        "dark" to 0x806352, "steel" to 0xC5C5DA, "fairy" to 0xE89BC2,
        "stellar" to 0x8EE7FF
    )

    private data class StatTheme(val color: Int, val langKey: String)
    private val STAT_THEMES = linkedMapOf(
        Stats.HP to StatTheme(0xE74C3C, "tooltip_stat_hp"),
        Stats.ATTACK to StatTheme(0xF39C12, "tooltip_stat_atk"),
        Stats.DEFENCE to StatTheme(0xF1C40F, "tooltip_stat_def"),
        Stats.SPECIAL_ATTACK to StatTheme(0xFF6FAE, "tooltip_stat_spa"),
        Stats.SPECIAL_DEFENCE to StatTheme(0x4FC3F7, "tooltip_stat_spd"),
        Stats.SPEED to StatTheme(0x7ED957, "tooltip_stat_spe")
    )
    private val STAT_ORDER = STAT_THEMES.keys.toList()

    private const val LABEL = 0x5FD3E8
    private const val WHITE = 0xFFFFFF
    private const val POSITIVE = 0x7CFC8E
    private const val NEGATIVE = 0xFF6B6B
    private const val HINT = 0x9BA3AF

    private val L_ABILITY get() = LangService.get("tooltip_label_ability")
    private val L_NATURE  get() = LangService.get("tooltip_label_nature")
    private val L_ITEM    get() = LangService.get("tooltip_label_item")

    // Nature → (increased stat, decreased stat). Neutral natures are absent.
    private val NATURE_MODIFIERS = mapOf(
        "lonely" to (Stats.ATTACK to Stats.DEFENCE),
        "adamant" to (Stats.ATTACK to Stats.SPECIAL_ATTACK),
        "naughty" to (Stats.ATTACK to Stats.SPECIAL_DEFENCE),
        "brave" to (Stats.ATTACK to Stats.SPEED),
        "bold" to (Stats.DEFENCE to Stats.ATTACK),
        "impish" to (Stats.DEFENCE to Stats.SPECIAL_ATTACK),
        "lax" to (Stats.DEFENCE to Stats.SPECIAL_DEFENCE),
        "relaxed" to (Stats.DEFENCE to Stats.SPEED),
        "modest" to (Stats.SPECIAL_ATTACK to Stats.ATTACK),
        "mild" to (Stats.SPECIAL_ATTACK to Stats.DEFENCE),
        "rash" to (Stats.SPECIAL_ATTACK to Stats.SPECIAL_DEFENCE),
        "quiet" to (Stats.SPECIAL_ATTACK to Stats.SPEED),
        "calm" to (Stats.SPECIAL_DEFENCE to Stats.ATTACK),
        "gentle" to (Stats.SPECIAL_DEFENCE to Stats.DEFENCE),
        "careful" to (Stats.SPECIAL_DEFENCE to Stats.SPECIAL_ATTACK),
        "sassy" to (Stats.SPECIAL_DEFENCE to Stats.SPEED),
        "timid" to (Stats.SPEED to Stats.ATTACK),
        "hasty" to (Stats.SPEED to Stats.DEFENCE),
        "jolly" to (Stats.SPEED to Stats.SPECIAL_ATTACK),
        "naive" to (Stats.SPEED to Stats.SPECIAL_DEFENCE)
    )

    private val SMALL_CAPS = mapOf(
        'a' to 'ᴀ', 'b' to 'ʙ', 'c' to 'ᴄ', 'd' to 'ᴅ', 'e' to 'ᴇ',
        'f' to 'ꜰ', 'g' to 'ɢ', 'h' to 'ʜ', 'i' to 'ɪ', 'j' to 'ᴊ',
        'k' to 'ᴋ', 'l' to 'ʟ', 'm' to 'ᴍ', 'n' to 'ɴ', 'o' to 'ᴏ',
        'p' to 'ᴘ', 'r' to 'ʀ', 's' to 'ꜱ', 't' to 'ᴛ', 'u' to 'ᴜ',
        'v' to 'ᴠ', 'w' to 'ᴡ', 'y' to 'ʏ', 'z' to 'ᴢ'
    )
    private fun smallCaps(text: String): String =
        text.map { SMALL_CAPS[it.lowercaseChar()] ?: it }.joinToString("")

    // Minecraft default-font ASCII glyph advance widths (px); non-ASCII treated as 6px.
    private val ASCII_WIDTH: IntArray = IntArray(128) { 6 }.apply {
        for (c in "!,.:") this[c.code] = 2
        for (c in ";'") this[c.code] = 3
        for (c in " |") this[c.code] = 4
        for (c in "fkrt()[]{}\"") this[c.code] = 5
        this['i'.code] = 4; this['l'.code] = 4; this['I'.code] = 4; this['j'.code] = 4; this['t'.code] = 4
        this['L'.code] = 5
        for (c in "mMwW@~") this[c.code] = 7
    }
    private fun charWidth(c: Char): Int = if (c.code < 128) ASCII_WIDTH[c.code] else 6
    private fun textWidth(s: String): Int = s.sumOf { charWidth(it) }
    private fun padToWidth(current: Int, target: Int): String =
        " ".repeat(((target - current) / 4).coerceAtLeast(1))

    fun buildLore(pokemon: Pokemon): List<Text> {
        val lore = mutableListOf<Text>()
        lore.addAll(typeBadges(pokemon))
        lore.add(separator())
        lore.addAll(attributes(pokemon))
        lore.add(separator())
        lore.addAll(moveList(pokemon))
        lore.add(separator())
        lore.addAll(statTable(pokemon))
        return lore
    }

    fun buildCustomName(pokemon: Pokemon): Text = header(pokemon)

    fun buildSimpleLore(pokemon: Pokemon): List<Text> = typeBadges(pokemon)

    private fun txt(s: String, color: Int, bold: Boolean = false): Text {
        val hex = String.format("#%06X", color)
        val (b, bc) = if (bold) "<bold>" to "</bold>" else "" to ""
        return MiniMessageConverter.parse("<italic:false><color:$hex>$b${MiniMessageConverter.escape(s)}$bc</color>")
    }

    private fun lblVal(label: String, value: String): Text =
        MiniMessageConverter.parse(
            "<italic:false><label>${MiniMessageConverter.escape(smallCaps(label))} </label><value>${MiniMessageConverter.escape(value)}</value>"
        )

    private fun typeColor(showdownId: String): Int =
        TYPE_COLORS[showdownId.lowercase()] ?: WHITE

    private fun separator(): Text =
        MiniMessageConverter.parse("<italic:false><gradient:#5FD3E8:#2A2F45>━━━━━━━━━━━━━━━━━━━━</gradient>")

    private fun statAbbr(stat: Stat): String = when (stat) {
        Stats.HP -> "HP"
        Stats.ATTACK -> "ATK"
        Stats.DEFENCE -> "DEF"
        Stats.SPECIAL_ATTACK -> "SpA"
        Stats.SPECIAL_DEFENCE -> "SpD"
        Stats.SPEED -> "SPE"
        else -> "?"
    }

    private fun header(p: Pokemon): Text {
        val name = p.species.name
        val pColor = typeColor(p.primaryType.showdownId)
        val sColor = p.secondaryType?.let { typeColor(it.showdownId) }?.takeIf { it != pColor }

        val nameText = if (sColor != null && name.length > 1) {
            gradient(name, pColor, sColor, bold = true)
        } else {
            txt(name, pColor, bold = true)
        }

        return Text.empty()
            .append(nameText)
            .append(txt(LangService.get("tooltip_level_prefix"), LABEL))
            .append(txt(p.level.toString(), WHITE))
    }

    private fun gradient(text: String, c1: Int, c2: Int, bold: Boolean): Text {
        if (text.isEmpty()) return Text.empty()
        val h1 = String.format("#%06X", c1)
        val h2 = String.format("#%06X", c2)
        val (b, bc) = if (bold) "<bold>" to "</bold>" else "" to ""
        return MiniMessageConverter.parse("<italic:false><gradient:$h1:$h2>$b${MiniMessageConverter.escape(text)}$bc</gradient>")
    }

    private fun typeBadges(p: Pokemon): List<Text> {
        val list = mutableListOf<Text>()
        list.add(txt(smallCaps(p.primaryType.showdownId), typeColor(p.primaryType.showdownId)))
        p.secondaryType?.let { st ->
            if (st.showdownId != p.primaryType.showdownId) {
                list.add(txt(smallCaps(st.showdownId), typeColor(st.showdownId)))
            }
        }
        return list
    }

    private fun attributes(p: Pokemon): List<Text> {
        val lines = mutableListOf<Text>()

        val heldStack = p.heldItem()
        val itemDisplay = if (!heldStack.isEmpty) {
            heldStack.name?.string ?: LangService.get("tooltip_unknown_item")
        } else {
            LangService.get("tooltip_no_item")
        }
        lines.add(lblVal(L_ITEM, itemDisplay))

        val ability = p.ability.name.replaceFirstChar { it.uppercase() }.replace("_", " ")
        lines.add(lblVal(L_ABILITY, ability))

        runCatching {
            val tera = p.teraType ?: return@runCatching
            val teraId = runCatching { tera.showdownId() }.getOrNull() ?: tera.toString().lowercase()
            val teraName = teraId.replaceFirstChar { it.uppercase() }
            val teraColor = typeColor(teraId)
            lines.add(Text.empty()
                .append(txt(smallCaps("TERA: "), LABEL))
                .append(txt(teraName, teraColor)))
        }

        lines.add(natureLine(p))

        return lines
    }

    private fun natureLine(p: Pokemon): Text {
        val natureName = p.nature.name.path.replaceFirstChar { it.uppercase() }
        val natureKey = p.nature.name.path.lowercase()
        val mods = NATURE_MODIFIERS[natureKey]

        val line = Text.empty()
            .append(txt(smallCaps("NATURE: "), LABEL))
            .append(txt(natureName, WHITE))

        if (mods != null) {
            line.append(txt(" (", HINT))
            line.append(txt("+${statAbbr(mods.first)}", POSITIVE))
            line.append(txt(" / ", HINT))
            line.append(txt("-${statAbbr(mods.second)}", NEGATIVE))
            line.append(txt(")", HINT))
        }

        return line
    }

    private fun moveList(p: Pokemon): List<Text> {
        val moves = p.moveSet.toList()
        val lines = mutableListOf<Text>()
        for (move in moves) {
            val name = move.name.replaceFirstChar { it.uppercase() }.replace("_", " ")
            lines.add(Text.empty()
                .append(txt("▸ ", HINT))
                .append(txt(name, typeColor(move.type.showdownId))))
        }
        return lines
    }

    private fun statTable(p: Pokemon): List<Text> {
        val lines = mutableListOf<Text>()
        val nameTarget = (STAT_ORDER.mapNotNull { STAT_THEMES[it] }
            .maxOfOrNull { textWidth(smallCaps(LangService.get(it.langKey))) } ?: 0) + 8

        lines.add(Text.empty()
            .append(txt(padToWidth(0, nameTarget), LABEL))
            .append(txt(smallCaps("IV   EV"), LABEL)))

        for (stat in STAT_ORDER) {
            val theme = STAT_THEMES[stat] ?: continue
            val iv = p.ivs.getOrDefault(stat)
            val ev = p.evs.getOrDefault(stat)
            val ivColor = when {
                iv >= 25 -> 0xFFFF55
                iv <= 14 -> 0xFF5555
                else -> WHITE
            }
            val statName = smallCaps(LangService.get(theme.langKey))
            lines.add(Text.empty()
                .append(txt(statName, theme.color))
                .append(txt(padToWidth(textWidth(statName), nameTarget), LABEL))
                .append(txt(iv.toString(), ivColor))
                .append(txt("   ", LABEL))
                .append(txt(ev.toString(), WHITE)))
        }

        lines.add(Text.empty()
            .append(txt(padToWidth(0, nameTarget), LABEL))
            .append(txt(p.ivs.total().toString(), LABEL))
            .append(txt("  ", LABEL))
            .append(txt(p.evs.total().toString(), LABEL)))

        return lines
    }
}
