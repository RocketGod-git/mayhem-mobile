/**
 * Silver Spring Networks utility mesh (902-928 MHz), our own decoder, worked out from recordings: two Mayhem
 * Analyzer sessions at 915 MHz (2026-12-18, 400 bursts, 274 frames that pass their check). Twin of Ssn.kt and
 * Ssn.swift.
 *
 * What the recordings show:
 * - 2-FSK at 100 kb/s on channels 300 kHz apart: channel c is at 902.3 + 0.3 c MHz (channel 43 is 915.2 MHz).
 * - An alternating preamble, then 18 BF. The frame starts on the last bit of that sync and is sent inverted, so its
 *   first bit (the top bit of the channel byte) is always 0.
 * - Header: the channel, then 3 reserved bits (always 0) and an 11-bit length. The payload and a CRC-32/MPEG-2 over
 *   it follow, both XORed with a keystream from an 8-bit shift register (taps 0x8E). Its seed is not sent, but each
 *   channel uses the same one every time (SEED_BY_CHANNEL); the rest are tried when that one fails, and only the CRC
 *   decides. The CRC does not cover the header, so a bit error in the channel byte passes it: 7 recorded frames name a
 *   channel (11, 56, 59, 104...) that disagrees with where they were heard, and in all 7 the seed matches where they
 *   were heard. So when the two disagree, the seed's channel is the one reported.
 * - Payload: a control byte (bit 0: a destination address follows, bit 1: a source address follows), the 8-byte
 *   EUI-64 addresses (all under Silver Spring's OUI 00:13:50), then records. A record's first bit picks its layout:
 *   0 is a link record (9-bit type, 7-bit length), 1 a network record (its top 5 bits are its type, so 16 and up; 11-bit length).
 * - Link record 6 means the payload ends in a second CRC-32 over everything before it (every one checks); link
 *   record 5 means a fragment of a longer message follows.
 * - Exchanges, from frames heard back to back in one burst: A sends B a short frame with both addresses
 *   (REQUEST), B answers A (CLEAR), A sends B a frame with a network record (DATA), and B answers A with a 1-byte
 *   link record 9 that reads as a signal level in dBm when signed (ACK, -77 to -97 here).
 * - Route adverts: a node broadcasts (source only) a network record 16 made of 44-byte entries. Each names a
 *   collector (bytes 20-27), the hop count to it (byte 1) and the neighbor it goes through (bytes 36-43). Those agree
 *   across nodes: a node that routes through a neighbor at 3 hops is itself at 4. Byte 31 stays fixed per collector
 *   and byte 33 drifts a little between adverts; both are shown as heard, unnamed.
 */

/** The seed each channel's frames were scrambled with in every recording. */
export const SSN_SEED_BY_CHANNEL: Record<number, number> = {
  36: 40, 38: 42, 39: 39, 40: 38, 41: 37, 42: 36, 43: 34, 44: 35, 45: 32, 46: 33, 48: 59, 49: 56,
};
/** The channel each seed belongs to (the table turned around). */
const CHANNEL_BY_SEED: Record<number, number> = Object.fromEntries(Object.entries(SSN_SEED_BY_CHANNEL).map(([c, s]) => [s, Number(c)]));
/** The highest channel inside 902-928 MHz. */
const MAX_CHANNEL = 85;
/** Silver Spring Networks' OUI, the first three bytes of every address heard. */
export const SSN_OUI = '001350';
/** Bit rate, and the channel plan. */
export const SSN_BAUD = 100_000;
export const ssnChannelMhz = (c: number): number => Math.round((902.3 + 0.3 * c) * 10) / 10;

/** The preamble's last 16 bits and the sync, as sent. */
const SYNC = 0xAAAA18BF;
const MAX_PAYLOAD = 2047;

export interface SsnRecord { net: boolean; type: number; value: Uint8Array }
export interface SsnRoute {
  /** The collector this route reaches, its hop count, and the neighbor it goes through (EUI-64, hex). */
  collector: string; hops: number; via: string;
  /** Entry bytes 31 and 33, unnamed: 31 is fixed per collector, 33 drifts between adverts. */
  b31: number; b33: number;
}
export type SsnKind = 'REQUEST' | 'CLEAR' | 'DATA' | 'ACK' | 'ROUTES' | 'FRAME';
export interface SsnFrame {
  channel: number; mhz: number; seed: number;
  /** The payload as checked (without its CRC). */
  psdu: Uint8Array;
  control: number;
  to: string; from: string;
  records: SsnRecord[];
  /** Bytes after the last record that parses (a fragment's tail). */
  rest: number;
  /** A trailing inner CRC-32 (link record 6): true when it checks, null when there is none. */
  innerOk: boolean | null;
  routes: SsnRoute[];
  /** Link record 9 as a signed byte, link record 4's 16 bits. */
  level: number | null; seq: number | null;
  kind: SsnKind;
}

const hex = (b: Uint8Array, from = 0, n = b.length - from): string => {
  let s = '';
  for (let i = 0; i < n; i++) s += b[from + i].toString(16).padStart(2, '0');
  return s;
};

/** CRC-32/MPEG-2: polynomial 04C11DB7, register all ones, most significant bit first, nothing XORed at the end. */
const CRC_TABLE = (() => {
  const t = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i << 24;
    for (let k = 0; k < 8; k++) c = c & 0x80000000 ? (c << 1) ^ 0x04C11DB7 : c << 1;
    t[i] = c >>> 0;
  }
  return t;
})();
export function ssnCrc32(b: Uint8Array, from: number, n: number): number {
  let c = 0xFFFFFFFF;
  for (let i = 0; i < n; i++) c = ((c << 8) ^ CRC_TABLE[((c >>> 24) ^ b[from + i]) & 0xFF]) >>> 0;
  return c >>> 0;
}
const be32 = (b: Uint8Array, at: number) => ((b[at] << 24) | (b[at + 1] << 16) | (b[at + 2] << 8) | b[at + 3]) >>> 0;

/** The keystream for a seed, made once and kept (long enough for the longest frame). */
const STREAMS = new Map<number, Uint8Array>();
function keystream(seed: number): Uint8Array {
  let s = STREAMS.get(seed);
  if (s) return s;
  s = new Uint8Array(MAX_PAYLOAD + 4);
  let reg = seed & 0xFF;
  for (let i = 0; i < s.length; i++) {
    let byte = 0;
    for (let k = 0; k < 8; k++) {
      byte = (byte << 1) | (reg >> 7);
      let p = reg & 0x8E; p ^= p >> 4; p ^= p >> 2; p ^= p >> 1;
      reg = ((reg << 1) | (p & 1)) & 0xFF;
    }
    s[i] = byte;
  }
  STREAMS.set(seed, s);
  return s;
}

/** The seeds to try for a channel: its own first, then every other. */
function seedOrder(channel: number): number[] {
  const own = SSN_SEED_BY_CHANNEL[channel];
  const out = own ? [own] : [];
  for (let s = 1; s < 256; s++) if (s !== own) out.push(s);
  return out;
}

/** Read a payload (control byte onward) into its parts. Null when it is too short to hold its own addresses. */
export function ssnParse(psdu: Uint8Array, channel = -1, seed = 0): SsnFrame | null {
  if (psdu.length < 1) return null;
  const control = psdu[0];
  let at = 1, to = '', from = '';
  if (control & 1) { if (at + 8 > psdu.length) return null; to = hex(psdu, at, 8); at += 8; }
  if (control & 2) { if (at + 8 > psdu.length) return null; from = hex(psdu, at, 8); at += 8; }
  const records: SsnRecord[] = [];
  let checkMarker = false, fragment = false;
  while (at + 2 <= psdu.length) {
    // after record 6, the last 4 bytes are the inner CRC, not a record
    if (checkMarker && psdu.length - at === 4) break;
    const h = (psdu[at] << 8) | psdu[at + 1];
    const net = (h & 0x8000) !== 0;
    const type = net ? (h >> 11) & 0x1F : h >> 7;
    const len = net ? h & 0x07FF : h & 0x7F;
    if (at + 2 + len > psdu.length) break;
    records.push({ net, type, value: psdu.slice(at + 2, at + 2 + len) });
    at += 2 + len;
    if (!net && type === 6) checkMarker = true;
    if (!net && type === 5) { fragment = true; break; }
  }
  let rest = psdu.length - at, innerOk: boolean | null = null;
  if (checkMarker && !fragment && rest === 4) { innerOk = ssnCrc32(psdu, 0, at) === be32(psdu, at); rest = 0; }

  const routes: SsnRoute[] = [];
  for (const r of records) {
    if (!r.net || r.type !== 16 || r.value.length % 44 !== 0) continue;
    for (let k = 0; k + 44 <= r.value.length; k += 44) {
      const e = r.value;
      if (e[k] !== 0x21 || e[k + 2] !== 0x10) continue;
      routes.push({ collector: hex(e, k + 20, 8), hops: e[k + 1], via: hex(e, k + 36, 8), b31: e[k + 31], b33: e[k + 33] });
    }
  }
  const link = (t: number) => records.find(r => !r.net && r.type === t);
  const l9 = link(9), l4 = link(4);
  const level = l9 && l9.value.length === 1 ? (l9.value[0] << 24) >> 24 : null;
  const seq = l4 && l4.value.length === 2 ? (l4.value[0] << 8) | l4.value[1] : null;
  const hasNet = records.some(r => r.net);
  const onlyLink = (types: number[]) => records.length > 0 && records.every(r => !r.net && types.includes(r.type));
  const addr = control & 3;
  let kind: SsnKind = 'FRAME';
  if (routes.length && addr === 2) kind = 'ROUTES';
  else if (hasNet && to) kind = 'DATA';
  else if (addr === 3 && onlyLink([2, 8])) kind = 'REQUEST';
  else if (addr === 1 && onlyLink([9])) kind = 'ACK';
  else if (addr === 1 && onlyLink([2])) kind = 'CLEAR';
  return { channel, mhz: channel >= 0 ? ssnChannelMhz(channel) : 0, seed, psdu, control, to, from, records, rest, innerOk, routes, level, seq, kind };
}

/**
 * Every frame in a row of bits, either polarity. `bit(i)` reads bit i of `n`. A frame counts only when its CRC
 * checks with some seed.
 */
export function ssnFrames(bit: (i: number) => number, n: number): SsnFrame[] {
  const out: SsnFrame[] = [];
  for (const inv of [0, 1]) {
    let w = 0;
    for (let i = 0; i < n; i++) {
      w = ((w << 1) | (bit(i) ^ inv)) >>> 0;
      if (i < 31 || w !== SYNC) continue;
      // the frame starts on the sync's last bit, inverted
      const start = i;
      const byteAt = (k: number) => {
        let v = 0;
        for (let b = 0; b < 8; b++) v = (v << 1) | (1 ^ inv ^ bit(start + 8 * k + b));
        return v;
      };
      const avail = Math.floor((n - start) / 8);
      if (avail < 3 + 1 + 4) continue;
      const channel = byteAt(0), h1 = byteAt(1);
      if (h1 & 0xF8) continue;
      const len = ((h1 & 7) << 8) | byteAt(2);
      if (len < 1 || 3 + len + 4 > avail) continue;
      const raw = new Uint8Array(len + 4);
      for (let k = 0; k < raw.length; k++) raw[k] = byteAt(3 + k);
      const buf = new Uint8Array(len + 4);
      for (const seed of seedOrder(channel)) {
        const ks = keystream(seed);
        for (let k = 0; k < buf.length; k++) buf[k] = raw[k] ^ ks[k];
        if (ssnCrc32(buf, 0, len) !== be32(buf, len)) continue;
        const ch = SSN_SEED_BY_CHANNEL[channel] === seed ? channel : CHANNEL_BY_SEED[seed] ?? (channel <= MAX_CHANNEL ? channel : -1);
        const f = ssnParse(buf.slice(0, len), ch, seed);
        if (f) { out.push(f); i = start + 8 * (3 + len + 4) - 1; w = 0; }
        break;
      }
    }
  }
  return out;
}

/**
 * Every frame in a burst's samples (interleaved I and Q, any scale), at `rate` samples a second with the burst near
 * the middle. The rtl_433-style pulse path reads these frames poorly at the 250 kHz channels the apps cut (2.5
 * samples a bit), so this works on the samples: the FM discriminator, its slow drift (the carrier's error) taken out
 * with a running mean, then each bit integrated over its middle 60% at 10 phases a bit, each phase read for frames.
 * On the two recorded sessions it finds 241 frames, where the reference demodulator found 218 (all but one of them).
 */
export function ssnDemod(iq: ArrayLike<number>, n: number, rate: number): SsnFrame[] {
  const sps = rate / SSN_BAUD;
  if (n < 64 || sps < 2 || sps > 40) return [];
  const d = new Float32Array(n);
  for (let k = 1; k < n; k++) {
    const i0 = iq[2 * k - 2], q0 = iq[2 * k - 1], i1 = iq[2 * k], q1 = iq[2 * k + 1];
    d[k] = Math.atan2(q1 * i0 - i1 * q0, i1 * i0 + q1 * q0);
  }
  // the running mean over about 40 bits, taken out
  const half = Math.max(8, Math.round(20 * sps));
  const pre = new Float64Array(n + 1);
  for (let k = 0; k < n; k++) pre[k + 1] = pre[k] + d[k];
  const y = new Float32Array(n);
  for (let k = 0; k < n; k++) {
    const a = Math.max(0, k - half), b = Math.min(n, k + half + 1);
    y[k] = d[k] - (pre[b] - pre[a]) / (b - a);
  }
  // a sample position read between samples (the discriminator is linear enough at this rate)
  const at = (x: number) => { const i = Math.floor(x), f = x - i; return i + 1 < n ? y[i] * (1 - f) + y[i + 1] * f : y[n - 1]; };
  const out: SsnFrame[] = [], seen = new Set<string>();
  const nbits = Math.floor((n - 2) / sps) - 1;
  const bits = new Uint8Array(Math.max(0, nbits));
  for (let p = 0; p < 10; p++) {
    const off = 1 + sps * p / 10;
    for (let k = 0; k < nbits; k++) {
      let s = 0;
      for (let j = 0; j < 6; j++) s += at(off + sps * (k + 0.2 + 0.12 * j));
      bits[k] = s > 0 ? 1 : 0;
    }
    for (const f of ssnFrames(i => bits[i], nbits)) {
      const key = hex(f.psdu);
      if (!seen.has(key)) { seen.add(key); out.push(f); }
    }
  }
  return out;
}

/** An address as the screen shows it: the part after Silver Spring's OUI, upper case. */
export function ssnShort(eui: string): string {
  return (eui.startsWith(SSN_OUI) ? eui.slice(6) : eui).toUpperCase();
}

/** One record as text: L or N, its type, then its value in hex (or its length past 8 bytes). */
export function ssnRecordText(r: SsnRecord): string {
  const v = r.value.length > 8 ? `(${r.value.length} bytes)` : hex(r.value).toUpperCase();
  return `${r.net ? 'N' : 'L'}${r.type}${v ? ' ' + v : ''}`;
}

/** A route as text: collector, hops, the neighbor it goes through. */
export function ssnRouteText(r: SsnRoute): string {
  return `${ssnShort(r.collector)} in ${r.hops} hop${r.hops === 1 ? '' : 's'} via ${ssnShort(r.via)}`;
}

/**
 * A frame as the decoder list reports it (the Analyzer, Devices' history, the shared test fixtures): flat fields,
 * the routes and records as text, and the whole payload as hex so nothing is lost.
 */
export function ssnData(f: SsnFrame): { model: string; [key: string]: unknown } {
  const out: { model: string; [key: string]: unknown } = { model: 'SilverSpring-Mesh', type: 'Meter', kind: f.kind, channel: f.channel, mhz: f.mhz };
  if (f.to) out.to = f.to;
  if (f.from) out.from = f.from;
  if (f.routes.length) out.routes = f.routes.map(ssnRouteText).join(', ');
  if (f.level !== null) out.level_dBm = f.level;
  if (f.seq !== null) out.sequence = f.seq;
  out.records = f.records.map(ssnRecordText).join(' · ') + (f.rest ? ` +${f.rest} bytes` : '');
  if (f.innerOk !== null) out.inner_crc = f.innerOk ? 'ok' : 'bad';
  out.seed = f.seed;
  out.len = f.psdu.length;
  out.data = hex(f.psdu);
  out.mic = 'CRC';
  return out;
}

// ---------------------------------------------------------------------------
// The network: every node, who talks to whom, and the routes to the collectors
// ---------------------------------------------------------------------------

export interface SsnNodeRoute { collector: string; hops: number; via: string; b31: number; b33: number; at: number }
export interface SsnNode {
  eui: string;
  /** Address bytes 4 and 5, which split the nodes into families (0501, 0100, FFFE...). */
  family: string;
  /** COLLECTOR when a route names it as one, RELAY when another node's route goes through it, else NODE. */
  role: 'COLLECTOR' | 'RELAY' | 'NODE';
  sent: number; got: number;
  lastSeen: number; mhz: number;
  /** Its own adverts, one per collector. */
  routes: SsnNodeRoute[];
  /** Nodes whose routes go through it. */
  carries: number;
  last: string;
}
export interface SsnLink { from: string; to: string; frames: number; last: SsnKind }
export interface SsnNet { nodes: SsnNode[]; links: SsnLink[]; collectors: string[]; frames: number; channels: number[]; kinds: Partial<Record<SsnKind, number>> }

/** Everything heard from the mesh, kept across frames. One network: nothing on the air names it. */
export class SsnNets {
  private nodes = new Map<string, SsnNode>();
  private links = new Map<string, SsnLink>();
  private frames = 0;
  private channels = new Set<number>();
  private kinds: Partial<Record<SsnKind, number>> = {};

  clear(): void { this.nodes.clear(); this.links.clear(); this.frames = 0; this.channels.clear(); this.kinds = {}; }
  get size(): number { return this.nodes.size; }

  private node(eui: string): SsnNode {
    let n = this.nodes.get(eui);
    if (!n) {
      n = { eui, family: eui.length === 16 ? eui.slice(6, 10).toUpperCase() : '', role: 'NODE', sent: 0, got: 0, lastSeen: 0, mhz: 0, routes: [], carries: 0, last: '' };
      this.nodes.set(eui, n);
    }
    return n;
  }

  /** Add one frame heard at `wall` (ms). */
  add(f: SsnFrame, wall: number): SsnNet {
    this.frames++;
    if (f.channel >= 0) this.channels.add(f.channel);
    this.kinds[f.kind] = (this.kinds[f.kind] ?? 0) + 1;
    const seen = (n: SsnNode) => { n.lastSeen = wall; n.mhz = f.mhz; };
    if (f.from) { const s = this.node(f.from); s.sent++; s.last = f.kind; seen(s); }
    if (f.to) { const d = this.node(f.to); d.got++; seen(d); }
    if (f.from && f.to) {
      const key = `${f.from}>${f.to}`;
      const l = this.links.get(key) ?? { from: f.from, to: f.to, frames: 0, last: f.kind };
      l.frames++; l.last = f.kind; this.links.set(key, l);
    }
    if (f.kind === 'ROUTES' && f.from) {
      const s = this.node(f.from);
      for (const r of f.routes) {
        const i = s.routes.findIndex(x => x.collector === r.collector);
        const nr: SsnNodeRoute = { ...r, at: wall };
        if (i >= 0) s.routes[i] = nr; else s.routes.push(nr);
        this.node(r.collector); this.node(r.via);
      }
      s.routes.sort((a, b) => a.collector.localeCompare(b.collector));
    }
    return this.snapshot();
  }

  snapshot(): SsnNet {
    const collectors = new Set<string>(), carried = new Map<string, Set<string>>();
    for (const n of this.nodes.values()) for (const r of n.routes) {
      collectors.add(r.collector);
      const c = carried.get(r.via) ?? new Set<string>(); c.add(n.eui); carried.set(r.via, c);
    }
    const hops = (n: SsnNode) => n.routes.length ? Math.min(...n.routes.map(r => r.hops)) : 99;
    const nodes = [...this.nodes.values()].map(n => {
      const role: SsnNode['role'] = collectors.has(n.eui) ? 'COLLECTOR' : carried.has(n.eui) ? 'RELAY' : 'NODE';
      return { ...n, role, carries: carried.get(n.eui)?.size ?? 0, routes: n.routes.map(r => ({ ...r })) };
    }).sort((a, b) => {
      const rank = (x: SsnNode) => (x.role === 'COLLECTOR' ? 0 : x.role === 'RELAY' ? 1 : 2);
      return rank(a) - rank(b) || hops(a) - hops(b) || b.sent + b.got - (a.sent + a.got) || a.eui.localeCompare(b.eui);
    });
    return {
      nodes, links: [...this.links.values()].map(l => ({ ...l })).sort((a, b) => b.frames - a.frames || a.from.localeCompare(b.from) || a.to.localeCompare(b.to)),
      collectors: [...collectors].sort(), frames: this.frames, channels: [...this.channels].sort((a, b) => a - b), kinds: { ...this.kinds },
    };
  }
}

/** One line of the route tree: how deep it sits, the address, and what is known of it. */
export interface SsnTreeRow { depth: number; label: string; note: string }

/**
 * The routes as a tree, one per collector: under each node, the nodes whose adverts go through it. A neighbor that
 * other nodes route through but whose own advert was not heard sits straight under the collector, with the hop
 * count its followers imply. Only what adverts said: nodes with no advert of their own are not placed.
 */
export function ssnTree(nodes: SsnNode[]): SsnTreeRow[] {
  const rows: SsnTreeRow[] = [];
  const collectors = [...new Set(nodes.flatMap(n => n.routes.map(r => r.collector)))].sort();
  for (const c of collectors) {
    const route = new Map<string, { hops: number; via: string }>();
    for (const n of nodes) for (const r of n.routes) if (r.collector === c) route.set(n.eui, { hops: r.hops, via: r.via });
    const kids = new Map<string, string[]>();
    for (const [eui, r] of route) { const k = kids.get(r.via) ?? []; k.push(eui); kids.set(r.via, k); }
    for (const k of kids.values()) k.sort((a, b) => (route.get(a)!.hops - route.get(b)!.hops) || a.localeCompare(b));
    // neighbors routed through whose own route was not heard: placed under the collector
    const gaps = [...kids.keys()].filter(v => v !== c && !route.has(v)).sort();
    const reach = route.size;
    rows.push({ depth: 0, label: ssnShort(c), note: `collector · ${reach} node${reach === 1 ? ' advertises' : 's advertise'} a route to it` });
    const seen = new Set<string>([c]);
    const walk = (eui: string, depth: number) => {
      for (const k of kids.get(eui) ?? []) {
        if (seen.has(k)) continue;
        seen.add(k);
        const h = route.get(k)!.hops;
        rows.push({ depth, label: ssnShort(k), note: `${h} hop${h === 1 ? '' : 's'}` });
        walk(k, depth + 1);
      }
    };
    walk(c, 1);
    for (const g of gaps) {
      if (seen.has(g)) continue;
      seen.add(g);
      const below = (kids.get(g) ?? []).map(k => route.get(k)!.hops);
      const h = Math.min(...below) - 1;
      rows.push({ depth: 1, label: ssnShort(g), note: `${h} hop${h === 1 ? '' : 's'}, by its neighbors (its own advert not heard)` });
      walk(g, 2);
    }
  }
  return rows;
}
