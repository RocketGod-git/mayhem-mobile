/**
 * Talkgroup names: what the listener calls a talkgroup, kept per system key (a P25 WACN and system, a DMR network,
 * and so on), so the same number on two systems can differ. A name set while the system is unknown is kept under
 * [NAMES_ANY] and used for any system that has no name of its own for that number. Names come from the talkgroup's
 * detail card (typed in) or from a CSV the listener imports (RadioReference, Uniden / Trunk-Recorder, SDRTrunk, or a
 * plain two-column number,name file). No DOM.
 */

/** system key, then talkgroup number (as text), then the name. */
export type TgNames = Record<string, Record<string, string>>;
/** Where a name lives when the system is not known. */
export const NAMES_ANY = '*';
/** Where the names are kept on the device. */
export const NAMES_KEY = 'mm.fleet.tgnames';

/** The name of talkgroup [tg] on system [sys], else the one kept for any system, else ''. */
export function tgName(n: TgNames, sys: string, tg: number): string {
  if (!tg) return '';
  return n[sys || NAMES_ANY]?.[String(tg)] || n[NAMES_ANY]?.[String(tg)] || '';
}
/** Names (or with an empty [name] clears) talkgroup [tg] on [sys]; '' is the unknown system. */
export function setTgName(n: TgNames, sys: string, tg: number, name: string): void {
  const k = sys || NAMES_ANY, v = name.replace(/\s+/g, ' ').trim();
  if (!v) { if (n[k]) { delete n[k][String(tg)]; if (!Object.keys(n[k]).length) delete n[k]; } return; }
  (n[k] ??= {})[String(tg)] = v.slice(0, 80);
}
/** How a talkgroup reads everywhere: 'NAME · TG 1234' when a name is known, else 'TG 1234'. [num] is the number as shown. */
export const tgLabel = (name: string, num: string) => name ? `${name} · TG ${num}` : `TG ${num}`;
/** Adds a list of names to [sys]; the number of talkgroups named. */
export function mergeNames(n: TgNames, sys: string, list: { tg: number; name: string }[]): number {
  let k = 0;
  for (const r of list) if (r.tg > 0 && r.name) { setTgName(n, sys, r.tg, r.name); k++; }
  return k;
}
/** Names read back from storage: anything that is not a map of maps of text is dropped. */
export function namesFrom(v: unknown): TgNames {
  const out: TgNames = {};
  if (!v || typeof v !== 'object') return out;
  for (const [sys, m] of Object.entries(v as Record<string, unknown>)) {
    if (!m || typeof m !== 'object') continue;
    for (const [tg, name] of Object.entries(m as Record<string, unknown>)) if (typeof name === 'string' && name && /^\d+$/.test(tg)) (out[sys] ??= {})[tg] = name;
  }
  return out;
}

/** One CSV line split into cells: quotes, doubled quotes inside them, and the delimiter of the file. */
function cells(line: string, d: string): string[] {
  const out: string[] = []; let cur = '', q = false;
  for (let i = 0; i < line.length; i++) {
    const ch = line[i];
    if (q) { if (ch === '"') { if (line[i + 1] === '"') { cur += '"'; i++; } else q = false; } else cur += ch; }
    else if (ch === '"') q = true;
    else if (ch === d) { out.push(cur.trim()); cur = ''; }
    else cur += ch;
  }
  out.push(cur.trim());
  return out;
}
/** Lines of a CSV, a quoted cell that spans lines kept whole. */
function lines(text: string): string[] {
  const out: string[] = []; let cur = '', q = false;
  for (const ch of text.replace(/^﻿/, '')) {
    if (ch === '"') q = !q;
    if ((ch === '\n' || ch === '\r') && !q) { if (cur.trim()) out.push(cur); cur = ''; continue; }
    cur += ch;
  }
  if (cur.trim()) out.push(cur);
  return out;
}
const norm = (h: string) => h.toLowerCase().replace(/[^a-z0-9]/g, '');
/** Header names (normalized) that hold the talkgroup number, best first. */
const NUM_COLS = ['decimal', 'dec', 'tgid', 'talkgroupid', 'talkgroup', 'tg', 'tgiddec', 'value', 'id', 'groupid', 'radioid'];
/** Header names that hold the name: Alpha Tag first, then the description, then an alias or plain name. */
const NAME_COLS = ['alphatag', 'alpha', 'description', 'desc', 'alias', 'aliasname', 'name', 'label', 'tgname', 'talkgroupname'];
/**
 * The talkgroup number in a cell: the first number that stands on its own (a whole token of digits, not part of a word
 * like 'P25'), so '1234', 'P25 TG 1234' and 'Talkgroup:1234' all read 1234; 0 when there is none.
 */
const numIn = (s: string): number => { const m = /(?:^|[^0-9A-Za-z])(\d{1,9})(?![0-9A-Za-z])/.exec(s); return m ? Number(m[1]) : 0; };

/**
 * Talkgroup names out of a CSV export, worldwide formats alike:
 *  - RadioReference talkgroups: `Decimal, Hex, Alpha Tag, Mode, Description, Tag, Category`
 *  - Uniden and Trunk-Recorder talkgroup files, the same columns, with a header or without one
 *  - SDRTrunk alias exports: a `Name` or `Alias` column with a `Talkgroup`, `Value` or `ID` column
 *  - any file whose header names a number and a name column (case does not matter)
 *  - a headerless `number,name` file
 * The name is the Alpha Tag, else the Description, else the alias or name. Comma, semicolon or tab separated.
 */
export function parseTgCsv(text: string): { tg: number; name: string }[] {
  const ls = lines(text); if (!ls.length) return [];
  const d = [',', ';', '\t'].map(c => ({ c, n: cells(ls[0], c).length })).sort((a, b) => b.n - a.n)[0].c;
  const head = cells(ls[0], d).map(norm);
  const pick = (want: string[]) => { for (const w of want) { const i = head.indexOf(w); if (i >= 0) return i; } return -1; };
  let ni = pick(NUM_COLS), body = ls.slice(1);
  const nameCols = NAME_COLS.map(w => head.indexOf(w)).filter(i => i >= 0 && i !== ni);
  const out: { tg: number; name: string }[] = [];
  const add = (tg: number, name: string) => { const v = name.replace(/\s+/g, ' ').trim(); if (tg > 0 && v) out.push({ tg, name: v }); };
  if (ni >= 0 && nameCols.length) {
    for (const l of body) { const c = cells(l, d); add(numIn(c[ni] ?? ''), nameCols.map(i => c[i] ?? '').find(v => v.trim()) ?? ''); }
    return out;
  }
  // no header: a Trunk-Recorder row (decimal, the same number in hex, alpha tag, mode, description...) or number,name
  body = ls; ni = 0;
  for (const l of body) {
    const c = cells(l, d), n = /^\d+$/.test(c[0] ?? '') ? Number(c[0]) : 0;
    if (!n) continue;
    const tr = c.length >= 3 && /^[0-9a-f]+$/i.test(c[1]) && parseInt(c[1], 16) === n;
    add(n, tr ? (c[2] || c[4] || '') : (c[1] ?? ''));
  }
  return out;
}
