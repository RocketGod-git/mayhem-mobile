/**
 * CONVERT: any recording the Analyzer opens, written whole in any other format, a block at a time (so a file of
 * any size streams through), with its rate and center carried into the new name and into the header or metadata.
 *
 * Targets:
 *  - a raw layout (cu8 cs8 cs16 cu16 cf32 cf64): the I/Q (sound: its analytic signal);
 *  - 'wav': two-channel 16-bit WAV I/Q, with an `auxi` chunk holding the center;
 *  - 'sigmf': a `.sigmf` archive (tar: the `.sigmf-meta`, then the `.sigmf-data` as cf32_le, or the source's own
 *    layout when it is one SigMF names), the source's annotations carried over;
 *  - 'am' / 'fm': the recording demodulated to sound, a one-channel 16-bit WAV at 48 kHz;
 *  - 'audio': a sound recording's own samples as a one-channel 16-bit WAV at its rate.
 * Going down to 8 bits from anything wider, the samples are scaled so the recording's peak lands at full scale, so
 * a quiet recording is not crushed into a few steps; otherwise values are carried across as they are.
 *
 * Twin of core/analyzer/Convert.kt and Convert.swift.
 */

import { AudioDemod, AUDIO_RATE } from './audio.js';
import { encodeF, nameWith, sampleBytes, sigmfMeta, tarHead, tarPad, wavHeader, FORMAT_EXT, type IqFormat } from './formats.js';
import type { Source } from './source.js';

export type Target = IqFormat | 'wav' | 'sigmf' | 'am' | 'fm' | 'audio';
export const TARGETS: Target[] = ['cu8', 'cs8', 'cs16', 'cu16', 'cf32', 'cf64', 'wav', 'sigmf', 'am', 'fm', 'audio'];
export const TARGET_LABEL: Record<Target, string> = {
  cu8: '.CU8', cs8: '.CS8', cs16: '.CS16', cu16: '.CU16', cs24: '.CS24', cs32: '.CS32', cf32: '.CF32', cf64: '.CF64',
  wav: 'WAV I/Q', sigmf: 'SIGMF', am: 'AUDIO AM', fm: 'AUDIO FM', audio: 'AUDIO WAV',
};

/** Whether a target makes sense for a source: sound has no AM or FM to take, I/Q has no sound of its own. */
export const targetFits = (t: Target, kind: 'iq' | 'audio'): boolean => (kind === 'audio' ? t !== 'am' && t !== 'fm' : t !== 'audio');

/** The output's name: the source's, with its rate and center, and the target's extension. */
export function targetName(src: Source, t: Target): string {
  const i = src.info, base = i.name.replace(/\.(sigmf-meta|sigmf-data|sigmf|[a-z0-9]{1,11})$/i, '');
  if (t === 'am' || t === 'fm') return nameWith(`${base}_${t}`, AUDIO_RATE, i.centerHz, 'wav');
  if (t === 'audio') return nameWith(`${base}_sound`, i.rate, i.centerHz, 'wav');
  if (t === 'wav') return nameWith(`${base}_iq`, i.rate, i.centerHz, 'wav');
  if (t === 'sigmf') return nameWith(base, i.rate, i.centerHz, 'sigmf');
  return nameWith(base, i.rate, i.centerHz, FORMAT_EXT[t]);
}

/** Bits per value of a layout, for telling a step down to 8 bits. */
const bitsOf = (f: IqFormat) => ({ cu8: 8, cs8: 8, cs16: 16, cu16: 16, cs24: 24, cs32: 32, cf32: 32, cf64: 64 }[f]);

/**
 * Write `src` as `t`, handing each block of bytes to `out` in order. `progress` gets samples done; `stop` ends it
 * early (what was written so far is not a whole file). Returns the name to save as.
 */
export async function convert(src: Source, t: Target, out: (bytes: Uint8Array) => void | Promise<void>, o: { progress?: (done: number) => void; stop?: () => boolean; block?: number } = {}): Promise<string> {
  const i = src.info, n = i.nSamples, block = o.block ?? (1 << 18);
  const name = targetName(src, t);
  const sourceBits = i.kind === 'audio' ? 32 : bitsOf(i.fmt);
  const scale = (f: IqFormat) => (bitsOf(f) === 8 && sourceBits > 8 && i.peak > 1e-9 ? 0.999 / i.peak : 1);
  const each = async (f: (v: Float32Array) => Uint8Array) => {
    for (let p = 0; p < n; p += block) {
      if (o.stop?.()) return;
      await out(f(await src.readF(p, Math.min(block, n - p))));
      o.progress?.(Math.min(n, p + block));
    }
  };
  const scaled = (v: Float32Array, g: number) => { if (g !== 1) for (let k = 0; k < v.length; k++) v[k] *= g; return v; };
  if (t === 'am' || t === 'fm') {
    // the level from the recording's real peak (an 8-bit file's `info.peak` is a nominal 1, see Source.levelPeak)
    const peak = await src.levelPeak();
    const d = new AudioDemod(i.rate, t, peak > 1e-9 ? 0.9 / peak : 1);
    // the length is not known before demodulating, so the header says the most it can be; players read to the end
    const est = Math.ceil(n / (i.rate / AUDIO_RATE)) + 2;
    await out(wavHeader(AUDIO_RATE, 1, 16, false, est * 2));
    let written = 0;
    await each(v => { const a = d.push(v); written += a.length; return encodeF(a, 'cs16'); });
    if (written < est) await out(new Uint8Array((est - written) * 2));
    return name;
  }
  if (t === 'audio') {
    await out(wavHeader(i.rate, 1, 16, false, n * 2));
    const g = i.peak > 1 ? 1 / i.peak : 1;
    for (let p = 0; p < n; p += block) {
      if (o.stop?.()) break;
      await out(encodeF(scaled(await src.readReal(p, Math.min(n, p + block)), g), 'cs16'));
      o.progress?.(Math.min(n, p + block));
    }
    return name;
  }
  if (t === 'wav') {
    await out(wavHeader(i.rate, 2, 16, false, n * 4, i.centerHz));
    const g = scale('cs16') === 1 && i.peak > 1 ? 1 / i.peak : 1;
    await each(v => encodeF(scaled(v, g), 'cs16'));
    return name;
  }
  if (t === 'sigmf') {
    const f: IqFormat = i.kind === 'iq' && ['cu8', 'cs8', 'cs16', 'cu16', 'cf32', 'cf64'].includes(i.fmt) ? i.fmt : 'cf32';
    const base = name.replace(/\.sigmf$/, '');
    const meta = new TextEncoder().encode(sigmfMeta({ fmt: f, rate: i.rate, centerHz: i.centerHz, annotations: i.annotations, description: `converted from ${i.name}` }));
    await out(tarHead(`${base}/${base}.sigmf-meta`, meta.length)); await out(meta); await out(tarPad(meta.length));
    const size = n * sampleBytes(f);
    await out(tarHead(`${base}/${base}.sigmf-data`, size));
    await each(v => encodeF(v, f));
    await out(tarPad(size)); await out(new Uint8Array(1024));
    return name;
  }
  const g = scale(t);
  await each(v => encodeF(scaled(v, g), t));
  return name;
}
