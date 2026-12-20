import { readFileSync } from 'node:fs';

export const arenas = JSON.parse(process.env.ARC_EVENTS_E2E_AUTHORED_ARENAS ??
  readFileSync(new URL('./authored-arenas.json', import.meta.url), 'utf8'));
