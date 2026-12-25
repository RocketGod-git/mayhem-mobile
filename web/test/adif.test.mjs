import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { toAdif, fromAdif, newQsos } from '../dist/callsign.js';

// the same vectors are read by the Android app's AdifInteropTest
const vectors = JSON.parse(readFileSync(new URL('./adif-vectors.json', import.meta.url), 'utf8'));

const T0 = Date.UTC(2026, 11, 15, 12, 34, 56, 789);
let seq = 0;
function qso(over = {}) {
  const ts = over.ts ?? T0 + seq * 61_000;
  const call = over.call ?? 'W1AW';
  seq++;
  return { id: `${ts}-${call}`, call, ts, freq: 14_074_000, mode: 'USB', rstS: '59', rstR: '57', name: '', qth: '', grid: '', notes: '', ...over };
}

test('export then import of the same logbook adds no contacts', () => {
  const modes = ['NFM', 'USB', 'LSB', 'CW', 'AM', 'FT8', 'PSK31', 'RTTY', 'SSTV', 'DMR', 'APRS', 'SSB', 'FM', 'WFM', ''];
  const entries = modes.map((mode, i) => qso({ call: `K${i}ABC`, mode, freq: [14_074_000, 146_520_000, 7_074_000, 0][i % 4] }));
  entries.push(qso({ call: 'G4XYZ/P', ts: T0 + 59_999 }));
  const again = fromAdif(toAdif(entries, 'N0CALL', 'FN31pr'));
  assert.equal(again.length, entries.length);
  assert.deepEqual(newQsos(entries, again), []);
});

test('importing a file twice, or a file with the same contact twice, adds each contact once', () => {
  const a = qso({ call: 'DL1ABC' }), b = qso({ call: 'JA1XYZ' });
  const file = toAdif([a, b, a], '', '');
  const first = newQsos([], fromAdif(file));
  assert.equal(first.length, 2);
  assert.deepEqual(newQsos(first, fromAdif(file)), []);
});

test('a contact exported by an older version (TIME_ON as HHMM) still matches', () => {
  const e = qso({ call: 'VE3ABC', ts: Date.UTC(2026, 0, 2, 3, 4, 30, 500), freq: 7_074_000, mode: 'FT8' });
  const old = '<EOH>\n<CALL:6>VE3ABC<QSO_DATE:8>20260102<TIME_ON:4>0304<FREQ:8>7.074000<MODE:3>FT8<EOR>\n';
  assert.deepEqual(newQsos([e], fromAdif(old)), []);
});

test('other contacts are added: another minute, band or mode, with ids that stay unique', () => {
  const e = qso({ call: 'F5ABC', ts: T0 });
  const other = [
    { ...e, ts: T0 + 60_000 },
    { ...e, freq: 7_074_000 },
    { ...e, mode: 'CW' },
  ];
  const got = fromAdif(toAdif(other, '', ''));
  const add = newQsos([e], got);
  assert.equal(add.length, 3);
  const ids = new Set([e.id, ...add.map(x => x.id)]);
  assert.equal(ids.size, 4);
});

test('TIME_ON is HHMMSS and the round trip keeps the second, call and frequency', () => {
  const e = qso({ call: 'EA8XY', ts: Date.UTC(2026, 5, 7, 8, 9, 10, 999), freq: 145_800_000, mode: 'NFM' });
  const text = toAdif([e], '', '');
  assert.match(text, /<TIME_ON:6>080910/);
  assert.match(text, /<QSO_DATE:8>20260607/);
  const [r] = fromAdif(text);
  assert.equal(r.call, 'EA8XY');
  assert.equal(r.ts, Date.UTC(2026, 5, 7, 8, 9, 10));
  assert.equal(r.freq, 145_800_000);
  assert.equal(r.mode, 'NFM');
});

test('field lengths count UTF-8 bytes, and non-ASCII text survives the round trip', () => {
  const e = qso({ name: 'José', qth: 'Zürich 日本 🔊', notes: 'tnx' });
  const text = toAdif([e], '', '');
  const bytes = (s) => new TextEncoder().encode(s).length;
  assert.ok(text.includes(`<NAME:${bytes('José')}>José`), text);
  assert.ok(text.includes(`<QTH:${bytes('Zürich 日本 🔊')}>Zürich 日本 🔊`), text);
  const [r] = fromAdif(text);
  assert.equal(r.name, 'José');
  assert.equal(r.qth, 'Zürich 日本 🔊');
  assert.equal(r.notes, 'tnx');
});

test('a file from another logger that counts bytes is read whole', () => {
  const [r] = fromAdif('<EOH><CALL:5>PY2AB<NAME:5>João<QTH:10>São Paulo<QSO_DATE:8>20260101<TIME_ON:6>010203<EOR>');
  assert.equal(r.name, 'João');
  assert.equal(r.qth, 'São Paulo');
});

test('a file that counts UTF-16 chars (older exports, the Android app) is read whole', () => {
  const old = '<EOH>\n<CALL:5>DL1AB<QSO_DATE:8>20260101<TIME_ON:6>010203<NAME:6>Müller<QTH:7>München<COMMENT:9>73 tnx 😀<EOR>\n'
    + '<CALL:5>DL2CD <NAME:5>Müü x <QTH:4>Köln\n<EOR>\n';
  const [a, b] = fromAdif(old);
  assert.equal(a.name, 'Müller');
  assert.equal(a.qth, 'München');
  assert.equal(a.notes, '73 tnx 😀');
  assert.equal(b.name, 'Müü x', 'a byte slice that stops before a space inside the value is not the end of the field');
  assert.equal(b.qth, 'Köln');
});

test('a Latin-1 file decoded as UTF-8 keeps every character of its fields', () => {
  const [r] = fromAdif('<CALL:5>DL3EF<NAME:6>M\uFFFDller<QTH:4>Bonn<EOR>');
  assert.equal(r.name, 'M\uFFFDller');
  assert.equal(r.qth, 'Bonn');
});

test('text that looks like a field inside a value stays text', () => {
  const e = qso({ call: 'OH2ABC', notes: '<CALL:4>EVIL and <EOH>' });
  const [r] = fromAdif(toAdif([e], '', ''));
  assert.equal(r.call, 'OH2ABC');
  assert.equal(r.notes, '<CALL:4>EVIL and <EOH>');
});

test('a contact with an unreadable time does not stop the export', () => {
  const good = qso({ call: 'ZL1ABC' }), bad = qso({ call: 'VK2ABC', ts: Number.NaN });
  let text = '';
  assert.doesNotThrow(() => { text = toAdif([bad, good], '', ''); });
  const back = fromAdif(text);
  assert.deepEqual(back.map(x => x.call), ['VK2ABC', 'ZL1ABC']);
  assert.equal(back[1].ts, Math.floor(good.ts / 1000) * 1000);
});

test('shared vectors: the export counts UTF-8 bytes, and both length styles read whole', () => {
  const text = toAdif([vectors.qso], 'N0CALL', 'FN31');
  for (const f of vectors.written) assert.ok(text.includes(f), `${f} in ${text}`);
  for (const v of vectors.read) {
    const [r] = fromAdif(v.adif);
    assert.deepEqual([r.call, r.name, r.qth, r.notes], [v.call, v.name, v.qth, v.notes], v.what);
  }
});
