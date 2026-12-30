package ru.ruscrafting.events.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.entity.TextDisplay
import java.util.Locale
import kotlin.math.max

/** A read-only presentation snapshot; ammunition and reloads stay with their gameplay owner. */
internal data class FirearmAmmoHudState(
    val loaded: Int,
    val capacity: Int,
    val reserve: Int? = null,
    val creative: Boolean = false,
    val reloading: Boolean = false,
    val zoom: Float = 1f,
    val burstSize: Int? = null,
    val reloadProgress: Double? = null,
    val ammoBox: AmmoBox? = null,
) {
    init {
        require(capacity in 1..64 && loaded in 0..capacity)
        require(reserve == null || reserve >= 0)
        require(zoom.isFinite() && zoom >= 1f)
        require(burstSize == null || burstSize in 1..capacity)
        require(reloadProgress == null || reloadProgress in 0.0..1.0)
    }
}

private const val RELOAD_STEPS = 8

internal fun firearmAmmoHudText(
    state: FirearmAmmoHudState,
    localized: (String, Map<String, Component>) -> Component,
): Component {
    val output = Component.text().decoration(TextDecoration.ITALIC, false)
    if (state.creative) {
        output.append(localized("weapon.ammo-hud-creative", mapOf("magazine" to ZombiesHudIcons.magazine)))
    } else {
        val accent = when {
            state.loaded == 0 -> 0xFF9187
            state.loaded <= max(1, state.capacity / 4) -> 0xFFBE6B
            else -> 0xFFE2A0
        }
        output.append(localized("weapon.ammo-hud-count", mapOf(
            "magazine" to ZombiesHudIcons.magazine,
            "loaded" to Component.text(state.loaded, TextColor.color(accent)),
            "capacity" to Component.text(state.capacity),
        )))
        state.reserve?.let { reserve ->
            output.append(localized("weapon.ammo-hud-reserve", mapOf(
                "reserve_icon" to ZombiesHudIcons.reserve, "reserve" to Component.text(reserve))))
        }
        if (!state.reloading && state.loaded < state.capacity && state.reserve != 0) {
            output.append(localized("weapon.ammo-hud-reload", mapOf("reload" to ZombiesHudIcons.reload)))
        }
    }
    output.append(Component.newline())
    when {
        state.reloading -> {
            val filled = ((state.reloadProgress ?: 0.0) * RELOAD_STEPS).toInt()
            output.append(Component.text("■".repeat(filled), TextColor.color(0xFFD080)))
            output.append(Component.text("■".repeat(RELOAD_STEPS - filled), TextColor.color(0x61778B)))
        }
        !state.creative && state.loaded == 0 && state.reserve == 0 ->
            output.append(localized(state.ammoBox?.let { "weapon.need-box-${it.key}" } ?: "weapon.ammo-hud-empty", emptyMap()))
        else -> {
            val burst = state.burstSize?.let {
                localized("weapon.settings.hud-count", mapOf("rounds" to Component.text(it)))
            } ?: Component.empty()
            output.append(localized("weapon.ammo-hud-controls", mapOf(
                "left" to ZombiesHudIcons.left, "right" to ZombiesHudIcons.right, "burst" to burst)))
        }
    }
    return output.build()
}

/** Cache on this private passenger only. Losing the card also retires its localized text. */
internal data class FirearmAmmoHudContent(val ammo: FirearmAmmoHudState, val language: Locale, val generation: Any)

internal fun FirearmAmmoHudState.hudFrame(
    previous: EventActionHudFrame?,
    language: Locale,
    generation: Any,
    localized: (String, Map<String, Component>) -> Component,
): EventActionHudFrame {
    // Movement and scope changes update the transform independently of the visible counters.
    val progress = reloadProgress?.let { (it * RELOAD_STEPS).toInt().toDouble() / RELOAD_STEPS }
    val visible = if (zoom == 1f && reloadProgress == progress) this else copy(zoom = 1f, reloadProgress = progress)
    val content = FirearmAmmoHudContent(visible, language, generation)
    if (previous != null && previous.ammunition == content) {
        return if (previous.zoom == zoom) previous else previous.copy(zoom = zoom)
    }
    return EventActionHudFrame(firearmAmmoHudText(visible, localized), zoom, TextDisplay.TextAlignment.LEFT, content)
}
