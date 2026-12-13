package ru.ruscrafting.events.paper

import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.entity.ArmorStand
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.config.UiSettings
import java.util.UUID

/** Ordinary items never borrow a match id, its participants, or its damage host. */
internal class WorldGadgets(
    displays: PaperPacketDisplays,
    ui: () -> UiSettings,
    private val allowed: (Player) -> Boolean,
    private val canTarget: (Player, Entity) -> Boolean,
    private val protectedArena: (Location) -> Boolean,
) : GadgetScenes(displays, ui) {
    override fun visible(player: Player) = allowed(player)
    override fun viewers(at: Location) = at.world.getNearbyPlayers(at, 32.0).filter(::visible)
    override fun allowedAt(at: Location) = !protectedArena(at)

    override fun eligible(id: UUID, world: World): LivingEntity? {
        val actor = world.getEntity(id) as? LivingEntity ?: return null
        return actor.takeIf { it.isValid && !it.isDead && it.world === world && (it !is Player || allowed(it)) }
    }

    override fun candidates(at: Location, radius: Double) = at.world.getNearbyEntities(at, radius, radius, radius)
        .filterIsInstance<LivingEntity>().map { it.uniqueId }

    override fun targetAllowed(owner: Player, target: LivingEntity): Boolean =
        target !is ArmorStand && !target.isInvulnerable && !target.hasMetadata("NPC") &&
            (target !is Player || target.world.pvp && target.gameMode != GameMode.CREATIVE) && canTarget(owner, target)

    override fun affect(owner: Player, id: UUID, target: LivingEntity, amount: Double) =
        target.takeFirearmDamage(amount, owner)
}
