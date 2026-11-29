/**
 * 802.11 MAC frames as the census reads them: the frame control, the addresses, and for beacons, probe responses and
 * probe requests the information elements (SSID, channel, rates, country, vendor IEs and the WPS attributes inside
 * the Microsoft one). Data frames are only counted: a protected body is named as such, never read.
 */

const CRC_TABLE = (() => {
  const t = new Uint32Array(256);
  for (let n = 0; n < 256; n++) { let c = n; for (let k = 0; k < 8; k++) c = c & 1 ? 0xEDB88320 ^ (c >>> 1) : c >>> 1; t[n] = c >>> 0; }
  return t;
})();
/** The IEEE CRC-32 (the 802.11 FCS and zlib's crc32). */
export function crc32(b: Uint8Array, end = b.length): number {
  let c = 0xFFFFFFFF;
  for (let i = 0; i < end; i++) c = CRC_TABLE[(c ^ b[i]) & 0xFF] ^ (c >>> 8);
  return (c ^ 0xFFFFFFFF) >>> 0;
}
/** True when the last four bytes are the CRC-32 of the rest (little-endian). */
export function fcsOk(p: Uint8Array): boolean {
  const n = p.length;
  if (n < 14) return false;
  return crc32(p, n - 4) === ((p[n - 4] | p[n - 3] << 8 | p[n - 2] << 16 | p[n - 1] << 24) >>> 0);
}

export function macStr(b: Uint8Array, at: number): string {
  let s = '';
  for (let i = 0; i < 6; i++) s += (i ? ':' : '') + b[at + i].toString(16).padStart(2, '0');
  return s;
}
/** A locally administered address (the bit a phone sets when it randomizes its MAC). */
export const isRandomMac = (m: string): boolean => (parseInt(m.slice(0, 2), 16) & 2) !== 0;
export const isGroupMac = (m: string): boolean => (parseInt(m.slice(0, 2), 16) & 1) !== 0;

const SUBTYPE: Record<number, string> = {
  0x00: 'assoc-req', 0x01: 'assoc-resp', 0x02: 'reassoc-req', 0x03: 'reassoc-resp', 0x04: 'probe-req', 0x05: 'probe-resp', 0x06: 'timing-adv',
  0x08: 'beacon', 0x09: 'atim', 0x0A: 'disassoc', 0x0B: 'auth', 0x0C: 'deauth', 0x0D: 'action', 0x0E: 'action-noack',
  0x14: 'beamform-report', 0x15: 'ndp-announce', 0x18: 'block-ack-req', 0x19: 'block-ack', 0x1A: 'ps-poll', 0x1B: 'rts', 0x1C: 'cts', 0x1D: 'ack', 0x1E: 'cf-end', 0x1F: 'cf-end-ack',
  0x20: 'data', 0x24: 'null', 0x28: 'qos-data', 0x2C: 'qos-null',
};

export interface Ie { id: number; data: Uint8Array }
export interface Wps { manufacturer?: string; model?: string; modelNo?: string; serial?: string; deviceName?: string; state?: number; deviceType?: string }

export interface MacFrame {
  /** type 0 management, 1 control, 2 data */
  type: number;
  subtype: number;
  name: string;
  flags: number;
  /** receiver (addr1) */
  a1: string;
  /** transmitter (addr2), when the frame has one */
  a2?: string;
  /** BSSID or the third address */
  a3?: string;
  /** data frame direction bits */
  toDs: boolean;
  fromDs: boolean;
  /** the body is encrypted (the Protected Frame bit) */
  protected: boolean;
  ies?: Ie[];
  /** beacon / probe-response capability field */
  capability?: number;
  beaconTu?: number;
}

const s = (b: Uint8Array): string => {
  try { return new TextDecoder('utf-8', { fatal: false }).decode(b); } catch { return String.fromCharCode(...b); }
};

export function parseIes(b: Uint8Array, at: number, end: number): Ie[] {
  const out: Ie[] = [];
  let i = at;
  while (i + 2 <= end) {
    const id = b[i], len = b[i + 1];
    if (i + 2 + len > end) break;
    out.push({ id, data: b.subarray(i + 2, i + 2 + len) });
    i += 2 + len;
  }
  return out;
}

/** Reads the MAC header of a frame whose FCS has been checked (the FCS is still on the end). */
export function parseMac(p: Uint8Array): MacFrame | null {
  if (p.length < 10) return null;
  const fc = p[0] | p[1] << 8, type = (fc >> 2) & 3, subtype = (fc >> 4) & 15, key = type << 4 | subtype;
  const flags = fc >> 8;
  const f: MacFrame = { type, subtype, name: SUBTYPE[key] ?? `t${type}s${subtype}`, flags, a1: macStr(p, 4), toDs: !!(flags & 1), fromDs: !!(flags & 2), protected: !!(flags & 0x40) };
  if (type === 1) {
    // RTS, PS-Poll, BlockAck and friends carry a transmitter address; ACK and CTS do not
    if (p.length >= 20 && subtype !== 0x0C && subtype !== 0x0D) f.a2 = macStr(p, 10);
    return f;
  }
  if (p.length < 28) return f;
  f.a2 = macStr(p, 10); f.a3 = macStr(p, 16);
  if (type === 0) {
    let body = 24;
    if (flags & 0x80 && !f.protected) body += 4; // +HTC (order bit) on management frames
    const end = p.length - 4;
    if (f.protected) return f;
    if (subtype === 8 || subtype === 5) {
      if (end < body + 12) return f;
      f.beaconTu = p[body + 8] | p[body + 9] << 8;
      f.capability = p[body + 10] | p[body + 11] << 8;
      f.ies = parseIes(p, body + 12, end);
    } else if (subtype === 4) {
      f.ies = parseIes(p, body, end);
    } else if (subtype === 0 || subtype === 2) {
      const skip = subtype === 0 ? 4 : 10;
      if (end >= body + skip) f.ies = parseIes(p, body + skip, end);
    }
  }
  return f;
}

/** The WPS attributes inside the Microsoft vendor IE type 4 (00:50:F2:04). */
export function parseWps(v: Uint8Array): Wps {
  const out: Wps = {};
  let i = 4;
  while (i + 4 <= v.length) {
    const t = v[i] << 8 | v[i + 1], l = v[i + 2] << 8 | v[i + 3];
    const val = v.subarray(i + 4, Math.min(v.length, i + 4 + l));
    switch (t) {
      case 0x1021: out.manufacturer = clean(s(val)); break;
      case 0x1023: out.model = clean(s(val)); break;
      case 0x1024: out.modelNo = clean(s(val)); break;
      case 0x1042: out.serial = clean(s(val)); break;
      case 0x1011: out.deviceName = clean(s(val)); break;
      case 0x1044: out.state = val[0]; break;
      case 0x1054: out.deviceType = wpsDeviceType(val); break;
    }
    i += 4 + l;
  }
  return out;
}
const clean = (t: string): string => t.replace(/[\x00-\x1F\x7F]/g, '').trim();

const WPS_CATEGORY: Record<number, string> = {
  1: 'computer', 2: 'input device', 3: 'printer', 4: 'camera', 5: 'storage', 6: 'network infrastructure', 7: 'display', 8: 'multimedia',
  9: 'gaming', 10: 'telephone', 11: 'audio', 12: 'docking', 255: 'other',
};
const WPS_NET_SUB: Record<number, string> = { 1: 'access point', 2: 'router', 3: 'switch', 4: 'gateway', 5: 'bridge' };
function wpsDeviceType(v: Uint8Array): string | undefined {
  if (v.length < 8) return undefined;
  const cat = v[0] << 8 | v[1], sub = v[6] << 8 | v[7];
  if (!cat) return undefined;
  const c = WPS_CATEGORY[cat] ?? `category ${cat}`;
  return cat === 6 && WPS_NET_SUB[sub] ? WPS_NET_SUB[sub] : c;
}

/** The company behind a vendor-specific IE's OUI (the ones routers and phones put in beacons and probes). */
export const VENDOR_IE: Record<string, string> = {
  '0050f2': 'Microsoft (WPA/WMM/WPS)', '00904c': 'Broadcom (Epigram)', '001018': 'Broadcom', '00037f': 'Atheros', '506f9a': 'Wi-Fi Alliance',
  '8cfdf0': 'Qualcomm', '000c43': 'MediaTek (Ralink)', '00e04c': 'Realtek', 'f4f5e8': 'Google', '0017f2': 'Apple', '0000f0': 'Samsung',
  '00a040': 'Apple', '00146c': 'Netgear', '000ce7': 'MediaTek', '001d0f': 'TP-Link', '00e0fc': 'Huawei', '0013ef': 'Kingjon',
  '00156d': 'Ubiquiti', '0024e2': 'Hasegawa', '0026ff': 'BlackBerry', '000b86': 'Aruba', '004096': 'Cisco', '00000c': 'Cisco',
  '001977': 'Aerohive', '506f9a04': 'Wi-Fi Alliance', '00119a': 'Alcatel-Lucent', '002686': 'Quantenna', '0003a0': 'Cisco Meraki',
  '18fe34': 'Espressif', '2c3ae8': 'Espressif', '00117f': 'Sony', '000393': 'Apple', '001c57': 'Cisco', '0009c8': 'Sinbon',
};
/** Names a vendor IE by its OUI and, for the well-known ones, its type. */
export function vendorIeName(v: Uint8Array): string {
  if (v.length < 3) return 'vendor';
  const oui = hex(v, 0, 3), t = v[3];
  if (oui === '0050f2') return t === 1 ? 'WPA' : t === 2 ? 'WMM' : t === 4 ? 'WPS' : 'Microsoft';
  if (oui === '506f9a') return t === 9 ? 'Wi-Fi Direct' : t === 10 ? 'Wi-Fi Display' : t === 0x10 ? 'Hotspot 2.0' : t === 0x1c ? 'OWE transition' : t === 0x1a ? 'Wi-Fi Aware' : t === 0x1b ? 'Multi-AP (EasyMesh)' : 'Wi-Fi Alliance';
  return VENDOR_IE[oui] ?? oui.replace(/(..)(?=.)/g, '$1:');
}
export function hex(b: Uint8Array, at = 0, n = b.length - at): string {
  let s = '';
  for (let i = at; i < at + n && i < b.length; i++) s += b[i].toString(16).padStart(2, '0');
  return s;
}

/** Rates in a Supported Rates / Extended Supported Rates IE, in Mbps (basic rates included). */
export function rates(v: Uint8Array): number[] {
  const out: number[] = [];
  for (const x of v) { const r = (x & 0x7F) / 2; if (r && r !== 63.5) out.push(r); }
  return out;
}

const AKM: Record<number, string> = { 1: '802.1X', 2: 'PSK', 3: 'FT-802.1X', 4: 'FT-PSK', 5: '802.1X-SHA256', 6: 'PSK-SHA256', 8: 'SAE', 9: 'FT-SAE', 12: '802.1X-Suite-B', 18: 'OWE', 24: 'SAE-EXT' };
/** The security a network advertises: Open, WEP, WPA, WPA2-PSK, WPA3-SAE, Enterprise, OWE... */
export function security(f: MacFrame): string {
  const rsn = f.ies?.find(e => e.id === 48)?.data;
  const wpa = f.ies?.find(e => e.id === 221 && e.data.length >= 4 && hex(e.data, 0, 3) === '0050f2' && e.data[3] === 1);
  const privacy = !!((f.capability ?? 0) & 0x10);
  if (rsn && rsn.length >= 8) {
    const nPair = rsn[6] | rsn[7] << 8;
    const at = 8 + 4 * nPair;
    const akms: string[] = [];
    if (rsn.length >= at + 2) {
      const nAkm = rsn[at] | rsn[at + 1] << 8;
      for (let k = 0; k < nAkm && at + 2 + 4 * k + 4 <= rsn.length; k++) { const s = rsn[at + 2 + 4 * k + 3]; akms.push(AKM[s] ?? `AKM ${s}`); }
    }
    const sae = akms.some(a => a.includes('SAE')), psk = akms.some(a => a.includes('PSK')), ent = akms.some(a => a.includes('802.1X')), owe = akms.includes('OWE');
    if (owe) return 'OWE';
    if (sae && psk) return 'WPA2/WPA3';
    if (sae) return 'WPA3';
    if (ent) return akms.some(a => a.includes('Suite-B') || a.includes('SHA256')) ? 'WPA3-Enterprise' : 'WPA2-Enterprise';
    return wpa ? 'WPA/WPA2' : 'WPA2';
  }
  if (wpa) return 'WPA';
  return privacy ? 'WEP' : 'Open';
}

/** What a beacon says about its PHY: 802.11b/g/n/ac/ax and the channel width. */
export function phyGen(f: MacFrame): string {
  const has = (id: number): boolean => !!f.ies?.some(e => e.id === id);
  const ext = (t: number): boolean => !!f.ies?.some(e => e.id === 255 && e.data[0] === t);
  if (ext(106) || ext(108)) return 'Wi-Fi 7';
  if (ext(35) || ext(36)) return 'Wi-Fi 6';
  if (has(191)) return 'Wi-Fi 5';
  if (has(45)) return 'Wi-Fi 4';
  const r = f.ies?.filter(e => e.id === 1 || e.id === 50).flatMap(e => rates(e.data)) ?? [];
  return r.some(x => x > 11) ? '802.11g' : '802.11b';
}

/** Probe request SSID, or '' for a wildcard probe. */
export const ssidOf = (f: MacFrame): string | undefined => {
  const e = f.ies?.find(i => i.id === 0);
  return e ? clean(s(e.data)) : undefined;
};
