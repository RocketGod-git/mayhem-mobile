import test from 'node:test';
import assert from 'node:assert/strict';
import { PttGate } from '../dist/ptt-gate.js';

function rig(timeoutMs = 180_000) {
  const r = { keys: 0, unkeys: 0, releases: 0, timeouts: 0, noMic: 0, pending: [], micOpen: false };
  r.gate = new PttGate({
    openMic: () => new Promise(res => r.pending.push(ok => { r.micOpen = ok; res(ok); })),
    releaseMic: () => { r.releases++; r.micOpen = false; },
    unkey: () => { r.unkeys++; },
    onTimeout: () => { r.timeouts++; },
    timeoutMs,
  });
  r.key = () => { r.keys++; return true; };
  r.down = () => r.gate.down(r.key, () => { r.noMic++; });
  r.resolveAll = async (ok = true) => { const p = r.pending.splice(0); p.forEach(f => f(ok)); await new Promise(res => setImmediate(res)); };
  return r;
}

test('release before the microphone opens never keys, and the late microphone is closed', async () => {
  const r = rig();
  r.down();
  r.gate.up();
  await r.resolveAll();
  assert.equal(r.keys, 0);
  assert.equal(r.gate.keyed, false);
  assert.equal(r.micOpen, false, 'the microphone that opened after release must be released');
});

test('a held press keys once the microphone opens, and release unkeys', async () => {
  const r = rig();
  r.down();
  await r.resolveAll();
  assert.equal(r.keys, 1);
  assert.equal(r.gate.keyed, true);
  assert.equal(r.micOpen, true);
  r.gate.up();
  assert.equal(r.unkeys, 1);
  assert.equal(r.gate.keyed, false);
  assert.equal(r.micOpen, false, 'release must close the microphone');
});

test('repeated key-down events (key repeat) key only once', async () => {
  const r = rig();
  r.down(); r.down(); r.down();
  await r.resolveAll();
  r.down();
  await r.resolveAll();
  assert.equal(r.keys, 1);
  r.gate.up();
});

test('press, release, press again while the first open is pending: only the held press keys', async () => {
  const r = rig();
  r.down(); r.gate.up(); r.down();
  await r.resolveAll();
  assert.equal(r.keys, 1);
  assert.equal(r.gate.keyed, true);
  r.gate.up();
  assert.equal(r.unkeys, 1);
});

test('press, release, press, release before any open resolves: nothing keys', async () => {
  const r = rig();
  r.down(); r.gate.up(); r.down(); r.gate.up();
  await r.resolveAll();
  assert.equal(r.keys, 0);
  assert.equal(r.micOpen, false);
});

test('no microphone: nothing keys and the failure is reported', async () => {
  const r = rig();
  r.down();
  await r.resolveAll(false);
  assert.equal(r.keys, 0);
  assert.equal(r.noMic, 1);
});

test('the transmit time-out unkeys a held press, and key repeat does not key again until release', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const r = rig(1000);
  r.down();
  await r.resolveAll();
  assert.equal(r.keys, 1);
  t.mock.timers.tick(999);
  assert.equal(r.unkeys, 0);
  t.mock.timers.tick(1);
  assert.equal(r.unkeys, 1);
  assert.equal(r.timeouts, 1);
  assert.equal(r.gate.keyed, false);
  assert.equal(r.micOpen, false, 'the time-out must close the microphone');
  r.down();
  await r.resolveAll();
  assert.equal(r.keys, 1, 'held key after a time-out must not key again');
  r.gate.up();
  r.down();
  await r.resolveAll();
  assert.equal(r.keys, 2, 'a fresh press after release keys again');
  r.gate.up();
});

test('release cancels the time-out', async (t) => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const r = rig(1000);
  r.down();
  await r.resolveAll();
  r.gate.up();
  t.mock.timers.tick(5000);
  assert.equal(r.timeouts, 0);
  assert.equal(r.unkeys, 1);
  assert.equal(r.micOpen, false);
});
