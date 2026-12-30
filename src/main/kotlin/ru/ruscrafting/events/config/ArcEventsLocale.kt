package ru.ruscrafting.events.config

import net.kyori.adventure.text.Component
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import ru.arc.config.Config
import ru.arc.text.ConfigLocaleCatalog
import ru.arc.text.LocalizedMiniMessage
import ru.ruscrafting.events.domain.BreachState
import ru.ruscrafting.events.domain.CrownHunt
import ru.ruscrafting.events.domain.FirearmId
import ru.ruscrafting.events.domain.FirearmRarity
import ru.ruscrafting.events.domain.EventMode
import java.nio.file.Path

class ArcEventsLocale(
    private val dataRoot: Path,
    private val settings: () -> ArcEventsConfig,
) {
    class Prepared internal constructor(internal val renderer: LocalizedMiniMessage)

    @Volatile
    private var renderer = prepare().renderer
    internal val generation: Any get() = renderer

    fun render(
        path: String,
        audience: CommandSender? = null,
        values: Map<String, Component> = emptyMap(),
    ): Component = renderer.render(path, localeTag(audience), values)

    fun lore(
        path: String,
        audience: CommandSender? = null,
        values: Map<String, Component> = emptyMap(),
    ): List<Component> = renderer.renderLines(path, localeTag(audience), values)

    fun text(value: Any?): Component = renderer.literal(value)

    internal fun ruleValues(mode: EventMode): Map<String, Component> {
        if (mode == EventMode.TTT) return emptyMap()
        val rules = settings().arcade.rules(mode)
        return buildMap {
            put("minimum", text(rules.minimumPlayers))
            put("maximum", text(rules.maximumPlayers))
            put("rounds", text(rules.disasterRounds))
            if (mode == EventMode.ZOMBIES) put("waves", text(settings().zombies.waves))
            if (mode == EventMode.CROWN) {
                put("target", text(CrownHunt.TARGET))
                put("swap", text(CrownHunt.ROTATION_SECONDS))
                put("duration", text("%d:%02d".format(rules.roundSeconds / 60, rules.roundSeconds % 60)))
                put("respawn", text(rules.respawnSeconds))
                put("protection", text(rules.spawnProtectionSeconds))
            }
            if (mode == EventMode.BREACH) {
                put("target", text(BreachState.TARGET))
                put("duration", text(rules.roundSeconds))
                put("prepare", text(rules.countdownSeconds))
                put("activate", text(BreachState.ACTIVATE_SECONDS))
                put("window", text(BreachState.ARMED_SECONDS))
                put("disable", text(BreachState.DISABLE_SECONDS))
            }
        }
    }

    fun soloTestText(player: Player, mode: EventMode) = mapOf(
        "action" to render("practice.${mode.id}.action", player),
        "roster" to render("practice.${mode.id}.roster", player),
    )

    fun prepare(): Prepared = Prepared(LocalizedMiniMessage(
        catalogs = mapOf(
            "ru" to ConfigLocaleCatalog(Config(dataRoot, "lang/ru.yml")),
            "en" to ConfigLocaleCatalog(Config(dataRoot, "lang/en.yml")),
        ),
        defaultLocale = { settings().defaultLocale },
    ))

    fun apply(prepared: Prepared): Prepared {
        val previous = Prepared(renderer)
        renderer = prepared.renderer
        return previous
    }

    private fun localeTag(audience: CommandSender?): String =
        if (settings().useClientLocale && audience is Player) audience.locale().toLanguageTag()
        else settings().defaultLocale

    companion object {
        val REQUIRED_SCALARS = setOf(
            "prefix", "command.player-only", "command.no-permission", "command.events-help", "admin.zombies-practice-usage", "command.failed",
            "command.admin-mode-choice", "command.crown-help", "command.breach-help",
            "menu.admin.solo-test-name", "admin.practice-choice", "apocalypse.enter-name", "apocalypse.test-name",
            "dialog.apocalypse-overview", "dialog.apocalypse-facts", "practice.companion.angler", "practice.companion.runner",
            "fishing.card-bite", "fishing.card-release", "zombies.card-revive",
            "reason.network", "reason.contended", "reason.transfer", "reason.return-transfer",
            "state.mode-relay", "state.mode-host",
            "phase.idle", "phase.reserved", "phase.preparing", "phase.countdown", "phase.active",
            "phase.resolving", "phase.restoring", "phase.completed", "phase.cancelled",
            "menu.main.title", "menu.main.ttt-name", "menu.main.stats-name", "menu.main.help-name", "menu.common.close-name", "menu.common.unavailable-prefix",
            "menu.event.admin-panel-name", "menu.event.admin-commands",
            "menu.event.title", "menu.event.loading-name", "menu.event.overview-name", "menu.event.queue-name", "menu.event.join-name",
            "menu.event.join-unavailable-name", "menu.event.leave-name", "menu.event.start-name", "menu.event.roster-name",
            "menu.event.check-route-name", "menu.event.refresh-name", "dialog.arena-pending", "dialog.read-failed",
            "dialog.other-match", "dialog.linked-match", "apocalypse.queued", "apocalypse.route-pending",
            "apocalypse.queue-read-failed", "apocalypse.respawn-first", "apocalypse.full",
            "menu.event.arena-name", "menu.event.shop-name", "menu.event.report-name", "menu.event.help-name", "menu.event.evacuate-name",
            "menu.event-arenas.title", "menu.event-arenas.entry-name", "menu.event-arenas.auto-name", "menu.event.state.queued",
            "menu.event.state.reserved", "menu.event.state.arrived", "menu.event.state.matched", "menu.event.state.return_pending",
            "menu.stats.title", "menu.stats.summary-name", "menu.help.title", "menu.admin.title", "menu.arenas.title", "menu.shop.title",
            "menu.admin.arenas-name", "menu.arenas.entry-name", "menu.arenas.auto-name",
            "menu.roster.title", "menu.body.title", "menu.report.title", "menu.combat.title",
            "queue.joined", "queue.left", "queue.leave-reserved", "queue.unavailable", "queue.reserved", "queue.returned",
            "queue.start-requested", "queue.start-insufficient", "queue.start-arena-unavailable",
            "queue.start-busy", "queue.start-recovery-pending", "queue.start-network-failed", "queue.start-not-owner",
            "queue.arena-selected",
            "match.preparing-title", "match.preparing-subtitle", "match.preparing-guide", "match.started",
            "match.started-title", "match.started-subtitle", "match.eliminated-title",
            "match.eliminated-subtitle", "match.detectives-announced", "match.restored", "match.evacuated",
            "match.left-disposable", "match.manual-recovery",
            "match.spawn-return-requested", "match.spawn-return-actionbar", "match.spawn-return-cancelled",
            "match.spawn-return-complete", "match.spawn-return-unavailable", "match.spawn-return-already",
            "opening.gungame-title", "opening.gungame", "opening.disasters-title", "opening.fishing-title", "opening.fishing",
            "opening.crown-title", "opening.crown", "opening.breach-title", "opening.breach",
            "opening.zombies", "opening.innocent", "opening.traitor", "opening.detective", "role.traitor-subtitle",
            "role.innocent-title", "role.traitor-title", "role.detective-title", "role.actionbar",
            "role.innocent-label", "role.traitor-label", "role.detective-label",
            "hud.scoreboard-title", "hud.phase-line", "hud.time-line", "hud.alive-line", "hud.role-line",
            "hud.credits-line", "hud.objective-line", "hud.role-hidden", "hud.objective-preparing",
            "hud.objective-innocent", "hud.objective-traitor", "hud.objective-detective",
            "hud.bossbar-preparing", "hud.bossbar-countdown", "hud.bossbar-active", "hud.countdown-actionbar",
            "guide.item-name",
            "loadout.blade", "loadout.crossbow", "loadout.rations", "loadout.ammunition",
            "body.unidentified", "body.identified", "body.discovered", "body.dna", "body.unavailable",
            "weapon.ammunition-name", "weapon.ammo-actionbar", "weapon.creative-ammo-actionbar", "weapon.pickup-ammo-actionbar",
            "weapon.sound-preset-original", "weapon.sound-preset-sharp", "weapon.sound-preset-heavy", "weapon.sound-preset-echo",
            "weapon.sound-selection", "weapon.sound-usage",
            "weapon.ammo-hud-count", "weapon.ammo-hud-reserve", "weapon.ammo-hud-creative",
            "weapon.ammo-hud-controls", "weapon.ammo-hud-reload", "weapon.ammo-hud-empty",
            "weapon.box-light", "weapon.box-heavy", "weapon.box-launcher", "weapon.box-space",
            "weapon.need-box-light", "weapon.need-box-heavy", "weapon.need-box-launcher",
            "weapon.expedition-no-ammo", "weapon.expedition-ammo-name",
            "roster.status.alive", "roster.status.missing", "roster.status.confirmed_dead", "roster.role-hidden",
            "report.item-name", "report.ready", "report.unavailable", "report.winner-innocents",
            "shop.bought", "shop.insufficient", "shop.unavailable", "team.message",
            "chat.self-message", "chat.match-message", "chat.spectator-message",
            "chat.range.close", "chat.range.normal", "chat.range.far", "chat.range.global",
            "arena.auto.name", "arena.citadel.name", "arena.ttt-minecraft-b5.name", "arena.inferno.name", "arena.mirage.name",
            "arena.nuke.name", "arena.fishing.name", "arena.riot-in-prison.name", "arena.deadwood.name", "arena.disasters.name",
            "arena.state.ready", "arena.state.active", "arena.state.next", "arena.state.unavailable",
            "admin.summary", "admin.unknown", "admin.panel-hint",
            "admin.arena-unavailable", "admin.arena-selected", "admin.arena-selection-failed",
            "admin.start-recovery-pending", "qa.disabled", "qa.zombies-usage", "debug.usage",
            "debug.applied", "debug.rejected", "debug.reason.mutations-disabled", "debug.reason.wrong-node",
            "arcade.gungame-title", "arcade.gungame-name", "arcade.disasters-title", "arcade.disasters-name",
            "arcade.crown-title", "arcade.crown-name", "arcade.crown-guide-name", "arcade.crown-briefing", "dialog.crown-overview",
            "arcade.crown-hud", "arcade.crown-unclaimed", "arcade.crown-taken", "arcade.crown-yours", "arcade.crown-lost",
            "arcade.crown-switch", "arcade.crown-result", "arcade.crown-draw", "arcade.crown-win-title", "arcade.crown-end-title",
            "arcade.crown-grenade-name", "arcade.crown-mine-name", "arcade.crown-mine-floor", "arcade.crown-protected", "arcade.crown-busy",
            "arcade.breach-title", "arcade.breach-name", "arcade.breach-guide-name", "arcade.breach-briefing", "dialog.breach-overview",
            "arcade.breach-amber", "arcade.breach-azure", "arcade.breach-attack", "arcade.breach-defense",
            "arcade.breach-ready", "arcade.breach-hud", "arcade.breach-role", "arcade.breach-attack-guide", "arcade.breach-defense-guide",
            "arcade.breach-start", "arcade.breach-armed", "arcade.breach-activate-hint", "arcade.breach-disable-hint",
            "arcade.breach-activating", "arcade.breach-disabling", "arcade.breach-out", "arcade.breach-win-round",
            "arcade.breach-win-title", "arcade.breach-lose-title", "arcade.breach-result",
            "arcade.gungame-guide-name", "arcade.disasters-guide-name", "arcade.join-name", "arcade.leave-name",
            "arcade.start-name", "arcade.status-name", "arcade.unsupported-mode",
            "arcade.fishing-title", "arcade.fishing-name", "arcade.fishing-guide-name", "arcade.fishing-start-name",
            "arcade.fishing-unavailable-name", "arcade.fishing-loading-name", "arcade.fishing-dialog-unavailable",
            "arcade.zombies-title", "arcade.zombies-name", "arcade.zombies-guide-name", "arcade.zombies-hud", "arcade.zombies-dialog-unavailable", "arena.zombies.name",
            "arcade.zombies-solo-name", "arcade.zombies-team-name", "arcade.zombies-practice-name",
            "arcade.gungame-briefing", "arcade.disasters-briefing", "arcade.fishing-briefing", "arcade.zombies-briefing",
            "dialog.root-guide", "dialog.root-zombies", "dialog.root-zombies-practice",
            "dialog.root-status", "dialog.ready", "dialog.busy", "dialog.unavailable", "dialog.working",
            "dialog.queue-facts", "dialog.queue-status", "dialog.ttt-overview", "dialog.ttt-map", "dialog.map",
            "dialog.gungame-overview", "dialog.disasters-overview", "dialog.zombies-overview", "dialog.fishing-overview",
            "dialog.fishing-facts", "dialog.fishing-active", "dialog.rules-title", "dialog.rules-index-title",
            "dialog.start-insufficient", "dialog.start-arena-unavailable", "dialog.start-busy", "dialog.start-recovery-pending",
            "dialog.start-network-failed", "dialog.start-not-owner", "dialog.start-client-unsupported", "dialog.error-unavailable",
            "dialog.report-player", "dialog.report-role", "dialog.report-kills", "dialog.report-damage-header", "dialog.report-damage",
            "dialog.rules-name", "dialog.rules-tooltip", "dialog.rules-next", "dialog.rules-previous", "zombies.box-nearby",
            "zombies.supply-balance-label", "zombies.supply-price-label", "zombies.supply-price-value",
            "zombies.box.hint", "zombies.box.rolling-hint", "zombies.box.idle", "zombies.box.rolling", "zombies.box.ready", "zombies.box.busy", "zombies.box.claim",
            "zombies.box.opened", "zombies.box.expired", "zombies.box.cancelled", "zombies.box.claimed",
            "zombies.barricade.hint", "zombies.barricade.repairing", "zombies.barricade.full",
            "zombies.barricade.breached", "zombies.barricade.repaired",
            "zombies.field.kit", "zombies.field.balance", "zombies.field.instructions", "zombies.field.recipes",
            "zombies.field.done", "zombies.field.unavailable", "zombies.field.strong", "zombies.field.bloater", "zombies.field.armored",
            "zombies.field.boss", "zombies.field.boss-warning", "zombies.field.drop-incoming", "zombies.field.drop-ready",
            "zombies.field.drop-claimed", "zombies.field.drop-points",
            "zombies.field.turret-reload", "zombies.field.drop-yard", "zombies.field.drop-marker",
            "zombies.field.turret-mount", "zombies.field.turret-controls", "zombies.field.turret-belt",
            "zombies.arsenal.case", "zombies.arsenal.power", "zombies.arsenal.top", "zombies.arsenal.cost", "zombies.arsenal.short",
            "arcade.preparing", "arcade.countdown", "arcade.started", "arcade.hud", "arcade.gungame-hud", "arcade.disasters-hud", "arcade.fishing-hud", "arcade.result",
            "arcade.eliminated", "arcade.respawn", "arcade.disaster-warning", "arcade.hazard-meteors",
            "arcade.hazard-lightning", "arcade.hazard-fog", "arcade.hazard-meteors-guide",
            "arcade.hazard-lightning-guide", "arcade.hazard-fog-guide", "arcade.round-complete", "arcade.disaster-survived",
            "arcade.knife-name", "arcade.no-winners", "arcade.status",
            "debug.reason.arena-unavailable", "debug.reason.builder-area-unavailable", "debug.reason.busy", "debug.reason.insufficient-players",
            "debug.reason.no-match", "debug.reason.wrong-phase", "debug.reason.player-not-found",
            "debug.reason.not-participant", "debug.reason.not-alive", "debug.reason.invalid-argument",
            "debug.reason.role-invariant", "debug.reason.inventory-full", "debug.reason.body-not-found",
            "debug.reason.precondition-failed", "debug.reason.internal-error",
            "debug.reason.guest-not-ready", "debug.reason.guest-too-far",
            "zombies.outpost.title", "zombies.outpost.objective", "zombies.outpost.route", "zombies.outpost.wait",
            "zombies.outpost.defense", "zombies.outpost.build", "zombies.outpost.prepare", "zombies.outpost.loot",
            "zombies.outpost.cross", "zombies.outpost.wave", "zombies.outpost.clear",
            "zombies.outpost.attack-rush", "zombies.outpost.attack-shields", "zombies.outpost.attack-acid",
            "zombies.outpost.attack-assault", "zombies.outpost.attack-breach", "zombies.outpost.attack-commander",
            "zombies.outpost.dodge",
            "zombies.builder-guide.title", "zombies.builder-guide.match", "zombies.builder-guide.solo",
            "zombies.builder-guide.power",
            "zombies.builder-guide.squad", "zombies.builder-guide.classic", "zombies.builder-guide.easy",
            "zombies.builder-guide.hard", "zombies.builder-guide.hardcore", "zombies.builder-guide.insane",
            "zombies.builder-started", "zombies.builder-stopped",
            "debug.reason.guest-invite-cancelled", "debug.reason.guest-invite-expired",
            "zombies.builder-invite", "zombies.builder-invite-accept", "zombies.builder-invite-decline",
            "zombies.builder-invite-accepted", "zombies.builder-invite-declined", "zombies.builder-invite-expired",
            "zombies.builder-invite-sent",
            "zombies.field.turret-progress", "zombies.field.turret-max", "zombies.field.turret-upgraded",
            "zombies.builder-ready-on", "zombies.builder-ready-off", "zombies.builder-ready-spawn", "zombies.builder-ready-active",
            "fishing.result-success", "fishing.result-timeout", "fishing.result-defeat",
            "fishing.rod-name", "fishing.weapon-0-name", "fishing.weapon-1-name", "fishing.weapon-2-name",
            "fishing.start", "fishing.catch", "fishing.first-title", "fishing.first-subtitle", "fishing.target-name",
            "fishing.sidebar.title", "fishing.sidebar.trophy",
            "fishing.complete", "fishing.travel-unlocked", "fishing.creature-defeated",
            "fishing.creature-hit", "fishing.hud", "fishing.creature-name", "fishing.boss-name", "fishing.boss-summoned",
            "fishing.creature-summoned", "fishing.creature-missing", "fishing.boss-warning", "fishing.travel-started", "fishing.travel-marker",
            "fishing.invalid-catch", "fishing.reel-now", "fishing.travel-retry", "fishing.encounter-restored", "fishing.telegraph",
            "fishing.phase.casting", "fishing.phase.bite", "fishing.phase.creature", "fishing.phase.travel",
            "fishing.phase.boss", "fishing.phase.complete", "fishing.phase.closed",
        ) + EventMode.entries.flatMap { mode -> listOf("practice.${mode.id}.action", "practice.${mode.id}.roster") } +
            listOf("burst-title", "tuning-title", "held", "burst-help", "single-help", "tuning-help", "count", "damage", "spread",
            "save", "full", "default-burst", "default-tuning", "tune", "main-menu", "main-menu-unavailable", "hold",
            "changed", "burst-command", "admin-command", "burst-saved", "tuning-saved", "hud-count").map { "weapon.settings.$it" } +
            listOf("ready", "wave-title", "wave-subtitle", "brute-warning", "brute-name", "wave-cleared", "self-revive",
            "downed", "teammate-downed", "reviving", "revived", "waiting", "weapon-received", "hud-wave", "hud-intermission",
            "hud-self-revive", "hud-downed", "hud-waiting", "result-success", "result-defeat", "result-timeout", "supply-nearby", "supply-balance",
            "supply-price", "supply-maxed", "supply-poor", "supply-session-only", "supply-buy", "supply-done", "supply-changed").map { "zombies.$it" } +
            listOf("copper", "powder", "iron", "material", "place", "throw", "floor", "busy",
                "full", "has-turret", "has-barrier").map { "zombies.pack.$it" } +
            listOf("stock", "resource.points", "resource.copper", "resource.powder", "resource.iron").map { "zombies.bench.$it" } +
            ru.ruscrafting.events.domain.ZombiesGear.entries.map { "zombies.field.${it.name.lowercase()}-action" } +
            ru.ruscrafting.events.domain.ZombiesDirector.BUILDER_GEAR.map { "zombies.bench.name.${it.name.lowercase()}" } +
            ru.ruscrafting.events.domain.ZombiesOffer.entries.flatMap { offer -> listOf(
                "zombies.station.${offer.name.lowercase()}", "zombies.offer.${offer.name.lowercase()}", "zombies.offer.${offer.name.lowercase()}-help",
            ) } + FirearmId.entries.flatMap { id ->
            listOf("weapon.${id.name.lowercase()}-name", "weapon.kind.firearm-${id.name.lowercase()}")
        } + FirearmRarity.entries.map { rarity -> "weapon.rarity.${rarity.name.lowercase()}" }

        val REQUIRED_LISTS = setOf(
            "weapon.box-lore", "weapon.expedition-ammo-lore",
            "zombies.builder-guide.admin", "zombies.builder-guide.join", "zombies.builder-guide.ready",
            "zombies.builder-guide.resources",
            "zombies.field.kit-lore",
            "menu.admin.solo-test-lore", "apocalypse.enter-lore", "apocalypse.test-lore", "dialog.rules-apocalypse-0",
            "menu.main.ttt-lore", "menu.main.stats-lore", "menu.main.help-lore", "menu.event.admin-panel-lore", "menu.event.admin-inventory-lore",
            "menu.main.main-body", "menu.common.close-lore",
            "menu.event.loading-lore", "menu.event.overview-lore", "menu.event.queue-lore", "menu.event.join-lore", "menu.event.join-unavailable-lore",
            "menu.event.leave-lore", "menu.event.start-lore", "menu.event.arena-lore", "menu.event.roster-lore", "menu.event.shop-lore",
            "menu.event.check-route-lore", "menu.event.refresh-lore",
            "menu.event.report-lore", "menu.event.help-lore", "menu.event.evacuate-lore", "menu.stats.summary-lore", "menu.help.weapons-lore",
            "menu.help.flow-lore",
            "menu.roster.player-lore", "menu.body.victim-lore", "menu.body.cause-lore",
            "menu.report.summary-lore", "menu.report.player-lore", "menu.combat.entry-lore",
            "menu.help.innocent-lore", "menu.help.traitor-lore", "menu.help.detective-lore",
            "menu.common.back-lore", "menu.admin.status-lore", "menu.admin.arenas-lore",
            "menu.arenas.entry-lore", "menu.arenas.auto-lore", "menu.event-arenas.entry-lore",
            "menu.event-arenas.auto-lore", "menu.shop.credits-lore",
            "arcade.gungame-lore", "arcade.gungame-guide", "arcade.disasters-lore", "arcade.disasters-guide",
            "arcade.crown-lore", "arcade.crown-guide", "dialog.rules-crown-0",
            "arcade.breach-lore", "arcade.breach-guide", "dialog.rules-breach-0", "dialog.rules-breach-1",
            "arcade.crown-grenade-lore", "arcade.crown-mine-lore",
            "arcade.fishing-lore", "arcade.fishing-guide", "arcade.fishing-start-lore", "arcade.fishing-unavailable-lore", "arcade.fishing-loading-lore",
            "arcade.zombies-solo-lore", "arcade.zombies-team-lore", "arcade.zombies-practice-lore",
            "dialog.rules-ttt-0", "dialog.rules-ttt-1", "dialog.rules-gungame-0", "dialog.rules-disasters-0",
            "dialog.rules-fishing-0", "dialog.rules-zombies-0", "dialog.rules-zombies-1",
            "arcade.zombies-lore", "arcade.zombies-guide",
            "fishing.rod-lore", "fishing.weapon-lore", "fishing.sidebar.rows",
            "arcade.join-lore", "arcade.leave-lore", "arcade.start-lore", "arcade.status-lore",
            "arcade.knife-lore",
            "weapon.firearm-lore", "weapon.ammunition-lore", "report.item-lore", "hud.preparing-tips", "guide.item-lore",
        )

        fun mergeMissingFiles(dataRoot: Path) {
            listOf("ru", "en").forEach { language ->
                Config(dataRoot, "lang/$language.yml").mergeMissingFromBundled("lang/$language.yml")
            }
        }

        fun validateFiles(dataRoot: Path) {
            listOf("ru", "en").forEach { language ->
                val config = Config(dataRoot, "lang/$language.yml")
                REQUIRED_SCALARS.forEach { path ->
                    require(config.stringOrNull(path)?.isNotBlank() == true) { "Locale $language is missing $path" }
                }
                REQUIRED_LISTS.forEach { path ->
                    require(config.stringListOrNull(path)?.isNotEmpty() == true) { "Locale $language is missing $path" }
                }
            }
        }
    }
}
