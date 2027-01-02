#!/usr/bin/env node
// FQ's worldwide name index: every licensee and airport of the finished atlas tiles, findable by any word of its name
// or by its category, with where it is, so a client can list matches anywhere in the world nearest first without
// downloading the tiles they are in. Built from the tiles as written (after guard.mjs put any back), so it always
// describes the tiles that are published:
//   node tools/atlas/names.mjs --out <atlas/v1 folder>
// build.mjs runs it after writing the tiles; guard.mjs runs it again when it put live tiles back.
//
// Output (format v1, see web/src/fq.ts for the reader):
//   fq/index.json     gains  "w": { "v":1, "n":entries, "p":airports, "s":["co", ...], "b":{ key: count }, "g":{ key: { "d":deg, "c":{ cell: count } } } }
//                     n and p count distinct licensees and airports. s lists the two letter prefixes split into three
//                     letter buckets. b is every bucket served as one file, g every bucket served per geographic cell
//                     of d degrees ("30_-120" is lat 30 to 30+d, lon -120 to -120+d); count is its entries.
//   fq/w/{key}.json         { "v":1, "a":[agency, ...], "p":[airport, ...] }   (a bucket of b)
//   fq/w/{key}.{cell}.json  the same, only what is in that cell                (a bucket of g)
//     agency   [name, kind, flags, modes, rows, freqs, tiles]
//              name: the licensee as the tiles write it; kind: ps gov util trans biz air other (the most specific of
//              its rows); flags: 1 police, 2 fire, 4 ems, 8 school, 16 rail (from the name, as fq.ts NAME_RX);
//              modes: { "P25":12, "analog":3 } distinct frequencies per mode; rows: its rows everywhere; freqs: its
//              distinct frequencies everywhere; tiles: [[lat1e4, lon1e4, rows, r], ...] most rows first, one per tile
//              it is in (in a cell file, only the tiles in that cell). The point is the center of its fixed sites in
//              that tile and r (km, >= 0) how far its farthest site there is from it; a tile where it only has mobile
//              rows has the center of its widest operating area and r < 0, -r being that area's radius (km). The
//              tile is floor(lat)_floor(lon) of the point.
//     airport  [ident, name, lat1e4, lon1e4, chans]   chans: its distinct frequencies
//   Buckets: a word bucket is the first two characters of a folded word of the name (placeFold, words of two
//   characters or more, STOP words left out), or the first three ("co" split into "cou", "com", "co_" for the word
//   "co") when the two letter one is too big. An airport's ident is one of its words. Category buckets start with "_":
//   _police _fire _ems _school _rail (by flag), _ps _gov _util _trans _air (by kind; _air also has every airport).
//   A bucket over MAX_BYTES is served per cell, the largest cell size (30, 15, 10, 5, 2 or 1 degrees) that keeps
//   every cell under it.
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import zlib from 'node:zlib';
import { fileURLToPath } from 'node:url';
import { placeFold } from './places.mjs';

/** A bucket file is split when it would be bigger than this (raw bytes). */
export const NAME_MAX_BYTES = 280_000;
/** The cell sizes a big bucket is tried at, largest first (degrees, each divides 180 and 360). */
export const NAME_CELLS = [30, 15, 10, 5, 2, 1];
/** Words not indexed (a query still matches them, it only never picks a bucket by them). Twin of fq.ts WORLD_STOP. */
export const NAME_STOP = new Set(['of', 'the', 'and', 'de', 'del', 'des', 'du', 'et', 'for', 'at', 'in', 'on', 'by', 'to', 'an', 'inc', 'llc', 'ltd', 'dba', 'da', 'do', 'dos', 'das']);
const TOL_HZ = 1_250;
const KIND_RANK = { ps: 0, gov: 1, util: 2, trans: 3, air: 4, other: 5, biz: 6 };
const KINDS = new Set(Object.keys(KIND_RANK));
const MODES = ['P25', 'DMR', 'NXDN', 'TETRA', 'analog', 'other'];

/** Twin of atlas.ts agencyKey(): how a licensee is grouped. */
export function agencyKey(name) {
  let s = String(name).toUpperCase().replace(/\s+/g, ' ').trim();
  const m = /^(.+?)\s*,\s*([A-Z][A-Z ]*? OF)\.?$/.exec(s);
  if (m) s = `${m[2]} ${m[1]}`;
  return s.replace(/[^\p{L}\p{N} ]+/gu, ' ').replace(/\s+/g, ' ').trim();
}
/** Twins of fq.ts NAME_RX, in flag order: police 1, fire 2, ems 4, school 8, rail 16. */
export const NAME_FLAGS = [
  /\b(POLICE|SHERIFFS?|LASD|PD|MARSHALS?|HIGHWAY PATROL|STATE PATROL|CHP|LAW ENFORCEMENT|CORRECTIONS?|CORRECTIONAL|RCMP|OPP|CONSTABULARY|POLICIA|POLICJA|GENDARMERIE)\b/,
  /\b(FIRE|FIREFIGHTERS?|LACOFD|FD|FIRE PROTECTION|FIRE DISTRICT|RURAL FIRE|COUNTRY FIRE|POMPIERS?|BOMBEIROS|STRAZ)\b/,
  /\b(EMS|AMBULANCE|PARAMEDICS?|RESCUE|EMERGENCY MEDICAL|SAMU)\b/,
  /\b(SCHOOLS?|COLLEGE|UNIVERSITY|USD|ISD|ACADEMY|SCHOOL DISTRICT)\b/,
  /\b(RAIL|RAILWAY|RAILROAD|RAILWAYS|METROLINK|AMTRAK|BNSF|UNION PACIFIC|CSX|NORFOLK SOUTHERN|CPKC|CANADIAN PACIFIC|CANADIAN NATIONAL|VIA RAIL)\b/,
];
export const FLAG_BUCKETS = ['_police', '_fire', '_ems', '_school', '_rail'];
export const KIND_BUCKETS = { ps: '_ps', gov: '_gov', util: '_util', trans: '_trans', air: '_air' };
export const nameFlags = (key) => NAME_FLAGS.reduce((f, rx, i) => (rx.test(key) ? f | (1 << i) : f), 0);
/** The indexed words of a name: folded, two characters or more, no STOP words, no repeats. */
export const nameWords = (s) => [...new Set(placeFold(s).split(' ').filter((w) => w.length >= 2 && !NAME_STOP.has(w)))];
/** The two letter prefix of a word (its bucket unless that prefix is split). */
export const wordP2 = (w) => (w + '__').slice(0, 2);
export const wordP3 = (w) => (w + '___').slice(0, 3);

function km(lat1, lon1, lat2, lon2) {
  const r = Math.PI / 180, dLat = (lat2 - lat1) * r, dLon = (lon2 - lon1) * r;
  const a = Math.sin(dLat / 2) ** 2 + Math.cos(lat1 * r) * Math.cos(lat2 * r) * Math.sin(dLon / 2) ** 2;
  return 6371 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0, 1 - a)));
}
const cellOf = (lat1e4, lon1e4, d) => `${Math.floor(lat1e4 / 1e4 / d) * d}_${Math.floor(lon1e4 / 1e4 / d) * d}`;
const readJson = (f) => { try { return JSON.parse(fs.readFileSync(f, 'utf8')); } catch { return null; } };

/** Reads the tiles into one record per licensee (by agencyKey) and per airport (by ident). */
export function collect(outDir, keys) {
  const ag = new Map(), apt = new Map();
  for (const tk of keys) {
    const t = readJson(path.join(outDir, `${tk}.json`));
    if (!t) continue;
    const [ty, tx] = tk.split('_').map(Number);
    const names = Array.isArray(t.names) ? t.names : [];
    const keyOf = names.map((n) => (typeof n === 'string' ? agencyKey(n) : ''));
    const perTile = new Map();
    for (const r of Array.isArray(t.lic) ? t.lic : []) {
      if (!Array.isArray(r) || !Number.isFinite(r[0])) continue;
      const name = names[r[1]], key = keyOf[r[1]];
      if (typeof name !== 'string' || !key) continue;
      let a = ag.get(key);
      if (!a) { a = { key, tiles: new Map() }; ag.set(key, a); }
      let pt = perTile.get(key);
      if (!pt) { pt = { rows: 0, sites: new Set(), mob: null, names: new Map(), kind: 'biz', hz: [] }; perTile.set(key, pt); a.tiles.set(tk, pt); }
      pt.names.set(name, (pt.names.get(name) ?? 0) + 1);
      const kind = KINDS.has(r[2]) ? r[2] : 'other';
      if (KIND_RANK[kind] < KIND_RANK[pt.kind]) pt.kind = kind;
      const mi = MODES.indexOf(r[3]);
      pt.hz.push(r[0], mi < 0 ? 5 : mi);
      pt.rows++;
      const rad = Math.max(0, Number(r[6]) || 0);
      if (rad === 0) pt.sites.add(`${r[4]},${r[5]}`);
      else if (!pt.mob || rad > pt.mob[2]) pt.mob = [r[4], r[5], rad];
    }
    for (const x of Array.isArray(t.air) ? t.air : []) {
      if (!Array.isArray(x) || !Number.isFinite(x[0]) || !x[1]) continue;
      const id = String(x[1]).toUpperCase();
      let p = apt.get(id);
      if (!p) { p = { id, name: String(x[2] ?? ''), lat: x[5], lon: x[6], hz: new Set(), ty, tx }; apt.set(id, p); }
      p.hz.add(x[0]);
    }
  }
  return { ag, apt };
}

/** Tiles this close (in tiles, either way) are one region of a licensee; farther ones are another of the same name. */
export const NAME_REGION_GAP = 2;
/**
 * A licensee's tiles as regions: tiles at most NAME_REGION_GAP apart are joined, so "City of Pasadena" in California
 * and the one in Texas are two entries while a railroad across a continent stays one. Each region is named by its
 * tile with the most rows (the entry's id when the name has more than one region).
 */
export function regions(tileKeys) {
  const pts = tileKeys.map((k) => k.split('_').map(Number));
  const up = tileKeys.map((_, i) => i);
  const find = (i) => { while (up[i] !== i) { up[i] = up[up[i]]; i = up[i]; } return i; };
  const by = new Map();
  pts.forEach(([y, x], i) => { const c = `${Math.floor(y / 3)}_${Math.floor(x / 3)}`; let l = by.get(c); if (!l) { l = []; by.set(c, l); } l.push(i); });
  const dx = (a, b) => { const d = Math.abs(a - b) % 360; return Math.min(d, 360 - d); };
  for (const [c, l] of by) {
    const [cy, cx] = c.split('_').map(Number);
    for (let oy = -1; oy <= 1; oy++) for (let ox = -1; ox <= 1; ox++) {
      // 3 x 3 tile cells, 120 of them around (the date line wraps)
      const m = by.get(`${cy + oy}_${((cx + ox + 60) % 120 + 120) % 120 - 60}`);
      if (!m) continue;
      for (const i of l) for (const j of m) if (i < j && Math.abs(pts[i][0] - pts[j][0]) <= NAME_REGION_GAP && dx(pts[i][1], pts[j][1]) <= NAME_REGION_GAP) up[find(i)] = find(j);
    }
  }
  const groups = new Map();
  tileKeys.forEach((k, i) => { const r = find(i); let g = groups.get(r); if (!g) { g = []; groups.set(r, g); } g.push(k); });
  return [...groups.values()];
}

/** One region of a licensee (its tiles [keys]) as a bucket entry. */
function agencyEntry(a, keys) {
  const names = new Map(), pairs = [];
  let kind = 'biz', rows = 0;
  for (const tk of keys) {
    const pt = a.tiles.get(tk);
    for (const [n, c] of pt.names) names.set(n, (names.get(n) ?? 0) + c);
    if (KIND_RANK[pt.kind] < KIND_RANK[kind]) kind = pt.kind;
    rows += pt.rows;
    for (let i = 0; i < pt.hz.length; i += 2) pairs.push([pt.hz[i], pt.hz[i + 1]]);
  }
  let name = '', best = -1;
  for (const [n, c] of names) if (c > best || (c === best && n < name)) { best = c; name = n; }
  // distinct frequencies within the atlas tolerance, each with the first mode that is not "other"
  pairs.sort((x, y) => x[0] - y[0] || x[1] - y[1]);
  const modes = {};
  let freqs = 0;
  for (let i = 0; i < pairs.length;) {
    let j = i, m = 5;
    while (j < pairs.length && pairs[j][0] - pairs[i][0] <= TOL_HZ) { if (pairs[j][1] < m) m = pairs[j][1]; j++; }
    freqs++; modes[MODES[m]] = (modes[MODES[m]] ?? 0) + 1; i = j;
  }
  const tiles = [];
  for (const tk of keys) {
    const pt = a.tiles.get(tk);
    const [ty, tx] = tk.split('_').map(Number);
    let la, lo, r;
    if (pt.sites.size) {
      let sl = 0, so = 0;
      const pts = [...pt.sites].map((s) => s.split(',').map(Number));
      for (const [y, x] of pts) { sl += y; so += x; }
      la = Math.round(sl / pts.length); lo = Math.round(so / pts.length);
      r = 0;
      for (const [y, x] of pts) r = Math.max(r, km(la / 1e4, lo / 1e4, y / 1e4, x / 1e4));
      r = Math.round(r);
    } else { [la, lo] = pt.mob; r = -Math.max(1, Math.round(pt.mob[2])); }
    // the point stays in its tile, so floor(lat)_floor(lon) names it
    la = Math.min(Math.max(la, ty * 1e4), (ty + 1) * 1e4 - 1); lo = Math.min(Math.max(lo, tx * 1e4), (tx + 1) * 1e4 - 1);
    tiles.push([la, lo, pt.rows, r]);
  }
  tiles.sort((x, y) => y[2] - x[2] || x[0] - y[0] || x[1] - y[1]);
  const modesSorted = Object.fromEntries(Object.entries(modes).sort((x, y) => y[1] - x[1] || (x[0] < y[0] ? -1 : 1)));
  const top = [...keys].sort((x, y) => a.tiles.get(y).rows - a.tiles.get(x).rows || (x < y ? -1 : 1))[0];
  return { name, kind, flags: nameFlags(a.key), modes: modesSorted, rows, freqs, tiles, id: top };
}
/** An entry as written; the region id only when the name has more than one region. */
const agencyJson = (e, tiles = e.tiles) => JSON.stringify(e.multi ? [e.name, e.kind, e.flags, e.modes, e.rows, e.freqs, tiles, e.id] : [e.name, e.kind, e.flags, e.modes, e.rows, e.freqs, tiles]);

/**
 * Builds fq/w from the tiles in [outDir] (the ones its index.json lists) and adds "w" to fq/index.json. Returns the
 * stats, or null when there are no tiles. A reader that finds no "w" in fq/index.json searches around the device.
 */
export async function buildNameIndex(outDir, { log = () => {}, maxBytes = NAME_MAX_BYTES } = {}) {
  const t0 = Date.now();
  const index = readJson(path.join(outDir, 'index.json'));
  if (!index || !Array.isArray(index.tiles) || !index.tiles.length) { log('names', 'no tiles, no name index'); return null; }
  const { ag, apt } = collect(outDir, index.tiles);

  // every entry once, as JSON, with the buckets it goes in and its points (for a cell split)
  const items = [];   // { agency?:e, json, pts:[[lat1e4, lon1e4]], words:[...], cats:[...] }
  let entries = 0;
  for (const a of ag.values()) {
    const words = nameWords(a.key), regs = regions([...a.tiles.keys()]);
    for (const keys of regs) {
      const e = agencyEntry(a, keys);
      e.multi = regs.length > 1;
      const cats = [];
      FLAG_BUCKETS.forEach((b, i) => { if (e.flags & (1 << i)) cats.push(b); });
      if (KIND_BUCKETS[e.kind]) cats.push(KIND_BUCKETS[e.kind]);
      items.push({ e, json: agencyJson(e), pts: e.tiles.map((t) => [t[0], t[1]]), words, cats });
      entries++;
    }
  }
  for (const p of apt.values()) {
    const lat = Math.min(Math.max(p.lat, p.ty * 1e4), (p.ty + 1) * 1e4 - 1), lon = Math.min(Math.max(p.lon, p.tx * 1e4), (p.tx + 1) * 1e4 - 1);
    const json = JSON.stringify([p.id, p.name, lat, lon, p.hz.size]);
    const words = [...new Set([...nameWords(p.name), p.id.toLowerCase()].filter((w) => w.length >= 2))];
    items.push({ apt: true, json, pts: [[lat, lon]], words, cats: ['_air'] });
  }

  // two letter prefixes first; one too big is split into three letter buckets
  const p2 = new Map();
  items.forEach((it, i) => { for (const w of it.words) { const k = wordP2(w); let s = p2.get(k); if (!s) { s = new Set(); p2.set(k, s); } s.add(i); } });
  const sizeOf = (set) => { let b = 0; for (const i of set) b += items[i].json.length + 1; return b; };
  const split = [...p2].filter(([, s]) => sizeOf(s) > maxBytes).map(([k]) => k).sort();
  const splitSet = new Set(split);
  const buckets = new Map();
  const add = (k, i) => { let s = buckets.get(k); if (!s) { s = new Set(); buckets.set(k, s); } s.add(i); };
  items.forEach((it, i) => {
    for (const w of it.words) add(splitSet.has(wordP2(w)) ? wordP3(w) : wordP2(w), i);
    for (const c of it.cats) add(c, i);
  });

  const dir = path.join(outDir, 'fq', 'w');
  await fsp.rm(dir, { recursive: true, force: true });
  await fsp.mkdir(dir, { recursive: true });
  const b = {}, g = {};
  let files = 0, raw = 0, gz = 0, biggest = { file: '', bytes: 0 };
  const write = async (name, ids, only) => {
    const a = [], p = [];
    for (const i of [...ids].sort((x, y) => x - y)) {
      const it = items[i];
      if (it.apt) p.push(it.json);
      else a.push(only ? agencyJson(it.e, it.e.tiles.filter((t) => only(t[0], t[1]))) : it.json);
    }
    const body = `{"v":1,"a":[${a.join(',')}],"p":[${p.join(',')}]}`;
    await fsp.writeFile(path.join(dir, `${name}.json`), body);
    files++; raw += body.length; gz += zlib.gzipSync(body, { level: 6 }).length;
    if (body.length > biggest.bytes) biggest = { file: name, bytes: body.length };
  };
  for (const k of [...buckets.keys()].sort()) {
    const ids = buckets.get(k);
    if (sizeOf(ids) <= maxBytes) { b[k] = ids.size; await write(k, ids); continue; }
    // too big for one file: per cell, the largest cell size that keeps every cell under the limit (else 1 degree)
    let pick = null;
    for (const d of NAME_CELLS) {
      const cells = new Map();
      for (const i of ids) {
        const it = items[i], seen = new Set();
        for (const [la, lo] of it.pts) {
          const c = cellOf(la, lo, d); if (seen.has(c)) continue; seen.add(c);
          let s = cells.get(c); if (!s) { s = { ids: [], bytes: 0 }; cells.set(c, s); }
          s.ids.push(i); s.bytes += it.apt ? it.json.length + 1 : it.json.length / Math.max(1, it.pts.length) + 60;
        }
      }
      pick = { d, cells };
      if ([...cells.values()].every((s) => s.bytes <= maxBytes)) break;
    }
    const c = {};
    for (const cell of [...pick.cells.keys()].sort()) {
      const s = pick.cells.get(cell);
      c[cell] = s.ids.length;
      await write(`${k}.${cell}`, s.ids, (la, lo) => cellOf(la, lo, pick.d) === cell);
    }
    g[k] = { d: pick.d, c };
  }
  const w = { v: 1, n: entries, p: apt.size, s: split, b, g };

  // fq/index.json keeps everything it had (v stays 1) and gains "w"
  const fqFile = path.join(outDir, 'fq', 'index.json');
  const fqIndex = readJson(fqFile) ?? { v: 1, built: index.built ?? '', n: [], z: [], x: false, credits: [] };
  fqIndex.w = w;
  await fsp.writeFile(fqFile, JSON.stringify(fqIndex));
  const stats = { entries, licensees: ag.size, airports: apt.size, files, buckets: Object.keys(b).length + Object.keys(g).length, cellBuckets: Object.keys(g).length, split: split.length, rawBytes: raw, gzBytes: gz, biggest, indexBytes: JSON.stringify(w).length, ms: Date.now() - t0 };
  log('names', `${stats.entries} entries (${ag.size} licensee names), ${stats.airports} airports, ${files} files (${stats.cellBuckets} buckets per cell), ${(raw / 1e6).toFixed(1)} MB raw, ${(gz / 1e6).toFixed(1)} MB gz, largest ${biggest.file} ${(biggest.bytes / 1e3).toFixed(0)} KB, ${(stats.ms / 1000).toFixed(1)} s`);
  return stats;
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const i = process.argv.indexOf('--out');
  const out = i > 0 ? process.argv[i + 1] : null;
  if (!out) { console.error('usage: names.mjs --out <atlas/v1 folder>'); process.exit(2); }
  buildNameIndex(out, { log: (...a) => console.log(`[${a[0]}]`, ...a.slice(1)) })
    .then((s) => { if (s) console.log(JSON.stringify(s)); })
    .catch((e) => { console.error(e); process.exit(1); });
}
