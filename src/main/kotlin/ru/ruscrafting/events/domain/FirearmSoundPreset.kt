package ru.ruscrafting.events.domain

enum class FirearmSoundPreset {
    ORIGINAL, SHARP, HEAVY, ECHO;

    fun soundKey(spec: FirearmSpec): String = when {
        spec.projectile == FirearmProjectile.ROCKET -> "arc:weapon_rpg_7_fire"
        this != ORIGINAL -> "arc:weapon_preset_${name.lowercase()}_fire"
        spec.id == FirearmId.VSS_VINTOREZ -> "arc:weapon_vss_fire"
        else -> "arc:weapon_${spec.id.name.lowercase()}_fire"
    }
}
