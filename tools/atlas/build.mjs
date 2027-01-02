#!/usr/bin/env node
// Agency Atlas build: turns public license data into 1 degree JSON tiles.
//
// Usage:
//   node tools/atlas/build.mjs --raw <scratch dir> --out <output dir> [--refresh] [--offline]
//                              [--only fcc,ised,acma,ofcom,anatel,uke,air,places,names] [--max-age-days 6]
//
// Sources (licenses: FCC public domain, ISED Open Government Licence - Canada, ACMA RRL license with
// attribution and no natural-person client data, OurAirports public domain):
//   FCC ULS l_LMpriv.zip + l_LMcomm.zip, ISED TAFL land mobile CSV, ACMA RRL spectra_rrl.zip, Ofcom WTR.csv,
//   OurAirports airport-frequencies.csv + airports.csv.
// Output: <out>/index.json and <out>/<lat>_<lon>.json (format v1, see the Agency Atlas spec), and the FQ sidecars
// under <out>/fq/ (places and postal codes, per-tile FCC service and station class, see places.mjs; the worldwide
// name index, written from the finished tiles, see names.mjs). The tiles
// themselves never change shape for the sidecars: the apps already shipped read them as before.
import fsp from 'node:fs/promises';
import path from 'node:path';
import zlib from 'node:zlib';
import v8 from 'node:v8';
import { spawnSync } from 'node:child_process';
import {
  fetchCached, zipEntries, zipStream, lines, csvRecords, emissionBit, modeFromBits,
  cleanName, normName, looksLikePerson, setGivenNames, PS_RX, PL_ORG_RX, PL_PERSON_RX, kindFromName, inRange, xlsxRows,
} from './lib.mjs';
import { buildPlaces, writeFqIndex, placeHash } from './places.mjs';
import { buildNameIndex } from './names.mjs';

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
  ofcom: { url: 'https://static.ofcom.org.uk/static/radiolicensing/html/register/WTR.csv', file: 'WTR.csv' },
  anatel: { url: 'https://www.anatel.gov.br/dadosabertos/paineis_de_dados/outorga_e_licenciamento/estacoes_licenciadas.zip', file: 'anatel_estacoes_licenciadas.zip' },
  airFreq: { url: 'https://davidmegginson.github.io/ourairports-data/airport-frequencies.csv', file: 'airport-frequencies.csv' },
  airports: { url: 'https://davidmegginson.github.io/ourairports-data/airports.csv', file: 'airports.csv' },
};

const CREDITS = {
  fcc: 'FCC Universal Licensing System license data (public domain).',
  ised: 'Contains information licensed under the Open Government Licence – Canada.',
  acma: 'Based on Australian Communications and Media Authority information.',
  ofcom: 'Contains public sector information licensed under the Open Government Licence v3.0.',
  anatel: 'Fonte: Anatel, Dados Abertos, Estações Licenciadas (Brazil).',
  uke: 'Source: Office of Electronic Communications (UKE), dane.gov.pl, licensed CC BY 4.0 (Poland).',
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

// Source tag written as the 9th element of every lic row.
const TAGS = { fccPriv: 'FCC', fccComm: 'FCC', ised: 'ISED', acma: 'ACMA', ofcom: 'OFCOM', anatel: 'ANATEL', uke: 'UKE', mic: 'MIC' };

// Rows are staged per source and only placed in tiles once the whole source parsed cleanly, so a source
// that fails halfway never leaves half its rows behind (its cached rows from the last good run are used).
function statFor(src) {
  if (!stats[src]) {
    stats[src] = { rowsIn: 0, kept: 0, unique: 0, dropped: {} };
    Object.defineProperty(stats[src], 'tag', { value: TAGS[src] || '' });
    Object.defineProperty(stats[src], 'rows', { value: new Set(), writable: true });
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
    // lic: row text -> the row's extras ("service|class", "" for none), written to the fq/x sidecar
    t = { names: new Map(), lic: new Map(), air: new Set() };
    tiles.set(key, t);
  }
  return t;
}
function validPoint(lat, lon) {
  return Number.isFinite(lat) && Number.isFinite(lon) && Math.abs(lat) <= 90 && Math.abs(lon) <= 180 &&
    !(lat === 0 && lon === 0);
}

// svc and cls (FCC radio service code and station class) go to the fq/x sidecar only, never into the tile row.
function addLic(st, hz, name, kind, mode, lat, lon, radiusKm, call, svc = '', cls = '') {
  st.kept++;
  const r = Math.round((radiusKm || 0) * 10) / 10;
  const row = ['L', hz, name, kind, mode, Math.round(lat * 1e4), Math.round(lon * 1e4), r, call || ''];
  if (svc || cls) row.push(String(svc || '').trim(), String(cls || '').trim());
  st.rows.add(JSON.stringify(row));
}
/** Two rows that differ only in their extras share one tile row: the extras are joined ("FB2,MO"). */
function joinExtra(a, b) {
  if (!a) return b; if (!b || a === b) return a;
  const [as, ac] = a.split('|'), [bs, bc] = b.split('|');
  const j = (x, y) => [...new Set([...(x ? x.split(',') : []), ...(y ? y.split(',') : [])])].sort().join(',');
  return `${j(as, bs)}|${j(ac, bc)}`;
}

function addAir(st, hz, ident, name, type, desc, lat, lon) {
  st.kept++;
  st.rows.add(JSON.stringify(['A', hz, ident, name, type, desc, Math.round(lat * 1e4), Math.round(lon * 1e4)]));
}

// Places a source's staged rows into the tiles.
function commit(st) {
  for (const s of st.rows) {
    const e = JSON.parse(s);
    if (e[0] === 'L') {
      const [, hz, name, kind, mode, la, lo, r, call, svc, cls] = e;
      const t = tileFor(la, lo);
      let idx = t.names.get(name);
      if (idx === undefined) { idx = t.names.size; t.names.set(name, idx); }
      const row = `[${hz},${idx},"${kind}","${mode}",${la},${lo},${r},${JSON.stringify(call)},"${st.tag}"]`;
      // rows cached by an older build have no extras (10th and 11th elements): they read as ""
      const extra = svc || cls ? `${svc || ''}|${cls || ''}` : '';
      if (!t.lic.has(row)) { t.lic.set(row, extra); st.unique++; }
      else if (extra) t.lic.set(row, joinExtra(t.lic.get(row), extra));
    } else {
      const [, hz, ident, name, type, desc, la, lo] = e;
      const t = tileFor(la, lo);
      const row = JSON.stringify([hz, ident, name, type, desc, la, lo]);
      if (!t.air.has(row)) { t.air.add(row); st.unique++; }
    }
  }
}

// Runs one source. On success its rows are saved to <raw>/rows-cache/<src>.ndjson.gz; on any failure
// (download, format change, parse error) last good run's rows are used instead and the build goes on.
async function runSource(src, fn) {
  const st = statFor(src);
  const cacheFile = path.join(args.raw, 'rows-cache', `${src}.ndjson.gz`);
  try {
    await fn(st);
    if (st.rows.size === 0) throw new Error('no rows');
    await fsp.mkdir(path.dirname(cacheFile), { recursive: true });
    const body = [...st.rows].join('\n');
    await fsp.writeFile(cacheFile + '.part', zlib.gzipSync(body));
    await fsp.rename(cacheFile + '.part', cacheFile);
    st.status = 'fresh';
  } catch (e) {
    log(src, `FAILED: ${e.message || e}; using rows from the last good run`);
    st.rows = new Set();
    st.error = String(e.message || e);
    try {
      const text = zlib.gunzipSync(await fsp.readFile(cacheFile)).toString('utf8');
      st.rows = new Set(text.split('\n').filter(Boolean));
      st.status = `cached (${(await fsp.stat(cacheFile)).mtime.toISOString().slice(0, 10)})`;
    } catch {
      st.status = 'missing';
      log(src, 'no cached rows either, source left out');
    }
  }
  commit(st);
  st.rows = new Set();
  return st;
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
    addLic(st, hz, L.name, kind, modeFromBits(bits), lat, lon, radius, L.call, L.svc, f[8]);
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

// ---------- Ofcom Wireless Telegraphy Register (UK) ----------

// Business Radio rows only ("BR Tech Assigned", "BR Area Defined"); the rest of the register is fixed links,
// maritime and satellite. Area Defined licenses carry no coordinates, so they drop out as noPosition.
async function ofcom(file) {
  const st = statFor('ofcom');
  const fs = await import('node:fs');
  let h = null;
  for await (const r of csvRecords(fs.createReadStream(file), 'utf-8')) {
    if (!h) { h = Object.fromEntries(r.map((x, i) => [x.trim(), i])); continue; }
    if (!String(r[h['Product Description']] || '').startsWith('BR')) continue;
    st.rowsIn++;
    if (r[h.Status] !== 'Live' || r[h.Publishable] === 'No') { drop(st, 'notLive'); continue; }
    const hz = Math.round(Number(r[h['Frequency (Hz)']]));
    if (!inRange(hz)) { drop(st, 'outOfRange'); continue; }
    const blank = (v) => !v || v.trim() === '' || v.trim() === '-';
    // The register gives a surname / first name only for licensees who are people.
    if (!blank(r[h['Licencee Surname']]) || !blank(r[h['Licencee First Name']])) { drop(st, 'individual'); continue; }
    const company = r[h['Licencee Company']];
    if (blank(company)) { drop(st, 'noLicensee'); continue; }
    const cleaned = cleanName(company);
    if (looksLikePerson(cleaned)) { drop(st, 'individual'); continue; }
    const name = normName(cleaned);
    const lat = Number(r[h['Latitude(Deg)']]), lon = Number(r[h['Longitude(Deg)']]);
    if (blank(r[h['Latitude(Deg)']]) || !validPoint(lat, lon)) { drop(st, 'noPosition'); continue; }
    const kind = PS_RX.test(name) ? 'ps' : kindFromName(name, false);
    addLic(st, hz, name, kind, modeFromBits(emissionBit(r[h['Emission Code']])), lat, lon, 0,
      String(r[h['Licence Number']] || ''));
  }
  log('ofcom', `${st.rowsIn} rows, ${st.kept} kept, ${st.unique} unique`);
}

// ---------- Anatel (Brazil) ----------

// "Estações Licenciadas" open data: Serviço Limitado Privado (019) and Limitado Especializado (017) are the
// private land mobile services. One row per station and direction; mobile units repeat their base point.
const ANATEL_FILES = ['estacoes_licenciadas/Estacoes_SLP.csv', 'estacoes_licenciadas/Estacoes_SLE.csv'];
const ANATEL_CLASSES = new Set(['FB', 'BR', 'XR', 'ML']);

async function anatel(zipFile) {
  const st = statFor('anatel');
  const num = (v) => Number(String(v || '').replace(/\./g, '').replace(',', '.'));
  const coord = (v) => Number(String(v || '').replace(',', '.'));
  const entries = await zipEntries(zipFile);
  for (const name of ANATEL_FILES) {
    if (!entries.has(name)) throw new Error(`${name} missing from the Anatel zip`);
    let head = null;
    for await (const line of lines(await zipStream(zipFile, name), 'utf-8')) {
      const f = line.split(';');
      if (!head) {
        head = f;
        if (!/Tipo de Identifica/.test(f[0]) || !/Frequ/.test(f[26]) || !/Latitude/.test(f[39])) {
          throw new Error(`unexpected Anatel header in ${name}`);
        }
        continue;
      }
      if (f.length !== head.length) { drop(st, 'badRow'); continue; }
      if (!ANATEL_CLASSES.has(f[14])) continue;
      st.rowsIn++;
      if (f[13] !== 'Ativo') { drop(st, 'inactive'); continue; }
      // CPF = a private person. MEI sole traders are CNPJ but named "<person> <11-digit CPF>".
      const raw = f[2] || '';
      if (f[0] !== 'CNPJ' || /\d{11}\s*$/.test(raw)) { drop(st, 'individual'); continue; }
      const cleaned = cleanName(raw);
      if (!cleaned) { drop(st, 'noLicensee'); continue; }
      if (looksLikePerson(cleaned)) { drop(st, 'individual'); continue; }
      const hz = Math.round(num(f[26]) * 1e6);
      if (!inRange(hz)) { drop(st, 'outOfRange'); continue; }
      const lat = coord(f[39]), lon = coord(f[40]);
      if (!validPoint(lat, lon)) { drop(st, 'noPosition'); continue; }
      const nm = normName(cleaned);
      const kind = PS_RX.test(nm) ? 'ps' : kindFromName(nm, false);
      addLic(st, hz, nm, kind, modeFromBits(emissionBit(f[16])), lat, lon, 0, f[3] || '');
    }
  }
  log('anatel', `${st.rowsIn} rows, ${st.kept} kept, ${st.rows.size} unique`);
}

// ---------- UKE (Poland) ----------

// Monthly "wykaz pozwoleń radiowych ... służba ruchoma lądowa" on dane.gov.pl (dataset 1070). The newest
// file is found through the portal's public API, falling back to the last file name seen.
async function ukeSource() {
  if (args.offline) return { url: '', file: 'uke_wykaz_pozwolen_rrl.zip' };
  try {
    const r = await fetch('https://api.dane.gov.pl/1.4/datasets/1070/resources?sort=-data_date&per_page=5',
      { signal: AbortSignal.timeout(60000) });
    const j = await r.json();
    const hit = j.data.map((d) => d.attributes).find((a) => /wykaz_pozwolen_rrl\.zip$/.test(a.file_url || ''));
    if (hit) return { url: hit.file_url, file: 'uke_wykaz_pozwolen_rrl.zip' };
  } catch (e) {
    log('uke', 'resource lookup failed, using the cached file:', e.message || e);
  }
  return { url: 'https://api.dane.gov.pl/media/resources/20261130/wykaz_pozwolen_rrl.zip', file: 'uke_wykaz_pozwolen_rrl.zip' };
}

function plDms(v) {
  const m = /^(\d+)([NSEW])(\d+)'(\d+(?:[.,]\d+)?)"?$/.exec(String(v || '').trim());
  if (!m) return NaN;
  const d = Number(m[1]) + Number(m[3]) / 60 + Number(m[4].replace(',', '.')) / 3600;
  return m[2] === 'S' || m[2] === 'W' ? -d : d;
}

async function uke(zipFile) {
  const st = statFor('uke');
  const tmp = path.join(args.raw, 'uke-xlsx');
  await fsp.rm(tmp, { recursive: true, force: true });
  await fsp.mkdir(tmp, { recursive: true });
  const entries = [...(await zipEntries(zipFile)).keys()].filter((n) => n.toLowerCase().endsWith('.xlsx'));
  if (!entries.length) throw new Error('no xlsx in the UKE zip');
  const todaySerial = (Date.now() / 86400000) + 25569;
  for (const [i, name] of entries.entries()) {
    const x = path.join(tmp, `${i}.xlsx`);
    const chunks = [];
    for await (const c of await zipStream(zipFile, name)) chunks.push(c);
    await fsp.writeFile(x, Buffer.concat(chunks));
    const rows = await xlsxRows(x);
    const h = rows[0] || [];
    if (h[0] !== 'Nr referencyjny' || !/Operator/.test(h[22] || '') || !/nadawcze/.test(h[18] || '')) {
      throw new Error(`unexpected UKE header in ${name}`);
    }
    for (const r of rows.slice(1)) {
      st.rowsIn++;
      const exp = Number(r[1]);
      if (exp && exp < todaySerial) { drop(st, 'expired'); continue; }
      const cleaned = cleanName(r[22]);
      if (!cleaned) { drop(st, 'noLicensee'); continue; }
      if (!PL_ORG_RX.test(cleaned.toUpperCase()) || PL_PERSON_RX.test(cleaned) || looksLikePerson(cleaned)) { drop(st, 'individualOrUnclear'); continue; }
      const lat = plDms(r[6]), lon = plDms(r[5]);
      if (!validPoint(lat, lon)) { drop(st, 'noPosition'); continue; }
      const type = r[3];
      let radius = 0;
      if (type === 'ML' || type === 'MO' || type === 'MS') {
        radius = Number(String(r[7]).replace(',', '.'));
        if (!(radius > 0)) { drop(st, 'mobileNoRadius'); continue; }
      }
      const nm = normName(cleaned);
      const kind = PS_RX.test(nm) ? 'ps' : kindFromName(nm, false);
      const freqs = new Set([...String(r[18]).split(/[,;]\s*/), ...String(r[19]).split(/[,;]\s*/)]);
      for (const fq of freqs) {
        const hz = Math.round(Number(fq.trim()) * 1e6);
        if (!inRange(hz)) { if (fq.trim()) drop(st, 'outOfRange'); continue; }
        addLic(st, hz, nm, kind, 'other', lat, lon, radius, r[0] || '');
      }
    }
  }
  await fsp.rm(tmp, { recursive: true, force: true });
  log('uke', `${st.rowsIn} rows, ${st.kept} kept, ${st.rows.size} unique`);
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

async function writeTiles(extraCredits = []) {
  await fsp.mkdir(args.out, { recursive: true });
  for (const f of await fsp.readdir(args.out)) {
    if (/^-?\d+_-?\d+\.json$/.test(f) || f === 'index.json') await fsp.unlink(path.join(args.out, f));
  }
  const xDir = path.join(args.out, 'fq', 'x');
  await fsp.rm(xDir, { recursive: true, force: true });
  await fsp.mkdir(xDir, { recursive: true });
  let extras = 0, extraBytes = 0;
  const keys = [...tiles.keys()].sort((a, b) => {
    const [la, lo] = a.split('_').map(Number);
    const [lb, lob] = b.split('_').map(Number);
    return la - lb || lo - lob;
  });
  const sizes = [];
  for (const key of keys) {
    const t = tiles.get(key);
    const names = [...t.names.keys()];
    const lic = [...t.lic.keys()].sort((a, b) => rowFreq(a) - rowFreq(b) || (a < b ? -1 : a > b ? 1 : 0));
    const air = [...t.air].sort((a, b) => rowFreq(a) - rowFreq(b) || (a < b ? -1 : a > b ? 1 : 0));
    const body = `{"v":1,"names":${JSON.stringify(names)},"lic":[${lic.join(',')}],"air":[${air.join(',')}]}`;
    await fsp.writeFile(path.join(args.out, `${key}.json`), body);
    // the fq/x sidecar, in the tile's own row order, only for a tile with extras on any row
    const ex = lic.map((r) => t.lic.get(r) || '');
    if (ex.some(Boolean)) {
      const table = [''], at = new Map([['', 0]]);
      const i = ex.map((e) => { let n = at.get(e); if (n === undefined) { n = table.length; table.push(e); at.set(e, n); } return n; });
      const h = placeHash(lic.map((r) => { const a = JSON.parse(r); return [a[0], a[7]]; }));
      const xb = JSON.stringify({ v: 1, n: lic.length, h, t: table, i });
      await fsp.writeFile(path.join(xDir, `${key}.json`), xb);
      extras++; extraBytes += xb.length;
    }
    const gz = zlib.gzipSync(body, { level: 6 }).length;
    sizes.push({ key, raw: Buffer.byteLength(body), gz, lic: lic.length, air: air.length });
  }
  // A credit line for every source that put rows in this build (fresh or from cache).
  const used = (k) => stats[k] && stats[k].unique > 0;
  const credits = [];
  if (used('fccPriv') || used('fccComm')) credits.push(CREDITS.fcc);
  for (const k of ['ised', 'acma', 'ofcom', 'anatel', 'uke']) if (used(k)) credits.push(CREDITS[k]);
  if (used('air')) credits.push(CREDITS.air);
  // the places' credit lines join the tiles' own, so atlasCredits() shows them on every platform
  for (const c of extraCredits) if (!credits.includes(c)) credits.push(c);
  const index = { v: 1, built: todayIso, tiles: keys, credits };
  await fsp.writeFile(path.join(args.out, 'index.json'), JSON.stringify(index));
  log('fq', `${extras} tile extras sidecars, ${(extraBytes / 1e6).toFixed(1)} MB raw`);
  sizes.extras = extras; sizes.extraBytes = extraBytes;
  return sizes;
}

// ---------- main ----------

async function main() {
  const dl = async (s) => (await fetchCached(s.url, path.join(args.raw, s.file), {
    maxAgeDays: args.refresh ? 0 : args.maxAgeDays, offline: args.offline,
  })).file;

  try {
    await learnGivenNames(await dl(SOURCES.fccPriv), await dl(SOURCES.acma));
  } catch (e) {
    log('given names FAILED, person screen uses organization words only:', e.message || e);
  }

  // Each source fails soft (see runSource), so one dead server never stops the weekly build.
  if (want('fcc')) {
    await runSource('fccPriv', async () => fccZip(await dl(SOURCES.fccPriv), 'fccPriv'));
    await runSource('fccComm', async () => fccZip(await dl(SOURCES.fccComm), 'fccComm'));
  }
  if (want('ised')) await runSource('ised', async () => ised(await dl(SOURCES.ised)));
  if (want('acma')) await runSource('acma', async () => acma(await dl(SOURCES.acma)));
  if (want('ofcom')) await runSource('ofcom', async () => ofcom(await dl(SOURCES.ofcom)));
  if (want('anatel')) await runSource('anatel', async () => anatel(await dl(SOURCES.anatel)));
  if (want('uke')) await runSource('uke', async () => uke(await dl(await ukeSource())));
  if (want('air')) await runSource('air', async () => airports(await dl(SOURCES.airFreq), await dl(SOURCES.airports)));
  for (const [k, v] of Object.entries(stats)) log(k, `${v.status}: ${v.kept} kept, ${v.unique} unique`);

  // FQ places (fails soft: a dead GeoNames or Census server leaves city and ZIP search off this week, nothing else)
  let places = { credits: [], stats: { skipped: true }, written: false };
  if (want('places')) {
    try {
      places = await buildPlaces(args.out, dl, log);
    } catch (e) {
      log('places FAILED, FQ city and ZIP search stay off this week:', e.message || e);
    }
  }
  const sizes = await writeTiles(places.credits);
  const fqIndex = await writeFqIndex(args.out, todayIso, places, sizes.extras, places.credits);
  // FQ's worldwide name index, from the tiles just written (fails soft: FQ then searches around the device only)
  let names = { skipped: true };
  if (want('names')) {
    try {
      names = (await buildNameIndex(args.out, { log })) ?? { written: false };
    } catch (e) {
      log('names FAILED, FQ searches names around the device only this week:', e.message || e);
      names = { failed: String(e.message || e) };
    }
  }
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
    fq: { places: places.stats, nameShards: fqIndex.n.length, zipShards: fqIndex.z.length, extras: sizes.extras, extraBytes: sizes.extraBytes, names },
  };
  summary.peakRssMB = Math.round(process.resourceUsage().maxRSS / 1024);
  await fsp.writeFile(path.join(args.raw, 'last-build-stats.json'), JSON.stringify(summary, null, 2));
  console.log(JSON.stringify(summary, null, 2));
}

main().catch((e) => { console.error(e); process.exit(1); });
