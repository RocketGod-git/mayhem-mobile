/**
 * The 2.4 GHz census: every Wi-Fi network, Wi-Fi client and 802.15.4 network and node heard, built from decoded
 * frames. The same model runs on every platform (core/wlan/WlanModel.kt, WlanModel.swift). Encrypted payloads are
 * counted and named, never read.
 */
import { isGroupMac, isRandomMac, parseMac, parseWps, rates, security, phyGen, ssidOf, vendorIeName, type MacFrame } from './mac.js';
import { zbParseMac, zbUpper, type ZbMac } from './zigbee.js';

/** Wi-Fi channel number of a center frequency: 2.4 GHz (1..14) or 5 GHz (32..177), else 0. */
export function wifiChannel(hz: number): number {
  const mhz = Math.round(hz / 1e6);
  if (mhz === 2484) return 14;
  if (mhz >= 2412 && mhz <= 2472) {
    const c = (mhz - 2407) / 5;
    return Number.isInteger(c) && c >= 1 && c <= 13 ? c : 0;
  }
  // 5 GHz: channel = (center - 5000) / 5 (ch 36 = 5180, ch 165 = 5825)
  if (mhz >= 5160 && mhz <= 5885) {
    const c = (mhz - 5000) / 5;
    return Number.isInteger(c) ? c : 0;
  }
  return 0;
}
/** Center frequency of a Wi-Fi channel: 2.4 GHz for 1..14, 5 GHz for 32 and up. */
export const wifiCenter = (ch: number): number =>
  ch === 14 ? 2484e6 : ch <= 14 ? (2407 + 5 * ch) * 1e6 : (5000 + 5 * ch) * 1e6;
export const zbCenter = (ch: number): number => (2405 + 5 * (ch - 11)) * 1e6;

export interface WifiNet {
  bssid: string;
  /** '' = hidden */
  ssid: string;
  /** the channel the beacon says (DS Parameter Set), or the one it was heard on */
  ch: number;
  security: string;
  gen: string;
  rates: number[];
  country: string;
  vendorIes: string[];
  wps?: { manufacturer?: string; model?: string; modelNo?: string; serial?: string; deviceName?: string; deviceType?: string; configured?: boolean };
  beaconTu: number;
  beacons: number;
  probeResps: number;
  /** data frames to or from it, and how many were encrypted */
  data: number;
  dataProtected: number;
  clients: string[];
  /** strongest and latest SNR, dB */
  snr: number;
  phy: string;
  first: number;
  last: number;
  random: boolean;
}

export interface WifiClient {
  mac: string;
  random: boolean;
  /** SSIDs it probed for ('' = any network) */
  probes: string[];
  probeCount: number;
  /** the BSSID it talks to, when seen in data or association frames */
  bssid: string;
  frames: Record<string, number>;
  dataProtected: number;
  snr: number;
  ch: number;
  first: number;
  last: number;
}

export interface ZbNode {
  /** the PAN's key (`${ch}/${pan}`) */
  panKey: string;
  /** short address (4 hex) or extended (16 hex) */
  addr: string;
  /** the other form, when a frame linked them */
  alt: string;
  pan: number;
  frames: Record<string, number>;
  secured: number;
  snr: number;
  first: number;
  last: number;
  /** a coordinator (sends beacons) */
  coordinator: boolean;
}

export interface ZbPan {
  /** `${ch}/${pan}` */
  key: string;
  ch: number;
  pan: number;
  /** Zigbee / Thread / 6LoWPAN / proprietary... */
  stack: string;
  frames: number;
  secured: number;
  types: Record<string, number>;
  nodes: string[];
  snr: number;
  first: number;
  last: number;
  /** the payload bytes of the latest frame, hex (only for frames without MAC security) */
  sample: string;
}

export interface WlanStats {
  wifiFrames: number;
  wifiBad: number;
  zbFrames: number;
  zbBad: number;
  bursts: number;
  skipped: number;
  /** milliseconds of processing per second of samples */
  cpuMs: number;
  zbCpuMs: number;
  /** buffers the 802.15.4 worker could not keep up with */
  zbDropped: number;
  /** where 802.15.4 runs: 1 its own worker, 0 inline, -1 its worker failed */
  zbWorker: number;
  ht: number;
  cck: number;
}

export interface WlanSnap {
  nets: WifiNet[];
  clients: WifiClient[];
  pans: ZbPan[];
  nodes: ZbNode[];
  stats: WlanStats;
  log: string[];
}

const bump = (r: Record<string, number>, k: string): void => { r[k] = (r[k] ?? 0) + 1; };
const addUniq = (a: string[], v: string, max = 64): void => { if (!a.includes(v) && a.length < max) a.push(v); };
const MAX_LOG = 300;

export class WlanModel {
  readonly nets = new Map<string, WifiNet>();
  readonly clients = new Map<string, WifiClient>();
  readonly pans = new Map<string, ZbPan>();
  readonly nodes = new Map<string, ZbNode>();
  readonly log: string[] = [];
  version = 0;
  constructor(private readonly now: () => number = Date.now) {}

  clear(): void { this.nets.clear(); this.clients.clear(); this.pans.clear(); this.nodes.clear(); this.log.length = 0; this.version++; }

  private line(s: string): void {
    const t = new Date(this.now()).toTimeString().slice(0, 8);
    this.log.unshift(`${t} ${s}`);
    if (this.log.length > MAX_LOG) this.log.length = MAX_LOG;
  }

  /** A Wi-Fi frame with a good FCS heard on Wi-Fi channel `ch`. Returns the parsed header. */
  wifi(psdu: Uint8Array, ch: number, snrDb: number, phy: string): MacFrame | null {
    const f = parseMac(psdu);
    if (!f) return null;
    const now = this.now();
    this.version++;
    if (f.type === 0 && (f.subtype === 8 || f.subtype === 5) && f.a3) this.beacon(f, ch, snrDb, phy, now);
    else if (f.type === 0 && f.subtype === 4 && f.a2) this.probe(f, ch, snrDb, now);
    else if (f.type === 2 && f.a2) this.data(f, ch, snrDb, now);
    else if (f.type === 0 && f.a2 && f.a3) this.mgmt(f, ch, snrDb, now);
    return f;
  }

  private beacon(f: MacFrame, ch: number, snr: number, phy: string, now: number): void {
    const bssid = f.a3!;
    let n = this.nets.get(bssid);
    const ies = f.ies ?? [];
    const ds = ies.find(e => e.id === 3)?.data;
    if (!n) {
      n = { bssid, ssid: '', ch: ds?.[0] ?? ch, security: '', gen: '', rates: [], country: '', vendorIes: [], beaconTu: 0, beacons: 0, probeResps: 0, data: 0, dataProtected: 0, clients: [], snr, phy, first: now, last: now, random: isRandomMac(bssid) };
      this.nets.set(bssid, n);
    }
    const ssid = ssidOf(f) ?? '';
    // a hidden network sends an empty or zeroed SSID; a probe response may name it
    if (ssid && !/^\s*$/.test(ssid)) { if (n.ssid !== ssid) { if (!n.ssid) this.line(`NET ${ssid} ${bssid} ch ${n.ch}`); n.ssid = ssid; } }
    else if (!n.beacons && !n.probeResps) this.line(`NET (hidden) ${bssid} ch ${n.ch}`);
    if (ds) n.ch = ds[0];
    n.security = security(f); n.gen = phyGen(f);
    n.rates = [...new Set(ies.filter(e => e.id === 1 || e.id === 50).flatMap(e => rates(e.data)))].sort((a, b) => a - b);
    const cc = ies.find(e => e.id === 7)?.data;
    if (cc && cc.length >= 2) n.country = String.fromCharCode(cc[0], cc[1]).replace(/[^A-Z]/g, '');
    for (const e of ies) if (e.id === 221) addUniq(n.vendorIes, vendorIeName(e.data), 24);
    const wpsIe = ies.find(e => e.id === 221 && e.data.length > 4 && e.data[0] === 0 && e.data[1] === 0x50 && e.data[2] === 0xF2 && e.data[3] === 4);
    if (wpsIe) {
      const w = parseWps(wpsIe.data);
      n.wps = { ...(n.wps ?? {}), ...strip({ manufacturer: w.manufacturer, model: w.model, modelNo: w.modelNo, serial: w.serial, deviceName: w.deviceName, deviceType: w.deviceType }) };
      if (w.state !== undefined) n.wps.configured = w.state === 2;
    }
    n.beaconTu = f.beaconTu ?? n.beaconTu;
    if (f.subtype === 8) n.beacons++; else n.probeResps++;
    n.snr = snr; n.phy = phy; n.last = now;
  }

  private probe(f: MacFrame, ch: number, snr: number, now: number): void {
    const c = this.client(f.a2!, ch, snr, now);
    const s = ssidOf(f) ?? '';
    const ssid = /^\s*$/.test(s) ? '' : s;
    if (!c.probes.includes(ssid)) { c.probes.push(ssid); this.line(`PROBE ${c.mac}${c.random ? ' (random)' : ''} ${ssid ? `for "${ssid}"` : 'for any network'}`); }
    c.probeCount++;
    bump(c.frames, 'probe');
  }

  private client(mac: string, ch: number, snr: number, now: number): WifiClient {
    let c = this.clients.get(mac);
    if (!c) { c = { mac, random: isRandomMac(mac), probes: [], probeCount: 0, bssid: '', frames: {}, dataProtected: 0, snr, ch, first: now, last: now }; this.clients.set(mac, c); }
    c.snr = snr; c.ch = ch; c.last = now;
    return c;
  }

  private data(f: MacFrame, ch: number, snr: number, now: number): void {
    // to the AP: a1 = BSSID, a2 = station; from the AP: a1 = station, a2 = BSSID; no DS bits: a3 = BSSID
    let bssid = '', sta = '';
    if (f.toDs && !f.fromDs) { bssid = f.a1; sta = f.a2!; }
    else if (f.fromDs && !f.toDs) { bssid = f.a2!; sta = f.a1; }
    else if (!f.toDs && !f.fromDs) { bssid = f.a3 ?? ''; sta = f.a2 === bssid ? f.a1 : f.a2!; }
    else return; // WDS / mesh: four addresses
    const net = this.nets.get(bssid);
    if (net) { net.data++; if (f.protected) net.dataProtected++; net.last = now; }
    if (!sta || isGroupMac(sta) || sta === bssid) return;
    const c = this.client(sta, ch, f.a2 === sta ? snr : this.clients.get(sta)?.snr ?? snr, now);
    if (bssid && c.bssid !== bssid) { c.bssid = bssid; if (net) addUniq(net.clients, sta); }
    bump(c.frames, f.name);
    if (f.protected) c.dataProtected++;
  }

  private mgmt(f: MacFrame, ch: number, snr: number, now: number): void {
    // association, authentication and friends between a station and an AP
    const bssid = f.a3!, from = f.a2!, to = f.a1;
    const sta = from === bssid ? to : from;
    if (isGroupMac(sta)) return;
    const c = this.client(sta, ch, snr, now);
    bump(c.frames, f.name);
    if (f.name === 'assoc-req' || f.name === 'reassoc-req' || f.name === 'auth') {
      c.bssid = bssid;
      const net = this.nets.get(bssid);
      if (net) addUniq(net.clients, sta);
      const s = ssidOf(f);
      if (s) addUniq(c.probes, s);
    }
    if (f.name === 'deauth' || f.name === 'disassoc') this.line(`${f.name.toUpperCase()} ${from} -> ${to}`);
  }

  /** An 802.15.4 frame with a good FCS. */
  zigbee(psdu: Uint8Array, ch: number, snr: number): ZbMac | null {
    const m = zbParseMac(psdu);
    if (!m) return null;
    const now = this.now();
    this.version++;
    if (m.ft === 2 && m.dstPan === undefined) return m; // a bare ACK names nobody
    const pan = m.dstPan ?? m.srcPan ?? -1;
    const key = `${ch}/${pan}`;
    let p = this.pans.get(key);
    const stack = m.ft === 4 ? 'non-standard MAC' : zbUpper(m);
    if (!p) {
      p = { key, ch, pan, stack: '', frames: 0, secured: 0, types: {}, nodes: [], snr, first: now, last: now, sample: '' };
      this.pans.set(key, p);
      this.line(`PAN ${pan >= 0 ? hex4(pan) : '----'} ch ${ch} ${stack}`.trim());
    }
    if (stack && (!p.stack || p.stack === 'beacon' || (stack !== 'MAC-encrypted' && p.stack === 'MAC-encrypted'))) p.stack = stack;
    p.frames++; p.snr = snr; p.last = now;
    bump(p.types, m.type);
    if (m.security) p.secured++;
    if (!m.security && m.payload.length) p.sample = Array.from(m.payload.subarray(0, 24), b => b.toString(16).padStart(2, '0')).join('');
    for (const [addr, isSrc] of [[m.src, true], [m.dst, false]] as [string | undefined, boolean][]) {
      if (!addr || addr === 'ffff' || addr === 'ffffffffffffffff') continue;
      const nk = `${key}/${addr}`;
      let n = this.nodes.get(nk);
      if (!n) { n = { panKey: key, addr, alt: '', pan, frames: {}, secured: 0, snr: isSrc ? snr : NaN, first: now, last: now, coordinator: false }; this.nodes.set(nk, n); addUniq(p.nodes, addr, 256); }
      if (isSrc) { bump(n.frames, m.type); if (m.security) n.secured++; n.snr = snr; n.last = now; if (m.ft === 0) n.coordinator = true; }
    }
    return m;
  }

  snapshot(stats: WlanStats): WlanSnap {
    const byLast = <T extends { last: number }>(a: T[]): T[] => a.sort((x, y) => y.last - x.last);
    return {
      nets: byLast([...this.nets.values()].map(n => ({ ...n, rates: [...n.rates], vendorIes: [...n.vendorIes], clients: [...n.clients], wps: n.wps ? { ...n.wps } : undefined }))),
      clients: byLast([...this.clients.values()].map(c => ({ ...c, probes: [...c.probes], frames: { ...c.frames } }))),
      pans: byLast([...this.pans.values()].map(p => ({ ...p, types: { ...p.types }, nodes: [...p.nodes] }))),
      nodes: byLast([...this.nodes.values()].map(n => ({ ...n, frames: { ...n.frames } }))),
      stats, log: this.log.slice(0, 100),
    };
  }
}

const hex4 = (v: number): string => v.toString(16).padStart(4, '0').toUpperCase();
function strip<T extends Record<string, unknown>>(o: T): Partial<T> {
  const r: Partial<T> = {};
  for (const k in o) if (o[k] !== undefined && o[k] !== '') r[k] = o[k];
  return r;
}
