package ru.ruscrafting.events.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.title.Title
import org.bukkit.Color
import org.bukkit.Material
import org.bukkit.Sound
import org.bukkit.World
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.config.EventLocation
import ru.ruscrafting.events.config.UiSettings
import ru.ruscrafting.events.domain.*
import java.time.Duration
import java.util.UUID

/** One leased arena and one inventory escrow for the entire series, including side switches. */
internal class BreachRound(
    private val world: World,
    private val locale: ArcEventsLocale,
    private val items: TttItems,
    private val firearms: TttFirearms,
    private val markers: BreachMarkers,
) : AutoCloseable {
    private val selected = mutableMapOf<UUID, Int>()
    private val values = locale.ruleValues(EventMode.BREACH)
    private var round = 0
    private var stage: BreachStage? = null
    private var nextHint = 0L

    fun siteAt(location: org.bukkit.Location) = if (location.world === world) BreachArena.siteAt(location) else null

    fun holds(match: ArcadeMatch, viewers: List<Player>, bot: Pair<UUID, LivingEntity>?): Map<UUID, BreachSite> {
        val state = requireNotNull(match.breach)
        if (state.stage == BreachStage.READY) return emptyMap()
        return buildMap {
            for (p in viewers) {
                if (p.isSneaking && p.world === world && match.participants[p.uniqueId]?.status == ParticipantStatus.ALIVE) {
                    BreachArena.siteAt(p.location)?.let { put(p.uniqueId, it) }
                }
            }
            if (bot != null && bot.second.world === world) {
                BreachArena.siteAt(bot.second.location)?.let { put(bot.first, it) }
            }
        }
    }

    /** Also observes round changes that were committed synchronously by damage or a departure. */
    fun sync(match: ArcadeMatch, viewers: List<Player>, now: Long, ui: UiSettings,
             prepare: (Player, EventLocation) -> Unit): Boolean {
        val state = requireNotNull(match.breach)
        val newRound = round != state.round
        val changed = newRound || stage != state.stage
        if (changed) {
            for (player in viewers) {
                if (newRound) {
                    if (round > 0) prepare(player, spawn(world, match, player.uniqueId))
                    offerKits(match, state, player)
                }
                when (state.stage) {
                    BreachStage.READY -> Unit
                    BreachStage.LIVE -> {
                        equip(match, player)
                        player.clearTitle()
                        player.sendEventActionBar(text("start", player))
                        if (ui.sounds) player.playSound(player.location, Sound.BLOCK_NOTE_BLOCK_PLING, .65f, 1.6f)
                    }
                    BreachStage.ARMED -> {
                        val message = text("armed", player, values + ("site" to locale.text(requireNotNull(state.site).name)))
                        player.sendEventActionBar(message)
                        player.sendEventMessage(message)
                    }
                }
            }
            round = state.round
            stage = state.stage
            nextHint = if (stage == BreachStage.READY) now else now + 600
        }
        markers.tick(viewers, state.site, now, ui.particles, ui.sounds)
        if (now >= nextHint) {
            nextHint = now + 200
            viewers.forEach { player -> hint(match, player, now)?.let { player.sendEventActionBar(it) } }
        }
        return changed
    }

    private fun offerKits(match: ArcadeMatch, state: BreachState, player: Player) {
        val id = player.uniqueId
        val team = requireNotNull(state.team(id))
        val teamName = text(team.name.lowercase(), player)
        val side = text(requireNotNull(state.side(id)).name.lowercase(), player)
        val role = text("role", player, mapOf("team" to teamName, "side" to side))
        val won = state.lastWinner?.let { text("win-round", player, mapOf("team" to text(it.name.lowercase(), player))) }
        player.showEventOpening(won ?: locale.render("opening.breach-title", player), role)
        player.sendEventMessage(role)
        player.sendEventMessage(text(if (team == state.attackingTeam) "attack-guide" else "defense-guide", player))
        val matchId = match.matchId.toString()
        val color = Color.fromRGB(if (team == BreachTeam.AMBER) 0xffbf60 else 0x70cfff)
        val inv = player.inventory
        inv.clear()
        inv.helmet = items.breachUniform(Material.LEATHER_HELMET, matchId, teamName, color)
        inv.chestplate = items.breachUniform(Material.LEATHER_CHESTPLATE, matchId, teamName, color)
        KITS.forEachIndexed { index, weapon -> inv.setItem(index, firearms.firearmItem(weapon, player, matchId)) }
        inv.heldItemSlot = selected[id] ?: 0
    }

    private fun choice(player: Player): Int = player.inventory.heldItemSlot.takeIf { it in KITS.indices }
        ?: selected[player.uniqueId] ?: 0

    private fun equip(match: ArcadeMatch, player: Player) {
        val slot = choice(player)
        selected[player.uniqueId] = slot
        val id = match.matchId.toString()
        val inv = player.inventory
        inv.setItem(0, firearms.firearmItem(KITS[slot], player, id))
        inv.setItem(1, firearms.firearmItem(SECONDARY, player, id))
        inv.setItem(2, null)
        inv.setItem(9, firearms.ammunition(player, id, 64))
        inv.setItem(10, firearms.ammunition(player, id, 64))
        inv.heldItemSlot = 0
    }

    fun hint(match: ArcadeMatch, player: Player, now: Long): Component? {
        val state = requireNotNull(match.breach)
        val id = player.uniqueId
        if (state.stage == BreachStage.READY) {
            val weapon = locale.render("weapon.${KITS[choice(player)].name.lowercase()}-name", player)
            return text("ready", player, mapOf("weapon" to weapon))
        }
        if (match.participants[id]?.status != ParticipantStatus.ALIVE || player.world !== world) return null
        val site = BreachArena.siteAt(player.location) ?: return null
        val attacking = state.side(id) == BreachSide.ATTACK
        if (attacking != (state.stage == BreachStage.LIVE) || (state.site != null && site != state.site)) return null
        val point = "site" to locale.text(site.name)
        val hold = state.holds[id]
        return if (hold == null) {
            text(if (attacking) "activate-hint" else "disable-hint", player, values + point)
        } else {
            text(if (attacking) "activating" else "disabling", player,
                mapOf(point, "percent" to locale.text((hold.progress(now) * 100).toInt())))
        }
    }

    fun hud(match: ArcadeMatch, player: Player, seconds: Int): Component {
        val state = requireNotNull(match.breach)
        val team = state.team(player.uniqueId)
        val alive = match.participants.values.filter { it.status == ParticipantStatus.ALIVE || it.status == ParticipantStatus.RESERVED }
        val allies = alive.count { state.team(it.playerId) == team }
        return text("hud", player, scores(state) + mapOf(
            "round" to locale.text(state.round),
            "side" to text(requireNotNull(state.side(player.uniqueId)).name.lowercase(), player),
            "site" to locale.text(state.site?.name.orEmpty()), "seconds" to locale.text(seconds),
            "alive" to locale.text(allies), "enemies" to locale.text(alive.size - allies),
        ))
    }

    fun result(match: ArcadeMatch, player: Player) {
        val state = requireNotNull(match.breach)
        val team = text(requireNotNull(state.lastWinner).name.lowercase(), player)
        player.sendEventMessage(text("result", player, scores(state) + ("team" to team)))
        val title = text(if (player.uniqueId in match.winners) "win-title" else "lose-title", player)
        player.showTitle(Title.title(title, team, Title.Times.times(Duration.ofMillis(120), Duration.ofSeconds(4), Duration.ofMillis(350))))
    }

    private fun scores(state: BreachState) = mapOf(
        "amber" to locale.text(state.score(BreachTeam.AMBER)), "azure" to locale.text(state.score(BreachTeam.AZURE)),
    )

    private fun text(key: String, player: Player, values: Map<String, Component> = emptyMap()) =
        locale.render("arcade.breach-$key", player, values)

    override fun close() = markers.close()

    companion object {
        val KITS = listOf(FirearmId.G36, FirearmId.VEPR_12, FirearmId.M1_GARAND)
        val SECONDARY = FirearmId.FIVE_SEVEN

        fun spawn(world: World, match: ArcadeMatch, id: UUID): EventLocation {
            val state = requireNotNull(match.breach)
            val index = match.participants.keys.filter { state.team(it) == state.team(id) }.indexOf(id)
            val point = BreachArena.spawn(world, state.side(id) == BreachSide.ATTACK, index)
            check(point.hasArenaFooting()) { "Breach spawn is obstructed" }
            return EventLocation(world.name, point.x, point.y, point.z, point.yaw, point.pitch)
        }
    }
}
