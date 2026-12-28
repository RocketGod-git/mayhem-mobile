import test from 'node:test';
import assert from 'node:assert/strict';
import { offlineInfo } from '../dist/callsign.js';

const country = (c) => offlineInfo(c).country;

test('KC4 is Antarctica only for KC4AAx and KC4USx, otherwise a US call', () => {
  assert.equal(country('KC4ABC'), 'United States');
  assert.equal(country('KC4XY'), 'United States');
  assert.equal(country('KC4AA'), 'United States');
  assert.equal(country('KC4AAA'), 'Antarctica');
  assert.equal(country('KC4AAF'), 'Antarctica');
  assert.equal(country('KC4USV'), 'Antarctica');
  assert.equal(offlineInfo('KC4AAA').continent, 'AN');
  assert.equal(country('KC4AAA/P'), 'Antarctica');
});

test('KG4 is Guantanamo Bay only for 2x2 calls, otherwise a US call', () => {
  assert.equal(country('KG4AB'), 'Guantanamo Bay');
  assert.equal(country('KG4ABC'), 'United States');
  assert.equal(country('KG4A'), 'United States');
  assert.equal(offlineInfo('KG4ABC').qth, 'call area 4 · Southeast');
});

test('other prefixes are unchanged', () => {
  assert.equal(country('KH6ABC'), 'Hawaii');
  assert.equal(country('KP4XY'), 'Puerto Rico');
  assert.equal(country('W1AW'), 'United States');
  assert.equal(country('VK0EK'), 'Antarctica / Heard Is.');
});
