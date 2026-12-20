import assert from 'node:assert/strict';
import { expect, test } from '@drownek/plugwright';
import { click, nextScreen, observe, readQa, ready, restoreObserved, seed, until, waitForQa } from './qa.js';

export const idle = { phase: 'idle', participants: 0, queue: 0 };
const statsButton = 'action_menu_main_stats_name';
export const tttButton = 'action_menu_main_ttt_name';
export const practiceButton = 'action_menu_admin_solo_test_name';

async function statistics(player, observed) {
  const since = observed.screens.length;
  player.chat('/arcevents menu');
  const main = await nextScreen(observed, since, statsButton);
  const afterClick = observed.screens.length;
  click(player, main, statsButton);
  const stats = await until(() => observed.screens.slice(afterClick).find((screen) =>
    JSON.stringify(screen.title).includes('Event Statistics')), 'Statistics dialog did not open');
  assert.match(JSON.stringify(stats.body), /Matches:/);
  return stats.body;
}

export async function openCard(player, observed, modeButton, cardButton) {
  const since = observed.screens.length;
  player.chat('/arcevents menu');
  const main = await nextScreen(observed, since, modeButton);
  const opened = observed.screens.length;
  click(player, main, modeButton);
  return nextScreen(observed, opened, cardButton);
}

const fighter = (entity) => entity.name === 'pillager' && /Bot_/.test(JSON.stringify(entity.metadata[2]));
export const companion = (entity) => entity.type === 'player' && /^rc_[0-9a-f]{8}$/.test(entity.username);

export async function movingRivals(player, count, { matches = fighter, lure } = {}) {
  const rivals = () => Object.values(player.bot.entities).filter(matches);
  const actors = await until(() => {
    const nearby = rivals();
    return nearby.length === count && nearby;
  }, `The practice arena did not spawn ${count} visible rivals`);
  const positions = new Map(actors.map((actor) => [actor.id, actor.position.clone()]));
  if (lure) {
    const { bot } = player;
    await bot.lookAt(bot.entity.position.offset(lure[0], bot.entity.eyeHeight, lure[1]), true);
    bot.setControlState('forward', true);
  }
  try {
    await until(() => rivals().some((actor) => {
      const before = positions.get(actor.id);
      return before && Math.hypot(actor.position.x - before.x, actor.position.z - before.z) > 0.75;
    }), 'Practice rivals did not move independently');
  } finally {
    if (lure) player.bot.setControlState('forward', false);
  }
}

async function attackRival(player, succeeded) {
  const { bot } = player;
  let lastAttack = 0;
  let target;
  bot.setQuickBarSlot(0);
  try {
    await until(async () => {
      if (succeeded(target)) return true;
      const rival = bot.nearestEntity(fighter);
      if (!rival) return false;
      const distance = rival.position.distanceTo(bot.entity.position);
      await bot.lookAt(rival.position.offset(0, 1.2, 0), true);
      bot.setControlState('forward', distance > 2.6);
      if (distance <= 2.6 && Date.now() - lastAttack >= 650) {
        target = rival.id;
        bot.attack(rival);
        lastAttack = Date.now();
      }
      return false;
    }, 'Native attack did not connect with a practice rival', 12000);
  } finally {
    bot.setControlState('forward', false);
  }
}

export function hasIssuedItem(player, id) {
  return player.bot.inventory.items().some((item) =>
    item.name === id || JSON.stringify(item.components ?? []).toLowerCase().includes(id));
}

export async function withPractice({ player, createPlayer }, mode, { world, participants, enter, arena = mode, readyTimeout }, exercise) {
  await ready(arena, readyTimeout);
  const admin = await createPlayer();
  await admin.makeOp();
  const observed = observe(player);
  let origin;
  let restored = false;
  try {
    admin.chat(`/lp user ${player.username} permission set arcevents.admin true`);
    await expect(admin).toHaveReceivedMessage('Set arcevents.admin to true');
    origin = await seed(admin, player, observed, 3);
    const publicStats = await statistics(player, observed);
    await waitForQa(admin, 'status', idle);
    if (enter) await enter(player, observed);
    else player.chat(`/arcevents admin solo ${mode}`);
    const state = participants && await waitForQa(admin, 'status', {
      game: mode, phase: 'active', arena_id: arena, participants, queue: 0, practice: true,
    });
    if (state) {
      await waitForQa(admin, `player ${player.username}`, { match: state.match, status: 'alive' });
      assert.equal((await readQa(admin, `player ${admin.username}`)).status, 'none');
    }
    await until(() => observed.world === `minecraft:${world}`, `Practice ${mode} did not reach its world`);
    await exercise(player, admin);
    await restoreObserved(player, observed, origin);
    restored = true;
    await waitForQa(admin, 'status', idle);
    await waitForQa(admin, `player ${player.username}`, { status: 'none', recovery: false });
    assert.deepEqual(await statistics(player, observed), publicStats, `${mode} practice changed public statistics`);
  } finally {
    if (!restored && player.bot.entity) {
      player.chat('/arcevents leave');
      if (origin && observed.world !== origin.world) {
        await restoreObserved(player, observed, origin).catch((failure) => console.error(failure.message));
      }
    }
    observed.stop();
    admin.bot.quit();
  }
}

// Register the same player actions on both Citadel and the imported combat maps.
export function combatPractice(arenas) {
  function combatArena(id) {
    return arenas
      ? { arena: id, world: arenas[id].world, readyTimeout: 150000 }
      : { arena: 'default', world: 'arcevents_e2e' };
  }

  test('Admin solo TTT starts from a native button, accepts real combat and finishes without public stats', async (fixture) => {
    await withPractice(fixture, 'ttt', {
      ...combatArena('riot-in-prison'), participants: 4,
      enter: async (player, observed) => {
        click(player, await openCard(player, observed, tttButton, practiceButton), practiceButton);
      },
    }, async (player, admin) => {
      await until(() => hasIssuedItem(player, 'iron_sword'), 'TTT did not issue its preparation sword');
      await movingRivals(player, 3);
      const { bot } = player;
      const hits = new Set();
      const hurt = ({ entityId }) => hits.add(entityId);
      bot._client.on('hurt_animation', hurt);
      try {
        await attackRival(player, (entityId) => hits.has(entityId));
      } finally {
        bot._client.removeListener('hurt_animation', hurt);
      }
      assert.ok(Number((await readQa(admin, `player ${player.username}`)).damage) > 0, 'TTT did not credit damage from the native sword hit');
      await expect(player).toHaveReceivedMessage(/The report is ready/, { timeout: 65000 });
    });
  });

  test('Admin solo Gun Game advances after a real shot against a moving rival and restores the player', async (fixture) => {
    await withPractice(fixture, 'gungame', { ...combatArena('deadwood'), participants: 2 }, async (player, admin) => {
      await until(() => hasIssuedItem(player, 'five_seven'), 'Gun Game did not issue the Five-Seven');
      // The open lane leads west in Deadwood and south in Citadel.
      await movingRivals(player, 1, { lure: arenas ? [-8, 0] : [0, 8] });
      await until(() => player.bot.health < 20, 'The Gun Game rival did not damage the tester', 15000);
      await attackRival(player, () => hasIssuedItem(player, 'revolver'));
      await waitForQa(admin, `player ${player.username}`, { kills: 1, firearm: 'revolver' });
      player.chat('/arcevents leave');
    });
  });

  if (arenas) {
    test('Admin solo Breach equips a team kit on Deadwood and restores the player without public stats', async (fixture) => {
      await withPractice(fixture, 'breach', { ...combatArena('deadwood'), participants: 2 }, async (player) => {
        await until(() => hasIssuedItem(player, 'five_seven') && hasIssuedItem(player, 'g36'),
          'Breach did not switch from the kit selector to the round inventory');
        const { bot } = player;
        await until(() => bot.inventory.slots[5]?.name === 'leather_helmet' &&
          bot.inventory.slots[6]?.name === 'leather_chestplate', 'The team uniform is missing');
        await until(() => Object.values(bot.entities).some(fighter), 'The defending bot did not arrive');
        player.chat('/arcevents leave');
      });
    });
  }
}
