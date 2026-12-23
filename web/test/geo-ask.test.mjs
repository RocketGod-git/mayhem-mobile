import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { canUseCaptureLocation, geoStep, geoRead, watchGeoPerm, readNotNow, writeNotNow, GEO_WHY } from '../dist/geo-ask.js';

function fakeNav({ perm, active, activation = true, throws = false } = {}) {
  const calls = [];
  const status = { state: perm, onchange: null };
  const nav = {
    geolocation: { getCurrentPosition: (ok, fail, opts) => calls.push(opts) },
    permissions: perm === undefined ? undefined : { query: async () => { if (throws) throw new TypeError('not supported'); return status; } },
  };
  if (activation) nav.userActivation = { isActive: !!active };
  return { nav, calls, status };
}
const noop = () => undefined;

test('a capture cannot use a cached location on another screen or without permission', () => {
  for (const perm of ['unknown', 'denied', 'prompt']) assert.equal(canUseCaptureLocation('protopirate', perm), false);
  assert.equal(canUseCaptureLocation('devices', 'granted'), false);
  assert.equal(canUseCaptureLocation(null, 'granted'), false);
  assert.equal(canUseCaptureLocation('protopirate', 'granted'), true);
});

test('granted reads at once, prompt and unknown show the card, denied shows the blocked card', () => {
  const base = { api: true, known: false, notNow: false };
  assert.equal(geoStep({ ...base, perm: 'granted' }), 'read');
  assert.equal(geoStep({ ...base, perm: 'prompt' }), 'ask');
  assert.equal(geoStep({ ...base, perm: 'unknown' }), 'ask');
  assert.equal(geoStep({ ...base, perm: 'denied' }), 'blocked');
});

test('a known position or "Not now" hides the card, a granted permission still reads', () => {
  for (const perm of ['prompt', 'unknown', 'denied']) {
    assert.equal(geoStep({ api: true, perm, known: true, notNow: false }), 'none');
    assert.equal(geoStep({ api: true, perm, known: false, notNow: true }), 'none');
  }
  assert.equal(geoStep({ api: true, perm: 'granted', known: true, notNow: true }), 'read');
  assert.equal(geoStep({ api: false, perm: 'prompt', known: false, notNow: false }), 'none');
});

test('no reading before a tap unless the permission is already granted', () => {
  for (const perm of ['prompt', 'unknown', 'denied']) {
    const { nav, calls } = fakeNav({ perm, active: true });
    assert.equal(geoRead(nav, perm, false, noop, noop, {}), false);
    assert.equal(calls.length, 0, `${perm}: read without a tap`);
  }
  const g = fakeNav({ perm: 'granted', active: false });
  assert.equal(geoRead(g.nav, 'granted', false, noop, noop, {}), true);
  assert.equal(g.calls.length, 1);
});

test('a tap reads once, and a "tap" the browser did not see is refused', () => {
  const t = fakeNav({ perm: 'prompt', active: true });
  assert.equal(geoRead(t.nav, 'prompt', true, noop, noop, { maximumAge: 0 }), true);
  assert.deepEqual(t.calls, [{ maximumAge: 0 }]);
  const late = fakeNav({ perm: 'prompt', active: false });
  assert.equal(geoRead(late.nav, 'prompt', true, noop, noop, {}), false);
  assert.equal(late.calls.length, 0);
  const old = fakeNav({ perm: 'prompt', activation: false });
  assert.equal(geoRead(old.nav, 'prompt', true, noop, noop, {}), true);
});

test('the permission state is read and followed, a missing or failing API is unknown', async () => {
  const seen = [];
  const f = fakeNav({ perm: 'prompt' });
  assert.equal(await watchGeoPerm(f.nav, p => seen.push(p)), 'prompt');
  f.status.state = 'denied'; f.status.onchange();
  f.status.state = 'granted'; f.status.onchange();
  assert.deepEqual(seen, ['denied', 'granted']);
  assert.equal(await watchGeoPerm(fakeNav({}).nav, noop), 'unknown');
  assert.equal(await watchGeoPerm(fakeNav({ perm: 'prompt', throws: true }).nav, noop), 'unknown');
});

test('"Not now" is kept per app and survives bad storage', () => {
  let raw = writeNotNow(readNotNow(null), 'adsb', true);
  raw = writeNotNow(readNotNow(raw), 'sondes', true);
  assert.deepEqual([...readNotNow(raw)], ['adsb', 'sondes']);
  raw = writeNotNow(readNotNow(raw), 'adsb', false);
  assert.deepEqual([...readNotNow(raw)], ['sondes']);
  assert.deepEqual([...readNotNow('{not json')], []);
  assert.deepEqual([...readNotNow('{"a":1}')], []);
  assert.deepEqual([...readNotNow('[1,"ais"]')], ['ais']);
});

test('only the gate in geo-ask.ts touches navigator.geolocation', () => {
  const src = new URL('../src/', import.meta.url).pathname;
  const files = [];
  const walk = d => { for (const n of readdirSync(d)) { const p = join(d, n); if (statSync(p).isDirectory()) walk(p); else if (p.endsWith('.ts')) files.push(p); } };
  walk(src);
  const bad = files.filter(f => !f.endsWith('/geo-ask.ts')).filter(f => /\.geolocation\b|getCurrentPosition|watchPosition/.test(readFileSync(f, 'utf8')));
  assert.deepEqual(bad, []);
});

test('the card text for Weather Balloons says what goes to SondeHub and how precisely', () => {
  assert.match(GEO_WHY.sondes, /SondeHub/);
  assert.match(GEO_WHY.sondes, /10 m/);
  // 4 decimal places of latitude are 11 m: the card's "about 10 m" holds only while the query sends 4
  const hub = readFileSync(new URL('../src/sondehub.ts', import.meta.url), 'utf8');
  assert.match(hub, /sondes\?lat=\$\{lat\.toFixed\(4\)\}&lon=\$\{lon\.toFixed\(4\)\}/);
  for (const [app, why] of Object.entries(GEO_WHY)) assert.ok(/stays on this device|sends your position/.test(why), app);
});
