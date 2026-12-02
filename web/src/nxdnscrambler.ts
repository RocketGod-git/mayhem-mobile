/**
 * NXDN Type-1 "Scrambler" voice/data encryption (NXDN cipher type 1), receive/research only. No DOM.
 *
 * NXDN carries an optional built-in privacy layer the SACCH/data header calls "Scrambler" (cipher type 1 of the four
 * in NXDN_CIPHERS = ['CLEAR', 'SCRAMBLE', 'DES', 'AES'], see dsp/fleet/nxdn.ts). It is an additive stream cipher: a
 * 15-bit linear-feedback shift register, seeded by a 15-bit scrambling key (0..32767), produces one keystream bit per
 * step, and that keystream is XORed onto the traffic content (the AMBE voice bits, or the user-data octets of a data
 * call). Scramble and descramble are the same XOR. Because the whole key is only 15 bits, the key space is 2^15 =
 * 32768: a passive receiver recovers it by exhaustive search in milliseconds, or instantly with a crib.
 *
 * NOT to be confused with the NXDN frame "Scrambling" of 4.6 (the X^9 + X^4 + 1 whitening every frame gets after the
 * FSW, nxdnScrambler in dsp/fleet/nxdn.ts). That whitening is unkeyed channel-coding and is always removed by the
 * receiver; this file is the keyed privacy option, a separate thing that rides on top of the decoded traffic.
 *
 * Clean-room: there is no ETSI/TIA public test vector for this cipher, and the only public description (GopherTrunk's
 * "NXDN Scrambler" reference) explicitly flags its feedback polynomial and seed mapping as a "synthetic model, not
 * hardware-confirmed". We implement that provisional model (15-bit Fibonacci LFSR, taps at bits 14 and 13, i.e.
 * x^15 + x^14 + 1, output the MSB) and keep the tap mask a parameter so a real known-key over-the-air capture can
 * pin it later. The recover-and-decode proof in nxdnreplay.ts holds for whatever the true taps turn out to be,
 * because encryption and the brute-force both use this same generator; only the absolute key value is model-specific.
 */

import { rW, rX, rY, rZ } from './dsp/ham/dmr.js';
import { ambeFecErrs } from './dsp/ham/mbe.js';

/** Default feedback tap mask: bits 14 and 13 set (x^15 + x^14 + 1), the GopherTrunk working model. */
export const NXDN_SCRAMBLER_TAPS = (1 << 14) | (1 << 13);
/** The 15-bit key space. */
export const NXDN_SCRAMBLER_KEYS = 1 << 15;

/**
 * The NXDN Type-1 scrambler keystream generator: a 15-bit LFSR. [key] is the 15-bit scrambling key loaded as the
 * initial register fill; [taps] is the feedback tap mask (default NXDN_SCRAMBLER_TAPS). Each step outputs the
 * most-significant register bit (bit 14), then shifts left with the XOR of the tapped bits fed into bit 0. Key 0
 * yields the all-zero register and an all-zero keystream (the "clear" degenerate case).
 */
export function nxdnScramblerKeystream(key: number, n: number, taps = NXDN_SCRAMBLER_TAPS): Uint8Array {
  let state = key & 0x7fff;
  const out = new Uint8Array(n);
  for (let i = 0; i < n; i++) {
    out[i] = (state >> 14) & 1;                       // output the MSB
    let fb = 0;                                        // feedback = XOR of the tapped register bits
    for (let b = 0; b < 15; b++) if ((taps >> b) & 1) fb ^= (state >> b) & 1;
    state = (((state << 1) | fb) & 0x7fff);
  }
  return out;
}

/**
 * XOR [n] keystream bits (from [key]) onto [bits] starting at [from], one array element per bit. This is how the
 * cipher rides on the decoded AMBE voice bits of a VCH; see nxdnScramblerXorBytes for the data-call octet form.
 * In place; encryption and decryption are the same call.
 */
export function nxdnScramblerXorBits(bits: Uint8Array | number[], from: number, n: number, key: number, taps = NXDN_SCRAMBLER_TAPS): void {
  const ks = nxdnScramblerKeystream(key, n, taps);
  for (let i = 0; i < n; i++) bits[from + i] = (bits[from + i] ^ ks[i]) & 1;
}

/**
 * XOR the scrambler keystream onto a run of bytes (the user-data octets of an NXDN data call), most-significant bit
 * first within each byte. Returns a new array; [data] is left untouched. Encryption and decryption are identical.
 */
export function nxdnScramblerXorBytes(data: ArrayLike<number>, key: number, taps = NXDN_SCRAMBLER_TAPS): Uint8Array {
  const ks = nxdnScramblerKeystream(key, data.length * 8, taps);
  const out = new Uint8Array(data.length);
  for (let i = 0; i < data.length; i++) {
    let b = data[i] & 0xff;
    for (let bit = 0; bit < 8; bit++) b ^= ks[i * 8 + bit] << (7 - bit);
    out[i] = b & 0xff;
  }
  return out;
}

/** The fewest AMBE voice frames the crack needs before it will commit to a key. The C0 Golay check is linear, so
 *  a single frame leaves hundreds of keys with zero FEC errors; the count falls off fast (about 47 at two frames,
 *  6 at three, under 2 at six) and is reliably unique by eight, which is four 144-bit EHR halves. */
export const NXDN_CRACK_MIN_FRAMES = 8;

/**
 * Brute-force the NXDN scrambler key from the decoded voice channel halves (each a 144-bit EHR half carrying two
 * 72-bit AMBE frames, or a single 72-bit frame; one array element per bit). Each candidate key descrambles every
 * frame, which is de-interleaved into the four AMBE+2 code words and scored by the real C0/C1 Golay(23,12) FEC
 * (ambeFecErrs: the exact path AmbeDecoder uses, including the C0-seeded PN descramble of C1). The right key leaves
 * every frame bit-perfect (total weight 0); a wrong one scrambles C0/C1 into errors. With fewer than
 * NXDN_CRACK_MIN_FRAMES frames, or when more than one key survives with zero errors, it declines (returns -1) so a
 * false key is never committed; the caller accumulates more halves and tries again. 32768 candidates, a few ms.
 */
export function nxdnCrackKey(halves: Uint8Array | Uint8Array[], taps = NXDN_SCRAMBLER_TAPS): number {
  const list = (Array.isArray(halves) ? halves : [halves]).filter(h => h.length >= 72);
  // each 144-bit half carries two 72-bit AMBE frames, at keystream offsets 0 and 72
  const frames: { h: Uint8Array; off: number }[] = [];
  for (const h of list) { frames.push({ h, off: 0 }); if (h.length >= 144) frames.push({ h, off: 72 }); }
  if (frames.length < NXDN_CRACK_MIN_FRAMES) return -1;
  const fr: [Uint8Array, Uint8Array, Uint8Array, Uint8Array] = [new Uint8Array(24), new Uint8Array(24), new Uint8Array(24), new Uint8Array(24)];
  let best = -1, bestErr = Infinity, zeros = 0;
  for (let key = 1; key < NXDN_SCRAMBLER_KEYS; key++) {
    const ks = nxdnScramblerKeystream(key, 144, taps);
    let tot = 0, broke = false;
    for (const { h, off } of frames) {
      for (const row of fr) row.fill(0);
      for (let i = 0; i < 36; i++) { fr[rW[i]][rX[i]] = (h[off + 2 * i] ^ ks[off + 2 * i]) & 1; fr[rY[i]][rZ[i]] = (h[off + 2 * i + 1] ^ ks[off + 2 * i + 1]) & 1; }
      tot += ambeFecErrs(fr);
      if (tot > bestErr) { broke = true; break; }
    }
    if (broke) continue;
    if (tot < bestErr) { bestErr = tot; best = key; zeros = tot === 0 ? 1 : 0; }
    else if (tot === bestErr && tot === 0) zeros++;
  }
  return bestErr === 0 && zeros === 1 ? best : -1;
}
