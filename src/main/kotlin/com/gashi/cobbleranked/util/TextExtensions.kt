package com.gashi.cobbleranked.util

import net.minecraft.text.MutableText
import net.minecraft.text.Style
import net.minecraft.text.Text
import net.minecraft.util.Formatting

fun String.toText(): MutableText = Text.literal(this)

fun String.toColoredText(): MutableText {
    var text = this.replace("&", "§")
    return Text.literal(text)
}

fun MutableText.bold(): MutableText = styled { it.withBold(true) }

fun MutableText.italic(): MutableText = styled { it.withItalic(true) }

fun MutableText.color(formatting: Formatting): MutableText = styled { it.withFormatting(formatting) }

fun MutableText.append(text: String): MutableText = append(Text.literal(text))
