package ru.ruscrafting.events.domain

import ru.ruscrafting.events.domain.ZombieKind.*

/** Spawn's tunnel feeds a column. Put threats in groups so players can pick priorities as they emerge. */
internal enum class BunkerWave(private vararg val column: ZombieKind) {
    RUSH(WALKER, RUNNER, WALKER, WALKER, RUNNER, WALKER, WALKER, RUNNER),
    SHIELDS(ARMORED, WALKER, RUNNER, WALKER, ARMORED, WALKER, STRONG, WALKER),
    ACID(WALKER, BLOATER, WALKER, RUNNER, WALKER, BLOATER, WALKER, WALKER),
    ASSAULT(STRONG, WALKER, RUNNER, ARMORED, RUNNER, STRONG, WALKER, RUNNER),
    BREACH(ARMORED, RUNNER, WALKER, BLOATER, STRONG, RUNNER, WALKER, WALKER),
    COMMANDER;

    fun actor(wave: Int, index: Int, difficulty: ZombiesDifficulty): ZombieKind {
        if (index == 0) when (this) {
            COMMANDER -> return BOSS
            BREACH -> return BRUTE
            else -> Unit
        }
        val formation = if (this == COMMANDER) BREACH else this
        val cycle = (wave - 1) / 5
        val regular = formation.column[(index + cycle * 3) % formation.column.size]
        if (regular != WALKER) return regular
        // Change the escort each cycle, without growing the number of simultaneous actors.
        val pressure = cycle + when (difficulty) {
            ZombiesDifficulty.EASY -> 0
            ZombiesDifficulty.CLASSIC, ZombiesDifficulty.HARD -> 1
            ZombiesDifficulty.HARDCORE, ZombiesDifficulty.INSANE -> 2
        }
        if (index % 3 >= pressure.coerceAtMost(2)) return WALKER
        return when ((index + wave) % 3) {
            0 -> STRONG
            1 -> ARMORED
            else -> RUNNER
        }
    }

    companion object {
        private val rotation = listOf(RUSH, SHIELDS, ACID, ASSAULT)

        fun forRound(wave: Int, total: Int): BunkerWave = when {
            wave == total -> COMMANDER
            wave % 5 == 0 -> BREACH
            else -> rotation[(wave - 1) % rotation.size]
        }
    }
}
