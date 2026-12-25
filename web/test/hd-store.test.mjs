import test from 'node:test';
import assert from 'node:assert/strict';
import { hdLogoKey, hdParseLogoKey, hdStationsJson } from '../dist/hd-store.js';

const LOGO = 'data:image/png;base64,' + 'A'.repeat(80_000);
const rec = (hz, logos = {}) => ({ hz, call: 'WXYZ', slogan: '', longName: '', message: '', facility: 1, country: 'US', lat: 40, lon: -74, altM: 10,
  programs: [{ n: 0, type: 1, typeName: 'News', title: 't', artist: 'a' }], data: [], firstMs: 1, lastMs: 2, frames: 3, logos });

test('station records kept in localStorage carry no logos', () => {
  const json = hdStationsJson([rec(98_100_000, { 0: LOGO, 1: LOGO }), rec(101_100_000, { 0: LOGO })].values(), new Map());
  assert.ok(!json.includes('data:'));
  assert.ok(json.length < 2_000);
  for (const r of JSON.parse(json)) assert.equal('logos' in r, false);
});

test('every other field of a station survives the round trip', () => {
  const r = rec(98_100_000, { 0: LOGO });
  const [back] = JSON.parse(hdStationsJson([r], new Map()));
  const { logos: _l, ...want } = r;
  assert.deepEqual(back, want);
});

test('logos an older version kept stay in localStorage until they are moved', () => {
  const old = { 0: 'data:image/png;base64,OLD' };
  const stations = [rec(98_100_000, { 0: 'data:image/png;base64,OLD', 1: LOGO }), rec(101_100_000, { 0: LOGO })];
  const unmoved = new Map([[98_100_000, old]]);
  const [a, b] = JSON.parse(hdStationsJson(stations, unmoved));
  assert.deepEqual(a.logos, old);
  assert.equal('logos' in b, false);
  unmoved.clear();
  assert.ok(!hdStationsJson(stations, unmoved).includes('data:'));
});

test('a logo key reads back as the station and program it was made from', () => {
  for (const [hz, p] of [[98_100_000, 0], [107_900_000, '3'], [88_100_000, 7]]) assert.deepEqual(hdParseLogoKey(hdLogoKey(hz, p)), { hz, program: String(p) });
  for (const bad of ['', '98100000', 'x/0', '98100000/', '/0', '98100000/0/1']) assert.equal(hdParseLogoKey(bad), null);
});
