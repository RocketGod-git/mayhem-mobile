/**
 * The HFDL band's watch panel in Flight Msgs: every frequency being decoded, which stations use it, whether it has been
 * heard (and how well), and what the stations' squitters say is in use. Every watched frequency shows, heard or not.
 */
import { hfdlStationName, stationsOn } from './dsp/hfdl/stations.js';
import { orDash } from './util/live.js';

/** A channel's state from the decoder (dsp/hfdl/decoder.ts HfdlChanStat). */
export interface HfdlChanState { khz: number; bursts: number; frames: number; bad: number; squitters: number; lastMs: number; snr: number | null; gs: number }
/** What a station's squitter said: its frequencies in use, when, and the channel it was heard on. */
export interface HfdlSquitterSeen { khz: number[]; ms: number; heardOn: number }

export interface HfdlWatchRow {
  khz: number; names: string; heard: boolean; frames: number; bad: number; squitters: number; snr: number | null; lastMs: number;
  /** A squitter lists it in use. */
  listed: boolean;
}

/** The watched frequencies (the plan's order), each with what is known of it. */
export function hfdlWatchRows(watched: number[], stats: HfdlChanState[], sq: Map<number, HfdlSquitterSeen>, _now: number): HfdlWatchRow[] {
  const listed = new Set([...sq.values()].flatMap(s => s.khz));
  return watched.map(khz => {
    const s = stats.find(c => c.khz === khz);
    const heardGs = s && s.gs >= 0 ? hfdlStationName(s.gs) : '';
    const names = heardGs || stationsOn(khz).map(x => x.short).join(', ');
    return { khz, names, heard: !!s && s.frames > 0, frames: s?.frames ?? 0, bad: s?.bad ?? 0, squitters: s?.squitters ?? 0, snr: s?.snr ?? null, lastMs: s?.lastMs ?? 0, listed: listed.has(khz) };
  });
}

const esc = (s: string) => s.replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]!));
const ago = (ms: number) => ms < 60_000 ? `${Math.max(0, Math.round(ms / 1000))} s ago` : ms < 3_600_000 ? `${Math.round(ms / 60_000)} min ago` : `${Math.round(ms / 3_600_000)} h ago`;
const mhz = (khz: number) => (khz / 1000).toFixed(3);

/** The panel: a card a frequency, then the stations heard by their squitters. */
export function hfdlWatchHtml(rows: HfdlWatchRow[], sq: Map<number, HfdlSquitterSeen>, now: number): string {
  const heard = rows.filter(r => r.heard).length;
  // Frequencies that have been heard get a card each; the rest wait in one compact wrapped list, so a wide span does not
  // push the aircraft a screen down on a phone.
  const card = (r: HfdlWatchRow) => `<div class="hf-ch heard"><b>${mhz(r.khz)}</b><span>${esc(r.names)}</span>`
    + `<em>${r.frames} frame${r.frames === 1 ? "" : "s"}${r.snr !== null ? `, ${r.snr >= 0 ? "+" : ""}${r.snr} dB` : ""}, ${ago(now - r.lastMs)}</em>`
    + `${r.listed ? "<small>IN USE BY SQUITTER</small>" : ""}${r.bad ? `<small>${r.bad} failed check</small>` : ""}</div>`;
  const quiet = rows.filter(r => !r.heard).map(r => `<span class="hf-q${r.listed ? " listed" : ""}"><b>${mhz(r.khz)}</b> ${esc(r.names)}${r.listed ? " · in use" : ""}${r.bad ? ` · ${r.bad} failed check` : ""}</span>`).join("");
  const cards = rows.filter(r => r.heard).map(card).join("")
    + (quiet ? `<div class="hf-quiet"><div class="hf-qh">NOT HEARD YET</div>${quiet}</div>` : "");
  const gs = [...sq.entries()].sort((a, b) => b[1].ms - a[1].ms).map(([id, s]) =>
    `<div class="ac-ev"><b>${esc(hfdlStationName(id))}</b><span>${s.khz.length ? `in use ${s.khz.map(mhz).join(', ')}` : 'frequencies in use not known (another system table)'}, heard on ${mhz(s.heardOn)} ${ago(now - s.ms)}</span></div>`).join('');
  return `<div class="caption">HFDL · WATCHING ${rows.length} · HEARD ${orDash(heard)}</div><div class="hf-watch">${cards || '<div class="hf-ch"><span>no HFDL frequency inside this span</span></div>'}</div>`
    + `<div class="caption">STATIONS BY SQUITTER · ${orDash(sq.size)}</div>${gs || '<div class="ac-ev"><span>no squitter heard yet, each station sends one about every 32 s on every frequency it uses</span></div>'}`;
}
