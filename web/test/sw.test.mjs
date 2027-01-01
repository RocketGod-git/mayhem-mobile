import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import vm from 'node:vm';
import { CACHE_NAMES, APP_CACHE } from '../dist/util/cache-names.js';

const SW = readFileSync(new URL('../sw.js', import.meta.url), 'utf8');

class FakeCache {
  constructor() { this.m = new Map(); }
  async match(k) { const e = this.m.get(String(k)); return e ? new Response(e.body, { status: e.status, headers: e.headers }) : undefined; }
  async put(k, res) { this.m.set(String(k), { body: await res.text(), status: res.status, headers: [...res.headers] }); }
  async delete(k) { return this.m.delete(String(k)); }
  async keys() { return [...this.m.keys()]; }
}
class FakeCaches {
  constructor() { this.m = new Map(); }
  async open(n) { if (!this.m.has(n)) this.m.set(n, new FakeCache()); return this.m.get(n); }
  async keys() { return [...this.m.keys()]; }
  async delete(n) { return this.m.delete(n); }
  async match(k) { for (const c of this.m.values()) { const r = await c.match(k); if (r) return r; } return undefined; }
}

function loadSw(fetchFn) {
  const listeners = {};
  const caches = new FakeCaches();
  const self = {
    addEventListener: (t, f) => { listeners[t] = f; },
    skipWaiting: () => {},
    clients: { claim: async () => {} },
    location: new URL('https://example.test/'),
  };
  const ctx = vm.createContext({ self, caches, fetch: fetchFn, Response, Request, URL, setTimeout, clearTimeout, Promise, JSON, Date, Set, Map, Array, Number, String, Error });
  vm.runInContext(SW, ctx);
  return { ctx, caches, listeners };
}

test('sw.js keeps the same caches the page uses, and activate deletes only the others', async () => {
  const { ctx, caches, listeners } = loadSw(async () => { throw new Error('offline'); });
  assert.deepEqual([...vm.runInContext('KEEP', ctx)].sort(), [...CACHE_NAMES].sort());
  for (const n of [...CACHE_NAMES, 'mayhem-mobile-v2', 'mayhem-tiles-v0']) await caches.open(n);
  let wait;
  listeners.activate({ waitUntil: (p) => { wait = p; } });
  await wait;
  assert.deepEqual((await caches.keys()).sort(), [...CACHE_NAMES].sort());
});

test('an unfinished save leaves the list the page counts missing files from, and the next run fetches only the missing file', async () => {
  const list = { commit: 'abc1234', files: ['./build/app.js', './build/dsp-worker.js', './styles.css', './atlas/v1/index.json'] };
  let failing = new Set(['./build/dsp-worker.js']);
  const fetched = [];
  const fetchFn = async (url) => {
    const u = String(url);
    fetched.push(u);
    if (u === './precache.json') return new Response(JSON.stringify(list), { status: 200 });
    if (failing.has(u)) throw new TypeError('network error');
    return new Response(`body of ${u}`, { status: 200 });
  };
  const { ctx, caches } = loadSw(fetchFn);
  const app = await caches.open(APP_CACHE);

  await ctx.precache();
  const shown = await app.match('./precache.json');
  assert.ok(shown, 'the Settings offline line reads this list');
  const missing = [];
  for (const f of (await shown.json()).files) if (!(await app.match(f)) && !f.startsWith('./atlas/')) missing.push(f);
  assert.deepEqual(missing, ['./build/dsp-worker.js']);
  assert.ok(await app.match('./build/app.js'));
  assert.equal(await app.match('./build/dsp-worker.js'), undefined);
  assert.ok(!fetched.includes('./atlas/v1/index.json'));

  failing = new Set();
  fetched.length = 0;
  await ctx.precache();
  assert.deepEqual(fetched, ['./precache.json', './build/dsp-worker.js']);
  const saved = await app.match('./precache.json');
  assert.equal((await saved.json()).commit, 'abc1234');
  assert.equal(await app.match('./precache-progress.json'), undefined, 'a complete save leaves nothing to resume');

  fetched.length = 0;
  await ctx.precache();
  assert.deepEqual(fetched, ['./precache.json']);
});

test('a new deploy fetches every file again, even after an unfinished run of the old one', async () => {
  let list = { commit: 'old', files: ['./a.js', './b.js'] };
  let failing = new Set(['./b.js']);
  const fetched = [];
  const fetchFn = async (url) => {
    const u = String(url);
    fetched.push(u);
    if (u === './precache.json') return new Response(JSON.stringify(list), { status: 200 });
    if (failing.has(u)) return new Response('nope', { status: 503 });
    return new Response(`body of ${u}`, { status: 200 });
  };
  const { ctx, caches } = loadSw(fetchFn);
  await ctx.precache();
  list = { commit: 'new', files: ['./a.js', './b.js'] };
  failing = new Set();
  fetched.length = 0;
  await ctx.precache();
  assert.deepEqual(fetched.sort(), ['./', './a.js', './b.js', './precache.json'].sort());
  assert.equal((await (await (await caches.open(APP_CACHE)).match('./precache.json')).json()).commit, 'new');
});
