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

// AMBE+2 de-interleave: 36 dibits (72 bits) to 4 code words (the same tables as dmr.ts, inlined here so this file
// stays self-contained for the DSP worker bundle).
const rW = [0,1,0,1,0,1,0,1,0,1,0,1,0,1,0,1,0,1,0,1,0,1,0,2,0,2,0,2,0,2,0,2,0,2,0,2];
const rX = [23,10,22,9,21,8,20,7,19,6,18,5,17,4,16,3,15,2,14,1,13,0,12,10,11,9,10,8,9,7,8,6,7,5,6,4];
const rY = [0,2,0,2,0,2,0,2,0,3,0,3,1,3,1,3,1,3,1,3,1,3,1,3,1,3,1,3,1,3,1,3,1,3,1,3];
const rZ = [5,3,4,2,3,1,2,0,1,13,0,12,22,11,21,10,20,9,19,8,18,7,17,6,16,5,15,4,14,3,13,2,12,1,11,0];
const GOLAY_GEN = [0x63a,0x31d,0x7b4,0x3da,0x1ed,0x6cc,0x366,0x1b3,0x6e3,0x54b,0x49f,0x475];
function golaySyn(word: number): number {
  let p = 0;
  for (let j = 0; j < 12; j++) if (word & (1 << (j + 11))) p ^= GOLAY_GEN[11 - j];
  return (p ^ (word & 0x7ff)) & 0x7ff;
}

/**
 * Brute-force the NXDN scrambler key from one 72-bit AMBE VCH (one element per bit, 0 or 1). The right key
 * makes the AMBE Golay(23,12) FEC on code words C0 and C1 pass with zero errors; a wrong key leaves them
 * random. 32768 candidates, runs in a few milliseconds. Returns the found key, or -1.
 */
export function nxdnCrackKey(vch: Uint8Array, taps = NXDN_SCRAMBLER_TAPS): number {
  if (vch.length < 72) return -1;
  for (let key = 1; key < NXDN_SCRAMBLER_KEYS; key++) {
    const ks = nxdnScramblerKeystream(key, 72, taps);
    let c0 = 0, c1 = 0;
    for (let i = 0; i < 36; i++) {
      const b0 = (vch[2 * i] ^ ks[2 * i]) & 1;
      const b1 = (vch[2 * i + 1] ^ ks[2 * i + 1]) & 1;
      c0 |= (rW[i] === 0 ? b0 : 0) << rX[i];
      c1 |= (rW[i] === 1 ? b0 : 0) << rX[i];
      c0 |= (rY[i] === 0 ? b1 : 0) << rZ[i];
      c1 |= (rY[i] === 1 ? b1 : 0) << rZ[i];
    }
    if (golaySyn(c0 & 0x7fffff) === 0 && golaySyn(c1 & 0x7fffff) === 0) return key;
  }
  return -1;
}
