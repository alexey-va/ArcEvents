# ArcEvents

ArcEvents is the network event engine for RusCrafting. Its arcade modes are:

- **TTT**: hidden traitors, detectives, evidence, role shops and living/spectator chat.
- **GunGame** (`gungame`): each elimination advances through nine firearms.
  A final knife hit wins. Players respawn after three seconds with
  two seconds of protection. The six-minute limit ranks progress, then kills.
- **Crown Hunt** (`crown`) opens from `/events crown`. Two to twelve players
  share a rotating loadout. The first elimination claims the crown. The holder
  glows and earns one point per second of possession across all their turns.
  Eliminate the holder to take it. A departure or environmental death frees it.
  At 60 points the holder wins. After four minutes the highest positive score
  wins, including ties. No points means a draw. Everyone receives a new shared
  weapon every 20 seconds. Each switch or respawn also grants a comet grenade
  and a crystal mine. Right-click either item to use it. Only one of each can
  be active at a time. These effects are local to the match and leave terrain intact.
- **Breach** (`breach`) opens from `/events cs` or `/events breach`. Two to ten
  players form Amber and Azure on Deadwood. Pick a kit with slots 1–3 during
  the five-second countdown. Your choice carries over to the next round.
  Each player has one life per round. Friendly fire is disabled, and chat
  separates the teams and their spectators. Sides swap after every round.
  The first team to win three rounds takes the match.

  Attackers have 90 seconds to clear the defenders or crouch inside A or B
  for three uninterrupted seconds. After activation, defenders have 25 seconds
  to crouch at that beacon for four uninterrupted seconds. Defenders win by
  disabling the beacon or by running out the initial clock. Eliminating the
  attackers only wins before activation. Leaving the circle or releasing
  crouch resets progress. All markers are private to the match.
- **Disasters** (`disasters`): six survival waves alternate meteors, lightning
  and low fog. Survivors earn one point per wave; everyone returns for the next
  wave. The dedicated Pirate Cove arena provides shelter and high ground.
- **Islands of the Deep** (`fishing`): choose **Start solo** or run
  `/arcevents fishing`. Cast from the end of the pier into the turquoise ring.
  Reel in when the float dips. Turn around and right-click the dry deck with
  the catch. Follow the compass to the glowing creature, defeat it and pick
  up the catch. Bring it to the trader to progress through five islands.
- **Zombies: Sector Zero** (`zombies`): solo or 1–4-player cooperative waves,
  a physical random-weapon chest, repairable ingress windows and match-local upgrades.

Apocalypse offers a permanent common survival world and private campaigns on the event host.
The event card opens **Common world**, **My expedition**, or **Join a friend**.
`/arcevents apocalypse` still enters the common world, and `/arcevents leave` returns to the origin.
Its V2 world imports original JCWS structure templates and Lost Cities/Keerdm
city parts from externally cached, hash-pinned archives. Source loot also reads
the pinned pack datapack and two supporting data archives (six files, about 300 MiB total).
Original layouts and pool connections supply the buildings and bunkers; mod-only
blocks use explicit native replacements. Proximity guards, supply containers
run inside ArcEvents, without executing Forge code.
Its hordes and infection rules are derived from the pinned Cursed Walking v3.3
pack. This mode always journals separate origin/expedition inventories, including
on a DISPOSABLE arcade host. Disconnecting saves the expedition and pauses an
empty world. A regular login restores the original inventory. Only an explicit
request to enter a world resumes the saved expedition.
It does not consume the public match slot or its queue. A queued/active arcade
player must leave that activity before entering survival.

`plugins/ArcEvents/apocalypse.yml` owns the world/seed and bounded actor settings.
The default world is `arcevents_apocalypse_v2`; the V1 prototype world is retained.
Saved expedition gear resumes with its location normalized to the V2 starter
spawn when migrating from an older world, without issuing another starter kit.
Original containers now use 93 source loot tables, authored chest/barrel items
and source component-crate rolls. Native item equivalents preserve source
weights, empty outcomes and quantities; source firearms use existing ArcEvents
weapon profiles and start unloaded unless source NBT specifies rounds.
Supply barrels contain food/materials; firearms and direct ammunition come from
appropriate armories and city containers. Component crates require a crowbar.
Loot is finite and shared; already-stocked V2 containers receive one source
batch without removing existing contents. There is no repeat refill.
Inside an expedition, `/arcevents` opens an optional field guide with the next
step, actual supply/exit/city/weapon routes and survival controls. It uses native
dialogs, or a virtual book on older clients; no inventory slot is consumed.

An owner starts their campaign on first entry and manages participants from the field journal.
An invitation is valid for five minutes and is consumed by successful entry while its owner is present.
The host sends a clickable invitation to the guest on Parkour, Spawn or Survival.
**Join a friend** asks the host for current invitations and persistent companion access.
Guests see when they can join. Only permanent companions see a saved shared milestone and the next port or radio objective, when known.
The host reads committed objectives without opening a world or reading player inventories. Older checkpoints show a confirmed milestone without assuming an order between the two storylines.
The Redis channel `arc:events:apocalypse:campaigns:v1` still carries notifications and name-only lookups. Detailed lookups use `arc:events:apocalypse:campaigns:v2` and fall back to v1 on timeout.
The host checks access again on entry. Manual entry by name remains available if a lookup times out.
Permanent companions can open the campaign independently. A guest who is already inside can finish their visit. A campaign's clock pauses when it has no survivors.
World changes and objective progress are shared within a campaign. Each player has separate saved equipment and a last position for each expedition, including the common world. The network origin inventory is restored on exit.
The same actions are available with `/arcevents apocalypse my|friends`, `join <player>`, and, in the owner's world, `campaign`, `invite <player>`, `companion <player>` and `revoke <player>`.

The journal's objectives chapter covers the city radio trail, powering the waterfront diesel generator, and the warehouse siren before a horde. Restoring the generator lights the pier and opens a return route to the bridge.
Changing the generation identity requires a new world. Loaded custom generators
use the existing coordinated-restart replacement barrier. Administrator commands:
`/arcevents apocalypse locate [kind]`, `day <n>`; scoped QA reads use `qa` and
`markers [kind]`. Debug-only `time <absolute ticks>` moves the world clock forward.
The western waterfront leads from the bunker bridge to a freight pier. Existing expeditions and player-edited lots survive this map update.
For a fresh Apocalypse world, open `/events admin apocalypse` on Parkour and choose World reset. Review the checks and confirm to stage the new world for the next Parkour restart.
The [world rotation runbook](docs/apocalypse-world-reset.md) covers the Parkour switch, recovery checks and rollback.

Apocalypse entry uses the shared `RedisArrivalTicket`. The event host checks
the player's current connection before claiming the exact pending entry
attempt. [Apocalypse network](src/main/kotlin/ru/ruscrafting/events/paper/apocalypse/ApocalypseNetwork.kt)

After a failed transition, `/arcevents apocalypse recover` retries the recorded return. The host parks the expedition before transferring the player. The original backend acknowledges arrival against the return ticket in Redis (`arc:events:apocalypse:returns:v1`). Update the host and relays together for end-to-end acknowledgement. Read the
[reference and fidelity limits](docs/apocalypse-reference.md),
[economy assessment](docs/economy/apocalypse-20261114.md) and
[native acceptance evidence](docs/apocalypse-original-structures-20261114.md).
The source-loot increment and native substitutions are recorded in
[0.6.2 evidence](docs/apocalypse-source-loot-20261115.md).

Player-state handling is selected per host with `player-state.mode`. `PRESERVE`
is the default: arcade modes use durable player-state escrow and origin-server
return routes. `DISPOSABLE` is for hosts whose inventory is independent of the
origin backend. For both public matches and private practice ArcEvents skips
snapshots and restores, clears the event loadout and
temporary gameplay state on exit, and returns to the pre-event host location
before dispatching travel. A missing home or failed proxy transfer leaves the
player outside the arena. After a disconnect, a login inside a released arena
uses the spawn of `player-state.lobby-world` before Paper places the player.
An ordinary login outside the arena bounds keeps its saved position. If another
plugin overrides the login position, the host corrects it after join (using
the primary world when the lobby is unset). If that fails, a single delayed
`/spawn` runs only for the same connection still stranded on the arena.
Configure this mode only on a
`HOST`; changing the mode requires a restart.

Public modes use a common FIFO queue; its creator selects the mode at start.
Fishing reserves only its authenticated requester's row, even when someone else
is first in the public queue. Zombies' **Play solo** uses the same requester-only
reservation policy; **Form a squad** keeps the shared queue and its creator gate.
Joining refreshes the current dialog instead of closing it. Neither solo entry
recruits other queued players. The host still
owns one active match at a time; the solo menu reports a busy host before entry.
GunGame and Disasters require three
players by default (configurable under `arcade`), while TTT keeps its own rules.

Public TTT keeps the same arena after a win. Remaining players can spar and
respawn during the configured post-round interval. At the minimum roster size a
new round starts with fresh roles, weapons and scores. Below the minimum, the
queue creator can start TTT to fill the available seats on that arena.
`/arcevents leave` or the event menu returns a player to their original
backend and inventory according to the host's player-state policy. The last
departure releases the public match slot. While a match is starting, the same
command or **Leave event** cancels the reservation. A failed transfer gets one
retry. The host logs missing arrivals and closes a match that can no longer start.
Players can browse `/homes` without leaving. Using `/home [name]`, `/spawn` or
the host's `/stuck` alias ends participation. ArcEvents applies the host's
inventory policy before running the requested command as that player. A completed
transfer outside the arena keeps its destination and cancels automatic return.

Administrators can open a mode card and select the solo test, or run
`/arcevents admin solo <ttt|gungame|crown|breach|disasters|fishing|zombies|apocalypse>`.
For the seven match modes this reserves one human on the event host without
recruiting public queue members or recording public match statistics. TTT,
Gun Game, Crown Hunt and Breach have practice opponents, Disasters has a rival, Fishing has a fellow
angler, and Zombies uses its usual waves. Apocalypse opens the shared persistent
world with the player's normal expedition save. On `PRESERVE`, private matches
journal each human's inventory under `data/practice-recovery`. Parkour reads
existing practice snapshots once on login without redirecting the player.
New practices on that disposable host use temporary kits and no journal.

Arcade wins contribute to shared match/win statistics without changing TTT karma
or role-specific wins. Old-round projectiles cannot affect a later match.

Fishing places five authored harbours 384 blocks apart in the `fishing-archipelago-v2` world. The stages draw on Tahiti, Coral Reef, Temple Valley, Isle and Pompeii. The host prepares the starting quay at startup and the next island before ferry travel. Configure the world through
`arcade.fishing.arena.world`. The previous bundled world names select fresh V2
geometry automatically. If a custom world already has the
`fishing-archipelago-v1` marker, configure a new name before upgrading. Fishing
is excluded from public combat-map rotation.
Its temporary rod, weapons, creatures and hooks leave no permanent item or XP
reward; original player state is restored on success, defeat, evacuation and
recovery in `PRESERVE` mode. Expeditions on a `DISPOSABLE` host clear the event
state on exit. The fishing world uses normal difficulty with natural spawning
disabled so older clients can render hostile catches. Gameplay tuning is under `arcade.fishing`:
reload rules while idle; changing the generated world's identity requires a
restart. No backend name is
embedded in the fishing implementation.

## Menu configuration

All chest-menu rows, fixed controls and dynamic regions live under
`ui.layouts` in `config.yml`. Runtime code refers only to semantic ids such as
`center`, `arenas`, `offers`, `participants`, `back` and `next`. Reload parses
and validates the complete candidate before activation; missing ids, overlaps,
out-of-range slots and undersized regions reject the whole generation.

`ui.menu-items` configures every system icon and optional `custom-model-data`.
State variants have separate ids, for example ready/unavailable start buttons,
selected/ordinary arenas, available/lost DNA and friendly/lethal/ordinary
combat records. Player-head roles remain heads so their owner skin can be
rendered.

Names and lore are MiniMessage templates in `lang/ru.yml` and `lang/en.yml`.
The locale contract requires identical keys, row counts and placeholder counts,
while runtime values are injected as non-parsing Adventure components. The
main available tag groups are:

| Surface | Value tags |
|---|---|
| event overview and queue | `<queue>`, `<minimum>`, `<arena_state>`, `<queue_state>`, `<selected_arena>` |
| statistics and admin | `<matches>`, `<wins>`, `<kills>`, `<deaths>`, `<karma>`, `<phase>`, `<match>`, `<recovery>`, `<server>`, `<host>`, `<network_state>` |
| arenas and shop | `<arena>`, `<state>`, `<template>`, `<world>`, `<selection>`, `<credits>` |
| roster and bodies | `<player>`, `<role>`, `<status>`, `<seconds>`, `<weapon>`, `<damage>`, `<hit>` |
| report and combat | `<winner>`, `<reason>`, `<time>`, `<events>`, `<kills>`, `<friendly>`, `<sequence>`, `<attacker>`, `<victim>`, `<flags>` |

These value tags can be combined freely with MiniMessage colors, gradients and
decorations; changing the template does not require recompilation.

## Network shape

- `spawn` and `survival` run in `RELAY` mode: menus, queueing, announcements,
  and proxy transfer only.
- `parkour` runs in `HOST` mode and is the only node allowed to own an active
  match. Production uses a pool of dedicated, ArcEvents-owned worlds.
- Redis carries bounded queue, reservation, node-heartbeat, match-summary, and
  statistics records. Active combat remains authoritative on the host.
- The first player to create the queue becomes its durable event creator. Only
  that player (or a global `arcevents.admin`) may choose the next arena and
  start the roster. A relay sends a target-bound, replay-bounded request with
  the creator identity to the configured host; the host validates ownership
  again and remains the only node that can reserve players or create a match.
- A relay never clears an inventory. In `PRESERVE` mode the host writes one
  atomic recovery batch for the entire match before the first gameplay mutation,
  verifies every restored surface, saves player data, and only then acknowledges
  the snapshot.
- A host configured as `player-state.mode: DISPOSABLE` skips snapshot capture
  for new matches. It still recovers legacy private practice snapshots. Public
  recovery files remain untouched until the operator switches back to `PRESERVE`.
- After confirmed recovery, players are returned through the proxy to the
  backend from which they joined the event.

Player routing is a durable Redis state machine: `QUEUED` → `RESERVED` →
`ARRIVED` → `MATCHED` → `RETURN_PENDING`. `ARRIVED`, `MATCHED`, and
`RETURN_PENDING` never expire. The origin backend is retained after escrow
capture and is deleted only when that backend observes the returning player.
Reservation cancellation moves each selected route to `RETURN_PENDING` with
bounded CAS retries, so host restarts, duplicate join events, and an interrupted
proxy transfer remain recoverable.

From durable arrival capture through confirmed restoration, Paper chat viewers,
Bukkit broadcasts and PacketEvents filter outside chat and action bars for event
participants. ArcEvents sends its own messages through the explicit silent packet
transport. `chat.packet-isolation.enabled` defaults to `true`. Install PacketEvents
alongside ARC. The 26.3 server profile uses PacketEvents 2.15.1. Titles, boss
bars and disconnect reasons are unaffected.

HOST nodes renew a proxy chat lease every five seconds on `arc:events_chat`.
ProxyARC accepts only the current backend connection and its own player UUID;
`plugins/proxyarc/modules/event-chat.yml` controls `enabled` and `allowed-servers`.
The shipped list contains `parkour`; add any other event backends there. The
allowlist is hot-reloadable with `/proxyarc reload`. A lease expires after 15
seconds without renewal and is cleared on leave, server transition, disconnect,
shutdown, or removal from the allowlist. ProxyARC filters its own delivery paths;
independent Velocity plugins need their own integration.

Reservation routes cannot release players whose durable recovery is still pending.
Cancelled arrivals remain protected and retry restoration before returning home.
Configured enabled arena bounds remain protected between rounds.
See [the 2026-09-22 review](docs/review-20260922.md) for coverage and remaining limits.

The Parkour host offers **Riot in Prison** for TTT and **Deadwood** for Gun Game, Crown Hunt and Breach.
Both come from Overcast Community's map collection. The plugin ships reviewed,
block-only adaptations with the source revision, authors and CC BY-SA 4.0 attribution.
The four existing combat arenas remain available: Inferno, Mirage, Nuke and TTT Minecraft B5.
Explicit arena choices and automatic rotation use the ready maps for the selected mode.
Breach requires the Deadwood v1 layout for its formations and beacon sites.
The other combat modes can use the configured pool on older hosts.

When adding a mode, update and verify all relay nodes before activating the
host. Older readers reject a heartbeat containing an unknown mode identifier.

The host leases one arena when it accepts a reservation and releases it after
player restoration. Imported worlds require ownership markers and matching
source checksums. ArcEvents creates a clean staging world and validates the
playable spawns before admitting players. Runtime worlds disable command blocks
and cap the view and simulation distances at the configured values.

The recovery, exact-destination teleport authorization, generic GUI background,
and post-match return contracts intentionally follow the proven ArcDuels
patterns while keeping ArcEvents' event protocol and state machine independent.

## Game runtime architecture

Paper integration is split from authoritative game state. `ArcEventsService`
is the host adapter for players, inventories, HUD, arenas and network messages;
it does not own TTT match transitions directly. `EventGameRuntime` is the small
mode boundary, and `TttMatchRuntime` owns the current match, exact phase clocks,
recent-attacker attribution, bounded combat history, cancellation and recovery
transitions. The arcade modes use `ArcadeMatchRuntime` for their rules and `ArcadeSession`
for Paper presentation, sharing escrow, routing, firearms and the arena lease.

Mode-specific world artifacts are lifecycle owners as well. In particular,
`TttBodyRegistry` owns corpse entities, evidence records, despawn tasks,
diagnostics and cleanup. Firearms, smoke, loot presentation and HUD already
have equivalent focused owners. Session tasks are separate from the permanent
one-second service tick, so ending one mode cannot accidentally cancel the
plugin heartbeat or leave a previous round's work alive.

Cross-server movement is fail-closed. A `ROUTE_PLAYER` message is acted on only
when Redis still contains the exact `RESERVED` tuple for player, match and
destination and the reservation has not expired. A return message likewise
requires the exact `RETURN_PENDING` tuple and recorded origin. Host heartbeats advertise supported modes. Start requests and reservations
carry the selected mode, while legacy messages default to TTT. A relay refuses
to send a new mode to a host that has not advertised it. Deploy the host and
relays together before offering the arcade modes to a mixed-version network.

## Commands

- `/arcevents` — player hub.
- `/arcevents join`, `/arcevents leave`, `/arcevents status`, `/arcevents shop`.
- `/arcevents start [ttt|gungame|crown|breach|disasters]` — start the common queue as its creator.
- `/arcevents team <message>` — private traitor/detective team chat in a match.
- Use Shift+F inside an event and choose **Admin panel** to open that mode's controls. In Apocalypse, the button is in the field journal. `/arcevents admin <ttt|gungame|crown|breach|disasters|fishing|zombies|apocalypse>` also opens a specific panel. These controls require `arcevents.admin`.
- In an active Apocalypse expedition, **Grant equipment** gives the administrator a pistol, ammunition or a vaccine in that expedition's inventory. **Reset shared world** previews rotation of the common world before it can be scheduled.
- Eligible city household, office and garage containers have one 25% chance to add an unloaded Five-seveN and 24 rounds to their source loot. The bonus shares the existing once-only stock claim and does not restock previously opened containers. [Loot balance assessment](docs/economy/apocalypse-chest-supplies-20261122.json)
- `/arcevents admin status|player|network|arenas|recovery` provides read-only diagnostics. `arena <id|auto>`, `start [ttt|gungame|crown|breach|disasters] [id]`, `stop`, `reload`, and `recover` operate the map pool, queue, round, config, and escrow recovery.
- `/arcevents reload` — direct `arcevents.admin` shortcut. Locale text, menu/HUD
  presentation, nameplates, loot displays, smoke, active item visuals and safe
  world-distance limits update without stopping a live round. Match rules and
  timing are snapshotted, so a running round remains internally consistent and
  the new values apply to the next round. Weapon mechanics require an idle
  event; imported-world sanitation, network, arena/node identity and packet
  interception require restart. Rejected reloads keep the last known-good
  runtime configuration.
- `/arcevents admin weapons add|remove|show` — while standing inside an idle map,
  persist an exact mandatory weapon point, remove the nearest point within
  three blocks, or preview all mandatory points with client-only particles.
- `/arcevents qa status|player|network|arenas|recovery` — stable read-only output with the
  `ARCEVENTS_QA` prefix.
- `/events admin` — current mode controls in a match, otherwise a short local
  status with queue, recovery and common actions. Also works in the local console.
- `/events debug [status]` — local console only, including when test commands
  are disabled. Reads cached counters, host heartbeat age and recovery state
  without validating worlds or contacting Redis.
- `events debug zombies [status|on|off]` — local console only. Reads the last
  samples from the current Spawn builder practice. `on` logs each one-second
  sample for 60 seconds or until exit. `off` ends detailed tracing immediately.
  An idle command cannot arm a future game.
- `/arcevents qa bodies` — lab evidence records.
- `/arcevents qa start` reserves the real distributed queue; `bootstrap
  [ttt|gungame|crown|breach|disasters] [arena|auto] [players...]` starts a local roster from online players for isolated tests;
  `advance`, `end <innocents|traitors>`, `timer <seconds>`, and `cleanup` drive
  round lifecycle cases.
- `/arcevents qa credit|role|health|kill|revive` changes one participant;
  `weapon|ammo|item` supplies match-tagged equipment; `loot
  status|respawn|clear` controls map pickups.
- `/arcevents qa discover|dna|call` drives body-evidence scenarios; `menu
  <player> <main|help|admin|arenas|shop|roster|report>` and `close` target either UI
  frontend without manual navigation.

All QA commands require `arcevents.qa`. Lab checks and actions additionally require
`arcevents.debug` and `debug.enabled`. Mutations
also require the exact current `server-id` in `debug.allowed-server-ids`; the
bundled and production configs allow only `lab`, while production keeps debug
disabled. Tab completion covers actions, players, roles, teams, equipment,
amounts, and views.

The participant TextDisplay is configured under `ui.nameplates`: enablement,
refresh period, distance, width, view range, scale, vertical offset, shadow,
ARGB background, visibility protections and both row priorities. Row text and
colors remain locale-owned under `nameplate.lines`, so one `/arcevents reload`
updates geometry and wording together without restarting Paper.

## Firearms and loot

TTT's firearm catalog displays G3A3, Beretta ARX200, M79, TOZ-34,
FN Five-seveN, G36, AEK-971, RPL-20, Vepr-12,
M1 Garand, VSS Vintorez, and McMillan. The server remains authoritative for
ammo, cooldowns, ray hits, headshots, damage, and match ownership. Parkour
uses the `gold_guns` ItemsAdder models. The four established config and
saved-state keys `flintlock`, `revolver`, `hand_cannon` and `double_barrel`
map to the first four models above, including on Spawn and Survival.
Only their original stock material and model ID pairs are remapped on read.
Bundled defaults remain dependency-free vanilla items.

All firearms fire with LMB, RMB toggles the raised aiming pose, and F reloads.
With the `original` sound preset, every firearm uses its recorded muzzle clip from the resource pack.
The shooter's copy follows the player in motion. Other players hear one positional
copy at the muzzle, even beyond entity tracking range. VSS retains `arc:weapon_vss_fire`; the other
weapons use `arc:weapon_<firearm_id>_fire` with the lowercase catalog ID.
The first round of each burst plays its normal clip. Within that burst, the
clip can repeat every two ticks at most. Repeats two ticks apart vary in pitch
by up to 3%. Each shooter's firing cadence stays unchanged.
The clips distinguish weapon classes and replace the generic vanilla blast
and trapdoor layers. The existing sound toggle still applies. Publish the
matching Arc sound assets before activating 0.5.41.
`weapons.sound-preset` selects the server default before a network-wide selection:
`original`, `sharp`, `heavy` or `echo`. This fallback can change through
`/arcevents reload`, including during a match.
The three audition presets use one corresponding rifle clip across the catalog
to compare timbre in actual firing. The packed RPG always uses its own launch
sound, `arc:weapon_rpg_7_fire`, at the authored pitch. Publish that sound in
the shared pack before activating 0.14.3. Each gun retains its firing pattern,
muzzle position and range.
Administrators and the console can set the shared sound on all ArcEvents servers with
`/arcevents admin sound <1|2|3|original|default>`: 1 is sharp, 2 is heavy and
3 is echo. Every shooter and nearby listener uses the same selected preset.
`default` is a compatibility alias for `original`. The command confirms only
after saving the shared Redis setting; the choice survives players leaving and
server restarts. Pub/sub applies changes promptly and the regular heartbeat
reconciles missed notifications. No restart is needed to switch presets once
the matching code and all three additional pack events have been activated.
All firearms use the pack's `arc:bullet_flyby` when a round passes close to a
listener. Each listener hears one pass per muzzle round, including for a
shotgun volley. The shooter hears the muzzle. Wood splinters, stone chips,
metal rings and glass cracks at the contact point. Other surfaces use their
block sound. Nearby pellet contacts share a single impact cue. A living target
responds through its own damage and protection rules. A confirmed hit gives
the shooter one private cross and a short sound per volley at any range, both
in matches and in the world, including Survival and Apocalypse. World targets
must lose health or absorption, or die. A protected target gives no confirmation.
The marker follows the camera for four ticks and leaves the action bar free.
View bobbing and magnification can still shift it slightly.
A private magazine hologram displays one vertical cartridge mark per round,
the exact count labelled in rounds, reserve and these controls. Bright marks
are loaded rounds; dim marks are empty magazine positions. The marks have no
group gaps that could imply a burst size. It follows the player through
Core's native passenger attachment with a camera-facing local transform,
like the staff HUD; movement is not reproduced with world teleports. Empty
and reloading states are explicit, and Creative shows infinity instead of a
consumable magazine. It is removed on weapon/state exits and runtime cleanup.
Pistols, the double barrel, G36 and M1 Garand use iron sights (1.15×);
AEK-971, RPL-20 and Vepr-12 use physical reflex sights (1.35×); VSS Vintorez
(3×) and McMillan (5×) use hollow 3D optics. The world stays visible through
the optic. First-person sights require the current server resource pack and
Minecraft 1.21.4+ item models. CI exercises the item packets on 26.3.
Check first-person rendering separately with a graphical client.
Zoom follows the client's FOV Effects setting.

`TttScopes` owns transient client-only abilities and held-item model packets.
It projects the pose and zoom. The flight controller samples aiming for each round. Models use
`arc:event_sights/<firearm>_{hip,aim}`. A temporary `_equip_hip` or `_equip_aim`
alias uses the native client's render-interpolated incoming equip raise
instead of four server-tick model steps. The outgoing pose remains fixed.
After six ticks the same geometry settles on `_hip` or `_aim`, with both
replacement animation and equip displacement disabled so ammunition/lore
updates or attacks cannot replay the downward dip. Each toggle sends two item packets. The physical
optic remains attached in both poses.
Players tracking the shooter receive a cosmetic charged-crossbow holding pose
while aiming or reloading, with the current weapon model and reload frame.
Double-barrel and hand-cannon observer aliases rotate their vendor models
about the trigger grip so the barrels point forward in that native hold.
Players who begin tracking mid-reload receive its current frame too; completion
and cancellation restore the current held item. The real inventory remains
unchanged, and GUI views retain the vendor model. The shooter's own F5 view
shows the moving reload mechanisms but retains the ordinary held-item arm
pose. Spoofing a local crossbow or item-use flag also changes first-person
rendering and input, so a separate native F5 aiming pose is not applied.
Zoom packets preserve the current authoritative flight flags
and speeds. Match aiming uses the same living-participant, weapon ownership
and selected fishing-loadout checks as firing.

Publish the pack's new `_equip_*` definitions before activating 0.5.34. Existing
item definitions remain unchanged, so the new pack remains compatible with
0.5.33 during the transition. Native motion and observer alignment still need
an actual Minecraft client observation.

The optional VSS laser is controlled by `weapons.scope-laser.enabled` in
`plugins/ArcEvents/config.yml` (default `false`). Set it to `true` and use the
normal `/arcevents reload` path to enable it. Both audiences use native
client-only passengers attached to the player, so movement follows the client
carrier without independently teleported world anchors. The shooter's own
first-person beam uses native camera billboarding: its direction follows the
current local camera yaw and pitch every rendered frame. Observers use a
separate fixed-orientation beam driven by the reported head direction; their
camera never steers somebody else's laser.

Ray length/contact distance remains server-resolved every tick and clipped
before unloaded chunks. This does not make new wall contact instantaneous.
The camera-space eye/passenger offset is compensated from the latest server
pose; rapid pose/angle changes can briefly shift that small offset. Front-facing
third-person camera mode is not a first-person sight and has different camera
orientation. Native player attachment and billboarding are source-verified;
client smoothness and these view/pose transitions still need native acceptance.

Shots use shared swept-segment bullet flight, gravity, walls/entity collision
and a loaded-chunk boundary. The first round launches on the click when the
input budget permits. A busy engine queues it. Travel and damage use bounded flight
ticks. Stock bursts space rounds within the existing trigger cooldown and continue
through an early second click. A selected burst can still be stopped with LMB.
Spread is a circular cone around the current barrel heading. Raised sights
tighten single-bullet spread to 65% of the hip angle. Shotguns retain their
pellet cone. A brass tracer follows each displayed path. Short warm streaks
fade along the parts of the path the round has already crossed. A G36 round
aimed at a target 38 blocks away takes two flight ticks. Chips appear on the
struck face. On bare solid blocks a small impact mark stays for 12 seconds.
Minecraft 1.21.9+
relative rotation packets hold the kick through the muzzle beat and return
the full added offset on release, preserving independent mouse movement.
Older clients omit camera recoil. Native armour and hurt immunity remain.

Ordinary-world guns use LMB to fire, RMB to aim and F to reload. A new
magazine starts empty. Automatic and manual reload draw from compatible
boxes in the inventory. Each round transferred costs one charge. The three
shapeless recipes take exact vanilla iron ingredients.

| Box | Rounds | Ingredients | Weapons |
| --- | ---: | --- | --- |
| Light | 24 | 2 ingots and 6 nuggets | Five-seveN, G36, AEK-971, RPL-20 |
| Heavy | 12 | 1 ingot and 3 nuggets | ARX200, G3A3, M1 Garand, McMillan, VSS, VSK, TOZ-34, Vepr-12 |
| Launcher | 6 | 6 nuggets | RPG-7, RG-6, M79 |

Full boxes stack. An opened box occupies one slot and shows its remaining
charges in the lore and durability bar. Reload spends smaller reserves first
and leaves the inventory and magazine unchanged if the remainder cannot fit.
Empty boxes disappear. Previously issued cartridges retain one light round
each. Plain nuggets cannot reload an ordinary gun. Expeditions keep their
own supply rules. Match inventories stay separate.

Real gun items use Minecraft's native
maximum stack size of one. Previously issued stacks are split into available
storage slots, preserving each item's metadata and magazine. If inventory is
full, remaining legacy guns stay in their original stack until space is freed;
the migration never drops overflow or deletes an item. Loaded rounds persist
on the same vendor item. A cancelled reload
consumes nothing. An empty magazine automatically starts the ordinary reload
when reserve ammunition is available, after the accepted trigger's final
muzzle launch. Pressing LMB with an already empty magazine also requests a
reload. The same weapon, slot, world and gameplay authority must remain valid;
changing them cancels the pending reload. Creative fires without ammunition or reloading, including an
empty gun; it neither consumes reserve items nor adds free persisted rounds.
Returning to Survival or Adventure restores the unchanged magazine rules.
In Creative, F may play a cosmetic reload; LMB interrupts it immediately and
fires without spending ammunition. It does not impose a reload requirement.

ArcEvents recognizes 15 `gold_guns` items. Their identities and class profiles come from `PackedFirearms`. The event catalog contains twelve models. GunGame and Crown Hunt share a rotation of nine. The box models use `PAPER/24802`, `24813` and `24814`. Keep `24801` for legacy cartridges. Match reserves share the light box artwork and carry their own event identity.

Accepted hits briefly show a white marker, or an orange marker for a critical
hit with a bonus. The world rocket flies straight for eight blocks and then spirals around
a descending arc. Its radius eases up to 0.75 blocks at 20 blocks of travel,
completing one turn every 40 blocks. Each four-block tick uses the same
segment for collisions, the model and the fiery trail. An obstacle on a turn
can catch the rocket even if the centre line is clear. On impact,
native explosion particles bloom on the exposed surface alongside fire and smoke.
The RPG explosion sounds at the point of
impact with a 160-block falloff, so it remains audible at the 100-block flight limit.

**RPG jump.** Fire the ordinary RPG-7 at the ground under your feet for a
vertical launch (about 27 blocks in open air). Aim a block behind you to
travel forward. Both manual and automatic reloads take 40 ticks (two seconds
at 20 TPS). A nearby exposed shooter takes up to one heart of direct
damage outside Creative. The launch adds no fall distance above the takeoff
point. A drop below it still counts. Walls block the impulse.

On Survival the RPG also cuts a small crater in unclaimed terrain. The
controller checks Lands by chunk, optional WorldGuard regions, protected
features and the explosion event before changing blocks. A claim stays
intact even for its owner. Missing protection stops terrain damage. The
crater has no loot or XP. The shooter and other targets use separate damage
paths, both evaluated against intact cover. Arena rounds, practice, grenades
and other servers leave terrain intact.

**Ordinary equipment.** The ItemsAdder category `gold_guns` includes the
world supplies and melee items alongside the modern models. Ammo boxes
stay in the inventory during reload. Right-click with a comet, crystal,
smoke or frag grenade or fishing
dynamite. Each kind has at most one active scene per player. Creative keeps
the gadget. Other game modes spend one after a successful start. The
five-second smoke cloud is visual. Other effects respect arena isolation,
native damage cancellation and world PvP. No scene changes blocks. The
five melee items use ordinary Minecraft melee rules outside matches.

**Shot presentation.** Each accepted shot plays three item poses in the
original hold, at the hip or through the sight, with matching equipment for
observers. The resource pack animates separate moving parts where the model
provides them. Automatic reload preserves the final shot and its zoom before
transitioning into the reload within the original timer. Manual reload takes
priority immediately. The item projection restores the current inventory
state and never spends ammunition.
For the 0.14.16 pose cleanup, activate the plugin on all servers that use
the shared pack before publishing the smaller pack. The plugin works with
the 0.14.14 pack and the compact pack. It maps old raise poses and the
first and last reload samples to their resting pose on outgoing copies.
The three shot phases and the 40-frame reload timeline retain their timing.
Both the shooter and observers receive at most 20 distinct reload poses.
The sampled poses keep the fast wrist turns, magazine, bolt and return to rest
within one source frame. Sound cues, ammunition transfer, cancellation and
the next permitted shot still use the original timer.
Restore the larger pack first if rolling back the plugin.

**Weapon controls.** Hold a gun in the main hand. LMB fires, RMB toggles aim and F reloads. Shift+F opens the settings for this item. Select **Main menu** to open the server menu while still holding the gun. Pick a number from one to the magazine capacity or select the whole magazine. Press LMB once to begin a selected burst and again to stop. Changing slots, reloading or leaving also stops the burst. Each round consumes ammunition when it fires. The HUD shows the selected length as ×N. Choosing the default restores the weapon's catalog behaviour, including a single discharge for shotguns.

The same settings are accessible with `/arcevents burst <number|full|default>`. Administrators with `arcevents.admin` can open **Damage and spread** in the dialog or use `/arcevents admin gun <damage> <spread>`. Damage per projectile ranges from 0.1 to 40, and spread from 0 to 30 degrees. Settings persist on that item when it changes hands. `/arcevents admin gun default` clears its damage and spread overrides.

Inventory packets disable the first-person swing for recognized guns. On
Minecraft 26.3 both `minecraft:attack_animation` and `minecraft:interact_animation`
use type `none` for six ticks. The 1.21.11 packet format uses the single
`minecraft:swing_animation` component with the same settings.
Ordinary projection preserves the authoritative item, vendor identity and
magazine data. Creative inventory copies may retain the cosmetic animation
settings without adding ammunition or changing the vendor model. Actual
first-person playback still needs native acceptance.
The separate server-side main-hand `PlayerArmSwingEvent` is cancelled only
while a recognized firearm is held, before Paper broadcasts the arm animation
to observers. Off-hand and ordinary sword/tool swings remain native. Gun
entity attacks are already cancelled by `PrePlayerAttackEntityEvent` before
vanilla melee damage and attack sounds; there is no global sound filter.

The client uses the incoming item model to decide whether to lower the hand.
All 15 stable `_raw` aliases disable hand swaps and use `swap_animation_scale: 0`,
including the seven packed variants when returning from a shot or entering a reload.
Deliberate `_equip_*` transitions retain scale one. Raw aliases preserve the
vendor pose in each hand and GUI properties. Projection keeps portable
vanilla fallbacks and explicit custom item models intact. A Creative copy
can retain an obsolete raw model. ArcEvents remaps the four former event
aliases to Gold Guns and shows the vanilla item for retired vendor variants.
This only changes outgoing inventory and equipment packets.

The eight animated models use 40 native poses each. The presentation follows
the existing reload timer and preserves the entrance and return motion on short
reloads. The ammunition display shows a ten-step progress bar, including on
packed variants without their own frame set. Third-person models use the original vendor grip transforms
and optics, with a native two-handed hold for observers rather than custom
skeletal hand animation. The owner receives the same model frames in F5 while
keeping the ordinary native arm pose.
Handling sounds and clicks follow the reloading player and are audible only to them.
The event or ordinary-world owner controls inventory, ammunition and reload
acceptance. Cancelling or replacing the held
gun invalidates its presentation, and completion restores the current item.
The four remapped event profiles use the existing `arc:event_sights/packed/gold_guns/`
aliases for presentation and retain their original gameplay settings.

The original gameplay offsets remain stable across cosmetic model changes,
with separate left-hand and scoped poses. Flash, tracer birth and
the simulated bullet share one safe muzzle origin. The projectile converges
on the camera ray, then retains configured spread and gravity. Tracer display
roots stay unrotated so their world-direction transform is applied once.
Calibration assumes the native settled standing pose and default 70-degree
world FOV, correcting the known server zoom. Client FOV settings, bobbing and
view/zoom transitions remain native-client acceptance limits.

Outside events, native `damage(amount, shooter)` keeps the real player as the
source so WorldGuard, Lands, JustTeams and other protection listeners may cancel
the hit. World PvP-off and event boundaries are checked separately. This path
never clears a cancelled damage event or breaks blocks. See the
[ammunition assessment](docs/economy/world-firearms-20261101.md) and the
[Creative exception](docs/economy/creative-firearms-20261102.md).

For aiming outside an event, use an event `HOST` or
`RELAY` node outside protected event areas, obtain one of the 15 mapped vendor guns through
the ordinary `/arc items` catalog, hold it in the main hand, switch to first person and click
RMB. A second click lowers it. This requires `arcevents.scope-preview` (default
`true`, with explicit permission denials still respected) and an exact supported ItemsAdder identity from `gold_guns`.
When ItemsAdder is not enabled, the same 15 vendor items are recognized from
their saved `minecraft:custom_data` compound `itemsadder.{namespace,id}` through
PacketEvents. This does not require installing ItemsAdder on that node; obtain
the vendor item on a node that provides its catalog.
The preview supports Survival, Adventure and Creative on both node roles and
supports ordinary-world shooting as described above. A RELAY
retains its routing role and cannot create a local match.

Changing slot/weapon, reloading, observed inventory opens/actions/closes,
teleporting, elimination, quitting/leaving, recovery, round end and plugin
shutdown clear the transient state. The service tick rechecks authorization.
Match aiming is limited to Survival/Adventure; spectator mode is not a preview
mode. Opening the ordinary personal inventory with E is client-local in vanilla
and cannot be detected until an inventory action/close reaches the server.
No sight state enters player escrow or persists into another match. `qa player`
reports the active `scope` level (0, 1.15, 1.35, 3 or 5). Native held-item updates
are copied, preserving the latest ammo, PDC, count and other components; invalidating
cleanup restores the current real item. Source-rendered pose checks, on-disk
resource-pack delivery and native-client appearance/control feel are separate
acceptance evidence.

Large arena layouts guarantee one of every firearm before filling remaining
weapon points from the weighted rarity pool. Ammo remains universal and
match-scoped. `lemon_vfxdrop` model IDs 2–6 render the animated rarity beam
under the rotating weapon display, while a hidden signed item owns pickup
collision. Every display and pickup is removed together on pickup, cleanup,
round end, or plugin shutdown. Cosmetic spawn failures degrade to a visible
pickup and never cancel the gameplay round.

Each imported arena declares `weapon-count`. Mandatory points placed by an
administrator are filled first and count toward that target; deterministic
random points supply only `weapon-count - mandatory points`. The complete
pickup budget stays equal to the reviewed `loot-spawns` catalog, so adding an
exact point does not increase the number of rendered loot entities. Mandatory
points live in the atomic runtime file `data/arena-weapon-points.json`, survive
restarts and configuration deploys, and make an arena unavailable if their
floor later becomes unsafe.

## Interface frontends

Chest inventories remain the complete, stable UI and own the item-dense shop,
roster, body evidence, round report, and combat log. `ui.dialogs-enabled: true`
adds Paper's modern Dialog frontend for the main overview, rules, and operator
screens when the connecting client is Minecraft 1.21.6 or newer. Older clients
and all item-grid views automatically use the chest frontend; both paths call
the same permission and match-state checks. The production mirrors keep the
flag disabled until modern-client acceptance QA is explicitly selected.

## Round presentation

After the host prepares the arena, commits player state and confirms the roster,
one `countdown-seconds` timer opens the match. Existing profiles may retain
`preparation-seconds`; that key no longer adds a second wait. TTT reveals each
player's role and objective privately at countdown start. Players may collect
map weapons before combat unlocks. Only traitors see the names of their allies.

Each participant gets a locale-aware sidebar, per-player boss bar, contextual
action bar, phase titles, and restrained transition particles. The previous
scoreboard is restored when the event ends. A hidden server-authoritative item
owns pickup collision while `ui.loot-displays` presents the temporary rotating
weapon model; unsafe loot points move to nearby non-barrier flooring. The
optional rarity beam remains separately configurable. Smoke grenades are
throwable snowball projectiles and create an
eight-second cloud that repeatedly applies blindness and darkness to every
living participant inside it, including the thrower.

## Zombies: Sector Zero

Production keeps `arcade.zombies.arena.enabled: false` on all nodes while the map is under construction.
The Zombies card explains the invitation on Spawn. Neither a new request nor a delayed reservation
may transfer a player to Parkour. The disposable host protects its configured lobby against visitor
building and sign edits. Legacy expedition restores inside a protected arena or the retired Zombies
world use the verified lobby spawn without changing the saved inventory.

When the network arena is enabled, `/arcevents zombies` opens a compact native menu. **Play solo** reserves and starts
only the requester with one action. **Form a squad** joins the shared queue and
keeps the dialog open with its current roster state and creator start action.
The host places **Infection: Store** in `arcevents_zombies_store` using the `zombies-store-v1` template. The supermarket houses four supply stations including the mystery chest and six repairable entrances. Earlier worlds retain their existing chunks. Upgrades redirect the previous bundled arena names to the new worlds. For a custom world carrying an older generator marker, configure a fresh dedicated name before upgrading.
The mode requires a Java client with native dialog support (1.21.6 or newer).

Survive ten escalating waves. Runners join from wave three; waves five and ten
include a heavy zombie with a telegraphed area strike. A player starts with a
pistol, knife and ammunition. Use left click to fire, right click to aim and
F to reload; right click a physical supply station to buy ammunition,
up to three damage upgrades or extra health. All points and purchased
equipment belong to this match. Wave completion refills ammunition and brings
waiting teammates back. Crouch near a downed teammate for three uninterrupted
seconds before their 25-second bleedout; a solo player has one automatic revive.
Health regenerates after six seconds without taking damage.

The double chest costs the existing 650 local points. Its lid opens and real
weapon models cycle for 4.8 seconds before the chosen result remains available
for 15 seconds. The owner can right-click either the case or the visible weapon;
both inputs use the same bounded, occlusion-checked claim. A revealed result
abandoned by expiry or departure stays spent, preventing free rerolls. Technical
cancellation refunds only its exact unclaimed reservation once; item-delivery
failure restores the owned weapon/ammo slots before refund.

Each fixed window has three visible boards and native fence collision. Assigned
zombies break one board every two seconds before entering; the ordinary unstuck
path cannot bypass this ingress. From the arena side, hold Shift while aiming at
the window within 3.25 blocks to repair one board per 1.5 seconds. Moving, looking
away, taking damage or an occupied threshold interrupts repair. Repair is free,
awards no points and does not enable arbitrary construction.

All five mode screens expose their detailed rules. At match opening, a single
title introduces the first objective while the HUD shows the countdown.
The dedicated Store arena opens with combat. Intermissions begin after a wave is cleared.
Native results, traders and supply screens share compact
panels, readable text and the existing Back/Escape history.

`arcade.zombies` controls the roster, deadlines, wave count, intermission and
active mob cap (default 28). Every actor is owned by the active arena lease.
Firearm and knife hits use custom enemy health; lethal hits call `remove()`
instead of native death, so there are no vanilla drops, XP or death-reward
callbacks. Quit, cancellation, shutdown and ordinary completion clear actors,
station displays and temporary effects before the existing player-state
recovery flow returns the original loadout. Normal ARC event statistics remain
available, with no Vault, premium-token or item reward.

### Administrator practice scenarios

With the network arena enabled on the ArcEvents host, run `/events admin zombies start <difficulty>`
with `arcevents.admin`. The existing dedicated Store arena hosts the practice
and ArcEvents restores the original inventory and position on exit.
On Spawn, run `/events admin zombies start easy` from any local world.
Add up to two online guests, as in `/events admin zombies start easy Alex Sam`.
Tab suggests visible local players. The sender is included once, even if also
listed. Ready guests can start immediately. Otherwise the invitation lasts
30 seconds and starts the party when the last guest accepts it. Guests can
also opt in beforehand with `/events zombies ready`. Leave public queues first.

Each participant enters `builder_flat` facing east beside the “старт” sign
at (-80, 70, -33). ArcEvents checks the entrance and loads existing chunks
before taking player snapshots. An absent sign, unsafe landing or blocked
entrance aborts the start. Each player gets a loaded FN, reserve ammunition
and a personal night sky. A half-block horizontal step ends that player's
grace period. Looking around does not trigger a pursuit. Walkers use native
pathfinding and collisions in this world, including on Peaceful.

Three highlighted chests and five caches on wrecks each grant 400 points,
one copper, two powder and one iron once per player. Taking one removes it
for that player. The underlying map inventory stays closed. Cross the yard
between the burning wrecks and gather in the building under the H.
The last survivor through the entrance starts 25 seconds of preparation.

Aim at a workbench sample to see the cost and current stock. Click to craft
wire, a barricade, a frag grenade or a turret. Take a defence to the matching
highlighted position and use it. Invalid placements keep the item. The
automatic turret costs four iron. Each player can place one, choosing from
four ground positions and three on the roof. Wire and barricades share five
positions along the road and at the gates. The turret fires three-round
bursts at visible targets. It starts each wave with 18 rounds, rising to 21
after two distinct waves cleared since placement and 24 after five.

Right-click your own turret to sit down and aim with the mouse. Left-click
for one three-round burst or hold the jump key for sustained fire. Stop
holding jump to stop continuous fire. The sight selects the first enemy on
the crosshair. Cover can also block the barrel below the camera. Manual
fire uses its own 18, 21 or 24-round belt and takes three seconds to reload.
Dismount with Shift to resume automatic defence with its remaining rounds.
Switching seats or modes never replenishes either supply. You can still be
hurt while seated. Your personal firearm stays in the inventory.

Use the stairs to reach the roof. You can jump back into the yard from the
balcony or either wing. The weapon case costs 650 points. The anvil adds
35% of base damage per level for 1,000 / 2,000 / 3,000 points.
Each player may claim a landed crate once in the open yard. The sidebar
shows personal stock. The wave title lasts five seconds after a clear.
See the [practice balance review](docs/economy/zombies-defense-20261226.md)
and [bunker wave scenarios](docs/economy/zombies-waves-20261227.json).

On Spawn, orange runners, armored troops, axe carriers and acid throwers
join the walkers even on Easy. A brute leads every fifth wave and the
commander takes the final wave. Insane keeps its single boss. Leave the
green circle within 1.6 seconds to evade acid. The heavy attack lands in
the fire ring after two seconds. Solid cover can block both attacks.
Each role wears distinct equipment that stays in the match.

The practice retains the approach chunks while active. It clears temporary
actors, drops and defences and restores each player's time, inventory and
original location on regular exit. The administrator can stop practice with
`/events admin zombies stop`. Players can use `/events leave`, `/home` or
`/spawn`. The latter uses local `/cmi spawn` when available.

The available profiles are `classic` (configured rules), `easy` (15 waves),
`hard` (25), `hardcore` (35) and `insane` (one boss).
Dedicated arena field turrets start at level I. After two distinct waves cleared since placement
they reach level II, and after five they reach III. The dedicated arena field kit shows progress.
The public queue uses Classic rules. On a configured lab, the existing
`debug bootstrap zombies <players...>` route also supports these profiles.

| Command after `/events admin zombies` | Practice action |
| --- | --- |
| `status` | Inspect difficulty, wave, living actors, pending spawns and field equipment |
| `wave <number>` | Replace the current wave with the specified wave |
| `spawn <walker\|runner\|brute\|strong\|bloater\|armored\|boss>` | Add a test actor within the active limit |
| `airdrop` | Start a test flyover and cargo drop |
| `grant <player>` | Give an active participant a test wallet and supplies |
| `gear <player> <wire\|wall\|bench\|turret\|he\|ap\|frag\|smoke>` | Use a recipe supported by that practice. Spawn offers wire, wall, turret and frag |
| `stop` | End practice through normal recovery |

During Spawn practice, search the server log for `Zombies latency`. The plugin
records a paired sample when any slot reports a Bukkit ping ≥150 ms, a keepalive
≥200 ms, an event-loop wait ≥100 ms or a two-tick gap ≥250 ms. Each slot has a
five-second window that keeps new peaks and suppresses repeated readings.
Slots are private to one match. No player names, addresses or packet IDs appear.

The `ka_reply_ms` interval runs from the outbound PacketEvents callback to
the matching inbound callback. It **includes** `ka_write_ms`, the interval
to Netty write completion. `ka_id_age_ms` estimates time before the outbound
callback when Purpur uses its monotonic clock as the ID. `ka_pending_ms`
is the age of the oldest observed unanswered request. A dash means unavailable.
`loop_ms` measures a local channel task queued every two ticks, with only one
outstanding per slot. `in`, `out`, `chunks`, `meta`, `particles`, `equipment` and `items` count packets
visible to PacketEvents in the interval. Silent sends bypass it. `shots`
counts actual muzzle events, including individual rounds of a burst. These readings alone
cannot separate proxy, transport and client delay.

On the dedicated arena, Easy uses only walkers. Hard adds runners at 1.5 times walking speed and slow
bloaters. Hardcore adds armored zombies that take 25% less regular damage.
Bloaters burst in a two-block radius on defeat. The dedicated arena field workbench in
hotbar slot five opens the local equipment menu. Aim at a clear floor tile to
deploy a barrier or turret. Aim to throw a grenade or fire a shell from
within four blocks of your turret. Wire slows zombies and a stone barrier
stalls them until it breaks. The frag and HE blast reach three and five blocks,
respectively. AP concentrates damage into one hit and bypasses armor.
Both shells cost seven copper and nine powder. The first bench upgrade unlocks
smoke and the second unlocks turret construction with four iron.

The credited player earns one copper and one powder per zombie. After a wave,
the plane drops a crate. Right-click the landed crate to claim three copper,
four powder and two iron, with independent 70% and 20% chances for bonus points
and a replacement weapon. Each standing participant may claim a crate once.
The arena lease owns the visuals and effects, including cleanup on cancel or
disconnect. The practice kit and wallet expire with the match.
[Balance assumptions and scenarios](docs/economy/zombies-field-practice-20261124.md).

Permission-gated host QA can use `/arcevents qa bootstrap zombies PlayerName`.
`debug status` exposes wave, phase, alive, pending, `zombies_box` and comma-separated
`zombies_boards` counts; `debug player` exposes local points, weapon, status,
power level and remaining self-revives. These are
operator diagnostics, not player-facing controls.

Requester-only Zombies starts add an optional `requesterOnly=true` field only to
their START_REQUEST. Ordinary network envelopes omit it and retain the previous
closed-codec field set. Activate the new HOST before enabling the new relay UI;
an old HOST rejects the new request rather than starting a team accidentally.
Local balance assumptions and zero persistent-currency deltas are recorded in
`docs/economy/zombies-box-barricades-20261105.{md,json}`.

## Build

```bash
./gradlew shadowJar
```

For a focused change, run only the relevant unit test, for example
`./gradlew test --tests '*TttCitadelLootTest' shadowJar`. Full verification is opt-in:
`RUSCRAFTING_OPS_ROOT=/absolute/path/to/ruscrafting-ops ./gradlew clean check shadowJar`.
That lane includes the disposable Redis integration suite and is normally
owned by GitHub Actions.

The Plugwright suite in `src/test/e2e` runs ArcEvents on Paper 26.3 with a
disposable Redis instance. Its relay fixture has no host arena, so the
acceptance journey verifies the real player command route rejects queue
admission and keeps status and leave stable. The hosted suite in
`src/test/e2e-host` runs a real Paper host and disposable Redis through the
GunGame firearm-to-knife win, seeded exact restoration and disconnect recovery,
plus a real TTT role allocation, traitor-blade eliminations, winner report and
exact restoration. The TTT case grants a tagged traitor blade through the
permission-gated debug setup to make the combat path deterministic; it checks
the allocated role through that same lab inspection command, so it does not
itself establish that role secrecy is hidden from an administrator.
Use the [shared Paper runner](https://github.com/alexey-va/arc-core/blob/main/docs/paper-testing.md)
with the pinned RedisEconomy provider. Run the relay with `build/plugwright`
and the host with `ARC_EVENTS_E2E_HOST=1` and `build/plugwright-host`.
Use the disposable Redis settings in [CI](.github/workflows/ci.yml). The
host fixture defaults to port 16379 locally and uses 6379 in CI.
For local runs, start `REDISCLI_AUTH=e2e-secret sh src/test/e2e/fixtures/arc-chat-glyph-catalog.sh`
against the disposable ARC Redis on port 6379. The fixture keeps the glyph
catalog available to ARC's full runtime profile throughout the suite.

The three production locale mirrors are governed by the durable `arcevents`
translation profile:

```bash
../ruscrafting-ops/scripts/mc translate arcevents validate
../ruscrafting-ops/scripts/mc translate arcevents render-check
```

Native menus use shared ArcCore history and the server's Escape preference.
Direct `/arcevents` entry starts a new flow. Informational and loading screens
use one muted footer; the TTT loading result replaces its current visit and
late replies cannot reopen a dismissed menu. Unsupported clients and tactical
inventory screens retain the inventory frontend. The arc-core release is
pinned in [build.gradle.kts](build.gradle.kts).


### Optional ARC telemetry and world loading

ArcEvents must load before My_Worlds so persisted arena worlds can resolve their
generators. ARC loads after My_Worlds, so declaring ARC in ArcEvents softdepend
would create a Paper load cycle. Event completion uses ARC's enabled plugin
classloader at call time instead; absence or telemetry errors remain harmless.
Other dependencies and early generator registration are unchanged.
