import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { isDeepStrictEqual } from 'node:util';
import { expect, test } from '@drownek/plugwright';
import nbt from 'prismarine-nbt';
import { observeSounds, readQa, until, waitForQa } from './qa.js';

function snapshot(player) {
  const item = (entry) => entry ? {
    name: entry.name,
    count: entry.count,
    displayName: entry.displayName,
    nbt: entry.nbt,
    components: [...(entry.components ?? [])].sort((a, b) => a.type.localeCompare(b.type)),
  } : null;
  const slots = player.bot.inventory.slots.map(item);
  return {
    inventory: slots,
    armor: slots.slice(5, 9),
    offhand: slots[45],
    experience: { ...player.bot.experience },
    position: { x: player.bot.entity.position.x, y: player.bot.entity.position.y, z: player.bot.entity.position.z },
  };
}

function assertSeeded(player, index) {
  const state = snapshot(player);
  assert.ok(state.inventory.some((item) => item?.name === 'diamond' && JSON.stringify(item).includes(`E2E-${index}`)),
    `${player.username} did not receive the named component item`);
  assert.ok(state.armor.some((item) => item?.name === 'golden_helmet'), `${player.username} helmet was not seeded`);
  assert.equal(state.offhand?.name, 'shield', `${player.username} offhand was not seeded`);
  assert.ok(state.experience.level >= index + 3, `${player.username} XP was not seeded`);
}

async function waitForRestored(player, before) {
  // Inventory, XP and the teleport can arrive in separate ticks, especially on reconnect.
  await until(() => {
    const after = snapshot(player);
    return Math.hypot(after.position.x - before.position.x, after.position.y - before.position.y, after.position.z - before.position.z) < 1.5 &&
      isDeepStrictEqual(after.experience, before.experience) && isDeepStrictEqual(after.inventory, before.inventory);
  }, `${player.username} did not return to the original position, XP and exact inventory`);
}

const pause = (milliseconds) => new Promise((resolve) => setTimeout(resolve, milliseconds));

async function waitForEventsReady() {
  // Paper's Done marker precedes asynchronous arena preparation. Admission tests
  // must wait for the actual ArcEvents generation rather than server startup.
  const logPath = new URL('../../../build/plugwright-host/logs/latest.log', import.meta.url);
  for (let attempt = 0; attempt < 240; attempt += 1) {
    const log = await readFile(logPath, 'utf8');
    assert.ok(!log.includes('ArcEvents failed closed during startup'), 'ArcEvents startup failed; inspect the Paper log');
    if (/ArcEvents enabled .*arenaReady=true redisConnected=true/.test(log)) return;
    await pause(250);
  }
  assert.fail('ArcEvents did not publish a ready arena within 60 seconds');
}

async function waitForFiringPosition(...players) {
  for (let attempt = 0; attempt < 40; attempt += 1) {
    if (players.every((entry) => {
      const y = entry.bot.entity?.position.y;
      return y !== undefined && y > 12 && y < 20;
    })) return;
    await pause(50);
  }
  assert.fail(`teleport did not settle at the firing position: ${players.map((entry) => `${entry.username}:${entry.bot.entity?.position.y}`).join(', ')}`);
}

async function teleportTo(actor, target, x, y, z) {
  actor.chat(`/execute at ${target.username} run tp ${target.username} ${x} ${y} ${z}`);
  for (let attempt = 0; attempt < 100; attempt += 1) {
    const position = target.bot.entity?.position;
    if (position && Math.hypot(position.x - x, position.y - y, position.z - z) < 1) return;
    await pause(50);
  }
  const position = target.bot.entity?.position;
  assert.fail(`${target.username} did not reach teleport destination (${x}, ${y}, ${z}); current position: ${position?.x}, ${position?.y}, ${position?.z}`);
}

async function waitForWeapon(player, weaponId) {
  for (let attempt = 0; attempt < 100; attempt += 1) {
    const weapon = player.bot.inventory.slots[36];
    if (weapon && weapon.name !== 'air' && new RegExp(weaponId, 'i').test(JSON.stringify(weapon))) return weapon;
    await pause(50);
  }
  return player.bot.inventory.slots[36];
}

async function createConnected(createPlayer, prefix) {
  const username = `${prefix}${Math.floor(Math.random() * 1_000_000)}`;
  assert.ok(username.length <= 16, `invalid Minecraft username: ${username}`);
  return createPlayer({ username });
}

async function join(player) {
  player.chat('/arcevents join');
  await expect(player).toHaveReceivedMessage(/You joined the queue/);
}

async function seedPlayerState(admin, player, index) {
  const command = async (text) => {
    const marker = admin.getMessageBufferIndex();
    admin.chat(text);
    await expect(admin).toHaveReceivedMessage(/Gave|replaced|Set|Experience/i, { since: marker, timeout: 5000 });
  };
  await command(`/give ${player.username} minecraft:diamond[custom_name='{"text":"E2E-${index}"}'] 3`);
  await command(`/item replace entity ${player.username} armor.head with minecraft:golden_helmet`);
  await command(`/item replace entity ${player.username} weapon.offhand with minecraft:shield`);
  await command(`/experience set ${player.username} ${index + 3} levels`);
  await pause(250);
}

async function cleanup(players) {
  for (const player of players) {
    try {
      if (player.bot.entity) player.chat('/arcevents leave');
    } catch {
      // A disconnect is itself part of the cleanup scenario.
    }
  }
}

async function startGunGame(players, admin) {
  await players[0].makeOp();
  players[0].chat(`/lp user ${players[0].username} permission set arcevents.start true`);
  await expect(players[0]).toHaveReceivedMessage('Set arcevents.start to true');
  for (const player of players) await join(player);
  players[0].chat('/arcevents start gungame');
  // Observe admission outside the roster while participant chat changes phase.
  await waitForQa(admin, 'status', { game: 'gungame', phase: 'active', participants: players.length });
  for (const player of players) {
    const weapon = await waitForWeapon(player, 'five_seven');
    assert.match(JSON.stringify(weapon), /five_seven/i, `${player.username} did not receive the starting firearm`);
  }
}

async function startTtt(players, admin) {
  await players[0].makeOp();
  players[0].chat(`/lp user ${players[0].username} permission set arcevents.start true`);
  await expect(players[0]).toHaveReceivedMessage('Set arcevents.start to true');
  for (const player of players) await join(player);
  players[0].chat('/arcevents start ttt');
  return waitForQa(admin, 'status', { game: 'ttt', phase: 'active', participants: players.length });
}

async function qaPlayer(admin, player, pattern) {
  const marker = admin.getMessageBufferIndex();
  admin.chat(`/arcevents qa player ${player.username}`);
  await expect(admin).toHaveReceivedMessage(pattern, { since: marker, timeout: 5000 });
}

async function grantTraitorBlade(admin, traitor) {
  const marker = admin.getMessageBufferIndex();
  admin.chat(`/arcevents qa item ${traitor.username} traitor_blade`);
  await expect(admin).toHaveReceivedMessage(/Debug action applied: item/i, { since: marker, timeout: 5000 });
  for (let attempt = 0; attempt < 100; attempt += 1) {
    const slot = traitor.bot.inventory.slots.findIndex((item) => JSON.stringify(item).includes('TRAITOR_BLADE'));
    if (slot >= 0) return slot;
    await pause(50);
  }
  assert.fail(`${traitor.username} did not receive a tagged traitor blade`);
}

async function tttKill(admin, attacker, victim, bladeSlot) {
  await teleportTo(admin, attacker, -12.5, 16, -12.5);
  await teleportTo(admin, victim, -10.5, 16, -12.5);
  await waitForFiringPosition(attacker, victim);
  const marker = victim.getMessageBufferIndex();
  attacker.bot.setQuickBarSlot(bladeSlot - 36);
  await pause(250);
  await attacker.bot.lookAt(victim.bot.entity.position.offset(0, 1.2, 0), true);
  attacker.bot.attack(victim.bot.entity);
  await expect(victim).toHaveReceivedMessage(/Spectator mode/i, { since: marker, timeout: 10000 });
}

async function shoot(attacker, victim) {
  await teleportTo(attacker, attacker, -12.5, 16, -12.5);
  await teleportTo(attacker, victim, -10.5, 16, -12.5);
  await waitForFiringPosition(attacker, victim);
  const eliminatedSince = victim.getMessageBufferIndex();
  attacker.bot.setQuickBarSlot(0);
  await pause(250);
  await attacker.bot.lookAt(victim.bot.entity.position.offset(0, 1.2, 0));
  attacker.bot.attack(victim.bot.entity);
  await expect(victim).toHaveReceivedMessage(/Respawning in 1s/, { since: eliminatedSince, timeout: 10000 });
  const respawnSince = victim.getMessageBufferIndex();
  await expect(victim).toHaveReceivedMessage(/Back in action/, { since: respawnSince, timeout: 10000 });
  await pause(250);
}

test('Gun Game confirms only a hit and plays positional shots beyond 30 blocks', async ({ player, createPlayer }) => {
  await waitForEventsReady();
  const rival = await createConnected(createPlayer, 'HitRival');
  const listener = await createConnected(createPlayer, 'FarAudio');
  await listener.makeOp();
  const nearSounds = observeSounds(player);
  const farSounds = observeSounds(listener);
  const titles = [];
  const rivalTitles = [];
  const titlePacket = (capture) => (data, { name }) => {
    if (name === 'set_title_text' || name === 'set_title_subtitle') capture.push({ name, text: nbt.simplify(data.text) });
    if (name === 'set_title_time' || name === 'clear_titles') capture.push({ name, ...data });
  };
  const mark = titlePacket(titles);
  const rivalMark = titlePacket(rivalTitles);
  const isMarker = (packet) => packet.name === 'set_title_text' && JSON.stringify(packet.text).includes('arc:hit_marker');
  const isShot = ({ name }) => name.startsWith('arc:weapon_') && name.endsWith('_fire');
  // The fixture uses a unique gain/pitch pair for this cue when the client cannot resolve the vanilla sound ID.
  const isHitCue = ({ name, volume, pitch }) => name.endsWith('block.note_block.snare') ||
    (Math.abs(volume - .64) < .001 && [1.65, 1.95].some((value) => Math.abs(pitch - value) < .001));
  player.bot._client.on('packet', mark);
  rival.bot._client.on('packet', rivalMark);
  try {
    await startGunGame([player, rival], listener);
    listener.chat(`/gamemode spectator ${listener.username}`);
    listener.chat(`/execute in minecraft:arcevents_e2e run tp ${listener.username} 35.5 16 -12.5`);
    await until(() => listener.bot.entity.position.x > 34, 'Distant listener did not arrive in the arena');
    await teleportTo(player, player, -12.5, 16, -12.5);
    await teleportTo(player, rival, -10.5, 16, -12.5);
    await waitForFiringPosition(player, rival);
    assert.ok(listener.bot.entity.position.distanceTo(player.bot.entity.position) >= 45);
    player.bot.setQuickBarSlot(0);
    await pause(250);
    await player.bot.lookAt(player.bot.entity.position.offset(0, 20, 0), true);
    player.bot.swingArm();
    const farShot = await until(() => farSounds.sounds.find(isShot), 'No gunshot reached the distant same-world listener');
    const nearShot = await until(() => nearSounds.sounds.find(isShot), 'No shot was played for the shooter');
    assert.ok(farShot.volume > 0);
    assert.ok(Math.abs(farShot.x / 8 - player.bot.entity.position.x) <= 2, 'Distant shot stopped being positional at the muzzle');
    assert.ok(nearShot.volume > 0);
    assert.equal(nearShot.entityId, player.bot.entity.id, 'The shot must follow its owner');
    await pause(700);
    assert.equal(nearSounds.sounds.filter(isShot).length, 1, 'The shooter heard a duplicate positional shot');
    assert.equal(farSounds.sounds.filter(isShot).length, 1, 'The observer heard a duplicate shot');
    assert.ok(!titles.some(isMarker), 'A miss displayed the hit marker');
    assert.ok(!nearSounds.sounds.some(isHitCue), 'A miss sounded like a confirmed hit');

    // End the event opening banner, then give future titles a distinctive lifetime.
    listener.chat(`/minecraft:title ${player.username} reset`);
    listener.chat(`/minecraft:title ${player.username} times 7 123 9`);
    const originalTimes = { name: 'set_title_time', fadeIn: 7, stay: 123, fadeOut: 9 };
    await until(() => titles.some((packet) => isDeepStrictEqual(packet, originalTimes)), 'Missing custom title lifetime');
    await shoot(player, rival);
    assert.equal(titles.filter(isMarker).length, 1, `Expected one private hit title: ${JSON.stringify(titles)}`);
    const index = titles.findIndex(isMarker);
    // shoot() verified the rival's elimination and respawn. The kill glyph outranks a headshot.
    assert.equal(titles[index].text.font, 'arc:hit_marker');
    assert.equal(titles[index].text.text, '✖');
    assert.equal(titles[index].text.shadow_color, 0);
    assert.deepEqual(titles[index - 1], { name: 'set_title_time', fadeIn: 0, stay: 3, fadeOut: 1 });
    assert.deepEqual(titles[index + 1], { name: 'clear_titles', reset: false });
    assert.deepEqual(titles[index + 2], originalTimes);
    await until(() => nearSounds.sounds.filter(isHitCue).length === 1, 'A confirmed hit did not play one distinct hit sound');
    assert.ok(!rivalTitles.some(isMarker), 'The victim received the shooter-only hit marker');
    assert.ok(!farSounds.sounds.some(isHitCue), 'The distant listener received the shooter-only hit sound');

    listener.chat(`/minecraft:title ${player.username} subtitle "Keep subtitle"`);
    listener.chat(`/minecraft:title ${player.username} title "Keep title"`);
    await until(() => titles.some(({ text }) => JSON.stringify(text ?? '').includes('Keep title')), 'Missing priority title');
    const before = titles.length;
    await shoot(player, rival);
    assert.equal(nearSounds.sounds.filter(isHitCue).length, 2, 'The protected title suppressed hit audio');
    assert.deepEqual(titles.slice(before), [], 'A hit modified an active title or its lifetime');
  } finally {
    player.bot._client.removeListener('packet', mark);
    rival.bot._client.removeListener('packet', rivalMark);
    nearSounds.stop();
    farSounds.stop();
    await cleanup([player, rival]);
    listener.bot.quit();
  }
});

test('Gun Game advances through every firearm and finishes on the real knife hit', async ({ player, createPlayer }) => {
  await waitForEventsReady();
  const rival = await createConnected(createPlayer, 'Rival');
  const admin = await createConnected(createPlayer, 'EventQA');
  await admin.makeOp();
  const players = [player, rival];
  const firearmIds = ['five_seven', 'revolver', 'g36', 'aek_971', 'rpl_20', 'vepr_12', 'm1_garand', 'vss_vintorez', 'mcmillan'];
  await player.makeOp();
  await seedPlayerState(player, player, 0);
  await seedPlayerState(player, rival, 1);
  assertSeeded(player, 0);
  assertSeeded(rival, 1);
  const before = players.map(snapshot);
  try {
    await startGunGame(players, admin);
    for (let stage = 0; stage < firearmIds.length; stage += 1) {
      const weapon = await waitForWeapon(players[0], firearmIds[stage]);
      assert.ok(weapon, `missing Gun Game weapon at stage ${stage}`);
      assert.notEqual(weapon.name, 'air', `empty Gun Game weapon at stage ${stage}`);
      assert.match(JSON.stringify(weapon), new RegExp(firearmIds[stage], 'i'),
        `wrong firearm at stage ${stage}: ${JSON.stringify(weapon)}`);
      await shoot(players[0], players[1]);
    }

    await teleportTo(players[0], players[0], -12.5, 16, -12.5);
    await teleportTo(players[0], players[1], -10.5, 16, -12.5);
    await waitForFiringPosition(players[0], players[1]);
    const marker = players[1].getMessageBufferIndex();
    players[0].bot.setQuickBarSlot(0);
    await players[0].bot.lookAt(players[1].bot.entity.position.offset(0, 1.2, 0), true);
    players[0].bot.attack(players[1].bot.entity);
    await expect(players[1]).toHaveReceivedMessage(/Respawning in 1s/, { since: marker, timeout: 10000 });
    await expect(players[0]).toHaveReceivedMessage(new RegExp(`Winners:.*${players[0].username}`, 'i'), { timeout: 15000 });
    await Promise.all(players.map((entry, index) => waitForRestored(entry, before[index])));
  } finally {
    await cleanup(players);
    admin.bot.quit();
  }
});

test('TTT continues after a traitor blade win and restores the original state on exit', async ({ player, createPlayer }) => {
  await waitForEventsReady();
  const players = [
    player,
    await createConnected(createPlayer, 'TttA'),
    await createConnected(createPlayer, 'TttB'),
    await createConnected(createPlayer, 'TttC'),
  ];
  const admin = await createConnected(createPlayer, 'EventQA');
  await admin.makeOp();
  const before = [];
  try {
    await player.makeOp();
    for (const [index, entry] of players.entries()) await seedPlayerState(player, entry, index);
    players.forEach((entry, index) => { assertSeeded(entry, index); before[index] = snapshot(entry); });
    const first = await startTtt(players, admin);
    const roles = new Map();
    for (const entry of players) {
      const state = await readQa(admin, `player ${entry.username}`);
      assert.equal(state.player, entry.username);
      assert.equal(state.match, first.match);
      assert.equal(state.phase, 'active');
      roles.set(entry, state.role);
    }
    assert.deepEqual([...roles.values()].sort(), ['detective', 'innocent', 'innocent', 'traitor']);
    const traitor = players.find(entry => roles.get(entry) === 'traitor');
    const victims = players.filter((entry) => entry !== traitor);
    // The starter has operator permissions. A regular opponent must not be able to read the same role.
    const opponent = victims.find(entry => entry !== player);
    const since = opponent.getMessageBufferIndex();
    opponent.chat(`/arcevents qa player ${traitor.username}`);
    await expect(opponent).toHaveReceivedMessage('You do not have access to this action.', { since });
    for (const [index, victim] of victims.entries()) {
      if (index === 2) await qaPlayer(admin, traitor, new RegExp(`player=${traitor.username}.*role=traitor.*kills=2`));
      const bladeSlot = await grantTraitorBlade(admin, traitor);
      await tttKill(admin, traitor, victim, bladeSlot);
    }
    await expect(traitor).toHaveReceivedMessage(/The report is ready/i, { timeout: 10000 });
    await waitForQa(admin, 'status', { game: 'ttt', phase: 'intermission', alive: 4, combat: 0 });
    assert.ok(!opponent.messageBuffer.slice(since).some(line => line.includes('ARCEVENTS_QA')),
      'A role query leaked a privileged QA response to an opponent during the round');
    const next = await waitForQa(admin, 'status', { game: 'ttt', phase: 'active', alive: 4, traitors: 1 });
    assert.notEqual(next.match, first.match);
    for (const entry of players) entry.chat('/arcevents leave');
    await Promise.all(players.map((entry, index) => waitForRestored(entry, before[index])));
  } finally {
    await cleanup(players);
    admin.bot.quit();
  }
});

test('Gun Game disconnect removes one participant while the two-player match stays active, then cleans up', async ({ player, createPlayer }) => {
  await waitForEventsReady();
  const leaver = await createConnected(createPlayer, 'Leaver');
  const keeper = await createConnected(createPlayer, 'Keeper');
  const admin = await createConnected(createPlayer, 'EventQA');
  await admin.makeOp();
  const players = [player, leaver, keeper];
  let rejoined = null;
  await player.makeOp();
  await seedPlayerState(player, player, 0);
  await seedPlayerState(player, leaver, 1);
  await seedPlayerState(player, keeper, 2);
  assertSeeded(player, 0);
  assertSeeded(leaver, 1);
  assertSeeded(keeper, 2);
  const before = players.map(snapshot);
  try {
    await startGunGame(players, admin);
    players[1].bot.quit();
    await waitForQa(admin, 'status', { game: 'gungame', phase: 'active', alive: 2 });
    players[0].chat('/arcevents leave');
    players[2].chat('/arcevents leave');
    await Promise.all([
      waitForRestored(players[0], before[0]),
      waitForRestored(players[2], before[2]),
    ]);
    rejoined = await createPlayer({ username: leaver.username });
    await waitForRestored(rejoined, before[1]);
  } finally {
    await cleanup(rejoined ? [...players, rejoined] : players);
    admin.bot.quit();
  }
});
