import test from 'node:test';
import assert from 'node:assert/strict';

class MemStorage {
  constructor() { this.m = new Map(); }
  get length() { return this.m.size; }
  key(i) { return [...this.m.keys()][i] ?? null; }
  getItem(k) { return this.m.has(k) ? this.m.get(k) : null; }
  setItem(k, v) { this.m.set(k, String(v)); }
  removeItem(k) { this.m.delete(k); }
  clear() { this.m.clear(); }
}
globalThis.localStorage = new MemStorage();
const { lookupWantedIds, lookupWanted, LOOKUP_MAX } = await import('../dist/hamid-net.js');
const { HamIdResolver } = await import('../dist/dsp/hamid/resolve.js');

const DAY = 86_400_000;
const radioid = (id) => JSON.stringify({ results: [{ id, callsign: `K${id}`, fname: 'A', surname: 'B', city: 'C', state: 'D', country: 'E' }] });
const lookupKeys = () => [...localStorage.m.keys()].filter(k => /^hamid\.(id|nxdn|call)\./.test(k));
const put = (k, at, text) => localStorage.setItem(k, JSON.stringify({ at, text }));

test('lookups stay at most LOOKUP_MAX, the oldest go first, and other settings are untouched', async () => {
  localStorage.clear();
  const now = Date.now();
  localStorage.setItem('mayhem.tx', '1');
  put('hamid.bm.tg', now - 3 * DAY, 'talkgroups');
  for (let i = 0; i < LOOKUP_MAX + 40; i++) put(`hamid.id.${1_000_000 + i}`, now - DAY - i * 1000, radioid(1_000_000 + i));
  globalThis.fetch = async (url) => new Response(radioid(Number(new URL(url).searchParams.get('id'))), { status: 200 });
  const res = new HamIdResolver();
  res.wantedIds.add(3_100_001);
  assert.equal(await lookupWantedIds(res), 1);
  const keys = lookupKeys();
  assert.equal(keys.length, LOOKUP_MAX);
  assert.ok(keys.includes('hamid.id.3100001'), 'the new answer is stored');
  assert.ok(keys.includes('hamid.id.1000000'), 'the newest old answer stays');
  assert.ok(!keys.includes(`hamid.id.${1_000_000 + LOOKUP_MAX + 39}`), 'the oldest answer goes');
  assert.equal(localStorage.getItem('mayhem.tx'), '1');
  assert.ok(localStorage.getItem('hamid.bm.tg'));
});

test('expired answers and misses are deleted when a new lookup is stored', async () => {
  localStorage.clear();
  const now = Date.now();
  put('hamid.call.OLD1', now - 31 * DAY, '{"status":"VALID"}');
  put('hamid.id.2000001', now - 2 * DAY, '');
  put('hamid.nxdn.4001', now - 2 * DAY, '');
  put('hamid.id.2000002', now - 2 * DAY, radioid(2_000_002));
  put('hamid.call.MISS', now - 3_600_000, '');
  globalThis.fetch = async () => new Response('{"status":"INVALID"}', { status: 200 });
  const res = new HamIdResolver();
  res.wanted.add('W1AW');
  await lookupWanted(res);
  assert.deepEqual(lookupKeys().sort(), ['hamid.call.MISS', 'hamid.call.W1AW', 'hamid.id.2000002']);
});
