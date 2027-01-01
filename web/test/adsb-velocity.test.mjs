import test from 'node:test';
import assert from 'node:assert/strict';
import { groundVelocity } from '../dist/dsp/adsb.js';

const bytes = hex => Uint8Array.from(hex.match(/../g), h => parseInt(h, 16));

// 8D485020994409940838175B284F: the subtype 1 example from "The 1090 Megahertz Riddle" (159.2 kt, 182.88 deg, -832 ft/min)
test('subtype 1 airborne velocity', () => {
  assert.deepEqual(groundVelocity(bytes('8D485020994409940838175B284F')), { gs: 159, track: 182, vr: -832 });
});

test('subtype 2 (supersonic) counts its east and north speeds in 4 kt steps', () => {
  const msg = bytes('8D485020994409940838175B284F');
  msg[4] = (19 << 3) | 2;
  // 4 x (-8, -159) kt = 636.8 kt, rounded once at the end
  assert.deepEqual(groundVelocity(msg), { gs: 637, track: 182, vr: -832 });
});

test('subtypes 3 and 4 (airspeed and heading) give no ground speed', () => {
  const msg = bytes('8D485020994409940838175B284F');
  msg[4] = (19 << 3) | 3;
  assert.deepEqual(groundVelocity(msg), {});
});
