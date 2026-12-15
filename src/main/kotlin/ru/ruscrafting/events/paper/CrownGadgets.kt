package ru.ruscrafting.events.paper

import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.BlockFace
import org.bukkit.entity.Display
import org.bukkit.entity.ItemDisplay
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
    displays: PaperPacketDisplays,
    ui: () -> UiSettings,
    private val hit: (Player, UUID, Double) -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
) : GadgetScenes(displays, ui) {
    override fun visible(player: Player) = active()?.participants?.get(player.uniqueId)?.status.let {
        it == ParticipantStatus.ALIVE || it == ParticipantStatus.DEAD
    }

    private fun active() = current()?.takeIf {
        it.matchId == matchId && it.mode == EventMode.CROWN && it.phase == MatchPhase.ACTIVE
    }

    override fun eligible(id: UUID, world: World): LivingEntity? {
        val participant = active()?.participants?.get(id) ?: return null
        if (participant.status != ParticipantStatus.ALIVE || (participant.protectedUntilMs ?: 0L) > clock()) return null
        return actor(id)?.takeIf { it.world === world && it.isValid && !it.isDead && (it !is Player || it.isOnline) }
    }

    override fun candidates(at: Location, radius: Double) = active()?.participants?.keys.orEmpty()
    override fun affect(owner: Player, id: UUID, target: LivingEntity, amount: Double) = hit(owner, id, amount)
    override fun viewers(at: Location) = active()?.participants?.values.orEmpty().mapNotNull { p ->
        if (p.status != ParticipantStatus.ALIVE && p.status != ParticipantStatus.DEAD) return@mapNotNull null
        (actor(p.playerId) as? Player)?.takeIf { it.isOnline && it.world === at.world && it.location.distanceSquared(at) <= 32 * 32 }
    }

    private fun gadgetKind(item: EventItemKind) = when (item) {
        EventItemKind.CROWN_MINE -> GadgetKind.CRYSTAL
        EventItemKind.CROWN_GRENADE -> GadgetKind.COMET
        else -> null
    }

    fun inUse(ownerId: UUID, kind: EventItemKind) = gadgetKind(kind)?.let { inUse(ownerId, it) } ?: false

    fun use(owner: Player, kind: EventItemKind): Boolean {
        val gadget = gadgetKind(kind) ?: return false
        val item = ItemStack.of(if (gadget == GadgetKind.CRYSTAL) Material.AMETHYST_CLUSTER else Material.NETHER_STAR)
        kind.applyModel(item)
        return launch(owner, gadget, item)
    }
}

/** Packet-only scenes share movement and lifetime. The match and the world resolve actors independently. */
internal abstract class GadgetScenes(
    private val displays: PaperPacketDisplays,
    private val ui: () -> UiSettings,
) : AutoCloseable {
    private val scenes = linkedSetOf<CrownGadget>()
    private var timer: ScheduledTask? = null
    private var closed = false
    private val audience = displays.createAudienceGroup { player -> !closed && visible(player) }

    protected abstract fun visible(player: Player): Boolean
    protected abstract fun viewers(at: Location): List<Player>
    protected abstract fun eligible(id: UUID, world: World): LivingEntity?
    protected abstract fun candidates(at: Location, radius: Double): Collection<UUID>
    protected abstract fun affect(owner: Player, id: UUID, target: LivingEntity, amount: Double): Boolean
    protected open fun targetAllowed(owner: Player, target: LivingEntity) = true
    protected open fun allowedAt(at: Location) = true

    fun inUse(ownerId: UUID, kind: GadgetKind): Boolean =
        scenes.any { it.owner.uniqueId == ownerId && it.kind == kind }

    fun launch(owner: Player, kind: GadgetKind, item: ItemStack): Boolean {
        if (closed || eligible(owner.uniqueId, owner.world) !== owner || inUse(owner.uniqueId, kind)) return false
        val mine = kind == GadgetKind.CRYSTAL
        val at = if (mine) owner.location.add(0.0, .15, 0.0) else owner.eyeLocation
        if (!at.world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4)) return false
        val scene = if (mine) {
            val floor = at.world.rayTraceBlocks(at, Vector(0, -1, 0), .35, FluidCollisionMode.NEVER, true) ?: return false
            if (floor.hitBlockFace != BlockFace.UP) return false
            CrownGadget(owner, kind, floor.hitPosition.add(Vector(0.0, GADGET_CONTACT_OFFSET, 0.0)).toLocation(at.world), null)
        } else {
            val velocity = at.direction.multiply(.88).add(Vector(0.0, .27, 0.0))
            CrownGadget(owner, kind, at.toVector().toLocation(at.world), velocity).also { if (!fly(it)) return false }
        }
        if (!allowedAt(scene.at)) return false
        try {
            scene.display = displays.spawnItem(scene.at, item)
            scene.display.audienceGroup = audience
            if (kind == GadgetKind.DYNAMITE) {
                scene.display.billboard = Display.Billboard.CENTER
            } else {
                scene.display.billboard = Display.Billboard.FIXED
                scene.display.itemDisplayTransform = ItemDisplay.ItemDisplayTransform.NONE
            }
            scene.display.brightness = Display.Brightness(15, 15)
            scene.display.teleportDuration = 1
            scene.display.interpolationDuration = if (mine || kind == GadgetKind.DYNAMITE) 2 else 1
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
        if (!allowedAt(at) || eligible(scene.owner.uniqueId, at.world) !== scene.owner || !at.world.isChunkLoaded(at.blockX shr 4, at.blockZ shr 4)) return false
        scene.age++
        if (scene.mine && scene.age <= 6) scene.deploy()
        when {
            scene.pulse >= 0 -> scene.pulse++
            !scene.mine -> {
                if (scene.age >= 50 || !fly(scene) || !allowedAt(scene.at)) return false
                scene.display.teleport(scene.at)
            }
            scene.age >= 300 -> return false
            scene.age % 2 != 0 -> return true
            scene.age >= 10 && candidates(at, 1.6).any { nearby(scene, it, 1.6) != null } -> scene.pulse = 0
            scene.age % 8 != 0 -> return true
        }
        if (scene.pulse < 0 || scene.pulse % 4 == 0 || scene.pulse == scene.kind.delay) draw(scene)
        if (scene.pulse < scene.kind.delay) return true
        // Smoke only obscures the view. In ordinary worlds it never applies a debuff through PvP protection.
        if (scene.kind == GadgetKind.SMOKE) return scene.pulse < 100
        val radius = scene.kind.radius
        for (id in candidates(at, radius)) {
            if (scene !in scenes || eligible(scene.owner.uniqueId, at.world) !== scene.owner) break
            val target = nearby(scene, id, radius) ?: continue
            val amount = if (scene.mine) scene.kind.power else firearmBlastDamage(scene.kind.power, distance(scene, target), radius)
            if (amount <= 0 || !affect(scene.owner, id, target, amount)) continue
            if (scene.mine && scene in scenes && eligible(id, at.world) === target && targetAllowed(scene.owner, target)) {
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
            scene.onFloor = contact.hitBlockFace == BlockFace.UP
            scene.at = contact.hitPosition.add(normal.multiply(GADGET_CONTACT_OFFSET)).toLocation(at.world)
            scene.pulse = 0
        }
        return scene.at.blockY in at.world.minHeight until at.world.maxHeight
    }

    private fun distance(scene: CrownGadget, target: LivingEntity) = target.location.add(0.0, .2, 0.0).distance(scene.at)

    private fun nearby(scene: CrownGadget, id: UUID, radius: Double): LivingEntity? {
        if (id == scene.owner.uniqueId) return null
        val at = scene.at
        val target = eligible(id, at.world) ?: return null
        if (distance(scene, target) >= radius || !targetAllowed(scene.owner, target)) return null
        val ray = target.boundingBox.center.subtract(at.toVector())
        val length = ray.length()
        if (length <= .01) return target
        ray.normalize()
        if (firearmLoadedRange(at.toVector(), ray, length, at.world::isChunkLoaded) < length) return null
        return target.takeIf { at.world.rayTraceBlocks(at, ray, length, FluidCollisionMode.NEVER, true) == null }
    }

    private fun draw(scene: CrownGadget) = scene.draw(viewers(scene.at), ui())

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
        Logger.getLogger("Minecraft").log(Level.WARNING, "ArcEvents gadget failed in ${javaClass.simpleName}", failure)
    }
}
