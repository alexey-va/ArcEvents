package ru.ruscrafting.events.domain

internal object CrownHunt {
    const val TARGET = 60
    const val ROTATION_SECONDS = 20

    fun firearm(match: ArcadeMatch, now: Long): FirearmId {
        val firearms = GunGameProgression.firearms
        val start = Math.floorMod(match.matchId.hashCode(), firearms.size)
        val rotations = elapsedSeconds(match, now) / ROTATION_SECONDS
        return firearms[((start + rotations) % firearms.size).toInt()]
    }

    fun secondsUntilSwap(match: ArcadeMatch, now: Long): Int =
        ROTATION_SECONDS - (elapsedSeconds(match, now) % ROTATION_SECONDS).toInt()

    private fun elapsedSeconds(match: ArcadeMatch, now: Long): Long =
        (now - (match.activeAtMs ?: now)).coerceAtLeast(0) / 1000L
}
