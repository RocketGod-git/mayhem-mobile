/**
 * The ProtoPirate screen: one list of everything received and decoded on the sub-GHz remote bands - car key fobs
 * (ProtoPirate's decoders and Mayhem's car keys), Security+ 1.0/2.0 garage remotes, KeeLoq gate/garage/alarm
 * remotes, and the fixed-code remotes (Princeton, Linear, CAME, Nice FLO and the rest) the r433 pipeline reads.
 * Each tag's emblem shows the brand and its outline the kind (car, garage, gate). Newest first.
 *
 * There are no tabs: filters at the top only narrow the one list (search, kind, saved, heard now). Actions live on
 * the tag and in the readout - SAVE keeps a remote on this device (pinned at the top with a saved mark), EMULATE
 * sends the next press with its counter stepped on, through the app's own transmit path and gate. Saved remotes
 * export and import as Flipper `.sub` key files, and OPEN FILE decodes a `.sub` (key or RAW) straight into the list.
 * The map plots where each capture was heard when location is allowed. Receive only unless the user emulates.
 */

import type { HeardDevice } from './dsp/r433/index.js';
import { KeyDecoders, type KeyReading } from './dsp/r433/keys.js';
import { toSub, parseSub } from './dsp/analyzer/files.js';
import { glyph } from './glyphs.js';
import {
  princetonEncode, keeloqEncode, keeloqLearnedKey, secplusV1Encode, secplusV2Encode, reverse32, toBase3,
  kiaV0Encode, kiaV1Encode, kiaV2Encode, kiaV3V4Encode, kiaV5Encode, kiaV6Encode, kiaV7Encode,
  subaruEncode, mazdaV0Encode, fordV0Encode, fordV1Encode, fordV2Encode, hondaStaticEncode, fiatV0Encode,
  hondaV1Encode, hondaV2Encode, fiatV1Encode, renaultV1Encode, starLineEncode, psaEncode, type PPTx,
} from './dsp/ism/pirate/pp-encode.js';
import { mfcodes } from './dsp/ism/keeloq-keystore.js';
import { brandLogo } from './brand-logos.js';
import { CrowLink, hasWebSerial } from './crowlink.js';
import { flipperLink, connectFlipper, onFlipperChange, flipperHz, tuneFlipper, FLIPPER_GAP_US, type FlipperCard } from './flipper.js';

/** Decoders with no real integrity check, gated like the SDR path (matches R433Processor): shown only on a repeat. */
const PP_WEAK_KEYS = new Set(['Honda Static']);

/** What the map host must offer ProtoPirate; main.ts backs it with the shared GeoMap. */
export interface PPMapItem { id: string; lat: number; lon: number; label: string; kind: Kind; saved: boolean; logo?: { path: string; hex: string } }
export interface PPMapHandle { update(items: PPMapItem[], sel: string): void; select(id: string): void; invalidate(): void; destroy(): void }

export interface Host {
  /** Whether ProtoPirate is the app on screen. */
  showing(): boolean;
  /** Whether a radio is streaming. */
  connected(): boolean;
  /** Tune the radio (HOP walks the bands through this). */
  tune(hz: number): void;
  /** Whether PAUSE holds the list still. */
  paused(): boolean;
  /** The radio's current center, for stamping a capture's frequency. */
  freq(): number;
  /** Where the user is, when precise location is allowed; null otherwise. */
  here(): { lat: number; lon: number } | null;
  /** Why transmit cannot run right now ('' when it can): drives whether EMULATE is live. */
  txReason(): string;
  /** Hand a built `.sub` to the Transmit app, which asks its own safety question and sends it. */
  emulate(sub: string, hz: number, fsk: boolean): void;
  /** Build the shared map into this element (optional; without it the map button is hidden). */
  makeMap?(el: HTMLElement, onPick: (key: string) => void): PPMapHandle;
  log(s: string): void;
}

/** The bands: ProtoPirate's own presets. 433.92 at a 2 MHz span also hears Ford's 434.25 and VAG's 434.42. */
export const PP_BANDS: [string, number][] = [
  ['315.00 · US', 315_000_000],
  ['433.92 · EU', 433_920_000],
  ['434.25 · FORD', 434_250_000],
  ['434.42 · VAG', 434_420_000],
];
/** How long HOP sits on each band: a press repeats for under a second, so short turns. */
const HOP_MS = 6_000;

type Kind = 'car' | 'garage' | 'gate';
type Btn = 'lock' | 'unlock' | 'trunk' | 'panic' | 'other';
type Check = { state: 'ok' | 'err' | 'none'; text: string };
type FilterKind = 'all' | Kind;

interface Press { t: number; counter: number | null; button: string; btn: Btn; check: Check; code: string; bits: number; hz: number; repeat: boolean }
interface Place { lat: number; lon: number; t: number }
interface Fob {
  key: string; model: string; make: string; kind: Kind; family: string; id: string;
  presses: Press[]; first: number; last: number; data: Record<string, unknown>;
  saved: boolean; places: Place[];
}

/** What is kept on this device for a saved remote (the readout can be rebuilt from it, and it exports to `.sub`). */
interface SavedFob {
  key: string; model: string; make: string; kind: Kind; family: string; id: string;
  data: Record<string, unknown>; last: number; places: Place[];
  button: string; counter: number | null; code: string; bits: number;
}
const SAVE_KEY = 'mm.pp.saved';

const esc = (s: string) => s.replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]!));
const clock = (t: number) => { const d = new Date(t); return [d.getHours(), d.getMinutes(), d.getSeconds()].map(v => String(v).padStart(2, '0')).join(':'); };
const ago = (ms: number) => { const s = Math.max(0, Math.round(ms / 1000)); return s < 60 ? `${s}s ago` : s < 3600 ? `${Math.floor(s / 60)}m ago` : `${Math.floor(s / 3600)}h ${Math.floor(s / 60) % 60}m ago`; };
const mhz = (hz: number) => `${(hz / 1e6).toFixed(3)} MHz`;

/** The maker a protocol belongs to, as its emblem reads. */
const MAKES: [RegExp, string][] = [
  [/^ford/i, 'FORD'], [/^kia/i, 'KIA'], [/hyundai/i, 'HYUNDAI'], [/^vag\b|volkswagen|^vw\b|audi|skoda|seat/i, 'VW GROUP'],
  [/^honda/i, 'HONDA'], [/^subaru/i, 'SUBARU'], [/^mazda/i, 'MAZDA'], [/chrysler|jeep|dodge/i, 'CHRYSLER'], [/^fiat/i, 'FIAT'],
  [/^renault/i, 'RENAULT'], [/^psa\b|peugeot|citro/i, 'PEUGEOT · CITROEN'], [/land ?rover/i, 'LAND ROVER'], [/suzuki/i, 'SUZUKI'],
  [/mitsubishi/i, 'MITSUBISHI'], [/star ?line/i, 'STARLINE'], [/scher/i, 'SCHER-KHAN'],
  // garage and gate remotes
  [/secplus|security\+/i, 'SECURITY+'], [/keeloq/i, 'KEELOQ'], [/princeton|pt2262/i, 'PRINCETON'], [/\bcame\b/i, 'CAME'],
  [/nice ?flo|nice flor/i, 'NICE'], [/faac/i, 'FAAC'], [/\blinear\b/i, 'LINEAR'], [/hormann/i, 'HORMANN'], [/marantec/i, 'MARANTEC'],
  [/somfy/i, 'SOMFY'], [/\bbft\b/i, 'BFT'], [/chamberlain|liftmaster/i, 'CHAMBERLAIN'], [/genie/i, 'GENIE'], [/doorbell/i, 'DOORBELL'],
];
export function makeOf(model: string): string {
  for (const [re, m] of MAKES) if (re.test(model)) return m;
  return (model.split(/[\s_-]/)[0] || model).toUpperCase();
}

/** What kind of remote this is, from its family and name: a car fob, a garage opener, or a gate remote. */
export function kindOf(family: string, model: string): Kind {
  if (family === 'key') return 'car';
  if (/secplus|security\+|keeloq|hcs|chamberlain|liftmaster|genie|marantec|hormann|doorbell/i.test(model)) return 'garage';
  return 'gate';
}
const KIND_WORD: Record<Kind, string> = { car: 'CAR', garage: 'GARAGE', gate: 'GATE' };

/** What the button does, from its decoded name. */
export function btnOf(s: string): Btn {
  if (/unlock|open/i.test(s)) return 'unlock';
  if (/lock|close/i.test(s)) return 'lock';
  if (/trunk|boot|hatch|tail/i.test(s)) return 'trunk';
  if (/panic|alarm|horn/i.test(s)) return 'panic';
  return 'other';
}
const BTN_WORD: Record<Btn, string> = { lock: 'LOCK', unlock: 'UNLOCK', trunk: 'TRUNK', panic: 'PANIC', other: 'BUTTON' };
/** The integrity check a decoder printed, read as passed, failed or not checked. */
export function checkOf(d: Record<string, unknown>): Check {
  for (const k of ['crc', 'chk', 'checksum', 'check', 'crc_byte']) {
    const v = d[k]; if (v === undefined) continue;
    const s = String(v);
    if (/\bOK\b/i.test(s)) return { state: 'ok', text: `${k === 'crc' || k === 'crc_byte' ? 'CRC' : 'CHECK'} OK` };
    if (/BAD|ERR|WRONG|FAIL/i.test(s)) return { state: 'err', text: `${k === 'crc' || k === 'crc_byte' ? 'CRC' : 'CHECK'} ERR` };
    return { state: 'none', text: `${k.toUpperCase().replace('_', ' ')} ${s}` };
  }
  return { state: 'none', text: 'NO CHECK' };
}

/** The decoded fields as nibble ranges in the raw key, found by matching each decoded value against it. */
type SegKind = 'sync' | 'serial' | 'button' | 'counter' | 'hop' | 'crc' | 'data';
const SEG_WORD: Record<SegKind, string> = { sync: 'SYNC', serial: 'SERIAL', button: 'BUTTON', counter: 'COUNTER', hop: 'ROLLING CODE', crc: 'CHECK', data: 'OTHER' };
export function segmentsOf(code: string, d: Record<string, unknown>): SegKind[] {
  const c = code.toUpperCase(), kinds: SegKind[] = Array(c.length).fill('data');
  const free = (i: number, n: number) => { for (let k = i; k < i + n; k++) if (k >= c.length || kinds[k] !== 'data') return false; return true; };
  const mark = (i: number, n: number, k: SegKind) => { for (let j = i; j < i + n; j++) kinds[j] = k; };
  const place = (tok: string, k: SegKind, fromEnd = false, near = false) => {
    if (!tok) return;
    const starts: number[] = [];
    for (let i = c.indexOf(tok); i >= 0; i = c.indexOf(tok, i + 1)) starts.push(i);
    if (fromEnd) starts.reverse();
    for (const i of starts) {
      if (!free(i, tok.length)) continue;
      if (near && !(kinds[i - 1] && kinds[i - 1] !== 'data') && !(kinds[i + tok.length] && kinds[i + tok.length] !== 'data')) continue;
      mark(i, tok.length, k); return;
    }
  };
  const id = String(d.id ?? '').toUpperCase().replace(/^0X/, '');
  if (id.length >= 4) place(id, 'serial');
  const cnt = Number(d.counter);
  if (Number.isFinite(cnt) && cnt > 0) {
    const h = cnt.toString(16).toUpperCase();
    for (const w of [h.length, 4, 6]) { const t = h.padStart(w, '0'); if (kinds.includes('counter')) break; place(t, 'counter'); }
  }
  const hop = String(d.hop ?? d.encrypted ?? '').toUpperCase().replace(/^0X/, '');
  if (hop.length >= 4) place(hop, 'hop');
  const bt = /^([0-9A-F]{1,2})\b/i.exec(String(d.button ?? ''))?.[1]?.toUpperCase() ?? '';
  place(bt, 'button', false, true);
  const crcRaw = String(d.crc ?? d.chk ?? d.checksum ?? '');
  const ct = /^([0-9A-F]{1,4})\b/i.exec(crcRaw)?.[1]?.toUpperCase() ?? '';
  if (ct && !/^OK$/i.test(crcRaw)) place(ct, 'crc', true);
  const first = kinds.findIndex(k => k !== 'data');
  if (first > 0) mark(0, first, 'sync');
  return kinds;
}

/** A small line drawing of each button, the way a fob's own buttons are marked. */
const BTN_SVG: Record<Btn, string> = {
  lock: '<svg viewBox="0 0 24 24"><rect x="5.5" y="10.5" width="13" height="10" rx="2"/><path d="M8.5 10.5V7.5a3.5 3.5 0 0 1 7 0v3"/></svg>',
  unlock: '<svg viewBox="0 0 24 24"><rect x="5.5" y="10.5" width="13" height="10" rx="2"/><path d="M8.5 10.5V7.5a3.5 3.5 0 0 1 6.8-1.2"/></svg>',
  trunk: '<svg viewBox="0 0 24 24"><path d="M3.5 17.5h17M5 17.5v-4l2.5-5h9l2.5 5v4"/><path d="M7.5 8.5L10 4h6.5"/><circle cx="8" cy="17.5" r="1.6"/><circle cx="16" cy="17.5" r="1.6"/></svg>',
  panic: '<svg viewBox="0 0 24 24"><path d="M12 4l9 16H3z"/><path d="M12 10v4.5M12 17.2v.3"/></svg>',
  other: '<svg viewBox="0 0 24 24"><circle cx="12" cy="12" r="7"/><circle cx="12" cy="12" r="2.2"/></svg>',
};
/** A kind's outline glyph, drawn on the tag so the shape reads the type at a glance. */
const KIND_SVG: Record<Kind, string> = {
  car: '<svg viewBox="0 0 24 24"><path d="M3 13l1.6-4.2A2 2 0 0 1 6.5 7.5h11a2 2 0 0 1 1.9 1.3L21 13v4.5h-2.2M5.2 17.5H3V13h18"/><circle cx="7.5" cy="17.5" r="1.8"/><circle cx="16.5" cy="17.5" r="1.8"/></svg>',
  garage: '<svg viewBox="0 0 24 24"><path d="M3 20V9l9-5 9 5v11M6 20v-7h12v7M6 16h12"/></svg>',
  gate: '<svg viewBox="0 0 24 24"><path d="M3 20V8h18v12M3 12h18M7 8V5M11 8V5M15 8V5M19 8V5M7 20v-8M11 20v-8M15 20v-8"/></svg>',
};
const CORNER_FULL = '<svg viewBox="0 0 24 24"><path d="M4 9V4h5M15 4h5v5M20 15v5h-5M9 20H4v-5"/></svg>';
const CORNER_EXIT = '<svg viewBox="0 0 24 24"><path d="M9 4v5H4M20 9h-5V4M15 20v-5h5M4 15h5v5"/></svg>';
const CORNER_MAP = '<svg viewBox="0 0 24 24"><path d="M9 3L3 5v16l6-2 6 2 6-2V3l-6 2-6-2zM9 3v16M15 5v16"/></svg>';
const CORNER_LIST = '<svg viewBox="0 0 24 24"><path d="M8 6h13M8 12h13M8 18h13M3.5 6h.01M3.5 12h.01M3.5 18h.01"/></svg>';

export const PP_ABOUT = 'ProtoPirate listens for the remotes on the sub-GHz bands and reads every press, car key fobs (its own decoders and Mayhem\'s car keys), Security+ 1.0 and 2.0 garage remotes, KeeLoq gate, garage and alarm remotes, and the fixed-code remotes (Princeton, Linear, CAME, Nice FLO and more). Each tag\'s emblem is the brand and its outline the kind. SAVE keeps a remote on this device, EMULATE sends the next press with its counter stepped on, through the app\'s transmit gate. 433.92 also hears Ford\'s 434.25 and VAG\'s 434.42 in the same span, most US cars use 315, and HOP takes turns. Receive only unless you emulate.';

/**
 * The car-key protocols we can emulate: a builder that re-encodes the next press (counter stepped on) and the
 * buttons that protocol's fob carries, with the field value each sends. A protocol whose rolling code is an opaque
 * encrypted hop, or needs a manufacturer key we never hold, is not here and keeps EMULATE disabled with a reason.
 * Button values follow ProtoPirate's own emulate map (protopirate_emulate_plugin.c emu_button_for_protocol).
 */
interface CarProto { encode(serial: number, button: number, counter: number): PPTx; buttons: Partial<Record<Btn, number>> }
/** A decoded hex field (e.g. the captured Hitag2 authenticator), as a number, or undefined when absent. */
const hexField = (d: Record<string, unknown> | undefined, name: string): number | undefined => {
  const v = d?.[name]; if (v === undefined || v === null) return undefined;
  const n = parseInt(String(v).replace(/^0x/i, ''), 16); return Number.isFinite(n) ? n >>> 0 : undefined;
};
const CAR_ENCODERS: Record<string, CarProto> = {
  'Kia V0': { encode: kiaV0Encode, buttons: { lock: 0x1, unlock: 0x2, trunk: 0x3, panic: 0x4 } },
  'Kia V1': { encode: kiaV1Encode, buttons: { lock: 0x1, unlock: 0x2, trunk: 0x3, panic: 0x4 } },
  'Kia V2': { encode: kiaV2Encode, buttons: { lock: 0x1, unlock: 0x2, trunk: 0x3, panic: 0x4 } },
  'Kia V4': { encode: (s, b, c) => kiaV3V4Encode(s, b, c, false), buttons: { lock: 0x1, unlock: 0x2, trunk: 0x3, panic: 0x4 } },
  'Kia V3': { encode: (s, b, c) => kiaV3V4Encode(s, b, c, true), buttons: { lock: 0x1, unlock: 0x2, trunk: 0x3, panic: 0x4 } },
  'Kia V3/V4': { encode: (s, b, c) => kiaV3V4Encode(s, b, c, false), buttons: { lock: 0x1, unlock: 0x2, trunk: 0x3, panic: 0x4 } },
  'Kia V5': { encode: kiaV5Encode, buttons: { lock: 0x1, unlock: 0x2, trunk: 0x3, panic: 0x4 } },
  'Kia V6': { encode: kiaV6Encode, buttons: { lock: 0x1, unlock: 0x2, trunk: 0x3, panic: 0x4 } },
  'Kia V7': { encode: kiaV7Encode, buttons: { lock: 0x1, unlock: 0x2, trunk: 0x3, panic: 0x8 } },
  'Subaru': { encode: subaruEncode, buttons: { lock: 0x1, unlock: 0x2, trunk: 0x3, panic: 0x4 } },
  'Mazda V0': { encode: mazdaV0Encode, buttons: { lock: 0x1, unlock: 0x2, trunk: 0x4, panic: 0x8 } },
  'Ford V0': { encode: fordV0Encode, buttons: { lock: 0x2, unlock: 0x4, trunk: 0x8, panic: 0x1 } },
  'Ford V1': { encode: fordV1Encode, buttons: { lock: 0x1, unlock: 0x2, trunk: 0x4, panic: 0x8 } },
  'Ford V2': { encode: fordV2Encode, buttons: { lock: 0x10, unlock: 0x11, trunk: 0x13, panic: 0x14 } },
  // Panic (0x8) is left out: a press built with it does not decode as Honda Static again, so it is not offered.
  'Honda Static': { encode: hondaStaticEncode, buttons: { lock: 0x1, unlock: 0x2, trunk: 0x4 } },
  'Honda V1': { encode: hondaV1Encode, buttons: { lock: 0x08, unlock: 0x00, trunk: 0x09, panic: 0x0A } },
  // Honda V2 carries only Lock and Unlock (a 24-bit command signature). ProtoPirate's "Land Rover V0" is this same
  // protocol. "Land Rover FSK" is a different key (encrypted 64-bit hop, button inside it) and has no encoder.
  'Honda V2': { encode: hondaV2Encode, buttons: { lock: 0x02, unlock: 0x04 } },
  // Fiat V1 (BCM Hitag2): emulation resolves the fob's known key from the captured authenticator in a dedicated
  // buildPress branch; this generic entry (for the button picker) uses the first known key as a fallback.
  'Fiat V1': { encode: (s, b, c) => fiatV1Encode(s, b, c), buttons: { lock: 0x4, unlock: 0x8, trunk: 0x2, panic: 0x1 } },
  // Renault V1 (Hitag2): the dedicated buildPress branch resolves the key from the captured hop; this entry is the
  // button picker and a first-known-key fallback.
  'Renault V1': { encode: (s, b, c) => renaultV1Encode(s, b, c), buttons: { lock: 0x1, unlock: 0x2, trunk: 0x4, panic: 0x8 } },
  // Fiat V0 carries its end byte (the button) as a lossy value and rolls the hop counter; emulate the heard button.
  'Fiat V0': { encode: fiatV0Encode, buttons: {} },
};
/** Why a car protocol that was heard still cannot be emulated, by model, when no encoder is wired. */
function carDisabledReason(model: string): string {
  if (/vag/i.test(model)) return 'this VAG fob needs the AUT64 keys, which are not in the keystore yet';
  if (/chrysler/i.test(model)) return 'Chrysler V0 sends two serial blocks and a 6-bit seed, not a plain counter, and a single capture does not retain both decrypted blocks needed to build the next press';
  if (/hyundai|fiat v2|scher/i.test(model)) return 'this car-key protocol has no encoder (receive only)';
  if (/land rover fsk/i.test(model)) return 'this Land Rover key sends an encrypted 64-bit hop with the button inside it, so a new press cannot be built (receive only)';
  // the Renault V0 encoder builds the parity bits but not the checksum the key carries, so its presses fail it
  if (/renault v0/i.test(model)) return 'a press built for this Renault key does not pass its checksum, so it would not be accepted (receive only)';
  return 'this car-key rolling code has no re-encoder yet, so a stepped press cannot be built';
}

export class ProtoPirateUi {
  sel = '';
  full = false;
  hop = false;
  mapOn = false;
  private query = '';
  private fKind: FilterKind = 'all';
  private fSaved = false;
  private fLive = false;
  private fobs = new Map<string, Fob>();
  private root: HTMLElement | null = null;
  private map: PPMapHandle | null = null;
  private timer = 0;
  private hopTimer = 0;
  private band = 1;
  private lastBtn: { btn: Btn; t: number } | null = null;
  private drawnList = '';
  private drawnDetail = '';
  private hold = false;
  private emu: { key: string } | null = null;
  // An Evil Crow RF V2 on the USB port is a sub-GHz receiver in its own right: ProtoPirate can listen through it with
  // no SDR. Its CrowLink captures (OOK on radio A, FSK on radio B) feed straight into this same list, gated like the
  // SDR path so a weak decoder's misreads do not pile up as phantom remotes.
  private crow: CrowLink | null = null;
  private crowListen = false;
  private crowBand = 1;       // index into PP_BANDS; 433.92 by default
  private crowInfo = '';
  // A Flipper Zero is one more such receiver. Its rx_raw stream runs through these same decoders, never the Flipper's,
  // as one continuous stream: some keys carry internal gaps of 15 to 80 ms that any frame split would cut in two.
  private flipWatch: (() => void) | null = null;
  private readonly liveUnconfirmed = new Map<string, { press: string; at: number }>();
  private readonly livePresses = new Map<string, { press: string; at: number }>();

  constructor(private host: Host) { this.loadSaved(); }

  /** Escape from the host: close the open card, then leave full screen. Returns whether it consumed the key. */
  handleEscape(): boolean {
    if (this.closeOverlays()) return true;
    if (this.full) { this.setFull(false); return true; }
    return false;
  }

  get count(): number { return this.fobs.size; }

  // ---- readings ------------------------------------------------------------

  /** A car-key or remote reading from the worker. */
  onReading(d: HeardDevice & { hz?: number }): void {
    if (d.family !== 'key' && d.family !== 'remote') return;
    // The ism SecPlus decoders carry no fixed/rolling, so the rtl_433-sourced Security+ tag (routed in as a remote
    // with those fields) is the one to keep; drop the fieldless ism duplicate.
    if (d.family === 'remote' && /^secplus v[12]$/i.test(d.model)) return;
    this.ingest(d.key, d.model, d.family, d.data as Record<string, unknown>, d.lastSeen, d.hz ?? 0);
  }

  /** A reading opened from a file (a decoded `.sub`, a RAW `.sub`, or a recording), listed like one off the air. */
  private ingest(key: string, model: string, family: string, data: Record<string, unknown>, when: number, hz: number): void {
    let f = this.fobs.get(key);
    if (!f) {
      f = { key, model, make: makeOf(model), kind: kindOf(family, model), family, id: String(data.id ?? ''), presses: [], first: when, last: when, data, saved: false, places: [] };
      this.fobs.set(key, f);
    }
    const counter = data.counter !== undefined && Number.isFinite(Number(data.counter)) ? Number(data.counter) : null;
    const button = String(data.button ?? data.btn ?? '');
    const p: Press = {
      t: when, counter, button, btn: btnOf(button), check: checkOf(data), code: String(data.code ?? data.key ?? ''),
      bits: Number(data.bits ?? 0), hz, repeat: counter !== null && counter > 0 && f.presses.some(x => x.counter === counter),
    };
    f.presses.push(p);
    if (f.presses.length > 200) f.presses.shift();
    f.last = when; f.data = data;
    const here = this.host.here();
    if (here && !f.places.some(pl => Math.abs(pl.lat - here.lat) < 1e-4 && Math.abs(pl.lon - here.lon) < 1e-4)) f.places.push({ lat: here.lat, lon: here.lon, t: when });
    this.lastBtn = { btn: p.btn, t: performance.now() };
    if (f.saved) this.persist();
    this.ping();
    this.draw();
  }

  clear(): void {
    for (const [k, f] of this.fobs) if (!f.saved) this.fobs.delete(k);
    this.sel = ''; this.emu = null; this.drawnList = ''; this.drawnDetail = ''; this.draw(true);
  }

  // ---- saved store ---------------------------------------------------------

  private loadSaved(): void {
    try {
      const raw = JSON.parse(localStorage.getItem(SAVE_KEY) ?? '[]') as SavedFob[];
      for (const s of raw) {
        const f: Fob = {
          key: s.key, model: s.model, make: s.make, kind: s.kind, family: s.family, id: s.id, data: s.data,
          first: s.last, last: s.last, saved: true, places: s.places ?? [],
          presses: [{ t: s.last, counter: s.counter, button: s.button, btn: btnOf(s.button), check: checkOf(s.data), code: s.code, bits: s.bits, hz: 0, repeat: false }],
        };
        this.fobs.set(f.key, f);
      }
    } catch { /* private window or nothing saved */ }
  }
  private persist(): void {
    try {
      const out: SavedFob[] = [...this.fobs.values()].filter(f => f.saved).map(f => {
        const p = f.presses[f.presses.length - 1];
        return { key: f.key, model: f.model, make: f.make, kind: f.kind, family: f.family, id: f.id, data: f.data, last: f.last, places: f.places, button: p?.button ?? '', counter: p?.counter ?? null, code: p?.code ?? '', bits: p?.bits ?? 0 };
      });
      localStorage.setItem(SAVE_KEY, JSON.stringify(out));
    } catch { /* private window */ }
  }
  private toggleSave(key: string): void {
    const f = this.fobs.get(key); if (!f) return;
    f.saved = !f.saved; this.persist(); this.draw(true);
  }

  // ---- the fob face (kept) -------------------------------------------------

  faceHtml(): string {
    const btns = (['lock', 'unlock', 'trunk', 'panic'] as Btn[]).map(b => `<span class="pp-fb ${b}" data-ppfb="${b}">${BTN_SVG[b]}<small>${BTN_WORD[b]}</small></span>`).join('');
    return `<div class="pp-cluster"><div class="pp-fob"><i class="pp-ring"></i><div class="pp-fobbody">${btns}</div></div>`
      + `<div class="pp-gauges"><div class="pp-odo"><small>LAST COUNTER</small><div class="pp-drums" id="pp-drums">${this.drumsHtml(null)}</div><em id="pp-odo-who">no press yet</em></div>`
      + `<div class="pp-stats"><div><b id="pp-keys">0</b><small>REMOTES HEARD</small></div><div><b id="pp-presses">0</b><small>PRESSES</small></div></div>`
      + `<div class="pp-tells"><span class="pp-tell" id="pp-t-listen"><i></i>LISTENING</span><span class="pp-tell amber" id="pp-t-key"><i></i>PRESS</span><span class="pp-tell red" id="pp-t-rep"><i></i>REPLAY</span></div></div></div>`;
  }

  private drumsHtml(n: number | null): string {
    const s = n === null ? '------' : String(n).padStart(6, '0').slice(-6);
    return [...s].map(ch => `<span class="pp-drum"><span class="pp-reel" style="--d:${ch === '-' ? 10 : Number(ch)}">${'0123456789-'.split('').map(x => `<i>${x}</i>`).join('')}</span></span>`).join('');
  }

  // ---- controls / stage ----------------------------------------------------

  html(extra = ''): string {
    const kinds: [FilterKind, string][] = [['all', 'ALL'], ['car', 'CAR'], ['garage', 'GARAGE'], ['gate', 'GATE']];
    const filters = `<div class="pp-filters" id="pp-filters">`
      + `<input id="pp-search" class="pp-search" type="search" placeholder="search brand, serial, model" aria-label="search remotes">`
      + `<div class="seg pp-kseg">${kinds.map(([k, l]) => `<button data-ppkind="${k}">${l}</button>`).join('')}</div>`
      + `<button id="pp-fsaved" class="tog pp-ftog">SAVED</button><button id="pp-flive" class="tog pp-ftog">HEARD NOW</button>`
      + `<button id="pp-open" class="chip pp-open" title="open a .sub or a recording">OPEN FILE</button>`
      + `<button id="pp-export" class="chip pp-open" title="export the saved remotes as Flipper .sub files">EXPORT</button>`
      + `<input id="pp-file" type="file" accept=".sub,.cu8,.cs8,.c8,.iq,.raw,.u8" hidden multiple></div>`;
    // An Evil Crow RF V2 (two CC1101 radios) listens for fobs with no SDR: pick a band and LISTEN, OOK and FSK at once.
    const crow = hasWebSerial() ? `<div class="ctlrow pp-crow" id="pp-crow"><span class="rl">EVIL CROW</span>`
      + `<div class="seg pp-crowband">${PP_BANDS.map(([l], i) => `<button data-ppcrowband="${i}" class="${this.crowBand === i ? 'on' : ''}">${esc(l.split(' · ')[0])}</button>`).join('')}</div>`
      + `<button id="pp-crowrx" class="chip primary">${this.crowListen ? '&#9632; STOP EVIL CROW' : '&#9654; LISTEN VIA EVIL CROW'}</button>`
      + `<span class="pp-crowinfo" id="pp-crowinfo">${esc(this.crowInfo)}</span></div>` : '';
    // A Flipper Zero (one CC1101) listens AM (OOK) through its rx_raw. Connected means receiving: no LISTEN button, the
    // band chips retune it, and the count shows it hears bursts even when none is a remote ProtoPirate knows.
    const flip = hasWebSerial() ? `<div class="ctlrow pp-crow" id="pp-flip"><span class="rl">FLIPPER</span>`
      + `<div class="seg pp-crowband">${PP_BANDS.map(([l, hz], i) => `<button data-ppflipband="${i}" class="${flipperHz() === hz ? 'on' : ''}">${esc(l.split(' · ')[0])}</button>`).join('')}</div>`
      + `<button id="pp-fliprx" class="chip primary">${this.flipButton()}</button>`
      + `<span class="pp-crowinfo" id="pp-flipinfo">${esc(this.flipLine())}</span></div>` : '';
    const corners = `<button class="pp-corner pp-corner-map" id="pp-map" title="map" aria-label="show the map">${CORNER_MAP}</button>`
      + `<button class="pp-corner" id="pp-full" title="full screen" aria-label="full screen">${CORNER_FULL}</button>`;
    return `<div class="ctlrow pp-tabs"><span class="row">${extra}</span></div>${filters}${crow}${flip}`
      + `<div class="pp-stage" id="pp-stage">${corners}`
      + `<div class="pp-list" id="pp-list"></div><div class="pp-detail" id="pp-detail" hidden></div><div class="pp-map" id="pp-mapwrap" hidden></div>`
      + `<div class="pp-emu" id="pp-emu" hidden></div></div>`
      + `<div class="note about">${esc(PP_ABOUT)}</div>`;
  }

  mount(view: HTMLElement): void {
    this.root = view;
    this.drawnList = ''; this.drawnDetail = '';
    const hop = view.querySelector<HTMLButtonElement>('#pp-hop');
    if (hop) { hop.classList.toggle('on', this.hop); hop.onclick = () => { this.hop = !this.hop; hop.classList.toggle('on', this.hop); this.runHop(); }; }
    view.querySelector<HTMLButtonElement>('#pp-full')!.onclick = () => this.setFull(!this.full);
    const mapBtn = view.querySelector<HTMLButtonElement>('#pp-map')!;
    if (this.host.makeMap) mapBtn.onclick = () => this.setMap(!this.mapOn); else mapBtn.hidden = true;

    const search = view.querySelector<HTMLInputElement>('#pp-search')!;
    search.value = this.query;
    search.oninput = () => { this.query = search.value; this.draw(true); };
    view.querySelectorAll<HTMLButtonElement>('[data-ppkind]').forEach(b => b.onclick = () => { this.fKind = b.dataset.ppkind as FilterKind; this.draw(true); });
    const fs = view.querySelector<HTMLButtonElement>('#pp-fsaved')!, fl = view.querySelector<HTMLButtonElement>('#pp-flive')!;
    fs.onclick = () => { this.fSaved = !this.fSaved; this.draw(true); };
    fl.onclick = () => { this.fLive = !this.fLive; this.draw(true); };
    const file = view.querySelector<HTMLInputElement>('#pp-file')!;
    view.querySelector<HTMLButtonElement>('#pp-open')!.onclick = () => file.click();
    file.onchange = () => { const fs2 = file.files; if (fs2) for (const f of Array.from(fs2)) void this.openFile(f); file.value = ''; };
    view.querySelector<HTMLButtonElement>('#pp-export')!.onclick = () => this.exportSaved();
    const crowRx = view.querySelector<HTMLButtonElement>('#pp-crowrx');
    if (crowRx) crowRx.onclick = () => void this.toggleCrow();
    view.querySelectorAll<HTMLButtonElement>('[data-ppcrowband]').forEach(b => b.onclick = () => {
      this.crowBand = Number(b.dataset.ppcrowband);
      if (this.crowListen) this.crow?.startRx(PP_BANDS[this.crowBand][1]);
      this.updateCrowUi();
    });
    const flipRx = view.querySelector<HTMLButtonElement>('#pp-fliprx');
    if (flipRx) flipRx.onclick = () => void this.toggleFlipper();
    view.querySelectorAll<HTMLButtonElement>('[data-ppflipband]').forEach(b => b.onclick = () => {
      void tuneFlipper(PP_BANDS[Number(b.dataset.ppflipband)][1]);
      this.updateFlipUi();
    });
    this.flipWatch ??= onFlipperChange(() => this.updateFlipUi());

    const list = view.querySelector<HTMLElement>('#pp-list')!;
    list.onclick = (e) => {
      const t = e.target as HTMLElement;
      const act = t.closest<HTMLElement>('[data-ppact]');
      if (act) { e.stopPropagation(); this.action(act.dataset.ppact!, act.dataset.ppkey!); return; }
      const c = t.closest<HTMLElement>('[data-ppsel]');
      if (c) { this.sel = this.sel === c.dataset.ppsel ? '' : c.dataset.ppsel!; this.map?.select(this.sel); this.draw(true); }
    };
    list.addEventListener('pointerdown', () => { this.hold = true; });
    window.addEventListener('pointerup', () => { this.hold = false; }, { passive: true });

    const det = view.querySelector<HTMLElement>('#pp-detail')!;
    det.onclick = (e) => {
      const t = e.target as HTMLElement;
      const act = t.closest<HTMLElement>('[data-ppact]');
      if (act) { this.action(act.dataset.ppact!, act.dataset.ppkey!); return; }
      const b = t.closest<HTMLElement>('[data-ppdo]');
      if (b?.dataset.ppdo === 'close') { this.sel = ''; this.draw(true); }
    };
    view.querySelector<HTMLElement>('#pp-emu')!.onclick = (e) => this.emuClick(e);

    // Click off an open card (empty stage or list background) to back out of it.
    const stage = view.querySelector<HTMLElement>('#pp-stage')!;
    stage.addEventListener('click', (e) => {
      const t = e.target as HTMLElement;
      if (t === stage || t.id === 'pp-list' || t.classList.contains('pp-cap')) this.closeOverlays();
    });

    this.setFull(this.full);
    if (this.mapOn && this.host.makeMap) this.setMap(true);
    clearInterval(this.timer);
    this.timer = window.setInterval(() => { if (!this.host.showing()) { clearInterval(this.timer); this.teardownCrow(); return; } this.draw(); this.updateFlipUi(); }, 1000);
    this.runHop();
    this.draw(true);
  }

  // ---- Evil Crow listen ----------------------------------------------------

  /** Connect the Crow (first press), then start/stop its OOK+FSK receive feeding this list. */
  private async toggleCrow(): Promise<void> {
    if (this.crowListen) { this.crow?.stopRx(); this.crowListen = false; this.updateCrowUi(); return; }
    if (!this.crow) {
      if (!hasWebSerial()) { this.host.log('ProtoPirate: this browser has no Web Serial. Use Chrome or Edge on a computer, or Chrome on Android.'); return; }
      const cl = new CrowLink({ log: s => this.host.log(s) });
      try {
        await cl.connect();
        const info = await cl.ping();
        if (!info) { this.host.log('No reply from the Evil Crow. Unplug and replug it, pick its CH340 port, and flash CrowLink in the Firmware tool.'); await cl.close(); return; }
        cl.onStatus = s => { this.crowInfo = s; this.updateCrowUi(); };
        cl.onBurst = (r, edges, fsk) => this.crowBurst(r, edges, fsk);
        this.crow = cl;
        this.crowInfo = `CrowLink ${info.fw} connected`;
      } catch (e) {
        const err = e as Error;
        this.host.log(err.name === 'NotFoundError' ? 'No serial port picked.' : `Evil Crow connect failed: ${err.message}`);
        try { await cl.close(); } catch { /* going away */ }
        return;
      }
    }
    this.crow.startRx(PP_BANDS[this.crowBand][1]);
    this.crowListen = true;
    this.updateCrowUi();
  }

  /** A burst off the Crow (OOK on radio A, FSK on radio B): decode it into the list, gated like a live receiver. */
  private crowBurst(_radio: number, edges: number[], fsk: boolean): void {
    const pulses = edges.filter(n => n !== 0);
    if (pulses.length < 8) return;
    this.decodePulses(pulses, fsk, PP_BANDS[this.crowBand][1], 'Evil Crow', true);
  }

  // ---- Flipper Zero listen ---------------------------------------------------------------------------------------

  /**
   * The row's one button: CONNECT the first time (a browser needs a click to grant a port; after that the Flipper
   * reconnects on its own), TRY AGAIN when a listen failed, and nothing to press while it is receiving.
   */
  private async toggleFlipper(): Promise<void> {
    const cur = flipperLink();
    if (cur?.listening) return;
    if (cur) { await tuneFlipper(flipperHz()); this.updateFlipUi(); return; }
    try { await connectFlipper(); }
    catch (e) {
      const err = e as Error;
      this.host.log(err.name === 'NotFoundError' ? 'No serial port picked.' : `Flipper connect failed: ${err.message}`);
    }
    this.updateFlipUi();
  }

  private flipButton(): string {
    const fz = flipperLink();
    return !fz ? 'CONNECT FLIPPER' : fz.listening ? '&#9679; RECEIVING' : 'TRY AGAIN';
  }

  /** What the Flipper is doing, and whether it hears anything: a burst no decoder knows still shows the radio works. */
  private flipLine(): string {
    const fz = flipperLink();
    if (!fz) return 'plug in a Flipper Zero, it listens on its own once connected';
    if (!fz.listening) return fz.status || 'connecting';
    const last = fz.captures[0] ? Math.max(0, Math.round((Date.now() - fz.captures[0].at) / 1000)) : 0;
    if (fz.heard === 0) return `receiving on ${(fz.rxHz / 1e6).toFixed(2)} MHz, nothing heard yet, press a remote near it`;
    const n = `${fz.heard} burst${fz.heard === 1 ? '' : 's'} heard, last ${last}s ago`;
    return this.fobs.size === 0 ? `${n}, none a remote ProtoPirate knows. Open one in Analyze from the Flipper Zero app.` : n;
  }

  private updateFlipUi(): void {
    const v = this.root; if (!v) return;
    const fz = flipperLink();
    const btn = v.querySelector<HTMLButtonElement>('#pp-fliprx');
    if (btn) { btn.innerHTML = this.flipButton(); btn.classList.toggle('on', !!fz?.listening); btn.disabled = !!fz?.listening; }
    const info = v.querySelector<HTMLElement>('#pp-flipinfo'); if (info) info.textContent = this.flipLine();
    v.querySelectorAll<HTMLButtonElement>('[data-ppflipband]').forEach(b => b.classList.toggle('on', PP_BANDS[Number(b.dataset.ppflipband)][1] === flipperHz()));
  }

  /**
   * A fresh streaming decoder for one Flipper listen: every interval (signed us) goes in as the SDR slicer would hand it
   * over, an idle of FLIPPER_GAP_US or more starts a new burst, and readings pass the live gate like the Crow's.
   */
  flipperFeed(fsk: () => boolean = () => false, onHit?: (card: FlipperCard) => void, slope: () => boolean = () => false): (us: number) => void {
    // one frame decoded by both sets (raw and trimmed, below) is one press
    let lastRaw = '', lastAt = 0;
    const hit = (r: KeyReading) => {
      const now = Date.now();
      if (r.raw && r.raw === lastRaw && now - lastAt < 2000) return;
      lastRaw = r.raw; lastAt = now;
      if (!this.livePass(r)) return;
      this.ingestReading(r, flipperLink()?.rxHz ?? 0, 'Flipper Zero');
      // the card the Flipper shows: the make's badge, the make, then what was read
      const f = new Map(r.fields.map(([k, v]) => [k.toLowerCase(), v] as [string, string]));
      const button = f.get('button') ?? f.get('btn') ?? '';
      const counter = f.get('counter') ?? f.get('cnt') ?? '';
      const make = r.family === 'key' ? makeOf(r.model) : r.model;
      onHit?.({
        logo: r.family === 'key' ? brandLogo(make)?.path ?? null : null,
        title: make,
        line2: [make !== r.model ? r.model : '', r.id ? `ID ${r.id}` : ''].filter(Boolean).join('  '),   // plain ASCII: the Flipper's fonts have no middle dot
        line3: [button, counter ? `CNT ${counter}` : ''].filter(Boolean).join('  '),
        log: `decoded ${r.model}${r.id ? ` id ${r.id}` : ''}${button ? ` button ${button}` : ''}${counter ? ` counter ${counter}` : ''}`,
      });
    };
    const kd = new KeyDecoders(hit);
    // On FM the CC1101's slicer can sit off the tones' middle, so one tone reads long and the other short (a Land
    // Rover key measured about 37 us each way). An SDR re-centers continuously; this does the same: a second decoder
    // set gets the stream with the running mark/gap difference trimmed out. The raw set keeps running, so a code whose
    // marks and gaps differ on purpose decodes exactly as before.
    const kdTrim = new KeyDecoders(hit);
    const trim = dutyTrim();
    const kdSlope = new KeyDecoders(hit), kdSlopeInv = new KeyDecoders(hit);
    return (us: number) => {
      const d = Math.abs(us);
      // [fsk]: the Flipper is on a 2-FSK preset (Mayhem TPP), so a level is a frequency and the FM decoders take it
      if (fsk()) {
        kd.fsk(us > 0, d);
        const t = trim(us); kdTrim.fsk(t > 0, Math.abs(t));
      } else {
        kd.ook(us > 0, d);
        // [slope]: an AM preset that also hears FSK keys on its filter's slopes, so the FM decoders run as well, on
        // both polarities (which slope a key lands on decides which way its levels read)
        if (slope()) { kdSlope.fsk(us > 0, d); kdSlopeInv.fsk(us < 0, d); }
      }
      if (d >= FLIPPER_GAP_US) { kd.reset(); kdTrim.reset(); kdSlope.reset(); kdSlopeInv.reset(); }
    };
  }

  /** Stop and release the Crow (on leaving the screen). */
  private teardownCrow(): void {
    const c = this.crow; this.crow = null; this.crowListen = false; this.crowInfo = '';
    if (c) { try { c.stopRx(); } catch { /* going away */ } void c.close(); }
  }

  private updateCrowUi(): void {
    const v = this.root; if (!v) return;
    const btn = v.querySelector<HTMLButtonElement>('#pp-crowrx');
    if (btn) { btn.innerHTML = this.crowListen ? '&#9632; STOP EVIL CROW' : '&#9654; LISTEN VIA EVIL CROW'; btn.classList.toggle('on', this.crowListen); }
    const info = v.querySelector<HTMLElement>('#pp-crowinfo'); if (info) info.textContent = this.crowInfo;
    v.querySelectorAll<HTMLButtonElement>('[data-ppcrowband]').forEach(b => b.classList.toggle('on', Number(b.dataset.ppcrowband) === this.crowBand));
  }

  /** The live-receiver gate, mirrored from R433Processor.reportKey so the Crow path drops the same misreads. */
  private livePass(r: KeyReading): boolean {
    const field = (n: string) => r.fields.find(([k]) => k === n)?.[1] ?? '';
    const id = r.id || field('FIXED');
    const press = field('HOP') || field('COUNTER') || r.raw;
    const key = `${r.family}/${r.model}/${id || r.raw}`;
    const now = Date.now();
    if (r.family === 'remote' || PP_WEAK_KEYS.has(r.model)) {
      const seen = this.liveUnconfirmed.get(key);
      if (!seen || seen.press !== press || now - seen.at > 1500) { this.liveUnconfirmed.set(key, { press, at: now }); if (this.liveUnconfirmed.size > 500) this.liveUnconfirmed.clear(); return false; }
    }
    const last = this.livePresses.get(key);
    if (last && last.press === press && now - last.at < 1200) return false;
    this.livePresses.set(key, { press, at: now });
    if (this.livePresses.size > 500) this.livePresses.clear();
    return true;
  }

  private action(act: string, key: string): void {
    if (act === 'save') this.toggleSave(key);
    else if (act === 'emu') this.openEmulate(key);
    else if (act === 'sub') this.exportOne(key);
  }

  private runHop(): void {
    clearInterval(this.hopTimer); this.hopTimer = 0;
    if (!this.hop || !this.host.showing()) return;
    const walk = [0, 1];
    let i = 0;
    this.hopTimer = window.setInterval(() => {
      if (!this.host.showing() || !this.hop) { clearInterval(this.hopTimer); this.hopTimer = 0; return; }
      i = (i + 1) % walk.length; this.band = walk[i]; this.host.tune(PP_BANDS[this.band][1]);
    }, HOP_MS);
  }

  private setFull(on: boolean): void {
    this.full = on;
    const v = this.root; if (!v) return;
    v.classList.toggle('ppfull', on);
    const b = v.querySelector<HTMLButtonElement>('#pp-full');
    if (b) { b.innerHTML = on ? CORNER_EXIT : CORNER_FULL; b.title = on ? 'leave full screen' : 'full screen'; b.setAttribute('aria-label', b.title); }
  }

  private setMap(on: boolean): void {
    this.mapOn = on;
    const v = this.root; if (!v) return;
    v.classList.toggle('ppmap', on);
    const wrap = v.querySelector<HTMLElement>('#pp-mapwrap');
    const btn = v.querySelector<HTMLButtonElement>('#pp-map');
    if (btn) { btn.innerHTML = on ? CORNER_LIST : CORNER_MAP; btn.title = on ? 'show the list' : 'show the map'; btn.setAttribute('aria-label', btn.title); }
    if (wrap) wrap.hidden = !on;
    if (on && wrap && this.host.makeMap) {
      if (!this.map) this.map = this.host.makeMap(wrap, (k) => { this.sel = k; this.draw(true); });
      this.map.invalidate();
      this.pushMap();
    }
  }
  private pushMap(): void {
    if (!this.map) return;
    const items: PPMapItem[] = this.filtered().flatMap(f => {
      const pl = f.places[f.places.length - 1]; if (!pl) return [];
      const lg = brandLogo(f.make);
      return [{ id: f.key, lat: pl.lat, lon: pl.lon, label: f.make, kind: f.kind, saved: f.saved, logo: lg ? { path: lg.path, hex: lg.hex } : undefined }];
    });
    this.map.update(items, this.sel);
  }

  private ping(): void {
    const v = this.root; if (!v) return;
    const k = v.querySelector('#pp-t-key'); if (k) { k.classList.remove('on'); void (k as HTMLElement).offsetWidth; k.classList.add('on'); }
    const lb = this.lastBtn;
    v.querySelectorAll<HTMLElement>('[data-ppfb]').forEach(el => {
      const on = !!lb && el.dataset.ppfb === lb.btn;
      el.classList.toggle('last', on);
      if (on) { el.classList.remove('lit'); void el.offsetWidth; el.classList.add('lit'); }
    });
  }

  refresh(): void { this.draw(true); }

  // ---- filtering + list ----------------------------------------------------

  private filtered(): Fob[] {
    const q = this.query.trim().toLowerCase(), now = Date.now();
    let list = [...this.fobs.values()];
    if (this.fKind !== 'all') list = list.filter(f => f.kind === this.fKind);
    if (this.fSaved) list = list.filter(f => f.saved);
    if (this.fLive) list = list.filter(f => now - f.last < 15_000);
    if (q) list = list.filter(f => (`${f.make} ${f.model} ${f.id} ${f.kind}`).toLowerCase().includes(q));
    // saved pinned to the top, then newest first
    return list.sort((a, b) => (b.saved ? 1 : 0) - (a.saved ? 1 : 0) || b.last - a.last);
  }

  private draw(force = false): void {
    const v = this.root; if (!v || !this.host.showing()) return;
    if (this.hold && !force) return;
    const all = [...this.fobs.values()], now = Date.now();
    const presses = all.reduce((n, f) => n + f.presses.length, 0);
    const set = (id: string, t: string) => { const e = v.querySelector('#' + id); if (e && e.textContent !== t) e.textContent = t; };
    set('pp-keys', String(all.length)); set('pp-presses', String(presses));
    v.querySelector('#pp-t-listen')?.classList.toggle('on', this.host.connected());
    v.querySelector('#pp-t-rep')?.classList.toggle('on', all.some(f => f.presses.some(p => p.repeat)));
    const recent = all.slice().sort((a, b) => b.last - a.last)[0];
    const top = recent?.presses[recent.presses.length - 1];
    const drums = v.querySelector('#pp-drums');
    const dsig = top ? `${recent.key}|${top.counter}` : '';
    if (drums && drums.getAttribute('data-sig') !== dsig) {
      drums.setAttribute('data-sig', dsig);
      if (top && top.counter !== null) {
        const s = String(top.counter).padStart(6, '0').slice(-6);
        const reels = drums.querySelectorAll<HTMLElement>('.pp-reel');
        if (reels.length === 6) [...s].forEach((ch, i) => reels[i].style.setProperty('--d', ch));
        else drums.innerHTML = this.drumsHtml(top.counter);
      }
      const fh = flipperLink()?.listening ? flipperLink()!.heard : 0;
      set('pp-odo-who', top && recent ? `${recent.make} · ${recent.id || recent.model}` : fh > 0 ? `${fh} burst${fh === 1 ? '' : 's'} heard via Flipper, none decoded yet` : 'no press yet');
    }
    // the filter toggles reflect their state
    v.querySelectorAll<HTMLButtonElement>('[data-ppkind]').forEach(b => b.classList.toggle('on', b.dataset.ppkind === this.fKind));
    v.querySelector('#pp-fsaved')?.classList.toggle('on', this.fSaved);
    v.querySelector('#pp-flive')?.classList.toggle('on', this.fLive);

    if (this.host.paused() && !force) return;
    const fobs = this.filtered();
    const list = v.querySelector<HTMLElement>('#pp-list')!;
    let html: string;
    if (!all.length) html = this.emptyHtml();
    else if (!fobs.length) html = `<div class="pp-empty soon"><b>Nothing matches these filters</b><ul><li>${esc('Clear the search or widen the kind, or turn off SAVED / HEARD NOW')}</li></ul></div>`;
    else html = `<div class="pp-cap">${fobs.length} REMOTE${fobs.length === 1 ? '' : 'S'}${this.fSaved || this.fLive || this.fKind !== 'all' || this.query ? ' · FILTERED' : ' · NEWEST FIRST'}</div><div class="pp-tags">${fobs.map(f => this.tagHtml(f, now)).join('')}</div>`;
    list.classList.toggle('filled', !!all.length && !!fobs.length);
    if (html !== this.drawnList) { const st = list.scrollTop; list.innerHTML = html; list.scrollTop = st; this.drawnList = html; }

    const det = v.querySelector<HTMLElement>('#pp-detail')!;
    const f = this.fobs.get(this.sel);
    det.hidden = !f || this.mapOn;
    if (f && !this.mapOn) {
      const sig = `${f.key}|${f.presses.length}|${f.saved}`;
      if (sig !== this.drawnDetail) { det.innerHTML = this.detailHtml(f); this.drawnDetail = sig; det.scrollTop = 0; }
      else { const a = det.querySelector('#pp-d-ago'); if (a) a.textContent = ago(now - f.last); }
    } else this.drawnDetail = '';
    if (this.mapOn) this.pushMap();
  }

  private emptyHtml(): string {
    return `<div class="pp-empty"><span class="pp-eg">${glyph('protopirate', 'currentColor', 52)}</span><b>No remotes heard yet</b><ul>`
      + ['Press a car key fob, a garage or gate remote near the antenna', '433.92 hears most garage and gate remotes, Ford on 434.25 and VAG on 434.42, most US cars use 315', 'Or OPEN FILE to decode a Flipper .sub (key or RAW) or a recording into this list'].map(t => `<li>${esc(t)}</li>`).join('')
      + `</ul><p>${esc(PP_ABOUT)}</p></div>`;
  }

  private emblem(make: string, big = false): string {
    // The real brand mark when simple-icons has one; makes and garage/gate brands without an icon keep the text oval.
    const logo = brandLogo(make);
    if (logo) {
      return `<span class="pp-emb logo${big ? ' big' : ''}" title="${esc(make)}" aria-label="${esc(logo.title)}">`
        + `<svg viewBox="0 0 24 24" role="img" aria-hidden="true"><path fill="${logo.hex}" d="${esc(logo.path)}"/></svg></span>`;
    }
    let h = 0; for (const c of make) h = (h * 31 + c.charCodeAt(0)) >>> 0;
    return `<span class="pp-emb${big ? ' big' : ''}" style="--eh:${h % 360}"><span>${esc(make)}</span></span>`;
  }
  private checkChip(c: Check): string { return `<span class="pp-chk ${c.state}">${esc(c.text)}</span>`; }

  /** One remote as a tag: the emblem (brand), the kind outline, its serial, button, counter and the SAVE / EMULATE acts. */
  private tagHtml(f: Fob, now: number): string {
    const p = f.presses[f.presses.length - 1], age = now - f.last, live = age < 15_000, flash = Math.max(0, 1 - age / 2500);
    const rep = f.presses.some(x => x.repeat);
    const emu = this.emulator(f);
    return `<div class="pp-tag ${f.kind}${this.sel === f.key ? ' sel' : ''}${live ? '' : ' dim'}${rep ? ' rep' : ''}${f.saved ? ' saved' : ''}" data-ppsel="${esc(f.key)}" style="--flash:${flash.toFixed(2)}">`
      + `<i class="pp-hole"></i><span class="pp-kind" title="${KIND_WORD[f.kind]}">${KIND_SVG[f.kind]}</span><div class="pp-tag-in">`
      + `<div class="pp-th">${this.emblem(f.make)}<span class="pp-proto">${esc(f.model)}</span><span class="mt-live ${live ? 'on' : ''}"><i></i>${live ? 'LIVE' : ago(age)}</span>${f.saved ? '<span class="pp-savemk" title="saved">★</span>' : ''}</div>`
      + `<div class="pp-sn"><small>SERIAL</small><b>${esc(f.id || 'none sent')}</b></div>`
      + `<div class="pp-tr"><span class="pp-bt ${p.btn}">${BTN_SVG[p.btn]}<b>${BTN_WORD[p.btn]}</b>${p.button ? `<small>${esc(p.button)}</small>` : ''}</span>`
      + `<span class="pp-cn"><small>COUNTER</small><b>${p.counter ?? '-'}</b></span>${this.checkChip(p.check)}</div>`
      + `<div class="pp-acts"><button class="pp-act${f.saved ? ' on' : ''}" data-ppact="save" data-ppkey="${esc(f.key)}">${f.saved ? '★ SAVED' : '☆ SAVE'}</button>`
      + `<button class="pp-act emu" data-ppact="emu" data-ppkey="${esc(f.key)}"${emu.ok ? '' : ' disabled title="' + esc(emu.reason) + '"'}>⇈ EMULATE</button></div>`
      + `<div class="pp-tf"><span>${f.presses.length} press${f.presses.length === 1 ? '' : 'es'}${rep ? ' · <em>COUNTER REPEATED</em>' : ''}${f.places.length ? ` · ${f.places.length} place${f.places.length === 1 ? '' : 's'}` : ''}</span><span>${p.hz ? mhz(p.hz) : ''}</span></div>`
      + '</div></div>';
  }

  /** The readout: everything the remote sent, its bits, every press, the counter over time, and where it was heard. */
  private detailHtml(f: Fob): string {
    const p = f.presses[f.presses.length - 1], d = f.data;
    const reps = [...new Set(f.presses.filter(x => x.repeat).map(x => x.counter))];
    const skip = new Set(['model', 'id', 'button', 'counter', 'code', 'bits', 'key']);
    const rows: [string, string][] = [['MAKE', f.make], ['KIND', KIND_WORD[f.kind]], ['PROTOCOL', f.model], ['SERIAL', f.id || 'none sent'], ['BUTTON', `${BTN_WORD[p.btn]}${p.button ? ` (${p.button})` : ''}`],
      ['COUNTER', p.counter !== null ? `${p.counter} (0x${p.counter.toString(16).toUpperCase()})` : 'none sent'], ['CHECK', p.check.text], ['BITS', String(p.bits)], ['RAW KEY', p.code]];
    for (const [k, val] of Object.entries(d)) if (!skip.has(k) && !['crc', 'chk', 'checksum'].includes(k)) rows.push([k.replace(/_/g, ' ').toUpperCase(), String(val)]);
    if (p.hz) rows.push(['FREQUENCY', mhz(p.hz)]);
    rows.push(['HEARD', `${f.presses.length} press${f.presses.length === 1 ? '' : 'es'} · first ${clock(f.first)} · last ${clock(f.last)}`]);
    const emu = this.emulator(f);
    return `<div class="pp-dh">${this.emblem(f.make, true)}<span class="pp-dt"><b>${esc(f.id || f.model)}</b><small>${esc(f.model)} · ${KIND_WORD[f.kind]} · <span id="pp-d-ago">${ago(Date.now() - f.last)}</span></small></span>${this.checkChip(p.check)}<button class="chip" data-ppdo="close" aria-label="close">✕</button></div>`
      + `<div class="pp-dacts"><button class="pp-act${f.saved ? ' on' : ''}" data-ppact="save" data-ppkey="${esc(f.key)}">${f.saved ? '★ SAVED' : '☆ SAVE'}</button>`
      + `<button class="pp-act emu" data-ppact="emu" data-ppkey="${esc(f.key)}"${emu.ok ? '' : ' disabled title="' + esc(emu.reason) + '"'}>⇈ EMULATE</button>`
      + `<button class="pp-act" data-ppact="sub" data-ppkey="${esc(f.key)}">⇩ .SUB</button>${emu.ok ? '' : `<span class="pp-emunote">EMULATE off: ${esc(emu.reason)}</span>`}</div>`
      + (reps.length ? `<div class="pp-warn"><b>COUNTER ${reps.join(', ')} HEARD ON TWO PRESSES</b><span>A fob steps its counter on every press and never sends one twice. A repeat means a replayed or recorded signal, or a misread frame, so compare the rolling codes below.</span></div>` : '')
      + `<div class="pp-dash">${this.dashTile('BUTTON', `<span class="pp-bt ${p.btn}">${BTN_SVG[p.btn]}<b>${BTN_WORD[p.btn]}</b></span>`)}${this.dashTile('COUNTER', `<div class="pp-drums small">${this.drumsHtml(p.counter)}</div>`)}${this.dashTile('PRESSES', `<b class="pp-big">${f.presses.length}</b>`)}${this.dashTile('BITS', `<b class="pp-big">${p.bits}</b>`)}</div>`
      + `<div class="pp-sec"><p>THE KEY, BIT BY BIT</p>${this.traceHtml(p.code, d)}</div>`
      + `<div class="pp-sec"><p>EVERY PRESS</p>${this.pressesHtml(f)}</div>`
      + `<div class="pp-sec"><p>ROLLING CODE TIMELINE</p>${this.timelineHtml(f)}</div>`
      + (f.places.length ? `<div class="pp-sec"><p>HEARD AT</p><div class="pp-places">${f.places.slice().reverse().map(pl => `<div><b>${pl.lat.toFixed(5)}, ${pl.lon.toFixed(5)}</b><span>${clock(pl.t)}</span></div>`).join('')}</div></div>` : '')
      + `<div class="pp-sec"><p>READOUT</p><div class="pp-rows">${rows.map(([a, b]) => `<div><b>${esc(a)}</b><span>${esc(b)}</span></div>`).join('')}</div></div>`;
  }
  private dashTile(label: string, inner: string): string { return `<div class="pp-dtile"><small>${label}</small>${inner}</div>`; }

  private traceHtml(code: string, d: Record<string, unknown>): string {
    if (!code) return '<div class="pp-none">no raw key sent</div>';
    const kinds = segmentsOf(code, d), bits: number[] = [], bk: SegKind[] = [];
    for (let i = 0; i < code.length; i++) { const n = parseInt(code[i], 16) || 0; for (let b = 3; b >= 0; b--) { bits.push((n >> b) & 1); bk.push(kinds[i]); } }
    const W = 4, H = 30, n = bits.length, w = n * W;
    const runs: { k: SegKind; a: number; b: number }[] = [];
    bk.forEach((k, i) => { const r = runs[runs.length - 1]; if (r && r.k === k) r.b = i + 1; else runs.push({ k, a: i, b: i + 1 }); });
    const path = (a: number, b: number) => { let s = `M${a * W} ${bits[a] ? 4 : H}`; for (let i = a; i < b; i++) { const y = bits[i] ? 4 : H; s += ` V${y} H${(i + 1) * W}`; } return s; };
    const nib = [...code.toUpperCase()].map((c, i) => `<text x="${i * 4 * W + 2 * W}" y="${H + 12}" class="k-${kinds[i]}">${c}</text>`).join('');
    const svg = `<svg class="pp-trace" viewBox="-2 0 ${w + 4} ${H + 16}" preserveAspectRatio="none" style="min-width:${Math.min(w, 520)}px">`
      + runs.map(r => `<rect class="k-${r.k}" x="${r.a * W}" y="0" width="${(r.b - r.a) * W}" height="${H + 2}"/>`).join('')
      + runs.map((r, i) => `<path class="k-${r.k}" style="--i:${i}" d="${path(r.a, r.b)}"/>`).join('') + nib + '</svg>';
    const used = [...new Set(kinds)];
    return `<div class="pp-tracewrap">${svg}</div><div class="pp-legend">${used.map(k => `<span class="k-${k}"><i></i>${SEG_WORD[k]}</span>`).join('')}</div>`
      + `<div class="pp-note">${n} bits as received in hex (${Number(d.bits ?? n)} decoded). Each field is placed where its decoded value sits in the key; bits no field claims show as OTHER.</div>`;
  }

  private pressesHtml(f: Fob): string {
    return `<div class="pp-strip">${f.presses.slice().reverse().map((p, i, arr) => {
      const prev = arr[i + 1];
      const delta = p.counter !== null && prev?.counter != null ? p.counter - prev.counter : null;
      const dt = delta === null ? 'FIRST' : delta === 0 ? 'REPEAT' : `${delta > 0 ? '+' : ''}${delta}`;
      return `<div class="pp-pr${p.repeat ? ' rep' : ''}${delta !== null && delta < 0 ? ' back' : ''}"><span class="pp-bt mini ${p.btn}">${BTN_SVG[p.btn]}</span><b>${p.counter ?? '-'}</b><em>${dt}</em><small>${clock(p.t)}</small></div>`;
    }).join('')}</div>`;
  }

  private timelineHtml(f: Fob): string {
    const ps = f.presses.filter(p => p.counter !== null);
    if (ps.length < 2) return '<div class="pp-none">the timeline draws from the second press</div>';
    const t0 = ps[0].t, t1 = Math.max(ps[ps.length - 1].t, t0 + 1);
    const lo = Math.min(...ps.map(p => p.counter!)), hi = Math.max(...ps.map(p => p.counter!)), span = Math.max(hi - lo, 1);
    const W = 300, H = 90, x = (t: number) => 8 + (W - 16) * (t - t0) / (t1 - t0), y = (c: number) => H - 10 - (H - 22) * (c - lo) / span;
    const pts = ps.map(p => `${x(p.t).toFixed(1)},${y(p.counter!).toFixed(1)}`).join(' ');
    return `<div class="pp-tl"><svg viewBox="0 0 ${W} ${H}" preserveAspectRatio="none"><g class="g">${[0, 1, 2, 3].map(i => `<line x1="0" x2="${W}" y1="${12 + i * (H - 22) / 3}" y2="${12 + i * (H - 22) / 3}"/>`).join('')}</g>`
      + `<polyline class="ln" points="${pts}"/>${ps.map(p => `<circle class="${p.repeat ? 'rep' : p.btn}" cx="${x(p.t).toFixed(1)}" cy="${y(p.counter!).toFixed(1)}" r="${p.repeat ? 4 : 3}"/>`).join('')}</svg>`
      + `<div class="pp-tll"><span>${hi}</span><span>${lo}</span></div><div class="pp-tlx"><span>${clock(t0)}</span><span>${ps.length} presses · counter ${lo} to ${hi}</span><span>${clock(t1)}</span></div></div>`;
  }

  // ---- EMULATE -------------------------------------------------------------

  /** Whether a remote can be emulated, and if not, why - shown in the disabled button's caption. */
  private emulator(f: Fob): { ok: boolean; reason: string; protocol: string } {
    // whether an encoder exists; the transmit gate (txReason) is checked again when SEND is pressed, not here, so a
    // remote can be opened to see what it would send even before a HackRF is plugged in
    const b = this.buildPress(f, this.lastButtonValue(f), (this.lastCounter(f) ?? 0) + 1);
    if ('error' in b) return { ok: false, reason: b.error, protocol: '' };
    return { ok: true, reason: '', protocol: b.protocol };
  }

  private lastButtonValue(f: Fob): number {
    const bs = String(f.data.button ?? f.presses[f.presses.length - 1]?.button ?? '');
    const m = /^([0-9A-Fa-f]{1,2})/.exec(bs.replace(/^0x/i, ''));
    return m ? parseInt(m[1], 16) : 0;
  }
  private lastCounter(f: Fob): number | null { const c = f.presses[f.presses.length - 1]?.counter; return c ?? (f.data.counter !== undefined ? Number(f.data.counter) : null); }

  /** Build the next press for a remote and button, or say why it cannot. Counter is stepped on by the caller. */
  private buildPress(f: Fob, button: number, counter: number): { protocol: string; tx: PPTx } | { error: string } {
    const serial = parseInt(String(f.id || '0').replace(/^0x/i, ''), 16) || 0;
    // A PT2262 reading names its code as tri-state symbols (0, 1, F), 8 for the address and 4 for the data pins.
    // Each symbol is two bits on air (0 = 00, 1 = 11, F = 01), so the code is rebuilt from the symbols, never read
    // as hex. Its data pins are sent as heard.
    if (/pt2262/i.test(f.model)) {
      const tri = (String(f.id ?? '').trim() + String(f.data.button ?? f.presses[f.presses.length - 1]?.button ?? '').trim());
      if (!/^[01Ff]{12}$/.test(tri)) return { error: 'this PT2262 capture does not hold a full 12-symbol code' };
      let d = 0; for (const ch of tri) d = (d << 2) | (ch === '0' ? 0 : ch === '1' ? 3 : 1);
      return { protocol: 'Princeton', tx: princetonEncode(d >>> 4, d & 0xF) };
    }
    // Only the Princeton (EV1527-style) code goes out as Princeton. Came, Nice Flo, Linear, Faac, Holtek, SMC5326,
    // Clemsa, Gate TX and the doorbells each have their own frame, so sending them as Princeton would not be the same
    // remote; they stay receive only until each has its own encoder.
    if (/princeton/i.test(f.model)) {
      return { protocol: 'Princeton', tx: princetonEncode(serial & 0xFFFFF, button & 0xF) };
    }
    // KeeLoq: re-encrypt the hop with the manufacturer key (only when the capture named a known manufacturer)
    if (/keeloq/i.test(f.model)) {
      const man = String(f.data.manufacturer ?? '').trim();
      if (!man || /unknown/i.test(man)) return { error: 'KeeLoq needs the manufacturer key, and this capture matched none' };
      const mc = mfcodes.find(m => m.name === man);
      if (!mc) return { error: 'the manufacturer key for this KeeLoq remote is not in the keystore' };
      if (mc.type !== 1 && mc.type !== 2) return { error: 'this KeeLoq learning type is not supported for emulation yet' };
      const fix = ((BigInt(button & 0xF) << 28n) | BigInt(serial & 0x0FFFFFFF));
      const learned = keeloqLearnedKey(fix, mc.key, mc.type === 2 ? 'normal' : 'simple');
      return { protocol: 'KeeLoq', tx: keeloqEncode(serial & 0x0FFFFFFF, button & 0xF, counter & 0xFFFF, learned) };
    }
    // Security+ 1.0: re-send with the counter stepped on, when the fixed and rolling codes were recovered. The
    // decoder reports the rolling counter through a 32-bit reversal, so step it in the remote's own domain.
    if (/secplus.*1|security\+.*1|secplus_?v1/i.test(f.model)) {
      const fixed = Number(f.data.fixed), rolling = Number(f.data.rolling);
      if (!Number.isFinite(fixed) || !Number.isFinite(rolling)) return { error: 'Security+ 1.0 needs the fixed and rolling codes, not in this capture' };
      // the decoder reports the counter through a 32-bit reversal; the remote's own odometer is that reversed value,
      // which is what steps by one each press
      const nextState = (reverse32(rolling >>> 0) + 1) >>> 0;
      return { protocol: 'Secplus_v1', tx: secplusV1Encode(toBase3(nextState, 20), toBase3(fixed >>> 0, 20)) };
    }
    // Security+ 2.0: the same, built from the published obfuscation keyed by the counter
    if (/secplus.*2|security\+.*2|secplus_?v2/i.test(f.model)) {
      const fixed = f.data.fixed, rolling = Number(f.data.rolling);
      if (fixed === undefined || !Number.isFinite(rolling)) return { error: 'Security+ 2.0 needs the fixed and rolling codes, not in this capture' };
      return { protocol: 'Secplus_v2', tx: secplusV2Encode(BigInt(String(fixed)), (rolling + 1) >>> 0) };
    }
    // Star Line (KeeLoq): re-encrypt the hop with the manufacturer key the decode resolved (like the generic KeeLoq
    // branch), when the capture named a known manufacturer.
    if (f.family === 'key' && f.model === 'Star Line') {
      const man = String(f.data.mf ?? '').trim();
      if (!man || /unknown/i.test(man)) return { error: 'Star Line needs the manufacturer key, and this capture matched none' };
      const mc = mfcodes.find(m => m.name === man);
      if (!mc) return { error: 'the manufacturer key for this Star Line remote is not in the keystore' };
      if (mc.type !== 1 && mc.type !== 2) return { error: 'this Star Line learning type is not supported for emulation yet' };
      const fix = (((button & 0xFF) << 24) | (serial & 0x00FFFFFF)) >>> 0;
      const learned = keeloqLearnedKey(BigInt(fix), mc.key, mc.type === 2 ? 'normal' : 'simple');
      return { protocol: 'Star Line', tx: starLineEncode(serial & 0x00FFFFFF, button & 0xFF, counter & 0xFFFF, learned) };
    }
    // Fiat V1 (BCM Hitag2): resolve the fob's built-in known key from the captured authenticator, then re-encrypt.
    if (f.family === 'key' && f.model === 'Fiat V1') {
      return { protocol: f.model, tx: fiatV1Encode(serial, button & 0x0F, counter & 0x3FF, hexField(f.data, 'auth')) };
    }
    // Renault V1 (Hitag2): resolve the key from the captured hop against the known keys, then re-encrypt.
    if (f.family === 'key' && f.model === 'Renault V1') {
      return { protocol: f.model, tx: renaultV1Encode(serial, button & 0x0F, counter & 0x3FF, hexField(f.data, 'hop')) };
    }
    // PSA (Peugeot / Citroen): mode 0x23 re-encode. The captured Key1 (its byte 1 low nibble 0xA) and Key2 are
    // preserved so the decoder commits; only type 0x23 captures carry the decoded serial/counter to re-encode.
    if (f.family === 'key' && f.model === 'PSA') {
      const type = hexField(f.data, 'type');
      if (type !== 0x23) return { error: 'this PSA frame is a TEA (type 0x36) capture, whose serial and counter are not recovered, so a stepped press cannot be built' };
      const key1High = Number((BigInt('0x' + (String(f.data.code ?? '0').replace(/^0x/i, '') || '0')) >> 32n) & 0xFFFFFFFFn) >>> 0;
      // Preserve only Key1 bytes 0..1 (the decoder's commit gate); let the encoder pick a clean Key2 validation byte.
      return { protocol: f.model, tx: psaEncode(serial & 0xFFFFFF, button & 0x0F, counter & 0xFFFF, (hexField(f.data, 'crc') ?? 0) & 0xFF, key1High, 0) };
    }
    // car key fobs: re-encode the next press with its counter stepped on, where we have the encoder
    if (f.family === 'key') {
      const car = CAR_ENCODERS[f.model];
      if (car) return { protocol: f.model, tx: car.encode(serial, button & 0xFF, counter) };
      return { error: carDisabledReason(f.model) };
    }
    return { error: 'this remote has no encoder yet (receive only)' };
  }

  /**
   * Open the emulate card over the stage. It reuses the receiver's fob face: the LOCK / UNLOCK / TRUNK / PANIC
   * buttons (or a remote's own buttons) are the picker and light up the way RX lights the last press, the odometer
   * drums roll to the counter the next press will send, and the maker logo, serial, protocol and check chip read
   * like the tag. Rolling codes keep the desync warning; fixed codes get the replay note. SEND still hands off to
   * the Transmit app and its safety gate - nothing goes on air from here.
   */
  private openEmulate(key: string): void {
    const f = this.fobs.get(key); if (!f) return;
    this.emu = { key };
    const v = this.root; if (!v) return;
    const panel = v.querySelector<HTMLElement>('#pp-emu')!;
    const emu = this.emulator(f);
    const tx = this.host.txReason();
    const canSend = emu.ok && !tx;
    const p = f.presses[f.presses.length - 1];
    const status = !emu.ok ? emu.reason
      : tx ? tx
      : `ready to hand to Transmit, ${esc(emu.protocol)} at ${mhz(this.host.freq())}, sending needs a HackRF or radio`;
    const rolling = this.isRolling(f);
    const choices = this.buttonChoices(f);
    const curBtn = this.lastButtonValue(f);
    const car = f.family === 'key' ? CAR_ENCODERS[f.model] : undefined;
    const isFob = f.kind === 'car' && !!(car && Object.keys(car.buttons).length > 1);
    const cur = this.lastCounter(f);
    const hasCounter = cur !== null && Number.isFinite(cur);
    const next = (cur ?? 0) + 1;
    panel.hidden = false;
    panel.innerHTML = `<div class="pp-emubox">`
      + `<div class="pp-emuhead">${this.emblem(f.make, true)}<span class="pp-dt"><b>${esc(f.id || f.model)}</b><small>${esc(f.model)} · ${KIND_WORD[f.kind]} · NEXT PRESS</small></span>${p ? this.checkChip(p.check) : ''}<button class="chip" data-ppemu="close" aria-label="close">✕</button></div>`
      + (rolling
          ? `<div class="pp-warn big"><b>⚠ ROLLING CODE, THIS MAY DESYNC THE REMOTE</b><span>Sending the next press steps the counter on. If the real receiver does not hear this press, the real fob can be a step behind and may need several presses, or a re-sync, before it works again. Only do this with a receiver you own.</span></div>`
          : `<div class="pp-note emu">A fixed-code remote repeats the same code, so emulating it is a replay, with no counter to step.</div>`)
      + this.emuFaceHtml(choices, curBtn, isFob, rolling, hasCounter, cur, next)
      + `<div class="pp-emufoot"><span id="pp-emustat">${esc(status)}</span>`
      + `<button class="chip send" id="pp-emusend" data-ppemu="send"${canSend ? '' : ' disabled'}>⇈ SEND NEXT PRESS</button></div></div>`;
    (panel.querySelector('#pp-emusend') as HTMLElement | null)?.setAttribute('data-ppemubtnval', String(curBtn));
    // roll the drums forward: render at the current counter, then step to +1 so the odometer reads as moving on
    if (rolling && hasCounter) {
      const drums = panel.querySelector<HTMLElement>('#pp-emu-drums');
      if (drums) requestAnimationFrame(() => {
        const s = String(next).padStart(6, '0').slice(-6);
        const reels = drums.querySelectorAll<HTMLElement>('.pp-reel');
        if (reels.length === 6) [...s].forEach((ch, i) => reels[i].style.setProperty('--d', ch));
      });
    }
  }

  /**
   * The emulate face card: the fob graphic (its buttons are the picker) for a 4-button car fob, or a keypad of the
   * remote's own buttons otherwise, in the same lit-button style the receiver uses for the last press; beside it the
   * odometer drums for the counter the next press will send, and the rolling / fixed tell-tale.
   */
  private emuFaceHtml(choices: { val: number; label: string; btn: Btn }[], curVal: number, isFob: boolean, rolling: boolean, hasCounter: boolean, cur: number | null, next: number): string {
    const lit = (c: { val: number; label: string; btn: Btn }) =>
      `<button type="button" class="pp-fb ${c.btn}${c.val === curVal ? ' on lit' : ''}" data-ppemubtn="${c.val}">${BTN_SVG[c.btn]}<small>${esc(c.label)}</small></button>`;
    const picker = isFob
      ? `<div class="pp-fob"><i class="pp-ring"></i><div class="pp-fobbody">${choices.map(lit).join('')}</div></div>`
      : `<div class="pp-pad">${choices.map(lit).join('')}</div>`;
    const drumVal = hasCounter ? cur : null;
    const odoLabel = rolling && hasCounter ? 'NEXT COUNTER' : 'COUNTER';
    const odoWho = rolling && hasCounter ? `steps ${cur} to ${next}` : hasCounter ? `${cur}, sent as heard` : 'fixed code, no counter';
    return `<div class="pp-cluster emu">${picker}`
      + `<div class="pp-gauges"><div class="pp-odo"><small>${odoLabel}</small><div class="pp-drums" id="pp-emu-drums">${this.drumsHtml(drumVal)}</div><em>${esc(odoWho)}</em></div>`
      + `<div class="pp-tells"><span class="pp-tell ${rolling ? 'red' : 'amber'} on"><i></i>${rolling ? 'ROLLING' : 'FIXED'}</span><span class="pp-tell"><i></i>NEEDS RADIO</span></div></div></div>`;
  }
  /** Whether this remote is a rolling code (a stepping counter), which alone earns the desync warning. */
  private isRolling(f: Fob): boolean {
    if (f.family === 'key') return true;                               // every car-key fob here rolls
    if (/keeloq|secplus|security\+|hcs/i.test(f.model)) return true;  // KeeLoq and Security+ roll
    return f.presses.some(p => p.counter !== null && p.counter > 0);   // otherwise, only if a counter was seen
  }

  /**
   * The buttons to offer. A car fob shows the buttons that protocol supports (LOCK, UNLOCK, TRUNK, PANIC), with the
   * field value each sends; a garage, gate or fixed-code remote shows the button it was heard sending, by its own
   * decoded number or name, so nothing is offered that the remote never sends. The heard button is the default.
   */
  private buttonChoices(f: Fob): { val: number; label: string; btn: Btn }[] {
    const car = f.family === 'key' ? CAR_ENCODERS[f.model] : undefined;
    if (car && Object.keys(car.buttons).length) {
      return (['lock', 'unlock', 'trunk', 'panic'] as Btn[])
        .filter(b => car.buttons[b] !== undefined)
        .map(b => ({ val: car.buttons[b]!, label: BTN_WORD[b], btn: b }));
    }
    // garage / gate / fixed, and car protocols without an encoder: the button exactly as heard
    const heard = this.lastButtonValue(f);
    const txt = String(f.data.button ?? f.presses[f.presses.length - 1]?.button ?? '').trim();
    const label = txt && !/^0x?[0-9a-f]+$/i.test(txt) ? txt.toUpperCase() : `BUTTON ${heard}`;
    return [{ val: heard, label, btn: btnOf(txt) }];
  }

  private emuClick(e: Event): void {
    const t = e.target as HTMLElement;
    const btn = t.closest<HTMLElement>('[data-ppemubtn]');
    const act = t.closest<HTMLElement>('[data-ppemu]');
    const v = this.root; if (!v) return;
    const panel = v.querySelector<HTMLElement>('#pp-emu')!;
    if (btn) {
      panel.querySelectorAll('[data-ppemubtn]').forEach(b => b.classList.toggle('on', b === btn));
      btn.classList.remove('lit'); void btn.offsetWidth; btn.classList.add('lit');
      const send = panel.querySelector('#pp-emusend'); if (send) send.setAttribute('data-ppemubtnval', btn.dataset.ppemubtn!);
      return;
    }
    if (act?.dataset.ppemu === 'close' || t === panel) { this.closeEmu(); return; }
    if (act?.dataset.ppemu === 'send') this.sendEmulate();
  }

  private closeEmu(): void {
    const p = this.root?.querySelector<HTMLElement>('#pp-emu');
    if (p) p.hidden = true;
    this.emu = null;
  }

  /** Back out of whatever card is open (emulate, then detail, then map). Returns whether one closed. */
  private closeOverlays(): boolean {
    if (this.emu) { this.closeEmu(); return true; }
    if (this.sel) { this.sel = ''; this.map?.select(''); this.draw(true); return true; }
    if (this.mapOn) { this.setMap(false); return true; }
    return false;
  }

  private sendEmulate(): void {
    const v = this.root; if (!v || !this.emu) return;
    const f = this.fobs.get(this.emu.key); if (!f) return;
    const send = v.querySelector('#pp-emusend');
    const button = parseInt(send?.getAttribute('data-ppemubtnval') ?? '0', 10) || 0;
    const counter = (this.lastCounter(f) ?? 0) + 1;
    const built = this.buildPress(f, button, counter);
    const stat = v.querySelector('#pp-emustat');
    if ('error' in built) { if (stat) stat.textContent = built.error; return; }
    const reason = this.host.txReason();
    if (reason) { if (stat) stat.textContent = reason; return; }
    const sub = toSub(built.tx.pulses, this.host.freq(), built.tx.fsk, built.tx.shiftHz);
    this.host.emulate(sub, this.host.freq(), built.tx.fsk);
    if (stat) stat.textContent = `handed to Transmit · ${built.protocol} · press REPLAY there to send`;
    this.host.log(`ProtoPirate emulate: ${built.protocol} button 0x${button.toString(16)} counter ${counter} queued to Transmit`);
  }

  // ---- files ---------------------------------------------------------------

  /** Open a Flipper `.sub` (RAW pulses or a decoded key file) or an I/Q recording, decoding it into this list. */
  private async openFile(file: File): Promise<void> {
    try {
      const name = file.name;
      if (/\.sub$/i.test(name)) {
        const text = await file.text();
        const raw = parseSub(text);
        if (raw) { this.decodePulses(raw.pulses, raw.fsk, raw.freqHz, name); return; }
        this.openKeySub(text, name);
        return;
      }
      this.host.log(`ProtoPirate: ${name} is a recording - open it in the Analyzer, or save a .sub from it`);
    } catch (e) { this.host.log(`ProtoPirate: could not open ${file.name}: ${(e as Error).message}`); }
  }

  /**
   * RAW `.sub` pulses through the app's own key/remote decoders, each hit listed like one off the air. [live] marks a
   * burst straight off a receiver (the Evil Crow), which goes through the same gate the SDR path applies.
   */
  private decodePulses(pulses: number[], fsk: boolean, freqHz: number, name: string, live = false): void {
    let n = 0;
    const kd = new KeyDecoders((r: KeyReading) => { if (!live || this.livePass(r)) { this.ingestReading(r, freqHz, name); n++; } });
    kd.feedPulses(pulses, fsk);
    if (!live) { this.host.log(`ProtoPirate: ${name} decoded ${n} reading${n === 1 ? '' : 's'}`); this.draw(true); }
  }

  private ingestReading(r: KeyReading, hz: number, name: string): void {
    if (r.family !== 'key' && r.family !== 'remote') return;
    const data: Record<string, unknown> = { model: r.model, id: r.id, code: r.raw, bits: r.bits };
    for (const [k, val] of r.fields) data[k.toLowerCase().replace(/[^a-z0-9]+/g, '_')] = val;
    const key = `file:${name}/${r.family}/${r.model}/${r.id || r.raw}`;
    this.ingest(key, r.model, r.family, data, Date.now(), hz);
  }

  /** A decoded key `.sub` (Filetype: Flipper SubGhz Key File): read its protocol fields into a tag. */
  private openKeySub(text: string, name: string): void {
    const kv = new Map<string, string>();
    let lat: number | null = null, lon: number | null = null, freq = 433_920_000;
    for (const line of text.split(/\r?\n/)) {
      const i = line.indexOf(':'); if (i < 0) continue;
      const k = line.slice(0, i).trim(), v = line.slice(i + 1).trim();
      kv.set(k, v);
      if (k === 'Lat') lat = parseFloat(v); else if (k === 'Lon') lon = parseFloat(v); else if (k === 'Frequency') freq = +v || freq;
    }
    const proto = kv.get('Protocol') ?? 'Unknown';
    if (/raw/i.test(proto)) { this.host.log(`ProtoPirate: ${name} is RAW but carried no pulses`); return; }
    const family = /ford|kia|hyundai|honda|subaru|mazda|chrysler|fiat|renault|psa|vag|star ?line|scher|suzuki|mitsubishi|land ?rover/i.test(proto) ? 'key' : 'remote';
    const data: Record<string, unknown> = { model: proto };
    if (kv.has('Serial')) data.id = kv.get('Serial');
    if (kv.has('Sn')) data.id = kv.get('Sn');
    if (kv.has('Btn')) data.button = kv.get('Btn');
    if (kv.has('Cnt')) data.counter = parseInt(kv.get('Cnt')!, 16);
    if (kv.has('Key')) data.code = kv.get('Key');
    if (kv.has('Bit')) data.bits = Number(kv.get('Bit'));
    const key = `file:${name}/${family}/${proto}/${data.id ?? kv.get('Key') ?? name}`;
    const prevHere = this.host.here();
    this.ingest(key, proto, family, data, Date.now(), freq);
    const f = this.fobs.get(key);
    if (f && lat !== null && lon !== null) f.places.push({ lat, lon, t: Date.now() });
    void prevHere;
    this.host.log(`ProtoPirate: opened ${proto} from ${name}`);
    this.draw(true);
  }

  /** Export one remote as a Flipper `.sub` key file; downloads it. */
  private exportOne(key: string): void {
    const f = this.fobs.get(key); if (!f) return;
    this.download(`${f.make.replace(/\W+/g, '_')}_${f.id || 'remote'}.sub`, this.keySub(f));
  }
  /** Export every saved remote as a `.sub` key file each (bundled into one download per remote). */
  private exportSaved(): void {
    const saved = [...this.fobs.values()].filter(f => f.saved);
    if (!saved.length) { this.host.log('ProtoPirate: no saved remotes to export'); return; }
    for (const f of saved) this.download(`${f.make.replace(/\W+/g, '_')}_${f.id || 'remote'}.sub`, this.keySub(f));
    this.host.log(`ProtoPirate: exported ${saved.length} saved remote${saved.length === 1 ? '' : 's'} as .sub`);
  }
  /** A Flipper SubGhz Key File for a remote, with the protocol fields and a Lat/Lon when a place is known. */
  private keySub(f: Fob): string {
    const p = f.presses[f.presses.length - 1], d = f.data;
    const lines = ['Filetype: Flipper SubGhz Key File', 'Version: 1', `Frequency: ${Math.round(p?.hz || this.host.freq())}`, 'Preset: FuriHalSubGhzPresetOok650Async', `Protocol: ${f.model}`];
    if (p?.bits) lines.push(`Bit: ${p.bits}`);
    if (f.id) lines.push(`Serial: ${f.id}`);
    if (p?.button) lines.push(`Btn: ${p.button}`);
    if (p?.counter !== null && p?.counter !== undefined) lines.push(`Cnt: ${p.counter}`);
    if (p?.code) lines.push(`Key: ${p.code}`);
    for (const [k, v] of Object.entries(d)) if (!['model', 'id', 'button', 'counter', 'code', 'bits', 'key'].includes(k)) lines.push(`${k}: ${v}`);
    const pl = f.places[f.places.length - 1];
    if (pl) lines.push(`Lat: ${pl.lat.toFixed(6)}`, `Lon: ${pl.lon.toFixed(6)}`);
    return lines.join('\n') + '\n';
  }
  private download(name: string, text: string): void {
    try {
      const url = URL.createObjectURL(new Blob([text], { type: 'text/plain' }));
      const a = document.createElement('a'); a.href = url; a.download = name; a.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch (e) { this.host.log(`ProtoPirate: download failed: ${(e as Error).message}`); }
  }
}

/**
 * Re-centers a 2-FSK slicer's output: running means of the marks and the gaps (20 us to 2 ms, the last 16 of each)
 * and half their difference moved from the long side to the short. Tested on the recordings of two Land Rover keys
 * with 20 to 50 us of bias added each way: 14 of 14 frames decode, where the raw stream decodes none past 37 us.
 */
export function dutyTrim(): (us: number) => number {
  let mk = 0, gp = 0, nm = 0, ng = 0;
  return (us: number) => {
    const d = Math.abs(us);
    if (d >= 20 && d <= 2000) {
      if (us > 0) mk += (d - mk) / (nm < 16 ? ++nm : 16);
      else gp += (d - gp) / (ng < 16 ? ++ng : 16);
    }
    if (!nm || !ng || d > 2000) return us;
    const b = (mk - gp) / 2;
    return Math.sign(us) * Math.max(1, Math.round(us > 0 ? d - b : d + b));
  };
}
