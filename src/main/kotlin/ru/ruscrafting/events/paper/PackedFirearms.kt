package ru.ruscrafting.events.paper

import ru.ruscrafting.events.domain.FirearmId
import ru.ruscrafting.events.domain.FirearmSpec
import ru.ruscrafting.events.domain.FirearmProjectile

/** Vendor identities stay separate from the twelve event progression profiles. */
internal data class PackedFirearm(
    val profile: FirearmId,
    val animated: Boolean = false,
    val magazine: Int? = null,
    val damage: Double? = null,
    val range: Double? = null,
    val cooldown: Int? = null,
    val reload: Int? = null,
    val rounds: Int? = null,
    val pellets: Int? = null,
    val projectile: FirearmProjectile = FirearmProjectile.BULLET,
    val ammoBox: AmmoBox = when (projectile) {
        FirearmProjectile.GRENADE, FirearmProjectile.ROCKET -> AmmoBox.LAUNCHER
        FirearmProjectile.BULLET -> when (profile) {
            FirearmId.FIVE_SEVEN, FirearmId.G36, FirearmId.AEK_971, FirearmId.RPL_20 -> AmmoBox.LIGHT
            // These native profile names predate their current G3A3, ARX200 and M79 models.
            FirearmId.HAND_CANNON -> AmmoBox.LAUNCHER
            FirearmId.FLINTLOCK, FirearmId.REVOLVER, FirearmId.DOUBLE_BARREL, FirearmId.VEPR_12,
            FirearmId.M1_GARAND, FirearmId.VSS_VINTOREZ, FirearmId.MCMILLAN -> AmmoBox.HEAVY
        }
    },
) {
    fun spec(base: FirearmSpec): FirearmSpec = base.copy(
        magazineSize = magazine ?: base.magazineSize,
        damagePerPellet = damage ?: base.damagePerPellet,
        range = range ?: base.range,
        cooldownTicks = cooldown ?: base.cooldownTicks,
        reloadTicks = reload ?: base.reloadTicks,
        roundsPerShot = rounds ?: if (animated) base.roundsPerShot else 1,
        pellets = pellets ?: if (animated || profile == FirearmId.DOUBLE_BARREL || profile == FirearmId.VEPR_12) base.pellets else 1,
        projectile = projectile,
    ).validated()
}

internal val packedFirearms: Map<String, PackedFirearm> = buildMap {
    // Native ArcEvents items use the same sight/reload transport as configured pack guns.
    FirearmId.entries.forEach { put("arcevents:world_${it.name.lowercase()}", PackedFirearm(it, animated = true)) }
    fun gold(id: String, gun: PackedFirearm) { put("gold_guns:$id", gun) }
    gold("gold_five_seven", PackedFirearm(FirearmId.FIVE_SEVEN, animated = true))
    gold("gold_g36", PackedFirearm(FirearmId.G36, animated = true))
    gold("gold_aek_971", PackedFirearm(FirearmId.AEK_971, animated = true))
    gold("gold_rpl20", PackedFirearm(FirearmId.RPL_20, animated = true))
    gold("gold_vepr_12", PackedFirearm(FirearmId.VEPR_12, animated = true))
    gold("gold_m1_garand", PackedFirearm(FirearmId.M1_GARAND, animated = true))
    gold("gold_vss_vintorez", PackedFirearm(FirearmId.VSS_VINTOREZ, animated = true))
    gold("gold_mcmillan_new", PackedFirearm(FirearmId.MCMILLAN, animated = true))
    gold("gold_beretta_arx200", PackedFirearm(FirearmId.G36, magazine = 20, damage = 7.0, range = 72.0,
        cooldown = 8, reload = 42, rounds = 1, pellets = 1, ammoBox = AmmoBox.HEAVY))
    gold("gold_g3a3", PackedFirearm(FirearmId.M1_GARAND, magazine = 20, damage = 8.0, range = 80.0, cooldown = 9, reload = 44))
    gold("gold_toz_34", PackedFirearm(FirearmId.DOUBLE_BARREL))
    gold("gold_vsk", PackedFirearm(FirearmId.VSS_VINTOREZ, magazine = 20, damage = 7.0, range = 70.0, cooldown = 7))
    gold("gold_m79", PackedFirearm(FirearmId.HAND_CANNON, magazine = 1, range = 64.0, reload = 54, projectile = FirearmProjectile.GRENADE))
    gold("gold_rg_6", PackedFirearm(FirearmId.HAND_CANNON, magazine = 6, damage = 12.0, range = 55.0, cooldown = 24, reload = 70, projectile = FirearmProjectile.GRENADE))
    gold("gold_rpg_7", PackedFirearm(FirearmId.HAND_CANNON, magazine = 1, damage = 20.0, range = 100.0,
        cooldown = 40, reload = 40, projectile = FirearmProjectile.ROCKET))
}

internal fun packedScopeTarget(identity: String, slot: Int): FirearmScopeTarget? = packedFirearms[identity]?.let {
    FirearmScopeTarget(null, it.profile, slot, identity.takeUnless { _ -> it.animated })
}
