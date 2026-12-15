/** BLE advertisement TX via HackRF at 2.4 GHz: packet assembly, CRC-24, whitening, GFSK IQ. */

export type BleTarget = 'android' | 'apple' | 'windows' | 'samsung' | 'all';

export const BLE_CH = [
  { idx: 37, hz: 2_402_000_000 },
  { idx: 38, hz: 2_426_000_000 },
  { idx: 39, hz: 2_480_000_000 },
] as const;

export const BLE_RATE = 4_000_000;
const SPS = 4;
const AMP = 100;

// ---- CRC-24 (BLE advertising) ----
// x^24 + x^10 + x^9 + x^6 + x^4 + x^3 + x + 1, init 0x555555, LSB-first
function crc24(data: Uint8Array): [number, number, number] {
  let crc = 0x555555;
  for (let i = 0; i < data.length; i++) {
    let byte = data[i];
    for (let bit = 0; bit < 8; bit++) {
      if ((crc ^ byte) & 1) crc = (crc >>> 1) ^ 0xDA6000;
      else crc >>>= 1;
      byte >>>= 1;
    }
  }
  return [crc & 0xFF, (crc >>> 8) & 0xFF, (crc >>> 16) & 0xFF];
}

// ---- Whitening (LFSR x^7 + x^4 + 1) ----
function whiten(data: Uint8Array, channelIndex: number): Uint8Array {
  // 7-bit LFSR, polynomial x^7 + x^4 + 1, loaded with the channel index and position 0 set (bit 6).
  let lfsr = (channelIndex & 0x3f) | 0x40;
  const out = new Uint8Array(data.length);
  for (let i = 0; i < data.length; i++) {
    let w = data[i];
    for (let bit = 0; bit < 8; bit++) {
      if (lfsr & 1) {
        w ^= 1 << bit;
        lfsr ^= 0x88;
      }
      lfsr >>>= 1;
    }
    out[i] = w;
  }
  return out;
}

// ---- Packet assembly ----
// ADV_NONCONN_IND: preamble + access address + whitened(PDU + CRC)
function blePacketBits(pdu: Uint8Array, channelIndex: number): boolean[] {
  const [c0, c1, c2] = crc24(pdu);
  const withCrc = new Uint8Array(pdu.length + 3);
  withCrc.set(pdu);
  withCrc[pdu.length] = c0;
  withCrc[pdu.length + 1] = c1;
  withCrc[pdu.length + 2] = c2;
  const whitened = whiten(withCrc, channelIndex);

  const bits: boolean[] = [];
  // Preamble 0xAA sent LSB first = 0,1,0,1,0,1,0,1, so it alternates cleanly into the access address (0xD6 LSB = 0)
  for (let i = 0; i < 8; i++) bits.push(i % 2 === 1);
  // Access address 0x8E89BED6, LSB first per byte
  for (const byte of [0xD6, 0xBE, 0x89, 0x8E]) {
    for (let i = 0; i < 8; i++) bits.push(((byte >>> i) & 1) === 1);
  }
  // Whitened PDU + CRC, LSB first per byte
  for (const byte of whitened) {
    for (let i = 0; i < 8; i++) bits.push(((byte >>> i) & 1) === 1);
  }
  return bits;
}

// ---- GFSK modulation (BT=0.5, h=0.5, 4 Msps) ----
// Gaussian filter coefficients: BT=0.5, 4 sps, span ±4 samples
const G_RAW = [0.001, 0.018, 0.169, 0.641, 1.000, 0.641, 0.169, 0.018, 0.001];
const G_SUM = G_RAW.reduce((a, b) => a + b);
const GAUSS = G_RAW.map(v => v / G_SUM);
const G_HALF = (GAUSS.length - 1) >> 1;

function gfskModulate(bits: boolean[]): Int8Array {
  const n = bits.length * SPS;
  const iq = new Int8Array(n * 2);
  // Upsample NRZ to 4 sps
  const nrz = new Float32Array(n);
  for (let i = 0; i < bits.length; i++) {
    const v = bits[i] ? 1.0 : -1.0;
    const off = i * SPS;
    nrz[off] = v; nrz[off + 1] = v; nrz[off + 2] = v; nrz[off + 3] = v;
  }
  // Gaussian filter + FM modulate in one pass
  let phase = 0;
  const phaseScale = Math.PI / (2 * SPS); // h=0.5 → π/2 per symbol
  for (let s = 0; s < n; s++) {
    let f = 0;
    for (let k = 0; k < GAUSS.length; k++) {
      const idx = s - G_HALF + k;
      if (idx >= 0 && idx < n) f += nrz[idx] * GAUSS[k];
    }
    phase += phaseScale * f;
    iq[2 * s] = Math.round(AMP * Math.cos(phase));
    iq[2 * s + 1] = Math.round(AMP * Math.sin(phase));
  }
  return iq;
}

// ---- PDU builders ----
function randomAddr(): Uint8Array {
  const a = new Uint8Array(6);
  crypto.getRandomValues(a);
  a[5] |= 0xC0; // random static address: two MSBs = 11
  return a;
}

function advPdu(adData: Uint8Array): Uint8Array {
  const addr = randomAddr();
  const pdu = new Uint8Array(2 + 6 + adData.length);
  pdu[0] = 0x42; // ADV_NONCONN_IND (type 2, non-connectable) + TxAdd=1 (random) = Flipper extra_beacon exact
  pdu[1] = 6 + adData.length;
  pdu.set(addr, 2);
  pdu.set(adData, 8);
  return pdu;
}

// Google Fast Pair: UUID 0xFE2C + 3-byte model ID
function fastPairAd(): { ad: Uint8Array; name: string } {
  const dev = FAST_PAIR[Math.floor(Math.random() * FAST_PAIR.length)];
  const id = dev[0] as number;
  const ad = new Uint8Array([
    0x02, 0x01, 0x06,
    0x06, 0x16, 0x2C, 0xFE, (id >>> 16) & 0xFF, (id >>> 8) & 0xFF, id & 0xFF,
  ]);
  return { ad, name: dev[1] as string };
}

// Apple Continuity ProximityPair: type 0x07
function appleAd(): { ad: Uint8Array; name: string } {
  const dev = APPLE_DEVICES[Math.floor(Math.random() * APPLE_DEVICES.length)];
  const code = dev[0] as number;
  const rnd = new Uint8Array(16);
  crypto.getRandomValues(rnd);
  const payload = new Uint8Array([
    0x07, 0x19, 0x01,
    (code >>> 8) & 0xFF, code & 0xFF,
    0x55,
    Math.floor(Math.random() * 100),
    Math.floor(Math.random() * 100),
    Math.floor(Math.random() * 256),
    0x00, 0x00,
    ...rnd,
  ]);
  const ad = new Uint8Array(4 + payload.length);
  ad[0] = 1 + 2 + payload.length; // length
  ad[1] = 0xFF;      // Manufacturer Specific Data
  ad[2] = 0x4C;      // Apple (0x004C) LE
  ad[3] = 0x00;
  ad.set(payload, 4);
  return { ad, name: dev[1] as string };
}

// Microsoft Swift Pair: prefix 030080 + ASCII name
function swiftPairAd(): { ad: Uint8Array; name: string } {
  const devName = SWIFT_NAMES[Math.floor(Math.random() * SWIFT_NAMES.length)];
  const nameBytes = new TextEncoder().encode(devName);
  const ad = new Uint8Array(3 + 4 + 3 + nameBytes.length);
  // Flags
  ad[0] = 0x02; ad[1] = 0x01; ad[2] = 0x06;
  // Manufacturer data: Microsoft (0x0006) + 030080 + name
  ad[3] = 1 + 2 + 3 + nameBytes.length;
  ad[4] = 0xFF;
  ad[5] = 0x06; ad[6] = 0x00; // Microsoft
  ad[7] = 0x03; ad[8] = 0x00; ad[9] = 0x80;
  ad.set(nameBytes, 10);
  return { ad, name: devName };
}

// Samsung Easy Setup Buds
function samsungBudsAd(): { ad: Uint8Array; name: string } {
  const dev = SAMSUNG_BUDS[Math.floor(Math.random() * SAMSUNG_BUDS.length)];
  const modelHex = dev[0] as string;
  // Model ID: first 4 hex chars (2 bytes) + 0x01 + last 2 hex chars (1 byte)
  const b0 = parseInt(modelHex.slice(0, 2), 16);
  const b1 = parseInt(modelHex.slice(2, 4), 16);
  const b2 = parseInt(modelHex.slice(4, 6), 16);
  const pre = [0x42, 0x09, 0x81, 0x02, 0x14, 0x15, 0x03, 0x21, 0x01, 0x09];
  const post = [0x06, 0x3C, 0x94, 0x8E, 0x00, 0x00, 0x00, 0x00, 0xC7, 0x00];
  const payload = new Uint8Array([...pre, b0, b1, 0x01, b2, ...post]);
  const ad = new Uint8Array(3 + 4 + payload.length);
  ad[0] = 0x02; ad[1] = 0x01; ad[2] = 0x1A;
  ad[3] = 1 + 2 + payload.length;
  ad[4] = 0xFF;
  ad[5] = 0x75; ad[6] = 0x00; // Samsung (0x0075)
  ad.set(payload, 7);
  return { ad, name: dev[1] as string };
}

// Samsung Easy Setup Watch
function samsungWatchAd(): { ad: Uint8Array; name: string } {
  const dev = SAMSUNG_WATCHES[Math.floor(Math.random() * SAMSUNG_WATCHES.length)];
  const modelId = dev[0] as number;
  const pre = [0x01, 0x00, 0x02, 0x00, 0x01, 0x01, 0xFF, 0x00, 0x00, 0x43];
  const payload = new Uint8Array([...pre, modelId & 0xFF]);
  const ad = new Uint8Array(3 + 4 + payload.length);
  ad[0] = 0x02; ad[1] = 0x01; ad[2] = 0x1A;
  ad[3] = 1 + 2 + payload.length;
  ad[4] = 0xFF;
  ad[5] = 0x75; ad[6] = 0x00;
  ad.set(payload, 7);
  return { ad, name: dev[1] as string };
}

const TARGETS: BleTarget[] = ['android', 'apple', 'windows', 'samsung'];

/** Generate one random BLE advertisement: GFSK IQ + device name, for one channel. */
export function blePacketIQ(target: BleTarget, channelIndex: number): { iq: Int8Array; name: string } {
  const t = target === 'all' ? TARGETS[Math.floor(Math.random() * TARGETS.length)] : target;
  let ad: Uint8Array, name: string;
  switch (t) {
    case 'android': ({ ad, name } = fastPairAd()); break;
    case 'apple': ({ ad, name } = appleAd()); break;
    case 'windows': ({ ad, name } = swiftPairAd()); break;
    case 'samsung':
      if (Math.random() < 0.5) ({ ad, name } = samsungBudsAd());
      else ({ ad, name } = samsungWatchAd());
      break;
    default: ({ ad, name } = fastPairAd());
  }
  const pdu = advPdu(ad);
  const bits = blePacketBits(pdu, channelIndex);
  return { iq: gfskModulate(bits), name };
}

// ---- Device databases ----

const FAST_PAIR: [number, string][] = [
  [0x0001F0, 'Bose QC 35 II'], [0x000006, 'Google Pixel Buds'], [0x00000A, 'Google Pixel Buds A-Series'],
  [0x00000C, 'Google Pixel Buds Pro'], [0x00000B, 'Pixel Buds A-Series'], [0x000007, 'Sony WH-1000XM3'],
  [0x000009, 'Sony WF-1000XM3'], [0x000012, 'Sony WH-1000XM4'], [0x000020, 'Sony WH-1000XM5'],
  [0x000021, 'Sony WF-1000XM5'], [0x0000F0, 'Bose NC 700'], [0x0002F0, 'Bose QC Ultra Earbuds'],
  [0x000011, 'JBL Flip 6'], [0x000013, 'JBL Charge 5'], [0x000014, 'JBL LIVE PRO+ TWS'],
  [0x000015, 'JBL Tune 230NC TWS'], [0x000016, 'JBL LIVE 300TWS'], [0x000017, 'Nothing ear (1)'],
  [0x000018, 'Nothing ear (2)'], [0x000019, 'Nothing ear (stick)'], [0x000030, 'Samsung Galaxy Buds2 Pro'],
  [0x000031, 'Samsung Galaxy Buds FE'], [0x000032, 'Samsung Galaxy Buds3 Pro'], [0x000040, 'Beats Fit Pro'],
  [0x000041, 'Beats Studio Buds +'], [0x000042, 'Beats Solo Buds'], [0x000050, 'Jabra Elite 85t'],
  [0x000051, 'Jabra Elite 7 Pro'], [0x000052, 'Jabra Elite 75t'], [0x000060, 'OnePlus Buds Pro 2'],
  [0x000061, 'OnePlus Buds 3'], [0x000070, 'Skullcandy Indy ANC'], [0x000071, 'Skullcandy Push Ultra'],
  [0xFFE2AA, 'Fake Test A'], [0xFFE2AB, 'Fake Test B'],
  [0xD446A7, 'Realme Buds T110'], [0xD44672, 'Realme Buds Air 6 Pro'],
  [0x05A9BC, 'CMF Buds Pro 2'], [0xAAAAAA, 'Generic BLE Device'],
  [0x2D7A23, 'Oladance OWS Pro'], [0xF52494, 'Lenovo HX11'],
];

const APPLE_DEVICES: [number, string][] = [
  [0x0220, 'AirPods'], [0x0E20, 'AirPods Pro'], [0x0A20, 'AirPods Max'],
  [0x1420, 'AirPods Pro 2'], [0x0320, 'AirPods 2'], [0x1320, 'AirPods 3'],
  [0x2420, 'AirPods Pro 2 USB-C'], [0x0520, 'Beats X'], [0x0620, 'Beats Solo3'],
  [0x0920, 'Beats Studio3'], [0x1020, 'Beats Flex'], [0x1120, 'Beats Studio Buds'],
  [0x1220, 'Beats Fit Pro'], [0x1620, 'Beats Studio Buds +'], [0x1720, 'Beats Studio Pro'],
  [0x0B20, 'Powerbeats Pro'], [0x0C20, 'Powerbeats3'],
];

const SWIFT_NAMES: string[] = [
  'Surface Earbuds', 'Surface Headphones', 'Xbox Wireless Controller',
  'Arc Mouse', 'Ergonomic Mouse', 'Modern Mobile Mouse',
  'Bluetooth Keyboard', 'Sculpt Ergonomic', 'Designer Compact',
  'Universal Mobile Keyboard', 'Surface Slim Pen', 'Xbox Elite Controller',
  'Surface Precision Mouse', 'Modern Webcam', 'USB-C Audio Adapter',
];

const SAMSUNG_BUDS: [string, string][] = [
  ['A7B340', 'Galaxy Buds Live'], ['A7B341', 'Galaxy Buds Pro'],
  ['A7B342', 'Galaxy Buds2'], ['A7B343', 'Galaxy Buds2 Pro'],
  ['A7B344', 'Galaxy Buds FE'], ['A7B345', 'Galaxy Buds3'],
  ['A7B346', 'Galaxy Buds3 Pro'], ['A7B350', 'Galaxy Buds+'],
  ['EEB400', 'Galaxy Buds Live (AKG)'], ['EEB401', 'Galaxy Buds Pro (AKG)'],
  ['A7B360', 'Galaxy Fit2'], ['A7B361', 'Galaxy Fit3'],
];

const SAMSUNG_WATCHES: [number, string][] = [
  [0x01, 'Galaxy Watch4'], [0x02, 'Galaxy Watch4 Classic'],
  [0x03, 'Galaxy Watch5'], [0x04, 'Galaxy Watch5 Pro'],
  [0x05, 'Galaxy Watch6'], [0x06, 'Galaxy Watch6 Classic'],
  [0x07, 'Galaxy Watch Ultra'], [0x08, 'Galaxy Watch FE'],
  [0x09, 'Galaxy Watch7'], [0x0A, 'Galaxy Watch7 Ultra'],
];
