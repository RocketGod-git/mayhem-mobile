/**
 * The Military app on the page: the bands to follow (HFGCS voice, ALE, military air UHF) as chips that are picked
 * together, the HFGCS frequencies with which of them the span holds now, what the radio is on and where it goes next,
 * the HFGCS transmissions kept (time, frequency, length, a tap plays it), and the ALE calls read. No state of its own.
 */
import { aleKind, type AleCall } from './dsp/military/ale.js';
import type { AleSnap } from './dsp/military/ale-rx.js';
import type { HfgcsSnap } from './dsp/military/hfgcs.js';
import { HFGCS_FREQS, khz } from './dsp/military/hfgcs.js';
import type { MilBand } from './dsp/military/engine.js';
import { hpClock, hpDur } from './hamplus-ui.js';

const esc = (s: string) => s.replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]!));

export const MIL_BAND_NAMES: Record<MilBand, string> = { hfgcs: 'HFGCS VOICE', ale: 'ALE', uhf: 'MIL AIR UHF' };
export const MIL_BAND_SUB: Record<MilBand, string> = { hfgcs: 'USB · 4.7–15 MHZ', ale: '2G · ANY HF CHANNEL', uhf: 'AM · 225–400 MHZ' };

/** The band chips: each picked or not, and the ones this radio cannot reach dimmed with the reason. */
export function milBandsHtml(on: Record<MilBand, boolean>, why: Record<MilBand, string>): string {
  return `<div class="ml-bands">${(['hfgcs', 'ale', 'uhf'] as MilBand[]).map(b => {
    const no = why[b];
    return `<button class="chip ml-band ${on[b] && !no ? 'on' : ''} ${no ? 'off' : ''}" data-mlband="${b}" aria-pressed="${on[b] && !no}"${no ? ` title="${esc(no)}"` : ''}><b>${MIL_BAND_NAMES[b]}</b><small>${esc(no ? 'not on this radio' : MIL_BAND_SUB[b])}</small></button>`;
  }).join('')}</div>`;
}
/** Why a band is not on this radio, in one plain line, or nothing. */
export function milWhyHtml(why: Record<MilBand, string>): string {
  const lines = (["hfgcs", "ale", "uhf"] as MilBand[]).filter(b => why[b]).map(b => `${MIL_BAND_NAMES[b]}, ${why[b]}`);
  return lines.length ? `<div class="ml-why">${lines.map(l => `<p>${esc(l)}</p>`).join('')}</div>` : '';
}

/** The HFGCS frequency chips (picked or not), then which of the picked ones are watched now and which the span cannot hold. */
export function hfgcsChipsHtml(picked: number[], watching: number[], onHf: boolean): string {
  const chips = HFGCS_FREQS.map(hz => `<button class="chip ml-hf ${picked.includes(hz) ? 'on' : ''} ${watching.includes(hz) ? 'live' : ''}" data-mlhf="${hz}" aria-pressed="${picked.includes(hz)}">${khz(hz)}</button>`).join('');
  const out = picked.filter(h => !watching.includes(h));
  const now = watching.length ? `${onHf ? 'Watching now' : 'Watched when the span is on HF'}, ${watching.map(khz).join(', ')} kHz` : picked.length ? 'None of the picked frequencies fits this span' : 'Pick the HFGCS frequencies to watch';
  const miss = out.length ? `. Outside this radio's span, ${out.map(khz).join(', ')} kHz` : '';
  return `<div class="ml-hfs">${chips}</div><div class="ml-note">${esc(now + miss)}</div>`;
}

/** Where the radio is now and what comes next: HF or a UHF window, and the seconds left (or held by traffic). */
export function milWatchHtml(w: { kind: 'hf' | 'uhf' | ''; lo: number; hi: number; next: string; left: number; held: boolean; paused: boolean; noRadio?: boolean }): string {
  if (!w.kind) return '<div class="ml-watch"><b>NOTHING TO WATCH</b><span>pick a band this radio reaches</span></div>';
  const where = w.kind === 'hf' ? `HF ${(w.lo / 1e6).toFixed(3)} to ${(w.hi / 1e6).toFixed(3)} MHz` : `UHF ${(w.lo / 1e6).toFixed(3)} to ${(w.hi / 1e6).toFixed(3)} MHz`;
  const then = !w.next && !w.noRadio ? 'staying here' : w.paused ? `PAUSED here, ${w.next} when resumed` : w.noRadio ? 'NO RADIO' : w.held ? `staying while traffic is on the air, then ${w.next}` : `${w.next} in ${w.left} s`;
  return `<div class="ml-watch"><b>${esc(where)}</b><span>${esc(then)}</span>${w.next ? `<button class="chip ${w.paused ? 'on' : ''}" data-mlpause="1" aria-pressed="${w.paused}">${w.paused ? 'RESUME' : 'PAUSE HERE'}</button><button class="chip" data-mlnext="1">NEXT</button>` : ''}</div>`;
}

/** The HFGCS transmissions kept: time, frequency, length, and a tap plays it from the time machine. */
export function milTxHtml(s: HfgcsSnap | null, eng: 'hf' | 'uhf', name: (hz: number) => string, empty: string): string {
  const rows = (s?.rows ?? []).slice(0, 200);
  if (!rows.length) return `<div class="fl-dim">${esc(empty)}</div>`;
  return `<div class="ml-txs">${rows.map(r => {
    const dur = r.live ? 'ON AIR' : hpDur(r.endMs - r.startMs), play = r.recorded && !r.live;
    return `<div class="ml-tx ${r.live ? 'live' : ''}"><span class="ml-t">${hpClock(r.startMs)}</span><b>${esc(name(r.hz))}</b><span class="ml-d">${esc(dur)}</span>`
      + (play ? `<button class="chip" data-mlplay="${r.id}" data-mleng="${eng}" data-mllabel="${esc(name(r.hz))}">PLAY</button>` : `<span class="ml-na">${r.live ? '' : 'NO AUDIO KEPT'}</span>`) + '</div>';
  }).join('')}</div>`;
}

const addr = (a: string) => a || '?';
/** One ALE call as a row: when, the dial frequency, what it was, who called whom, and anything unreadable said so. */
export function aleCallHtml(c: AleCall): string {
  const kind = aleKind(c);
  const who = kind === 'CALL' ? `TO ${c.to.map(addr).join(', ')}${c.from ? ` · FROM ${c.from}${c.sign === 'TWAS' ? ' (not taking calls)' : ''}` : ' · calling station not heard'}`
    : kind === 'SOUNDING' ? `${c.from}${c.sign === 'TWAS' ? ' · not taking calls' : ''}`
    : kind === 'MESSAGE' ? 'text message' : 'protected or unreadable words only';
  const extra = [c.thru ? `THRU ${c.thru}` : '', ...c.msgs.map(m => `MSG "${m}"`), c.cmds.length ? `${c.cmds.length} ${c.cmds.length === 1 ? 'command' : 'commands'} (not decoded)` : '',
    c.unreadable ? `${c.unreadable} ${c.unreadable === 1 ? 'word' : 'words'} protected or unreadable` : ''].filter(Boolean);
  return `<div class="ml-ale ${c.live ? 'live' : ''} ${kind === 'UNREADABLE' ? 'enc' : ''}"><span class="ml-t">${hpClock(c.startMs)}</span><span class="ml-f">${esc(khz(Math.round(c.hz / 100) * 100))} kHz</span>`
    + `<em>${c.live ? 'ON AIR' : kind}</em><b>${esc(who)}</b>${extra.length ? `<small>${esc(extra.join(' · '))}</small>` : ''}</div>`;
}
/** The ALE list: calls being read now, then the ones finished, newest first. */
export function aleCallsHtml(s: AleSnap | null, empty: string): string {
  const calls = [...(s?.live ?? []), ...(s?.calls ?? [])];
  if (!calls.length) return `<div class="fl-dim">${esc(empty)}</div>`;
  return `<div class="ml-ales">${calls.slice(0, 200).map(aleCallHtml).join('')}</div>`;
}
/** The ALE head: how many readers are on bursts now, against what this device keeps up with. */
export function aleHeadText(s: AleSnap | null): string {
  if (!s) return 'looking for ALE across the span';
  const n = s.calls.length;
  return `${s.stats.readers ? `reading ${s.stats.readers} ${s.stats.readers === 1 ? 'burst' : 'bursts'} now` : 'looking for ALE across the span'} · this device keeps up with ${s.stats.cap} at once · ${n} ${n === 1 ? 'call' : 'calls'} logged`;
}
