/**
 * Device identification: the maker behind a Bluetooth company ID or service, and the "notable" devices worth calling
 * out (surveillance and ALPR cameras, body cams, drones, attack tools, trackers, intercept gear), from the one shared
 * table assets/devid.txt. That file is generated in the tests repo from the Bluetooth SIG assigned numbers and the
 * IEEE registries, with the notable rules ported from Wardrive Go; its format is described there.
 *
 * matchDevice() takes what a radio heard (a name or SSID, a MAC, a Bluetooth company ID, service UUIDs, the Apple
 * Continuity type) and returns the first rule that fits, in this order: the name rules, the exact MACs, the MAC
 * prefixes (with the emergency-services upgrade of a cellular router), the company ID, the services, the 128-bit
 * services, Apple Find My. Each hit says why (reason) and from what (source).
 *
 * Twin ports: core/DeviceId.kt (Android) and core/DeviceId.swift (Apple), same names, same order.
 */

export type DevCat = 'FORENSIC' | 'SURVEILLANCE' | 'SPYCAM' | 'GUNSHOT' | 'TRAFFIC' | 'BODYCAM' | 'POLICERADAR' | 'LIGHTBAR'
  | 'EMERGENCYVEH' | 'RFTOOL' | 'HACKTOOL' | 'FLIPPER' | 'TRACKER' | 'DRONE' | 'GLASSES' | 'ACTIONCAM' | 'POLICE' | 'MEDICAL'
  | 'RETAIL' | 'MESH' | 'CCTV' | 'FLEET' | 'HOMECAM' | 'HEALTH';

/**
 * Per-category chip label, the noun a device of it is called by, color, priority (higher sorts first), quiet (listed,
 * never bannered) and whether its first-seen alert is on by default. Same values in the Android and Apple ports.
 */
export const DEV_CAT: Record<DevCat, { label: string; noun: string; color: string; priority: number; quiet: boolean; alert: boolean }> = {
  FORENSIC: { label: 'INTERCEPT', noun: 'intercept gear', color: '#d81b60', priority: 100, quiet: false, alert: true },
  SURVEILLANCE: { label: 'SURVEILLANCE', noun: 'camera', color: '#ff3b3b', priority: 96, quiet: false, alert: true },
  SPYCAM: { label: 'SPY CAM', noun: 'camera', color: '#ff2a2a', priority: 94, quiet: false, alert: true },
  GUNSHOT: { label: 'GUNSHOT SENSOR', noun: 'gunshot sensor', color: '#ff5252', priority: 92, quiet: false, alert: true },
  TRAFFIC: { label: 'ALPR CAM', noun: 'ALPR camera', color: '#ffb300', priority: 90, quiet: false, alert: true },
  BODYCAM: { label: 'BODY CAM', noun: 'body cam', color: '#ff6a00', priority: 88, quiet: false, alert: true },
  POLICERADAR: { label: 'POLICE RADAR', noun: 'radar', color: '#2979ff', priority: 86, quiet: false, alert: true },
  LIGHTBAR: { label: 'LIGHTBAR', noun: 'lightbar', color: '#448aff', priority: 84, quiet: false, alert: true },
  EMERGENCYVEH: { label: 'EMERGENCY', noun: 'emergency services router', color: '#5c9dff', priority: 82, quiet: false, alert: true },
  RFTOOL: { label: 'RF TOOL', noun: 'RF tool', color: '#ff4081', priority: 80, quiet: false, alert: true },
  HACKTOOL: { label: 'HACK TOOL', noun: '', color: '#f50057', priority: 78, quiet: false, alert: true },
  FLIPPER: { label: 'FLIPPER', noun: '', color: '#ff7be0', priority: 76, quiet: false, alert: true },
  TRACKER: { label: 'TRACKER', noun: 'tracker', color: '#ffd23b', priority: 74, quiet: false, alert: true },
  DRONE: { label: 'DRONE', noun: 'drone', color: '#16e0ff', priority: 70, quiet: false, alert: true },
  GLASSES: { label: 'SMART GLASSES', noun: 'glasses', color: '#b56bff', priority: 68, quiet: false, alert: true },
  ACTIONCAM: { label: 'ACTION CAM', noun: 'camera', color: '#37e36b', priority: 60, quiet: false, alert: true },
  POLICE: { label: 'TWO-WAY RADIO', noun: 'radio', color: '#90a4ae', priority: 56, quiet: false, alert: true },
  MEDICAL: { label: 'MEDICAL', noun: 'medical device', color: '#2ecc71', priority: 52, quiet: false, alert: true },
  RETAIL: { label: 'RETAIL BEACON', noun: 'beacon', color: '#ffca28', priority: 46, quiet: false, alert: true },
  MESH: { label: 'MESH RADIO', noun: 'mesh radio', color: '#7cffb2', priority: 40, quiet: false, alert: true },
  CCTV: { label: 'CCTV', noun: 'CCTV camera', color: '#d4e157', priority: 34, quiet: false, alert: false },
  FLEET: { label: 'FLEET', noun: 'fleet device', color: '#ff9e80', priority: 30, quiet: false, alert: false },
  HOMECAM: { label: 'HOME CAM', noun: 'home camera', color: '#7c93a6', priority: 20, quiet: true, alert: false },
  HEALTH: { label: 'HEALTH', noun: '', color: '#43a047', priority: 10, quiet: true, alert: false },
};
/** Every category, strongest first. */
export const DEV_CAT_ORDER = (Object.keys(DEV_CAT) as DevCat[]).sort((a, b) => DEV_CAT[b].priority - DEV_CAT[a].priority);

export interface DevHit {
  brand: string; cat: DevCat;
  /** A per-brand device noun that replaces the category's ('' = the category's). */
  kind: string;
  /** What to call it: "Flock camera", "Cradlepoint fire department router", "Flipper Zero". */
  readable: string;
  /** Why it was flagged, readable: "MAC block registered to Flock Safety". */
  reason: string;
  /** What it was flagged from: "IEEE OUI b4:1e:52", "SIG company 0x09C8", "name \"Flock-1A2B\"". */
  source: string;
}

interface Rule { cat: DevCat; brand: string; kind: string; note: string }
interface Prefix extends Rule { registry: string }
interface IdRule extends Rule { service: boolean }
interface NameRule extends Rule { op: string; pat: string; re: RegExp | null; ble: boolean; stop: boolean }

const companies = new Map<number, string>();
const members = new Map<number, string>();
const prefixes = new Map<string, Prefix>();
const exact = new Map<string, Rule>();
const idCompany = new Map<number, IdRule>();
const idService = new Map<number, IdRule>();
const long = new Map<string, Rule & { ble: boolean }>();
const nameRules: NameRule[] = [];
const logitech = new Set<string>();
let loaded = false;

/** Reads devid.txt. Safe to call again (the tables are replaced). */
export function parseDevId(text: string): void {
  companies.clear(); members.clear(); prefixes.clear(); exact.clear(); idCompany.clear(); idService.clear(); long.clear();
  nameRules.length = 0; logitech.clear();
  for (const raw of text.split('\n')) {
    const line = raw.replace(/\r$/, '');
    if (!line || line[0] === '#') continue;
    const f = line.split('\t'), g = (i: number) => f[i] ?? '';
    // a category this build does not know (from a newer table) is skipped rather than shown wrong
    const known = (i: number) => g(i) in DEV_CAT;
    switch (f[0]) {
      case 'C': companies.set(parseInt(g(1), 16), g(2)); break;
      case 'U': members.set(parseInt(g(1), 16), g(2)); break;
      case 'O': if (known(3)) prefixes.set(g(1).toLowerCase(), { registry: g(2), cat: g(3) as DevCat, brand: g(4), kind: g(5), note: g(6) }); break;
      case 'M': if (known(2)) exact.set(g(1).toLowerCase(), { cat: g(2) as DevCat, brand: g(3), kind: g(4), note: g(5) }); break;
      case 'I': {
        if (!known(3)) break;
        const r: IdRule = { service: g(2) === 'service', cat: g(3) as DevCat, brand: g(4), kind: g(5), note: g(6) };
        (r.service ? idService : idCompany).set(parseInt(g(1), 16), r);
        break;
      }
      case 'G': if (known(3)) long.set(g(1).toLowerCase(), { ble: g(2) === 'ble', cat: g(3) as DevCat, brand: g(4), kind: g(5), note: g(6) }); break;
      case 'N': {
        if (g(4) !== '-' && !known(4)) break;
        let re: RegExp | null = null;
        if (g(1) === 're') { try { re = new RegExp(g(2)); } catch { continue; } }
        nameRules.push({ op: g(1), pat: g(2), re, ble: g(3) === 'ble', stop: g(4) === '-', cat: g(4) as DevCat, brand: g(5), kind: g(6), note: g(7) });
        break;
      }
      case 'L': logitech.add(g(1).toLowerCase()); break;
    }
  }
  loaded = true;
}

let loading: Promise<void> | null = null;
/** Fetches assets/devid.txt once. */
export function loadDevId(): Promise<void> {
  loading ??= fetch('assets/devid.txt').then(r => (r.ok ? r.text() : '')).then(t => { if (t) parseDevId(t); }).catch(() => undefined);
  return loading;
}
/** True once the table is in. */
export const devIdReady = (): boolean => loaded;

/** The Bluetooth SIG company identifier's registered name ('' when unknown). */
export const sigCompany = (id: number): string => companies.get(id) ?? '';
/** The Bluetooth SIG member service UUID's registered owner ('' when unknown). */
export const sigService = (uuid: number): string => members.get(uuid) ?? '';

const hex4 = (v: number) => v.toString(16).toUpperCase().padStart(4, '0');
/** "b41e52" -> "b4:1e:52", "70b3d571f" -> "70:b3:d5:71:f". */
const colons = (h: string) => h.replace(/(..)(?=.)/g, '$1:');
/** The 16-bit value of a service UUID: a short "fd5f" / "0xFD5F", or a 128-bit one on the Bluetooth base UUID only. */
export function shortUuid(u: string): number | null {
  const s = u.trim().toLowerCase();
  if (s.endsWith('-0000-1000-8000-00805f9b34fb') && s.length >= 8) { const v = parseInt(s.slice(4, 8), 16); return Number.isNaN(v) ? null : v; }
  if (s.length <= 6) { const t = s.startsWith('0x') ? s.slice(2) : s; if (!/^[0-9a-f]+$/.test(t)) return null; return parseInt(t, 16); }
  return null;
}

function hit(r: Rule, reason: string, source: string, kind = r.kind, cat = r.cat): DevHit {
  return { brand: r.brand, cat, kind, readable: readableOf(r.brand, kind || DEV_CAT[cat].noun), reason, source };
}
/** The brand and the device noun, without saying a word twice: "Flock" + "camera" is "Flock camera", "Hidden camera"
 *  + "camera" stays "Hidden camera", "Evil Crow RF" + "RF tool" is "Evil Crow RF tool". */
export function readableOf(brand: string, noun: string): string {
  if (!noun || brand.toLowerCase().includes(noun.toLowerCase())) return brand;
  const last = brand.split(' ').pop()!.toLowerCase(), words = noun.split(' ');
  return words[0].toLowerCase() === last ? `${brand} ${words.slice(1).join(' ')}`.trim() : `${brand} ${noun}`;
}

const SSID_SPLIT = /[^a-z0-9]+|(?<=[a-z])(?=[0-9])|(?<=[0-9])(?=[a-z])/;
const FIRE_EXACT = new Set(['engine', 'ladder', 'battalion', 'hazmat', 'brush', 'tanker', 'vfd']);
const POLICE_HAS = ['police', 'sheriff', 'trooper', 'patrol', 'marshal', 'statepolice', 'constable'];
const POLICE_EXACT = new Set(['swat', 'deputy', 'dps']);
const EMS_HAS = ['ambulance', 'medic', 'rescue', 'acadian'];
const EMS_EXACT = new Set(['ems', 'emt', 'amr', 'medevac', 'medflight', 'lifeflight', 'falck']);
/**
 * The emergency service a cellular router's SSID names ('fire', 'police', 'EMS'), or null. The SSID is split into
 * alphanumeric tokens (on other characters and on letter/digit boundaries, so "LAPD12" is lapd, 12). fire: a token
 * holding "fire" (not "firewall"), "cdf", "ocfa", "fd" or a 3 to 5 letter token ending in fd, or an engine word;
 * police: "police", "sheriff" and the like, "chp", "pd" or a 3 to 5 letter token ending in pd; EMS: "ambulance",
 * "medic", "rescue" and the like. Fire wins over police over EMS. Only ever asked of a Cradlepoint or Sierra Wireless
 * router.
 */
export function emergencyServiceOf(ssid: string | null | undefined): string | null {
  const s = (ssid ?? '').trim().toLowerCase();
  if (!s) return null;
  const toks = s.split(SSID_SPLIT).filter(Boolean);
  if (!toks.length) return null;
  const agency = (t: string, suf: string) => t === suf || (t.length >= 3 && t.length <= 5 && t.endsWith(suf) && /^[a-z]+$/.test(t));
  if (toks.some(t => (t.includes('fire') && !t.includes('firewall')) || t === 'cdf' || t === 'ocfa' || agency(t, 'fd') || FIRE_EXACT.has(t))) return 'fire';
  if (toks.some(t => POLICE_HAS.some(w => t.includes(w)) || t === 'chp' || agency(t, 'pd') || POLICE_EXACT.has(t))) return 'police';
  if (toks.some(t => EMS_HAS.some(w => t.includes(w)) || EMS_EXACT.has(t))) return 'EMS';
  return null;
}

/** A device carrying one of Flock Raven's custom services that is plainly something else: a Logitech MAC block or a
 *  Mevo name (Logitech's Mevo cameras use one). A real Raven is neither. */
export function isRavenImposter(name: string | null | undefined, mac: string | null | undefined): boolean {
  if ((name ?? '').toLowerCase().includes('mevo')) return true;
  const h = (mac ?? '').replace(/[^0-9a-fA-F]/g, '').toLowerCase();
  return h.length >= 6 && logitech.has(h.slice(0, 6));
}
const RAVEN = 'Flock Raven';

function nameMatches(r: NameRule, l: string): boolean {
  switch (r.op) {
    case 're': return !!r.re && r.re.test(l);
    case 'eq': return l === r.pat;
    case 'pre': return l.startsWith(r.pat);
    case 'has': return l.includes(r.pat);
    default: return false;
  }
}

/**
 * The notable identity of a device, or null. name: its advertised name or SSID; mac: its address (ignored when
 * locally administered); companyId: the Bluetooth manufacturer-data company ID; uuids: its service UUIDs ("fd5f",
 * "0xFD5F" or 128-bit); appleType: the first Apple Continuity type byte; ble: heard over Bluetooth (some name rules and
 * the Meshtastic service count only there). First match wins, in Wardrive Go's order.
 */
export function matchDevice(name: string | null | undefined, mac: string | null | undefined, companyId: number | null | undefined,
  uuids: readonly string[] = [], appleType: number | null = null, ble = false): DevHit | null {
  const shown = (name ?? '').trim();
  const l = shown.toLowerCase();
  if (l) {
    for (const r of nameRules) {
      if (r.ble && !ble) continue;
      if (!nameMatches(r, l)) continue;
      if (r.stop) return null;
      return hit(r, r.note, `name "${shown}"`);
    }
  }
  const h = (mac ?? '').replace(/[^0-9a-fA-F]/g, '').toLowerCase();
  if (h.length === 12 && !(parseInt(h.slice(0, 2), 16) & 2)) {
    const ex = exact.get(h);
    if (ex) return hit(ex, ex.note, `MAC ${colons(h)}`);
    for (const n of [6, 7, 9]) {
      const p = prefixes.get(h.slice(0, n));
      if (!p) continue;
      const src = `IEEE ${p.registry === 'MA-L' ? 'OUI' : p.registry} ${colons(h.slice(0, n))}`;
      // a cellular router whose SSID names an emergency service is that service's router; a plain Cradlepoint is
      // everywhere and says nothing about who runs it, so it is not notable (and no other rule applies to it)
      if (p.cat === 'FLEET' && p.kind === 'cellular router') {
        const svc = emergencyServiceOf(name);
        if (svc) return hit(p, `${p.brand} router whose network name says ${svc === 'fire' ? 'fire department' : svc}`, `${src} + name "${shown}"`,
          `${svc === 'fire' ? 'fire department' : svc} router`, 'EMERGENCYVEH');
        if (p.brand === 'Cradlepoint') return null;
      }
      return hit(p, `MAC block registered to ${p.note}`, src);
    }
  }
  if (companyId !== null && companyId !== undefined && companyId >= 0) {
    const r = idCompany.get(companyId);
    if (r && !(r.brand === RAVEN && isRavenImposter(name, mac))) return hit(r, `Bluetooth ${r.note}`, `SIG company 0x${hex4(companyId)}`);
  }
  for (const u of uuids) {
    const v = shortUuid(u);
    if (v === null) continue;
    const r = idService.get(v);
    if (!r || (r.brand === RAVEN && isRavenImposter(name, mac))) continue;
    const sig = (v >= 0x1800 && v <= 0x18FF) || v >= 0xFC00;
    return hit(r, `Bluetooth ${r.note}`, `${sig ? 'SIG service' : 'service'} 0x${hex4(v)}`);
  }
  for (const u of uuids) {
    const r = long.get(u.trim().toLowerCase());
    if (r && (ble || !r.ble)) return hit(r, r.note, `service ${u.trim().toLowerCase()}`);
  }
  if (appleType === 0x12) return hit({ cat: 'TRACKER', brand: 'Apple Find My', kind: '', note: '' }, 'Apple Find My beacon away from its owner', 'Apple type 0x12');
  return null;
}
