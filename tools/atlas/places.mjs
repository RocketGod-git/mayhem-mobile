// FQ sidecars for the Agency Atlas: a place and postal code index (city, county, ZIP to a position) and the
// per-tile extras (FCC radio service code and station class). Written under <out>/fq/ next to the tiles, which
// stay exactly as they were (format v1), so no app that reads the tiles sees a change.
//
// Output (format v1, see web/src/fq.ts for the reader):
//   fq/index.json     { "v":1, "built":"YYYY-MM-DD", "n":["pa", ...], "z":["91", ...], "x":true, "credits":[...] }
//   fq/n/{p}.json     { "v":1, "p":[[name, admin, cc, lat1e4, lon1e4, size, type], ...] }
//                     p = the first two letters of the folded name; type "c" a city (size = population),
//                     "k" a county (size = land area in km2)
//   fq/z/{p}.json     { "v":1, "z":[[code, cc, place, admin, lat1e4, lon1e4], ...] }
//                     p = the first two characters of the folded code (US "91", Canada "m5")
//   fq/x/{tile}.json  { "v":1, "n":rows, "h":hash, "t":["", "PW|FB2", ...], "i":[1, 0, ...] }
//                     one entry per lic row of the tile, in the tile's order: an index into t, whose entries are
//                     "service|station class" ("" for none). h is placeHash() over the tile's rows, so a reader
//                     can tell a sidecar from another week's build and ignore it.
//
// Sources: GeoNames cities1000 and postal codes (CC BY 4.0), US Census Gazetteer counties (public domain).
// About 13.5 MB of downloads, well under a minute of processing.
import fsp from 'node:fs/promises';
import path from 'node:path';
import { zipEntries, zipStream, lines } from './lib.mjs';

export const PLACE_SOURCES = {
  cities: { url: 'https://download.geonames.org/export/dump/cities1000.zip', file: 'geonames-cities1000.zip' },
  admin1: { url: 'https://download.geonames.org/export/dump/admin1CodesASCII.txt', file: 'geonames-admin1CodesASCII.txt' },
  counties: { url: 'https://www2.census.gov/geo/docs/maps-data/data/gazetteer/2024_Gazetteer/2024_Gaz_counties_national.zip', file: 'census-2024-gaz-counties.zip' },
};
/** The postal code files, one per country the atlas covers (GeoNames ships GB and CA as outward codes / FSAs). */
export const POSTAL_COUNTRIES = ['US', 'CA', 'GB', 'AU', 'PL', 'BR'];
export const postalSource = (cc) => ({ url: `https://download.geonames.org/export/zip/${cc}.zip`, file: `geonames-postal-${cc}.zip` });

export const PLACE_CREDITS = {
  geonames: 'Place names and postal codes from GeoNames (geonames.org), licensed CC BY 4.0.',
  census: 'US county positions from the US Census Bureau Gazetteer Files (public domain).',
};

/** A name as FQ compares it: no accents, lowercase, every run of other characters one space. */
export function placeFold(s) {
  return String(s || '').normalize('NFD').replace(/[̀-ͯ]/g, '').toLowerCase()
    .replace(/[^a-z0-9]+/g, ' ').trim();
}
/** The shard a folded name lives in: its first two letters or digits ("pasadena" is "pa", "o fallon" is "of"). */
export function placeShard(fold) {
  const s = fold.replace(/ /g, '');
  return (s + '__').slice(0, 2);
}
/** A postal code as FQ compares it: uppercase, no spaces or dashes ("m5v 3l9" is "M5V3L9"). */
export function postalFold(s) {
  return String(s || '').toUpperCase().replace(/[^A-Z0-9]/g, '');
}
export const postalShard = (fold) => (fold.toLowerCase() + '__').slice(0, 2);

/**
 * FNV-1a (32 bit) over every row of a tile as `${hz},${call};`, in the tile's order. The sidecar carries it and the
 * reader computes the same over the tile it has, so a tile and a sidecar from different weeks never pair up.
 */
export function placeHash(rows) {
  let h = 2166136261;
  for (const [hz, call] of rows) {
    const s = `${hz},${call};`;
    for (let i = 0; i < s.length; i++) { h ^= s.charCodeAt(i); h = Math.imul(h, 16777619) >>> 0; }
  }
  return h >>> 0;
}

// Canada's and Australia's GeoNames admin1 codes are numbers; the screen shows the usual abbreviations.
const CA_ADMIN = { '01': 'AB', '02': 'BC', '03': 'MB', '04': 'NB', '05': 'NL', '07': 'NS', '08': 'ON', '09': 'PE', '10': 'QC', '11': 'SK', '12': 'YT', '13': 'NT', '14': 'NU' };
const AU_ADMIN = { '01': 'ACT', '02': 'NSW', '03': 'NT', '04': 'QLD', '05': 'SA', '06': 'TAS', '07': 'VIC', '08': 'WA' };

async function* tabRows(stream) {
  for await (const line of lines(stream, 'utf-8')) if (line && line[0] !== '#') yield line.split('\t');
}
async function firstEntry(zipFile, rx) {
  const names = [...(await zipEntries(zipFile)).keys()];
  const n = names.find((x) => rx.test(x));
  if (!n) throw new Error(`no entry matching ${rx} in ${zipFile}`);
  return zipStream(zipFile, n);
}
const e4 = (v) => Math.round(Number(v) * 1e4);
const okPos = (la, lo) => Number.isFinite(la) && Number.isFinite(lo) && Math.abs(la) <= 900000 && Math.abs(lo) <= 1800000 && !(la === 0 && lo === 0);

/**
 * Builds fq/index.json, fq/n and fq/z. `dl(source)` downloads (or reuses) a source and returns its local path; a
 * source that fails is left out and the rest still build. Returns { credits, stats } (credits only for sources used).
 */
export async function buildPlaces(outDir, dl, log) {
  const dir = path.join(outDir, 'fq');
  const names = new Map(), zips = new Map(), stats = { cities: 0, counties: 0, postal: 0, failed: [] };
  const credits = new Set();
  const addName = (row) => {
    const f = placeFold(row[0]); if (!f) return;
    const k = placeShard(f);
    let s = names.get(k); if (!s) { s = []; names.set(k, s); }
    s.push(row);
  };

  // admin1 names, for the countries whose codes are not already short
  const admin1 = new Map();
  try {
    const f = await dl(PLACE_SOURCES.admin1);
    for await (const r of tabRows((await import('node:fs')).createReadStream(f))) admin1.set(r[0], r[2] || r[1]);
  } catch (e) { log('places', 'admin1 names FAILED:', e.message || e); stats.failed.push('admin1'); }
  const adminOf = (cc, code) => cc === 'US' ? code : cc === 'CA' ? (CA_ADMIN[code] ?? '') : cc === 'AU' ? (AU_ADMIN[code] ?? '') : (admin1.get(`${cc}.${code}`) ?? '');

  // GeoNames cities1000: every populated place of 1,000 people or more, the whole world (airports are everywhere)
  try {
    const zip = await dl(PLACE_SOURCES.cities);
    for await (const r of tabRows(await firstEntry(zip, /cities1000\.txt$/))) {
      if (r.length < 15) continue;
      const la = e4(r[4]), lo = e4(r[5]);
      if (!okPos(la, lo)) continue;
      const cc = r[8], pop = Math.max(0, Number(r[14]) || 0);
      addName([r[1], adminOf(cc, r[10]), cc, la, lo, pop, 'c']);
      if (r[2] && placeFold(r[2]) !== placeFold(r[1])) addName([r[2], adminOf(cc, r[10]), cc, la, lo, pop, 'c']);
      stats.cities++;
    }
    credits.add(PLACE_CREDITS.geonames);
  } catch (e) { log('places', 'GeoNames cities FAILED:', e.message || e); stats.failed.push('cities'); }

  // US counties (Census Gazetteer): "Los Angeles County", its internal point and land area
  try {
    const zip = await dl(PLACE_SOURCES.counties);
    let h = null;
    for await (const r0 of tabRows(await firstEntry(zip, /\.txt$/i))) {
      const r = r0.map((x) => x.trim());
      if (!h) { h = Object.fromEntries(r.map((x, i) => [x, i])); continue; }
      const la = e4(r[h.INTPTLAT]), lo = e4(r[h.INTPTLONG]);
      if (!okPos(la, lo)) continue;
      const km2 = Math.round((Number(r[h.ALAND]) || 0) / 1e6);
      addName([r[h.NAME], r[h.USPS], 'US', la, lo, km2, 'k']);
      stats.counties++;
    }
    if (stats.counties) credits.add(PLACE_CREDITS.census);
  } catch (e) { log('places', 'Census counties FAILED:', e.message || e); stats.failed.push('counties'); }

  // postal codes: country, code, place, admin name, admin code, ..., lat, lon
  for (const cc of POSTAL_COUNTRIES) {
    try {
      const zip = await dl(postalSource(cc));
      for await (const r of tabRows(await firstEntry(zip, new RegExp(`^${cc}\\.txt$`)))) {
        if (r.length < 11) continue;
        const code = postalFold(r[1]); if (!code) continue;
        const la = e4(r[9]), lo = e4(r[10]);
        if (!okPos(la, lo)) continue;
        const admin = cc === 'US' || cc === 'CA' || cc === 'AU' ? (r[4] || '') : (r[3] || '');
        const k = postalShard(code);
        let s = zips.get(k); if (!s) { s = []; zips.set(k, s); }
        s.push([code, cc, r[2] || '', admin, la, lo]);
        stats.postal++;
      }
      credits.add(PLACE_CREDITS.geonames);
    } catch (e) { log('places', `postal ${cc} FAILED:`, e.message || e); stats.failed.push(`postal ${cc}`); }
  }

  await fsp.rm(path.join(dir, 'n'), { recursive: true, force: true });
  await fsp.rm(path.join(dir, 'z'), { recursive: true, force: true });
  if (!names.size && !zips.size) return { credits: [], stats, written: false };
  await fsp.mkdir(path.join(dir, 'n'), { recursive: true });
  await fsp.mkdir(path.join(dir, 'z'), { recursive: true });
  let bytes = 0;
  // the biggest places first in each shard, so a reader that stops early has the ones most asked for
  for (const [k, rows] of names) {
    const seen = new Set();
    const uniq = rows.sort((a, b) => b[5] - a[5] || (a[0] < b[0] ? -1 : 1)).filter((r) => { const id = `${placeFold(r[0])}|${r[1]}|${r[2]}|${r[6]}`; return !seen.has(id) && !!seen.add(id); });
    const body = JSON.stringify({ v: 1, p: uniq });
    bytes += body.length; await fsp.writeFile(path.join(dir, 'n', `${k}.json`), body);
  }
  for (const [k, rows] of zips) {
    const seen = new Set();
    const uniq = rows.sort((a, b) => (a[0] < b[0] ? -1 : a[0] > b[0] ? 1 : a[1] < b[1] ? -1 : 1)).filter((r) => { const id = `${r[0]}|${r[1]}`; return !seen.has(id) && !!seen.add(id); });
    const body = JSON.stringify({ v: 1, z: uniq });
    bytes += body.length; await fsp.writeFile(path.join(dir, 'z', `${k}.json`), body);
  }
  stats.nameShards = names.size; stats.zipShards = zips.size; stats.rawBytes = bytes;
  log('places', `${stats.cities} cities, ${stats.counties} counties, ${stats.postal} postal codes, ${names.size}+${zips.size} shards, ${(bytes / 1e6).toFixed(1)} MB raw`);
  return { credits: [...credits], stats, written: true, nameKeys: [...names.keys()].sort(), zipKeys: [...zips.keys()].sort() };
}

/** Writes fq/index.json once the places and the tile extras are written. */
export async function writeFqIndex(outDir, built, places, extras, credits) {
  const dir = path.join(outDir, 'fq');
  await fsp.mkdir(dir, { recursive: true });
  const index = { v: 1, built, n: places.nameKeys ?? [], z: places.zipKeys ?? [], x: extras > 0, credits };
  await fsp.writeFile(path.join(dir, 'index.json'), JSON.stringify(index));
  return index;
}
