package ru.ruscrafting.events.network

import ru.arc.network.NetworkPlayerName
import ru.ruscrafting.events.domain.apocalypse.CampaignProgress
import java.util.UUID

/** Legacy replies contain only names. Never infer a role from a missing field. */
internal data class CampaignFriend(val name: String, val companion: Boolean? = null, val progress: CampaignProgress? = null)

/** Only an invitation can address a name the host has never seen. Lookups always identify the visitor by UUID. */
internal data class ApocalypseCampaignMessage(
    val visitorId: String?,
    val visitorName: String,
    val ownerName: String? = null,
    val expiresAt: Long? = null,
    val replyTo: String? = null,
    val owners: List<String>? = null,
    val friends: List<CampaignFriend>? = null,
    val id: String = UUID.randomUUID().toString(),
) {
    fun validate() {
        require(UUID.fromString(id).toString() == id)
        NetworkPlayerName.of(visitorName)
        visitorId?.let { require(UUID.fromString(it).toString() == it) }
        if (friends != null) {
            require(owners == null && replyTo != null)
            friends.forEach {
                NetworkPlayerName.of(it.name)
                require(it.companion != null)
                if (it.progress != null) {
                    require(it.companion)
                    requireNotNull(it.progress.saved)
                }
            }
        }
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
