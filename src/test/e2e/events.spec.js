import { expect, test } from '@drownek/plugwright';

test('relay help leads to a queue that refuses admission without a host and leaves no reservation', async ({ player }) => {
  let marker = player.getMessageBufferIndex();
  player.chat('/events help');
  await expect(player).toHaveReceivedMessage('/arcevents join', { since: marker });
  await expect(player).toHaveReceivedMessage('/arcevents leave', { since: marker });
  marker = player.getMessageBufferIndex();
  player.chat('/arcevents join');
  await expect(player).toHaveReceivedMessage(/Очередь недоступна\.\s+Попробуйте позже\./, { since: marker });
  marker = player.getMessageBufferIndex();
  player.chat('/arcevents status');
  await expect(player).toHaveReceivedMessage(/Вы сейчас не участвуете в матче\./, { since: marker });
  marker = player.getMessageBufferIndex();
  player.chat('/arcevents leave');
  await expect(player).toHaveReceivedMessage(/Вы не в очереди\.\s+Меню: \/arcevents/, { since: marker });
});
