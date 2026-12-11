package ru.ruscrafting.events.network

import ru.arc.network.NetworkPlayerName
import java.util.UUID

/** Only an invitation can address a name the host has never seen. Lookups always identify the visitor by UUID. */
internal data class ApocalypseCampaignMessage(
    val visitorId: String?,
    val visitorName: String,
    val ownerName: String? = null,
    val expiresAt: Long? = null,
    val replyTo: String? = null,
    val owners: List<String>? = null,
    val id: String = UUID.randomUUID().toString(),
) {
    fun validate() {
        require(UUID.fromString(id).toString() == id)
        NetworkPlayerName.of(visitorName)
        visitorId?.let { require(UUID.fromString(it).toString() == it) }
        if (ownerName != null) {
            NetworkPlayerName.of(ownerName)
            require(expiresAt != null && expiresAt > 0 && replyTo == null && owners == null)
        } else {
            require(visitorId != null && expiresAt == null)
            if (replyTo == null) require(owners == null) else {
                require(UUID.fromString(replyTo).toString() == replyTo)
                owners?.forEach { NetworkPlayerName.of(it) }
            }
        }
    }
}
