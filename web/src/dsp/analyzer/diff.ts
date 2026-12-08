/**
 * DIFF: two protocols, or two sessions, side by side, with what differs marked.
 *
 * Protocols are compared setting by setting (modulation, coding, symbol, sync word, checksum) and field by field,
 * fields paired by name (else by kind and position). Sessions are compared by their protocols and by their
 * bursts: each burst of the first is paired with the burst of the second whose frame is the same or most alike
 * (sameFrame, else the most bits in common, lined up), and the hex of each pair is marked where it differs.
 *
 * Twin of core/analyzer/Diff.kt and Diff.swift.
 */

import { bestShift } from './align.js';
import { bitsToHex } from './demod.js';
import type { Field, Protocol } from './fields.js';
import { sameFrame } from './group.js';

export interface DiffRow { key: string; a: string; b: string; same: boolean }

const fieldText = (f: Field | undefined) => (f ? `${f.kind} · bits ${f.from}–${f.to}` : '-');

export function diffProtocols(a: Protocol, b: Protocol): DiffRow[] {
  const row = (key: string, x: string, y: string): DiffRow => ({ key, a: x, b: y, same: x === y });
  const rows = [
    row('modulation', a.mod, b.mod), row('coding', a.coding, b.coding),
    row('symbol µs', a.symUs.toFixed(1), b.symUs.toFixed(1)), row('sync', bitsToHex(a.sync), bitsToHex(b.sync)),
    row('check', a.check?.name ?? '-', b.check?.name ?? '-'),
  ];
  const used = new Set<Field>();
  for (const f of a.fields) {
    const g = b.fields.find(x => !used.has(x) && x.name === f.name) ?? b.fields.find(x => !used.has(x) && x.kind === f.kind && x.from === f.from);
    if (g) used.add(g);
    rows.push(row(`field ${f.name}`, fieldText(f), fieldText(g)));
  }
  for (const g of b.fields) if (!used.has(g)) rows.push(row(`field ${g.name}`, '-', fieldText(g)));
  return rows;
}

/** Hex digit positions where two frames differ, the second slid to line up with the first. */
export function hexDiff(a: string, b: string): { a: number[]; b: number[] } {
  const s = a.length >= 16 && b.length >= 16 ? bestShift(a, b, 16) : 0;
  const da = new Set<number>(), db = new Set<number>();
  for (let i = 0; i < Math.max(a.length, b.length + s); i++) {
    const x = a[i], y = b[i - s];
    if (x === undefined || y === undefined || x !== y) { if (x !== undefined) da.add(i >> 2); if (y !== undefined && i - s >= 0) db.add((i - s) >> 2); }
  }
  return { a: [...da], b: [...db] };
}

export interface SessionBurst { id: number; name: string; mod: string; coding: string; symUs: number; bits: string; hz: number }

/** The bursts of two sessions paired up: each of the first with the most alike of the second (or none). */
export function pairBursts(a: SessionBurst[], b: SessionBurst[]): { a: SessionBurst | null; b: SessionBurst | null; same: boolean }[] {
  const left = new Set(b);
  const out: { a: SessionBurst | null; b: SessionBurst | null; same: boolean }[] = [];
  for (const x of a) {
    let best: SessionBurst | null = null, score = -1;
    for (const y of left) {
      if (y.mod !== x.mod || y.coding !== x.coding) continue;
      const sc = sameFrame(x.bits, y.bits) ? 1e6 : agree(x.bits, y.bits);
      if (sc > score) { score = sc; best = y; }
    }
    if (best && score > Math.min(x.bits.length, best.bits.length) * 0.5) { left.delete(best); out.push({ a: x, b: best, same: x.bits === best.bits }); }
    else out.push({ a: x, b: null, same: false });
  }
  for (const y of left) out.push({ a: null, b: y, same: false });
  return out;
}

function agree(a: string, b: string): number {
  if (!a.length || !b.length) return 0;
  const s = a.length >= 16 && b.length >= 16 ? bestShift(a, b, 16) : 0;
  let n = 0;
  for (let i = Math.max(0, s); i < Math.min(a.length, s + b.length); i++) if (a[i] === b[i - s]) n++;
  return n;
}
