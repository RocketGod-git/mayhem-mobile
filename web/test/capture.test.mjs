import test from 'node:test';
import assert from 'node:assert/strict';
import { IqRecorder } from '../dist/dsp/capture.js';

// An in-memory OPFS. Every .c8 name maps to one file, as a restart within the same second would.
function fakeStorage({ failWrite = false } = {}) {
  const files = new Map();
  const st = { files, openHandles: 0, opened: 0 };
  const fileOf = name => {
    const key = name.endsWith('.c8') ? 'capture.c8' : name;
    if (!files.has(key)) files.set(key, { name, data: new Uint8Array(0) });
    return files.get(key);
  };
  const handleOf = name => ({
    kind: 'file',
    async getFile() { const f = fileOf(name); return { size: f.data.length, async text() { return new TextDecoder().decode(f.data); } }; },
    async createWritable() {
      const f = fileOf(name); f.data = new Uint8Array(0);
      return { async write(s) { f.data = new TextEncoder().encode(s); }, async close() {} };
    },
    async createSyncAccessHandle() {
      await new Promise(r => setTimeout(r, 5));
      const f = fileOf(name);
      let at = 0, open = true;
      st.openHandles++; st.opened++;
      return {
        write(b) {
          if (failWrite) throw new Error('QuotaExceededError');
          const src = new Uint8Array(b.buffer, b.byteOffset, b.byteLength);
          if (at + src.length > f.data.length) { const d = new Uint8Array(at + src.length); d.set(f.data); f.data = d; }
          f.data.set(src, at); at += src.length; return src.length;
        },
        truncate(n) { const d = new Uint8Array(n); d.set(f.data.subarray(0, n)); f.data = d; if (at > n) at = n; },
        flush() {},
        close() { if (open) { open = false; st.openHandles--; } },
      };
    },
  });
  const dir = {
    async getFileHandle(name) { return handleOf(name); },
    async removeEntry(name) { files.delete(name.endsWith('.c8') ? 'capture.c8' : name); },
    async *entries() { for (const [k] of files) yield [k, handleOf(k)]; },
  };
  const root = { async getDirectoryHandle() { return dir; } };
  Object.defineProperty(globalThis, 'navigator', { value: { storage: { async getDirectory() { return root; } } }, configurable: true, writable: true });
  return st;
}

const recorder = () => { const msgs = []; return { msgs, rec: new IqRecorder(m => msgs.push(m)) }; };

test('a new recording over an older file of the same name keeps only the new samples', async () => {
  const st = fakeStorage();
  const { rec } = recorder();
  await rec.start(433.92e6, 2e6);
  rec.onIq(new Int8Array(10).fill(1));
  await rec.stop();
  await rec.start(433.92e6, 2e6);
  rec.onIq(new Int8Array(4).fill(2));
  await rec.stop();
  assert.deepEqual([...st.files.get('capture.c8').data], [2, 2, 2, 2]);
});

test('a failed write tells the page the recording stopped', async () => {
  fakeStorage({ failWrite: true });
  const { msgs, rec } = recorder();
  await rec.start(100e6, 2e6);
  rec.onIq(new Int8Array(8));
  const last = msgs.filter(m => m.type === 'capture').at(-1);
  assert.equal(last.recording, false);
  assert.equal(rec.recording, false);
  assert.match(last.error, /Quota/);
});

test('two starts in a row leave exactly one file handle open', async () => {
  const st = fakeStorage();
  const { msgs, rec } = recorder();
  await Promise.all([rec.start(100e6, 2e6), rec.start(100e6, 2e6)]);
  assert.equal(st.opened, 2);
  assert.equal(st.openHandles, 1);
  await rec.stop();
  assert.equal(st.openHandles, 0);
  assert.deepEqual(msgs.filter(m => m.type === 'capture').map(m => m.recording), [true, false, true, false]);
});
