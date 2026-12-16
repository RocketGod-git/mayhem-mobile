import test from 'node:test';
import assert from 'node:assert/strict';
import { logCsv } from '../dist/callsign.js';

const base = { id: '1-W1AW', call: 'W1AW', ts: Date.UTC(2026, 0, 1), freq: 14_074_000, mode: 'FT8', rstS: '-10', rstR: '+05', name: '', qth: '', grid: 'FN31', notes: '' };

// A minimal RFC 4180 reader: every cell the export writes is quoted.
function cells(line) {
  const out = []; let i = 0;
  while (i < line.length) {
    assert.equal(line[i], '"'); i++;
    let v = '';
    for (;;) { if (line[i] === '"') { if (line[i + 1] === '"') { v += '"'; i += 2; continue; } i++; break; } v += line[i++]; }
    out.push(v);
    if (line[i] === ',') i++;
  }
  return out;
}
const row = (q) => cells(logCsv([q]).split('\n')[1]);

test('cells a spreadsheet would run as a formula start with a quote mark', () => {
  for (const evil of ['=HYPERLINK("http://x","y")', '+1+1', '-2+3', '-1-cmd|\'/C calc\'!A0', '@SUM(A1)', '\t=1', '\r=1', '=1', '-', '+']) {
    const r = row({ ...base, name: evil, qth: evil, notes: evil, country: evil });
    for (const v of [r[7], r[8], r[10], r[11]]) assert.equal(v, `'${evil}`);
  }
});

test('plain numbers such as signal reports, and other cells, are unchanged', () => {
  const r = row({ ...base, name: 'Hiram "Percy" Maxim', notes: 'a = b' });
  assert.deepEqual(r, ['W1AW', '2026-01-01T00:00:00.000Z', '14.074000', '20m', 'FT8', '-10', '+05', 'Hiram "Percy" Maxim', '', 'FN31', '', 'a = b']);
});

test('a contact with an unreadable time does not stop the export', () => {
  assert.doesNotThrow(() => logCsv([{ ...base, ts: Number.NaN }, base]));
  assert.equal(logCsv([{ ...base, ts: Number.NaN }]).split('\n')[1].split(',')[1], '""');
});
