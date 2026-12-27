package ru.ruscrafting.events.paper

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.ShadowColor
import net.kyori.adventure.text.format.Style
import net.kyori.adventure.text.format.TextDecoration

/** Every bitmap owns its font and colour. Labels and counters inherit neither. */
internal object ZombiesHudIcons {
    private val hud = Key.key("arc:zombies_hud")
    private val hit = Key.key("arc:hit_marker")

    private fun icon(value: String, font: Key = hud): Component =
        Component.text(value, NamedTextColor.WHITE).font(font).shadowColor(ShadowColor.none())
            .decoration(TextDecoration.ITALIC, false).decoration(TextDecoration.BOLD, false)

    val wave = icon("\uE100")
    val points = icon("\uE101")
    val enemy = icon("\uE102")
    val magazine = icon("\uE103")
    val reserve = icon("\uE104")
    val copper = icon("\uE105")
    val powder = icon("\uE106")
    val iron = icon("\uE107")

    // The compact mouse bitmaps in arc:font omit the lettering baked into control_lmb/rmb.
    val left = icon("🂠", Style.DEFAULT_FONT)
    val right = icon("🂡", Style.DEFAULT_FONT)
    val reload = icon("\uE5B5", Style.DEFAULT_FONT)
    val shift = icon("\uE53D", Style.DEFAULT_FONT)
    val turretControls = mapOf("left" to left, "right" to right, "shift" to shift,
        "jump" to icon("\uE5B7", Style.DEFAULT_FONT), "belt" to magazine)

    val waveValues = mapOf("wave_icon" to wave, "enemy_icon" to enemy,
        "left" to left, "right" to right, "shift" to shift)

    val bodyHit = icon("×", hit)
    val headHit = icon("✦", hit)
    val lethalHit = icon("✖", hit)
}
