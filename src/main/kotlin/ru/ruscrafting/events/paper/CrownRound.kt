package ru.ruscrafting.events.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.title.Title
import org.bukkit.Sound
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.ArcadeMatch
import ru.ruscrafting.events.domain.CrownHunt
import ru.ruscrafting.events.domain.MatchPhase
import ru.ruscrafting.events.domain.ParticipantStatus
import java.util.UUID

/** Match-local presentation. The domain owns the clock, the carrier and the scores. */
internal class CrownRound(
    match: ArcadeMatch,
    private val locale: ArcEventsLocale,
    private val sounds: () -> Boolean,
    private val actor: (UUID) -> LivingEntity?,
) {
    var weapon = CrownHunt.firearm(match, requireNotNull(match.activeAtMs))
        private set
    private var highlighted: UUID? = null

    fun tick(match: ArcadeMatch, now: Long, viewers: List<Player>, equip: (Player) -> Unit) {
        syncHolder(match, viewers)
        val next = CrownHunt.firearm(match, now)
        if (next == weapon) return
        weapon = next
        for (player in viewers) {
            if (match.participants.getValue(player.uniqueId).status == ParticipantStatus.ALIVE) equip(player)
            player.sendEventActionBar(locale.render("arcade.crown-switch", player, mapOf(
                "weapon" to locale.render("weapon.${next.name.lowercase()}-name", player),
            )))
            if (sounds()) player.playSound(player.location, Sound.BLOCK_NOTE_BLOCK_HAT, .5f, 1.4f)
        }
    }

    fun syncHolder(match: ArcadeMatch, viewers: List<Player>) {
        val holder = match.crownHolder.takeIf { match.phase == MatchPhase.ACTIVE }
        val changed = highlighted != holder
        if (changed) clearHighlight()
        highlighted = holder
        // A short-lived effect also expires if the server stops between recovery steps.
        holder?.let(actor)?.let { entity ->
            if ((entity.getPotionEffect(PotionEffectType.GLOWING)?.duration ?: 0) <= 40) {
                entity.addPotionEffect(PotionEffect(PotionEffectType.GLOWING, 60, 0, false, false, false))
            }
        }
        if (!changed || match.phase != MatchPhase.ACTIVE) return
        val values = holder?.let { mapOf("player" to locale.text(match.participants.getValue(it).playerName)) }.orEmpty()
        for (player in viewers) {
            val key = when (holder) {
                null -> "arcade.crown-lost"
                player.uniqueId -> "arcade.crown-yours"
                else -> "arcade.crown-taken"
            }
            player.sendEventActionBar(locale.render(key, player, values))
            if (sounds() && holder == player.uniqueId) player.playSound(player.location, Sound.BLOCK_AMETHYST_BLOCK_CHIME, 1f, 1.3f)
        }
    }

    fun clearHighlight() {
        highlighted?.let(actor)?.removePotionEffect(PotionEffectType.GLOWING)
        highlighted = null
    }

    fun hud(match: ArcadeMatch, player: Player, now: Long, seconds: Int): Component {
        val holder = match.crownHolder?.let(match.participants::getValue)
        return locale.render("arcade.crown-hud", player, mapOf(
            "holder" to (holder?.let { locale.text("${it.playerName} · ${it.score}") } ?: locale.render("arcade.crown-unclaimed", player)),
            "score" to locale.text(match.participants.getValue(player.uniqueId).score),
            "target" to locale.text(CrownHunt.TARGET), "seconds" to locale.text(seconds),
            "swap" to locale.text(CrownHunt.secondsUntilSwap(match, now)),
        ))
    }

    fun result(match: ArcadeMatch, player: Player, winners: String) {
        val best = match.winners.firstOrNull()?.let { match.participants.getValue(it).score }
        val title = if (player.uniqueId in match.winners) "arcade.crown-win-title" else "arcade.crown-end-title"
        val result = if (best == null) locale.render("arcade.crown-draw", player) else
            locale.render("arcade.crown-result", player, mapOf("winners" to locale.text(winners),
                "best" to locale.text(best), "score" to locale.text(match.participants.getValue(player.uniqueId).score)))
        player.sendEventMessage(result)
        player.showTitle(Title.title(locale.render(title, player), when {
            best == null -> result
            match.winners.size == 1 -> locale.text("$winners · $best/${CrownHunt.TARGET}")
            else -> locale.text("$best/${CrownHunt.TARGET}")
        }))
    }
}
