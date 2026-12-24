package ru.ruscrafting.events.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.title.Title
import net.kyori.adventure.util.TriState
import org.bukkit.FluidCollisionMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.World
import org.bukkit.attribute.Attribute
import org.bukkit.entity.Display
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.entity.Zombie
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import org.bukkit.potion.PotionEffect
import org.bukkit.potion.PotionEffectType
import ru.arc.core.LifecycleTaskScope
import ru.arc.paper.display.PacketTextDisplay
import ru.arc.paper.display.PaperPacketDisplays
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.domain.*
import java.time.Duration
import java.util.UUID
import java.util.function.Consumer
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** One arena lease owns every mob, local point and recovery. Native deaths never mint drops or external rewards. */
class ZombiesAdventure(
    private val plugin: Plugin,
    private val locale: ArcEventsLocale,
    private val items: TttItems,
    private val firearms: TttFirearms,
    rules: ZombiesRules,
    private val matchId: UUID,
    private val world: World,
    roster: List<Player>,
    private val active: () -> Boolean,
    private val isAlive: (UUID) -> Boolean,
    private val revivePlayer: (Player) -> Unit,
    private val hurt: (Player, Double) -> Unit,
    private val killed: (UUID) -> Unit,
    private val complete: (Boolean) -> Unit,
    private val clearWeaponState: (UUID) -> Unit,
    private val displays: PaperPacketDisplays,
    private val sounds: () -> Boolean,
    private val particles: () -> Boolean,
    private val clock: () -> Long,
    private val builderArea: BuilderZombiesArea? = null,
) : AutoCloseable {
    private data class Enemy(val mob: Zombie, val kind: ZombieKind, var health: Double,
        var lastPosition: Location, var movedAt: Long, var attackAt: Long = 0, var feedbackAt: Long = 0, var slam: Location? = null,
        var slamAt: Long = 0, var ingress: ZombiesArenaGenerator.Companion.Window? = null)
    private data class Rescue(val rescuer: UUID, val beganAt: Long)
    private data class Spawn(val location: Location, val window: ZombiesArenaGenerator.Companion.Window? = null)
    val director = ZombiesDirector(roster.mapTo(linkedSetOf(), Player::getUniqueId), rules, clock(), tunnel = builderArea != null)
    val fieldGearEnabled: Boolean get() = director.fieldGearEnabled
    private val roster = roster.associateBy(Player::getUniqueId)
    private val matchKey = NamespacedKey(plugin, "zombies_match")
    private val enemies = linkedMapOf<UUID, Enemy>()
    private val signs = mutableListOf<PacketTextDisplay>()
    private val downLocations = mutableMapOf<UUID, Location>()
    private val rescues = mutableMapOf<UUID, Rescue>()
    private val protectedUntil = mutableMapOf<UUID, Long>()
    private val damagedAt = mutableMapOf<UUID, Long>()
    private val knifeAt = mutableMapOf<UUID, Long>()
    private val effects = LifecycleTaskScope()
    private val barricades = if (builderArea == null) ZombiesBarricades(world, locale, this.roster.values, displays, ::standing,
        ::belongsTo, { enemies.values.map { it.mob } }, { damagedAt[it] ?: Long.MIN_VALUE }, sounds, particles) else null
    private val mysteryBox = if (builderArea == null) ZombiesMysteryBox(plugin, locale, firearms, matchId, world,
        this.roster.values, director, displays, ::standing, ::belongsTo, ::receiveWeapon, sounds) else null
    private val field = ZombiesField(world, matchId, director, displays, locale, ::standing,
        { this.roster.values.filter(::belongsTo) },
        { enemies.values.map(Enemy::mob).filter(::enemyPresent) },
        ::hitFromGear, ::claimAirdrop, sounds, particles, builderArea)
    private val tunnel = builderArea?.let { ZombiesTunnel(it, displays, director) }
    private val defending get() = builderArea?.defending == true
    private var closed = false
    private var signalled = false
    private var spawnCursor = 0
    private var blockedSince: Long? = null

    fun start() {
        check(!closed && active())
        if (builderArea == null) {
            // Only this dedicated, marker-bound world can contain our stale nonpersistent actors.
            world.entities.filter { TAG in it.scoreboardTags }.forEach(Entity::remove)
            barricades?.start()
            mysteryBox?.start()
        } else {
            check(builderArea.ready()) { "Zombies practice floor is no longer available" }
        }
        roster.values.forEach(::equip)
        if (builderArea == null) {
            ZombiesArenaGenerator.STATIONS.filterKeys { it != ZombiesOffer.MYSTERY }.forEach { (offer, x) ->
                val owner = roster.values.first()
                signs += displays.spawnText(Location(world, x + .5, 67.0, -21.4),
                    locale.render("zombies.station.${offer.name.lowercase()}", owner)).apply {
                    billboard = Display.Billboard.CENTER
                    brightness = Display.Brightness(15, 15)
                    isShadowed = true
                    lineWidth = 240
                    viewRange = .8f
                    isVisibleByDefault = false
                    roster.values.forEach(::showTo)
                }
            }
        }
        effects.runTimer(2L, 2L) { tickEffects() }
    }

    internal fun tickEffects() {
        if (closed || !active()) return
        try {
            val now = clock()
            mysteryBox?.tick(now)
            barricades?.tick(now)
            if (fieldGearEnabled) field.tick(now)
            if (builderArea != null && director.phase == ZombiesPhase.WAVE) moveBuilderMobs(builderArea)
        } catch (failure: Exception) {
            plugin.logger.log(java.util.logging.Level.SEVERE, "Zombies world interaction failed for match $matchId", failure)
            close()
            if (!signalled) { signalled = true; complete(false) }
        }
    }

    fun belongsTo(player: Player): Boolean = !closed && active() && player.isOnline && player.world.uid == world.uid &&
        director.players[player.uniqueId]?.status?.let { it != ZombiesStatus.LEFT } == true &&
        (builderArea?.contains(player.location) != false)

    fun ownsBuilderMob(entity: Entity): Boolean = builderArea != null && enemies[entity.uniqueId]?.mob === entity

    private fun enemyPresent(mob: Zombie) = mob.isValid && !mob.isDead && mob.world.uid == world.uid &&
        builderArea?.contains(mob.location) != false

    private fun standing(player: Player) = belongsTo(player) && isAlive(player.uniqueId) &&
        director.players[player.uniqueId]?.status == ZombiesStatus.ALIVE

    fun tick() {
        if (closed || !active()) return
        val now = clock()
        val before = director.phase
        director.tick(now)
        if (director.phase in setOf(ZombiesPhase.WON, ZombiesPhase.LOST)) {
            finish()
            return
        }
        if (before != director.phase && director.phase == ZombiesPhase.WAVE) {
            if (defending && director.wave == 1) {
                signs.forEach { it.remove() }
                signs.clear()
            }
            roster.values.filter(::belongsTo).forEach { player ->
                val values = values(player)
                // The opening countdown already introduced wave one and its first objective.
                if (defending || director.wave > 1 || director.rules.difficulty == ZombiesDifficulty.INSANE) {
                    val subtitle = when {
                        director.rules.difficulty == ZombiesDifficulty.INSANE -> "zombies.field.boss-warning"
                        director.bruteWave -> "zombies.brute-warning"
                        else -> "zombies.wave-subtitle"
                    }
                    player.showTitle(Title.title(locale.render("zombies.wave-title", player, values),
                    locale.render(subtitle, player, values),
                    Title.Times.times(Duration.ofMillis(100), Duration.ofSeconds(2), Duration.ofMillis(300))))
                }
                if (sounds()) player.playSound(player.location, Sound.BLOCK_BEACON_ACTIVATE, .65f, .65f)
            }
        }
        updateDowned(now)
        if (finish()) return
        val survivors = roster.values.filter(::standing)
        if (director.phase == ZombiesPhase.TUNNEL) {
            tickTunnel(survivors, now)
            if (closed) return
        }
        if (director.phase == ZombiesPhase.WAVE) {
            builderArea?.refreshRoutes(survivors.map(Player::getLocation))
            for (slot in 0 until (survivors.size + 1).coerceAtMost(4)) {
                if (director.pending == 0 || director.alive >= director.rules.maximumAlive) break
                val spawn = spawnLocation(survivors) ?: break
                val kind = director.spawn() ?: break
                try { spawnAt(kind, spawn, now) } catch (failure: Exception) {
                    plugin.logger.log(java.util.logging.Level.SEVERE, "Could not spawn a Zombies actor for match $matchId", failure)
                    close()
                    if (!signalled) { signalled = true; complete(false) }
                    return
                }
            }
            // A builder can close the only passage after countdown. Never keep an empty wave waiting.
            if (builderArea != null && director.pending > 0 && enemies.isEmpty() && survivors.isNotEmpty()) {
                val since = blockedSince ?: now.also { blockedSince = it }
                if (now - since >= BLOCKED_MS) return abortBlockedWave()
            } else blockedSince = null
            for (entry in enemies.values.toList()) {
                if (director.phase != ZombiesPhase.WAVE) break
                val mob = entry.mob
                if (!enemyPresent(mob)) {
                    if (enemies.remove(mob.uniqueId) != null) {
                        mob.remove()
                        removeEnemy(entry.kind, null, now)
                    }
                    continue
                }
                val target = survivors.minByOrNull { it.location.distanceSquared(mob.location) }
                if (builderArea == null && mob.target?.uniqueId != target?.uniqueId) mob.target = target
                if (target == null) continue
                entry.ingress?.let { window ->
                    if (barricades?.entering(mob, window, now) != true) {
                        entry.ingress = null
                        entry.lastPosition = mob.location
                        entry.movedAt = now
                    }
                }
                if (entry.ingress != null) continue
                if (mob.location.distanceSquared(entry.lastPosition) > .16) {
                    entry.lastPosition = mob.location
                    entry.movedAt = now
                } else if (now - entry.movedAt >= BLOCKED_MS && needsRelocation(mob, target)) {
                    val replacement = spawnLocation(survivors)
                    if (replacement != null && mob.teleport(replacement.location)) {
                        entry.ingress = replacement.window
                        entry.lastPosition = replacement.location
                        entry.movedAt = now
                        entry.slam = null
                    } else if (builderArea != null && enemies.values.none { it !== entry && builderArea.hasRoute(it.mob.location) }) {
                        return abortBlockedWave()
                    }
                    continue
                }
                if (entry.kind in HEAVIES) tickBrute(entry, survivors, target, now)
                else if (now >= entry.attackAt && mob.location.distanceSquared(target.location) <= 3.2 && canSee(mob, target)) {
                    entry.attackAt = now + 1000
                    mob.swingMainHand()
                    val base = 2.5 + (if (fieldGearEnabled) director.wave.coerceAtMost(24) else director.wave) * .25
                    damagePlayer(target, base * if (entry.kind == ZombieKind.STRONG) 1.65 else 1.0, now)
                }
            }
        }
        survivors.forEach { player ->
            if (now - (damagedAt[player.uniqueId] ?: 0) >= 6000) {
                val maximum = player.getAttribute(Attribute.MAX_HEALTH)?.value ?: 20.0
                player.health = (player.health + 2).coerceAtMost(maximum)
            }
        }
        finish()
    }

    private fun tickTunnel(survivors: List<Player>, now: Long) {
        if (survivors.isEmpty()) return
        val area = requireNotNull(builderArea)
        val route = requireNotNull(tunnel)
        if (downLocations.isEmpty() && survivors.all { area.outsideTunnel(it.location) }) {
            check(director.reachCourtyard(now))
            area.beginDefense(survivors.map(Player::getLocation))
            clearTunnel()
            roster.values.filter(::belongsTo).forEach { player ->
                signs += displays.spawnText(area.point(41, 73, -32), locale.render("zombies.tunnel.defense", player)).apply {
                    isVisibleByDefault = false
                    billboard = Display.Billboard.CENTER
                    brightness = Display.Brightness(15, 15)
                    viewRange = 1f
                    isShadowed = true
                    showTo(player)
                }
                player.showEventOpening(locale.render("zombies.tunnel.defense", player),
                    locale.render("zombies.tunnel.build", player))
            }
            return
        }
        route.update(survivors) { point -> spawn(ZombieKind.WALKER, point, null, now) }
        // Sentries hold their posts. Walking past one within arm's reach is dangerous.
        for (enemy in enemies.values.toList()) {
            if (!enemyPresent(enemy.mob)) {
                enemies.remove(enemy.mob.uniqueId)
                enemy.mob.remove()
                continue
            }
            if (now < enemy.attackAt) continue
            val victim = survivors.firstOrNull { standing(it) && it.location.distanceSquared(enemy.mob.location) <= 3.2 &&
                canSee(enemy.mob, it) } ?: continue
            enemy.attackAt = now + 1000
            enemy.mob.swingMainHand()
            damagePlayer(victim, 2.5, now)
            if (closed) return
        }
    }

    private fun clearTunnel() {
        tunnel?.close()
        enemies.values.forEach { it.mob.remove() }
        enemies.clear()
    }

    private fun needsRelocation(mob: Zombie, target: Player): Boolean {
        if (mob.location.distanceSquared(target.location) > 9) return true
        // Even the last actor, two blocks away behind a sealed wall, must have a way to the party.
        return builderArea != null && (!builderArea.hasRoute(mob.location) || !canSee(mob, target))
    }

    private fun abortBlockedWave() {
        plugin.logger.severe("ArcEvents Zombies match $matchId has no reachable approach in ${world.name} wave=${director.wave}")
        close()
        if (!signalled) { signalled = true; complete(false) }
    }

    private fun spawnLocation(players: List<Player>): Spawn? {
        if (players.isEmpty()) return null
        if (builderArea != null) {
            val positions = builderArea.spawnLocations(players.map(Player::getLocation), defense = defending).filter { point ->
                enemies.values.none { enemy -> enemyPresent(enemy.mob) && enemy.mob.location.distanceSquared(point) < 1.44 }
            }
            return positions.takeIf { it.isNotEmpty() }?.let { Spawn(it[spawnCursor++ % it.size]) }
        }
        val options = ZombiesArenaGenerator.WINDOWS.map { window ->
            val point = ZombiesBarricades.spawnCoordinates(window)
            Spawn(Location(world, point[0], point[1], point[2]), window)
        }.filter { (point) -> world.isChunkLoaded(point.blockX shr 4, point.blockZ shr 4) && point.block.isPassable &&
                point.block.getRelative(0, 1, 0).isPassable && point.block.getRelative(0, -1, 0).type.isSolid }
            .sortedByDescending { (point) -> players.minOf { it.location.distanceSquared(point) } }
            .filter { (point) -> players.all { it.location.distanceSquared(point) >= 64 } }.take(3)
        return options.takeIf { it.isNotEmpty() }?.let { it[spawnCursor++ % it.size] }
    }

    private fun spawnAt(kind: ZombieKind, position: Spawn, now: Long) {
        val (point, window) = position
        // The boss is wider than the ingress. Its lane starts on the arena side of the window.
        if (kind == ZombieKind.BOSS && window != null) {
            val interior = Location(world, window.x + .5 + window.inwardX * 3, 65.0,
                window.z + .5 + window.inwardZ * 3)
            if (interior.block.isPassable && interior.block.getRelative(0, 1, 0).isPassable &&
                interior.block.getRelative(0, 2, 0).isPassable) {
                spawn(kind, interior, null, now)
                return
            }
        }
        spawn(kind, point, window, now)
    }

    private fun spawn(kind: ZombieKind, point: Location, window: ZombiesArenaGenerator.Companion.Window?, now: Long) {
        val setup = Consumer<Zombie> { zombie ->
            zombie.addScoreboardTag(TAG)
            zombie.persistentDataContainer.set(matchKey, PersistentDataType.STRING, matchId.toString())
            zombie.isPersistent = false
            zombie.removeWhenFarAway = false
            zombie.setCanPickupItems(false)
            zombie.isInvulnerable = true
            zombie.setAdult()
            zombie.setShouldBurnInDay(false)
            if (fieldGearEnabled || builderArea != null) zombie.setCanBreakDoors(false)
            if (builderArea != null) {
                // Spawn hidden and inert before Paper starts tracking or ticking the actor.
                zombie.setAI(false)
                zombie.isAware = false
                zombie.setGravity(false)
                zombie.setNoPhysics(true)
                zombie.isCollidable = false
                zombie.isSilent = true
                zombie.isVisibleByDefault = false
                zombie.despawnInPeacefulOverride = TriState.FALSE
            }
            zombie.getAttribute(Attribute.ATTACK_DAMAGE)?.baseValue = 0.0
            zombie.getAttribute(Attribute.MOVEMENT_SPEED)?.baseValue = movementSpeed(kind)
            if (kind in HEAVIES || kind == ZombieKind.ARMORED) {
                zombie.equipment.helmet = ItemStack(Material.IRON_HELMET)
                zombie.equipment.chestplate = ItemStack(Material.IRON_CHESTPLATE)
            }
            val name = when (kind) {
                ZombieKind.BRUTE -> "zombies.brute-name"
                ZombieKind.BOSS, ZombieKind.BLOATER, ZombieKind.STRONG, ZombieKind.ARMORED -> "zombies.field.${kind.name.lowercase()}"
                else -> null
            }
            if (name != null) {
                zombie.getAttribute(Attribute.SCALE)?.baseValue = when (kind) {
                    ZombieKind.BOSS -> 1.55
                    ZombieKind.BRUTE -> 1.45
                    ZombieKind.BLOATER -> 1.16
                    ZombieKind.ARMORED -> 1.0
                    else -> 1.05
                }
                zombie.customName(locale.render(name, roster.values.first()))
                zombie.isCustomNameVisible = true
            }
        }
        // Disable native random equipment in practice so only the designated actors wear armor.
        val mob = if (builderArea == null && !fieldGearEnabled) world.spawn(point, Zombie::class.java, setup) else {
            world.spawn(point, Zombie::class.java, false, setup).also {
                check(it.isValid) { "Zombies practice actor was rejected by the server" }
            }
        }
        enemies[mob.uniqueId] = Enemy(mob, kind, director.health(kind), point, now, ingress = window)
        if (builderArea != null) roster.values.filter(::belongsTo).forEach { it.showEntity(plugin, mob) }
        if (director.phase != ZombiesPhase.TUNNEL && particles()) spawnParticle(Particle.SMOKE, point.clone().add(0.0, .4, 0.0), 8, .3, .4, .3, .02)
    }

    private fun moveBuilderMobs(area: BuilderZombiesArea) {
        val positions = roster.values.filter(::standing).map(Player::getLocation)
        if (positions.isEmpty()) return
        for ((mob, kind) in enemies.values) {
            if (!enemyPresent(mob)) continue
            val at = mob.location
            val target = positions.minBy { it.distanceSquared(at) }
            val slowness = mob.getPotionEffect(PotionEffectType.SLOWNESS)?.let { (it.amplifier + 1) * .15 } ?: 0.0
            area.pursuitStep(at, target, movementSpeed(kind) * 1.25 * (1 - slowness))?.let(mob::teleport)
        }
    }

    private fun movementSpeed(kind: ZombieKind): Double = when (kind) {
        ZombieKind.WALKER, ZombieKind.ARMORED -> WALKER_SPEED
        ZombieKind.RUNNER -> if (director.rules.practice) WALKER_SPEED * 1.5 else .31
        ZombieKind.BRUTE, ZombieKind.BOSS -> .18
        ZombieKind.STRONG -> .24
        ZombieKind.BLOATER -> .19
    }

    private fun canSee(from: LivingEntity, to: LivingEntity): Boolean =
        builderArea?.clearLine(from.eyeLocation, to.eyeLocation) ?: from.hasLineOfSight(to)

    private fun tickBrute(enemy: Enemy, survivors: List<Player>, target: Player, now: Long) {
        val warning = enemy.slam
        if (warning != null) {
            if (now >= enemy.slamAt) {
                enemy.slam = null
                survivors.filter { it.location.distanceSquared(warning) <= 16 && canSee(enemy.mob, it) }
                    .forEach { damagePlayer(it, if (enemy.kind == ZombieKind.BOSS) 14.0 else 10.0, now) }
                if (sounds()) playSound(warning, Sound.ENTITY_GENERIC_EXPLODE, .65f, .8f)
            } else for (i in 0..15) spawnParticle(Particle.FLAME,
                warning.clone().add(cos(i * Math.PI / 8) * 4, .12, sin(i * Math.PI / 8) * 4), 1, 0.0, 0.0, 0.0, 0.0)
        } else if (now >= enemy.attackAt && enemy.mob.location.distanceSquared(target.location) <= 25) {
            enemy.slam = enemy.mob.location.clone()
            enemy.slamAt = now + 2000
            enemy.attackAt = now + 6000
            if (sounds()) playSound(enemy.mob.location, Sound.ENTITY_RAVAGER_ROAR, .6f, .8f)
        }
    }

    private fun damagePlayer(player: Player, damage: Double, now: Long) {
        if (!standing(player) || now < (protectedUntil[player.uniqueId] ?: 0)) return
        damagedAt[player.uniqueId] = now
        stopRescuing(player.uniqueId)
        hurt(player, damage)
    }

    fun down(player: Player) {
        if (!belongsTo(player) || !director.down(player.uniqueId, clock())) return
        stopRescuing(player.uniqueId)
        clearWeaponState(player.uniqueId)
        downLocations[player.uniqueId] = player.location.clone()
        player.health = 1.0
        player.addPotionEffect(PotionEffect(PotionEffectType.GLOWING, 600, 0, false, false))
        val state = director.players.getValue(player.uniqueId)
        message(player, if (state.recoveryAt != null) "zombies.self-revive" else "zombies.downed")
        roster.values.filter { belongsTo(it) && it != player }.forEach {
            message(it, "zombies.teammate-downed", mapOf("player" to Component.text(player.name)))
        }
        finish()
    }

    private fun updateDowned(now: Long) {
        for ((id, state) in director.players) {
            val player = roster[id]?.takeIf(::belongsTo) ?: continue
            if (state.status == ZombiesStatus.WAITING) {
                if (player.gameMode != org.bukkit.GameMode.SPECTATOR) {
                    player.gameMode = org.bukkit.GameMode.SPECTATOR
                    downLocations.remove(id)
                    rescues.remove(id)
                    message(player, "zombies.waiting")
                }
                continue
            }
            if (state.status != ZombiesStatus.DOWNED) continue
            if (state.recoveryAt?.let { now >= it } == true) { revive(player); continue }
            val helper = rescues[id]?.let { roster[it.rescuer] }?.takeIf { canRescue(it, player) }
                ?: roster.values.firstOrNull { canRescue(it, player) }
            if (helper == null) { rescues.remove(id); continue }
            val rescue = rescues[id]?.takeIf { it.rescuer == helper.uniqueId }
                ?: Rescue(helper.uniqueId, now).also { rescues[id] = it }
            if (now >= rescue.beganAt + RESCUE_TIME_MS) revive(player)
        }
    }

    private fun canRescue(helper: Player, target: Player): Boolean = standing(helper) && helper.isSneaking &&
        helper.location.distanceSquared(target.location) <= RESCUE_DISTANCE_SQUARED && canSee(helper, target)

    internal fun rescueHint(helper: Player): Component? {
        val (targetId, rescue) = rescues.entries.firstOrNull { it.value.rescuer == helper.uniqueId } ?: return null
        val target = roster[targetId] ?: return null
        if (director.players[targetId]?.status != ZombiesStatus.DOWNED || !belongsTo(target) || !canRescue(helper, target)) return null
        val remaining = ceil((rescue.beganAt + RESCUE_TIME_MS - clock()) / 1000.0).toInt()
        if (remaining <= 0) return null
        return locale.render("zombies.card-revive", helper,
            mapOf("player" to Component.text(target.name), "seconds" to locale.text(remaining)))
    }

    private fun revive(player: Player) {
        if (!director.revive(player.uniqueId)) return
        restoreStanding(player)
        message(player, "zombies.revived")
    }

    internal fun respawnPoint(): Location? {
        val area = builderArea?.takeIf { it.defending } ?: return null
        val positions = roster.values.filter(::standing).map(Player::getLocation).filter(area::outsideTunnel)
        area.refreshRoutes(positions)
        return area.dropLocations().firstOrNull() ?: positions.firstOrNull()
    }

    private fun restoreStanding(player: Player) {
        downLocations.remove(player.uniqueId)
        rescues.remove(player.uniqueId)
        player.removePotionEffect(PotionEffectType.GLOWING)
        revivePlayer(player)
        if (director.players.getValue(player.uniqueId).vitality) applyVitality(player)
        player.health = player.getAttribute(Attribute.MAX_HEALTH)?.value ?: 20.0
        protectedUntil[player.uniqueId] = clock() + 4000
    }

    fun handleMove(event: PlayerMoveEvent): Boolean {
        val player = event.player
        if (defending && builderArea != null && belongsTo(player) && builderArea.outsideTunnel(event.from) && !builderArea.outsideTunnel(event.to)) {
            event.to = event.from.clone().apply { yaw = event.to.yaw; pitch = event.to.pitch }
            return true
        }
        val at = downLocations[player.uniqueId]
        if ((at == null && rescues.isEmpty()) || !belongsTo(player)) return false
        if (at == null) {
            val to = event.to
            rescues.entries.removeIf { (target, rescue) ->
                rescue.rescuer == player.uniqueId && downLocations[target]?.let { downed ->
                    to.world != downed.world || to.distanceSquared(downed) > RESCUE_DISTANCE_SQUARED
                } == true
            }
            return false
        }
        event.to = at.clone().also { it.yaw = event.to.yaw; it.pitch = event.to.pitch }
        return true
    }

    internal fun stopRescuing(playerId: UUID) {
        rescues.entries.removeIf { it.value.rescuer == playerId }
    }

    fun handleDamage(event: EntityDamageEvent): Boolean {
        val owned = if (builderArea == null) TAG in event.entity.scoreboardTags else ownsBuilderMob(event.entity)
        if (!owned) return false
        event.isCancelled = true
        return true
    }

    fun handleTarget(event: org.bukkit.event.entity.EntityTargetLivingEntityEvent): Boolean {
        if (event.entity.uniqueId !in enemies) return false
        val target = event.target ?: return true
        if (builderArea != null || target !is Player || !standing(target)) event.isCancelled = true
        return true
    }

    fun melee(player: Player, entity: Entity): Boolean {
        val enemy = enemies[entity.uniqueId] ?: return false
        val held = player.inventory.itemInMainHand
        if (standing(player) && enemyPresent(enemy.mob) && player.inventory.heldItemSlot == 1 && items.kind(held) == EventItemKind.ARCADE_KNIFE &&
            items.belongsTo(held, matchId.toString()) && player.location.distanceSquared(entity.location) <= 10 &&
            canSee(player, enemy.mob) && clock() >= (knifeAt[player.uniqueId] ?: 0)) {
            knifeAt[player.uniqueId] = clock() + 700
            damage(player, enemy, 8.0, false)
        }
        return true
    }

    fun isFirearmTarget(player: Player, entity: Entity, expectedMatch: String): Boolean =
        expectedMatch == matchId.toString() && standing(player) && enemies[entity.uniqueId]?.mob?.let {
            it === entity && enemyPresent(it)
        } == true

    fun hitByFirearm(player: Player, entity: Entity, impact: FirearmHit, amount: Double, expectedMatch: String): Boolean {
        if (!isFirearmTarget(player, entity, expectedMatch) || !amount.isFinite() || amount <= 0) return false
        val enemy = enemies.getValue(entity.uniqueId)
        val headshot = impact.position.y >= enemy.mob.eyeLocation.y - .35
        val power = director.players.getValue(player.uniqueId).power
        damage(player, enemy, amount * (1 + power * .35) * if (headshot) 1.75 else 1.0, headshot)
        return true
    }

    private fun hitFromGear(player: Player, mob: Zombie, amount: Double, armorPiercing: Boolean) {
        if (standing(player)) enemies[mob.uniqueId]?.let { damage(player, it, amount, false, armorPiercing) }
    }

    private fun damage(player: Player, enemy: Enemy, amount: Double, headshot: Boolean, armorPiercing: Boolean = false) {
        if (director.phase != ZombiesPhase.WAVE && director.phase != ZombiesPhase.TUNNEL) return
        enemy.health -= if (armorPiercing) amount else amount * enemy.kind.damageTaken
        if (enemy.health <= 0 && enemies.remove(enemy.mob.uniqueId) != null) {
            val at = enemy.mob.location
            enemy.mob.remove()
            val now = clock()
            if (director.phase == ZombiesPhase.WAVE) removeEnemy(enemy.kind, player.uniqueId, now)
            killed(player.uniqueId)
            if (enemy.kind == ZombieKind.BLOATER) burstBloater(at, now)
            else if (particles()) spawnParticle(Particle.ASH, at.add(0.0, .8, 0.0), 8, .25, .45, .25, .02)
            finish()
        } else if (clock() >= enemy.feedbackAt) {
            enemy.feedbackAt = clock() + 80
            enemy.mob.playHurtAnimation(player.location.yaw)
            if (particles()) spawnParticle(Particle.DAMAGE_INDICATOR, enemy.mob.location.add(0.0, 1.0, 0.0), 3, .18, .25, .18, .05)
            if (sounds()) {
                playSound(enemy.mob.location, Sound.ENTITY_ZOMBIE_HURT, .5f, if (enemy.kind == ZombieKind.BRUTE) .65f else 1f)
                if (headshot) player.playSound(player.location, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, .3f, 1.8f)
            }
        }
    }

    private fun removeEnemy(kind: ZombieKind, killer: UUID?, now: Long) {
        director.removeEnemy(kind, killer, now)
        if (director.phase == ZombiesPhase.WAVE) return
        if (director.phase == ZombiesPhase.INTERMISSION) supply()
        if (fieldGearEnabled) {
            field.waveCleared()
            field.drop(now)
        }
    }

    private fun burstBloater(feet: Location, now: Long) {
        val center = feet.clone().add(0.0, .75, 0.0)
        if (particles()) spawnParticle(Particle.EXPLOSION, center, 3, .4, .25, .4, 0.0)
        if (sounds()) playSound(center, Sound.ENTITY_GENERIC_EXPLODE, .7f, 1.3f)
        if (director.phase == ZombiesPhase.WON) return
        roster.values.filter(::standing).forEach { player ->
            val at = player.location.add(0.0, .75, 0.0)
            val delta = at.toVector().subtract(center.toVector())
            val distance = delta.length()
            if (distance <= 2 && (builderArea?.clearLine(center, at) ?: (distance < .03 ||
                    world.rayTraceBlocks(center, delta.normalize(), distance, FluidCollisionMode.NEVER, true) == null))) {
                damagePlayer(player, 7.0, now)
            }
        }
    }

    internal fun canOpenFieldKit(player: Player): Boolean = fieldGearEnabled && standing(player) &&
        director.phase in setOf(ZombiesPhase.INTERMISSION, ZombiesPhase.WAVE)

    internal fun turretProgress(player: Player): TurretProgress? = field.turretProgress(player.uniqueId)

    internal fun fieldGear(player: Player, gear: ZombiesGear): Boolean =
        canOpenFieldKit(player) && field.perform(player, gear, clock())

    internal fun debugGear(player: Player, gear: ZombiesGear): Boolean = fieldGear(player, gear)

    internal fun debugWave(number: Int): Boolean {
        if (!active() || closed || !director.jumpToWave(number, clock())) return false
        blockedSince = null
        clearTunnel()
        return true
    }

    internal fun debugSpawn(kind: ZombieKind): Boolean {
        if (!fieldGearEnabled || !active() || closed) return false
        val position = spawnLocation(roster.values.filter(::standing)) ?: return false
        val now = clock()
        if (director.spawn(kind) == null) return false
        try {
            spawnAt(kind, position, now)
        } catch (failure: Exception) {
            plugin.logger.log(java.util.logging.Level.SEVERE, "Could not spawn a Zombies QA actor for match $matchId", failure)
            close()
            if (!signalled) { signalled = true; complete(false) }
            return false
        }
        return true
    }

    internal fun debugAirdrop(): Boolean = fieldGearEnabled && active() && !closed &&
        director.phase in setOf(ZombiesPhase.WAVE, ZombiesPhase.INTERMISSION) && field.drop(clock(), manual = true)

    internal fun debugGrant(player: Player): Boolean = canOpenFieldKit(player) &&
        director.grantSupplies(player.uniqueId, copper = 24, powder = 30, iron = 8, points = 5000)

    internal fun debugStatus(): String = "difficulty=${director.rules.difficulty.name.lowercase()} " +
        "phase=${director.phase.name.lowercase()} wave=${director.wave}/${director.rules.waves} " +
        "alive=${director.alive} pending=${director.pending} ${field.status()}"

    private fun claimAirdrop(player: Player): Boolean {
        val id = player.uniqueId
        if (!director.canAcceptAirdrop(id)) return false
        val bonus = Random.nextDouble() < .7
        val weapon = if (Random.nextDouble() < .2) ZombiesDirector.MYSTERY_WEAPONS
            .filter { it != director.players.getValue(id).weapon }.random() else null
        if (weapon != null) receiveWeapon(player, weapon, firearms.firearmItem(weapon, player, matchId.toString()))
        if (!director.acceptAirdrop(id, bonus, weapon)) return false
        if (bonus) message(player, "zombies.field.drop-points")
        if (weapon != null) message(player, "zombies.weapon-received",
            mapOf("weapon" to locale.render("weapon.${weapon.name.lowercase()}-name", player)))
        return true
    }

    /** Called only for a main-hand right click; the listener still cancels native inventories and block edits. */
    fun interact(player: Player, location: Location?): Boolean {
        if (!belongsTo(player)) return false
        if (director.phase == ZombiesPhase.TUNNEL && standing(player)) {
            return requireNotNull(tunnel).interact(player, location) {
                message(player, "zombies.tunnel.loot")
                if (sounds()) player.playSound(player.location, Sound.BLOCK_CHEST_OPEN, .7f, 1.15f)
            }
        }
        if (fieldGearEnabled && field.interact(player, clock())) return true
        if (mysteryBox != null && (location?.let(mysteryBox::at) == true || mysteryBox.aimedAt(player))) {
            if (standing(player)) mysteryBox.interact(player, clock())
            return true
        }
        if (location != null && barricades?.at(location) == true) {
            if (standing(player)) barricades.interact(player)
            return true
        }
        return false
    }

    fun mysteryBoxPhase(): String = mysteryBox?.phase() ?: "idle"
    fun barricadeBoards(): List<Int> = barricades?.boardCounts().orEmpty()

    fun stationAt(location: Location): ZombiesOffer? = if (builderArea != null || location.world.uid != world.uid || location.blockY != 65 || location.blockZ != -22) null
        else if (location.blockX in ZombiesArenaGenerator.MYSTERY_CHEST_X) ZombiesOffer.MYSTERY
        else ZombiesArenaGenerator.STATIONS.entries.firstOrNull { it.value == location.blockX }?.key

    fun canTrade(player: Player, offer: ZombiesOffer): Boolean = builderArea == null && standing(player) && player.location.distanceSquared(
        Location(world, ZombiesArenaGenerator.STATIONS.getValue(offer) + .5, 65.5, -21.5)) <= 25

    fun buy(player: Player, expected: ZombiesSurvivor, offer: ZombiesOffer): Boolean {
        if (!canTrade(player, offer) || director.players[player.uniqueId] != expected || !director.canBuy(player.uniqueId, offer)) return false
        if (offer == ZombiesOffer.MYSTERY) return mysteryBox?.open(player, clock()) == true
        if (!director.buy(player.uniqueId, offer)) return false
        when (offer) {
            ZombiesOffer.AMMO -> resupply(player)
            ZombiesOffer.MYSTERY -> error("Mystery purchases must use the world box")
            ZombiesOffer.POWER -> Unit
            ZombiesOffer.VITALITY -> applyVitality(player)
        }
        if (sounds()) player.playSound(player.location, Sound.BLOCK_ANVIL_USE, .45f, 1.3f)
        return true
    }

    private fun applyVitality(player: Player) {
        player.addPotionEffect(PotionEffect(PotionEffectType.HEALTH_BOOST, 36_000, 4, false, false))
        player.health = player.getAttribute(Attribute.MAX_HEALTH)?.value ?: 20.0
    }

    private fun equip(player: Player) {
        player.inventory.setItem(1, items.arcadeKnife(player, matchId.toString()))
        if (fieldGearEnabled) player.inventory.setItem(4, items.zombiesFieldKit(player, matchId.toString()))
        player.inventory.heldItemSlot = 0
        resupply(player)
    }

    private fun receiveWeapon(player: Player, weapon: FirearmId, replacement: ItemStack) {
        val slots = listOf(0, 9, 10, 11, 12)
        val before = slots.associateWith { player.inventory.getItem(it)?.clone() }
        try { resupply(player, replacement, weapon) }
        catch (failure: Exception) {
            before.forEach { (slot, item) -> player.inventory.setItem(slot, item) }
            throw failure
        }
    }

    private fun resupply(player: Player, replacement: ItemStack? = null, weapon: FirearmId? = null) {
        clearWeaponState(player.uniqueId)
        val id = weapon ?: director.players.getValue(player.uniqueId).weapon
        val spec = firearms.spec(id)
        player.inventory.setItem(0, replacement ?: firearms.firearmItem(id, player, matchId.toString()))
        for (slot in 9..12) player.inventory.setItem(slot, null)
        var rounds = spec.magazineSize * 4
        for (slot in 9..12) {
            if (rounds <= 0) break
            val count = minOf(rounds, 64)
            player.inventory.setItem(slot, firearms.ammunition(player, matchId.toString(), count))
            rounds -= count
        }
    }

    private fun supply() {
        roster.values.filter(::belongsTo).forEach { player ->
            restoreStanding(player)
            resupply(player)
            message(player, "zombies.wave-cleared", values(player))
        }
    }

    fun hud(player: Player): Component = barricades?.prompt(player) ?: mysteryBox?.prompt(player, clock()) ?: locale.render(when {
        director.players[player.uniqueId]?.recoveryAt != null -> "zombies.hud-self-revive"
        director.players[player.uniqueId]?.status == ZombiesStatus.DOWNED -> "zombies.hud-downed"
        director.players[player.uniqueId]?.status == ZombiesStatus.WAITING -> "zombies.hud-waiting"
        director.phase == ZombiesPhase.TUNNEL -> if (builderArea?.outsideTunnel(player.location) == true)
            "zombies.tunnel.wait" else "zombies.tunnel.route"
        defending && director.wave == 0 -> "zombies.tunnel.prepare"
        director.phase == ZombiesPhase.INTERMISSION -> "zombies.hud-intermission"
        else -> "zombies.hud-wave"
    }, player, values(player))

    fun secondsRemaining(): Int = ceil((director.nextWaveAt - clock()).coerceAtLeast(0) / 1000.0).toInt()
    fun progress(): Float = when (director.phase) {
        ZombiesPhase.TUNNEL -> 1f
        ZombiesPhase.INTERMISSION -> {
            val duration = if (defending && director.wave == 0) ZombiesDirector.PREPARATION_MS / 1000 else director.rules.intermissionSeconds.toLong()
            (secondsRemaining().toFloat() / duration).coerceIn(0f, 1f)
        }
        else -> ((director.pending + director.alive).toFloat() / director.waveSize.coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    private fun values(player: Player): Map<String, Component> {
        val state = director.players.getValue(player.uniqueId)
        return mapOf("wave" to locale.text(if (director.phase == ZombiesPhase.INTERMISSION) director.wave + 1 else director.wave),
            "total" to locale.text(director.rules.waves), "remaining" to locale.text(director.pending + director.alive),
            "points" to locale.text(state.points), "power" to locale.text(state.power),
            "seconds" to locale.text(if (state.status == ZombiesStatus.DOWNED)
                ceil(((state.recoveryAt ?: state.bleedOutAt ?: clock()) - clock()).coerceAtLeast(0) / 1000.0).toInt() else secondsRemaining()))
    }

    fun disconnect(player: Player, restored: Boolean = false) {
        tunnel?.hide(player)
        signs.forEach { it.hideFrom(player) }
        field.disconnect(player)
        mysteryBox?.cancel(player.uniqueId, technical = false)
        director.disconnect(player.uniqueId)
        stopRescuing(player.uniqueId)
        downLocations.remove(player.uniqueId)
        rescues.remove(player.uniqueId)
        if (!restored) {
            player.removePotionEffect(PotionEffectType.GLOWING)
            player.removePotionEffect(PotionEffectType.HEALTH_BOOST)
        }
        finish()
    }

    private fun finish(): Boolean {
        if (director.phase !in setOf(ZombiesPhase.WON, ZombiesPhase.LOST)) return false
        if (director.phase == ZombiesPhase.WON && field.hasPendingDrop() && roster.values.any(::standing)) return true
        if (!signalled) { signalled = true; complete(director.phase == ZombiesPhase.WON) }
        return true
    }

    private fun message(player: Player, key: String, values: Map<String, Component> = emptyMap()) = player.sendEventMessage(locale.render(key, player, values))

    private fun playSound(at: Location, sound: Sound, volume: Float, pitch: Float) {
        if (builderArea == null) world.playSound(at, sound, volume, pitch)
        else roster.values.filter(::belongsTo).forEach { it.playSound(at, sound, volume, pitch) }
    }

    private fun spawnParticle(particle: Particle, at: Location, count: Int, x: Double, y: Double, z: Double, speed: Double) {
        if (builderArea == null) world.spawnParticle(particle, at, count, x, y, z, speed)
        else roster.values.filter(::belongsTo).forEach { it.spawnParticle(particle, at, count, x, y, z, speed) }
    }

    override fun close() {
        if (closed) return
        closed = true
        effects.close()
        mysteryBox?.close()
        barricades?.close()
        field.close()
        clearTunnel()
        signs.forEach { it.remove() }
        signs.clear()
        roster.values.filter { director.players[it.uniqueId]?.status != ZombiesStatus.LEFT }.forEach { player ->
            player.removePotionEffect(PotionEffectType.GLOWING)
            player.removePotionEffect(PotionEffectType.HEALTH_BOOST)
        }
        downLocations.clear()
        rescues.clear()
    }

    companion object {
        private const val TAG = "arcevents-zombies"
        private const val WALKER_SPEED = .22
        private const val BLOCKED_MS = 12_000L
        private val HEAVIES = setOf(ZombieKind.BRUTE, ZombieKind.BOSS)
        private const val RESCUE_DISTANCE_SQUARED = 6.25
        private const val RESCUE_TIME_MS = 3_000L
    }
}
