import test from 'node:test';
import assert from 'node:assert/strict';
import { NetSweep, SWEEP_RATE, TONE_OFFSET, leftOutNote, sweepFreqs, sweepSkip, sweepStart } from '../dist/duplex.js';
import { blockedBand } from '../dist/tx-bands.js';

// A PlutoSDR for NetSweep: records every tuneBoth and streams blocks holding the tone, as many a tick as a sweep
// step waits for, so each step measures within a tick.
function fakeRadio() {
  const tunes = [];
  const n = 4096, block = new Int8Array(2 * n);
  for (let k = 0; k < n; k++) {
    const a = 2 * Math.PI * TONE_OFFSET * k / SWEEP_RATE;
    block[2 * k] = Math.round(60 * Math.cos(a)); block[2 * k + 1] = Math.round(60 * Math.sin(a));
  }
  const radio = { blocksOut: 0, async tuneBoth(hz) { tunes.push(hz); return radio.blocksOut; } };
  return { radio, tunes, block };
}

async function sweep(freqs, allowProtected) {
  const { radio, tunes, block } = fakeRadio();
  const s = new NetSweep(radio, SWEEP_RATE);
  const pump = setInterval(() => { for (let j = 0; j < 20; j++) { radio.blocksOut++; s.feed(block); } }, 1);
  const skip = sweepSkip(() => allowProtected);
  const seen = [];
  try {
    const pts = await s.run(freqs, (p, i) => seen.push(i), skip);
    return { pts, tunes, seen, start: sweepStart(freqs, skip), skipped: s.skipped };
  } finally { clearInterval(pump); }
}

const inBand = (hz) => blockedBand(hz + TONE_OFFSET) !== null;

test('with protected bands not allowed, a sweep across GNSS L1 never tunes into it and keeps one point a step', async () => {
  const freqs = sweepFreqs(1_540e6, 1_630e6, 31);
  const { pts, tunes, seen, start, skipped } = await sweep(freqs, false);
  const left = freqs.filter(inBand);
  assert.ok(left.length > 0 && left.length < freqs.length);
  assert.deepEqual(tunes.filter(inBand), []);
  assert.deepEqual(tunes, freqs.filter(f => !inBand(f)));
  assert.equal(pts.length, freqs.length);
  assert.deepEqual(seen, freqs.map((_, i) => i));
  assert.deepEqual(pts.map(p => p.hz), freqs);
  for (const [i, p] of pts.entries()) assert.equal(Number.isNaN(p.db), inBand(freqs[i]), `point ${i} at ${freqs[i]}`);
  assert.deepEqual(skipped, freqs.flatMap((f, i) => (inBand(f) ? [i] : [])));
  assert.equal(start, freqs[0]);
  assert.equal(leftOutNote(left), `${left.length} steps in protected bands left out (GNSS L1/E1/G1). Allow protected bands in Settings to include them.`);
});

test('with protected bands allowed, the same sweep tunes and measures every step', async () => {
  const freqs = sweepFreqs(1_540e6, 1_630e6, 31);
  const { pts, tunes, skipped } = await sweep(freqs, true);
  assert.deepEqual(tunes, freqs);
  assert.equal(pts.length, freqs.length);
  assert.ok(pts.every(p => Number.isFinite(p.db)));
  assert.deepEqual(skipped, []);
});

test('a sweep wholly inside a protected band has nowhere to start its tone and tunes nothing', async () => {
  const freqs = sweepFreqs(1_565e6, 1_600e6, 21);
  const { pts, tunes, start } = await sweep(freqs, false);
  assert.equal(start, null);
  assert.deepEqual(tunes, []);
  assert.equal(pts.length, freqs.length);
  assert.ok(pts.every(p => Number.isNaN(p.db)));
});

test('the tone starts at the first step outside a protected band', async () => {
  const freqs = sweepFreqs(1_570e6, 1_640e6, 15);
  const { tunes, start } = await sweep(freqs, false);
  assert.equal(start, freqs.find(f => !inBand(f)));
  assert.equal(tunes[0], start);
  assert.ok(start + TONE_OFFSET >= 1_610e6);
});
