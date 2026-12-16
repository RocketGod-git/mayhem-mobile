import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  CMD_BIAS_TEE, CMD_FREQ, CMD_GAIN, CMD_PPM, CMD_RATE, RtlTcpReassembler, bridgeUrlProblem, bridgeWhere, encodeCommand, parseHeader,
} from '../dist/rtltcp.js';

const header = (tuner, gains) => {
  const h = new Uint8Array(12);
  h.set([0x52, 0x54, 0x4c, 0x30]);
  new DataView(h.buffer).setUint32(4, tuner);
  new DataView(h.buffer).setUint32(8, gains);
  return h;
};

test('header: magic, tuner type and gain count, big-endian', () => {
  assert.deepEqual(parseHeader(header(5, 29)), { tunerType: 5, gainCount: 29, tuner: 'R820T' });
  assert.deepEqual(parseHeader(header(6, 0)), { tunerType: 6, gainCount: 0, tuner: 'R828D' });
  assert.equal(parseHeader(header(99, 1)).tuner, 'tuner 99');
  assert.equal(parseHeader(new Uint8Array([0x48, 0x54, 0x54, 0x50, 0, 0, 0, 0, 0, 0, 0, 0])), null);
  assert.equal(parseHeader(header(5, 29).subarray(0, 11)), null);
});

test('commands: one byte then a big-endian u32, negative values as two\'s complement', () => {
  assert.deepEqual([...encodeCommand(CMD_FREQ, 433_920_000)], [0x01, 0x19, 0xdd, 0x18, 0x00]);
  assert.deepEqual([...encodeCommand(CMD_RATE, 2_400_000)], [0x02, 0x00, 0x24, 0x9f, 0x00]);
  assert.deepEqual([...encodeCommand(CMD_PPM, -3)], [0x05, 0xff, 0xff, 0xff, 0xfd]);
  assert.deepEqual([...encodeCommand(CMD_GAIN, 496)], [0x04, 0x00, 0x00, 0x01, 0xf0]);
  assert.deepEqual([...encodeCommand(CMD_FREQ, 0xffffffff)], [0x01, 0xff, 0xff, 0xff, 0xff]);
  assert.deepEqual([...encodeCommand(CMD_BIAS_TEE, 1)], [0x0e, 0, 0, 0, 1]);
});

/** A stream: the header then [n] bytes counting up, cut into chunks of the sizes given, cycling. */
function run(n, sizes, size = 4096) {
  const wire = new Uint8Array(12 + n);
  wire.set(header(5, 29));
  for (let i = 0; i < n; i++) wire[12 + i] = i & 0xff;
  const out = [];
  const r = new RtlTcpReassembler(b => out.push(b), size);
  for (let at = 0, k = 0; at < wire.length; k++) {
    const len = sizes[k % sizes.length];
    r.feed(wire.subarray(at, at + len));
    at += len;
  }
  return { r, out };
}

test('reassembly: header split across chunks, buffers of exactly the size asked, signed, in order', () => {
  for (const sizes of [[1], [3, 7, 11], [5, 4096, 13], [12], [13], [65536], [4095, 1, 4097]]) {
    const { r, out } = run(4096 * 5 + 100, sizes);
    assert.equal(r.info.tuner, 'R820T', `sizes ${sizes}`);
    assert.equal(out.length, 5, `sizes ${sizes}`);
    let i = 0;
    for (const b of out) {
      assert.ok(b instanceof Int8Array);
      assert.equal(b.length, 4096);
      for (const v of b) { assert.equal(v, ((i & 0xff) ^ 0x80) << 24 >> 24); i++; }
    }
    // each buffer has its own memory, as it is transferred to the worker
    assert.notEqual(out[0].buffer, out[1].buffer);
  }
});

test('reassembly: offset binary rebased, 127 and 128 straddle zero', () => {
  const { out } = run(4096, [100]);
  assert.equal(out[0][0], -128);
  assert.equal(out[0][127], -1);
  assert.equal(out[0][128], 0);
  assert.equal(out[0][255], 127);
});

test('reassembly: something other than rtl_tcp is refused and nothing is handed on', () => {
  const out = [];
  const r = new RtlTcpReassembler(b => out.push(b), 16);
  r.feed(new TextEncoder().encode('HTTP/1.1 400 Bad Request\r\n\r\n'));
  assert.equal(r.bad, true);
  assert.equal(r.info, null);
  r.feed(new Uint8Array(64));
  assert.equal(out.length, 0);
});

test('bridge address: wss from an https page, ws only to this computer', () => {
  assert.equal(bridgeUrlProblem('wss://sdr.example.net:8443/rtl', 'https:'), '');
  assert.equal(bridgeUrlProblem('ws://localhost:8765/', 'https:'), '');
  assert.equal(bridgeUrlProblem('ws://127.0.0.1:8765/', 'https:'), '');
  assert.match(bridgeUrlProblem('ws://192.0.2.10:8443/', 'https:'), /must be wss/);
  assert.equal(bridgeUrlProblem('ws://192.0.2.10:8443/', 'http:'), '');
  assert.match(bridgeUrlProblem('https://sdr.example.net/', 'https:'), /starts with wss/);
  assert.match(bridgeUrlProblem('sdr.example.net:8443', 'https:'), /starts with wss|Not a bridge/);
  assert.match(bridgeUrlProblem('', 'https:'), /Not a bridge address/);
  assert.equal(bridgeWhere('wss://sdr.example.net:8443/rtl?token=secret'), 'sdr.example.net:8443');
});
