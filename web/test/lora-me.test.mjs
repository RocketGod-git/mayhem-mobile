import test from 'node:test';
import assert from 'node:assert/strict';
import { loraMeStore } from '../dist/lora-me.js';

function counter() {
  let n = 0x10203040;
  return () => (n = (n * 1103515245 + 12345) >>> 0);
}
function memStorage(init = {}) {
  const data = new Map(Object.entries(init));
  const s = { writes: 0, reads: 0, data,
    getItem(k) { s.reads++; return data.has(k) ? data.get(k) : null; },
    setItem(k, v) { s.writes++; data.set(k, String(v)); } };
  return s;
}
const blocked = () => ({
  getItem() { throw new DOMException('The operation is insecure.', 'SecurityError'); },
  setItem() { throw new DOMException('The operation is insecure.', 'SecurityError'); },
});

test('the node id stays the same on every call when storage throws', () => {
  const me = loraMeStore(blocked(), counter());
  const ids = Array.from({ length: 50 }, () => me.get().id);
  assert.ok(ids[0] !== 0 && ids[0] !== 0xffffffff);
  assert.deepEqual(new Set(ids), new Set([ids[0]]));
  const first = me.get();
  assert.equal(first.short, ids[0].toString(16).padStart(8, '0').slice(-4));
});

test('names saved while storage throws are kept for the session', () => {
  const me = loraMeStore(blocked(), counter());
  const id = me.get().id;
  me.save({ ...me.get(), long: 'Base camp', short: 'BC' });
  assert.deepEqual(me.get(), { id, long: 'Base camp', short: 'BC', licensed: false });
});

test('a fresh node is written once, not on every read', () => {
  const st = memStorage();
  const me = loraMeStore(st, counter());
  for (let i = 0; i < 1000; i++) me.get();
  assert.equal(st.writes, 1);
  assert.equal(st.reads, 1);
  const kept = JSON.parse(st.data.get('mm.lora.me'));
  assert.equal(kept.id, me.get().id);
});

test('a stored node is used as it is and not rewritten', () => {
  const stored = JSON.stringify({ id: 0x1234abcd, long: 'Ridge', short: 'RDG', licensed: true });
  const st = memStorage({ 'mm.lora.me': stored });
  const me = loraMeStore(st, () => { throw new Error('no new id for a stored node'); });
  assert.deepEqual(me.get(), { id: 0x1234abcd, long: 'Ridge', short: 'RDG', licensed: true });
  assert.equal(st.writes, 0);
});

test('a later store keeps the same node across a reload', () => {
  const st = memStorage();
  const a = loraMeStore(st, counter()).get();
  const b = loraMeStore(st, () => 0xdeadbeef).get();
  assert.equal(b.id, a.id);
});

test('a change made to a returned node is not kept until it is saved', () => {
  const st = memStorage();
  const me = loraMeStore(st, counter());
  const m = me.get(); m.long = 'unsaved';
  assert.notEqual(me.get().long, 'unsaved');
  m.long = 'saved'; me.save(m);
  assert.equal(me.get().long, 'saved');
  assert.equal(JSON.parse(st.data.get('mm.lora.me')).long, 'saved');
});

test('a stored value that is not a node gives a fresh node instead of an error', () => {
  for (const bad of ['null', '5', '"x"', '{bad json', JSON.stringify({ id: 'x', long: 7 })]) {
    const me = loraMeStore(memStorage({ 'mm.lora.me': bad }), counter());
    const n = me.get();
    assert.ok(Number.isInteger(n.id) && n.id > 0, bad);
    assert.equal(typeof n.long, 'string', bad);
  }
});
