package com.gashi.cobbleranked.infrastructure.lang

import com.gashi.cobbleranked.presentation.gui.DesignSystem
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.TextComponent
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.minimessage.MiniMessage
import net.minecraft.text.Style
import net.minecraft.text.Text

object MiniMessageConverter {
    private val mm: MiniMessage = MiniMessage.miniMessage()

    fun isMiniMessage(raw: String): Boolean = raw.indexOf('<') >= 0

    fun escape(s: String): String = s.replace("\\", "\\\\").replace("<", "\\<")

    fun parse(raw: String): Text {
        return try {
            componentToText(mm.deserialize(raw, DesignSystem.TAG_RESOLVERS))
        } catch (e: Exception) {
            org.slf4j.LoggerFactory.getLogger("CobbleRanked-MiniMessage")
                .warn("MiniMessage parse failed, stripping tags: ${e.message} | raw=${raw.take(200)}")
            Text.literal(raw.replace(Regex("<[^>]*>"), ""))
        }
    }

    private fun componentToText(component: Component): Text {
        val content = (component as? TextComponent)?.content() ?: ""
        val text = if (content.isEmpty()) Text.empty() else Text.literal(content)
        text.styled { mcStyle: Style ->
            var s = mcStyle
            val adv = component.style()
            adv.color()?.let { s = s.withColor(it.value()) }
            // FALSE is required to override inherited italics (ItemStack lore/name defaults to italic=true).
            if (adv.decoration(TextDecoration.BOLD) != TextDecoration.State.NOT_SET) s = s.withBold(adv.decoration(TextDecoration.BOLD) == TextDecoration.State.TRUE)
            if (adv.decoration(TextDecoration.ITALIC) != TextDecoration.State.NOT_SET) s = s.withItalic(adv.decoration(TextDecoration.ITALIC) == TextDecoration.State.TRUE)
            if (adv.decoration(TextDecoration.UNDERLINED) != TextDecoration.State.NOT_SET) s = s.withUnderline(adv.decoration(TextDecoration.UNDERLINED) == TextDecoration.State.TRUE)
            if (adv.decoration(TextDecoration.STRIKETHROUGH) != TextDecoration.State.NOT_SET) s = s.withStrikethrough(adv.decoration(TextDecoration.STRIKETHROUGH) == TextDecoration.State.TRUE)
            if (adv.decoration(TextDecoration.OBFUSCATED) != TextDecoration.State.NOT_SET) s = s.withObfuscated(adv.decoration(TextDecoration.OBFUSCATED) == TextDecoration.State.TRUE)
            s
        }
        for (child in component.children()) {
            text.append(componentToText(child))
        }
        return text
    }
}
