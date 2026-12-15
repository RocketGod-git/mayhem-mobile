import test from 'node:test';
import assert from 'node:assert/strict';
import { nextLaunchMs } from '../dist/sondehub.js';

const site = (times) => ({ id: 'x', name: 'x', lat: 0, lon: 0, types: [], times });
const at = (iso) => Date.parse(iso);

// 2026-12-15 is a Tuesday, 2026-12-20 a Sunday
test('a daily time (day 0) launches an hour before it, every day', () => {
  assert.equal(nextLaunchMs(site(['0:12:00']), at('2026-12-15T10:00:00Z')), at('2026-12-15T11:00:00Z'));
  assert.equal(nextLaunchMs(site(['0:12:00']), at('2026-12-15T13:00:00Z')), at('2026-12-16T11:00:00Z'));
});

test('a weekly time only matches its weekday, 1 = Monday to 7 = Sunday', () => {
  assert.equal(nextLaunchMs(site(['4:12:00']), at('2026-12-15T10:00:00Z')), at('2026-12-17T11:00:00Z'));
  assert.equal(nextLaunchMs(site(['2:12:00']), at('2026-12-15T10:00:00Z')), at('2026-12-15T11:00:00Z'));
  assert.equal(nextLaunchMs(site(['1:12:00']), at('2026-12-15T10:00:00Z')), at('2026-12-21T11:00:00Z'));
  assert.equal(nextLaunchMs(site(['7:12:00']), at('2026-12-15T10:00:00Z')), at('2026-12-20T11:00:00Z'));
});

test('a weekly launch whose time has passed is next week, after the 90-minute climb window', () => {
  assert.equal(nextLaunchMs(site(['7:12:00']), at('2026-12-20T12:30:00Z')), at('2026-12-20T11:00:00Z'));
  assert.equal(nextLaunchMs(site(['7:12:00']), at('2026-12-20T12:31:00Z')), at('2026-12-27T11:00:00Z'));
});

test('the weekday is that of the nominal time, even when the launch hour falls the day before', () => {
  // Mount Gambier style: Thursday 00:00 UTC goes up Wednesday 23:00
  assert.equal(nextLaunchMs(site(['4:00:00', '1:00:00']), at('2026-12-15T10:00:00Z')), at('2026-12-16T23:00:00Z'));
  // Moree style: Monday, Wednesday, Friday and Sunday at 00:00
  assert.equal(nextLaunchMs(site(['1:00:00', '3:00:00', '5:00:00', '7:00:00']), at('2026-12-15T10:00:00Z')), at('2026-12-15T23:00:00Z'));
  assert.equal(nextLaunchMs(site(['1:00:00', '3:00:00', '5:00:00', '7:00:00']), at('2026-12-16T01:00:00Z')), at('2026-12-17T23:00:00Z'));
});

test('no parseable time is null', () => {
  assert.equal(nextLaunchMs(site(['Irregular']), at('2026-12-15T10:00:00Z')), null);
  assert.equal(nextLaunchMs(site([]), at('2026-12-15T10:00:00Z')), null);
});
