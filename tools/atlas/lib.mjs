// Shared helpers for the Agency Atlas build: downloads, a small streaming zip reader,
// line and CSV streaming, emission parsing, name cleanup and kind tagging.
import fs from 'node:fs';
import fsp from 'node:fs/promises';
import path from 'node:path';
import zlib from 'node:zlib';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';

// ---------- downloads ----------

// Download url to file unless a cached copy younger than maxAgeDays exists.
export async function fetchCached(url, file, { maxAgeDays = 6, offline = false } = {}) {
  try {
    const st = await fsp.stat(file);
    const ageDays = (Date.now() - st.mtimeMs) / 86400000;
    if (offline || ageDays < maxAgeDays) return { file, cached: true, bytes: st.size };
  } catch { /* not cached */ }
  if (offline) throw new Error(`offline and missing: ${file}`);
  await fsp.mkdir(path.dirname(file), { recursive: true });
  const part = file + '.part';
  try {
    const res = await fetch(url, { headers: { 'user-agent': 'Mozilla/5.0 (atlas-build)' }, signal: AbortSignal.timeout(45 * 60 * 1000) });
    if (!res.ok) throw new Error(`HTTP ${res.status} for ${url}`);
    await pipeline(Readable.fromWeb(res.body), fs.createWriteStream(part));
    await fsp.rename(part, file);
  } catch (e) {
    await fsp.rm(part, { force: true });
    // A failed refresh keeps using an older download when there is one.
    try { const old = await fsp.stat(file); return { file, cached: true, stale: true, bytes: old.size }; } catch { throw e; }
  }
  const st = await fsp.stat(file);
  return { file, cached: false, bytes: st.size };
}

// ---------- xlsx (first sheet only, enough for plain data exports) ----------

const XML_ENT = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'" };
const unxml = (t) => t.replace(/&(#x?[0-9a-fA-F]+|amp|lt|gt|quot|apos);/g, (m, e) =>
  e[0] === '#' ? String.fromCodePoint(e[1] === 'x' ? parseInt(e.slice(2), 16) : Number(e.slice(1))) : XML_ENT[e]);

async function zipText(file, name) {
  const chunks = [];
  for await (const c of await zipStream(file, name)) chunks.push(c);
  return Buffer.concat(chunks).toString('utf8');
}

// Rows of the first worksheet as arrays of strings (cells placed by their column letters).
export async function xlsxRows(file) {
  const entries = await zipEntries(file);
  const shared = [];
  if (entries.has('xl/sharedStrings.xml')) {
    const sst = await zipText(file, 'xl/sharedStrings.xml');
    for (const m of sst.matchAll(/<si>([\s\S]*?)<\/si>/g)) {
      shared.push(unxml([...m[1].matchAll(/<t[^>]*>([\s\S]*?)<\/t>/g)].map((x) => x[1]).join('')));
    }
  }
  const sheetName = [...entries.keys()].filter((n) => /^xl\/worksheets\/sheet\d+\.xml$/.test(n)).sort()[0];
  const xml = await zipText(file, sheetName);
  const rows = [];
  const colIdx = (ref) => { let n = 0; for (const ch of ref.replace(/\d+/g, '')) n = n * 26 + ch.charCodeAt(0) - 64; return n - 1; };
  for (const rm of xml.matchAll(/<row[^>]*>([\s\S]*?)<\/row>/g)) {
    const row = [];
    for (const cm of rm[1].matchAll(/<c ([^>]*?)(?:\/>|>([\s\S]*?)<\/c>)/g)) {
      const attrs = cm[1];
      const ref = /r="([A-Z]+\d+)"/.exec(attrs);
      const type = /t="([^"]+)"/.exec(attrs)?.[1];
      const inner = cm[2] || '';
      let v = /<v>([\s\S]*?)<\/v>/.exec(inner)?.[1] ?? '';
      if (type === 's') v = shared[Number(v)] ?? '';
      else if (type === 'inlineStr') v = [...inner.matchAll(/<t[^>]*>([\s\S]*?)<\/t>/g)].map((x) => x[1]).join('');
      v = unxml(v);
      row[ref ? colIdx(ref[1]) : row.length] = v;
    }
    rows.push(Array.from(row, (x) => x ?? ''));
  }
  return rows;
}

// ---------- zip reader (central directory + streaming inflate, zip64 aware) ----------

export async function zipEntries(file) {
  const fh = await fsp.open(file, 'r');
  try {
    const { size } = await fh.stat();
    const tailLen = Math.min(size, 65557 + 20);
    const tail = Buffer.alloc(tailLen);
    await fh.read(tail, 0, tailLen, size - tailLen);
    let eocd = -1;
    for (let i = tailLen - 22; i >= 0; i--) {
      if (tail.readUInt32LE(i) === 0x06054b50) { eocd = i; break; }
    }
    if (eocd < 0) throw new Error(`not a zip: ${file}`);
    let count = tail.readUInt16LE(eocd + 10);
    let cdSize = tail.readUInt32LE(eocd + 12);
    let cdOff = tail.readUInt32LE(eocd + 16);
    if (cdOff === 0xffffffff || count === 0xffff) {
      const loc = eocd - 20;
      if (loc >= 0 && tail.readUInt32LE(loc) === 0x07064b50) {
        const z64Off = Number(tail.readBigUInt64LE(loc + 8));
        const z = Buffer.alloc(56);
        await fh.read(z, 0, 56, z64Off);
        count = Number(z.readBigUInt64LE(32));
        cdSize = Number(z.readBigUInt64LE(40));
        cdOff = Number(z.readBigUInt64LE(48));
      }
    }
    const cd = Buffer.alloc(cdSize);
    await fh.read(cd, 0, cdSize, cdOff);
    const out = new Map();
    let p = 0;
    for (let n = 0; n < count && p < cd.length; n++) {
      if (cd.readUInt32LE(p) !== 0x02014b50) break;
      const method = cd.readUInt16LE(p + 10);
      let comp = cd.readUInt32LE(p + 20);
      let uncomp = cd.readUInt32LE(p + 24);
      const nameLen = cd.readUInt16LE(p + 28);
      const extraLen = cd.readUInt16LE(p + 30);
      const commLen = cd.readUInt16LE(p + 32);
      let local = cd.readUInt32LE(p + 42);
      const name = cd.toString('utf8', p + 46, p + 46 + nameLen);
      let e = p + 46 + nameLen;
      const eEnd = e + extraLen;
      while (e + 4 <= eEnd) {
        const id = cd.readUInt16LE(e), len = cd.readUInt16LE(e + 2);
        if (id === 0x0001) {
          let q = e + 4;
          if (uncomp === 0xffffffff) { uncomp = Number(cd.readBigUInt64LE(q)); q += 8; }
          if (comp === 0xffffffff) { comp = Number(cd.readBigUInt64LE(q)); q += 8; }
          if (local === 0xffffffff) { local = Number(cd.readBigUInt64LE(q)); q += 8; }
        }
        e += 4 + len;
      }
      out.set(name, { name, method, comp, uncomp, local });
      p = eEnd + commLen;
    }
    return out;
  } finally {
    await fh.close();
  }
}

// Returns a readable stream of the uncompressed bytes of one zip entry.
export async function zipStream(file, entryName) {
  const entries = await zipEntries(file);
  const ent = entries.get(entryName);
  if (!ent) throw new Error(`${entryName} not in ${file}`);
  const fh = await fsp.open(file, 'r');
  const lh = Buffer.alloc(30);
  await fh.read(lh, 0, 30, ent.local);
  await fh.close();
  if (lh.readUInt32LE(0) !== 0x04034b50) throw new Error(`bad local header for ${entryName}`);
  const start = ent.local + 30 + lh.readUInt16LE(26) + lh.readUInt16LE(28);
  if (ent.comp === 0) return Readable.from([]);
  const raw = fs.createReadStream(file, { start, end: start + ent.comp - 1, highWaterMark: 1 << 20 });
  if (ent.method === 0) return raw;
  if (ent.method !== 8) throw new Error(`unsupported zip method ${ent.method}`);
  const inf = zlib.createInflateRaw({ chunkSize: 1 << 20 });
  raw.on('error', (err) => inf.destroy(err));
  return raw.pipe(inf);
}

// ---------- line and CSV streaming ----------

export async function* lines(stream, encoding = 'utf-8') {
  const dec = new TextDecoder(encoding);
  let buf = '';
  let first = true;
  for await (const chunk of stream) {
    buf += dec.decode(chunk, { stream: true });
    if (first) { if (buf.charCodeAt(0) === 0xfeff) buf = buf.slice(1); first = false; }
    let i;
    let start = 0;
    while ((i = buf.indexOf('\n', start)) >= 0) {
      let line = buf.slice(start, i);
      if (line.endsWith('\r')) line = line.slice(0, -1);
      yield line;
      start = i + 1;
    }
    buf = buf.slice(start);
  }
  buf += dec.decode();
  if (buf.length) yield buf.endsWith('\r') ? buf.slice(0, -1) : buf;
}

// Parses one CSV record (RFC 4180 style quotes).
export function parseCsv(line) {
  const out = [];
  let i = 0;
  const n = line.length;
  while (i <= n) {
    if (line[i] === '"') {
      let v = '';
      i++;
      for (;;) {
        const q = line.indexOf('"', i);
        if (q < 0) { v += line.slice(i); i = n; break; }
        v += line.slice(i, q);
        if (line[q + 1] === '"') { v += '"'; i = q + 2; } else { i = q + 1; break; }
      }
      out.push(v);
      const c = line.indexOf(',', i);
      if (c < 0) break;
      i = c + 1;
    } else {
      const c = line.indexOf(',', i);
      if (c < 0) { out.push(line.slice(i)); break; }
      out.push(line.slice(i, c));
      i = c + 1;
    }
  }
  return out;
}

// True when a record ends inside a quoted field. Quotes only open a field at its start, so a stray
// inch mark in an unquoted field (5" PIPE) does not count.
function endsInQuote(rec) {
  let inQ = false;
  let fieldStart = true;
  for (let i = 0; i < rec.length; i++) {
    const c = rec.charCodeAt(i);
    if (inQ) {
      if (c === 34) {
        if (rec.charCodeAt(i + 1) === 34) i++;
        else inQ = false;
      }
    } else if (c === 44) {
      fieldStart = true;
      continue;
    } else if (c === 34 && fieldStart) {
      inQ = true;
    }
    fieldStart = false;
  }
  return inQ;
}

// Yields parsed CSV records, joining physical lines while a quoted field is still open
// (capped so one malformed row cannot swallow the rest of the file).
export async function* csvRecords(stream, encoding = 'utf-8') {
  let pending = null;
  let joined = 0;
  for await (const line of lines(stream, encoding)) {
    const rec = pending === null ? line : pending + '\n' + line;
    if (joined < 20 && endsInQuote(rec)) { pending = rec; joined++; continue; }
    pending = null;
    joined = 0;
    yield parseCsv(rec);
  }
  if (pending !== null) yield parseCsv(pending);
}

// ---------- emission designator -> mode ----------

export const MODE_BITS = { P25: 1, DMR: 2, NXDN: 4, TETRA: 8, analog: 16, other: 32 };
const MODE_ORDER = ['P25', 'DMR', 'NXDN', 'TETRA', 'analog', 'other'];

export function emissionBit(designator) {
  const d = String(designator || '').toUpperCase().replace(/\s+/g, '');
  if (d.length < 7) return d.length ? MODE_BITS.other : 0;
  const bw = d.slice(0, 4);
  const cls = d.slice(4, 7);
  if (bw === '8K10' && (cls === 'F1E' || cls === 'F1D' || cls === 'F1W')) return MODE_BITS.P25;
  if (bw === '9K80' && cls === 'D7W') return MODE_BITS.P25;
  if (bw === '7K60' && (cls === 'FXE' || cls === 'FXD')) return MODE_BITS.DMR;
  if (bw === '4K00' && (cls === 'F1E' || cls === 'F1D' || cls === 'F7W')) return MODE_BITS.NXDN;
  if (bw === '25K0' && cls === 'D7W') return MODE_BITS.TETRA;
  if (cls === 'F3E' || cls === 'G3E' || cls === 'A3E') return MODE_BITS.analog;
  return MODE_BITS.other;
}

// Licensees file every mode a radio could use. Pick one: digital first, then analog.
export function modeFromBits(bits) {
  for (const m of MODE_ORDER) if (bits & MODE_BITS[m]) return m;
  return 'other';
}

// ---------- names ----------

// Whole-word match that also works next to accented letters (\b is ASCII only).
const W = (alts) => new RegExp(String.raw`(?<![\p{L}\p{N}])(?:${alts})(?![\p{L}\p{N}])`, 'u');

const INVERT_RX = /^(.*?),\s*(CITY AND COUNTY|CITY & COUNTY|CONSOLIDATED CITY|CITY|COUNTY|STATE|TOWN|TOWNSHIP|VILLAGE|BOROUGH|PARISH|COMMONWEALTH|DISTRICT|MUNICIPALITY|TERRITORY|PROVINCE|REGION|PUEBLO|NATION|TRIBE) OF((?:\s*\(.*\)|\s*[-,].*)?)$/;

// Removes contact person tails and keeps the business half of "X DBA Y" / "X o/a Y".
export function cleanName(raw) {
  let s = String(raw || '').replace(/\s+/g, ' ').trim();
  s = s.replace(/[,;]?\s*\b(ATTN|ATTENTION)\b\s*:?.*$/i, '');
  s = s.replace(/[,;]?\s*\bc\/o\b.*$/i, '');
  const dba = s.match(/^(.*?)\s+\b(DBA|D\/B\/A|O\/A|AKA)\b\.?\s+(.+)$/i);
  if (dba) s = dba[3];
  return s.replace(/[\s,;:-]+$/, '').trim();
}

export function normName(raw) {
  let s = cleanName(raw).toUpperCase().replace(/\s+/g, ' ').trim();
  const m = s.match(INVERT_RX);
  if (m) s = `${m[2]} OF ${m[1].trim()}${m[3] || ''}`;
  return s;
}

const ORG_RX = W(String.raw`LTDA|EIRELI|ME|EPP|S/A|SA|SP|SP[OÓ][LŁ]KA|S[AÃ]O|LTD|LIMITED|INC|INCORPORATED|CORP|CORPORATION|CO|COMPANY|LLC|L L C|LLP|LP|PLC|ULC|PTY|PL|NL|GMBH|LT[EÉ]E|ENR|SENC|FARMS?|RANCH(ES)?|DAIRY|ORCHARDS?|CITY|TOWN|TOWNSHIP|VILLAGE|COUNTY|SHIRE|BOROUGH|PARISH|MUNICIPAL(ITY)?|MUNICIPALIT[EÉ]|VILLE|R ?M|DISTRICT|REGION(AL)?|PROVINCE|PROVINCIAL|STATE|GOVERNMENT|GOUVERNEMENT|MINISTRY|MINIST[EÈ]RE|DEPARTMENT|DEPT|POLICE|SHERIFF|FIRE|AMBULANCE|RESCUE|EMERGENCY|HOSPITAL|HEALTH|MEDICAL|CLINIC|UNIVERSITY|COLLEGE|SCHOOLS?|ACADEMY|BOARD|SOCIETY|ASSOCIATION|ASSN|CLUB|CHURCH|PARISH|DIOCESE|BAND|NATIONS?|TRIBE|TRIBAL|SERVICES?|SYSTEMS?|SOLUTIONS|GROUP|ENTERPRISES?|HOLDINGS?|INDUSTRIES|INDUSTRIAL|CONSTRUCTION|CONTRACTING|CONTRACTORS?|EXCAVATING|LOGGING|TRUCKING|TRANSPORT|TRANSIT|HYDRO|ENERGY|POWER|ELECTRIC|GAS|OIL|PETROLEUM|MINES?|MINING|RAILWAY|RAILROAD|AIRPORT|AVIATION|AIR|AUTHORITY|COMMISSION|AGENCY|CENTRE|CENTER|GESTION|SOCI[EÉ]T[EÉ]|COOP|CO-OP|COOPERATIVE|CO-OPERATIVE|TRUST|FOUNDATION|PARTNERSHIP|PARTNERS|BROTHERS|BROS|SONS|AND SON|& SON|MOTORS|AUTO|GARAGE|STORES?|MARKET|HOTEL|RESORT|CASINO|RADIO|COMMUNICATIONS?|TELECOM|WIRELESS|NETWORKS?|PRODUCTIONS|STUDIOS?|THEATRE|THEATER|CHURCH|CONSERVATION|PARKS?|LAKE|ISLAND|PORT|HARBOU?R|MARINE|SECURITY|PATROL|TOWING|TAXI|CAB|BUS|LINES|EXPRESS|LOGISTICS|SUPPLY|EQUIPMENT|RENTALS?|CONCRETE|GRAVEL|LUMBER|MILLS?|ELEVATOR|GRAIN|FEEDLOT|FEEDS|SEEDS|NURSERY|LANDSCAPING|CONSULTING|ENGINEERING|TECHNOLOGIES|TECHNOLOGY|LABS?|LABORATORIES|INSTITUTE|MUSEUM|ZOO|STADIUM|ARENA|SPEEDWAY|RACEWAY|GOLF|SKI|MALL|PLAZA|TOWER|TOWERS|PROPERTIES|PROPERTY|REALTY|DEVELOPMENT|MANAGEMENT|INVESTMENTS?|CAPITAL|BANK|INSURANCE|PIPELINE|WATER|SEWER|UTILIT(Y|IES)|TRANSPORTATION|RAIL|RAILWAYS|METRO|AREA|UNITED STATES|USA|AMERICA|CANADA|CANADIAN|AUSTRALIA|AUSTRALIAN|QU[EÉ]BEC|ONTARIO|ALBERTA|NATIONAL|INTERNATIONAL|AMERICAN|WESTERN|EASTERN|NORTHERN|SOUTHERN|CENTRAL|PACIFIC|ATLANTIC|EMS|SAR|VFD`);
const ORG_EXTRA_RX = W(String.raw`MRC|CISSS|CIUSSS|CHU|CLSC|R[EÉ]GIE|INCENDIE|MUNICIPALIT[EÉ]S?|GROUPE|A[EÉ]ROPORTS?|ADMINISTRATION|PORTUAIRE|ACCOUNTS|PAYABLE|TELECOMMUNICATIONS|POTASH|STEEL|PULP|PAPER|RESERVE|POLYTECHNIC|HEALTHCARE|COMPLIANCE|TOURISM|HERITAGE|CULTURE|ROAD|BRIDGE|WATERS|TOWNSITE|SAFETY|SPORTS|ENTERTAINMENT|LIMIT[EÉ]E|SETTLEMENT|CONSULTANTS|COMMUNITY|COLONY|FREIGHTWAYS|ENTERPRIZES|PACKAGING|BLENDING|CHALET|ENDEAVORS|HILTON|DE|DU|DES|LA|LE|LES|ET|OF|THE|AND|FOR`);
const PERSON_TOKEN_RX = /^[A-ZÀ-ÖØ-Þ][A-ZÀ-ÖØ-Þ'.-]*$/u;
const INITIAL_RX = /^[A-Z]\.?$/;
const ABBREV_RX = /^([A-Z]\.){2,}$/;

// Given names, learned from the FCC data itself (individual licensees carry a first-name field).
let GIVEN = new Set();
export function setGivenNames(set) {
  GIVEN = set;
}

// True when a licensee name looks like a natural person: two to five name-like words, no
// organization word, and a known given name first ("JOHN A SMITH", "LYLE & LYNN WILSON") or after a
// comma ("SMITH, JOHN"). A privacy backstop where the source has no reliable person flag.
export function looksLikePerson(name) {
  const up = String(name || '').toUpperCase().replace(/\s+/g, ' ').trim();
  if (!up || /\d/.test(up)) return false;
  if (ORG_RX.test(up) || ORG_EXTRA_RX.test(up)) return false;
  const comma = up.indexOf(',');
  const s = up.replace(/[(),&/]/g, ' ').replace(/\s+/g, ' ').trim();
  const toks = s.split(' ').filter(Boolean);
  if (toks.length < 2 || toks.length > 5) return false;
  if (!toks.every((t) => PERSON_TOKEN_RX.test(t))) return false;
  if (toks.some((t) => ABBREV_RX.test(t))) return false;
  const firstReal = (arr) => arr.find((t) => !INITIAL_RX.test(t));
  const given = (t) => !!t && GIVEN.has(t.replace(/\.$/, ''));
  if (given(firstReal(toks))) return true;
  if (comma > 0) {
    const after = up.slice(comma + 1).trim().split(/[\s&]+/).filter(Boolean);
    if (given(firstReal(after))) return true;
  }
  return false;
}

// Polish licensees carry no person flag and sole traders trade under their own name, so a Polish name is
// kept only when it shows a company form or a public body. Sole traders ("prowadzący działalność") and civil
// partnerships ("s.c.", which list the partners) are dropped even then.
export const PL_PERSON_RX = /PROWADZ[AĄ]C|(?<![\p{L}\p{N}])S\.\s?C\.?(?![\p{L}\p{N}])/iu;
export const PL_ORG_RX = W(String.raw`SP\. ?Z O\. ?O\.?|SP\. ?K\.?|WOJEWOD\p{L}*|MINISTER\p{L}*|PARK\p{L}* NARODOW\p{L}*|NARODOW\p{L}*|TOWARZYSTW\p{L}*|MUZEUM|O[SŚ]RODEK|ZESP[OÓ][LŁ]|PUBLICZN\p{L}*|SAMODZIELN\p{L}*|RAIL|BANK|SP Z O\.?O\.?|SP[OÓ][LŁ]K\p{L}*|S\.A\.?|SA|SP[OÓ][LŁ]DZIELNI\p{L}*|FUNDACJ\p{L}*|STOWARZYSZENI\p{L}*|URZ[AĄ]D\p{L}*|GMIN\p{L}*|MIAST\p{L}*|POWIAT\p{L}*|STAROSTW\p{L}*|WOJEW[OÓ]DZTW\p{L}*|KOMEND\p{L}*|POLICJ\p{L}*|STRA[ZŻ]\p{L}*|POGOTOWI\p{L}*|SZPITAL\p{L}*|PRZEDSI[EĘ]BIORSTW\p{L}*|ZAK[LŁ]AD\p{L}*|INSTYTUT\p{L}*|UNIWERSYTET\p{L}*|POLITECHNIK\p{L}*|AKADEMI\p{L}*|PA[NŃ]STWOW\p{L}*|MINISTERSTW\p{L}*|AGENCJ\p{L}*|NADLE[SŚ]NICTW\p{L}*|PORT\p{L}*|LOTNISK\p{L}*|KOPALNI\p{L}*|ELEKTROWNI\p{L}*|PKP|PGE|TAURON|ENEA|ENERGA|ORLEN|WOJSKOW\p{L}*|JEDNOSTK\p{L}*|ZARZ[AĄ]D\p{L}*|DYREKCJ\p{L}*|CENTRUM|RATOWNICTW\p{L}*|PARAFI\p{L}*|SKARB|S\.K\.A\.?|SP\.K\.?|SP\.J\.?|SP\. J\.?|GMBH|LTD|INC|S\.R\.O\.?|KOLEJ\p{L}*|MPK|MPWIK|WODOCI[AĄ]G\p{L}*|SZKO[LŁ]\p{L}*|UCZELNI\p{L}*|KO[SŚ]CI\p{L}*|LASY`);

// ---------- kind tagging ----------

export const PS_RX = W(String.raw`POL[IÍ]CIA|BOMBEIROS|CORPO DE BOMBEIROS|SAMU|DEFESA CIVIL|GUARDA MUNICIPAL|GUARDA CIVIL|SEGURAN[CÇ]A P[UÚ]BLICA|POLICJA|STRA[ZŻ] PO[ZŻ]ARNA|PA[NŃ]STWOWA STRA[ZŻ]|OCHOTNICZA STRA[ZŻ]|STRA[ZŻ] MIEJSKA|STRA[ZŻ] GMINNA|STRA[ZŻ] GRANICZNA|POGOTOWIE RATUNKOWE|RATOWNICTW\p{L}*|RATOWNICZ\p{L}*|WOPR|GOPR|TOPR|KOMENDA|POLICE|SHERIFF'?S?|FIRE|FIREFIGHTERS?|AMBULANCE|PARAMEDICS?|EMS|EMERGENCY|RESCUE|911|E911|RCMP|GENDARMERIE|POMPIERS?|INCENDIE|S[EÉ]CURIT[EÉ] PUBLIQUE|PUBLIC SAFETY|CORONER|CORRECTIONS?|CORRECTIONAL|STATE EMERGENCY SERVICE|RURAL FIRE|COUNTRY FIRE|HIGHWAY PATROL|STATE PATROL|MARSHAL`);
export const AIR_RX = W(String.raw`AEROPORTOS?|INFRAERO|AVIA[CÇ][AÃ]O|LOTNISK\p{L}*|PORT LOTNICZY|AIRPORTS?|AIRLINES?|AIR LINES|AIRWAYS|AVIATION|A[EÉ]ROPORTS?|AIRFIELD|HELICOPTERS?`);
export const TRANS_RX = W(String.raw`TRANSPORTES?|FERROVI\p{L}*|RODOVI\p{L}*|METR[OÔ]|[OÔ]NIBUS|PKP|KOLEJ\p{L}*|TRAMWAJ\p{L}*|KOMUNIKACJ\p{L}*|KOMUNIKACY\p{L}*|MPK|AUTOBUS\p{L}*|RAIL|RAILS|RAILWAY|RAILWAYS|RAILROAD|RAILCORP|TRANSIT|TRANSPORTATION|TRANSPORT|METROLINK|METROLINX|AMTRAK|BNSF|UNION PACIFIC|CSX|NORFOLK SOUTHERN|CANADIAN NATIONAL|CANADIAN PACIFIC|CPKC|VIA RAIL|BUS|BUSES|COACH|COACHES|TRUCKING|TRUCK LINES|FREIGHT|PORT AUTHORITY|HARBOU?R|SEAWAY|TOLLWAY|TURNPIKE|TOLL|HIGHWAYS?|ROADS|DEPARTMENT OF TRANSPORTATION|TRAMS?|FERRY|FERRIES`);
export const UTIL_RX = W(String.raw`ENERGIA|EL[EÉ]TRICA|ELETRICIDADE|SANEAMENTO|[AÁ]GUA|ESGOTO|ENERGETYK\p{L}*|ELEKTROWNI\p{L}*|WODOCI[AĄ]G\p{L}*|CIEP[LŁ]OWNI\p{L}*|GAZOWNI\p{L}*|TAURON|ENEA|ENERGA|PGE|ELECTRIC|ELECTRICAL COOPERATIVE|ELECTRICITY|POWER|ENERGY|HYDRO|HYDRO-QU[EÉ]BEC|GAS|NATURAL GAS|WATER|WATERWORKS|SEWER|SEWERAGE|WASTEWATER|SANITATION|SANITARY|IRRIGATION|UTILIT(Y|IES)|EDISON|PIPELINE|PIPE LINE|NUCLEAR|GENERATING|TRANSMISSION|DISTRIBUTION|[EÉ]NERGIE|[EÉ]LECTRIQUE|TELEPHONE|TELECOM`);
export const GOV_RX = W(String.raw`PREFEITURA|MUNIC[IÍ]PIO DE|ESTADO D[OEA]|GOVERNO|SECRETARIA|MINIST[EÉ]RIO|C[AÂ]MARA MUNICIPAL|GMINA|URZ[AĄ]D|MIASTO|POWIAT|STAROSTWO|WOJEW[OÓ]DZTWO|MINISTERSTWO|SKARB PA[NŃ]STWA|NADLE[SŚ]NICTWO|LASY PA[NŃ]STWOWE|CITY OF|CITY COUNCIL|CITY AND COUNTY|COUNTY|STATE OF|TOWN OF|TOWNSHIP|VILLAGE OF|BOROUGH|PARISH|MUNICIPAL|MUNICIPALITY|MUNICIPALIT[EÉ]|VILLE|COMMONWEALTH|GOVERNMENT|GOUVERNEMENT|DEPARTMENT|DEPT|MINISTRY|MINIST[EÈ]RE|PROVINCE|PROVINCIAL|FEDERAL|COUNCIL|SHIRE|SCHOOL DISTRICT|SCHOOL BOARD|UNIFIED SCHOOL|HIS MAJESTY|HER MAJESTY|THE CROWN|REGIONAL DISTRICT|REGION OF|REGIONAL MUNICIPALITY|R ?M OF|UNITED STATES|U S DEPT|TERRITORY OF|NATION|TRIBE|TRIBAL|PUEBLO|AUTHORITY`);

// Company suffixes: a name like "STAR CITY PTY LTD" is a business even though it says CITY.
const CORP_RX = W(String.raw`INC|INCORPORATED|LLC|L L C|LLP|LTD|LIMITED|PTY|CORP|CORPORATION|CO|COMPANY|PLC|ULC|LT[EÉ]E`);

// Kind for a name once public safety has been decided by the caller.
export function kindFromName(name, isGov) {
  if (AIR_RX.test(name)) return 'air';
  if (TRANS_RX.test(name)) return 'trans';
  if (UTIL_RX.test(name)) return 'util';
  if (isGov || (GOV_RX.test(name) && !CORP_RX.test(name))) return 'gov';
  return 'biz';
}

export function inRange(hz) {
  return hz >= 25e6 && hz <= 1e9;
}
