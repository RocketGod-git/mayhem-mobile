import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { TX_BLOCKED, blockedBand } from '../dist/tx-bands.js';
import { Tx } from '../dist/tx.js';

const vectors = JSON.parse(readFileSync(new URL('../../testdata/vectors/tx-bands.json', import.meta.url), 'utf8'));

function storage(saved = {}) {
  const m = new Map(Object.entries(saved));
  const ls = { getItem: k => (m.has(k) ? m.get(k) : null), setItem: (k, v) => { m.set(k, String(v)); }, removeItem: k => { m.delete(k); } };
  Object.defineProperty(globalThis, 'localStorage', { value: ls, configurable: true, writable: true });
  return m;
}

// A HackRF that is streaming and records every job handed to it instead of keying.
function rig(saved = { 'mayhem.tx': '1' }) {
  storage(saved);
  const jobs = [];
  const radio = { running: true, transmit(job) { jobs.push(job); return true; }, abortTx() {} };
  const tx = new Tx(() => radio);
  let status = '';
  tx.onStatus = s => { status = s; };
  tx.acknowledgeSafety();
  return { tx, jobs, status: () => status };
}

test('the band table is the shared table', () => {
  assert.deepEqual(TX_BLOCKED.map(b => ({ ...b })), vectors.bands);
});

test('every shared frequency vector lands in the band it names', () => {
  for (const v of vectors.frequencies) assert.equal(blockedBand(v.hz)?.name ?? null, v.blocked, `${v.hz} Hz`);
});

test('every shared span vector lands in the band it names', () => {
  for (const v of vectors.spans) assert.equal(blockedBand(v.loHz, v.hiHz)?.name ?? null, v.blocked, `${v.loHz}-${v.hiHz} Hz`);
});

test('a fresh install starts with transmit and protected bands off', () => {
  storage();
  const tx = new Tx(() => null);
  assert.equal(tx.enabled, false);
  assert.equal(tx.allowProtected, false);
});

test('a saved transmit choice is kept, on or off', () => {
  storage({ 'mayhem.tx': '1' });
  assert.equal(new Tx(() => null).enabled, true);
  storage({ 'mayhem.tx': '0' });
  assert.equal(new Tx(() => null).enabled, false);
});

test('the protected-band override is saved and read back', () => {
  const m = storage({ 'mayhem.tx': '1' });
  new Tx(() => null).setAllowProtected(true);
  assert.equal(m.get('mayhem.tx.protected'), '1');
  assert.equal(new Tx(() => null).allowProtected, true);
});

test('a protected frequency never reaches the radio until the override is on', () => {
  for (const hz of [1_575_420_000, 121_500_000, 243_000_000, 406_025_000, 1_030_000_000, 881_520_000, 2_140_000_000]) {
    const r = rig();
    assert.equal(r.tx.sigGen(hz, 'cw'), false, `${hz} Hz`);
    assert.equal(r.jobs.length, 0, `${hz} Hz keyed`);
    assert.equal(r.status(), `blocked: ${blockedBand(hz).name}. Allow protected bands in Settings`);
    r.tx.setAllowProtected(true);
    assert.equal(r.tx.sigGen(hz, 'cw'), true, `${hz} Hz with the override`);
    assert.equal(r.jobs.length, 1);
  }
});

test('an open frequency transmits with the override off', () => {
  const r = rig();
  assert.equal(r.tx.sigGen(433_920_000, 'cw'), true);
  assert.equal(r.jobs.length, 1);
});

test('ADS-B on 1090 MHz needs the override', () => {
  const r = rig();
  assert.equal(r.tx.adsb('ABCDEF', 0, 0), false);
  assert.equal(r.jobs.length, 0);
  assert.match(r.status(), /1090 MHz ADS-B/);
  r.tx.setAllowProtected(true);
  assert.equal(r.tx.adsb('ABCDEF', 0, 0), true);
  assert.equal(r.jobs[0].freqHz, 1_090_000_000);
});

test('ADS-B refuses a missing or malformed ICAO address, even with the override on', () => {
  for (const icao of ['', '   ', '000000', 'A19E4', 'GGGGGG', 'A19E431']) {
    const r = rig({ 'mayhem.tx': '1', 'mayhem.tx.protected': '1' });
    assert.equal(r.tx.adsb(icao, 0, 0), false, JSON.stringify(icao));
    assert.equal(r.jobs.length, 0, JSON.stringify(icao));
    assert.match(r.status(), /^ICAO address/);
  }
});

test('the hopper is refused when any hop lands in a protected band', () => {
  const r = rig();
  assert.equal(r.tx.frequencyHopper([433_100_000, 433_500_000, 1_090_000_000], 20), false);
  assert.equal(r.jobs.length, 0);
  assert.match(r.status(), /1090 MHz ADS-B/);
  assert.equal(r.tx.frequencyHopper([433_100_000, 433_500_000], 20), true);
});

test('a replay is refused when its sample rate reaches into a protected band', () => {
  const r = rig();
  assert.equal(r.tx.replay('x.c8', new Int8Array(64), 1_555_000_000, 10_000_000), false);
  assert.match(r.status(), /GNSS L1/);
  assert.equal(r.tx.replay('x.c8', new Int8Array(64), 1_550_000_000, 10_000_000), true);
});
