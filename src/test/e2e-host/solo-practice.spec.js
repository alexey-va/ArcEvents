import assert from 'node:assert/strict';
import { expect, test } from '@drownek/plugwright';
import { button, click, nextScreen, observe, ready, restoreObserved, seed, until, waitForQa } from './qa.js';
import {
  combatPractice, companion, hasIssuedItem, idle, movingRivals, openCard, practiceButton, tttButton, withPractice,
} from './practice.js';

test('The events cs shortcut opens both Breach guides without enrolling the player', async ({ player }) => {
  const observed = observe(player);
  try {
    player.chat('/events cs');
    const card = await nextScreen(observed, 0, 'rules_breach');
    assert.ok(!button(card, practiceButton), 'The public card exposed admin practice');
    const opened = observed.screens.length;
    click(player, card, 'rules_breach');
    const rules = await nextScreen(observed, opened, 'next');
    assert.match(JSON.stringify(rules.body), /beacon/i);
    const advanced = observed.screens.length;
    click(player, rules, 'next');
    await until(() => observed.screens.slice(advanced).some((screen) =>
      JSON.stringify(screen.body).includes('G36') && JSON.stringify(screen.body).includes('Garand')),
    'The Breach guide did not show the selectable kits');
  } finally {
    observed.stop();
  }
});

test('Ordinary players cannot start admin practice or skip the public TTT minimum', async ({ player, createPlayer }) => {
  await ready('default');
  const admin = await createPlayer();
  await admin.makeOp();
  const observed = observe(player);
  try {
    const origin = await seed(admin, player, observed, 2);
    player.chat('/arcevents admin solo ttt');
    await expect(player).toHaveReceivedMessage(/You do not have access to this action/);
    await waitForQa(admin, 'status', idle);

    const join = 'action_menu_event_join_name';
    const card = await openCard(player, observed, tttButton, join);
    assert.ok(!button(card, practiceButton), 'The ordinary TTT card exposed admin practice');
    click(player, card, join);
    await expect(player).toHaveReceivedMessage(/You joined the queue/);
    player.chat('/arcevents start ttt');
    await expect(player).toHaveReceivedMessage(/Not enough players to start yet/);
    await waitForQa(admin, 'status', { ...idle, queue: 1 });
    player.chat('/arcevents leave');
    await waitForQa(admin, 'status', idle);
    await restoreObserved(player, observed, origin);
  } finally {
    player.chat('/arcevents leave');
    observed.stop();
    admin.bot.quit();
  }
});

combatPractice();

test('Admin solo Disasters runs a real hazard round with a moving rival and skips public stats', async (fixture) => {
  await withPractice(fixture, 'disasters', { world: 'arcevents_disasters_coast', participants: 2 }, async (player) => {
    await expect(player).toHaveReceivedMessage(/Meteors in \d+s/);
    await movingRivals(player, 1, { matches: companion });
    await expect(player).toHaveReceivedMessage(/Winners:/, { timeout: 25000 });
  });
});

test('Admin solo Fishing issues its rod alongside a practice fisherman and restores the player', async (fixture) => {
  await withPractice(fixture, 'fishing', { world: 'arcevents_fishing_archipelago_v2', participants: 1 }, async (player) => {
    await until(() => hasIssuedItem(player, 'fishing_rod'), 'Fishing did not issue its rod');
    const angler = await until(() => player.bot.nearestEntity((entity) => companion(entity) && entity.heldItem?.name === 'fishing_rod'),
      'The practice fisherman was not visible with a rod');
    // 26.3 sends a dedicated swing packet instead of the legacy entity animation event.
    let swing;
    const cast = (packet) => { if (packet.entityId === angler.id) swing = packet; };
    player.bot._client.on('swing_animation', cast);
    try {
      await until(() => swing, 'The practice fisherman did not cast or reel');
      assert.equal(swing.hand, 0, 'The angler must use the hand holding the rod');
      assert.equal(swing.animationType, 1, 'Expected a visible WHACK swing');
      assert.equal(swing.duration, 6);
    } finally {
      player.bot._client.removeListener('swing_animation', cast);
    }
    player.chat('/arcevents leave');
  });
});

test('Admin solo Zombies starts a real hostile encounter and restores the player', async (fixture) => {
  await withPractice(fixture, 'zombies', { world: 'arcevents_zombies_store', participants: 1 }, async (player) => {
    await until(() => hasIssuedItem(player, 'five_seven'), 'Zombies did not issue its starting firearm');
    await until(() => player.bot.nearestEntity((entity) => /^(zombie|husk)$/.test(entity.name)),
      'The first wave did not spawn a native enemy', 30000);
    player.chat('/arcevents leave');
  });
});

test('Admin solo Apocalypse enters the shared expedition and restores the player on leave', async (fixture) => {
  await withPractice(fixture, 'apocalypse', {
    world: 'arcevents_apocalypse_v2',
    enter: async (player, observed) => {
      const start = 'action_apocalypse_campaign_common_name';
      click(player, await openCard(player, observed, 'action_apocalypse_menu_name', start), start);
    },
  }, async (player) => {
    await until(() => hasIssuedItem(player, 'iron_axe'), 'Apocalypse did not issue its starter tools');
    player.chat('/arcevents leave');
  });
});
