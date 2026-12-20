# ArcEvents host E2E

This suite starts the real Paper plugin as a HOST with the bundled `citadel-v1`
arena for the standard combat scenarios. The fixture shortens match timers and
makes the firearm catalog one-shot for a bounded real combat run. Ordinary entry
uses native player actions. A separate administrator account sets up fixtures
and reads permission-gated QA fields. The relay suite under `src/test/e2e`
runs separately. The TTT case checks the full four-player role allocation
through the administrator and rejects a regular opponent's request for the
traitor's role. Both suites use Paper 26.3 build 277. The locked Mineflayer
client uses Minecraft 26.3 protocol 777. Client rendering remains outside
these tests.
The shared runner rejects empty files in the selected HOST profile and
unexpected name filters. Each CI profile has its own server and Redis service.

## Imported combat maps

ArcCore imports the two bundled schematics with command blocks disabled.
The small test layout in `authored-arenas.json` uses open lanes on those maps
and 16 independent loot points in the prison. The Parkour server configuration
is tested separately in ops. Public matches start in import order, Deadwood
first. Both players join Gun Game from its own dialog and the queue creator
presses Start there. The generic `/arcevents join` command requires TTT,
so that path runs on Riot in Prison. Both specs have to execute.

With the shared client installed, use the standard host environment.
Set `ARC_EVENTS_E2E_HOST=1`, `TEST_TIMEOUT=180000` and
`ARC_EVENTS_E2E_AUTHORED_ARENAS` to the compact JSON object in that file.
Run the shared runner with `build/plugwright-host --shared-client=e2e-host --profile plugwrightTest`.
Clear the arena variable for the standard HOST profile. Let Gradle select the
files in both profiles. Use a fresh run directory for each server.

The arena tests start public TTT and Gun Game matches, check distinct safe
spawns, walk out of spawn and verify restoration of every participant.
Solo TTT and Gun Game run on both layouts. The Deadwood scenario also checks
the Breach uniform, team weapons, defending bot and unchanged public statistics.

The Fishing case starts a solo expedition from the public menu. It walks to the
quay, casts into the generated water, reels in a native bite, then evacuates and
checks the original inventory slots and location. The Disasters case starts from
the public two-player queue, plays a meteor round, and checks both players after
the result. The complete host profile runs these cases together.

The Zombies cases verify native dialog callbacks for one-click solo and
an open squad queue, isolation of an unrelated queued player, real firearm kills,
exact inventory restoration, and cooperative play after a teammate leaves.
The physical case observes hostile breach, native fence removal, continuous
Shift-and-aim repair, chest lid/item packets, a 650-point roll and one pickup.
After two real kills, its remaining actors are moved out of the dedicated test
world so the ordinary moved-actor cleanup awards no extra kills or points.
After restoration, the fixture waits for the host's typed idle/ready heartbeat
before starting another match; the restoration message alone precedes that
network boundary.

For a local run, all Redis clients must reach the same disposable instance.
The host fixture uses port 16379. ARC and RedisEconomy use 6379. From the
plugin root, use Java 25 and a sibling arc-core checkout at the workflow's
pinned revision.

```bash
PAPER_E2E_REDIS_ECONOMY=true bash ../arc-core/.github/actions/paper-e2e/prepare.sh
export ORG_GRADLE_PROJECT_e2eRedisEconomyJar="$PWD/build/paper-e2e/rediseconomy-4.5.12.jar"
docker run --rm -d --name arcevents-e2e-redis \
  -p127.0.0.1:16379:6379 -p127.0.0.1:6379:6379 \
  redis:7.4-alpine redis-server --requirepass e2e-secret
TEST_TIMEOUT=60000 bash ../arc-core/.github/actions/paper-e2e/run.sh build/plugwright --shared-client plugwrightTest
ARC_EVENTS_E2E_HOST=1 TEST_TIMEOUT=120000 \
  bash ../arc-core/.github/actions/paper-e2e/run.sh build/plugwright-host --shared-client=e2e-host --profile plugwrightTest
docker stop arcevents-e2e-redis
```

These loopback-only credentials belong to the zero-balance test fixture.
The shared action verifies ARC and ArcCore before launch. CI maps its service at
6379 and rewrites the host fixture port to 6379 before the host run, so it does
not need the extra local port mapping.

Paper length-prefixes the optional custom-click NBT. The installed
protocol schema models this slot differently; the no-input button helper uses
the normal writer's TAG_End representation and asserts the exact native bytes.
It does not patch the protocol library or write raw packets. Lifecycle waits use
typed QA fields and exact state, rather than depending on presentation copy.
