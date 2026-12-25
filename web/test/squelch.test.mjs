import test from 'node:test';
import assert from 'node:assert/strict';
import { SquelchFloor } from '../dist/dsp/squelch.js';

const BLOCK = 32768;

// feeds `db` for `seconds` in 64 KB USB buffers at `rate`, returning the open state of every block
function run(sq, db, seconds, rate, thresholdDb) {
  const dt = BLOCK / rate, n = Math.round(seconds / dt), out = [];
  for (let k = 0; k < n; k++) out.push(sq.update(typeof db === 'function' ? db(k * dt) : db, dt, thresholdDb));
  return out;
}

function settledOn(noiseDb, rate, thresholdDb) {
  const sq = new SquelchFloor();
  run(sq, noiseDb, 2, rate, thresholdDb);
  return sq;
}

test('one 2 Msps buffer moves the floor as the old per-buffer steps did', () => {
  const down = new SquelchFloor(); down.update(0, BLOCK / 2e6, 0); down.update(-10, BLOCK / 2e6, 0);
  assert.ok(Math.abs(down.floor - -2) < 0.01, `down step ${down.floor}`);
  const up = new SquelchFloor(); up.update(0, BLOCK / 2e6, 0); up.update(10, BLOCK / 2e6, 0);
  assert.ok(Math.abs(up.floor - 0.02) < 0.0005, `up step ${up.floor}`);
});

test('the floor rises at the same speed at 2 and 20 Msps', () => {
  const floors = [2e6, 20e6].map(rate => {
    const sq = settledOn(-40, rate, 10);
    run(sq, -35, 8, rate, 10);
    return sq.floor;
  });
  // about one time constant: 63 % of the 5 dB step
  assert.ok(Math.abs(floors[0] - floors[1]) < 0.05, `floors ${floors}`);
  assert.ok(floors[0] > -38.4 && floors[0] < -36.4, `floor after 8 s ${floors[0]}`);
});

test('the floor falls at the same speed at 2 and 20 Msps', () => {
  const floors = [2e6, 20e6].map(rate => {
    const sq = settledOn(-40, rate, 10);
    run(sq, -50, 5 * BLOCK / 2e6, rate, 10);
    return sq.floor;
  });
  assert.ok(Math.abs(floors[0] - floors[1]) < 0.01, `floors ${floors}`);
  assert.ok(floors[1] > -47.2 && floors[1] < -46.2, `floor after 82 ms ${floors[1]}`);
});

for (const rate of [2e6, 20e6]) {
  test(`a steady carrier keeps the squelch open for a minute at ${rate / 1e6} Msps`, () => {
    const sq = settledOn(-40, rate, 10);
    assert.equal(sq.open, false);
    const opens = run(sq, -10, 60, rate, 10);
    assert.ok(opens.every(o => o), `closed after ${opens.indexOf(false) * BLOCK / rate} s`);
    assert.ok(sq.floor < -25, `floor crept to ${sq.floor}`);
    // and closes again as soon as it drops
    assert.equal(run(sq, -40, 0.05, rate, 10).at(-1), false);
  });
}

test('after a retune onto noisier ground the floor climbs until the squelch closes', () => {
  const sq = settledOn(-40, 2e6, 10);
  sq.retuned();
  const opens = run(sq, -25, 20, 2e6, 10);
  const closedAt = opens.indexOf(false) * BLOCK / 2e6;
  assert.ok(opens.at(-1) === false && closedAt > 1 && closedAt < 12, `closed at ${closedAt} s`);
  // the channel is settled again: a carrier over the new floor holds
  assert.ok(run(sq, 0, 60, 2e6, 10).every(o => o));
});

for (const rate of [2e6, 20e6]) {
  test(`a retune onto a carrier already up keeps the squelch open for a minute at ${rate / 1e6} Msps`, () => {
    const sq = settledOn(-60, rate, 10);
    sq.retuned();
    const opens = run(sq, -30, 60, rate, 10);
    assert.ok(opens.every(o => o), `closed after ${opens.indexOf(false) * BLOCK / rate} s`);
    assert.equal(run(sq, -60, 0.05, rate, 10).at(-1), false);
  });
}

test('a noise step bigger than the squelch on a closed channel closes it again within a minute', () => {
  const sq = settledOn(-60, 2e6, 12);
  assert.equal(sq.open, false);
  run(sq, -52, 0.9, 2e6, 12);
  const opens = run(sq, -44, 120, 2e6, 12);
  const lastOpen = opens.lastIndexOf(true) * BLOCK / 2e6;
  assert.ok(opens.at(-1) === false && lastOpen < 60, `last open at ${lastOpen} s, floor ${sq.floor}`);
});

test('squelch off always passes audio and still tracks the floor', () => {
  const sq = new SquelchFloor();
  assert.ok(run(sq, t => (t < 1 ? -40 : -60), 3, 2e6, 0).every(o => o));
  assert.ok(sq.floor < -59);
});
