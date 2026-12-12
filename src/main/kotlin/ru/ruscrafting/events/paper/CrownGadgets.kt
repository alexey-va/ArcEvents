package ru.ruscrafting.events.paper

import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.entity.Display
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import org.bukkit.util.Vector
import ru.arc.core.ScheduledTask
import ru.arc.core.Tasks
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.config.UiSettings
import ru.ruscrafting.events.domain.ArcadeMatch
import ru.ruscrafting.events.domain.EventMode
import ru.ruscrafting.events.domain.MatchPhase
import ru.ruscrafting.events.domain.ParticipantStatus
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger

/** One match, at most one comet and one seal per participant. No Bukkit projectile or world edit. */
internal class CrownGadgets(
    private val matchId: UUID,
    private val current: () -> ArcadeMatch?,
    private val actor: (UUID) -> LivingEntity?,
    private val displays: PaperPacketDisplays,
    private val ui: () -> UiSettings,
    private val hit: (Player, UUID, Double) -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private val scenes = linkedSetOf<CrownGadget>()
    private var timer: ScheduledTask? = null
    private var closed = false
    private val audience = displays.createAudienceGroup { player ->
        active()?.participants?.get(player.uniqueId)?.status.let { it == ParticipantStatus.ALIVE || it == ParticipantStatus.DEAD }
    }

    private fun active() = current()?.takeIf {
        !closed && it.matchId == matchId && it.mode == EventMode.CROWN && it.phase == MatchPhase.ACTIVE
    }

    private fun eligible(id: UUID, world: World): LivingEntity? {
        val participant = active()?.participants?.get(id) ?: return null
        if (participant.status != ParticipantStatus.ALIVE || (participant.protectedUntilMs ?: 0L) > clock()) return null
        return actor(id)?.takeIf { it.world === world && it.isValid && !it.isDead && (it !is Player || it.isOnline) }
    }

    fun inUse(ownerId: UUID, kind: EventItemKind): Boolean =
        scenes.any { it.owner.uniqueId == ownerId && it.mine == (kind == EventItemKind.CROWN_MINE) }

    fun use(owner: Player, kind: EventItemKind): Boolean {
        val mine = when (kind) {
            EventItemKind.CROWN_MINE -> true
            EventItemKind.CROWN_GRENADE -> false
            else -> return false
        }
        if (eligible(owner.uniqueId, owner.world) !== owner || inUse(owner.uniqueId, kind)) return false
        val at = if (mine) owner.location.add(0.0, .15, 0.0) else owner.eyeLocation
        if (!at.world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4)) return false
        val scene = if (mine) {
            val floor = at.world.rayTraceBlocks(at, Vector(0, -1, 0), .35, FluidCollisionMode.NEVER, true) ?: return false
            if (floor.hitBlockFace != BlockFace.UP) return false
            CrownGadget(owner, floor.hitPosition.add(Vector(0.0, .2, 0.0)).toLocation(at.world), null)
        } else {
            val velocity = at.direction.multiply(.88).add(Vector(0.0, .27, 0.0))
            CrownGadget(owner, at.toVector().toLocation(at.world), velocity).also { if (!fly(it)) return false }
        }
        try {
            scene.display = displays.spawnItem(scene.at, ItemStack.of(if (mine) Material.AMETHYST_CLUSTER else Material.NETHER_STAR))
            scene.display.audienceGroup = audience
            scene.display.billboard = Display.Billboard.CENTER
            scene.display.brightness = Display.Brightness(15, 15)
            scene.display.teleportDuration = 1
            scene.display.interpolationDuration = 2
            scene.display.viewRange = .55f
            draw(scene)
            if (timer == null) timer = Tasks.scheduler.runTimer(1, 1, ::tick)
            scenes += scene
            return true
        } catch (failure: Exception) {
            scene.discard()
            report(failure)
            return false
        }
    }

    private fun tick() {
        // A hit may close this round, retire another owner's scenes or replace a bot.
        for (scene in scenes.toList()) {
            if (scene !in scenes) continue
            val keep = try { advance(scene) } catch (failure: Exception) { report(failure); false }
            if (!keep && scenes.remove(scene)) scene.discard()
        }
        stopIfIdle()
    }

    private fun advance(scene: CrownGadget): Boolean {
        val at = scene.at
        if (eligible(scene.owner.uniqueId, at.world) !== scene.owner || !at.world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4)) return false
        scene.age++
        when {
            scene.pulse >= 0 -> scene.pulse++
            !scene.mine -> {
                if (scene.age >= 50 || !fly(scene)) return false
                scene.display.teleport(scene.at)
            }
            scene.age >= 300 -> return false
            scene.age % 2 != 0 -> return true
            scene.age >= 10 && active()?.participants?.keys?.any { nearby(scene, it, 1.6) != null } == true -> scene.pulse = 0
            scene.age % 8 != 0 -> return true
        }
        if (scene.pulse < 0 || scene.pulse % 4 == 0 || scene.pulse == CROWN_PULSE_TICKS) draw(scene)
        if (scene.pulse < CROWN_PULSE_TICKS) return true
        val radius = if (scene.mine) CROWN_RUNE_RADIUS else CROWN_COMET_RADIUS
        for (id in active()?.participants?.keys.orEmpty()) {
            if (scene !in scenes || eligible(scene.owner.uniqueId, at.world) !== scene.owner) break
            val target = nearby(scene, id, radius) ?: continue
            val amount = if (scene.mine) 6.0 else firearmBlastDamage(8.0, distance(scene, target), radius)
            if (amount <= 0 || !hit(scene.owner, id, amount)) continue
            if (scene.mine && scene in scenes && eligible(id, at.world) === target) {
                target.addPotionEffect(PotionEffect(PotionEffectType.SLOWNESS, 40, 0, false, false, true))
            }
        }
        return false
    }

    private fun fly(scene: CrownGadget): Boolean {
        val velocity = requireNotNull(scene.velocity)
        if (scene.age > 0) velocity.y -= .06
        val length = velocity.length()
        val direction = velocity.clone().normalize()
        val at = scene.at
        if (firearmLoadedRange(at.toVector(), direction, length, at.world::isChunkLoaded) < length) return false
        val contact = at.world.rayTraceBlocks(at, direction, length, FluidCollisionMode.NEVER, true)
        if (contact == null) {
            at.add(velocity)
        } else {
            val normal = contact.hitBlockFace?.direction ?: return false
            scene.at = contact.hitPosition.add(normal.multiply(.2)).toLocation(at.world)
            scene.pulse = 0
        }
        return scene.at.blockY in at.world.minHeight until at.world.maxHeight
    }

    private fun distance(scene: CrownGadget, target: LivingEntity) = target.location.add(0.0, .2, 0.0).distance(scene.at)

    private fun nearby(scene: CrownGadget, id: UUID, radius: Double): LivingEntity? {
        if (id == scene.owner.uniqueId) return null
        val at = scene.at
        val target = eligible(id, at.world) ?: return null
        if (distance(scene, target) >= radius) return null
        val ray = target.boundingBox.center.subtract(at.toVector())
        val length = ray.length()
        if (length <= .01) return target
        ray.normalize()
        if (firearmLoadedRange(at.toVector(), ray, length, at.world::isChunkLoaded) < length) return null
        return target.takeIf { at.world.rayTraceBlocks(at, ray, length, FluidCollisionMode.NEVER, true) == null }
    }

    private fun draw(scene: CrownGadget) {
        val players = active()?.participants?.values.orEmpty().mapNotNull { p ->
            if (p.status != ParticipantStatus.ALIVE && p.status != ParticipantStatus.DEAD) return@mapNotNull null
            (actor(p.playerId) as? Player)?.takeIf { it.isOnline && it.world === scene.at.world && it.location.distanceSquared(scene.at) <= 32 * 32 }
        }
        scene.draw(players, ui())
    }

    fun remove(owner: UUID) {
        scenes.removeAll { scene ->
            if (scene.owner.uniqueId != owner) return@removeAll false
            scene.discard()
            true
        }
        stopIfIdle()
    }

    private fun stopIfIdle() {
        if (scenes.isEmpty()) { timer?.cancel(); timer = null }
    }

    override fun close() {
        if (closed) return
        closed = true
        scenes.forEach(CrownGadget::discard)
        scenes.clear()
        stopIfIdle()
        audience.close()
    }

    private fun report(failure: Exception) {
        Logger.getLogger("Minecraft").log(Level.WARNING, "ArcEvents crown gadget failed for $matchId", failure)
    }
}
