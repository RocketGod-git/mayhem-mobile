import test from 'node:test';
import assert from 'node:assert/strict';
import { HackRf } from '../dist/hackrf.js';
import { Tx } from '../dist/tx.js';

const SET_TRANSCEIVER_MODE = 1, SET_FREQ = 16, MODE_TRANSMIT = 2;

// A HackRF on the other end of WebUSB: records every mode change, SET_FREQ and bulk-OUT buffer, and how many
// bulk-OUT transfers were still in flight when each SET_FREQ arrived.
function fakeDevice() {
  const events = [];
  let mode = 0, pendingOut = 0;
  const dev = {
    configuration: { interfaces: [{ alternate: { endpoints: [
      { type: 'bulk', direction: 'in', endpointNumber: 1 }, { type: 'bulk', direction: 'out', endpointNumber: 2 },
    ] } }] },
    async open() {}, async selectConfiguration() {}, async claimInterface() {}, async releaseInterface() {}, async close() {}, async clearHalt() {},
    async controlTransferIn(_setup, len) { return { status: 'ok', data: new DataView(new ArrayBuffer(len)) }; },
    async controlTransferOut(setup, data) {
      if (setup.request === SET_TRANSCEIVER_MODE) { mode = setup.value; events.push({ kind: 'mode', mode }); }
      if (setup.request === SET_FREQ) {
        const d = new DataView(data);
        events.push({ kind: 'freq', hz: d.getUint32(0, true) * 1_000_000 + d.getUint32(4, true), mode, pendingOut });
      }
      return { status: 'ok', bytesWritten: data ? data.byteLength : 0 };
    },
    transferIn(_ep, len) { return new Promise(r => setTimeout(() => r({ status: 'ok', data: new DataView(new ArrayBuffer(len)) }), 1)); },
    transferOut(_ep, data) {
      pendingOut++;
      events.push({ kind: 'out', bytes: data.byteLength, carrier: data[0] !== 0, mode });
      return new Promise(r => setTimeout(() => { pendingOut--; r({ status: 'ok', bytesWritten: data.byteLength }); }, 1));
    },
  };
  return { dev, events };
}

test('the frequency hopper retunes once per dwell, between bulk-OUT transfers, and receive resumes where it was', async () => {
  const { dev, events } = fakeDevice();
  const radio = new HackRf(dev, { onIq() {}, onLog() {}, onStatus() {} });
  radio.targetFreqHz = 433_920_000;
  const running = radio.run();
  const tx = new Tx(() => radio);
  tx.enabled = true;
  tx.acknowledgeSafety();
  const done = new Promise(r => { tx.onStatus = (s) => { if (/^(done|TX failed)/.test(s)) r(s); }; });

  const freqs = [915_100_000, 915_600_000, 916_300_000, 915_100_000];
  assert.ok(tx.frequencyHopper(freqs, 20));
  assert.match(await done, /^done/);
  const t0 = Date.now();
  while (!events.some((e, i) => e.kind === 'mode' && e.mode === 1 && events.slice(0, i).some(x => x.kind === 'mode' && x.mode === MODE_TRANSMIT)) && Date.now() - t0 < 3000) await new Promise(r => setTimeout(r, 10));
  radio.stop();
  await running;

  const start = events.findIndex(e => e.kind === 'mode' && e.mode === MODE_TRANSMIT);
  const end = events.findIndex((e, i) => i > start && e.kind === 'mode' && e.mode !== MODE_TRANSMIT);
  assert.ok(start > 0 && end > start);
  const before = events.slice(0, start).filter(e => e.kind === 'freq').map(e => e.hz);
  assert.equal(before.at(-1), freqs[0], 'the radio enters transmit on the first frequency');

  const during = events.slice(start + 1, end);
  const retunes = during.filter(e => e.kind === 'freq');
  assert.deepEqual(retunes.map(e => e.hz), freqs.slice(1), 'one SET_FREQ per dwell, never off the list');
  for (const r of retunes) assert.equal(r.pendingOut, 0, 'no buffer of the previous dwell is still queued when the radio moves');

  // 20 ms at 2 Msps, in whole 512-byte packets: 39936 samples, 79872 bytes per dwell
  const dwells = [[]];
  for (const e of during) {
    if (e.kind === 'freq') dwells.push([]);
    else if (e.kind === 'out' && e.carrier) dwells.at(-1).push(e.bytes);
  }
  assert.equal(dwells.length, freqs.length);
  for (const d of dwells) assert.equal(d.reduce((a, b) => a + b, 0), 79_872);
  for (const e of during) if (e.kind === 'out') assert.equal(e.bytes % 512, 0, 'every bulk-OUT transfer is whole USB packets');

  assert.equal(radio.targetFreqHz, 433_920_000, 'the receive frequency is left as it was');
  const rxAfter = events.slice(end).filter(e => e.kind === 'freq').map(e => e.hz);
  assert.equal(rxAfter.at(-1), 433_920_000, 'receive resumes on its own frequency');
});
