/**
 * Airband on the page: the AIRPORT chip and its picker, MIX or SOLO, and a row a channel (its label, a live level bar,
 * when it was last heard, a mute tap). Talking channels float to the top. No state of its own beyond what the page
 * passes in; the live bar and the log are HAM+'s, named through [AIR_NAMER].
 */
import type { AirSnap } from './dsp/airband/engine.js';
import { airMhz } from './dsp/airband/plan.js';
import type { HpTile } from './dsp/hamplus/tracker.js';
import { hpHeard, hpDur, type HpNamer } from './hamplus-ui.js';
import type { Airport } from './atlas.js';

const esc = (s: string) => s.replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]!));

/** A channel by its label: the airport's name for it when known, else the frequency. */
export function airNamer(label: (hz: number) => string): HpNamer {
  return { chan: label, name: (t: HpTile) => label(t.hz), meta: () => 'AM', waiting: hold => label(Number(hold)) };
}

/** One channel as a row draws it. */
export interface AirRow { key: string; hz: number; name: string; label: string; open: boolean; inSpan: boolean; sigDb: number; lastMs: number; openMs: number; txs: number; steady: boolean }

/** The channels as rows: on the air first (the newest keyup on top), then the rest in the list's own order. */
export function airRows(s: AirSnap | null, base: { hz: number; name: string; covered?: boolean }[], scan: boolean): AirRow[] {
  const tiles = new Map((s?.tiles ?? []).map(t => [t.key, t]));
  const from: AirRow[] = (s?.chans ?? []).map(c => {
    const t = tiles.get(c.key);
    return { key: c.key, hz: c.hz, name: c.name, label: c.label, open: c.open, inSpan: c.inSpan, sigDb: c.sigDb, lastMs: t?.lastMs ?? 0, openMs: t?.live ? t.openMs : 0, txs: t?.txs ?? 0, steady: c.steady };
  });
  // before the receiver runs, the airport's channels still list
  const rows = from.length || scan ? from : base.map(b => ({ key: String(Math.round(b.hz / 50) * 50), hz: b.hz, name: b.name, label: b.name ? `${b.name} ${airMhz(b.hz)}` : airMhz(b.hz), open: false, inSpan: b.covered !== false, sigDb: 0, lastMs: 0, openMs: 0, txs: 0, steady: false }));
  const order = new Map(rows.map((r, i) => [r.key, i]));
  return rows.filter(r => r.inSpan).sort((a, b) => Number(b.open) - Number(a.open) || (a.open && b.open ? a.openMs - b.openMs : 0)
    || (scan ? b.lastMs - a.lastMs : 0) || order.get(a.key)! - order.get(b.key)!);
}

/** The AIRPORT chip: the airport picked (its code and name) or SCAN BAND. */
export function airChipHtml(ap: Airport | null, open: boolean): string {
  return `<button class="chip ab-ap ${open ? 'on' : ''}" data-abpick="1" aria-expanded="${open}"><small>AIRPORT</small><b>${ap ? esc(ap.ident) : 'SCAN BAND'}</b>${ap ? `<span>${esc(ap.name)}</span>` : ''}<i>${open ? '⌃' : '⌄'}</i></button>`;
}

/** The picker: SCAN BAND, then the airports within reach, nearest first (none without a position or the atlas). */
export function airPickerHtml(aps: Airport[], cur: string, dist: (km: number) => string, note: string, scanText = 'every channel from 118.000 to 136.975 MHz in the span', askGeo = false): string {
  const scan = `<button class="ab-pk ${cur ? '' : 'on'}" data-abap=""><b>SCAN BAND</b><span>${esc(scanText)}</span></button>`;
  const list = aps.map(a => { const n = new Set(a.chans.map(c => c.hz)).size; return `<button class="ab-pk ${cur === a.ident ? 'on' : ''}" data-abap="${esc(a.ident)}"><b>${esc(a.ident)}</b><span>${esc(a.name)}</span><i>${esc(dist(a.km))} · ${n} ${n === 1 ? 'channel' : 'channels'}</i></button>`; }).join('');
  return `<div class="ab-pick">${scan}${list}${note ? askGeo ? `<button type="button" class="ab-pnote ab-geo" data-geoask>${esc(note)}</button>` : `<div class="ab-pnote">${esc(note)}</div>` : ''}</div>`;
}

/** MIX or SOLO, and what is heard. */
export function airModeHtml(solo: string, soloLabel: string): string {
  return `<div class="seg ab-mode"><button data-abmode="mix" class="${solo ? '' : 'on'}">MIX</button><button data-abmode="solo" class="${solo ? 'on' : ''}">SOLO</button></div>`
    + `<span class="ab-hear">${solo ? `only ${esc(soloLabel)}` : 'every open channel, the newest talker a little louder'}</span>`;
}

/** The rows. A tap opens a row's actions, a long press solos it, the mute button mutes it. */
export function airRowsHtml(rows: AirRow[], now: number, muted: string[], solo: string, playing: string[], openKey: string, emptyHtml: string): string {
  if (!rows.length) return emptyHtml;
  return `<div class="ab-rows">${rows.map(r => {
    const m = muted.includes(r.key), so = solo === r.key, play = playing.includes(r.key);
    const lvl = r.open ? Math.max(6, Math.min(100, r.sigDb * 2.5)) : 0;
    const last = r.open ? `ON AIR ${hpDur(r.openMs)}` : r.lastMs ? hpHeard(now, r.lastMs) : r.steady ? 'carrier, no voice' : 'not heard yet';
    const name = r.name ? `<b>${esc(r.name)}</b><span>${esc(airMhz(r.hz))}</span>` : `<b>${esc(airMhz(r.hz))}</b>`;
    const row = `<div class="ab-row ${r.open ? 'live' : ''} ${m ? 'muted' : ''} ${so ? 'solo' : ''}" data-abrow="${r.key}" role="button" aria-label="${esc(r.label)}">`
      + `<span class="ab-lab">${name}${play ? '<i class="hp-note">♪</i>' : ''}${so ? '<em>SOLO</em>' : ''}</span>`
      + `<span class="ab-lvl"><i style="width:${lvl.toFixed(0)}%"></i></span><small class="ab-last">${esc(last)}</small>`
      + `<button class="chip ab-mute ${m ? 'on' : ''}" data-abmute="${r.key}" aria-pressed="${m}">${m ? 'MUTED' : 'MUTE'}</button></div>`;
    const acts = openKey === r.key ? `<div class="ab-acts"><button class="chip ${so ? 'on' : ''}" data-absolo="${r.key}">${so ? 'BACK TO MIX' : 'SOLO'}</button>${r.txs ? `<span>${r.txs} ${r.txs === 1 ? 'transmission' : 'transmissions'} heard</span>` : ''}</div>` : '';
    return row + acts;
  }).join('')}</div>`;
}

/** The line under the rows when the airport has channels this radio's span cannot hold. */
export const airMissingText = (n: number) => n > 0 ? `${n} more ${n === 1 ? 'channel is' : 'channels are'} outside this radio's span` : '';

/** The head: where the span is and how many channels it holds, and the demodulators against what the device keeps up with. */
export function airHeadHtml(s: AirSnap | null, scan: boolean, inSpan: number, uhf = false): string {
  const span = s && s.rate ? `${(s.spanLo / 1e6).toFixed(3)} to ${(s.spanHi / 1e6).toFixed(3)} MHz` : uhf ? '225.000 to 399.975 MHz' : '118.000 to 136.975 MHz';
  const what = scan ? `${span} · channels show as they are heard` : `${span} · ${inSpan} ${inSpan === 1 ? 'channel' : 'channels'}`;
  return `<div class="hp-hl"><b>${uhf ? 'MILITARY UHF' : 'AIRBAND'}</b><span>${esc(what)}</span></div>`
    + (s ? `<div class="hp-cost">demodulating ${s.stats.probes} now · this device keeps up with ${s.stats.cap} at once</div>` : '');
}

/** The band: civil VHF (118 to 137 MHz) or military UHF (225 to 400 MHz). */
export function airBandHtml(band: 'vhf' | 'uhf'): string {
  return `<div class="seg ab-band">${([['vhf', 'CIVIL VHF'], ['uhf', 'MILITARY UHF']] as const).map(([k, t]) => `<button data-abband="${k}" class="${band === k ? 'on' : ''}" aria-pressed="${band === k}">${t}</button>`).join('')}</div>`;
}
/** SCAN BAND on UHF: which window of the band the span is on, and when it moves on (or that it is paused there). */
export function milScanHtml(idx: number, n: number, left: number, paused: boolean, lo: number, hi: number, held: boolean): string {
  const where = `${(lo / 1e6).toFixed(3)} to ${(hi / 1e6).toFixed(3)} MHz`;
  const what = n < 2 ? `${where} · the whole band in one span` : paused ? `PAUSED · window ${idx + 1} of ${n} · ${where}` : held ? `window ${idx + 1} of ${n} · ${where} · staying while a channel is on the air` : `window ${idx + 1} of ${n} · ${where} · next in ${left} s`;
  return `<div class="ab-scan"><span>${esc(what)}</span>${n > 1 ? `<button class="chip ${paused ? 'on' : ''}" data-abscan="pause" aria-pressed="${paused}">${paused ? 'RESUME SCAN' : 'PAUSE HERE'}</button><button class="chip" data-abscan="next">NEXT WINDOW</button>` : ''}</div>`;
}
/**
 * SCAN BAND's rows on UHF: the channels heard in the window the span is on (on the air first), then the ones heard in
 * other windows, the most recent first, with when they were last heard. Only channels actually heard are listed.
 */
export function milRows(s: AirSnap | null, label: (hz: number) => string, lo = 225_000_000, hi = 400_000_000): AirRow[] {
  const here = airRows(s, [], true);
  const keys = new Set(here.map(r => r.key));
  const away: AirRow[] = (s?.tiles ?? []).filter(t => t.hz >= lo && t.hz <= hi && !keys.has(t.key) && t.lastMs > 0).map(t => {
    const l = label(t.hz), name = l.includes(' ') ? l.slice(0, l.lastIndexOf(' ')) : '';
    return { key: t.key, hz: t.hz, name, label: l, open: false, inSpan: false, sigDb: 0, lastMs: t.lastMs, openMs: 0, txs: t.txs, steady: false };
  }).sort((a, b) => b.lastMs - a.lastMs);
  return [...here.filter(r => r.hz >= lo && r.hz <= hi), ...away];
}
