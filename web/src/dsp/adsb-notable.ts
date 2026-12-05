/**
 * Notable aircraft: flag "notable" traffic straight from the ADS-B fields we already decode (the
 * ICAO24 address, the callsign and the squawk) plus, for law enforcement, the registered operator
 * from the adsbdb lookup. This is identity classification, not an RF measurement, so it is a pure
 * synchronous lookup and runs in the decode path and in views alike.
 *
 * Twin ports keep the same categories, ranges and prefixes: core/NotableAircraft.kt (Android) and
 * NotableAircraft.swift (Apple).
 *
 * Confidence, high to low:
 *  - EMERGENCY: the three internationally reserved squawks (7500 / 7600 / 7700).
 *  - MILITARY (ICAO range): the address falls in a block a national authority reserved for military.
 *    The ranges are the canonical table readsb / dump1090-fa carry.
 *  - SPECIAL / MILITARY (callsign) + POLICE + MEDEVAC: curated telephony prefixes, deliberately
 *    conservative, longest token tested first.
 *  - POLICE (operator / registration): the registered operator names a law-enforcement body, or the
 *    registration is a US "N...PD" police tail. Needs the registry lookup, so it fills in late.
 */

export type NotableCat = 'emergency' | 'special' | 'military' | 'police' | 'medevac';

export interface NotableHit { cat: NotableCat; reason: string }

/**
 * Per-category label, color and priority. `priority` breaks a tie when an aircraft matches more than
 * one and orders the list (higher = more attention). `color` themes the list badge, the card line
 * and the map mark; these are the shared category colors (same hex as the Apple/Android ports).
 */
export const NOTABLE_CAT: Record<NotableCat, { label: string; color: string; priority: number }> = {
  emergency: { label: 'EMERGENCY', color: '#ff2a2a', priority: 100 },   // reserved squawk: red
  special: { label: 'SPECIAL', color: '#ffc107', priority: 90 },        // AF1 / Marine One / blimps / display teams: gold
  military: { label: 'MILITARY', color: '#6abf4b', priority: 80 },       // mil ICAO block or mil callsign: olive green
  police: { label: 'POLICE / GOV', color: '#42a5f5', priority: 70 },     // announced law-enforcement / government: blue
  medevac: { label: 'MEDEVAC', color: '#2ecc71', priority: 60 },         // air ambulance / HEMS: green
};

// ---- emergency squawks (ICAO-reserved worldwide) ----
const EMERGENCY_SQUAWK: Record<string, string> = {
  '7500': 'hijack',
  '7600': 'radio failure',
  '7700': 'general emergency',
};

// ---- military ICAO24 allocation ranges (inclusive, hex) ----
const MIL_RANGES: readonly [number, number][] = [
  [0x0a4000, 0x0a4fff], [0x33ff00, 0x33ffff], [0x350000, 0x37ffff], [0x3a8000, 0x3affff],
  [0x3b0000, 0x3bffff], [0x3ea000, 0x3ebfff], [0x3f4000, 0x3fbfff], [0x400000, 0x40003f],
  [0x43c000, 0x43cfff], [0x444000, 0x446fff], [0x44f000, 0x44ffff], [0x457000, 0x457fff],
  [0x45f400, 0x45f4ff], [0x468000, 0x4683ff], [0x473c00, 0x473c0f], [0x478100, 0x4781ff],
  [0x480000, 0x480fff], [0x48d800, 0x48d87f], [0x497c00, 0x497cff], [0x498420, 0x49842f],
  [0x4b7000, 0x4b7fff], [0x4b8200, 0x4b82ff], [0x506f32, 0x506f3f], [0x70c070, 0x70c07f],
  [0x710258, 0x71028f], [0x710380, 0x71039f], [0x738a00, 0x738aff], [0x7cf800, 0x7cfaff],
  [0x800200, 0x8002ff], [0xadf7c8, 0xafffff], [0xc0cdf9, 0xc3ffff], [0xe40000, 0xe41fff],
];

// ---- callsign telephony prefixes (same order as the Apple/Android ports) ----
const MIL_CALL: [string, string][] = [
  ['RCH', 'USAF airlift (Reach)'], ['CNV', 'US Navy'],
  ['EVAC', 'US aeromedical evacuation'], ['SNTRY', 'USAF AWACS (Sentry)'],
  ['GRZLY', 'USAF'], ['DOOM', 'USAF bomber'], ['SLAM', 'USAF'], ['QID', 'USAF'],
  ['RRR', 'RAF (Ascot)'], ['CFC', 'Canadian Forces'], ['GAF', 'German Air Force'],
  ['FAF', 'French Air Force'], ['IAM', 'Italian Air Force'], ['NAF', 'NATO'],
  ['ASY', 'Australian Air Force'], ['KAF', 'allied air force'], ['PLF', 'Polish Air Force'],
];
const SPECIAL_CALL: [string, string][] = [
  ['AF1', 'Air Force One'], ['AF2', 'Air Force Two'], ['SAM', 'US Special Air Mission (VIP)'],
  ['SPAR', 'USAF VIP (SPAR)'], ['EXEC1F', 'Air Force One'], ['VENUS', 'Marine One (USMC VIP)'],
  ['GOODYEAR', 'Goodyear blimp'], ['BLIMP', 'airship'], ['SNOOPY', 'MetLife blimp'],
  ['BLUE', 'US Navy Blue Angels'], ['ANGEL', 'display team'], ['THUNDER', 'USAF Thunderbirds'],
];
const POLICE_CALL: [string, string][] = [
  ['NPAS', 'UK police air service'], ['POLICE', 'police'], ['SHERIFF', 'sheriff'],
  ['OMAHA', 'US Customs & Border Protection'], ['CBP', 'US Customs & Border Protection'],
  ['HOMELAND', 'US DHS'], ['COASTGUARD', 'Coast Guard'], ['RESCUE', 'SAR / Coast Guard'],
];
const MEDEVAC_CALL: [string, string][] = [
  ['LIFE', 'air ambulance'], ['MEDIC', 'air ambulance'], ['MERCY', 'air ambulance'],
  ['ANGEL1', 'air ambulance'], ['STARFLIGHT', 'air ambulance'], ['LIFEGUARD', 'medevac (lifeguard)'],
  ['MEDEVAC', 'medevac'], ['HEMS', 'helicopter EMS'], ['AIRMED', 'air ambulance'],
];

/** One combined lookup, first category wins a shared key (special, then military, then police, then
 *  medevac), matching the port's per-map check order. */
const CALL_MAP = new Map<string, NotableHit>();
for (const [k, r] of SPECIAL_CALL) if (!CALL_MAP.has(k)) CALL_MAP.set(k, { cat: 'special', reason: r });
for (const [k, r] of MIL_CALL) if (!CALL_MAP.has(k)) CALL_MAP.set(k, { cat: 'military', reason: r });
for (const [k, r] of POLICE_CALL) if (!CALL_MAP.has(k)) CALL_MAP.set(k, { cat: 'police', reason: r });
for (const [k, r] of MEDEVAC_CALL) if (!CALL_MAP.has(k)) CALL_MAP.set(k, { cat: 'medevac', reason: r });

/** Every callsign key, longest first (ties keep the concatenation order), so a longer specific token
 *  is tested before a shorter prefix it contains (ANGEL1 before ANGEL, LIFEGUARD before LIFE). */
const LONGEST_FIRST: string[] = (() => {
  const seen = new Set<string>();
  const all = [...SPECIAL_CALL, ...MIL_CALL, ...POLICE_CALL, ...MEDEVAC_CALL]
    .map(([k]) => k).filter(k => { if (seen.has(k)) return false; seen.add(k); return true; });
  return all.map((k, i) => [k, i] as [string, number])
    .sort((a, b) => b[0].length - a[0].length || a[1] - b[1]).map(([k]) => k);
})();

// ---- law enforcement by registered operator / registration ----
const LEO_OWNER = [
  'POLICE', 'SHERIFF', 'HIGHWAY PATROL', 'STATE PATROL', 'PUBLIC SAFETY', 'LAW ENFORCEMENT', 'CONSTABULARY',
  'TROOPER', 'BORDER PROTECTION', 'BORDER PATROL', 'HOMELAND SECURITY', 'BUREAU OF INVESTIGATION',
  'DRUG ENFORCEMENT', 'MARSHALS SERVICE', 'GENDARMERIE', 'CARABINIERI', 'GUARDIA CIVIL', 'POLIZEI',
  'POLITIE', 'POLICIA', 'POLIZIA', 'POLICJA',
];

function normalized(s: string | null | undefined): string | null {
  if (s == null) return null;
  const cs = s.trim().toUpperCase().replace(/ /g, '');
  return cs === '' ? null : cs;
}

/** True if the ICAO24 hex address sits in a military-reserved block. */
function isMilIcao(icao: string | null | undefined): boolean {
  const s = icao?.trim();
  if (!s) return false;
  const v = parseInt(s, 16);
  if (!Number.isFinite(v)) return false;
  return MIL_RANGES.some(([lo, hi]) => v >= lo && v <= hi);
}

/** Callsign prefix match: full string, then the de-numbered root ("RCH445" and "RCH 4" reduce to "RCH"). */
function matchCallsign(flight: string | null | undefined): NotableHit | null {
  const cs = normalized(flight);
  if (!cs) return null;
  let root = cs;
  while (root.length && root[root.length - 1] >= '0' && root[root.length - 1] <= '9') root = root.slice(0, -1);
  if (!root) root = cs;
  for (const key of LONGEST_FIRST) {
    if (cs === key || cs.startsWith(key) || root === key) { const h = CALL_MAP.get(key); if (h) return h; }
  }
  return null;
}

/** ^N[1-9][0-9]{0,2}PD$ — US police departments commonly register N-numbers ending in "PD" (N826PD Anaheim PD). */
function isNpd(s: string): boolean {
  return /^N[1-9][0-9]{0,2}PD$/.test(s);
}

function lawEnforcement(operator: string | null | undefined, registration: string | null | undefined): NotableHit | null {
  if (operator) {
    const u = operator.toUpperCase();
    if (LEO_OWNER.some(w => u.includes(w))) return { cat: 'police', reason: operator };
  }
  const reg = normalized(registration);
  if (reg && isNpd(reg)) return { cat: 'police', reason: `police registration ${reg}` };
  return null;
}

/** Airline-style callsign (^[A-Z]{3}[0-9]{1,4}[A-Z]{0,2}$, e.g. SWA1234): scheduled carriers, which the
 *  background operator lookup skips so it never spends a call on ordinary traffic. */
export function isAirlineCallsign(flight: string | null | undefined): boolean {
  const cs = normalized(flight);
  return cs != null && /^[A-Z]{3}[0-9]{1,4}[A-Z]{0,2}$/.test(cs);
}

/**
 * Classify an aircraft from its decoded fields, or null if nothing notable. Priority: a reserved
 * squawk (EMERGENCY) always wins; then a special / VIP / police / medevac / military callsign; then a
 * military ICAO block; then law enforcement by registered operator (once the lookup has it) or an
 * N...PD registration.
 */
export function classifyNotable(
  icao: string | null | undefined,
  flight: string | null | undefined,
  squawk: string | null | undefined,
  operator?: string | null,
  registration?: string | null,
): NotableHit | null {
  const sq = squawk?.trim();
  if (sq && EMERGENCY_SQUAWK[sq]) return { cat: 'emergency', reason: `squawk ${sq} · ${EMERGENCY_SQUAWK[sq]}` };
  const byCall = matchCallsign(flight);
  if (byCall) return byCall;
  if (isMilIcao(icao)) return { cat: 'military', reason: 'military ICAO block' };
  return lawEnforcement(operator, registration ?? flight);
}
