# AGENTS.md — ArcEvents

Standalone Kotlin/Paper plugin for network-wide RusCrafting custom events.

- Target Purpur/Paper 1.21.11, Java 25, and Kotlin 2.3.0.
- Use the pinned public `arc-core` release by default; opt into a local
  composite only with `-ParcCoreDir=/absolute/path/to/arc-core`. Consult
  `../arc-core/docs/shared-primitives.md` before adding
  infrastructure; ArcEvents owns only its event domain, Redis namespace, and
  protocol.
- Paper tests use the pinned `arcCoreVersion` through
  `ru.ruscrafting.arc:arc-core-paper-testing` and
  `MockBukkitTestRuntime`; never pin or manage MockBukkit directly here.
- Keep queues, role allocation, match state, win rules, statistics DTOs, and
  network messages independent of Bukkit.
- For network matches, a `RELAY` node advertises, queues, and routes. The
  configured `HOST` is the sole network match and inventory authority.
  While the Zombies map is under construction, keep `arcade.zombies.arena.enabled`
  false on all production nodes. Only Spawn supports private administrator
  practice with opt-in guests in `builder_flat`. This practice uses the journal, has no network
  route or statistics and must never edit a block in the builder world.
- Capture the complete player-state batch with `PaperPlayerStateService` and
  commit it through `DurableRecordJournal` before teleporting, clearing, or
  issuing any event item. Restore and acknowledgement must be idempotent on
  quit, shutdown, crash, and next join; retain legacy readers only for durable
  records that can still exist in production.
- Keep the joining backend in a durable route through `MATCHED`; delete that
  route only after the origin backend acknowledges the returning player.
- The first mode is `TTT`: innocents and detectives oppose hidden traitors.
  Role secrecy is a gameplay boundary; only permission-gated QA output may
  expose it outside the owning player/team.
- Every gameplay event route must prove the same match id and participant
  state. Non-participants and later recycled matches remain isolated.
- All player text belongs in `lang/ru.yml` and `lang/en.yml`; keys stay equal,
  dynamic values use non-parsing Adventure placeholders, and GUI text is
  explicitly non-italic.
- Runtime recovery data belongs under `plugins/ArcEvents/data/` and is never
  tracked or deployed as configuration.
- Fast developer build: `./gradlew shadowJar`. Run a focused unit test with
  `./gradlew test --tests '<fully-qualified-test-pattern>' shadowJar` when the
  change needs it; do not make the full verification lane a blanket dev gate.
  The opt-in full check is `./gradlew clean check shadowJar`; it includes the
  disposable Redis integration suite and is owned by CI or an explicitly
  requested validation run. Set `RUSCRAFTING_OPS_ROOT=/absolute/path/to/ruscrafting-ops`
  only when checking tracked runtime profiles.
