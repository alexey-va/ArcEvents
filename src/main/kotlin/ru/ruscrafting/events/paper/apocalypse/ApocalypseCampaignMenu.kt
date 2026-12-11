package ru.ruscrafting.events.paper.apocalypse

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.format.TextDecoration
import org.bukkit.entity.Player
import ru.arc.network.NetworkPlayerName
import ru.arc.paper.menu.DialogTables
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogClickContext
import ru.arc.paper.menu.PaperDialogClickHandler
import ru.arc.paper.menu.PaperDialogInputId
import ru.arc.paper.menu.PaperDialogRuntime
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.menu.PaperDialogTextInput
import ru.ruscrafting.events.config.ArcEventsLocale
import ru.ruscrafting.events.network.CampaignFriend
import ru.ruscrafting.events.paper.sendEventMessage
import java.util.concurrent.CompletableFuture

internal class ApocalypseCampaignMenu(
    private val runtime: PaperDialogRuntime,
    private val locale: ArcEventsLocale,
    private val native: (Player) -> Boolean,
    private val escapeCloses: (Player) -> Boolean,
    private val canManageCampaign: (Player) -> Boolean,
    private val campaignFriends: (Player) -> CompletableFuture<List<CampaignFriend>?>,
    private val command: (Player, List<String>) -> Unit,
) {
    fun openEntryFallback(player: Player) {
        if (!allowed(player)) return
        sendLinks(player, locale.render("apocalypse.menu-name", player), listOf(
            commandLink(player, "common-name", "common"), commandLink(player, "own-name", "my"),
            commandLink(player, "friend-name", "friends"),
        ))
    }

    fun openFriends(player: Player) {
        if (!allowed(player)) return
        val dialog = native(player)
        if (dialog) runtime.beginFlow(player)
        val lookup = campaignFriends(player)
        var dismissed = false
        if (dialog && !lookup.isDone) {
            show(player, "friends", "friend-title", listOf("friend-loading"), emptyList(), onDismiss = { dismissed = true })
        }
        lookup.thenAccept { result ->
            if (dismissed || !allowed(player)) return@thenAccept
            val entries = result.orEmpty().filter { validName(it.name) }
                .distinctBy { it.name.lowercase() }.sortedBy { it.name.lowercase() }
            val help = when {
                result == null -> "friend-unavailable"
                !dialog -> "friend-title"
                entries.any { it.companion != null } -> "friend-choose"
                entries.isNotEmpty() -> "friend-list-help"
                else -> "friend-help"
            }
            if (dialog) friends(player, entries, help)
            else sendLinks(player, text(player, help), buildList {
                add(commandLink(player, "join-action", "join", needsName = true))
                entries.forEach { entry ->
                    add(friendInfo(player, entry).clickEvent(ClickEvent.runCommand("/arcevents apocalypse join ${entry.name}")))
                }
            })
        }
    }

    fun openManage(player: Player) {
        if (!allowed(player, owner = true)) return
        if (!native(player)) {
            sendLinks(player, text(player, "manage-help"), MEMBER_ACTIONS.map { commandLink(player, "$it-name", it, needsName = true) })
            return
        }
        runtime.beginFlow(player)
        manage(player)
    }

    private fun friendInfo(player: Player, entry: CampaignFriend): Component {
        val key = when (entry.companion) {
            true -> "friend-companion"
            false -> "friend-guest"
            null -> "join-owner"
        }
        val label = text(player, key, "name" to locale.text(entry.name))
        val progress = entry.progress?.takeIf { entry.companion == true } ?: return label
        val saved = text(player, "saved-${progress.saved.name.lowercase()}")
        val next = progress.next?.let { text(player, "next-${it.name.lowercase()}") }
        val summary = if (next == null) saved else text(player, "friend-progress", "saved" to saved, "next" to next)
        return label.appendNewline().append(summary)
    }

    private fun friends(player: Player, entries: List<CampaignFriend>, help: String, page: Int = 0, name: String = "", invalid: Boolean = false) {
        if (!allowed(player)) return
        val last = (entries.size - 1).coerceAtLeast(0) / FRIENDS_PER_PAGE
        val current = page.coerceIn(0, last)
        val visible = entries.drop(current * FRIENDS_PER_PAGE).take(FRIENDS_PER_PAGE)
        val buttons = buildList {
            add(button(player, "join", text(player, "join-action")) { click ->
                val owner = click.text(NAME).orEmpty().trim()
                if (validName(owner)) run(player, "join", owner)
                else friends(player, entries, help, current, owner.take(NAME_LENGTH), invalid = true)
            })
            visible.forEachIndexed { index, entry ->
                val owner = entry.name
                add(button(player, "friend_$index", text(player, "join-owner", "name" to locale.text(owner))) { run(player, "join", owner) })
            }
            if (current > 0) add(button(player, "previous", text(player, "previous")) {
                friends(player, entries, help, current - 1, it.text(NAME).orEmpty().take(NAME_LENGTH))
            })
            if (current < last) add(button(player, "next", text(player, "next")) {
                friends(player, entries, help, current + 1, it.text(NAME).orEmpty().take(NAME_LENGTH))
            })
        }
        show(player, "friends", "friend-title", if (invalid) listOf(help, "name-error") else listOf(help),
            buttons, input = PaperDialogTextInput(NAME, text(player, "owner-name"), name, maxLength = NAME_LENGTH),
            columns = if (entries.isEmpty()) 1 else 2,
            details = visible.filter { it.companion != null }.map { friendInfo(player, it) })
    }

    private fun manage(player: Player) {
        if (!allowed(player, owner = true)) return
        val buttons = MEMBER_ACTIONS.map { action ->
            button(player, action, text(player, "link", "title" to text(player, "$action-name")), owner = true) {
                memberForm(player, action)
            }
        }
        show(player, "members", "manage-title", listOf("manage-help"), buttons, reopen = { manage(player) })
    }

    private fun memberForm(player: Player, action: String, value: String = "", invalid: Boolean = false) {
        if (!allowed(player, owner = true)) return
        val submit = button(player, "submit", text(player, "$action-action"), owner = true) {
            val name = it.text(NAME).orEmpty().trim()
            if (validName(name)) run(player, action, name)
            else memberForm(player, action, name.take(NAME_LENGTH), invalid = true)
        }
        show(player, "members.$action", "$action-name", if (invalid) listOf("$action-help", "name-error") else listOf("$action-help"),
            listOf(submit), PaperDialogTextInput(NAME, text(player, "player-name"), value, maxLength = NAME_LENGTH))
    }

    private fun show(player: Player, id: String, title: String, body: List<String>, buttons: List<PaperDialogButton>,
                     input: PaperDialogTextInput? = null, columns: Int = 1, reopen: (() -> Unit)? = null, onDismiss: () -> Unit = {},
                     details: List<Component> = emptyList()) {
        val note = Component.join(JoinConfiguration.newlines(), body.map { text(player, it) } + details)
        val panel = DialogTables.filledBody(listOf(listOf(note)), null, 310, listOf(1), DialogTables.PanelSkin.EVERGREEN)
        runtime.openInFlow(player, PaperDialogScreen(title = text(player, title), body = listOf(panel), inputs = listOfNotNull(input),
            buttons = buttons, columns = columns, id = "events.apocalypse.campaign.$id"), reopen, onDismiss, escapeCloses(player))
    }

    private fun button(player: Player, id: String, label: Component, owner: Boolean = false, click: (PaperDialogClickContext) -> Unit) =
        PaperDialogButton(PaperDialogActionId.of(id), label, width = 158, onClick = PaperDialogClickHandler {
            if (it.player == player && allowed(player, owner)) click(it)
        })

    private fun allowed(player: Player, owner: Boolean = false): Boolean {
        if (!player.isOnline) return false
        val denied = when {
            !player.hasPermission("arcevents.play") -> "command.no-permission"
            owner && !canManageCampaign(player) -> "apocalypse.campaign-control.manage-denied"
            else -> return true
        }
        if (native(player)) runtime.close(player)
        player.sendEventMessage(locale.render(denied, player))
        return false
    }

    private fun run(player: Player, action: String, name: String) {
        runtime.close(player)
        command(player, listOf("apocalypse", action, name))
    }

    private fun commandLink(player: Player, key: String, action: String, needsName: Boolean = false): Component {
        val command = "/arcevents apocalypse $action"
        val example = locale.text(command).append(if (needsName) text(player, "name-argument") else Component.empty())
        return text(player, "command-link", "title" to text(player, key), "command" to example)
            .clickEvent(if (needsName) ClickEvent.suggestCommand("$command ") else ClickEvent.runCommand(command))
    }

    private fun sendLinks(player: Player, heading: Component, links: List<Component>) =
        player.sendEventMessage(Component.join(JoinConfiguration.newlines(), listOf(heading) + links))

    private fun text(player: Player, key: String, vararg values: Pair<String, Component>) =
        locale.render("apocalypse.campaign.$key", player, values.toMap()).decoration(TextDecoration.ITALIC, false)

    companion object {
        private val NAME_LENGTH = NetworkPlayerName.DEFAULT_POLICY.let { policy ->
            policy.maxBodyLength + (policy.bedrockPrefixes.maxOfOrNull(String::length) ?: 0)
        }
        private const val FRIENDS_PER_PAGE = 4
        private val NAME = PaperDialogInputId.of("player")
        private val MEMBER_ACTIONS = listOf("invite", "companion", "revoke")

        private fun validName(name: String) = NetworkPlayerName.parseOrNull(name) != null
    }
}
