import test from 'node:test';
import assert from 'node:assert/strict';
import { FleetAuto, AUTO_SURVEY_MS } from '../dist/dsp/fleet/auto.js';

const quiet = now => ({ now, calls: [], playing: '', controlLive: false, systems: 0 });

test('a hold after the app was closed does not add the time away to the turn', () => {
  const T = 1_000_000, a = new FleetAuto(10, T);
  for (let t = T; t <= T + 10_000; t += 500) a.step(quiet(t));
  const back = T + 610_000;
  a.moved(3, back);
  a.pause(quiet(back + 500));
  const left = a.until - (back + 500);
  assert.ok(left > AUTO_SURVEY_MS[0] - 1_000 && left <= AUTO_SURVEY_MS[0], `turn left ${left} ms`);
});

test('a hold still moves the turn on by the time it lasts', () => {
  const T = 1_000_000, a = new FleetAuto(10, T);
  a.moved(2, T);
  for (let t = T + 500; t <= T + 60_000; t += 500) a.pause(quiet(t));
  assert.equal(a.until - (T + 60_000), AUTO_SURVEY_MS[0]);
});
