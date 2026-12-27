package ru.ruscrafting.events.paper

import org.bukkit.Color
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.SoundCategory
import org.bukkit.World
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.entity.Zombie
import org.bukkit.plugin.Plugin
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import org.bukkit.util.BoundingBox
import org.bukkit.util.Vector
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.FirearmId
import ru.ruscrafting.events.domain.FirearmSoundPreset
import ru.ruscrafting.events.domain.TttFirearmCatalog
import ru.ruscrafting.events.domain.ZombiesDirector
import ru.ruscrafting.events.domain.ZombiesGear
import ru.ruscrafting.events.domain.ZombiesPhase
import java.util.UUID

internal enum class TurretLevel(
    val requiredWaves: Int, val cooldownMs: Long, val accent: Material, val magazine: Int, val shotDamage: Double,
) {
    I(0, 1800, Material.COPPER_BLOCK, 18, 9.0),
    II(2, 1600, Material.GOLD_BLOCK, 21, 12.0),
    III(5, 1400, Material.DIAMOND_BLOCK, 24, 14.0);

    val next: TurretLevel? get() = entries.getOrNull(ordinal + 1)

    fun labels(locale: ArcEventsLocale) = mapOf("level" to locale.text(name), "cooldown" to locale.text(cooldownMs))
}

internal data class TurretProgress(val level: TurretLevel, val waves: Int)

/** Temporary supplies, actors and effects inside the existing Zombies arena lease. */
internal class ZombiesField(
    private val plugin: Plugin,
    private val world: World,
    private val matchId: UUID,
    private val director: ZombiesDirector,
    private val displays: PaperPacketDisplays,
    private val locale: ArcEventsLocale,
    private val standing: (Player) -> Boolean,
    private val viewers: () -> List<Player>,
    private val mobs: () -> List<Zombie>,
    private val damage: (Player, Zombie, Double, Boolean) -> Unit,
    private val claim: (Player) -> Boolean,
    private val sounds: () -> Boolean,
    private val particles: () -> Boolean,
    private val builderArea: BuilderZombiesArea? = null,
) : AutoCloseable {
    private data class Drop(
        val location: Location,
        val visual: ZombiesAirdropVisual,
        val mayReroute: Boolean,
        val claimed: MutableSet<UUID> = mutableSetOf(),
        val shown: MutableSet<UUID> = mutableSetOf(),
        var expiresAt: Long = Long.MAX_VALUE,
        var crate: PacketBlockDisplay? = null,
    )

    private data class QueuedDrop(val deadline: Long, val mayReroute: Boolean = true)

    private data class Placement(
        val kind: ZombiesGear,
        val location: Location,
        val visual: ZombiesGearVisual,
        var durability: Int,
        val placedAfterWaves: Int,
        var level: TurretLevel = TurretLevel.I,
        var nextUseAt: Long = 0,
        var scanFrom: Int = 0,
        var target: UUID? = null,
        var loadedWave: Int = 0,
        val seat: BuilderTurretSeat? = null,
    ) {
        // The private three-block wall has no native collision shape for rayTraceBlocks.
        val cover = if (kind == ZombiesGear.WALL) {
            BoundingBox.of(location.clone().add(0.0, .5625, 0.0), .375, .5625, 1.5)
        } else null
    }

    private data class Charge(
        val player: Player,
        val kind: ZombiesGear,
        val origin: Location,
        val impact: Location,
        val thrownAt: Long,
        val fuseAt: Long,
    )

    private data class Smoke(val center: Location, val expiresAt: Long)

    private val drops = mutableListOf<Drop>()
    private val scheduledWaves = mutableSetOf<Int>()
    private val queuedDrops = ArrayDeque<QueuedDrop>()
    private val guides = mutableMapOf<UUID, ZombiesDropGuide>()
    private var nextDropAttempt = 0L
    private var nextGuideUpdate = 0L
    private var dropCursor = 0
    private val barriers = mutableMapOf<UUID, Placement>()
    private val turrets = mutableMapOf<UUID, Placement>()
    private val pads = builderArea?.let { area ->
        BuilderZombiesPads(area, displays) { at ->
            barriers.values.any { it.location == at } || turrets.values.any { it.location == at }
        }
    }
    private val charges = mutableMapOf<UUID, Charge>()
    private val clouds = mutableListOf<Smoke>()
    private var nextSmokeFrame = 0L

    fun hasPendingDrop() = drops.isNotEmpty() || queuedDrops.isNotEmpty()
    fun turretProgress(owner: UUID): TurretProgress? = turrets[owner]?.let {
        TurretProgress(it.level, director.completedWaves - it.placedAfterWaves)
    }

    fun waveCleared() {
        for ((owner, turret) in turrets) {
            val next = turret.level.next ?: continue
            if (director.completedWaves - turret.placedAfterWaves < next.requiredWaves) continue
            turret.level = next
            turret.visual.setTurretLevel(next)
            viewers().firstOrNull { it.uniqueId == owner }?.let { player ->
                player.sendEventMessage(locale.render("zombies.field.turret-upgraded", player, next.labels(locale)))
            }
        }
    }

    fun status() = "airdrop=${drops.count { it.expiresAt != Long.MAX_VALUE }}/${drops.size} " +
        "barriers=${barriers.size} turrets=${turrets.size} smoke=${clouds.size} " +
        "gunners=${viewers().count(::isGunner)}"

    fun drop(now: Long, manual: Boolean = false): Boolean {
        if (manual && hasPendingDrop()) return false
        if (builderArea != null) {
            if (!manual && !scheduledWaves.add(director.wave)) return false
            if (queuedDrops.isEmpty() && launchOutside(now, builderArea)) return true
            if (manual) return false
            // Keep each earned delivery once. A missing yard must not hold a won match open indefinitely.
            queuedDrops += QueuedDrop(now + if (drops.isEmpty()) 5_000L else 40_000L)
            return true
        }
        val locations = DROP_Z.map { Location(world, .5, 65.0, it + .5) }.filter(::usableFloor)
        val location = locations.firstOrNull { candidate -> drops.none { it.location == candidate } }
            ?: drops.firstOrNull()?.also {
                drops.remove(it)
                remove(it)
            }?.location ?: return false
        launch(location, now)
        return true
    }

    private fun launchOutside(now: Long, area: BuilderZombiesArea, mayReroute: Boolean = true): Boolean {
        // One parachute at a time. Never replace a teammate's still-unclaimed crate.
        if (drops.any { it.crate == null }) return false
        val locations = area.dropLocations()
        repeat(locations.size) {
            val index = dropCursor % locations.size
            dropCursor = index + 1
            val location = locations[index]
            if (drops.none { it.location == location }) {
                launch(location, now, mayReroute)
                return true
            }
        }
        return false
    }

    private fun launch(location: Location, now: Long, mayReroute: Boolean = false) {
        drops += Drop(location, ZombiesAirdropVisual(displays, matchId, location, now, outdoors = builderArea != null),
            mayReroute)
        viewers().forEach { it.sendEventMessage(locale.render("zombies.field.drop-incoming", it)) }
    }

    fun interact(player: Player, now: Long): Boolean {
        if (!standing(player)) return false
        val eye = player.eyeLocation
        val from = eye.toVector()
        val direction = eye.direction
        val drop = drops.asSequence().filter { now < it.expiresAt && it.expiresAt != Long.MAX_VALUE }
            .filter { it.location.distanceSquared(eye) < 36.0 }
            .mapNotNull { drop ->
                val center = drop.location.toVector()
                val hit = BoundingBox.of(center.clone().add(Vector(0.0, .4, 0.0)), .55, .5, .55)
                    .rayTrace(from, direction, 5.0)?.hitPosition ?: return@mapNotNull null
                val distance = hit.distance(from)
                if (obstructed(eye, direction, distance)) return@mapNotNull null
                drop to distance
            }.minByOrNull { it.second }?.first ?: return false
        if (!drop.claimed.add(player.uniqueId)) return true
        if (claim(player)) {
            drop.shown.remove(player.uniqueId)
            drop.crate?.hideFrom(player)
            if (guides[player.uniqueId]?.landing == drop.location) guides.remove(player.uniqueId)?.close()
            player.sendEventMessage(locale.render("zombies.field.drop-claimed", player))
        } else drop.claimed.remove(player.uniqueId)
        return true
    }

    fun isPlaced(owner: UUID, gear: ZombiesGear): Boolean = when (gear) {
        ZombiesGear.TURRET -> owner in turrets
        ZombiesGear.WALL, ZombiesGear.WIRE -> owner in barriers
        else -> false
    }

    fun blocksStep(at: Location, next: Location): Boolean = builderArea != null && barriers.values.any {
        it.kind == ZombiesGear.WALL && BuilderZombiesPads.crosses(at, next, it.location)
    }

    internal fun breakingWall(at: Location): Boolean = builderArea != null && barriers.values.any {
        it.kind == ZombiesGear.WALL && BuilderZombiesPads.touching(at, it.location)
    }

    fun perform(player: Player, gear: ZombiesGear, now: Long, consumeItem: (() -> Boolean)? = null): Boolean {
        if (!standing(player) || (consumeItem == null && !director.canBuyGear(player.uniqueId, gear))) return false
        if (builderArea != null && gear !in BUILDER_GEAR) return false
        // Only commit the purchase or consume an already-crafted item after validating the aim.
        val spend = consumeItem ?: { director.buyGear(player.uniqueId, gear) }
        return when (gear) {
            ZombiesGear.BENCH -> consumeItem == null && spend()
            ZombiesGear.WIRE, ZombiesGear.WALL, ZombiesGear.TURRET -> place(player, gear, spend)
            ZombiesGear.FRAG, ZombiesGear.SMOKE -> throwCharge(player, gear, now, spend)
            ZombiesGear.HE, ZombiesGear.AP -> fireTurret(player, gear, now, spend)
        }
    }

    private fun place(player: Player, kind: ZombiesGear, spend: () -> Boolean): Boolean {
        val owner = player.uniqueId
        val placements = if (kind == ZombiesGear.TURRET) turrets else barriers
        if (owner in placements) return false
        val point = (if (pads == null) arenaPlacement(player) else pads.target(player, kind)) ?: return false
        val model = if (pads == null) GearModel.ARENA else GearModel.FIELD
        val visual = ZombiesGearVisual(displays, point, kind, model)
        val seat = if (builderArea != null && kind == ZombiesGear.TURRET)
            BuilderTurretSeat(plugin, player, point, visual, locale, viewers()) else null
        if (seat?.valid == false || !spend()) {
            seat?.close()
            visual.close()
            return false
        }
        val durability = when (kind) {
            ZombiesGear.TURRET -> TurretLevel.I.magazine
            ZombiesGear.WIRE -> 12
            else -> 24
        }
        placements[owner] = Placement(kind, point, visual, durability, director.completedWaves, seat = seat)
        pads?.installed(owner, point)
        visual.showTo(viewers())
        if (seat != null) player.sendEventActionBar(locale.render("zombies.field.turret-mount", player, ZombiesHudIcons.turretControls))
        if (pads != null && sounds()) playSound(point, Sound.BLOCK_IRON_TRAPDOOR_CLOSE, .55f, 1.15f)
        return true
    }

    private fun arenaPlacement(player: Player): Location? {
        val eye = player.eyeLocation
        val direction = eye.direction
        val hit = world.rayTraceBlocks(eye, direction, 4.75, FluidCollisionMode.NEVER, true) ?: return null
        if (hit.hitBlockFace != org.bukkit.block.BlockFace.UP) return null
        val floor = hit.hitBlock ?: return null
        val point = Location(world, floor.x + .5, floor.y + 1.0, floor.z + .5, player.location.yaw, 0f)
        if (!usableFloor(point) || point.distanceSquared(player.location) < 1.0 ||
            (barriers.values + turrets.values).any { it.location.distanceSquared(point) < 2.25 } ||
            drops.any { it.location.distanceSquared(point) < 1.5 }) return null
        return point
    }

    private fun throwCharge(player: Player, kind: ZombiesGear, now: Long, spend: () -> Boolean): Boolean {
        if (player.uniqueId in charges) return false
        val eye = player.eyeLocation
        val direction = eye.direction
        val range = loadedRange(eye, direction, 12.0)
        if (range <= 0) return false
        val targets = mobs().mapTo(hashSetOf(), Zombie::getUniqueId)
        val hit = world.rayTrace(eye, direction, range, FluidCollisionMode.NEVER, true, .1) { it.uniqueId in targets }
        val impact = hit?.hitPosition?.add(direction.clone().multiply(-.12))?.toLocation(world)
            ?: eye.clone().add(direction.clone().multiply(minOf(10.0, range)))
        // Land on a nearby floor when the throw was aimed into clear air.
        val down = Vector(0, -1, 0)
        val landingRange = loadedRange(impact, down, 5.0)
        val landing = if (landingRange <= 0) impact else world.rayTraceBlocks(impact, down, landingRange, FluidCollisionMode.NEVER, true)
            ?.hitPosition?.add(Vector(0.0, .15, 0.0))?.toLocation(world) ?: impact
        if (!spend()) return false
        charges[player.uniqueId] = Charge(player, kind, eye, landing, now, now + 800)
        if (sounds()) player.playSound(player.location, Sound.ENTITY_SNOWBALL_THROW, .7f, .85f)
        return true
    }

    private fun fireTurret(player: Player, kind: ZombiesGear, now: Long, spend: () -> Boolean): Boolean {
        val turret = turrets[player.uniqueId] ?: return false
        if (turret.location.distanceSquared(player.location) > 16.0 || now < turret.nextUseAt) return false
        val muzzle = turret.location.clone().add(0.0, ZombiesGearVisual.MUZZLE_HEIGHT, 0.0)
        val targets = mobs().mapTo(hashSetOf(), Zombie::getUniqueId)
        val eye = player.eyeLocation
        val aimDirection = eye.direction
        val aimRange = loadedRange(eye, aimDirection, 24.0)
        if (aimRange <= 0) return false
        val aim = world.rayTrace(eye, aimDirection, aimRange, FluidCollisionMode.NEVER, true, .1) { it.uniqueId in targets }
            ?.hitPosition ?: eye.toVector().add(aimDirection.multiply(aimRange))
        val direction = aim.subtract(muzzle.toVector())
        if (direction.lengthSquared() < .25) return false
        val requestedRange = (direction.length() + .3).coerceAtMost(25.0)
        direction.normalize()
        val range = loadedRange(muzzle, direction, requestedRange)
        if (range <= 0) return false
        val hit = world.rayTrace(muzzle, direction, range, FluidCollisionMode.NEVER, true, .1) { it.uniqueId in targets }
        if (!spend()) return false
        turret.nextUseAt = now + turret.level.cooldownMs
        turret.visual.faceShot(direction)
        val impact = hit?.hitPosition?.add(direction.clone().multiply(-.12))?.toLocation(world)
            ?: muzzle.clone().add(direction.clone().multiply(range))
        if (particles()) {
            val distance = impact.distance(muzzle)
            for (step in 1..distance.toInt()) {
                spawnParticle(Particle.SMOKE, muzzle.clone().add(direction.clone().multiply(step)), 1, .04, .04, .04, 0.0)
            }
        }
        if (kind == ZombiesGear.HE) {
            blast(player, impact, 5.0, 36.0)
        } else {
            if (sounds()) playSound(muzzle, Sound.ENTITY_FIREWORK_ROCKET_BLAST, .8f, .7f)
            (hit?.hitEntity as? Zombie)?.let { damage(player, it, 95.0, true) }
        }
        return true
    }

    fun isGunner(player: Player) = turrets[player.uniqueId]?.seat?.occupiedBy(player) == true

    fun board(player: Player, entity: Entity, now: Long): Boolean {
        val area = builderArea ?: return false
        val turret = turrets[player.uniqueId] ?: return false
        val seat = turret.seat ?: return false
        if (!seat.owns(entity) || !standing(player) || !canMount() || blockedByWall(player.eyeLocation, turret.location.clone().add(.0, .5, .0)) ||
            !seat.enter(player, area, now)) return false
        turret.target = null
        return true
    }

    private fun canMount() = director.phase == ZombiesPhase.WAVE || director.phase == ZombiesPhase.INTERMISSION ||
        director.phase == ZombiesPhase.TUNNEL

    fun trigger(player: Player, now: Long) {
        if (director.phase == ZombiesPhase.WAVE && standing(player)) turrets[player.uniqueId]?.seat?.trigger(player, now)
    }

    fun dismount(player: Player) {
        turrets[player.uniqueId]?.seat?.release()
    }

    private fun tickGunner(now: Long, player: Player, turret: Placement, audience: List<Player>, area: BuilderZombiesArea) {
        val eye = player.eyeLocation
        val direction = eye.direction
        val round = requireNotNull(turret.seat).round(now, turret.level, director.phase == ZombiesPhase.WAVE)
        if (round == null) {
            turret.visual.faceShot(direction)
            return
        }
        val pivot = ZombiesGearVisual.gunPivot(turret.location, direction)
        val hit = BuilderTurretAim.trace(area, eye, pivot, mobs(), barriers.values.mapNotNull { it.cover }, TURRET_RANGE)
            ?: return
        val shot = hit.impact.toVector().subtract(pivot.toVector())
        val distance = shot.length()
        if (distance > .03) shot.multiply(1.0 / distance)
        turret.visual.faceShot(if (distance > .03) shot else direction, recoil = true)
        showRound(audience, pivot, shot, distance, hit.impact, round, hit.target != null, player)
        turret.nextUseAt = now + ROUND_MS
        hit.target?.let { damage(player, it, turret.level.shotDamage, false) }
    }

    private fun tickTurrets(now: Long, audience: List<Player>, area: BuilderZombiesArea) {
        // A hit can remove the last enemy, clear the wave and even finish the match synchronously.
        for ((owner, turret) in turrets.toList()) {
            if (turrets[owner] !== turret) continue
            val player = audience.firstOrNull { it.uniqueId == owner && standing(it) }
            if (player != null) turret.seat?.maintain(now, audience)
            if (player == null || !canMount() || turret.seat?.occupiedBy(player) != true) turret.seat?.release()
            else {
                tickGunner(now, player, turret, audience, area)
                continue
            }
            if (director.phase != ZombiesPhase.WAVE) continue
            if (turret.loadedWave != director.wave) {
                turret.loadedWave = director.wave
                turret.durability = turret.level.magazine
                turret.target = null
                turret.nextUseAt = 0
                turret.scanFrom = 0
            }
            if (turret.durability == 0 || now + AIM_MS < turret.nextUseAt) continue
            if (player == null) {
                turret.target = null
                continue
            }
            val pivot = turret.location.clone().add(0.0, ZombiesGearVisual.MUZZLE_HEIGHT, 0.0)
            val target = visibleTarget(turret, pivot, area)
            if (target == null) {
                turret.target = null
                turret.nextUseAt = now + 350
                continue
            }
            val (mob, impact) = target
            val direction = impact.toVector().subtract(pivot.toVector())
            val distance = direction.length()
            direction.multiply(1.0 / distance)
            // Lead with the mount, then check the live target and its entire line of sight again at release.
            if (mob.uniqueId != turret.target) {
                turret.target = mob.uniqueId
                turret.nextUseAt = maxOf(turret.nextUseAt, now + AIM_MS)
            }
            if (now < turret.nextUseAt) {
                turret.visual.faceShot(direction)
                continue
            }
            val round = (turret.level.magazine - turret.durability) % BURST
            turret.nextUseAt = now + if (round == BURST - 1) turret.level.cooldownMs - round * ROUND_MS else ROUND_MS
            turret.durability--
            turret.visual.faceShot(direction, recoil = true)
            showRound(audience, pivot, direction, distance, impact, round, true)
            damage(player, mob, turret.level.shotDamage, false)
            if (turret.durability == 0 && director.phase == ZombiesPhase.WAVE && turrets[owner] === turret) {
                player.sendEventMessage(locale.render("zombies.field.turret-reload", player, ZombiesHudIcons.turretControls))
            }
        }
    }

    private fun showRound(audience: List<Player>, pivot: Location, direction: Vector, distance: Double, impact: Location,
                          round: Int, hit: Boolean, pilot: Player? = null) {
        // Show the flame just beyond the dark muzzle cap, never beyond a point-blank hit.
        fun alongBarrel(offset: Double) = pivot.clone().add(direction.clone().multiply(minOf(offset, (distance - .03).coerceAtLeast(.0))))
        val muzzle = alongBarrel(ZombiesGearVisual.BARREL_LENGTH)
        val flash = alongBarrel(ZombiesGearVisual.BARREL_LENGTH + .125)
        val tracer = if (particles() && distance > .03) Particle.Trail(impact, TRACER, 2) else null
        val audible = sounds()
        for (viewer in audience) {
            val at = viewer.location
            if (at.world !== world) continue
            val distance = at.distanceSquared(muzzle)
            if (audible && distance < SOUND_RANGE * SOUND_RANGE) {
                viewer.playSound(muzzle, TURRET_SOUND, SoundCategory.PLAYERS, SOUND_RANGE / 16f, PITCH[round])
            }
            if (tracer == null) continue
            if (distance < 32.0 * 32.0) {
                val local = if (viewer === pilot) ZombiesGearVisual.gunnerMuzzle(viewer.eyeLocation, impact) else null
                viewer.spawnParticle(Particle.FLAME, local ?: flash, 3, .035, .035, .035, .012)
                viewer.spawnParticle(Particle.TRAIL, local ?: muzzle, 1, .0, .0, .0, .0, tracer)
            }
            if (hit && at.distanceSquared(impact) < 32.0 * 32.0) {
                viewer.spawnParticle(Particle.CRIT, impact, 4, .11, .13, .11, .12)
            }
        }
    }

    /** The map ray cannot see the three-block barricade built by a survivor. */
    internal fun blockedByWall(from: Location, to: Location): Boolean {
        if (builderArea == null || barriers.isEmpty()) return false
        val origin = from.toVector()
        val direction = to.toVector().subtract(origin)
        val distance = direction.length()
        return distance > .0001 && barriers.values.any { it.cover?.rayTrace(origin, direction, distance) != null }
    }

    private fun visibleTarget(turret: Placement, pivot: Location, area: BuilderZombiesArea): Pair<Zombie, Location>? {
        // Only the owning match supplies candidates. Do not query nearby world entities or load distant chunks.
        fun inRange(point: Location) =
            point.world === world && point.distanceSquared(pivot) in .01..(TURRET_RANGE * TURRET_RANGE)
        fun visible(point: Location) = !blockedByWall(pivot, point) && area.clearLine(pivot, point)

        val living = mobs()
        var probes = 5
        val locked = turret.target?.let { id -> living.firstOrNull { it.uniqueId == id } }
        if (locked != null) {
            val point = locked.eyeLocation
            if (inRange(point)) {
                if (visible(point)) return locked to point
                probes--
            }
        }
        // Only sort the remaining candidates on loss of the lock. Continue past a covered front row.
        val targets = living.mapNotNull { mob ->
            if (mob === locked) return@mapNotNull null
            mob.eyeLocation.takeIf(::inRange)?.let { mob to it }
        }.sortedBy { it.second.distanceSquared(pivot) }
        repeat(minOf(targets.size, probes)) {
            val index = turret.scanFrom % targets.size
            val target = targets[index]
            if (visible(target.second)) {
                turret.scanFrom = 0
                return target
            }
            turret.scanFrom = index + 1
        }
        return null
    }

    fun tick(now: Long, heldGear: ((Player) -> ZombiesGear?)? = null) {
        val audience = viewers()
        pads?.tick(audience) { player ->
            if (standing(player) && !isGunner(player) && (director.phase == ZombiesPhase.WAVE || director.phase == ZombiesPhase.INTERMISSION))
                heldGear?.invoke(player)?.takeUnless { isPlaced(player.uniqueId, it) }
            else null
        }
        if (hasPendingDrop() || guides.isNotEmpty()) tickDrops(now, audience)
        if (barriers.isNotEmpty() || clouds.isNotEmpty()) tickDefense(now, audience)
        turrets.values.forEach {
            it.visual.settleBarrel()
            it.visual.showTo(audience)
        }
        if (builderArea != null && turrets.isNotEmpty()) {
            tickTurrets(now, audience, builderArea)
        }
        val fired = charges.values.filter { now >= it.fuseAt }.toList()
        fired.forEach { charges.remove(it.player.uniqueId) }
        for (charge in fired) {
            if (!standing(charge.player)) continue
            if (charge.kind == ZombiesGear.FRAG) blast(charge.player, charge.impact, 3.0, 26.0)
            else clouds += Smoke(charge.impact, now + 8_000)
        }
        if (particles()) charges.values.forEach { charge ->
            val fraction = ((now - charge.thrownAt).toDouble() / (charge.fuseAt - charge.thrownAt)).coerceIn(0.0, 1.0)
            val point = charge.origin.clone().add(charge.impact.toVector().subtract(charge.origin.toVector()).multiply(fraction))
                .add(0.0, 3.0 * fraction * (1 - fraction), 0.0)
            spawnParticle(Particle.CRIT, point, 2, .05, .05, .05, 0.0)
        }
    }

    private fun tickDrops(now: Long, audience: List<Player>) {
        drops.removeIf { drop ->
            if (drop.expiresAt == Long.MAX_VALUE && drop.visual.tick(now, audience)) {
                if (builderArea != null && drop.location !in builderArea.dropLocations()) {
                    // A builder may have covered the pad or a neighbouring chunk may have unloaded mid-flight.
                    remove(drop)
                    if (drop.mayReroute && audience.isNotEmpty()) {
                        queuedDrops += QueuedDrop(now + 5_000L, mayReroute = false)
                    }
                    return@removeIf true
                }
                drop.expiresAt = now + if (builderArea == null) 15_000L else 30_000L
                drop.crate = displays.spawnBlock(drop.location.clone().add(-.5, 0.0, -.5), Material.BARREL.createBlockData()).apply {
                    brightness = Display.Brightness(15, 15)
                    isGlowing = true
                    isVisibleByDefault = false
                    if (builderArea != null) {
                        glowColorOverride = SUPPLIES
                        viewRange = 1.4f
                    }
                }
                val key = if (builderArea == null) "zombies.field.drop-ready" else "zombies.field.drop-yard"
                audience.forEach { it.sendEventMessage(locale.render(key, it)) }
                nextGuideUpdate = 0L
                if (sounds()) playSound(drop.location, Sound.BLOCK_BARREL_OPEN, .8f, .8f)
            }
            drop.crate?.let { crate ->
                drop.shown.removeIf { id ->
                    if (audience.any { it.uniqueId == id }) false else {
                        crate.hideFrom(id)
                        guides.remove(id)?.close()
                        true
                    }
                }
                for (player in audience) {
                    if (player.uniqueId !in drop.claimed && drop.shown.add(player.uniqueId)) crate.showTo(player)
                }
            }
            val expired = now >= drop.expiresAt || audience.isEmpty() || audience.all { it.uniqueId in drop.claimed }
            if (expired) remove(drop)
            expired
        }

        if (builderArea == null) return
        if (audience.isEmpty()) queuedDrops.clear()
        if (queuedDrops.isNotEmpty() && now >= nextDropAttempt) {
            queuedDrops.removeAll { it.deadline <= now }
            val next = queuedDrops.firstOrNull()
            if (next != null && launchOutside(now, builderArea, next.mayReroute)) queuedDrops.removeFirst()
            nextDropAttempt = now + 500
        }
        if (now < nextGuideUpdate) return
        nextGuideUpdate = now + 1_000
        // A single personal marker leads to the nearest unclaimed delivery, even with multiple waves outside.
        for (player in audience) {
            val id = player.uniqueId
            val at = player.location
            val nearest = if (standing(player)) drops.asSequence().filter { it.crate != null && id !in it.claimed }
                .minByOrNull { it.location.distanceSquared(at) } else null
            if (guides[id]?.landing != nearest?.location) guides.remove(id)?.close()
            if (nearest != null) guides.getOrPut(id) {
                ZombiesDropGuide(displays, locale, nearest.location, player)
            }.update(player, nearest.expiresAt - now)
        }
    }

    private fun tickDefense(now: Long, audience: List<Player>) {
        val living = mobs()
        val smokeFrame = particles() && now >= nextSmokeFrame
        if (smokeFrame) nextSmokeFrame = now + 400
        clouds.removeIf { now >= it.expiresAt }
        clouds.forEach { cloud ->
            if (smokeFrame) spawnParticle(Particle.CAMPFIRE_COSY_SMOKE, cloud.center, 5, .85, .15, .85, .005)
            living.filter { it.location.distanceSquared(cloud.center) <= 9.0 }.forEach {
                it.addPotionEffect(PotionEffect(PotionEffectType.SLOWNESS, 10, 2, false, false))
            }
        }
        barriers.values.removeIf { barrier ->
            barrier.visual.showTo(audience)
            val nearby = living.filter {
                if (builderArea == null) it.location.distanceSquared(barrier.location) <= 2.25
                else BuilderZombiesPads.touching(it.location, barrier.location)
            }
            if (builderArea == null || barrier.kind == ZombiesGear.WIRE) nearby.forEach {
                it.addPotionEffect(PotionEffect(PotionEffectType.SLOWNESS, 8,
                    if (barrier.kind == ZombiesGear.WALL) 9 else 3, false, false))
            }
            if (builderArea != null && nearby.isEmpty()) barrier.nextUseAt = 0
            if (builderArea != null && nearby.isNotEmpty() && barrier.nextUseAt == 0L) barrier.nextUseAt = now + 1_000
            if (nearby.isNotEmpty() && now >= barrier.nextUseAt) {
                barrier.nextUseAt = now + 1000
                barrier.durability--
            }
            if (barrier.durability > 0) false else {
                barrier.visual.close()
                if (sounds()) playSound(barrier.location, Sound.BLOCK_STONE_BREAK, .65f, .8f)
                true
            }
        }
    }

    private fun blast(player: Player, center: Location, radius: Double, maxDamage: Double) {
        if (particles()) spawnParticle(Particle.EXPLOSION, center, 1, 0.0, 0.0, 0.0, 1.0)
        if (sounds()) playSound(center, Sound.ENTITY_GENERIC_EXPLODE, .65f, 1.1f)
        for (mob in mobs()) {
            val delta = mob.eyeLocation.toVector().subtract(center.toVector())
            val distance = delta.length()
            if (distance > radius || distance > .03 && obstructed(center, delta.normalize(), distance)) continue
            damage(player, mob, maxDamage * (1 - .6 * distance / radius), false)
        }
    }

    private fun usableFloor(point: Location): Boolean {
        if (builderArea != null) return builderArea.usableFloor(point)
        if (!world.isChunkLoaded(point.blockX shr 4, point.blockZ shr 4)) return false
        val block = point.block
        return block.isPassable && block.getRelative(0, 1, 0).isPassable && block.getRelative(0, -1, 0).type.isSolid
    }

    private fun loadedRange(start: Location, direction: Vector, distance: Double): Double =
        builderArea?.loadedRange(start, direction, distance) ?: distance

    private fun obstructed(start: Location, direction: Vector, distance: Double): Boolean =
        loadedRange(start, direction, distance) < distance ||
            world.rayTraceBlocks(start, direction, distance, FluidCollisionMode.NEVER, true) != null

    private fun playSound(at: Location, sound: Sound, volume: Float, pitch: Float) {
        if (builderArea == null) world.playSound(at, sound, volume, pitch)
        else viewers().forEach { it.playSound(at, sound, volume, pitch) }
    }

    private fun spawnParticle(particle: Particle, at: Location, count: Int, x: Double, y: Double, z: Double, speed: Double) {
        if (builderArea == null) world.spawnParticle(particle, at, count, x, y, z, speed)
        else viewers().forEach { it.spawnParticle(particle, at, count, x, y, z, speed) }
    }

    fun disconnect(player: Player) {
        guides.remove(player.uniqueId)?.close()
        drops.forEach {
            if (it.shown.remove(player.uniqueId)) it.crate?.hideFrom(player)
        }
        pads?.forget(player.uniqueId)
        barriers.remove(player.uniqueId)?.visual?.close()
        turrets.values.forEach { it.seat?.forget(player) }
        turrets.remove(player.uniqueId)?.let {
            it.seat?.close()
            it.visual.close()
        }
        charges.remove(player.uniqueId)
    }

    override fun close() {
        pads?.close()
        drops.forEach(::remove)
        drops.clear()
        scheduledWaves.clear()
        queuedDrops.clear()
        guides.values.forEach(ZombiesDropGuide::close)
        guides.clear()
        (barriers.values + turrets.values).forEach {
            it.seat?.close()
            it.visual.close()
        }
        barriers.clear()
        turrets.clear()
        charges.clear()
        clouds.clear()
    }

    private fun remove(drop: Drop) {
        drop.visual.close()
        drop.crate?.remove()
        guides.values.removeIf { guide ->
            if (guide.landing != drop.location) false else {
                guide.close()
                true
            }
        }
    }

    private companion object {
        const val AIM_MS = 100L
        const val ROUND_MS = 200L
        const val BURST = 3
        const val TURRET_RANGE = 30.0
        const val SOUND_RANGE = 40f
        val TURRET_SOUND = FirearmSoundPreset.ORIGINAL.soundKey(TttFirearmCatalog.specs.getValue(FirearmId.RPL_20))
        val PITCH = floatArrayOf(.96f, 1.04f, .91f)
        val TRACER = Color.fromRGB(0xFFBD54)
        val SUPPLIES = Color.fromRGB(0x69E7EE)
        val BUILDER_GEAR = setOf(ZombiesGear.TURRET, ZombiesGear.WALL, ZombiesGear.WIRE, ZombiesGear.FRAG)
        val DROP_Z = listOf(-18, -17, -16, 7)
    }
}
