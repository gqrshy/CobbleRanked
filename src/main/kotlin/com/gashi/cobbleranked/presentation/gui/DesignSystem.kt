package com.gashi.cobbleranked.presentation.gui

import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.minimessage.tag.Tag
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver

object DesignSystem {
    val BRAND_1: TextColor = TextColor.color(0xFFD54F)
    val BRAND_2: TextColor = TextColor.color(0xFF8A00)

    val LABEL: TextColor = TextColor.color(0x5FD3E8)
    val VALUE: TextColor = TextColor.color(0xFFFFFF)

    val POSITIVE: TextColor = TextColor.color(0x7CFC8E)
    val NEGATIVE: TextColor = TextColor.color(0xFF6B6B)
    val HINT: TextColor = TextColor.color(0x9BA3AF)

    val SEPARATOR_1: TextColor = TextColor.color(0x5FD3E8)
    val SEPARATOR_2: TextColor = TextColor.color(0x2A2F45)
    val DARK: TextColor = TextColor.color(0x3A4155)

    const val BRAND_1_RGB: Int = 0xFFD54F
    const val BRAND_2_RGB: Int = 0xFF8A00
    const val LABEL_RGB: Int = 0x5FD3E8
    const val VALUE_RGB: Int = 0xFFFFFF
    const val POSITIVE_RGB: Int = 0x7CFC8E
    const val NEGATIVE_RGB: Int = 0xFF6B6B
    const val HINT_RGB: Int = 0x9BA3AF
    const val DARK_RGB: Int = 0x3A4155

    val TAG_RESOLVERS: TagResolver = TagResolver.resolver(
        TagResolver.resolver("label", Tag.styling(LABEL)),
        TagResolver.resolver("value", Tag.styling(VALUE)),
        TagResolver.resolver("positive", Tag.styling(POSITIVE)),
        TagResolver.resolver("negative", Tag.styling(NEGATIVE)),
        TagResolver.resolver("hint", Tag.styling(HINT)),
        TagResolver.resolver("brand", Tag.styling(BRAND_1)),
        TagResolver.resolver("dark", Tag.styling(DARK))
    )
}
