#!/usr/bin/env node
// Agency Atlas build: turns public license data into 1 degree JSON tiles.
//
// Usage:
//   node tools/atlas/build.mjs --raw <scratch dir> --out <output dir> [--refresh] [--offline]
//                              [--only fcc,ised,acma,air] [--max-age-days 6]
//
// Sources (licenses: FCC public domain, ISED Open Government Licence - Canada, ACMA RRL license with
// attribution and no natural-person client data, OurAirports public domain):
//   FCC ULS l_LMpriv.zip + l_LMcomm.zip, ISED TAFL land mobile CSV, ACMA RRL spectra_rrl.zip,
//   OurAirports airport-frequencies.csv + airports.csv.
// Output: <out>/index.json and <out>/<lat>_<lon>.json (format v1, see the Agency Atlas spec).
import fsp from 'node:fs/promises';
import path from 'node:path';
import zlib from 'node:zlib';
import v8 from 'node:v8';
import { spawnSync } from 'node:child_process';
import {
  fetchCached, zipEntries, zipStream, lines, csvRecords, emissionBit, modeFromBits,
  cleanName, normName, looksLikePerson, setGivenNames, PS_RX, kindFromName, inRange,
} from './lib.mjs';

// Re-run with a larger heap: the FCC joins keep a few million small map entries.
if (v8.getHeapStatistics().heap_size_limit < 6 * 1024 ** 3 && !process.env.ATLAS_CHILD) {
  const r = spawnSync(process.execPath, ['--max-old-space-size=12288', ...process.argv.slice(1)], {
    stdio: 'inherit', env: { ...process.env, ATLAS_CHILD: '1' },
  });
  process.exit(r.status ?? 1);
}

const SOURCES = {
  fccPriv: { url: 'https://data.fcc.gov/download/pub/uls/complete/l_LMpriv.zip', file: 'l_LMpriv.zip' },
  fccComm: { url: 'https://data.fcc.gov/download/pub/uls/complete/l_LMcomm.zip', file: 'l_LMcomm.zip' },
  ised: { url: 'https://www.ic.gc.ca/engineering/SMS_TAFL_Files/TAFL_LandMobile-LTAF_MobileTerrestre.zip', file: 'TAFL_LandMobile.zip' },
  acma: { url: 'https://cdn.acma.gov.au/rrl/spectra_rrl.zip', file: 'spectra_rrl.zip' },
  airFreq: { url: 'https://davidmegginson.github.io/ourairports-data/airport-frequencies.csv', file: 'airport-frequencies.csv' },
  airports: { url: 'https://davidmegginson.github.io/ourairports-data/airports.csv', file: 'airports.csv' },
};

const CREDITS = {
  fcc: 'FCC Universal Licensing System license data (public domain).',
  ised: 'Contains information licensed under the Open Government Licence – Canada.',
  acma: 'Based on Australian Communications and Media Authority information.',
  air: 'Airport frequencies from OurAirports (public domain).',
};

// ---------- args ----------

function parseArgs(argv) {
  const a = { raw: null, out: null, refresh: false, offline: false, only: null, maxAgeDays: 6 };
  for (let i = 0; i < argv.length; i++) {
    const k = argv[i];
    if (k === '--raw') a.raw = argv[++i];
    else if (k === '--out') a.out = argv[++i];
    else if (k === '--refresh') a.refresh = true;
    else if (k === '--offline') a.offline = true;
    else if (k === '--only') a.only = new Set(argv[++i].split(','));
    else if (k === '--max-age-days') a.maxAgeDays = Number(argv[++i]);
    else throw new Error(`unknown argument ${k}`);
  }
  if (!a.raw || !a.out) throw new Error('need --raw <dir> and --out <dir>');
  a.raw = path.resolve(a.raw);
  a.out = path.resolve(a.out);
  return a;
}

const args = parseArgs(process.argv.slice(2));
const want = (s) => !args.only || args.only.has(s);
const today = new Date();
const todayIso = today.toISOString().slice(0, 10);
const log = (...m) => console.error(`[atlas ${new Date().toISOString().slice(11, 19)}]`, ...m);

// ---------- tile store ----------

const tiles = new Map();
const stats = {};

function statFor(src) {
  if (!stats[src]) {
    // The source tag written as the 9th element of every lic row.
    const tag = src.startsWith('fcc') ? 'FCC' : src === 'ised' ? 'ISED' : src === 'acma' ? 'ACMA' : '';
    Object.defineProperty(stats[src] = { rowsIn: 0, kept: 0, unique: 0, dropped: {} }, 'tag', { value: tag });
  }
  return stats[src];
}
function drop(st, why) {
  st.dropped[why] = (st.dropped[why] || 0) + 1;
}
function tileFor(lat1e4, lon1e4) {
  const key = `${Math.floor(lat1e4 / 1e4)}_${Math.floor(lon1e4 / 1e4)}`;
  let t = tiles.get(key);
  if (!t) {
    t = { names: new Map(), lic: new Set(), air: new Set() };
    tiles.set(key, t);
  }
  return t;
}
function validPoint(lat, lon) {
  return Number.isFinite(lat) && Number.isFinite(lon) && Math.abs(lat) <= 90 && Math.abs(lon) <= 180 &&
    !(lat === 0 && lon === 0);
}

function addLic(st, hz, name, kind, mode, lat, lon, radiusKm, call) {
  st.kept++;
  const la = Math.round(lat * 1e4);
  const lo = Math.round(lon * 1e4);
  const t = tileFor(la, lo);
  let idx = t.names.get(name);
  if (idx === undefined) { idx = t.names.size; t.names.set(name, idx); }
  const r = Math.round((radiusKm || 0) * 10) / 10;
  const row = `[${hz},${idx},"${kind}","${mode}",${la},${lo},${r},${JSON.stringify(call || '')},"${st.tag}"]`;
  if (!t.lic.has(row)) { t.lic.add(row); st.unique++; }
}

function addAir(st, hz, ident, name, type, desc, lat, lon) {
  st.kept++;
  const la = Math.round(lat * 1e4);
  const lo = Math.round(lon * 1e4);
  const t = tileFor(la, lo);
  const row = JSON.stringify([hz, ident, name, type, desc, la, lo]);
  if (!t.air.has(row)) { t.air.add(row); st.unique++; }
}

// ---------- given names (privacy backstop) ----------

// Sources without a reliable person flag (ISED) are screened by name. The list of given names comes
// from the data itself: FCC individual licensees have a first-name field, ACMA marks persons by type.
async function learnGivenNames(fccZip, acmaZip) {
  const count = new Map();
  const bump = (n) => {
    const k = String(n || '').toUpperCase().trim().replace(/\.$/, '');
    if (k.length >= 2 && /^[A-ZÀ-ÖØ-Þ'-]+$/u.test(k)) count.set(k, (count.get(k) || 0) + 1);
  };
  if (fccZip) {
    for await (const line of lines(await zipStream(fccZip, 'EN.dat'), 'latin1')) {
      if (!line.startsWith('EN|')) continue;
      const f = line.split('|');
      if (f[5] === 'L' && f[8]) bump(f[8]);
    }
  }
  if (acmaZip) {
    await csvTable(acmaZip, 'client.csv', (r, h) => {
      if (r[h.CLIENT_TYPE_ID] === '7') bump(String(r[h.LICENCEE] || '').trim().split(/\s+/)[0]);
    });
  }
  const set = new Set([...count].filter(([, c]) => c >= 3).map(([k]) => k));
  setGivenNames(set);
  log('given names', set.size);
}

// ---------- FCC ULS ----------

const FCC_PS = new Set(['PW', 'GE', 'YE', 'GF', 'YF', 'SG', 'SY']);

function fccDate(s) {
  const m = /^(\d\d)\/(\d\d)\/(\d{4})$/.exec(s || '');
  return m ? new Date(Date.UTC(+m[3], +m[1] - 1, +m[2])) : null;
}
function dms(d, m, s, dir) {
  if (d === '' || d === undefined) return null;
  let v = Number(d) + Number(m || 0) / 60 + Number(s || 0) / 3600;
  if (!Number.isFinite(v)) return null;
  if (dir === 'S' || dir === 'W') v = -v;
  return v;
}

async function fccZip(zipFile, src) {
  const st = statFor(src);
  const rd = async function* (rec) {
    for await (const line of lines(await zipStream(zipFile, `${rec}.dat`), 'latin1')) {
      if (line.charCodeAt(0) === rec.charCodeAt(0) && line.startsWith(rec + '|')) yield line.split('|');
    }
  };

  // HD: active, unexpired licenses.
  const lic = new Map();
  let hdAll = 0;
  for await (const f of rd('HD')) {
    hdAll++;
    if (f[5] !== 'A') continue;
    const exp = fccDate(f[8]);
    if (exp && exp < today) continue;
    lic.set(+f[1], { call: f[4], svc: f[6], name: null });
  }
  log(src, `HD ${hdAll} rows, ${lic.size} active`);

  // EN: licensee entity. Drop individuals (applicant type I, or a first/last name present).
  let persons = 0, enRows = 0;
  for await (const f of rd('EN')) {
    if (f[5] !== 'L') continue;
    const L = lic.get(+f[1]);
    if (!L || L.name !== null) continue;
    enRows++;
    const type = f[23] || '';
    const entity = f[7] || '';
    let person = type === 'I' || !!(f[8] || f[10]) || !entity.trim();
    if (!person && type !== 'G' && looksLikePerson(cleanName(entity))) person = true;
    if (person) { persons++; L.name = ''; continue; }
    L.name = normName(entity);
    L.gov = type === 'G';
  }
  log(src, `EN ${enRows} licensee rows, ${persons} individuals dropped`);

  // LO: locations.
  const locs = new Map();
  for await (const f of rd('LO')) {
    const usi = +f[1];
    const L = lic.get(usi);
    if (!L || !L.name) continue;
    const lat = dms(f[19], f[20], f[21], f[22]);
    const lon = dms(f[23], f[24], f[25], f[26]);
    locs.set(usi * 1e5 + (+f[8] || 0), {
      type: f[6], lat, lon, radius: Number(f[15]) || 0, corr: Number(f[10]) || 0,
    });
  }
  log(src, `LO ${locs.size} locations kept`);

  // EM: emission designators per license and frequency (any location), as a mode bit set.
  const modes = new Map();
  for await (const f of rd('EM')) {
    const usi = +f[1];
    const L = lic.get(usi);
    if (!L || !L.name) continue;
    const mhz = Number(f[7]);
    if (!(mhz >= 25 && mhz <= 1000)) continue;
    const k = usi * 2e8 + Math.round(mhz * 1e5);
    modes.set(k, (modes.get(k) || 0) | emissionBit(f[9]));
  }
  log(src, `EM ${modes.size} license/frequency pairs`);

  // FR: frequencies, joined to location and emission.
  for await (const f of rd('FR')) {
    st.rowsIn++;
    const usi = +f[1];
    const L = lic.get(usi);
    if (!L) { drop(st, 'inactive'); continue; }
    if (!L.name) { drop(st, L.name === '' ? 'individual' : 'noLicensee'); continue; }
    const mhz = Number(f[10]);
    const hz = Math.round(mhz * 1e6);
    if (!inRange(hz)) { drop(st, 'outOfRange'); continue; }
    const upper = Number(f[11]);
    if (upper && upper - mhz > 0.0125) { drop(st, 'bandBlock'); continue; }
    const loc = locs.get(usi * 1e5 + (+f[6] || 0));
    if (!loc) { drop(st, 'noLocation'); continue; }
    let lat = loc.lat, lon = loc.lon, radius = 0;
    if (lat !== null && lon !== null) {
      radius = loc.type === 'F' ? 0 : loc.radius;
    } else {
      const base = loc.corr ? locs.get(usi * 1e5 + loc.corr) : null;
      if (!base || base.lat === null || base.lon === null || !(loc.radius > 0)) { drop(st, 'noPosition'); continue; }
      lat = base.lat; lon = base.lon; radius = loc.radius;
    }
    if (!validPoint(lat, lon)) { drop(st, 'badPosition'); continue; }
    const bits = modes.get(usi * 2e8 + Math.round(mhz * 1e5)) || 0;
    const kind = FCC_PS.has(L.svc) ? 'ps' : kindFromName(L.name, L.gov);
    addLic(st, hz, L.name, kind, modeFromBits(bits), lat, lon, radius, L.call);
  }
  log(src, `FR ${st.rowsIn} rows, ${st.kept} kept, ${st.unique} unique`);
}

// ---------- ISED TAFL (Canada) ----------

const ISED_MOBILE = new Set(['2', '3', '19', '20']);
const ISED_TRANSPORTABLE = new Set(['7', '9', '12', '14', '16']);

async function ised(zipFile) {
  const st = statFor('ised');
  const entries = await zipEntries(zipFile);
  const csvName = [...entries.keys()].find((n) => n.toLowerCase().endsWith('.csv'));
  for await (const r of csvRecords(await zipStream(zipFile, csvName), 'utf-8')) {
    if (r.length < 56) continue;
    st.rowsIn++;
    // 0-based columns from the ISED "Field Descriptions" PDF (1-based there).
    const status = r[51];
    if (status !== 'G' && status !== '11') { drop(st, 'notGranted'); continue; }
    const hz = Math.round(Number(r[1]) * 1e6);
    if (!inRange(hz)) { drop(st, 'outOfRange'); continue; }
    const cleaned = cleanName(r[54]);
    if (!cleaned) { drop(st, 'noLicensee'); continue; }
    if (looksLikePerson(cleaned)) { drop(st, 'individual'); continue; }
    const name = normName(cleaned);
    const lat = Number(r[40]), lon = Number(r[41]);
    if (r[40] === '' || r[41] === '' || !validPoint(lat, lon)) { drop(st, 'noPosition'); continue; }
    const type = r[34];
    const rad = Number(r[45]) || 0;
    let radius = 0;
    if (ISED_MOBILE.has(type)) {
      if (!(rad > 0)) { drop(st, 'mobileNoRadius'); continue; }
      radius = rad;
    } else if (ISED_TRANSPORTABLE.has(type) && rad > 0) {
      radius = rad;
    }
    const kind = PS_RX.test(name) || r[50] === 'PS700' ? 'ps' : kindFromName(name, false);
    addLic(st, hz, name, kind, modeFromBits(emissionBit(r[11])), lat, lon, radius, r[33] || '');
  }
  log('ised', `${st.rowsIn} rows, ${st.kept} kept, ${st.unique} unique`);
}

// ---------- ACMA RRL (Australia) ----------

async function csvTable(zipFile, name, onRow) {
  let head = null;
  for await (const r of csvRecords(await zipStream(zipFile, name), 'utf-8')) {
    if (!head) { head = Object.fromEntries(r.map((h, i) => [h.trim(), i])); continue; }
    onRow(r, head);
  }
}

async function acma(zipFile) {
  const st = statFor('acma');
  const clients = new Map();
  await csvTable(zipFile, 'client.csv', (r, h) => {
    const type = r[h.CLIENT_TYPE_ID];
    const legal = cleanName(r[h.LICENCEE]);
    const trading = cleanName(r[h.TRADING_NAME]);
    // Client type 7 is "Person"; the name test is a backstop for people filed as groups.
    if (type === '7' || !legal || looksLikePerson(legal)) { clients.set(r[h.CLIENT_NO], null); return; }
    let name = normName(legal);
    const tn = trading ? normName(trading) : '';
    if (tn && PS_RX.test(tn) && !PS_RX.test(name) && !looksLikePerson(trading)) name = tn;
    clients.set(r[h.CLIENT_NO], { name, type, cat: r[h.CAT_ID] });
  });
  const lics = new Map();
  await csvTable(zipFile, 'licence.csv', (r, h) => {
    if (r[h.SV_ID] !== '3') return;
    if (r[h.STATUS] !== '1' && r[h.STATUS] !== '3') return;
    const exp = r[h.DATE_OF_EXPIRY];
    if (exp && exp < todayIso) return;
    lics.set(r[h.LICENCE_NO], r[h.CLIENT_NO]);
  });
  const sites = new Map();
  await csvTable(zipFile, 'site.csv', (r, h) => {
    sites.set(r[h.SITE_ID], [Number(r[h.LATITUDE]), Number(r[h.LONGITUDE])]);
  });
  log('acma', `${clients.size} clients, ${lics.size} active land mobile licenses, ${sites.size} sites`);
  await csvTable(zipFile, 'device_details.csv', (r, h) => {
    if (r[h.SV_ID] !== '3') return;
    st.rowsIn++;
    const clientNo = lics.get(r[h.LICENCE_NO]);
    if (clientNo === undefined) { drop(st, 'inactive'); return; }
    const c = clients.get(clientNo);
    if (!c) { drop(st, c === null ? 'individual' : 'noLicensee'); return; }
    const hz = Math.round(Number(r[h.FREQUENCY]));
    if (!inRange(hz)) { drop(st, 'outOfRange'); return; }
    const site = sites.get(r[h.SITE_ID]);
    if (!site || !validPoint(site[0], site[1])) { drop(st, 'noPosition'); return; }
    const radius = Number(r[h.SITE_RADIUS]) || 0;
    const gov = ['1', '2', '3', '4'].includes(c.type);
    let kind;
    if (PS_RX.test(c.name) || (c.cat === '13' && (gov || c.type === '6'))) kind = 'ps';
    else {
      kind = kindFromName(c.name, gov);
      if (kind === 'biz' || kind === 'gov') {
        if (c.cat === '4') kind = 'util';
        else if (c.cat === '7') kind = 'trans';
      }
    }
    addLic(st, hz, c.name, kind, modeFromBits(emissionBit(r[h.EMISSION])), site[0], site[1], radius,
      r[h.CALL_SIGN] || '');
  });
  log('acma', `${st.rowsIn} rows, ${st.kept} kept, ${st.unique} unique`);
}

// ---------- OurAirports ----------

async function airports(freqFile, aptFile) {
  const st = statFor('air');
  const fs = await import('node:fs');
  const apts = new Map();
  let head = null;
  for await (const r of csvRecords(fs.createReadStream(aptFile), 'utf-8')) {
    if (!head) { head = Object.fromEntries(r.map((x, i) => [x, i])); continue; }
    if (r[head.type] === 'closed') continue;
    apts.set(r[head.id], { name: r[head.name], lat: Number(r[head.latitude_deg]), lon: Number(r[head.longitude_deg]) });
  }
  head = null;
  for await (const r of csvRecords(fs.createReadStream(freqFile), 'utf-8')) {
    if (!head) { head = Object.fromEntries(r.map((x, i) => [x, i])); continue; }
    st.rowsIn++;
    const a = apts.get(r[head.airport_ref]);
    if (!a) { drop(st, 'closedOrMissingAirport'); continue; }
    const hz = Math.round(Number(r[head.frequency_mhz]) * 1e6);
    if (!inRange(hz)) { drop(st, 'outOfRange'); continue; }
    if (!validPoint(a.lat, a.lon)) { drop(st, 'noPosition'); continue; }
    const type = String(r[head.type] || '').trim().toUpperCase();
    const desc = String(r[head.description] || '').replace(/\s+/g, ' ').trim();
    addAir(st, hz, r[head.airport_ident], a.name, type, desc, a.lat, a.lon);
  }
  log('air', `${st.rowsIn} rows, ${st.kept} kept, ${st.unique} unique`);
}

// ---------- output ----------

function rowFreq(s) {
  return Number(s.slice(1, s.indexOf(',')));
}

async function writeTiles() {
  await fsp.mkdir(args.out, { recursive: true });
  for (const f of await fsp.readdir(args.out)) {
    if (/^-?\d+_-?\d+\.json$/.test(f) || f === 'index.json') await fsp.unlink(path.join(args.out, f));
  }
  const keys = [...tiles.keys()].sort((a, b) => {
    const [la, lo] = a.split('_').map(Number);
    const [lb, lob] = b.split('_').map(Number);
    return la - lb || lo - lob;
  });
  const sizes = [];
  for (const key of keys) {
    const t = tiles.get(key);
    const names = [...t.names.keys()];
    const lic = [...t.lic].sort((a, b) => rowFreq(a) - rowFreq(b) || (a < b ? -1 : a > b ? 1 : 0));
    const air = [...t.air].sort((a, b) => rowFreq(a) - rowFreq(b) || (a < b ? -1 : a > b ? 1 : 0));
    const body = `{"v":1,"names":${JSON.stringify(names)},"lic":[${lic.join(',')}],"air":[${air.join(',')}]}`;
    await fsp.writeFile(path.join(args.out, `${key}.json`), body);
    const gz = zlib.gzipSync(body, { level: 6 }).length;
    sizes.push({ key, raw: Buffer.byteLength(body), gz, lic: lic.length, air: air.length });
  }
  const credits = [];
  if (want('fcc')) credits.push(CREDITS.fcc);
  if (want('ised')) credits.push(CREDITS.ised);
  if (want('acma')) credits.push(CREDITS.acma);
  if (want('air')) credits.push(CREDITS.air);
  const index = { v: 1, built: todayIso, tiles: keys, credits };
  await fsp.writeFile(path.join(args.out, 'index.json'), JSON.stringify(index));
  return sizes;
}

// ---------- main ----------

async function main() {
  const dl = async (s) => (await fetchCached(s.url, path.join(args.raw, s.file), {
    maxAgeDays: args.refresh ? 0 : args.maxAgeDays, offline: args.offline,
  })).file;

  await learnGivenNames(await dl(SOURCES.fccPriv), await dl(SOURCES.acma));

  if (want('fcc')) {
    await fccZip(await dl(SOURCES.fccPriv), 'fccPriv');
    await fccZip(await dl(SOURCES.fccComm), 'fccComm');
  }
  if (want('ised')) await ised(await dl(SOURCES.ised));
  if (want('acma')) await acma(await dl(SOURCES.acma));
  if (want('air')) await airports(await dl(SOURCES.airFreq), await dl(SOURCES.airports));

  const sizes = await writeTiles();
  const totRaw = sizes.reduce((s, x) => s + x.raw, 0);
  const totGz = sizes.reduce((s, x) => s + x.gz, 0);
  const byGz = [...sizes].sort((a, b) => b.gz - a.gz);
  const summary = {
    built: todayIso,
    sources: stats,
    tiles: sizes.length,
    totalRawBytes: totRaw,
    totalGzipBytes: totGz,
    largest: byGz.slice(0, 10),
    over3MBgz: byGz.filter((x) => x.gz > 3 * 1024 * 1024).length,
    over1MBgz: byGz.filter((x) => x.gz > 1024 * 1024).length,
  };
  summary.peakRssMB = Math.round(process.resourceUsage().maxRSS / 1024);
  await fsp.writeFile(path.join(args.raw, 'last-build-stats.json'), JSON.stringify(summary, null, 2));
  console.log(JSON.stringify(summary, null, 2));
}

main().catch((e) => { console.error(e); process.exit(1); });
