package ru.ruscrafting.events.paper.apocalypse

internal enum class ApocalypseJoinRecovery { NONE, SAVE_EXPEDITION, ORIGIN, QUARANTINE }

/** A returned record may retain its root as a receipt for a failed native playerdata save. */
internal fun apocalypseJoinRecovery(phase: ApocalypsePlayerPhase?, hasOrigin: Boolean,
    savedSession: String?, nativeSession: String?, inExpeditionWorld: Boolean = false): ApocalypseJoinRecovery {
    // Only the matching live generation may supersede the journal (e.g. after a crash).
    if (phase == ApocalypsePlayerPhase.ACTIVE && hasOrigin && savedSession != null && savedSession == nativeSession)
        return ApocalypseJoinRecovery.SAVE_EXPEDITION
    if (phase != null && phase != ApocalypsePlayerPhase.PARKED || nativeSession != null || inExpeditionWorld)
        return if (hasOrigin) ApocalypseJoinRecovery.ORIGIN else ApocalypseJoinRecovery.QUARANTINE
    return ApocalypseJoinRecovery.NONE
}
