/**
 * The last three, deferred until the end because each is the largest of its kind.
 *
 * They have nothing in common but that: a satellite television remote, a door sensor, and a utility mesh
 * endpoint. None publishes a captured frame in any of the four forms rtl_433's files use, so every frame here
 * is built from the transmit side, and each builder was round-tripped through the decoder's own path before
 * anything was asserted on it.
 *
 * The DirecTV remote encodes its data in the *lengths* of runs between transitions rather than in the symbols
 * themselves: one symbol is a zero, two is a one, and three or more is a sync. An inverted signal decodes
 * identically. The run immediately after a sync is a marker rather than data, and a sync at the very end of a
 * row is discarded along with the bit before it.
 *
 * Vivint's frame is straightforward; what is not is the status byte, which is exclusive-ored with a keystream
 * from a Rabbit cipher core keyed by a per-device seed that never goes over the air. Upstream takes that seed
 * on its command line. This app has no way to supply one, and without it upstream itself reports only the raw
 * payload — so the cipher is deliberately not ported, and the payload goes out as hex exactly as upstream does
 * in that case. Both of its checksums are ported, including the unusual packed twelve-bit one.
 *
 * Silver Spring is not ported: it is our own decoder (../ssn.ts), worked out from recordings of the network, and
 * is only registered here so it keeps its place in the list.
 *
 * Ported from rtl_433 (GPL-2.0-or-later): `directv.c`, `vivint.c`.
 */

import { BitBuffer, bitAt } from '../bitbuffer.js';
import {
  DECODE_ABORT_EARLY, DECODE_ABORT_LENGTH, DECODE_FAIL_MIC, DECODE_FAIL_SANITY,
  Modulation, register, type DecodeCtx, type RDevice,
} from '../device.js';
import { crc16 } from '../util.js';
import { ssnData, ssnFrames } from '../ssn.js';

const BAND_345 = [345000000];
const BAND_433 = [433920000];
const BAND_915 = [915000000];

const hexOf = (b: Uint8Array, from: number, n: number) => {
  let s = '';
  for (let i = 0; i < n; i++) s += b[from + i].toString(16).padStart(2, '0');
  return s;
};

// ---------------------------------------------------------------------------
// DirecTV RC66RX remote (128)
// ---------------------------------------------------------------------------

/** Button codes seen in the wild; anything else is reported as unknown rather than guessed at. */
const DTV_BUTTON: Record<number, string> = {
  0x01: '1', 0x02: '2', 0x03: '3', 0x04: '4', 0x05: '5', 0x06: '6', 0x07: '7', 0x08: '8', 0x09: '9',
  0x0d: 'CH UP', 0x0e: 'CH DOWN', 0x0f: 'CH PREV', 0x10: 'PWR', 0x11: '0', 0x12: 'DASH', 0x13: 'ENTER',
  0x14: 'DASH REPEAT', 0x15: 'ENTER REPEAT', 0x20: 'MENU', 0x21: 'UP', 0x22: 'DOWN', 0x23: 'LEFT',
  0x24: 'RIGHT', 0x25: 'SELECT', 0x26: 'EXIT', 0x27: 'BACK', 0x28: 'GUIDE', 0x29: 'ACTIVE', 0x2a: 'LIST',
  0x2b: 'LIST REPEAT', 0x2c: 'INFO REPEAT', 0x2d: 'GUIDE REPEAT', 0x2e: 'INFO',
  0x30: 'VCR PLAY', 0x31: 'VCR STOP', 0x32: 'VCR PAUSE', 0x33: 'VCR RWD', 0x34: 'VCR FFD', 0x35: 'VCR REC',
  0x36: 'VCR BACK', 0x37: 'VCR SKIP', 0x38: 'VCR SKIP REPEAT', 0x3a: 'VCR PLAY REPEAT',
  0x3b: 'VCR PAUSE REPEAT', 0x3c: 'VCR RWD REPEAT', 0x3d: 'VCR FFD REPEAT', 0x3e: 'VCR REC REPEAT',
  0x3f: 'VCR BACK REPEAT',
  0x41: 'RED', 0x42: 'YELLOW', 0x43: 'GREEN', 0x44: 'BLUE', 0x45: 'MENU REPEAT', 0x46: 'ACTIVE REPEAT',
  0x4a: 'RED REPEAT', 0x4b: 'YELLOW REPEAT', 0x4c: 'GREEN REPEAT', 0x4d: 'BLUE REPEAT',
  0x51: 'TV: VCR ALERT', 0x59: 'VOLUME ALERT', 0x5a: 'AV1/AV2/TV: IR ALERT 1', 0x5b: 'DTV: IR ALERT',
  0x5c: 'AV1/AV2/TV: IR ALERT 2', 0x5d: 'TV: DTV ALERT', 0x5e: 'AV1: DTV ALERT', 0x5f: 'AV2: DTV ALERT',
  0x60: '0 REPEAT', 0x61: '1 REPEAT', 0x62: '2 REPEAT', 0x63: '3 REPEAT', 0x64: '4 REPEAT', 0x65: '5 REPEAT',
  0x66: '6 REPEAT', 0x67: '7 REPEAT', 0x68: '8 REPEAT', 0x69: '9 REPEAT',
  0x73: 'FORMAT', 0x75: 'FORMAT REPEAT',
  0x80: 'DTV: DTV&TV POWER ON', 0x81: 'DTV: DTV&TV POWER OFF', 0xd6: 'SELECT RELEASE',
};

/**
 * Differential pulse width decoding: only the run lengths between transitions carry data.
 *
 * The counter starts at all ones so that the very first transition is treated as the end of a sync of length
 * zero, which is how the leading run — whatever its length — is kept out of the data. Two behaviours matter
 * and are easy to lose: a sync discards everything decoded before it, and the run straight after a sync is a
 * marker, not a bit.
 */
function dpwmDecode(row: Uint8Array, bitLen: number, start: number):
  { bits: number[]; syncPos: number; syncLen: number } {
  const out: number[] = [];
  let bufPos = -1;
  let cur = 0xffffffff;                            // wraps to zero on the first repeat, as upstream's does
  let syncPos = start, syncLen = 0;
  let syncing = 1;
  let prev = 0xff;

  for (let p = start; p < bitLen; p++) {
    const b = bitAt(row, p);
    if (b === prev) {
      cur = (cur + 1) >>> 0;
      if (cur > 1) syncing = 1;                    // three or more alike symbols is a sync, not data
    }
    else {
      if (syncing) {
        syncLen = (cur + 1) >>> 0;
        syncPos = (p - cur - 1) >>> 0;
        bufPos = -1;                               // anything decoded before a sync is discarded
        syncing = 0;
      }
      else {
        if (bufPos >= 0) out[bufPos] = cur;        // the run right after a sync is a marker, not a bit
        bufPos++;
      }
      cur = 0;
    }
    prev = b;
  }

  // A sync running to the end of the row is ignored, and takes the bit before it with it.
  if (syncing) bufPos -= 1;
  if (bufPos < 0) bufPos = 0;
  return { bits: out.slice(0, bufPos), syncPos, syncLen };
}

export const directv: RDevice = register({
  num: 128,
  name: 'DirecTV RC66RX Remote Control',
  what: 'satellite television remote',
  modulation: Modulation.FSK_PCM,
  shortWidth: 600,
  longWidth: 600,
  gapLimit: 30000,
  resetLimit: 50000,
  bands: BAND_433,
  decode(_dev, bits: BitBuffer, ctx: DecodeCtx): number {
    const bitLen = bits.bitsPerRow[0];
    if (bitLen < 44 || bitLen > 99) return DECODE_FAIL_SANITY;

    const { bits: logical, syncLen } = dpwmDecode(bits.bb[0], bitLen, 0);
    if (logical.length !== 40) return DECODE_ABORT_LENGTH;

    const b = new Uint8Array(5);
    logical.forEach((v, i) => { if (v) b[i >> 3] |= 0x80 >> (i & 7); });

    if (b[0] !== 0x10) return DECODE_FAIL_SANITY;  // a model marker, always this value

    let sum = 0;
    for (let i = 0; i < 4; i++) sum += (b[i] >> 4) + (b[i] & 0x0f);
    sum = (sum + (b[4] >> 4)) & 0x0f;
    if (sum !== (b[4] & 0x0f)) return DECODE_FAIL_MIC;

    const id = (b[1] << 12) | (b[2] << 4) | (b[3] >> 4);
    if (id > 999999) return DECODE_FAIL_SANITY;    // the field is wider than the printed range allows

    const button = ((b[3] << 4) | (b[4] >> 4)) & 0xff;

    ctx.emit({
      model: 'DirecTV-RC66RX',
      type: 'Remote',
      id,
      button_id: button,
      button_name: DTV_BUTTON[button] ?? 'unknown',
      // A long run-in marks the first time a message is sent; a short one marks a repeat of it.
      event: syncLen > 5 ? 'INITIAL' : 'REPEAT',
      mic: 'CHECKSUM',
    });
    return 1;
  },
});

// ---------------------------------------------------------------------------
// Vivint door and window sensor (342)
// ---------------------------------------------------------------------------

/**
 * A door, window, glass-break or motion sensor from a home security system.
 *
 * The status byte is encrypted under a per-device seed that is never transmitted; upstream accepts one on its
 * command line and, without it, reports the raw payload instead. This app has no equivalent facility, so the
 * cipher is not ported and the payload is always reported as hex — which is exactly upstream's behaviour for
 * a sensor whose seed it has not been given. Nothing is silently guessed: `state` and `contact_open` simply do
 * not appear.
 *
 * Two different checksums live here, and the frame subtype picks between them. Ordinary frames use a packed
 * twelve-bit check: a CRC-16 over eight bytes plus the *top nibble* of the ninth, compared against a value
 * split across that byte's low nibble and the tenth. Startup beacons use a plain CRC-16 over eight bytes.
 */
export const vivint: RDevice = register({
  num: 342,
  name: 'Vivint Door/Window Sensor, V-DW21R-345/V-DW11-345',
  what: 'security sensor',
  modulation: Modulation.OOK_MANCHESTER_ZEROBIT,
  shortWidth: 150,
  longWidth: 0,
  resetLimit: 300,
  bands: BAND_345,
  decode(_dev, bits: BitBuffer, ctx: DecodeCtx): number {
    if (bits.numRows !== 1) return DECODE_ABORT_EARLY;

    bits.invert();

    const pos = bits.search(0, 0, new Uint8Array([0xff, 0xe0]), 12) + 12;
    if (bits.bitsPerRow[0] - pos < 80) return DECODE_ABORT_LENGTH;

    const b = bits.bytes(0, pos, 80);
    const eventType = b[0];
    const counter = (b[1] << 8) | b[2];
    const flags = b[3];
    const id = (((b[4] << 24) >>> 0) | (b[5] << 16) | (b[6] << 8) | b[7]) >>> 0;

    if (id === 0 || id === 0xffffffff) return DECODE_FAIL_SANITY;

    let valid = false;
    if (eventType === 0xd0) {
      valid = ((b[8] << 8) | b[9]) === crc16(b, 8, 0x8050, 0);
    }
    else {
      // The low nibble of b[8] belongs to the check, so the CRC covers only its top nibble.
      const full = b[8];
      b[8] = full & 0xf0;
      const check12 = crc16(b, 9, 0x8050, 0) >> 4;
      b[8] = full;
      valid = check12 === (((full & 0x0f) << 8) | b[9]);
    }
    if (!valid) return DECODE_FAIL_MIC;

    // The identifier is printed on the sensor as two decimal groups.
    const idStr = `${String((id >>> 20) & 0xfff).padStart(4, '0')}-${String(id & 0xfffff).padStart(7, '0')}`;

    ctx.emit({
      model: 'Vivint-Security',
      type: 'Security',
      id: idStr,
      counter,
      flags,
      event_type: eventType,
      // Without the per-device seed the status byte cannot be read, so the frame goes out as it arrived.
      data: hexOf(b, 0, 10),
      mic: 'CRC',
    });
    return 1;
  },
});

// ---------------------------------------------------------------------------
// Silver Spring Networks mesh (383): our own decoder in ../ssn.ts, worked out from recordings
// ---------------------------------------------------------------------------

export const silverSpringMesh: RDevice = register({
  num: 383,
  name: 'Silver Spring Networks utility mesh',
  what: 'utility mesh node',
  modulation: Modulation.FSK_PCM,
  shortWidth: 10,
  longWidth: 10,
  resetLimit: 1000,
  bands: BAND_915,
  decode(_dev, bits: BitBuffer, ctx: DecodeCtx): number {
    if (bits.numRows !== 1) return DECODE_ABORT_EARLY;
    const row = bits.bb[0], n = bits.bitsPerRow[0];
    if (n < 64) return DECODE_ABORT_LENGTH;
    const frames = ssnFrames(i => bitAt(row, i), n);
    if (!frames.length) return DECODE_ABORT_EARLY;
    for (const f of frames) ctx.emit(ssnData(f));
    return frames.length;
  },
});
