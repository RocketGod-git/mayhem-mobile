import test from 'node:test';
import assert from 'node:assert/strict';
import { Tx } from '../dist/tx.js';

const R = 1_920_000, MIC = 48_000;

// Transmits a mic tone through Tx.fmVoice into a fake HackRF, FM-demodulates the int8 IQ and returns the deviation (Hz) at the tone.
function deviationAt(toneHz, { amp = 0.05, devHz = 5000 } = {}) {
  const radio = { running: true, job: null, transmit(job) { this.job = job; return true; }, abortTx() {} };
  const tx = new Tx(() => radio);
  tx.acknowledgeSafety();
  let n = 0;
  assert.ok(tx.fmVoice(146_520_000, devHz, 0, { read: () => amp * Math.sin(2 * Math.PI * toneHz * n++ / MIC) }));
  const buf = new Int8Array(2 * 96_000), skip = 96_000, total = R / 4;
  let pi = 0, pq = 0, k = 0, re = 0, im = 0, count = 0;
  while (k < skip + total) {
    const len = radio.job.fill(buf) >> 1;
    for (let i = 0; i < len; i++, k++) {
      const ci = buf[2 * i], cq = buf[2 * i + 1];
      const d = Math.atan2(cq * pi - ci * pq, ci * pi + cq * pq);
      pi = ci; pq = cq;
      if (k >= skip && k < skip + total) { const w = 2 * Math.PI * toneHz * k / R; re += d * Math.cos(w); im += d * Math.sin(w); count++; }
    }
  }
  return 2 * Math.hypot(re, im) / count * R / (2 * Math.PI);
}
const db = (x) => 20 * Math.log10(x);

test('FM voice pre-emphasis lifts 3 kHz 9.2 dB above 1 kHz (6 dB/octave above a 300 Hz corner)', () => {
  // a 530 µs first-order pre-emphasis at 48 kHz: |1 - p e^-jw| with p = exp(-1 / (48000 * 530e-6))
  const p = Math.exp(-1 / (MIC * 530e-6));
  const h = (f) => { const w = 2 * Math.PI * f / MIC; return Math.hypot(1 - p * Math.cos(w), p * Math.sin(w)); };
  const sinc = (f) => { const x = Math.PI * f / MIC; return Math.sin(x) / x; };
  const expected = db((h(3000) * sinc(3000)) / (h(1000) * sinc(1000)));
  assert.ok(Math.abs(expected - 9.15) < 0.1, `expected ${expected}`);
  const got = db(deviationAt(3000) / deviationAt(1000));
  assert.ok(Math.abs(got - expected) < 0.3, `3 kHz over 1 kHz: ${got.toFixed(2)} dB, want ${expected.toFixed(2)} dB`);
});

test('a 1 kHz tone keeps the deviation the user set', () => {
  // the limiter's x2.5 and the 0.85 share left for CTCSS: 0.05 * 2.5 * 0.85 * 5000 Hz
  const got = deviationAt(1000);
  assert.ok(Math.abs(db(got / 531.25)) < 0.3, `1 kHz deviation ${got.toFixed(1)} Hz`);
});
